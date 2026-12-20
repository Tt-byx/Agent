package com.scenic.ai.config;

import com.scenic.ai.observability.AgentMetrics;
import com.scenic.ai.gateway.route.ModelRoute;
import com.scenic.ai.gateway.route.RetryPolicy;
import com.scenic.ai.gateway.route.RoutedChatModel;
import com.scenic.ai.gateway.route.RoutedStreamingChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * LangChain4j 装配：大模型客户端（同步 + 流式两条路径，共享同一批熔断器）。
 *
 * 模型走 OpenAI 兼容协议，替换 base-url / chat-model 即可切到 MiMo / DeepSeek / 百炼。
 * 密钥不写进仓库：来自环境变量或 application-local.yml（见 application.yml 的注释）。
 */
@Configuration
@Slf4j
public class LangChain4jConfig {

    @Value("${llm.base-url}")
    private String baseUrl;

    @Value("${llm.api-key:}")
    private String apiKey;

    @Value("${llm.chat-model}")
    private String chatModelName;

    @Value("${llm.temperature:0.7}")
    private Double temperature;

    /**
     * 推理档位（OpenAI 兼容的 reasoning_effort：low / medium / high / none）。
     *
     * <p>2026-12-11 新增，原因是实测出来的：本机网关的 flash 模型默认做长推理，
     * 一个「订票 + 订餐 + 找厕所」的请求单步就要 60 秒，而其中工具总耗时不到 1 秒。
     * 直接调网关对比同一句话：默认 17.2s（推理 token 288）、low 3.1s、none 3.1s（推理归零）。
     *
     * <p>默认 {@code low} 而不是 {@code none}：多工具场景保留一点推理，模型挑工具更稳；
     * 置空字符串或改成 none 都是可选旋钮（见 application.yml 的说明）。
     */
    @Value("${llm.reasoning-effort:low}")
    private String reasoningEffort;

    /** 空值返回 null：builder 只在非 null 时才把档位写进请求体（空串会让网关 400） */
    private String reasoningEffortOrNull() {
        return reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort;
    }

    @Value("${llm.max-tokens:1024}")
    private Integer maxTokens;

    @Value("${llm.timeout-seconds:60}")
    private Long timeoutSeconds;

    @Value("${llm.max-retries:2}")
    private Integer maxRetries;

    /** Wave 5 · 流式整体等待上限（单次模型调用的硬超时，防止流卡住不返回） */
    @Value("${llm.stream-wait-timeout-seconds:180}")
    private long streamWaitTimeoutSeconds;

    // Wave 1 · 熔断参数
    /**
     * 2026-11-10（缺陷 16）· 窗口类型。
     *
     * <p><b>原先是 COUNT_BASED，这对景区是错的选择。</b>
     * COUNT_BASED 的窗口是环形缓冲区，只在新调用进来时滚动，
     * **不随时间流逝而变空**。推演：
     *
     * <pre>
     * 14:00  连续 5 次失败 → 窗口 [F,F,F,F,F] → 熔断打开
     * 14:00  30 秒后半开，2 次成功 → 关闭，但窗口里那 5 个 F 还在
     * 17:00  三小时没人用，服务早就恢复了
     *        第一个请求碰巧失败 → [F,F,F,F,F,S,S,S,S,F] → 60% ≥ 50% → 又打开
     * </pre>
     *
     * <p>也就是说：三小时前的一次故障，会因为「中间没人调用」而一直留在窗口里。
     * 景区是典型的「白天高峰、晚上几乎没流量」，这个坑一定会踩到。
     * TIME_BASED 让旧调用随时间自然移出窗口，代价是极低流量下凑不够
     * minimumNumberOfCalls、熔断不生效 —— 那反而是安全的默认。
     */
    @Value("${llm.circuit-breaker.sliding-window-type:TIME_BASED}")
    private String cbSlidingWindowType;

    /** TIME_BASED 时单位是**秒**；COUNT_BASED 时是**次数** */
    @Value("${llm.circuit-breaker.sliding-window-size:60}")
    private int cbSlidingWindowSize;

