package com.scenic.ai.gateway.cache;

import com.scenic.ai.observability.AgentMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 答案缓存的唯一入口（2026-11-10 · 把散落的判定收成一条链）。
 *
 * <h3>为什么需要这一层</h3>
 * 改造前，缓存判定散在三个地方：{@code AgentLoop} 判「用没用实时工具」，
 * {@code SemanticCache.lookup} 判「有没有指代词」，{@code SemanticCache.store} 又判一遍。
 * 同一件事写两遍，靠人工同步 —— 改造过程中已经踩过一次（store 漏判导致错误话术进了缓存）。
 *
 * <p>现在所有判定收在这里，顺序固定：
 *
 * <pre>
 * lookup:
 *   ① mode == OFF ?           → miss
 *   ② 条件 A / B 不满足 ?      → miss（这一轮的问题不该共享）
 *   ③ 归一化 → L1 精确查        → 命中返回
 *   ④ L2 向量检索（取 5 个候选）
 *   ⑤ 逐条实体校验 → 第一个通过的返回
 *
 * store:
 *   ① mode == OFF ?           → 不写
 *   ② 条件 A / B / C 不满足 ?  → 不写
 *   ③ 答案侧兜底（在 SemanticCache 里）
 *   ④ TTL 分类 → 算生效 TTL →
 *   ⑤ 写 L1 + 写 L2（同一个 TTL）
 * </pre>
 *
 * <h3>条件 A / B / C 到底在防什么</h3>
 * <table border="1">
 *   <caption>结构条件</caption>
 *   <tr><th>条件</th><th>判定</th><th>防的是什么</th></tr>
 *   <tr><td>A</td><td>会话首轮（{@code shortTermMemory.size == 0}）</td>
 *       <td>「那它呢」「多少钱」这类省略主语的追问 —— 它的含义由上文决定，
 *           换个人问就是另一个问题</td></tr>
 *   <tr><td>B</td><td>本轮没有注入长期偏好</td>
 *       <td>一旦 system 里带了「这位游客带孩子」，答案就不再是公共知识，
 *           缓存下来会发给下一个人</td></tr>
 *   <tr><td>C</td><td>本轮工具全部可缓存（仅 store 时判断）</td>
 *       <td>天气、场次、拥挤度是实时数据，缓存 24 小时等于发昨天的天气</td></tr>
 * </table>
 *
 * <p><b>为什么 A 比字符串规则可靠</b>：原来的做法是枚举指代词（它/那个/这里…）。
 * 但省略式追问的形式是无穷的：「那门票呢」「学生呢」「下雨怎么办」——
 * 一条都不含指代词，却全都依赖上文。而「是不是首轮」是**结构事实**，不需要枚举。
 * 字符串规则降级为兜底：防首轮内部的自指（「它多高」作为第一句话）。
 */
@Component
@Slf4j
public class AnswerCacheFacade {

    /**
     * 运行模式。
     *
     * <ul>
     *   <li>{@code OFF}：完全不碰缓存，行为与改造前「无缓存」一致（回归基线）</li>
     *   <li>{@code SHADOW}：照常查、照常校验、照常写，但**不把命中结果返回**，
     *       只记录「如果返回会是这条」供盲评 —— 这是上线前的安全网</li>
     *   <li>{@code ON}：正常命中即返回</li>
     * </ul>
     */
    public enum Mode { OFF, SHADOW, ON }

