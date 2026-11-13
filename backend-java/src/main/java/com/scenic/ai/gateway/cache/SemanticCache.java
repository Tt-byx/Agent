package com.scenic.ai.gateway.cache;

import com.scenic.ai.exception.RedisShortCircuitException;
import com.scenic.ai.observability.AgentMetrics;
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
import java.util.concurrent.atomic.AtomicInteger;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * 语义缓存 · <b>L2 层</b>（2026-11-10 重构）。
 *
 * <h3>职责收缩</h3>
 * 改造前它一个人干了五件事：归一化判定、指代判断、身份判断、向量检索、TTL 与淘汰。
 * 现在只保留**向量检索 + 阈值**这一件，其余上移或下沉：
 *
 * <pre>
 * query 归一化 / 精确匹配   → CacheNormalizer + ExactAnswerCache（L1）
 * 条件 A/B/C 的结构判定      → AnswerCacheFacade
 * 实体一致性                → EntityVerifier
 * TTL 分类与抖动             → CachePolicy（本类只负责「按 ttl_class 判断是否过期」）
 * </pre>
 *
 * <p><b>为什么必须拆</b>：原实现里「指代判断」在 {@code lookup} 和 {@code store}
 * 各写了一遍，两份代码靠人工同步。改造过程中已经出现过一次分叉
 * （端到端验证发现 store 漏了一条判断，导致错误话术被写进缓存）。
 * <b>每个判断只能有一处实现</b>，这是拆分的唯一理由。
 *
 * <h3>新增两个维度</h3>
 * <ul>
 *   <li>{@code scope}：现在固定 {@code public}。写进 metadata 是为了将来加用户级缓存时
 *       不必回头清洗数据 —— filter 里已经带上它，加维度只需改 filter 的取值。</li>
 *   <li>{@code index_version}：知识库版本。读取时要求等于当前版本，
 *       于是「文档一更新，旧答案全部失效」变成一次整数自增（见 {@link RagIndexVersion}）。</li>
 * </ul>
 *
 * <p><b>fail-open</b>：任何异常都降级为「未命中」。唯一冒泡的是
 * {@link RedisShortCircuitException} —— 它代表 Redis 已被判定为不可用，
 * 继续等只会拖慢请求。
 */
@Component
@Slf4j
public class SemanticCache {

    // ─────────────────────────── 兜底闸门 ───────────────────────────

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
     * 这种回答同样不可跨请求复用。
     */
    private static final List<String> REALTIME_MARKERS = List.of(
            "今天", "今日", "现在", "当前", "此刻", "目前", "实时",
            "刚才", "下一场", "本场", "还有约", "还剩");

    // ─────────────────────────── metadata 键 ───────────────────────────

    private static final String TABLE = "semantic_cache";
    private static final String KEY_TIMESTAMP = "cached_at";
    private static final String KEY_QUERY = "query";
    private static final String KEY_SCOPE = "scope";
    private static final String KEY_INDEX_VERSION = "index_version";
    private static final String KEY_TTL_CLASS = "ttl_class";
    private static final String KEY_EMBEDDING_MODEL = "embedding_model";

    /** 唯一的 scope 取值。将来做用户级缓存时，这里变成 {@code "user:" + visitorId} */
    private static final String SCOPE_PUBLIC = "public";

    // ─────────────────────────── 依赖与配置 ───────────────────────────

    private final EmbeddingStore<TextSegment> store;
    private final EmbeddingModel embeddingModel;
    private final VectorStoreAdmin vectorStoreAdmin;
    private final AgentMetrics metrics;
    private final CachePolicy cachePolicy;

    private final boolean enabled;
    private final double minScore;
    private final int maxResults;
    private final int maxEntries;
    private final int evictCheckEvery;
    private final String embeddingModelTag;

    /** 采样淘汰的计数器：每写 N 次才检查一次容量，避免每次写入都 count(*) */
    private final AtomicInteger writeCounter = new AtomicInteger();