    /**
     * 2026-11-10（缺陷 15）· 5 → 20。
     *
     * <p>5 太小了：一次 5 步的请求 + 一次降级成功就能凑满窗口，
     * 样本量根本不足以判断「模型是否真的不可用」。
     * 一次网络抖动、一个超长上下文触发的 400，都可能凑够 5 次。
     *
     * <p>20 次的代价是「真故障时熔断打开得慢一点」，
     * 但这期间请求会照常被 fallback 接住，用户几乎无感；
     * 而误熔断的代价是整个候选被跳过 20~30 秒，影响面更大。
     */
    @Value("${llm.circuit-breaker.minimum-number-of-calls:20}")
    private int cbMinimumCalls;

    @Value("${llm.circuit-breaker.failure-rate-threshold:50}")
    private float cbFailureRateThreshold;

    /** 2026-11-10（缺陷 17）· 30 → 20：TIME_BASED + 半开 5 次之后，恢复可以更快 */
    @Value("${llm.circuit-breaker.wait-duration-seconds:20}")
    private long cbWaitSeconds;

    /**
     * 2026-11-11（缺陷 19）· 主备**错峰恢复**。
     *
     * <p>主备现在是同一个模型（deepseek-flash，见 R9），故障同源：
     * 主模型挂了备模型必然一起挂 → 同时打开 → 20 秒后又**同时**进入半开 →
     * 两条路由各只放 5 个探针 → 降级链路在恢复窗口里完全失效，
     * 因为两条路都在「试探」而不是「服务」。
     *
     * <p>让 fallback 的打开时长比 primary 长（默认 40s 对 20s），
     * 就能保证任何时刻最多只有一条路由处于半开：等 primary 探完，
     * fallback 已经关闭了，用户最多是「降级到备用」，不会报错。
     *
     * <p><b>这只是缓解，不是 R9 的替代</b>：真正的解法是换成不同厂商的备用模型，
     * 让故障不同源。但在那之前，错峰能把恢复期的失败率从 90% 降下来。
     */
    @Value("${llm.circuit-breaker.fallback-wait-duration-seconds:40}")
    private long cbFallbackWaitSeconds;

    /**
     * 2026-11-11（缺陷 18）· 半开期「排队等许可」的上限。
     *
     * <p>熔断器在半开态只发 {@code half-open-calls} 个许可，之后一律拒绝，
     * 且**被拒的请求不排队**。低并发 RPC 下这没问题（5 个探针够用），
     * 但 chat 的一个许可要占用一整个回答的时长（10~20 秒），
     * 5 个许可在 100 并发下就是 95% 的拒绝率。
     *
     * <p>1500ms 是折中：足以让大部分请求熬到前一批探针结束，
     * 又不至于把调用线程占太久（AgentLoop 的整轮预算 120 秒，1.5 秒可忽略）。
     * 设为 0 则退回「立刻拒绝」的老行为。
     */
    @Value("${llm.circuit-breaker.half-open-wait-ms:1500}")
    private long cbHalfOpenWaitMs;

    /**
     * 2026-11-10（缺陷 17c）· 2 → 5。
     *
     * <p>半开只放 2 次，配合 50% 阈值 = 「两次里失败一次就重新打开 30 秒」。
     * 对 LLM API 这种偶发 500 很常见的依赖，一次瞬时抖动就多等半分钟。
     * 5 次能让 1 次抖动被稀释到 20%，低于阈值，探针通过。
     */
    @Value("${llm.circuit-breaker.half-open-calls:5}")
    private int cbHalfOpenCalls;

