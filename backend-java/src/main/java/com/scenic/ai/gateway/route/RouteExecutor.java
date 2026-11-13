package com.scenic.ai.gateway.route;

import com.scenic.ai.exception.RedisShortCircuitException;
import com.scenic.ai.observability.AgentMetrics;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 2026-10-29（D15）· 模型候选遍历的**唯一实现**：熔断跳过 → 分级重试 → 主备切换。
 *
 * <h3>为什么要有这个类</h3>
 *
 * <p>改造前，{@link RoutedChatModel} 与 {@link RoutedStreamingChatModel} 各自写了一遍
 * 「遍历候选 + 查熔断 + 按错误类型重试 + 失败切下一个 + 全失败兜底」。它们是复制粘贴的产物，
 * 随后各自演化，于是出现了四处不一致（这就是 D15 的内容）：
 *
 * <table border="1">
 *   <caption>两条链路的实现差异</caption>
 *   <tr><th>#</th><th>同步路径</th><th>流式路径</th></tr>
 *   <tr><td>①</td><td>按复杂度排序候选</td><td><b>没有排序</b> —— 同一问题两个入口走不同模型</td></tr>
 *   <tr><td>②</td><td>backoff 被中断时记 onError/routeFailed</td>
 *       <td><b>漏记</b> —— 熔断器低估故障率</td></tr>
 *   <tr><td>③</td><td>—</td><td>onCompleteResponse 写在 try 内，会被自己的 catch 捕获</td></tr>
 *   <tr><td>④</td><td>—</td><td>超时后不撤销底层调用，迟到的回调仍会推流</td></tr>
 * </table>
 *
 * <p>「每次只修一个调用点」是这类问题的根因。把骨架收敛成一份之后，
 * 「两条链路行为不一致」在**结构上**就不可能再发生 —— 差异只剩调用方传进来的那个 lambda。
 *
 * <h3>不可回退点（流式特有）</h3>
 *
 * <p>流式有一个同步路径没有的概念：**首包一旦推给客户端，就不能再重试、也不能切换候选** ——
 * 否则用户会看到重复或拼接错乱的内容。这个信息只有调用方知道（它才知道有没有推过），
 * 所以约定用 {@link IrreversibleFailure} 表达：调用方发现「已推流 + 失败」就包成它抛出，
 * 本模板见到它立刻放弃，不再重试、不再换候选。
 *
 * <p>同步路径永远不会抛它，所以这条分支对同步行为零影响。
 */
@Slf4j
public final class RouteExecutor {

    /**
     * 单次候选调用的实际动作。返回值就是「这次尝试成功的结果」。
     *
     * <p>2026-11-10（缺陷 17b）：多一个 {@link RouteTiming} 参数。
     * 同步路径忽略它即可；流式路径必须在收到**第一个增量**时调
     * {@link RouteTiming#markFirstByte()}，让熔断器按 TTFT 而不是整流时长判断健康度。
     */
    @FunctionalInterface
    public interface RouteCall<M, T> {
        T invoke(ModelRoute<M> route, RouteTiming timing) throws Exception;
    }

    /**
     * 一次尝试的计时器（2026-11-10 · 缺陷 17b）。
     *
     * <h3>为什么需要它</h3>
     * 熔断器判断「慢调用」用的是调用方上报的耗时。同步路径上报总时长是对的 ——
     * 它本来就是「发起到拿到完整回答」。
     *
     * <p>但流式路径的 {@code invokeOnce} 是**等整个流结束**才返回的，
     * 上报的总时长等于「从发起到最后一个 token」。而 deepseek-flash 的推理 token
     * 占输出大头，一条长回答跑 45 秒完全正常 —— 于是「模型很健康，只是回答长」
     * 也会被记成慢调用，攒到 80% 就把熔断器打开了。
     *
     * <p>正确的健康信号是 **TTFT（首字延迟）**：首字慢说明服务拥塞，
     * 总时长长只说明回答长。所以让调用方在收到第一个增量时打个点，
     * 熔断器用「发起到首字」这段时长。
     *
     * <p><b>没打点怎么办</b>：回退成总时长。同步路径永远走这条分支，
     * 行为与改造前完全一致。
     */
    public static final class RouteTiming {
        private final long startAt = System.currentTimeMillis();
        private final java.util.concurrent.atomic.AtomicLong firstByteAt =
                new java.util.concurrent.atomic.AtomicLong(0);

        /** 收到第一个增量时调用。重复调用只认第一次。 */
        public void markFirstByte() {
            firstByteAt.compareAndSet(0, System.currentTimeMillis());
        }

        /** 报给熔断器的耗时：有首字时刻就用它，否则用当前（= 总时长） */
        long elapsedForBreaker() {
            long firstByte = firstByteAt.get();
            return (firstByte > 0 ? firstByte : System.currentTimeMillis()) - startAt;
        }