    /**
     * query 向量的本地缓存。
     *
     * <p><b>为什么需要</b>：语义缓存的查询流程是
     * query 文本 → 调 embedding API（算向量）→ pgvector 检索相似度。
     * 压测发现「缓存命中」仍要 264ms，其中 100~200ms 是这次 embedding 调用。
     * 更浪费的是：同一个 query 在 lookup 和 store 里会被**算两次**。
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

    // ─────────────────────────── 保留的静态判定 ───────────────────────────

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
     * <p><b>为什么不收「其」「该」「此」</b>：「其实」「尤其」「大概」「因此」「其他」
     * 这些常见词会带来大量误判。宁可漏判，也不要错判。
     */
    static final List<String> ANAPHORS = List.of(
            "它", "他", "她",
            "这个", "那个", "这些", "那些",
            "这里", "那里", "这儿", "那儿",
            "上述", "刚才", "前面说", "刚说");

    /**
     * 实体 / 主题提示词 —— 用于判断「过短的 query 是不是省略式追问」。
     *
     * <p>「多少钱」（3 字）不含任何提示词 → 视为省略式追问，跳过缓存；
     * 「开放时间」（4 字）含「开放」 → 自包含，正常缓存。
     *
     * <p><b>2026-11-10 补充</b>：「怎么玩」「行程」「安排」这些也没加进来，
     * 导致「半天怎么玩」（5 字）被当成省略式追问 —— 可它是完整的问题。
     * 短问题不等于省略问题，词典漏一个词就会白丢一批缓存。
     * 这里按 {@code CachePolicy} 的主题分组补齐，两处用的是同一套语义。
     */
    static final List<String> TOPIC_HINTS = List.of(
            "灵山", "大佛", "梵宫", "九龙", "祥符", "五智", "阿育", "菩提", "胜境",
            "门票", "票价", "价格", "路线", "行程", "怎么玩", "安排", "推荐", "攻略",
            "开放", "时间", "天气", "演出", "表演",
            "停车", "交通", "斋饭", "住宿", "洗手间", "导览", "年卡", "优惠");

    /** 过短阈值：中文按字符数，6 字以下且无主题词，大概率是「那门票呢」这类省略 */
    private static final int SHORT_QUERY_CHARS = 6;

    /** 第一人称标记 */
    static final List<String> FIRST_PERSON_MARKERS = List.of("我", "咱", "俺", "本人");

