package com.scenic.ai.gateway;

import com.scenic.ai.exception.RedisShortCircuitException;
import com.scenic.ai.rag.store.VectorStoreAdmin;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 语义缓存。
 *
 * 原理：把「问题向量 -> 已生成的答案」存进 pgvector；新问题来了先算向量，
 * 若与缓存中的某个问题相似度 ≥ 阈值，就直接返回那份答案，**跳过整条 Agent 链路**
 * （不检索、不调工具、不调模型）。阈值取 0.92（很高）：宁可少命中，
 * 也不能把「灵山大佛多高」错命中成「灵山梵宫多高」。
 *
 * Wave 4 补上三块治理能力（原实现只有「读写 + 阈值」）：
 *
 *   1. **TTL**：写入时在 metadata 记 `cached_at`，命中后校验有效期。
 *      没有该字段的历史条目按**已过期**处理（首轮会自然淘汰，等价于一次冷启动）。
 *      没有用向量库 filter 实现，是因为 jsonb 里数值与字符串比较存在类型歧义，
 *      取回后在应用层校验更可控（`maxResults=3` 以跳过已过期的最近条目）。
 *
 *   2. **容量上限**：写入后若条目数超过 `max-entries`，按 `cached_at` 升序淘汰最旧的，
 *      避免缓存表无限增长（近似 LRU）。
 *
 *   3. **B4 决策（跨用户共享的安全阀）**：缓存表没有用户维度、答案是跨用户共享的。
 *      **决策：保留共享** —— 景区知识类答案与提问者无关，共享带来的是纯收益；
 *      但增加安全阀：**疑似包含个性化内容的答案不写入缓存**，
 *      避免「A 的个人化回答被 B 命中」。这是「收益保留 + 风险封堵」的折中，
 *      而不是简单地把 visitorId 加进缓存键（那样命中率会塌掉，得不偿失）。
 */
@Component
@Slf4j
public class SemanticCache {

    /** 疑似个性化内容的标记（命中任一即不缓存） */
    private static final List<String> PERSONAL_MARKERS = List.of(
            "你的偏好", "您的偏好", "你之前", "您之前", "根据你", "根据您",
            "你提到", "您提到", "为你推荐", "为您推荐", "记住你", "记住您",
            "你的历史", "您的历史", "你上次", "您上次",
            // 2026-11-09：端到端验证时漏网的具体说法。
            // 注意这只是**第二层**兜底 —— 主防在 query 侧的 looksIdentityDependent，
            // 因为个性化答案的措辞是无穷的，靠枚举答案里的说法永远补不完。
            "你最喜欢", "您最喜欢", "你告诉过我", "您告诉过我", "你刚说", "您刚说");

    /**
     * 2026-10-29（D03）· 时效性内容标记：命中任一即不缓存。
     *
     * <p>这是「用过工具就不缓存」（{@code AgentLoop} 侧的主闸门）之外的**兜底**：
     * 模型有时会不打工具、直接凭上下文或记忆作答（"今天应该挺热的"），
     * 这种回答同样不可跨请求复用。宁可少缓存一条，也不能把过期信息发给下一位游客 ——
     * 缓存未命中的代价是多一次模型调用，缓存污染的代价是用户拿到错误答案。
     *
     * <p>代价说明：像「今天开放吗」这类本身稳定的问题也会被判为时效性而不缓存。
     * 这是**有意的**保守：正确性优先于命中率。
     */
    private static final List<String> REALTIME_MARKERS = List.of(
            "今天", "今日", "现在", "当前", "此刻", "目前", "实时",
            "刚才", "下一场", "本场", "还有约", "还剩");

    private static final String TABLE = "semantic_cache";
    private static final String TIMESTAMP_KEY = "cached_at";

    private final EmbeddingStore<TextSegment> store;
    private final EmbeddingModel embeddingModel;
    private final VectorStoreAdmin vectorStoreAdmin;
    private final AgentMetrics metrics;
    private final boolean enabled;
    private final double minScore;
    private final long ttlMillis;
    private final int maxEntries;