        /** 是否打过头字点（日志与测试用） */
        public boolean hasFirstByte() {
            return firstByteAt.get() > 0;
        }
    }

    /**
     * 已经产生了**不可回退**的副作用（流式首包已推给客户端），模板必须立即放弃本次请求。
     * 携带原始异常，供上层原样转交给 error 回调。
     */
    public static final class IrreversibleFailure extends RuntimeException {
        public IrreversibleFailure(Throwable cause) {
            super(cause);
        }
    }

    /** 所有候选都处于熔断状态，本次请求根本没有调用任何模型 */
    public static final class AllRoutesUnavailableException extends IllegalStateException {
        public AllRoutesUnavailableException(String message) {
            super(message);
        }
    }

    private RouteExecutor() {
    }

    /**
     * 按顺序尝试候选，返回第一个成功的结果。
     *
     * @param routes      候选列表，**顺序即优先级**（是否按复杂度重排由调用方决定，见 SemanticRouter）
     * @param logTag      日志前缀（"[ROUTE]" / "[ROUTE-STREAM]"），只影响可读性
     * @param call        单次尝试的实际动作
     * @throws IrreversibleFailure           流式已推流后失败，调用方应直接把 cause 交给 error 回调
     * @throws AllRoutesUnavailableException 全部熔断
     * @throws RuntimeException              全部失败时抛出最后一个原因
     */
    public static <M, T> T execute(List<ModelRoute<M>> routes,
                                   RetryPolicy retryPolicy,
                                   AgentMetrics metrics,
                                   String logTag,
                                   long halfOpenWaitMs,
                                   RouteCall<M, T> call) {
        Throwable lastFailure = null;
        boolean anyCandidateAttempted = false;

        for (ModelRoute<M> route : routes) {
            CircuitBreaker breaker = route.breaker();
            // 熔断打开（或半开未取到许可）→ 直接跳过，不再白打一次。
            // 关键点：熔断状态必须参与路由决策，否则「熔断形同虚设」——
            // 主模型持续故障时，每个请求仍会先打一次主模型、失败后再切备，故障被放大成 N 倍流量。
            //
            // 2026-11-11（缺陷 18）：但「半开期没抢到许可」和「熔断打开」是两件事 ——
            // 前者只是名额用完了，后者才是「继续打没有意义」。详见 acquirePermission。
            if (!acquirePermission(breaker, metrics, logTag, route.name(), halfOpenWaitMs)) {
                continue;
            }
            anyCandidateAttempted = true;

            for (int attempt = 1; attempt <= retryPolicy.maxAttempts(); attempt++) {
                // 每次尝试一个独立的计时器：重试时不能沿用上一次的首字时刻
                RouteTiming timing = new RouteTiming();
                try {
                    T result = call.invoke(route, timing);
                    // 缺陷 17b：流式路径上报的是 TTFT，同步路径上报总时长
                    long costMillis = timing.elapsedForBreaker();
                    breaker.onSuccess(costMillis, TimeUnit.MILLISECONDS);
                    metrics.routeSucceeded(route.name(), costMillis);
                    if (attempt > 1) {
                        log.info("{} {} 第 {} 次尝试成功（此前失败 {} 次）",
                                logTag, route.name(), attempt, attempt - 1);
                    }
                    return result;

                } catch (IrreversibleFailure e) {
                    // 已推流后失败：不能再重试、不能再换候选（否则用户看到重复内容）。
                    // 熔断器仍要记这一笔 —— 它确实失败了，只是没法补救。
                    long costMillis = timing.elapsedForBreaker();
                    breaker.onError(costMillis, TimeUnit.MILLISECONDS, e.getCause());
                    metrics.routeFailed(route.name());
                    log.warn("{} {} 在已推流后失败，无法重试/切换候选：{}",
                            logTag, route.name(), e.getCause() == null ? "未知原因" : e.getCause().getMessage());
                    throw e;

                } catch (Exception e) {
                    RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
                    long costMillis = timing.elapsedForBreaker();
                    boolean retriable = retryPolicy.isRetriable(e);
                    boolean hasNextAttempt = attempt < retryPolicy.maxAttempts();

                    if (retriable && hasNextAttempt) {
                        log.warn("{} {} 第 {}/{} 次调用失败（可重试）：{}",
                                logTag, route.name(), attempt, retryPolicy.maxAttempts(), e.getMessage());
                        if (!retryPolicy.backoff(attempt)) {
                            // 退避时线程被中断：不再重试，记失败并尝试下一个候选。
                            // （D15②：原流式实现在这个分支漏了 onError/routeFailed/lastFailure 三件事，
                            //  导致熔断器低估故障率，且最终抛出的异常丢掉了真实原因。）
                            breaker.onError(costMillis, TimeUnit.MILLISECONDS, e);
                            metrics.routeFailed(route.name());
                            lastFailure = e;
                            break;
                        }
                        continue;
                    }

                    breaker.onError(costMillis, TimeUnit.MILLISECONDS, e);
                    metrics.routeFailed(route.name());
                    if (!retriable) {
                        // 鉴权、参数类错误重试没有意义，立即换候选取代浪费配额和延迟
                        log.warn("{} {} 失败且不可重试（{}），切换候选：{}",
                                logTag, route.name(), e.getClass().getSimpleName(), e.getMessage());
                    } else {
                        log.warn("{} {} 已重试 {} 次仍失败，切换候选", logTag, route.name(), attempt);
                    }
                    lastFailure = e;
                    break;
                }
            }
        }

        // 走到这里说明没有任何候选成功
        metrics.degrade("model_all_failed");
        if (!anyCandidateAttempted) {
            throw new AllRoutesUnavailableException("所有模型候选均处于熔断状态，暂时无法提供模型服务");
        }
        throw lastFailure instanceof RuntimeException runtimeException
                ? runtimeException
                : new IllegalStateException("所有模型候选均调用失败", lastFailure);
    }