    /**
     * 判断 query 是否「依赖上下文」——含指代词，或是过短的省略式追问。
     *
     * <p>这类 query 的答案绑定当前会话的上下文，**不能作为跨会话共享的缓存键**。
     * 改造后由 {@code AnswerCacheFacade} 在入口调用，本类不再重复判断。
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
     * <p>与 {@link #looksContextDependent} 的区别：那个防的是「指向哪个实体」，
     * 这个防的是「属于谁的信息」。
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

    // ─────────────────────────── 构造 ───────────────────────────

    public SemanticCache(@Lazy @Qualifier("semanticCacheStore") EmbeddingStore<TextSegment> store,
                         EmbeddingModel embeddingModel,
                         VectorStoreAdmin vectorStoreAdmin,
                         AgentMetrics metrics,
                         CachePolicy cachePolicy,
                         @Value("${cache.semantic.enabled:true}") boolean enabled,
                         @Value("${cache.semantic.min-score:0.95}") double minScore,
                         @Value("${cache.semantic.max-results:5}") int maxResults,
                         @Value("${cache.semantic.max-entries:5000}") int maxEntries,
                         @Value("${cache.semantic.evict-check-every:50}") int evictCheckEvery,
                         @Value("${embedding.model-name:unknown}") String embeddingModelName,
                         @Value("${embedding.dimension:1024}") int embeddingDimension) {
        this.store = store;
        this.embeddingModel = embeddingModel;
        this.vectorStoreAdmin = vectorStoreAdmin;
        this.metrics = metrics;
        this.cachePolicy = cachePolicy;
        this.enabled = enabled;
        this.minScore = minScore;
        this.maxResults = Math.max(1, maxResults);
        this.maxEntries = Math.max(1, maxEntries);
        this.evictCheckEvery = Math.max(0, evictCheckEvery);
        this.embeddingModelTag = embeddingModelName + "@" + embeddingDimension;
        log.info("L2 语义缓存就绪：enabled={}, minScore={}, maxResults={}, 容量上限={} 条，"
                        + "每 {} 次写入检查一次容量，向量模型={}",
                enabled, minScore, this.maxResults, this.maxEntries,
                this.evictCheckEvery, this.embeddingModelTag);
    }

    // ─────────────────────────── 读 ───────────────────────────

    /**
     * 语义检索。返回的候选**可能不止一条**（见 {@link #search}），
     * 但这里只返回「按分数降序、第一条通过 TTL 校验」的完整记录 ——
     * 实体校验由上层按候选逐条做，所以另有一个返回列表的方法。
     *
     * @param indexVersion 当前知识库版本，只返回该版本写入的条目
     */
    public Optional<CachedAnswer> lookup(String query, int indexVersion) {
        List<CachedAnswer> list = candidates(query, indexVersion);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /**
     * 取回所有候选（已过滤 TTL），按相似度降序。
     *
     * <p><b>为什么返回列表而不是一条</b>：实体校验可能拒掉第一条
     * （「灵山大佛多高」被「灵山梵宫多高」抢到最高分），
     * 这时候应该继续看第二条，而不是直接放弃。
     * 只返回一条的话，一次误排序就等于一次 miss。
     *
     * <p>取 {@code maxResults=5} 而不是 3：有了实体校验，多取几个候选不会增加风险，
     * 反而提高「跳过不合格候选后仍能命中」的概率。
     */
    public List<CachedAnswer> candidates(String query, int indexVersion) {
        if (!enabled || query == null || query.isBlank()) {
            return List.of();
        }
        try {
            EmbeddingSearchRequest.EmbeddingSearchRequestBuilder builder =
                    EmbeddingSearchRequest.builder()
                            .queryEmbedding(embedCached(query))
                            .maxResults(maxResults)
                            .minScore(minScore);

            if (indexVersion > 0) {
                builder.filter(metadataKey(KEY_SCOPE).isEqualTo(SCOPE_PUBLIC)
                        .and(metadataKey(KEY_INDEX_VERSION)
                                .isEqualTo(String.valueOf(indexVersion))));
            }

            List<EmbeddingMatch<TextSegment>> matches = store.search(builder.build()).matches();
            List<CachedAnswer> result = new java.util.ArrayList<>(matches.size());
            for (EmbeddingMatch<TextSegment> match : matches) {
                Metadata metadata = match.embedded().metadata();
                if (isExpired(metadata)) {
                    log.debug("[CACHE] 候选已超过 TTL，跳过（score={}）", fmt(match.score()));
                    continue;
                }
                result.add(new CachedAnswer(
                        match.embedded().text(),
                        metadata.getString(KEY_QUERY),
                        metadata.getString(KEY_TTL_CLASS),
                        parseTimestamp(metadata),
                        match.score()));
            }
            return result;
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("语义缓存查询失败（降级为未命中）: {}", e.getMessage());
            return List.of();
        }
    }

    /** 算向量，带本地缓存。同一 query 高频出现时能省掉 100~200ms 的网络往返。 */
    private dev.langchain4j.data.embedding.Embedding embedCached(String query) {
        return queryEmbeddingCache.computeIfAbsent(query,
                q -> embeddingModel.embed(q).content());
    }

    // ─────────────────────────── 写 ───────────────────────────

    /**
     * 写入 L2。
     *
     * @param ttlClass     TTL 档位（写入 metadata，读取时按它算过期）
     * @param indexVersion 当前知识库版本（写入 metadata，读取时按它过滤）
     * @param ttlSeconds   生效 TTL，由 {@link CachePolicy} 统一算好 ——
     *                     本类不自己算，避免 L1/L2 各算一遍产生分叉
     */
    public void store(String query, String answer, String ttlClass,
                      int indexVersion, long ttlSeconds) {
        if (!enabled || query == null || query.isBlank()
                || answer == null || answer.isBlank()) {
            return;
        }
        // 答案侧两道兜底仍然留在这一层：它们检查的是**答案内容**，
        // 与调用方的判定链无关，放在最靠近存储的地方最不容易漏。
        if (looksPersonalized(answer)) {
            log.info("[CACHE] 答案疑似含个性化内容，跳过缓存（跨用户共享安全阀）：{}", abbreviate(query));
            return;
        }
        if (looksRealtime(answer)) {
            log.info("[CACHE] 答案含时效性内容，跳过缓存：{}", abbreviate(query));
            return;
        }
        try {
            Metadata metadata = Metadata.from(Map.of(
                    KEY_QUERY, query,
                    KEY_TIMESTAMP, String.valueOf(System.currentTimeMillis()),
                    KEY_SCOPE, SCOPE_PUBLIC,
                    KEY_INDEX_VERSION, String.valueOf(Math.max(1, indexVersion)),
                    KEY_TTL_CLASS, ttlClass == null ? CachePolicy.TtlClass.FACT.name() : ttlClass,
                    KEY_EMBEDDING_MODEL, embeddingModelTag
            ));
            store.addAll(List.of(embedCached(query)), List.of(TextSegment.from(answer, metadata)));
            log.info("[CACHE] 已写入 L2（query={}, ttlClass={}, version={}, ttl={}s）",
                    abbreviate(query), ttlClass, indexVersion, ttlSeconds);
            maybeEnforceCapacity();
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("语义缓存写入失败: {}", e.getMessage());
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    // ─────────────────────────── 内部 ───────────────────────────

    private static String fmt(double score) {
        return String.format("%.3f", score);
    }

    /**
     * 是否过期：按条目的 {@code ttl_class} 取基础 TTL，再套同一个确定性抖动。
     *
     * <p>没有 {@code cached_at} 的历史条目按已过期处理（保持原有行为，等价于一次冷启动）。
     * 没有 {@code ttl_class} 的历史条目按 FACT 处理（向后兼容）。
     */
    private boolean isExpired(Metadata metadata) {
        if (metadata == null) {
            return true;
        }
        long cachedAt = parseTimestamp(metadata);
        if (cachedAt <= 0) {
            return true;
        }
        CachePolicy.TtlClass ttlClass = CachePolicy.parseClass(metadata.getString(KEY_TTL_CLASS));
        String key = metadata.getString(KEY_QUERY);
        long ttlMillis = cachePolicy.effectiveTtlSeconds(ttlClass, key) * 1000L;
        return System.currentTimeMillis() - cachedAt > ttlMillis;
    }

    private static long parseTimestamp(Metadata metadata) {
        String raw = metadata.getString(KEY_TIMESTAMP);
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 采样淘汰：每 {@code evictCheckEvery} 次写入才检查一次容量。
     *
     * <p>原实现每次 store 都同步 {@code count(*)} + 可能 DELETE，落在响应返回前。
     * 缓存的容量控制不需要精确到「多一条就删」—— 多活几十条对内存没有影响，
     * 但每次写入都多一次全表 count 是实打实的延迟。
     */
    private void maybeEnforceCapacity() {
        if (evictCheckEvery <= 0) {
            return;
        }
        if (writeCounter.incrementAndGet() % evictCheckEvery != 0) {
            return;
        }
        enforceCapacity();
    }

    /** 容量上限：超出后按写入时间淘汰最旧的（近似 LRU） */
    private void enforceCapacity() {
        try {
            int deleted = vectorStoreAdmin.deleteOldestEntries(TABLE, KEY_TIMESTAMP, maxEntries);
            if (deleted > 0) {
                log.info("[CACHE] 容量淘汰：删除 {} 条最旧条目（上限 {}）", deleted, maxEntries);
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            // 淘汰失败不影响读写：最坏是缓存表偏大
            log.warn("语义缓存容量淘汰失败（不影响读写）: {}", e.getMessage());
        }
    }

    /** B4 安全阀：答案是否疑似个性化 */
    private boolean looksPersonalized(String answer) {
        for (String marker : PERSONAL_MARKERS) {
            if (answer.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** D03 兜底闸门：答案是否含时效性内容 */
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
