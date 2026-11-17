package com.scenic.ai.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Agent 可观测性指标（Micrometer / Prometheus）。
 *
 * 讲这块的价值不是「我加了监控」，而是**每个指标回答什么问题**：
 *   - cache_hits / cache_misses      → 语义缓存省了多少调用、命中率多少
 *   - agent.tool.calls{failure}      → 工具稳定性（Wave 3 起带**工具名**标签，能定位到具体工具）
 *   - agent.runs(收敛/收口/超时)      → Agent 自主性是否失控
 *   - llm.route.calls{route,result}  → 主备模型健康度；`result=skipped` 是熔断是否真生效的抓手
 *   - llm.tokens{route}              → Wave 3 起按模型分账，成本可归因
 *   - http.server.requests           → Wave 3 新增，请求级 P50/P95/P99
 *   - agent.step.duration            → Wave 3 新增，延迟出在第几步、是模型还是工具
 *   - degrade{type}                  → 静默降级发生了几次
 *   - rate_limit.rejected            → Wave 3 新增，被限流挡掉的请求量
 */
@Component
public class AgentMetrics {

    private final Counter agentRuns;
    private final Counter agentRunsConverged;
    private final Counter agentRunsAborted;
    private final Counter cacheHits;
    private final Counter cacheMisses;
    private final Counter memoryWrites;
    private final Counter memoryRecalls;
    private final MeterRegistry registry;

    public AgentMetrics(MeterRegistry registry) {
        this.registry = registry;
        agentRuns = Counter.builder("scenic.agent.runs")
                .description("Agent 循环总次数").register(registry);
        agentRunsConverged = Counter.builder("scenic.agent.runs.converged")
                .description("正常收敛的次数").register(registry);
        agentRunsAborted = Counter.builder("scenic.agent.runs.aborted")
                .description("因步数上限/超时被强制收口的次数").register(registry);
        cacheHits = Counter.builder("scenic.cache.hits")
                .description("语义缓存命中次数").register(registry);
        cacheMisses = Counter.builder("scenic.cache.misses")
                .description("语义缓存未命中次数").register(registry);
        memoryWrites = Counter.builder("scenic.memory.writes")
                .description("长期记忆写入次数").register(registry);
        memoryRecalls = Counter.builder("scenic.memory.recalls")
                .description("长期记忆召回次数（有召回到内容）").register(registry);
    }

    // ───────────────────────── 模型路由 ─────────────────────────

    /** 模型路由结果（带 route 标签，用于对比主/备模型的健康状况与延迟） */
    public void routeSucceeded(String route, long durationMillis) {
        registry.counter("scenic.llm.route.calls", "route", route, "result", "success").increment();
        registry.timer("scenic.llm.route.duration", "route", route)
                .record(durationMillis, TimeUnit.MILLISECONDS);
    }

    public void routeFailed(String route) {
        registry.counter("scenic.llm.route.calls", "route", route, "result", "failure").increment();
    }

    /**
     * Wave 1 · 熔断跳过：该 route 处于 OPEN 或半开限流状态，本次请求**根本没有调用它**。
     * 这个指标是判断「熔断是否真的生效」的抓手 —— 若它恒为 0，说明熔断形同虚设。
     */
    public void routeSkipped(String route) {
        registry.counter("scenic.llm.route.calls", "route", route, "result", "skipped").increment();
    }

    /**
     * 2026-11-11（缺陷 22）· 跳过原因分布。
     *
     * <p>原来只有「跳过总数」，看不出是**依赖真的坏了**还是**半开名额配少了**。
     * 这两个原因的处理方式完全相反：
     *
     * <ul>
     *   <li>{@code reason=open} —— 依赖确实不可用，等它自己恢复，不用管</li>
     *   <li>{@code reason=half_open_saturated} —— 依赖可能已经好了，
     *       只是 5 个探针许可不够用。这时候该调大
     *       {@code permittedNumberOfCallsInHalfOpenState} 或
     *       {@code half-open-wait-ms}，而不是干等</li>
     * </ul>
     *
     * <p>用一个**独立指标名**而不是给 {@code route.calls} 加 reason 标签：
     * 那个指标被成功/失败共用，标签集合必须保持一致，否则同一 metric family
     * 下会出现不同维度组合，Grafana 查询容易踩坑。
     */
    public void routeSkipped(String route, String reason) {
        routeSkipped(route);
        registry.counter("scenic.llm.route.skip.reason",
                "route", safeTag(route), "reason", safeTag(reason)).increment();
    }