    /**
     * 取一次调用许可（2026-11-11 · 缺陷 18）。
     *
     * <h3>为什么不能只调 tryAcquirePermission</h3>
     * 熔断器在 HALF_OPEN 状态只发 {@code permittedNumberOfCallsInHalfOpenState} 个许可，
     * 之后一律拒绝，**被拒的请求不排队，直接跳到下一个候选**。
     *
     * <p>这个设计诞生于低并发 RPC：每秒几个请求，放行 5 个探针完全够用，
     * 被拒的那几个重试一下就好。但 chat 是**长耗时、高并发**：
     *
     * <pre>
     * 一个许可被占用的时长 = 一整条回答（10~20 秒），不是毫秒级
     * 5 个许可            ≈ 5 个并发上限
     * 100 并发            → 90 个请求在半开期被直接拒绝
     * </pre>
     *
     * <p>于是时间线变成：主备同时熔断（同模型，故障同源）→ 20 秒后同时半开 →
     * 只有 10 个请求在跑，其余 90% 立刻收到「AI 服务暂时不可用」。
     * <b>而这一刻模型可能已经完全恢复</b> —— 用户感知到的失败，是熔断器造成的。
     *
     * <h3>改法：半开期短暂排队，而不是立刻失败</h3>
     * 没抢到许可时等一会儿（默认 1.5 秒），拿到就执行，拿不到再跳过。
     * 排队等的是「许可名额」，不是「模型响应」，代价很小；
     * 收益是把「90% 立刻失败」变成「少量几百毫秒的延迟」。
     *
     * <p><b>为什么不排队等 OPEN</b>：OPEN 要等满 {@code waitDurationInOpenState}（20 秒）
     * 才转半开，等这么久没有意义 —— 直接切下一个候选更好。
     */
    private static boolean acquirePermission(CircuitBreaker breaker, AgentMetrics metrics,
                                             String logTag, String routeName, long halfOpenWaitMs) {
        if (breaker.tryAcquirePermission()) {
            return true;
        }

        CircuitBreaker.State state = breaker.getState();
        if (state != CircuitBreaker.State.HALF_OPEN || halfOpenWaitMs <= 0) {
            // 缺陷 22：区分「真的熔断了」和「半开名额用完」—— 两者在指标上必须是两个数。
            // 前者说明依赖坏了，后者说明许可配少了。修复动作完全不同。
            metrics.routeSkipped(routeName, state == CircuitBreaker.State.HALF_OPEN
                    ? "half_open_saturated" : "open");
            log.warn("{} {} 处于 {} 状态，本次请求直接跳过", logTag, routeName, state);
            return false;
        }

        long start = System.currentTimeMillis();
        long deadline = start + halfOpenWaitMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                // 加随机抖动：否则被拒的请求会在同一毫秒一起醒来抢许可（惊群）
                Thread.sleep(20 + java.util.concurrent.ThreadLocalRandom.current().nextInt(40));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                metrics.routeSkipped(routeName, "half_open_interrupted");
                return false;
            }
            if (breaker.tryAcquirePermission()) {
                log.info("{} {} 半开期排队 {}ms 后拿到许可", logTag, routeName,
                        System.currentTimeMillis() - start);
                return true;
            }
            if (breaker.getState() != CircuitBreaker.State.HALF_OPEN) {
                // 状态变了（已关闭或又被打开），继续等没有意义
                metrics.routeSkipped(routeName, "half_open_state_changed");
                return false;
            }
        }
        metrics.routeSkipped(routeName, "half_open_saturated");
        log.warn("{} {} 半开期排队 {}ms 仍未拿到许可，跳过", logTag, routeName, halfOpenWaitMs);
        return false;
    }
}