    /**
     * 允许进缓存的工具。没调用工具的回答（纯知识）也允许 —— 由 {@code toolsUsed.isEmpty()} 放行。
     *
     * <p><b>2026-11-10 修正 · checkSpotStatus 移出</b>：它按小时推算拥挤度，
     * 输出必然含「当前游客较多」，本来就会被答案侧 {@code looksRealtime} 100% 拦掉 ——
     * 白名单里有它等于没有，还会误导后来的人以为「实时工具也能缓存」。
     *
     * <p><b>2026-11-10 修正 · calculateTicketPrice 加入</b>：
     * 它是**纯函数** —— 输入（游客类型、人数）相同，输出永远相同，不依赖时间、天气、库存。
     * 之前不缓存它，导致 PRICE 这个 TTL 档位从来没被用过：
     * 问票价必然调这个工具，条件 C 一拦，PRICE 档形同虚设。
     *
     * <p>⚠️ <b>票价本身改变时要清缓存</b>：单价写死在 {@code ScenicTools} 里，
     * 改价必然要发版。发版后旧的 L1 条目（Redis，TTL 24h）仍在，
     * 会在一天内继续报旧价。所以改价的操作步骤里要加一步：
     * {@code redis-cli --scan --pattern 'cache:exact:*' | xargs redis-cli DEL}。
     * 更彻底的办法是把价格版本编进 key，但那要等价格从代码搬到配置再说。
     */
    static final Set<String> CACHEABLE_TOOLS =
            Set.of("searchKnowledgeBase", "recommendRoute", "calculateTicketPrice");

    private final ExactAnswerCache exactCache;
    private final SemanticCache semanticCache;
    private final EntityVerifier verifier;
    private final CacheNormalizer normalizer;
    private final CachePolicy cachePolicy;
    private final RagIndexVersion indexVersion;
    private final AgentMetrics metrics;
    private final Mode mode;

    public AnswerCacheFacade(ExactAnswerCache exactCache,
                             SemanticCache semanticCache,
                             EntityVerifier verifier,
                             CacheNormalizer normalizer,
                             CachePolicy cachePolicy,
                             RagIndexVersion indexVersion,
                             AgentMetrics metrics,
                             @Value("${cache.semantic.mode:off}") String modeName) {
        this.exactCache = exactCache;
        this.semanticCache = semanticCache;
        this.verifier = verifier;
        this.normalizer = normalizer;
        this.cachePolicy = cachePolicy;
        this.indexVersion = indexVersion;
        this.metrics = metrics;
        this.mode = parseMode(modeName);
        log.info("答案缓存 facade 就绪：mode={}，索引版本={}，可缓存工具={}",
                this.mode, indexVersion.current(), CACHEABLE_TOOLS);
        if (this.mode == Mode.SHADOW) {
            log.warn("[CACHE] SHADOW 模式：缓存照常读写但不返回结果，用于统计误命中率");
        }
    }

    // ─────────────────────────── 读 ───────────────────────────

    /**
     * 查缓存。
     *
     * @return 命中且允许返回时给出答案；SHADOW / OFF / 未命中都返回 empty
     */
    public Optional<String> lookup(CacheContext ctx) {
        if (mode == Mode.OFF) {
            // 2026-11-10：OFF 时不记 cacheMiss。
            // 缓存根本没启用，「未命中」这个说法没有意义 —— 记了只会让
            // 「缓存未命中率」这个指标虚高，看起来像缓存不工作。
            return Optional.empty();
        }
        Optional<Hit> hit = lookupInternal(ctx);
        if (hit.isEmpty()) {
            metrics.cacheMiss();
            return Optional.empty();
        }
        if (mode == Mode.SHADOW) {
            // 不返回，但把「如果返回会是什么」记下来供盲评
            log.info("[CACHE-SHADOW] query={} layer={} score={} cachedQuery={} ageHours={} "
                            + "answerHash={}",
                    abbreviate(ctx.query()), hit.get().layer(), fmt(hit.get().score()),
                    abbreviate(hit.get().cachedQuery()),
                    String.format("%.1f", hit.get().ageMillis() / 3_600_000.0),
                    Integer.toHexString(hit.get().answer().hashCode()));
            metrics.cacheShadowHit(hit.get().layer());
            metrics.cacheMiss();
            return Optional.empty();
        }
        metrics.cacheHit();
        log.info("[CACHE] 命中（layer={}, score={}, age={}h）：{}",
                hit.get().layer(), fmt(hit.get().score()),
                String.format("%.1f", hit.get().ageMillis() / 3_600_000.0),
                abbreviate(ctx.query()));
        return Optional.of(hit.get().answer());
    }

