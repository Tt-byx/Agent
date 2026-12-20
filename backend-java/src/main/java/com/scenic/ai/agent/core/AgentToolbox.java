package com.scenic.ai.agent.core;

import com.scenic.ai.agent.tools.DebugTools;
import com.scenic.ai.agent.tools.DiningTools;
import com.scenic.ai.agent.tools.KnowledgeTools;
import com.scenic.ai.agent.tools.MemoryTools;
import com.scenic.ai.agent.tools.NavigationTools;
import com.scenic.ai.agent.tools.OrderTools;
import com.scenic.ai.agent.tools.ScenicTools;
import com.scenic.ai.agent.tools.TicketBookingTools;
import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.observability.AgentMetrics;
import com.scenic.ai.gateway.route.RetryPolicy;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具箱：把若干「带 {@code @Tool} 注解的对象」聚合成 Agent 可用的工具集。
 *
 * 能力：
 *   1. **工具定义不重复写** —— 用 {@link ToolSpecifications} 从注解反射生成 schema；
 *   2. **执行异常不外抛** —— 把工具异常转成错误文本回灌给模型（P7 的「错误自纠」实现点）；
 *   3. **派生子工具箱** —— {@link #view(List)} 按名单裁剪出子集（P9 多 Agent：专家只拿到白名单内的工具）；
 *   4. **分层超时**（2026-11-09 · 缺陷 8~13 重写）。
 *
 * <h3>为什么重写这一层</h3>
 * 原实现只有一道 {@code future.get(15s)}，它保证的是「**调用方不再等**」，
 * 而不是「**任务不再跑**」。这两件事被当成一件事之后，引出了四个连锁问题：
 *
 * <ul>
 *   <li><b>缺陷 9 · CallerRunsPolicy 让超时彻底失效</b>：
 *       池满时 {@code submit()} 会在调用线程上同步跑完整个任务，
 *       {@code get(15s)} 拿到的是已完成的结果 —— 15 秒超时一次都不会触发。
 *       极端情况下 Tomcat 线程被占满 60 秒。</li>
 *   <li><b>缺陷 8 · 不可中断的工具会「超时后继续跑」</b>：
 *       {@code cancel(true)} 只是置中断标志，JDBC socket read 这类阻塞不理会它。
 *       线程继续占着池里的槽位，且**没有任何日志**。</li>
 *   <li><b>缺陷 10 · 整体 120 秒管不住单步内串行工具</b>：
 *       deadline 只在每步开头检查一次，单步 4 个工具 × 15 秒 = 60 秒，
 *       总耗时实际能到 180 秒。</li>
 *   <li><b>缺陷 11 · 超时不重试，但循环变量写着 attempt</b>：
 *       意图是对的（超时无法确认下游副作用），但表达成了隐式 return，
 *       读代码的人以为「超时会重试」。</li>
 * </ul>
 *
 * <h3>现在分三层</h3>
 * <pre>
 *   IO 层（最可靠）   工具自带的超时：HttpRequest.timeout(8s)、JDBC queryTimeout
 *   调用方（兜底）    get(min(单次上限, 剩余 deadline))  +  每个工具执行前检查 deadline
 *   观测              超时后线程还活了多久 → scenic.agent.tool.orphan_threads
 * </pre>
 *
 * **重试前提**：原有工具都是「查询类且幂等」（查天气/算票价/查开放状态/检索知识库）。
 * 下单、支付这类非幂等工具必须单独标注禁止重试，否则会重复扣款。
 *
 * <p><b>2026-12-08 · 演示升级后的写操作护栏：</b>
 * 新增的门票/餐厅确认与取消工具属于写操作，已加入 {@link #NON_RETRYABLE_TOOLS}。
 * 它们只允许「失败回灌给模型，由模型决定是否重新发起」，不允许工具层自动重试 ——
 * 真实票务系统不接受「超时后无法确认是否出票」的盲目重试。Tool 自身用
 * quoteId / holdId 做幂等，所以模型重新调用也不会重复下单。
 */
@Component
@Slf4j
public class AgentToolbox {

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();
    private static final AtomicInteger WATCHER_SEQ = new AtomicInteger();

    /**
     * 写操作工具：禁止工具层自动重试。
     *
     * <p>查询工具超时重试最多多查一次；写工具超时重试可能重复出票/重复占座。
     * 这里的选择是「失败回灌给模型」，由模型结合上下文决定是否再次调用，
     * 而 Tool 自身用 quoteId / holdId 做幂等，保证即使重调也只成功一次。
     */
    private static final java.util.Set<String> NON_RETRYABLE_TOOLS = java.util.Set.of(
            "confirmTicketOrder", "cancelTicketOrder",
            "confirmRestaurantReservation", "cancelRestaurantReservation");

    /** 工具执行结果：text 进模型上下文，cardJson 直送前端（不经过模型）。 */
    public record Outcome(String text, String cardJson) {
        public boolean hasCard() {
            return cardJson != null && !cardJson.isBlank();
        }
    }

    /**
     * 执行资源：所有派生工具箱（{@link #view} / {@link #withTools}）**共享同一套池**，
     * 避免每个实例各建一个池 —— 那样 P9 每派生一个专家就多 16 条线程。
     */
    private record ExecResources(ExecutorService defaultPool,
                                 Map<String, ExecutorService> poolByTool,
                                 ExecutorService orphanWatcher,
                                 long toolTimeoutMs,
                                 long orphanWatchMs,
                                 int toolMaxAttempts,
                                 boolean retryOnTimeout,
                                 RetryPolicy retryPolicy,
                                 AgentMetrics metrics) {}

    private final List<ToolSpecification> specifications;
    private final Map<String, Object> ownerByTool;
    private final List<String> toolNames;
    private final ExecResources res;

    private AgentToolbox(List<ToolSpecification> specifications,
                         Map<String, Object> ownerByTool,
                         List<String> toolNames,
                         ExecResources res) {
        this.specifications = List.copyOf(specifications);
        this.ownerByTool = Map.copyOf(ownerByTool);
        this.toolNames = List.copyOf(toolNames);
        this.res = res;
    }

    /** Spring 主工具箱：全部业务工具 */
    @org.springframework.beans.factory.annotation.Autowired
    public AgentToolbox(ScenicTools scenicTools,
                        com.scenic.ai.agent.tools.TripPlanner planner,
                        KnowledgeTools knowledgeTools,
                        MemoryTools memoryTools,
                        TicketBookingTools ticketBookingTools,
                        DiningTools diningTools,
                        NavigationTools navigationTools,
                        OrderTools orderTools,
                        com.scenic.ai.agent.tools.SecondaryTools secondaryTools,
                        com.scenic.ai.agent.tools.SupportTools supportTools,
                        ObjectProvider<DebugTools> debugToolsProvider,
                        RetryPolicy retryPolicy,
                        AgentMetrics metrics,
                        @Value("${agent.tool.timeout-ms:15000}") long toolTimeoutMs,
                        @Value("${agent.tool.max-attempts:2}") int toolMaxAttempts,
                        @Value("${agent.tool.retry-on-timeout:false}") boolean retryOnTimeout,
                        @Value("${agent.tool.orphan-watch-ms:60000}") long orphanWatchMs,
                        @Value("${agent.tool.pool.core-size:4}") int poolCore,
                        @Value("${agent.tool.pool.max-size:16}") int poolMax,
                        @Value("${agent.tool.pool.queue-capacity:128}") int poolQueue,
                        @Value("${agent.tool.pool.debug-core-size:1}") int debugCore,
                        @Value("${agent.tool.pool.debug-max-size:2}") int debugMax,
                        @Value("${agent.tool.pool.debug-queue-capacity:8}") int debugQueue) {
        List<Object> toolObjects = new ArrayList<>(List.of(
                scenicTools, knowledgeTools, memoryTools,
                ticketBookingTools, diningTools, navigationTools, orderTools,
                // 2026-12-11：二消合单一码通（§6.3 S-01）与投诉/失物受理（§6.4）。
                // 加在这两个位置是**有意的**：它们与门票/餐厅同属「能办事」的一类，
                // 而按意图裁剪工具集时（ToolSelector）也是按这个分组来白名单的。
                secondaryTools, supportTools, planner));
        // 故障注入工具仅在 agent.debug-tools.enabled=true 时存在
        DebugTools debugTools = debugToolsProvider.getIfAvailable();
        if (debugTools != null) {
            toolObjects.add(debugTools);
        }

        BuildResult built = buildFrom(toolObjects);
        this.specifications = built.specifications();
        this.ownerByTool = built.ownerByTool();
        this.toolNames = built.toolNames();

        // 主池：有界队列 + AbortPolicy（见 createPool 的注释，缺陷 9）
        ExecutorService defaultPool = createPool("scenic-tool-", poolCore, poolMax, poolQueue);

        // 池隔离（缺陷 13）：故障注入工具是唯一「故意慢/故意失败」的一类，
        // 给它一个独立的小池。否则跑压测时它会把主池的槽位全占住，
        // 让「慢工具」和「真故障」混在一起，分不清是谁的问题。
        Map<String, ExecutorService> poolByTool = new HashMap<>();
        if (debugTools != null) {
            ExecutorService debugPool = createPool("scenic-tool-debug-", debugCore, debugMax, debugQueue);
            for (Map.Entry<String, Object> entry : built.ownerByTool().entrySet()) {
                if (entry.getValue() instanceof DebugTools) {
                    poolByTool.put(entry.getKey(), debugPool);
                }
            }
        }

        this.res = new ExecResources(
                defaultPool,
                Map.copyOf(poolByTool),
                createOrphanWatcher(),
                Math.max(1, toolTimeoutMs),
                Math.max(0, orphanWatchMs),
                Math.max(1, toolMaxAttempts),
                retryOnTimeout,
                retryPolicy,
                metrics);

        if (debugTools != null) {
            log.warn("已启用故障注入工具（agent.debug-tools.enabled=true），使用隔离池 scenic-tool-debug-*");
        }
        log.info("Agent 工具箱就绪，共 {} 个工具：{}", specifications.size(), toolNames);
        log.info("工具超时策略：单次 {}ms（且不超过剩余 deadline）｜最多 {} 次尝试｜"
                        + "超时重试={}｜孤儿观测 {}ms｜池 {}~{}/队列 {}｜拒绝策略 Abort",
                res.toolTimeoutMs(), res.toolMaxAttempts(), res.retryOnTimeout(),
                res.orphanWatchMs(), poolCore, poolMax, poolQueue);
    }

    /** 反射组装结果 */
    private record BuildResult(List<ToolSpecification> specifications,
                               Map<String, Object> ownerByTool,
                               List<String> toolNames) {}

    /**
     * 测试专用：绕过 Spring 依赖，直接用给定工具对象建箱。
     *
     * <p>生产实例请用 {@code @Autowired} 构造器。这里存在的理由很实际 ——
     * 「超时后线程还在跑」「池满后快速拒绝」这类行为，只有把线程池压到 1 槽、
     * 把超时压到 200ms 才能稳定复现，而生产构造器的三个工具类都带真实依赖。
     *
     * <p>{@code package-private}：只允许同包的测试使用，不对外暴露。
     */
    static AgentToolbox forTest(List<Object> toolObjects,
                                long toolTimeoutMs,
                                int toolMaxAttempts,
                                boolean retryOnTimeout,
                                long orphanWatchMs,
                                int poolCore,
                                int poolMax,
                                int poolQueue,
                                RetryPolicy retryPolicy,
                                AgentMetrics metrics) {
        BuildResult built = buildFrom(toolObjects);
        return new AgentToolbox(built.specifications(), built.ownerByTool(), built.toolNames(),
                new ExecResources(
                        createPool("test-tool-", poolCore, poolMax, poolQueue),
                        Map.of(),
                        createOrphanWatcher(),
                        Math.max(1, toolTimeoutMs),
                        Math.max(0, orphanWatchMs),
                        Math.max(1, toolMaxAttempts),
                        retryOnTimeout,
                        retryPolicy,
                        metrics));
    }

    private static BuildResult buildFrom(List<Object> toolObjects) {
        List<ToolSpecification> specs = new ArrayList<>();
        Map<String, Object> owners = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        for (Object toolObject : toolObjects) {
            for (ToolSpecification spec : ToolSpecifications.toolSpecificationsFrom(toolObject)) {
                // 2026-10-29（D25）：重名必须启动期就炸。
                // 原实现是静默覆盖 —— specs 里留两条同名、owners 只留后来的实现。
                // 结果：模型看到两份 schema（可能参数不同），实际执行的是另一个方法，
                // 表现为「工具调对了但结果不对」，排查成本极高。
                // 判断依据：owners 是 LinkedHashMap，putIfAbsent 返回非 null 即说明已存在。
                Object previousOwner = owners.putIfAbsent(spec.name(), toolObject);
                if (previousOwner != null) {
                    throw new IllegalStateException(
                            "工具名重复：「" + spec.name() + "」同时来自 "
                                    + previousOwner.getClass().getSimpleName() + " 与 "
                                    + toolObject.getClass().getSimpleName()
                                    + "。同名工具会让模型看到两份 schema、却只执行其中一个实现。"
                                    + "请在 @Tool 注解上改名。");
                }
                specs.add(spec);
                names.add(spec.name());
            }
        }
        return new BuildResult(List.copyOf(specs), Map.copyOf(owners), List.copyOf(names));
    }

    /**
     * 用一组全新的工具对象重建工具箱，**复用当前的执行资源**（线程池 / 重试策略 / 指标 / 超时配置）。
     * P9 多 Agent 编排用它给 Supervisor 装上「只有委派工具」的工具箱。
     */
    public AgentToolbox withTools(List<Object> toolObjects) {
        BuildResult built = buildFrom(toolObjects);
        return new AgentToolbox(built.specifications(), built.ownerByTool(),
                built.toolNames(), this.res);
    }

    /**
     * 派生一个只含指定工具的**子工具箱**（P9 多 Agent 编排）。
     * 名单外的工具对专家**不可见** —— 这是「分工」的物理保证，而不是靠提示词约定。
     */
    public AgentToolbox view(List<String> allowedToolNames) {
        List<ToolSpecification> specs = new ArrayList<>();
        Map<String, Object> owners = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        for (String name : allowedToolNames) {
            ToolSpecification spec = specifications.stream()
                    .filter(s -> s.name().equals(name)).findFirst().orElse(null);
            Object owner = ownerByTool.get(name);
            if (spec == null || owner == null) {
                log.warn("子工具箱请求了不存在的工具，已跳过: {}", name);
                continue;
            }
            specs.add(spec);
            owners.put(name, owner);
            names.add(name);
        }
        return new AgentToolbox(specs, owners, names, this.res);
    }

    public List<ToolSpecification> specifications() {
        return specifications;
    }

    public int size() {
        return specifications.size();
    }

    public List<String> toolNames() {
        return toolNames;
    }

    /** 无常驻 deadline 的调用（兼容旧调用点）：只有单次工具超时这一道。 */
    public String execute(ToolExecutionRequest request, String memoryId) {
        return execute(request, memoryId, Long.MAX_VALUE);
    }

    /** 兼容旧调用点：只取文本，丢弃卡片。 */
    public String execute(ToolExecutionRequest request, String memoryId, long deadlineMillis) {
        return executeDetailed(request, memoryId, deadlineMillis).text();
    }

    /**
     * 执行工具并拆出「给模型看的文本」与「给前端看的卡片」。
     *
     * <p>Tool 返回值约定见 {@link ToolCards}：自然语言 + CARD_JSON 信封。
     * 信封在这里被拆掉，模型永远看不到 JSON，前端通过 SSE 单独收卡片。
     */
    public Outcome executeDetailed(ToolExecutionRequest request, String memoryId, long deadlineMillis) {
        String raw = executeRaw(request, memoryId, deadlineMillis);
        return new Outcome(ToolCards.textPart(raw), ToolCards.cardJsonPart(raw));
    }

    /**
     * 执行工具（原始返回值）。
     *
     * @param deadlineMillis 整轮任务的绝对截止时刻（epoch ms），{@code Long.MAX_VALUE} 表示不限。
     *                       2026-11-09（缺陷 10）：这个参数是新增的 ——
     *                       原先 deadline 只在每步开头看一次，单步 4 个工具 × 15 秒 = 60 秒
     *                       能整段越过它，总耗时实际是「120 秒 + 一个单步」。
     *
     * <p>行为：
     *   <ul>
     *     <li>每个工具执行前检查剩余预算，已用尽则**不执行**、直接回灌说明；</li>
     *     <li>单次等待上限取 {@code min(单次配额, 剩余预算)} —— 不让最后一个工具拖过 deadline；</li>
     *     <li>超时后 {@code cancel(true)} 只是「请求中断」，另有观察器记录线程实际又活了多久；</li>
     *     <li>池满时**快速拒绝**（AbortPolicy），把「系统繁忙」回灌给模型，而不是让调用线程同步跑完。</li>
     *   </ul>
     */
    private String executeRaw(ToolExecutionRequest request, String memoryId, long deadlineMillis) {
        Object owner = ownerByTool.get(request.name());
        if (owner == null) {
            String msg = "错误：不存在名为「" + request.name() + "」的工具。当前可用工具：" + toolNames;
            log.warn(msg);
            return msg;
        }

        ExecutorService pool = res.poolByTool().getOrDefault(request.name(), res.defaultPool());

        for (int attempt = 1; attempt <= res.toolMaxAttempts(); attempt++) {
            // ── 缺陷 10：deadline 下移到每个工具执行前 ──────────────────────────
            long budget = remainingBudget(deadlineMillis);
            if (budget <= 0) {
                res.metrics().degrade("tool_deadline");
                log.warn("[TOOL] {} 未执行：本轮时间预算已用尽（deadline 已过）", request.name());
                return "工具「" + request.name() + "」未执行：本轮回答的时间预算已经用尽。"
                        + "请基于已有信息作答，并说明还有哪些细节需要游客再问一次。";
            }
            long timeoutMs = Math.min(res.toolTimeoutMs(), budget);

            // ── 缺陷 8：用 latch 判「任务真的结束了」，不能用 future.get ──────
            // future 被 cancel 之后 get() 会立刻抛 CancellationException，
            // 它反映的是**调用方视角的状态**，不是线程是否还在跑。
            CountDownLatch finished = new CountDownLatch(1);
            long submitAt = System.currentTimeMillis();

            Future<String> future;
            try {
                future = pool.submit(() -> {
                    try {
                        return new DefaultToolExecutor(owner, request).execute(request, memoryId);
                    } finally {
                        finished.countDown();
                    }
                });
            } catch (RejectedExecutionException e) {
                // ── 缺陷 9：AbortPolicy 的快速拒绝路径 ────────────────────────
                // 工具层不是「必须执行」的任务：拒绝一次，模型这一步失败，
                // 它还能换个工具或直接作答。而 CallerRuns 会让 Tomcat 线程
                // 同步跑完整个工具，15 秒超时形同虚设 —— 那才是真正的灾难。
                res.metrics().toolRejected(request.name());
                res.metrics().degrade("tool_rejected");
                log.warn("[TOOL] {} 被快速拒绝：工具池已满（队列也满），不再排队。"
                                + "这是背压信号 —— 拒绝一次模型还能自纠，同步阻塞会拖垮调用线程",
                        request.name());
                return "工具「" + request.name() + "」暂时不可用：系统当前工具调用繁忙，本次未执行。"
                        + "请基于已有信息作答，或告知游客这个细节稍后再问。不要编造结果。";
            }

            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);

            } catch (java.util.concurrent.TimeoutException e) {
                future.cancel(true);
                watchOrphan(request.name(), finished, submitAt);
                res.metrics().degrade("tool");
                log.warn("[TOOL] {} 执行超时（>{}ms，剩余预算 {}ms），已请求中断",
                        request.name(), timeoutMs, budget);

                // ── 缺陷 11：把「超时不重试」变成显式策略，而不是隐式 return ──
                // 默认 false 的理由：超时意味着**无法确认下游是否已产生副作用**，
                // 重试会让延迟翻倍且可能重复执行。要重试必须显式打开开关。
                boolean writeOperation = NON_RETRYABLE_TOOLS.contains(request.name());
                boolean canRetry = !writeOperation
                        && res.retryOnTimeout()
                        && attempt < res.toolMaxAttempts()
                        && remainingBudget(deadlineMillis) > 0;
                if (canRetry && res.retryPolicy().backoff(attempt)) {
                    log.warn("[TOOL] {} 第 {}/{} 次超时，agent.tool.retry-on-timeout=true，退避后重试",
                            request.name(), attempt, res.toolMaxAttempts());
                    continue;
                }
                if (!res.retryOnTimeout() && attempt < res.toolMaxAttempts()) {
                    log.info("[TOOL] {} 超时不重试（agent.tool.retry-on-timeout=false）："
                            + "无法确认下游是否已产生副作用，重试会翻倍延迟", request.name());
                }
                if (writeOperation) {
                    return "工具「" + request.name() + "」执行超时（超过 " + timeoutMs
                            + " 毫秒未返回）。这是写操作，系统不会自动重试；"
                            + "请先调用 listMyOrders 查询是否已经生成订单/预约，"
                            + "确认没有成功再重新发起，不要直接重复下单。";
                }
                return "工具「" + request.name() + "」执行失败：执行超时（超过 " + timeoutMs
                        + " 毫秒未返回）。请换用其它工具，或如实告知游客该信息暂时查询不到。";

            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                return "工具「" + request.name() + "」执行失败：调用被中断。";

            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                String reason = rootMessage(cause);
                boolean writeOperation = NON_RETRYABLE_TOOLS.contains(request.name());
                boolean retriable = !writeOperation && res.retryPolicy().isRetriable(cause);
                boolean hasNextAttempt = attempt < res.toolMaxAttempts();

                if (retriable && hasNextAttempt && remainingBudget(deadlineMillis) > 0) {
                    log.warn("工具 [{}] 第 {}/{} 次执行失败（可重试）：{}",
                            request.name(), attempt, res.toolMaxAttempts(), reason);
                    if (!res.retryPolicy().backoff(attempt)) {
                        break;
                    }
                    continue;
                }

                res.metrics().degrade("tool");
                log.warn("工具 [{}] 执行失败（错误将回灌给模型自纠）: {}", request.name(), reason);
                if (writeOperation) {
                    return "工具「" + request.name() + "」执行失败：" + reason
                            + "。这是写操作，系统没有自动重试。请先调用 listMyOrders 确认当前状态，"
                            + "再把真实原因告诉游客；不要编造成功结果。";
                }
                return "工具「" + request.name() + "」执行失败：" + reason
                        + "。请据此调整：可以换用其他工具、调整参数重试，或者直接如实告知游客"
                        + "该信息暂时查询不到、并给出可行建议。不要编造结果。";
            }
        }

        res.metrics().degrade("tool");
        return "工具「" + request.name() + "」执行失败：重试 " + res.toolMaxAttempts() + " 次仍未成功。"
                + "请换用其它工具，或如实告知游客该信息暂时查询不到。";
    }

    /**
     * 缺陷 8 / 缺陷 13：观测「超时之后，那个线程还活了多久」。
     *
     * <p>没有这个数，线程泄漏完全是静默的：模型看到的是「执行超时」，
     * 监控看到的是「超时次数 +1」，而池子里少了一个槽位这件事**没有任何信号**。
     * 等 16 个槽位被占满，所有工具都开始报超时，排查的人会以为是下游集体故障。
     *
     * <p>观察器跑在**独立的单线程池**上（不能复用工具池 —— 它正是被占满的那个）。
     * 队列有界 + DiscardPolicy：观测丢了不影响主流程，比阻塞好。
     */
    private void watchOrphan(String toolName, CountDownLatch finished, long submitAt) {
        long watchMs = res.orphanWatchMs();
        if (watchMs <= 0) {
            return;
        }
        try {
            res.orphanWatcher().execute(() -> {
                boolean ended;
                try {
                    ended = finished.await(watchMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                long lived = System.currentTimeMillis() - submitAt;
                res.metrics().toolOrphaned(toolName, lived);
                if (ended) {
                    log.warn("[TOOL] {} 超时后线程又运行了 {}ms 才结束（这段时间池内槽位仍被占用）",
                            toolName, lived);
                } else {
                    log.error("[TOOL] {} 超时后 {}ms 仍未结束 —— 工具不响应中断，线程疑似永久泄漏，"
                                    + "工具池容量正在被侵蚀。请给该工具补 IO 层超时（HTTP/JDBC）。",
                            toolName, watchMs);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // DiscardPolicy 本不会抛，这里只是防御
        }
    }

    /** 剩余时间预算；{@code Long.MAX_VALUE} 表示不设总 deadline（不做减法，避免溢出） */
    private static long remainingBudget(long deadlineMillis) {
        if (deadlineMillis == Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return deadlineMillis - System.currentTimeMillis();
    }

    /**
     * 创建工具执行池。
     *
     * <p><b>拒绝策略必须是 AbortPolicy</b>（2026-11-09 · 缺陷 9 / R17）：
     * 原先用 {@code CallerRunsPolicy}，它的语义是「池满时由提交任务的线程自己执行」。
     * 而 {@code AbstractExecutorService.submit} 是：
     * <pre>
     *   FutureTask ftask = newTaskFor(task);
     *   execute(ftask);     // ← CallerRuns 在这里就把 ftask 同步跑完了
     *   return ftask;
     * </pre>
     * 于是 {@code future.get(15_000, MILLISECONDS)} 面对的是一个**已经完成**的 Future，
     * 立即返回 —— 超时一次都不会触发。池越满（越需要超时保护），超时越失效。
     *
     * <p>工具层不是「必须执行」的任务：快速拒绝 + 把「系统繁忙」回灌给模型，
     * 模型可以换工具或直接作答，整轮对话仍然收敛。
     */
    private static ExecutorService createPool(String prefix, int coreSize, int maxSize, int queueCapacity) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                Math.max(1, coreSize), Math.max(Math.max(1, coreSize), maxSize),
                60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(Math.max(1, queueCapacity)));
        pool.setThreadFactory(runnable -> {
            Thread thread = new Thread(runnable, prefix + THREAD_SEQ.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        pool.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        return pool;
    }

    /** 孤儿观察器：单线程、有界队列、满则丢弃（只影响观测，不影响主流程） */
    private static ExecutorService createOrphanWatcher() {
        ThreadPoolExecutor watcher = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(256));
        watcher.setThreadFactory(runnable -> {
            Thread thread = new Thread(runnable, "scenic-tool-orphan-" + WATCHER_SEQ.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        watcher.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());
        return watcher;
    }

    @PreDestroy
    public void shutdown() {
        // 派生工具箱共享同一个 res，会被重复调用 —— shutdown 是幂等的
        res.orphanWatcher().shutdownNow();
        res.poolByTool().values().forEach(ExecutorService::shutdownNow);
        res.defaultPool().shutdownNow();
        log.info("[TOOL] 工具线程池已关闭");
    }

    private String rootMessage(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