    /**
     * 2026-10-29（D28）· 慢调用也算故障。
     *
     * <p>只按失败率熔断会漏掉 LLM 最典型的故障模式：**变慢**。
     * 正常 2 秒、故障 30 秒，但状态码仍是 200 —— 失败率 0%，熔断器永远不打开，
     * 每个用户都白等 30 秒。这比直接报错更糟：报错至少能快速降级。
     *
     * <p><b>2026-11-10（缺陷 17b）· 40 → 20，并且改为按 TTFT 度量</b>：
     * 原先 40 秒这个数是按「同步调用的总时长」定的，对同步路径合理。
     * 但流式路径的 {@code invokeOnce} 是**等整个流结束**才返回的，
     * 所以它度量的是「从发起到最后一个 token」的总时长 ——
     * 而 deepseek-flash 的推理 token 占输出大头，一条长回答跑 45 秒完全正常。
     * 结果是「模型很健康，只是回答长」也可能把熔断器打开。
     *
     * <p>正确的健康信号是 **TTFT（首字延迟）**：首字慢说明服务拥塞，
     * 总时长长只说明回答长。现在流式路径由 {@code RouteExecutor.TimedRouteCall}
     * 上报首字时刻，熔断器按 TTFT 记时长（见 {@code RoutedStreamingChatModel}）。
     *
     * <p><b>2026-11-11（缺陷 21 修正）· 20 → 45，并且承认流式这一半没有真正修好</b>：
     * 上一版把阈值压到 20 秒是按 TTFT 的正常值（0.2~0.8s）算的，但**这个 breaker
     * 是同步和流式共用的**，于是同一个 20 秒对两条路径意味着完全不同的事：
     *
     * <pre>
     * 流式  TTFT 0.2~0.8s  → 阈值 20s 等于永远不触发（D28 想解决的「变慢」，在主流式路径上没生效）
     * 同步  总时长 5~25s   → 阈值 20s 约等于正常值，复杂问题频繁被判慢调用
     *        高峰期 80% 请求都是复杂问题 → 慢调用率 80% → 因为「系统很忙」而熔断
     * </pre>
     *
     * <p>「忙」被判成「坏」，是慢调用熔断最容易走偏的地方 ——
     * 对 chat 用户来说，等 25 秒拿到答案，比立刻收到「服务不可用」要好。
     *
     * <p>所以先把**会错杀的那一半**修掉：45 秒（正常 5~25s 的约 2 倍余量）。
     * 流式那一半没有用第二个阈值，因为拆 breaker 会破坏「同步/流式共享故障状态」
     * （D15 的核心设计：主模型挂了，两条路径要一起跳过，否则故障被放大）。
     * 代价是流式没有慢调用熔断，只保留 TTFT 的**观测**（{@code scenic.llm.route.ttft}），
     * 等到有足够数据再决定要不要为它单独拆一个 breaker。
     */
    @Value("${llm.circuit-breaker.slow-call-duration-seconds:45}")
    private long cbSlowCallSeconds;

    @Value("${llm.circuit-breaker.slow-call-rate-threshold:80}")
    private float cbSlowCallRateThreshold;

    @Value("${llm.fallback.enabled:true}")
    private boolean fallbackEnabled;

    @Value("${llm.fallback.base-url:https://api.deepseek.com/v1}")
    private String fallbackBaseUrl;

    @Value("${llm.fallback.api-key:${SCENIC_FALLBACK_API_KEY:}}")
    private String fallbackApiKey;

    @Value("${llm.fallback.model:deepseek-v4-pro}")
    private String fallbackModel;

    // ───────────────────────── 同步路径（/api/chat） ─────────────────────────