    /**
     * 内部查找：把命中的完整信息带出来，供 shadow 与排查接口使用。
     */
    Optional<Hit> lookupInternal(CacheContext ctx) {
        if (!eligible(ctx)) {
            return Optional.empty();
        }
        int version = indexVersion.current();
        String normalized = normalizer.normalize(ctx.query());
        if (normalized.isEmpty()) {
            return Optional.empty();
        }

        // ── L1：精确匹配。一次 Redis GET，通常 < 5ms ──
        long start = System.nanoTime();
        Optional<CachedAnswer> exact = exactCache.get(normalized, version);
        if (exact.isPresent()) {
            long costMs = (System.nanoTime() - start) / 1_000_000;
            metrics.cacheLayer("exact", "hit", costMs);
            CachedAnswer answer = exact.get();
            long age = ageMillis(answer.cachedAt());
            // 2026-11-10：L1 命中同样要记年龄。原先只在语义分支记，
            // 导致「命中的条目有多旧」这个分布只覆盖了一半流量，
            // TTL 分档是否合理没法完整验证。
            metrics.cacheEntryAge(age);
            return Optional.of(new Hit(answer.answer(), "exact", answer.score(),
                    answer.query(), age));
        }
        metrics.cacheLayer("exact", "miss", (System.nanoTime() - start) / 1_000_000);

        // ── L2：语义检索 + 逐条实体校验 ──
        start = System.nanoTime();
        List<CachedAnswer> candidates = semanticCache.candidates(ctx.query(), version);
        long costMs = (System.nanoTime() - start) / 1_000_000;

        for (CachedAnswer candidate : candidates) {
            if (candidate.query() == null) {
                // 历史条目没有存原始 query，无法校验实体 → 不放行
                metrics.cacheVerify("reject", "entity");
                continue;
            }
            EntityVerifier.Verdict verdict = verifier.verify(ctx.query(), candidate.query());
            if (!verdict.pass()) {
                metrics.cacheVerify("reject", verdict.reason());
                log.info("[CACHE] 语义候选被实体校验拒绝（reason={}）：{} ←→ {}",
                        verdict.reason(), abbreviate(ctx.query()), abbreviate(candidate.query()));
                continue;
            }
            metrics.cacheVerify("pass", "none");
            metrics.cacheLayer("semantic", "hit", costMs);
            metrics.cacheEntryAge(ageMillis(candidate.cachedAt()));
            return Optional.of(new Hit(candidate.answer(), "semantic",
                    candidate.score(),
                    candidate.query(), ageMillis(candidate.cachedAt())));
        }
        metrics.cacheLayer("semantic", "miss", costMs);
        return Optional.empty();
    }

    // ─────────────────────────── 写 ───────────────────────────

    /**
     * 写缓存。
     *
     * @param toolsUsed 本轮 trace 里的工具名（空列表表示没调工具）
     */
    public void store(CacheContext ctx, String answer, List<String> toolsUsed) {
        if (mode == Mode.OFF) {
            return;
        }
        if (answer == null || answer.isBlank()) {
            return;
        }
        if (!eligible(ctx)) {
            log.debug("[CACHE] 条件 A/B 不满足，跳过写入：{}", abbreviate(ctx.query()));
            return;
        }
        if (!cacheableTools(toolsUsed)) {
            log.info("[CACHE] 本轮调用了实时类工具（{}），跳过缓存写入：{}",
                    toolsUsed, abbreviate(ctx.query()));
            return;
        }

        String normalized = normalizer.normalize(ctx.query());
        if (normalized.isEmpty()) {
            return;
        }
        CachePolicy.TtlClass ttlClass = cachePolicy.classify(ctx.query(), toolsUsed);
        long ttlSeconds = cachePolicy.effectiveTtlSeconds(ttlClass, normalized);
        int version = indexVersion.current();

        CachedAnswer payload = CachedAnswer.exact(answer, ctx.query(), ttlClass.name(),
                System.currentTimeMillis());

        // L1 与 L2 用同一个 ttlSeconds —— 各算一遍是这个方案里最容易埋下的分叉
        exactCache.put(normalized, version, payload, ttlSeconds);
        semanticCache.store(ctx.query(), answer, ttlClass.name(), version, ttlSeconds);
        metrics.cacheWrite(ttlClass.name());
    }