    /**
     * 2026-11-04 · query 向量的本地缓存。
     *
     * <p><b>为什么需要</b>：语义缓存的查询流程是
     * query 文本 → 调 embedding API（算向量）→ pgvector 检索相似度。
     * 压测发现「缓存命中」仍要 264ms，其中 100~200ms 是这次 embedding 调用。
     * 更浪费的是：同一个 query 在 lookup() 和 store() 里会被**算两次**。
     *
     * <p><b>为什么可以缓存</b>：同一个文本的向量是确定的，不会变。
     * 与「答案缓存」不同（答案可能过期），向量本身没有时效性。
     *
     * <p>LRU 上限 2000 条，约 8MB（1024 维 float）。永久有效，不必设 TTL。
     */
    private final Map<String, dev.langchain4j.data.embedding.Embedding> queryEmbeddingCache =
            Collections.synchronizedMap(new LinkedHashMap<String, dev.langchain4j.data.embedding.Embedding>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, dev.langchain4j.data.embedding.Embedding> eldest) {
                    return size() > MAX_EMBEDDING_CACHE;
                }
            });

    /** 向量缓存上限。约 8MB，够覆盖日常问题的多样性。 */
    private static final int MAX_EMBEDDING_CACHE = 2000;

    /**
     * 指代词表 —— 出现即判定「这条 query 依赖上下文，不能跨会话复用」。
     *
     * <p><b>要解决的问题（2026-11-08 发现）</b>：缓存键是「query 文本的向量」，
     * 而指代词的语义**由上下文决定**。同一个字符串在不同会话里指向不同实体：
     *
     * <pre>
     * 会话1  灵山大佛有多高 → 它用了多少铜 → 缓存「它用了多少铜」= 725 吨（大佛）
     * 会话2  灵山梵宫有多高 → 它用了多少铜 → 命中！返回 725 吨（其实问的是梵宫）
     * </pre>
     *
     * <p>向量相似度会是 1.000（字面完全相同），必然命中，而答案对象错了 ——
     * 这类错误最危险的地方在于「看起来合理」，用户无法察觉。
     *
     * <p><b>为什么不做统计</b>：这里只在入口判一次，代价是几次字符串查找。
     * 真正的成本在「误判」——误判只会少一次缓存命中，不会给出错误答案，方向是安全的。
     *
     * <p><b>为什么不收「其」「该」「此」</b>：「其实」「尤其」「大概」「因此」「其他」
     * 这些常见词会带来大量误判。宁可漏判（少跳过几条），也不要错判（把正常首轮问题也跳过）。
     * 「他」保留：「其他景点」虽然误判，但它确实依赖上下文（其他 = 除了刚才说的），
     * 误判方向正好是对的。
     */
    private static final java.util.List<String> ANAPHORS = java.util.List.of(
            "它", "他", "她",
            "这个", "那个", "这些", "那些",
            "这里", "那里", "这儿", "那儿",
            "上述", "刚才", "前面说", "刚说"
    );

    /**
     * 实体 / 主题提示词 —— 用于判断「过短的 query 是不是省略式追问」。
     *
     * <p>「多少钱」（3 字）不含任何提示词 → 视为省略式追问，跳过缓存；
     * 「开放时间」（4 字）含「开放」 → 自包含，正常缓存。
     */
    private static final java.util.List<String> TOPIC_HINTS = java.util.List.of(
            "灵山", "大佛", "梵宫", "九龙", "祥符", "五智", "阿育", "菩提", "胜境",
            "门票", "票价", "价格", "路线", "开放", "时间", "天气", "演出", "表演",
            "停车", "交通", "斋饭", "住宿", "洗手间", "导览", "年卡", "优惠"
    );

    /** 过短阈值：中文按字符数，6 字以下且无主题词，大概率是「那门票呢」这类省略 */
    private static final int SHORT_QUERY_CHARS = 6;

    /**
     * 第一人称标记（2026-11-09 新增）。
     *
     * <p><b>为什么加在 query 侧而不是答案侧</b>：原来的 {@link #PERSONAL_MARKERS} 检查**答案**
     * 里有没有「你的偏好」「你之前」这类固定说法。但个性化的表达是无穷的 ——
     * 端到端验证时出现了这样一条：
     *
     * <pre>
     * 问：我最喜欢什么颜色？
     * 答：您最喜欢的颜色是蓝色，这个我记着呢。
     * </pre>
     *
     * <p>这条答案不含任何 PERSONAL_MARKERS，于是被写进**全局共享**的语义缓存；
     * 随后另一个身份、另一个会话的游客问同一句话，向量相似度 1.000 直接命中，
     * 拿到了别人的偏好 —— 既是错答，也是隐私泄漏。
     *
     * <p>判断依据放到 query 侧就简单可靠了：**问句里有第一人称，答案就必然依赖提问者身份**。
     * 「门票多少钱」不含第一人称，照常缓存；「我最喜欢什么颜色」「我叫什么」直接跳过。
     *
     * <p><b>代价</b>：像「我想去灵山玩两天」这种其实通用的问法也会被跳过，损失一些命中率。
     * 这是有意的取舍 —— 缓存未命中的代价是多一次模型调用，
     * 缓存污染的代价是**把甲的信息发给乙**。方向必须偏保守。
     */
    private static final List<String> FIRST_PERSON_MARKERS = List.of(
            "我", "咱", "俺", "本人"
    );

    /**
     * 判断 query 是否「依赖上下文」——含指代词，或是过短的省略式追问。
     *
     * <p>这类 query 的答案绑定当前会话的上下文，**不能作为跨会话共享的缓存键**。
     * 命中判定和写入判定都用它：查的时候跳过 = 穿透到真实链路（拿正确答案），
     * 写的时候跳过 = 不污染共享缓存。
     */
    static boolean looksContextDependent(String query) {
        if (query == null) {
            return false;
        }
        String q = query.strip();
        if (q.isEmpty()) {
            return false;
        }
        for (String a : ANAPHORS) {
            if (q.contains(a)) {
                return true;
            }
        }
        if (q.length() < SHORT_QUERY_CHARS) {
            for (String t : TOPIC_HINTS) {
                if (q.contains(t)) {
                    return false;   // 短但自包含，例如「门票多少」
                }
            }
            return true;            // 短且无主题词，例如「多少钱」
        }
        return false;
    }

    /**
     * 判断 query 是否「依赖提问者身份」——含第一人称的，答案只对这个人成立。
     *
     * <p>与 {@link #looksContextDependent} 的区别：那个防的是「指向哪个实体」（它/那个），
     * 这个防的是「属于谁的信息」（我/咱）。两者都会让缓存键失去唯一性，但泄露的东西不同：
     * 前者给出错误对象，后者给出**别人的私有信息**。
     */
    static boolean looksIdentityDependent(String query) {
        if (query == null) {
            return false;
        }
        String q = query.strip();
        if (q.isEmpty()) {
            return false;
        }
        for (String marker : FIRST_PERSON_MARKERS) {
            if (q.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    public SemanticCache(@Lazy @Qualifier("semanticCacheStore") EmbeddingStore<TextSegment> store,
                         EmbeddingModel embeddingModel,
                         VectorStoreAdmin vectorStoreAdmin,
                         AgentMetrics metrics,
                         @Value("${cache.semantic.enabled:true}") boolean enabled,
                         @Value("${cache.semantic.min-score:0.92}") double minScore,
                         @Value("${cache.semantic.ttl-hours:24}") long ttlHours,
                         @Value("${cache.semantic.max-entries:5000}") int maxEntries) {
        this.store = store;
        this.embeddingModel = embeddingModel;
        this.vectorStoreAdmin = vectorStoreAdmin;
        this.metrics = metrics;
        this.enabled = enabled;
        this.minScore = minScore;
        this.ttlMillis = Math.max(1, ttlHours) * 3600_000L;
        this.maxEntries = Math.max(1, maxEntries);
        log.info("语义缓存就绪：enabled={}, minScore={}, TTL={}h, 容量上限={} 条",
                enabled, minScore, ttlHours, this.maxEntries);
    }

    /**
     * 算向量，带本地缓存。
     *
     * <p>比直接调 {@code embeddingModel.embed(query)} 多一层内存缓存。
     * 同一个 query 高频出现时（比如热门问题），能省掉 100~200ms 的网络往返。
     */
    private dev.langchain4j.data.embedding.Embedding embedCached(String query) {
        return queryEmbeddingCache.computeIfAbsent(query,
                q -> embeddingModel.embed(q).content());
    }

    /** 命中则返回缓存的答案（已校验 TTL 与阈值） */
    public Optional<String> lookup(String query) {
        if (!enabled || query == null || query.isBlank()) {
            return Optional.empty();
        }
        // 2026-11-08：指代型追问不做缓存查询。
        // 「它用了多少铜」在不同会话指向不同实体，命中别人写的答案 = 静默的错误答案。
        // 跳过 = 穿透到真实链路，拿的是正确答案，代价只是这一轮不省时间。
        if (looksContextDependent(query)) {
            log.debug("[CACHE] query 依赖上下文，跳过缓存查询：{}", abbreviate(query));
            return Optional.empty();
        }
        // 2026-11-09（端到端验证发现）：第一人称问题不做缓存查询。
        // 「我最喜欢什么颜色」的答案只对提问者成立，命中别人写的答案 = 隐私泄漏 + 错答。
        // 实测这一条穿过了原有的 looksPersonalized 答案侧检查（它只认「你的偏好」这类固定说法）。
        if (looksIdentityDependent(query)) {
            log.debug("[CACHE] query 含第一人称，答案可能因人而异，跳过缓存查询：{}", abbreviate(query));
            return Optional.empty();
        }
        try {
            List<EmbeddingMatch<TextSegment>> matches = store.search(
                    EmbeddingSearchRequest.builder()
                            .queryEmbedding(embedCached(query))
                            .maxResults(3)          // 取 3 条：最近的一条可能已过期，跳过它再取
                            .minScore(minScore)
                            .build()
            ).matches();

            for (EmbeddingMatch<TextSegment> match : matches) {
                if (isExpired(match.embedded().metadata())) {
                    log.debug("[CACHE] 命中但已超过 TTL，跳过该条");
                    continue;
                }
                String answer = match.embedded().text();
                log.info("[CACHE] 命中（score={}）：{}",
                        String.format("%.3f", match.score()), query);
                return Optional.ofNullable(answer);
            }
            return Optional.empty();
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("语义缓存查询失败（降级为未命中）: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入缓存。注意：**向量化的是问题**（它是检索的键），答案作为文本载荷返回。
     *
     * 两道闸门：① 个性化答案不缓存（B4 安全阀）；② 写入后做容量淘汰。
     */
    public void store(String query, String answer) {
        if (!enabled || query == null || query.isBlank()
                || answer == null || answer.isBlank()) {
            return;
        }
        // 2026-11-08：指代型追问不写缓存。
        // 写进去就是给下一个问「它用了多少铜」的人埋雷 —— 他会拿到本轮对象的答案。
        if (looksContextDependent(query)) {
            log.info("[CACHE] query 依赖上下文（含指代/过短），跳过缓存写入：{}", abbreviate(query));
            return;
        }
        // 2026-11-09：第一人称问题不写缓存。
        // 写进去就是把「某人的偏好」当成公共知识发给下一个提问者。
        if (looksIdentityDependent(query)) {
            log.info("[CACHE] query 含第一人称，答案只对提问者成立，跳过缓存写入：{}", abbreviate(query));
            return;
        }
        if (looksPersonalized(answer)) {
            log.info("[CACHE] 答案疑似含个性化内容，跳过缓存（跨用户共享安全阀）：{}", abbreviate(query));
            return;
        }
        // D03 · 第二道闸门：时效性内容不缓存（主闸门在 AgentLoop：用过工具的轮次不写缓存）
        if (looksRealtime(answer)) {
            log.info("[CACHE] 答案含时效性内容，跳过缓存：{}", abbreviate(query));
            return;
        }
        try {
            Metadata metadata = Metadata.from(Map.of(
                    "query", query,
                    TIMESTAMP_KEY, System.currentTimeMillis()
            ));
            TextSegment segment = TextSegment.from(answer, metadata);
            store.addAll(List.of(embedCached(query)), List.of(segment));
            log.info("[CACHE] 已缓存问答对（query={}）", abbreviate(query));
            enforceCapacity();
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("语义缓存写入失败: {}", e.getMessage());
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 校验条目是否过期：没有 cached_at 的历史条目按已过期处理 */
    private boolean isExpired(Metadata metadata) {
        if (metadata == null) {
            return true;
        }
        String raw = metadata.getString(TIMESTAMP_KEY);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        try {
            long cachedAt = Long.parseLong(raw);
            return System.currentTimeMillis() - cachedAt > ttlMillis;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /** 容量上限：超出后按写入时间淘汰最旧的（近似 LRU） */
    private void enforceCapacity() {
        try {
            vectorStoreAdmin.deleteOldestEntries(TABLE, TIMESTAMP_KEY, maxEntries);
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            // 淘汰失败不影响读写：最坏是缓存表偏大
            log.warn("语义缓存容量淘汰失败（不影响读写）: {}", e.getMessage());
        }
    }

    /**
     * B4 安全阀：答案是否疑似个性化。
     * 命中标记即不缓存 —— 保守策略：宁可少缓存一些，也不能让 A 的个人化回答被 B 命中。
     */
    private boolean looksPersonalized(String answer) {
        for (String marker : PERSONAL_MARKERS) {
            if (answer.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * D03 兜底闸门：答案是否含时效性内容。
     * 命中标记即不缓存 —— 见 {@link #REALTIME_MARKERS} 的代价说明。
     */
    private boolean looksRealtime(String answer) {
        for (String marker : REALTIME_MARKERS) {
            if (answer.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private String abbreviate(String text) {
        return text.length() > 30 ? text.substring(0, 30) + "..." : text;
    }
}