    @Bean
    public ChatModel chatModel(AgentMetrics metrics, RetryPolicy retryPolicy,
                               CircuitBreakerRegistry circuitBreakerRegistry) {
        warnIfKeyMissing();

        // P8 · 主备路由：DeepSeek 同厂商双档 —— 主 flash（快、省），备 pro（更强）。
        // 主模型异常时自动切备，保可用性优先；硅基流动的 key 只用于 embedding/rerank，不做对话。
        // 2026-10-29（D02）：档位改为**显式声明**。原实现靠「候选名含 pro」判断强弱，
        // 而默认配置下主备都是 deepseek-v4-pro —— 两条都被判为强模型，排序结果与配置顺序一致，
        // 语义路由从未生效。现在 tier 写在这里，装配期还会校验档位是否真的分得开。
        // 2026-10-29（D15）：候选类型统一为 ModelRoute<ChatModel>，与流式路径共用一份定义。
        List<ModelRoute<ChatModel>> routes = new ArrayList<>();
        String primaryName = "primary:" + chatModelName;
        routes.add(new ModelRoute<>(
                primaryName,
                ModelRoute.Tier.FAST,
                OpenAiChatModel.builder()
                        .baseUrl(baseUrl)
                        .apiKey(effectiveApiKey())
                        .modelName(chatModelName)
                        .temperature(temperature)
                        .maxTokens(maxTokens)
                    // 2026-12-11 · 推理档位：本机网关 flash 默认长推理，单步实测 60s → low 档秒级
                    .reasoningEffort(reasoningEffortOrNull())
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        // Wave 1：关闭内置「无差别重试」，改由 RetryPolicy 按错误类型分级重试
                        .maxRetries(0)
                        .logRequests(false)
                        .logResponses(false)
                        .build(),
                circuitBreakerRegistry.circuitBreaker(primaryName)));

        if (fallbackEnabled && fallbackApiKey != null && !fallbackApiKey.isBlank()) {
            String fallbackName = "fallback:" + fallbackModel;
            routes.add(new ModelRoute<>(
                    fallbackName,
                    ModelRoute.Tier.STRONG,
                    OpenAiChatModel.builder()
                            .baseUrl(fallbackBaseUrl)
                            .apiKey(fallbackApiKey)
                            .modelName(fallbackModel)
                            .temperature(temperature)
                            .maxTokens(maxTokens)
                    // 2026-12-11 · 推理档位：本机网关 flash 默认长推理，单步实测 60s → low 档秒级
                    .reasoningEffort(reasoningEffortOrNull())
                            .timeout(Duration.ofSeconds(timeoutSeconds))
                            .maxRetries(0)
                            .logRequests(false)
                            .logResponses(false)
                            .build(),
                    circuitBreakerRegistry.circuitBreaker(fallbackName)));
            log.info("[ROUTE] 已启用备用模型：{} @ {}", fallbackModel, fallbackBaseUrl);
        } else {
            log.warn("[ROUTE] 未配置备用模型（llm.fallback.api-key 为空），主模型故障时将直接报错");
        }

        warnIfRoutingDegraded(routes, chatModelName, fallbackModel);

        log.info("[ROUTE] 熔断参数：窗口 {} 次 / 最少样本 {} 次 / 失败率阈值 {}% / "
                        + "慢调用 {}s 以上且占比 {}% / 打开 {}s / 半开放行 {} 次",
                cbSlidingWindowSize, cbMinimumCalls, cbFailureRateThreshold,
                cbSlowCallSeconds, cbSlowCallRateThreshold, cbWaitSeconds, cbHalfOpenCalls);

        return new RoutedChatModel(routes, metrics, retryPolicy, cbHalfOpenWaitMs);
    }

    // ───────────────────────── 流式路径（/api/chat/stream，Wave 5） ─────────────────────────