    public boolean isEnabled() {
        return mode != Mode.OFF;
    }

    public Mode mode() {
        return mode;
    }

    public int currentIndexVersion() {
        return indexVersion.current();
    }

    /**
     * 供排查接口使用：只读，不触发任何写入。
     *
     * <p>它回答的是线上最常见的那两个问题：
     * 「为什么没命中」和「为什么命中了这一条」。
     */
    public Optional<Hit> inspect(CacheContext ctx) {
        return lookupInternal(ctx);
    }

    // ─────────────────────────── 判定 ───────────────────────────

    /**
     * 条件 A + B，外加两道字符串兜底。
     *
     * <p>兜底仍然保留，但**不再是主判据**：A 已经挡住了「非首轮」这个最大的来源，
     * 兜底只处理「首轮内部的自指」（第一句就问「它多高」）。
     */
    private boolean eligible(CacheContext ctx) {
        if (ctx == null || ctx.query() == null || ctx.query().isBlank()) {
            return false;
        }
        if (!ctx.firstTurn()) {
            return false;
        }
        if (ctx.preferenceCount() > 0) {
            return false;
        }
        if (SemanticCache.looksContextDependent(ctx.query())) {
            return false;
        }
        return !SemanticCache.looksIdentityDependent(ctx.query());
    }

    /** 条件 C：本轮工具全部可缓存（没调工具也算可缓存） */
    private boolean cacheableTools(List<String> toolsUsed) {
        if (toolsUsed == null || toolsUsed.isEmpty()) {
            return true;
        }
        for (String tool : toolsUsed) {
            if (!CACHEABLE_TOOLS.contains(tool)) {
                return false;
            }
        }
        return true;
    }

    private static long ageMillis(long cachedAt) {
        if (cachedAt <= 0) {
            return 0L;
        }
        return Math.max(0L, System.currentTimeMillis() - cachedAt);
    }

    private static Mode parseMode(String raw) {
        if (raw == null) {
            return Mode.OFF;
        }
        try {
            return Mode.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            log.warn("[CACHE] 无法识别的 mode（{}），按 OFF 处理", raw);
            return Mode.OFF;
        }
    }

    private static String fmt(double score) {
        return String.format("%.3f", score);
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        return text.length() > 30 ? text.substring(0, 30) + "..." : text;
    }

    // ─────────────────────────── 数据 ───────────────────────────

    /**
     * 本轮的缓存上下文。三个字段都由 {@code AgentLoop} 提供 ——
     * 只有它知道「这是不是首轮」「这一轮注入了多少条长期偏好」。
     *
     * @param query           用户原始问题
     * @param sessionId       会话 ID（日志归因用）
     * @param firstTurn       是否会话首轮（条件 A）
     * @param preferenceCount 本轮注入的长期偏好条数（条件 B）
     */
    public record CacheContext(String query, String sessionId,
                               boolean firstTurn, int preferenceCount) {}

    /**
     * 一次命中。
     *
     * @param layer        exact / semantic
     * @param score        相似度（精确匹配固定 1.0；语义层当前不回传，记 0）
     * @param cachedQuery  缓存里存的原始问题
     * @param ageMillis    这条缓存有多旧
     */
    public record Hit(String answer, String layer, double score, String cachedQuery, long ageMillis) {}
}