    /**
     * 2026-11-11（缺陷 21）· 流式首字延迟（TTFT）分布。
     *
     * <p><b>为什么只观测、不参与熔断</b>：熔断器是同步/流式共用的，
     * 只有一个 {@code slowCallDurationThreshold}。而两条路径的正常范围差两个数量级：
     * 流式 TTFT 0.2~0.8s，同步总时长 5~25s。同一个阈值不可能对两边都合理。
     *
     * <p>要真正分开，必须拆成两个 breaker —— 但那会破坏「同步/流式共享故障状态」：
     * 主模型挂了，一条路径熔断了、另一条还在傻打，故障被放大。
     * 那是 D15 花大力气解决的问题，不能为了慢调用检测把它换回去。
     *
     * <p>所以先把它变成**可见的**：有了这条分布，就能回答
     * 「TTFT 到底多少算异常」「有多少比例的请求 TTFT 超过 5 秒」，
     * 再决定要不要为此单独拆一个 breaker。
     */
    public void routeTtft(String route, long ttftMillis) {
        registry.summary("scenic.llm.route.ttft", "route", safeTag(route), "unit", "ms")
                .record(ttftMillis);
    }

    // ───────────────────────── token 与成本 ─────────────────────────

    /**
     * Wave 3 · token 用量（带 route 标签）。
     * 由 {@code RoutedChatModel} 打点 —— 只有它知道这次回答实际由哪个候选产出，
     * 因此成本可以按模型归因（flash 与 pro 的单价不同）。
     */
    public void tokens(Integer input, Integer output, String route) {
        if (input != null) {
            registry.counter("scenic.llm.tokens.input", "route", route).increment(input);
        }
        if (output != null) {
            registry.counter("scenic.llm.tokens.output", "route", route).increment(output);
        }
    }

    /**
     * 2026-11-04 · LLM 调用成本（元）。
     *
     * <p>只在 Prometheus 里采 token 数是不够的 —— 「花了多少钱」是运营最关心的指标。
     * 这里把按 route 归因的单次调用成本也采下来，Grafana 可以直接 sum 出总成本。
     * 单价来自配置（不同模型不同价），计算逻辑在调用方。
     */
    public void cost(String route, int inputTokens, int outputTokens) {
        double inPrice = pricePer1kInput(route);
        double outPrice = pricePer1kOutput(route);
        double cny = inputTokens / 1000.0 * inPrice + outputTokens / 1000.0 * outPrice;
        if (cny > 0) {
            registry.counter("scenic.llm.cost", "route", route).increment(cny);
        }
    }

    /** 按 route 猜单价（元/千 token）。flash 便宜、pro 贵；未知 route 按 pro 算（保守） */
    private double pricePer1kInput(String route) {
        return route != null && route.contains("flash") ? 0.001 : 0.004;
    }

    private double pricePer1kOutput(String route) {
        return route != null && route.contains("flash") ? 0.002 : 0.012;
    }

    /**
     * 2026-11-04 · 语义缓存节省的成本（元）。
     *
     * <p>缓存命中时跳过整条 Agent 链路（检索+工具+模型），节省额按
     * 「命中次数 × 单次平均模型成本」保守估算。这个指标是证明缓存价值的直接抓手。
     */
    public void cacheSaving(double cny) {
        if (cny > 0) {
            registry.counter("scenic.cache.saving", "unit", "cny").increment(cny);
        }
    }