    /**
     * Wave 5 · 流式模型（SSE 用）。
     *
     * 与同步路径**共享同一批熔断器**（同一个 Registry、同样的候选名）：
     * 主模型故障时，无论请求走哪条路径都会被跳过，健康状态是一致的 ——
     * 这是「两条路径并存」而不是「用体验换可靠性」的关键。
     *
     * 用 {@link OpenAiStreamingChatModel} 而不是给同步模型套壳：
     * 只有真正的流式客户端才能把首字延迟（TTFT）前移到「模型吐出第一个 token」的时刻。
     */
    @Bean
    public StreamingChatModel streamingChatModel(AgentMetrics metrics, RetryPolicy retryPolicy,
                                                 CircuitBreakerRegistry circuitBreakerRegistry) {
        // 2026-10-29（D15）：与同步路径共用 ModelRoute，档位也保持一致
        List<ModelRoute<StreamingChatModel>> routes = new ArrayList<>();

        String primaryName = "primary:" + chatModelName;
        routes.add(new ModelRoute<>(
                primaryName,
                ModelRoute.Tier.FAST,
                OpenAiStreamingChatModel.builder()
                        .baseUrl(baseUrl)
                        .apiKey(effectiveApiKey())
                        .modelName(chatModelName)
                        .temperature(temperature)
                        .maxTokens(maxTokens)
                    // 2026-12-11 · 推理档位：本机网关 flash 默认长推理，单步实测 60s → low 档秒级
                    .reasoningEffort(reasoningEffortOrNull())
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        .logRequests(false)
                        .logResponses(false)
                        .build(),
                circuitBreakerRegistry.circuitBreaker(primaryName)));

        if (fallbackEnabled && fallbackApiKey != null && !fallbackApiKey.isBlank()) {
            String fallbackName = "fallback:" + fallbackModel;
            routes.add(new ModelRoute<>(
                    fallbackName,
                    ModelRoute.Tier.STRONG,
                    OpenAiStreamingChatModel.builder()
                            .baseUrl(fallbackBaseUrl)
                            .apiKey(fallbackApiKey)
                            .modelName(fallbackModel)
                            .temperature(temperature)
                            .maxTokens(maxTokens)
                    // 2026-12-11 · 推理档位：本机网关 flash 默认长推理，单步实测 60s → low 档秒级
                    .reasoningEffort(reasoningEffortOrNull())
                            .timeout(Duration.ofSeconds(timeoutSeconds))
                            .logRequests(false)
                            .logResponses(false)
                            .build(),
                    circuitBreakerRegistry.circuitBreaker(fallbackName)));
        }

        return new RoutedStreamingChatModel(routes, metrics, retryPolicy,
                streamWaitTimeoutSeconds, cbHalfOpenWaitMs);
    }

    // ───────────────────────── 共享的熔断器注册表 ─────────────────────────

    /**
     * Wave 1 建立、Wave 5 提升为 Bean · 熔断器注册表。
     *
     * 提升为 Bean 的原因：**同步与流式两条路径必须共享同一批熔断器**。
     * 如果各自 new 一个 Registry，主模型故障时会出现「同步路径已熔断、流式路径还在傻打它」的割裂状态。
     */
    @Bean
    public CircuitBreakerRegistry circuitBreakerRegistry() {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(buildConfig(cbWaitSeconds));

        // 2026-11-11（缺陷 19）· 主备错峰恢复。
        //
        // 预先把 fallback 的熔断器注册进去，用更长的打开时长。
        // circuitBreaker(name, config) 的语义是「按名取，取不到才用传入的 config 创建」，
        // 所以后面 chatModel() / streamingChatModel() 直接 circuitBreaker(fallbackName)
        // 拿到的就是这一个，不需要把 config 传来传去。
        if (fallbackEnabled) {
            String fallbackName = "fallback:" + fallbackModel;
            registry.circuitBreaker(fallbackName,
                    buildConfig(Math.max(cbWaitSeconds + 1, cbFallbackWaitSeconds)));
            log.info("[ROUTE] 主备错峰恢复：primary 打开 {}s / fallback 打开 {}s —— "
                            + "保证任何时刻最多只有一条路由处于半开",
                    cbWaitSeconds, Math.max(cbWaitSeconds + 1, cbFallbackWaitSeconds));
        }

        log.info("[ROUTE] 熔断配置：{} 窗口 {}{} / 最少样本 {} 次 / 失败率 {}% / "
                        + "慢调用 {}s 以上且占比 {}% / 半开放行 {} 次 / 半开排队等 {}ms / 忽略 4xx",
                cbSlidingWindowType,
                cbSlidingWindowSize,
                "TIME_BASED".equalsIgnoreCase(cbSlidingWindowType) ? "s" : "次",
                cbMinimumCalls, cbFailureRateThreshold,
                cbSlowCallSeconds, cbSlowCallRateThreshold, cbHalfOpenCalls, cbHalfOpenWaitMs);

        return registry;
    }

    /** 熔断配置只写一份，primary 与 fallback 的差别仅在于打开时长 */
    private CircuitBreakerConfig buildConfig(long waitSeconds) {
        return CircuitBreakerConfig.custom()
                // 缺陷 16：TIME_BASED —— 让旧失败随时间自然老化，不会被三小时前的故障继续影响
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.valueOf(
                        cbSlidingWindowType.trim().toUpperCase()))
                .slidingWindowSize(cbSlidingWindowSize)
                .minimumNumberOfCalls(cbMinimumCalls)
                .failureRateThreshold(cbFailureRateThreshold)
                // D28：慢调用与失败一样，都是「这个候选现在不能用」的信号
                .slowCallDurationThreshold(Duration.ofSeconds(cbSlowCallSeconds))
                .slowCallRateThreshold(cbSlowCallRateThreshold)
                .waitDurationInOpenState(Duration.ofSeconds(waitSeconds))
                .permittedNumberOfCallsInHalfOpenState(cbHalfOpenCalls)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                // 2026-11-10（缺陷 17a）：4xx 不算「模型不可用」。
                //
                // 401 鉴权失败、400 参数非法、404 模型不存在 —— 这些是**这个请求**的问题，
                // 不是**这个候选**的问题。原来它们照样进 breaker.onError，
                // 于是几个畸形请求就能把整个候选打上「不可用」的标签，而它其实好好的。
                //
                // ignoreExceptions 的语义是「既不算成功也不算失败，直接移出统计」，
                // 正是这里要的：既不污染失败率，也不占用窗口样本。
                .ignoreExceptions(
                        dev.langchain4j.exception.InvalidRequestException.class,
                        dev.langchain4j.exception.AuthenticationException.class)
                .build();
    }

    /**
     * 2026-11-10 · 把熔断器状态暴露成 Micrometer 指标。
     *
     * <h3>为什么必须显式绑定</h3>
     * 只加 {@code resilience4j-micrometer} 依赖是不够的。Spring Boot 的自动配置
     * 只在自己创建 {@code CircuitBreakerRegistry} 时才顺带绑定指标；
     * 而这里的 registry 是我们 {@link #circuitBreakerRegistry()} 手工 new 的
     * （因为要定制窗口类型、ignoreExceptions 等），自动配置看到已有 bean 就退让了，
     * 于是指标一条都不会出现 —— 实测 {@code grep -c resilience4j} 返回 0。
     *
     * <h3>为什么要返回成 bean 而不是在 registry 方法里就地绑定</h3>
     * {@code TaggedCircuitBreakerMetrics} 通过 {@code onEntryAdded} 给每个熔断器注册 Gauge。
     * 如果这个方法返回的对象没有强引用，会被 GC —— 之后新增的熔断器就再也不会注册指标，
     * 而且现象很诡异：启动时有指标，跑一段时间后新的候选没有。
     * 交给 Spring 托管是最省事的强引用。
     *
     * <p>暴露的指标（Prometheus 名）：
     * <ul>
     *   <li>{@code resilience4j_circuitbreaker_state} —— 0=closed / 1=open / 2=half_open / 3=disabled</li>
     *   <li>{@code resilience4j_circuitbreaker_failure_rate} —— 当前窗口的失败率</li>
     *   <li>{@code resilience4j_circuitbreaker_calls_total{kind=...}} —— 成功/失败/忽略/慢调用各多少</li>
     *   <li>{@code resilience4j_circuitbreaker_buffered_calls} —— 窗口里攒了多少样本</li>
     * </ul>
     *
     * <p>有了 {@code state} 和 {@code buffered_calls}，就能回答两个以前只能翻日志的问题：
     * 「现在是不是熔断了」「离凑够 minimumNumberOfCalls 还差多少」。
     */
    @Bean
    public io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics circuitBreakerMetrics(
            CircuitBreakerRegistry registry) {
        // 它实现了 MeterBinder，Spring Boot 的 actuator 会自动对所有 MeterBinder
        // 调用 bindTo(meterRegistry) —— 这里不用手动绑，返回 bean 就够了。
        // 返回成 bean 还有一个作用：保证这个对象有强引用。
        // 它通过 onEntryAdded 给每个熔断器注册 Gauge，被 GC 之后
        // 「新增的熔断器不再注册指标」，现象是启动时有指标、跑一阵后新的候选没有。
        var bound = io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics
                .ofCircuitBreakerRegistry(registry);
        log.info("[ROUTE] 熔断指标已绑定：resilience4j_circuitbreaker_state / failure_rate / calls_total");
        return bound;
    }

    /*
     * P7 的取舍与 Wave 5 的更新（ADR）：
     *   P7 曾移除 streamingChatModel，选择「整段推送」换取循环可控性 ——
     *   因为 AiServices 的内层工具循环不暴露「最大步数 / 整体超时 / 逐步可观测」三个旋钮。
     *
     *   Wave 5 的做法不是推翻 P7，而是**两条路径并存**：
     *     /api/chat        保持非流式（稳定、可控，服务端可完整掌握每一步）
     *     /api/chat/stream 走 SSE 真流式（首字延迟前移，代价是「首包后不可重试/切换」）
     *   两条路径复用同一个 AgentLoop 骨架（工具执行、记忆、缓存、收口逻辑全部共享），
     *   只有「模型调用的输出方式」不同。这样既拿到了流式体验，也没有退化原链路的可靠性。
     *
     *   工具声明仍然复用 @Tool 注解 —— AgentLoop 用 ToolSpecifications + DefaultToolExecutor
     *   自己组装循环，从未依赖 AiServices。
     */

    /**
     * LangChain4j 会校验 apiKey 非空，为空时直接抛异常会让整个应用起不来。
     * 这里放哨兵值保证可启动；真正调用时由模型端返回 401，业务层兜底成友好提示。
     */
    private String effectiveApiKey() {
        return (apiKey == null || apiKey.isBlank()) ? "not-configured" : apiKey;
    }

    /**
     * 2026-10-29（D02）· 语义路由有效性校验。两类失效都要在启动期吼出来：
     *
     * <ol>
     *   <li><b>档位分不开</b>：所有候选同一档 → {@code orderByComplexity} 排序结果等于配置顺序，
     *       路由看起来在工作、实际零效果。</li>
     *   <li><b>档位分开了但模型是同一个</b>：主备都配成 {@code deepseek-v4-pro} 就是这种情况 ——
     *       排序真的会变，但两个候选指向同一个模型，成本/质量分层依然拿不到。
     *       这是默认配置下的真实状态，比第 1 类更隐蔽：日志显示"候选顺序已调整"，
     *       看起来一切正常。</li>
     * </ol>
     */
    private void warnIfRoutingDegraded(List<? extends ModelRoute<?>> routes,
                                       String primaryModel, String fallbackModel) {
        if (routes.size() < 2) {
            return;
        }
        long strong = routes.stream()
                .filter(r -> r.tier() == ModelRoute.Tier.STRONG)
                .count();
        boolean tiersIndistinguishable = strong == 0 || strong == routes.size();
        boolean sameModel = primaryModel != null && primaryModel.equals(fallbackModel);

        if (!tiersIndistinguishable && !sameModel) {
            return;
        }

        log.warn("========================================================");
        if (tiersIndistinguishable) {
            log.warn(" [ROUTE] 语义路由不会生效：{} 条候选全部是 {} 档位", routes.size(),
                    strong == 0 ? "FAST" : "STRONG");
        }
        if (sameModel) {
            log.warn(" [ROUTE] 主备是同一个模型（{}）：档位不同，但候选指向同一个模型 ——",
                    primaryModel);
            log.warn("   语义路由的排序会变，成本与质量分层却拿不到任何收益。");
            log.warn("   要让双档真正生效，把 llm.chat-model 配成快模型（如 deepseek-v4-flash），");
            log.warn("   llm.fallback.model 保持强模型（如 deepseek-v4-pro）。");
        }
        log.warn("  候选：{}", routes.stream().map(r -> r.name() + " / " + r.tier()).toList());
        log.warn("========================================================");
    }

    private void warnIfKeyMissing() {
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("========================================================");
            log.warn(" 未配置大模型 API Key，AI 对话将不可用。请任选一种方式：");
            log.warn("   1) 设置环境变量 SCENIC_LLM_API_KEY=xxx");
            log.warn("   2) 新建 backend-java/src/main/resources/application-local.yml:");
            log.warn("        llm:");
            log.warn("          api-key: xxx");
            log.warn(" 当前 base-url = {} , chat-model = {}", baseUrl, chatModelName);
            log.warn("========================================================");
        }
    }
}