    /**
     * 2026-10-29（D33）· 流式路径的**估算** token（厂商不返回 usage 时的兜底）。
     *
     * <p>刻意用**独立的指标名**而不是给 {@code scenic.llm.tokens.*} 加标签：
     * 同一个指标名混两种标签集，Prometheus 查询会变得很难写（要处处 {@code sum without(estimated)}），
     * 而且容易被误读成「真实用量」。分开之后，「缺口有多大」一眼可见 —— 这比数字好看重要。
     */
    public void tokensEstimated(Integer input, Integer output, String route) {
        if (input != null) {
            registry.counter("scenic.llm.tokens.estimated.input", "route", route).increment(input);
        }
        if (output != null) {
            registry.counter("scenic.llm.tokens.estimated.output", "route", route).increment(output);
        }
    }

    // ───────────────────────── 工具 ─────────────────────────

    /** Wave 3 · 工具调用（带工具名标签，可定位到具体是哪个工具不健康） */
    public void toolCalled(String toolName) {
        registry.counter("scenic.agent.tool.calls", "tool", safeTag(toolName)).increment();
    }

    public void toolFailed(String toolName) {
        registry.counter("scenic.agent.tool.failures", "tool", safeTag(toolName)).increment();
    }

    /**
     * 2026-11-09（缺陷 8 / R15）· 工具线程「超时后被取消，却还活着」的残留时长。
     *
     * <p><b>为什么必须有这个数</b>：{@code future.cancel(true)} 只是把中断标志置 1，
     * 线程理不理会取决于工具实现。JDBC 的 socket read、某些 native 调用都不响应中断 ——
     * 于是「方法已经返回超时错误、模型已经进入下一步」的同时，
     * 那个线程仍然卡在池子里占着槽位。整个过程**没有任何日志**。
     *
     * <p>池子只有 16 个槽。16 个这样的工具同时在跑，整个工具层就瘫了，
     * 而模型看到的只是清一色的「执行超时」—— 缺失的这一层观测让泄漏永远查不出来。
     *
     * <p>记录口径：从「调用方放弃等待」到「线程真正结束」的毫秒数。
     */
    public void toolOrphaned(String toolName, long livedMillis) {
        registry.summary("scenic.agent.tool.orphan_threads",
                        "tool", safeTag(toolName), "unit", "ms")
                .record(livedMillis);
    }

    /** 2026-11-09（缺陷 9）· 池满导致的快速拒绝（AbortPolicy）。这是「背压」的显式信号。 */
    public void toolRejected(String toolName) {
        registry.counter("scenic.agent.tool.rejected", "tool", safeTag(toolName)).increment();
    }

    /**
     * 2026-11-09（缺陷 7）· RAG 检索的「检索了几条 / 注入了几条」。
     *
     * <p><b>为什么线上要看这个</b>：{@code HybridRetriever.buildPromptContext}
     * 已经把 {@code (text, injected, retrieved)} 都返回了，但生产路径只取 text ——
     * 线上日志只有「命中 2371 字」，看不到「检索 5 条、注入 4 条」。
     *
     * <p>后果：下次配置漂移（比如 top-k 改成 8 但预算没跟上），
     * **评测能发现，线上毫无信号**。而上一轮修的正是「静默不一致」。
     *
     * <p>用 DistributionSummary 而不是 Counter：要的是分布（平均、最大），
     * 「注入条数一直等于 5」本身就是配置健康的证据。
     */
    public void ragContext(int injected, int retrieved) {
        registry.summary("scenic.rag.injected_chunks", "unit", "chunks").record(injected);
        registry.summary("scenic.rag.retrieved_chunks", "unit", "chunks").record(retrieved);
    }

    /**
     * 2026-11-17 · 低置信度拒答：检索到了东西，但都不可信，于是不给模型。
     *
     * <p>这是「拒答能力」唯一的线上信号。它和 {@code scenic.rag.retrieved_chunks=0}
     * （一条都没检索到）是两种不同的情况，要分开看：
     * <ul>
     *   <li>检索为 0 → 知识库里真的没有；</li>
     *   <li>检索有、但被判低置信度 → 有相似的字面内容，但语义不相关。
     *       这个数异常高，说明 top-k / 阈值 / 切片质量有问题，不是「用户问得太偏」。</li>
     * </ul>
     * 与 {@code scenic.rag.injected_chunks} 一起算，就是拒答率。
     */
    public void ragLowConfidence() {
        registry.counter("scenic.rag.low_confidence").increment();
    }

    // ───────────────────────── HTTP / 请求级 ─────────────────────────

    /**
     * Wave 3 · HTTP 请求延迟直方图。
     * uri 使用**路由模板**（如 {@code /api/conversations/{id}}）而非原始路径，
     * 否则每条带 ID 的 URL 都会生成一个时间序列，标签基数会爆炸。
     */
    public void httpRequest(String method, String uri, int status, long durationMillis) {
        Timer.builder("scenic.http.server.requests")
                .description("HTTP 请求延迟（按端点与状态码，用于 P50/P95/P99）")
                .tag("method", method)
                .tag("uri", uri)
                .tag("status", String.valueOf(status))
                // histogram 供 Prometheus 侧算任意分位；
                // publishPercentiles 让 Java 侧（成本/延迟台账接口）能直接读 P50/P95/P99
                .publishPercentileHistogram()
                .publishPercentiles(0.5, 0.95, 0.99)
                .minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry)
                .record(durationMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Wave 3 · Agent 单步耗时。
     * phase = model（模型调用）/ tool（工具执行）；step = 第几步（1..maxSteps，基数很小）。
     * 回答的问题：整轮延迟到底耗在哪一步、是模型慢还是工具慢。
     */
    public void agentStep(long step, String phase, long durationMillis) {
        Timer.builder("scenic.agent.step.duration")
                .description("Agent 单步耗时（按阶段与步序）")
                .tag("phase", phase)
                .tag("step", String.valueOf(step))
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofSeconds(60))
                .register(registry)
                .record(durationMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * Wave 6 · 语义路由决策：本次请求被判为「简单（走快模型）」还是「复杂（优先强模型）」。
     * 用于验证按复杂度分流是否真的生效、成本结构是否随之变化。
     */
    public void routeDecision(boolean complex) {
        registry.counter("scenic.route.decision", "tier", complex ? "strong" : "fast").increment();
    }

    /** Wave 3 · 限流拒绝量（dimension = visitor / ip） */
    public void rateLimitRejected(String dimension) {
        registry.counter("scenic.rate_limit.rejected", "dimension", safeTag(dimension)).increment();
    }

    // ───────────────────── 请求分流（2026-11-14 分层分流） ─────────────────────

    /**
     * 分层分流的决策分布：DIRECT / FIXED_SHOW_TIME / FIXED_WEATHER / AGENT。
     *
     * <p>这是回答「分流到底有没有效果」的第一个数字：如果 AGENT 占比 95%，
     * 说明规则太窄（漏判多）；如果 DIRECT+FIXED 占比过高，要怀疑规则太宽（错判风险）。
     * 两个方向都要看，单看「快路径命中数」会掩盖错判。
     *
     * <p><b>与 {@link #routeDecision(boolean)} 的区别</b>：那个是「选哪个模型」
     * （fast/strong），这个是「要不要走 Agent 循环」。两件事发生在不同层，
     * 指标名刻意用 dispatch 而不是 route，避免混在一起看。
     */
    public void routeDispatched(String decision) {
        registry.counter("scenic.dispatch.decisions",
                "decision", safeTag(decision)).increment();
    }

    // ───────────────────────── 降级与记忆 ─────────────────────────

    /**
     * Wave 1 · 降级打点：记录「优雅降级」发生的次数，让静默兜底变得可观测。
     * type：cache / memory / retrieval / rerank / tool / model / model_all_failed
     *       / ingest_write / ingest_cleanup / delegation_limit / dispatch_fast_path
     *
     * <p>{@code dispatch_fast_path}（2026-11-15）：分层分流的快路径执行失败、回落到 Agent。
     * 这条计数长期为 0 是好事；一旦出现峰值，说明工具侧不稳定，或者规则抽错了参数
     * （例如抽到一个不存在的演出名）。它和 {@code tool} 要分开看 ——
     * 后者是 Agent 循环里的工具失败，前者是「优化层没成」。
     */
    public void degrade(String type) {
        registry.counter("scenic.degrade", "type", type).increment();
    }

    public void runStarted() {
        agentRuns.increment();
    }

    public void runConverged() {
        agentRunsConverged.increment();
    }

    public void runAborted() {
        agentRunsAborted.increment();
    }

    /**
     * 2026-11-10（缺陷 14 / 15）· **请求级**失败。
     *
     * <h3>为什么必须和调用级分开看</h3>
     * 现有的 {@code scenic.llm.route.calls{result=failure}} 是**调用级** ——
     * 一次模型调用失败就 +1。而一次用户请求最多包含 6 次模型调用
     * （{@code max-steps: 6}），于是两者会彻底分叉：
     *
     * <pre>
     * 场景：主模型全挂、每次都用 fallback 救回来
     *
     *   用户视角     6 次请求全部成功        （失败率 0%）
     *   调用级指标   6 次失败 / 6 次调用      （失败率 100%）
     * </pre>
     *
     * <p>这两个数都是真的，但它们回答的是不同问题：
     * <ul>
     *   <li>{@code route.calls{result=failure}}：**模型自身**健康吗？（用来决定熔断）</li>
     *   <li>{@code runs.failed / runs}：**用户**感知到的失败是多少？（用来决定告警）</li>
     * </ul>
     *
     * <p>只有调用级时，运维看到 100% 会以为「服务全挂了」，实际上用户毫无感知；
     * 反过来只有请求级时，会漏掉「一直在降级、成本翻倍」这件事。
     * 两个数必须并列。
     */
    public void runFailed() {
        // 用 builder 而不是 counter(name, "description", ...) ——
        // 后者会把 "description" 当成一个 tag，指标名后面会多出一条无意义的维度
        Counter.builder("scenic.agent.runs.failed")
                .description("用户感知到的失败（整轮没有任何模型能给出回答）")
                .register(registry)
                .increment();
    }

    public void cacheHit() {
        cacheHits.increment();
    }

    public void cacheMiss() {
        cacheMisses.increment();
    }

    // ─────────────────── 缓存分层（2026-11-10 重构新增） ───────────────────

    /**
     * 分层命中与耗时。回答「L1 挡住了多少、L2 又命中多少、各自多快」。
     *
     * <p>没有这个指标时，只能看到「总命中率」，无法判断改造是否真的生效 ——
     * L1 命中率上不去，说明归一化或 key 设计有问题；L2 命中率高但 L1 低，
     * 说明用户问法比预想的更分散。
     */
    public void cacheLayer(String layer, String result, long durationMs) {
        registry.counter("scenic.cache.layer", "layer", safeTag(layer), "result", result).increment();
        registry.timer("scenic.cache.hit.duration", "layer", safeTag(layer))
                .record(durationMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 实体校验结果。{@code reason} 是拒绝的那个维度（entity / topic / number / people）。
     *
     * <p>这个指标是「词典够不够用」的唯一信号：
     * 如果 {@code reason=entity} 的拒绝量异常高，说明景点词典漏词；
     * 如果几乎没有 reject，反而说明校验没在起作用（或者候选本来就少）。
     */
    public void cacheVerify(String result, String reason) {
        registry.counter("scenic.cache.verify",
                "result", safeTag(result), "reason", safeTag(reason)).increment();
    }

    /** 命中条目有多旧。TTL 分档是否合理，看这个分布就知道 */
    public void cacheEntryAge(long ageMillis) {
        registry.summary("scenic.cache.entry.age", "unit", "ms").record(ageMillis);
    }

    /** 写入档位分布：FACT / PRICE / ROUTE 各占多少，用来判断 TTL 策略是否符合预期 */
    public void cacheWrite(String ttlClass) {
        registry.counter("scenic.cache.write", "ttl_class", safeTag(ttlClass)).increment();
    }

    /** SHADOW 模式命中（不返回结果，只统计「如果返回会命中几次」） */
    public void cacheShadowHit(String layer) {
        registry.counter("scenic.cache.shadow.hits", "layer", safeTag(layer)).increment();
    }

    public void memoryWritten() {
        memoryWrites.increment();
    }

    public void memoryRecalled(int count) {
        if (count > 0) {
            memoryRecalls.increment();
        }
    }

    /** 标签值不能为 null，否则 Micrometer 会抛异常 */
    private String safeTag(String value) {
        return (value == null || value.isBlank()) ? "unknown" : value;
    }
}
