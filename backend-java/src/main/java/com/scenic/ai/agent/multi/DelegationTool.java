package com.scenic.ai.agent.multi;

import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.observability.AgentMetrics;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * Supervisor 的「委派」工具（P9 建立，Wave 6 收尾）。
 *
 * 多 Agent 编排的做法有两种：
 *   a) Supervisor 用一次 LLM 调用输出 JSON 路由决策，代码里 if/else 分发；
 *   b) **把「委派」做成一个工具**，让 Supervisor 走和普通工具一样的 ReAct 循环。
 *
 * 选 (b) 的理由：路由、交接、多轮委派、失败回灌全部复用已有的循环机制，
 * 不需要为 Supervisor 单独写一套编排代码 —— 这正是「手写循环」灵活性的体现。
 *
 * 递归保护：专家的工具箱由 {@link SpecialistRegistry#toolboxFor} 裁剪，
 * **不包含委派工具**，所以专家不可能再往下委派（物理上防住无限递归）。
 *
 * Wave 6 补上的两件事：
 *   1. **委派次数上限**：每次委派都是一次完整的子循环（模型 + 工具），
 *      同一专家被反复委派会让成本与延迟线性上涨，这里显式拦住；
 *   2. **子 Agent 使用独立记忆键**：原先与主会话共用 memoryKey，
 *      专家的短期记忆会与 Supervisor 的对话混在一起（上下文串味）。
 */
@Component
@Slf4j
public class DelegationTool {

    /** 同一专家在一轮编排内最多被委派几次 */
    private static final int MAX_DELEGATIONS_PER_SPECIALIST = 2;

    private final AgentLoop agentLoop;
    private final SpecialistRegistry registry;
    private final AgentMetrics metrics;

    /**
     * 本轮编排的委派计数：专家名 → 已委派次数。
     *
     * <p><b>2026-11-13 修正（原实现跨请求残留）</b>：上一版用
     * {@code ThreadLocal<Map<String, long[]>>} + 60 秒时间窗口，注释里明明写着
     * 「Tomcat 线程会被复用」，解法却只靠时间窗口，没有按请求隔离。于是：
     *
     * <pre>
     * t=0    请求 A 在 Tomcat 线程 T1 上委派 knowledge 2 次（打满）
     * t=5s   请求 A 结束，T1 回到池里，但计数还留着 {knowledge: [2, t0]}
     * t=8s   请求 B 落到同一条 T1 → 8s &lt; 60s，窗口未过期
     *        → 计数 2 &gt;= 2 → 用户 B 收到「该专家已被委派 2 次，达到上限」
     * </pre>
     *
     * <p>这是 D01 那个 ThreadLocal 坑的另一个变种：之前是「跨线程读不到」，
     * 现在是「跨请求读到别人的」。<b>用时间近似生命周期，永远会在边界上出错</b> ——
     * 时间窗口只能猜「上一轮大概结束了没」，猜错就是串号。
     *
     * <p>现在改成<b>显式生命周期</b>：编排器在每轮开始时 {@link #beginRun()}，
     * 结束时 {@link #endRun()}（放在 finally 里）。计数表每轮新建、用完即弃，
     * 不需要时间窗口，也不需要过期清理 —— 因为它压根不会活过一轮。
     *
     * <p>为什么还是 ThreadLocal 而不是 {@code ConcurrentHashMap<会话键, 计数>}：
     * 一轮编排跑在同一条线程上，ThreadLocal 天然做到「并发请求各算各的」，
     * 无锁、无容量增长、无淘汰策略。用 Map 按会话键分桶当然也能隔离，
     * 但那需要自己管过期（否则键无限增长），而这里的生命周期本来就有明确边界。
     */
    private final ThreadLocal<Map<String, Integer>> runCounts = new ThreadLocal<>();

    public DelegationTool(AgentLoop agentLoop, SpecialistRegistry registry, AgentMetrics metrics) {
        this.agentLoop = agentLoop;
        this.registry = registry;
        this.metrics = metrics;
    }

    /**
     * 开启一轮编排：把计数表重置为空。
     *
     * <p>由 {@code MultiAgentOrchestrator} 在每轮开始前调用。**必须与 {@link #endRun()}
     * 成对出现**（endRun 放 finally），否则线程带着计数回到池里，就是修复前的老问题。
     */
    public void beginRun() {
        runCounts.set(new HashMap<>());
    }

    /**
     * 结束一轮编排：清掉计数表。
     *
     * <p>用 {@code remove()} 而不是 {@code set(empty)} —— remove 会连带清掉
     * ThreadLocalMap 里的 entry，长期不用的线程不会留下残留对象。
     */
    public void endRun() {
        runCounts.remove();
    }

    /**
     * 取当前轮的计数表。
     *
     * <p>如果拿到 null，说明调用方没走 {@code beginRun} —— 正常路径下不可能发生
     * （单 Agent 模式的工具箱里没有委派工具）。这里兜底建一份临时表而不是抛 NPE，
     * 但要 warn 出来：<b>这份兜底表不会被 endRun 清理，正是原缺陷的翻版</b>，
     * 一旦这条日志出现，说明工具箱装配出了问题。
     */
    private Map<String, Integer> currentRunCounts() {
        Map<String, Integer> counts = runCounts.get();
        if (counts == null) {
            counts = new HashMap<>();
            runCounts.set(counts);
            log.warn("[SUPERVISOR] 委派工具被调用时没有活跃的编排轮次（缺 beginRun），"
                    + "已退化为线程级临时计数 —— 请检查工具箱装配，这条路径会跨请求残留");
        }
        return counts;
    }

    @Tool("把任务委派给合适的专家 Agent 处理，返回专家的处理结果。"
            + "可选专家：knowledge（景区知识顾问）、itinerary（行程规划师）、operations（运营实况分析师）。"
            + "当问题涉及多个领域时，可以分别委派给不同专家，最后由你汇总。")
    public String delegateToSpecialist(
            @ToolMemoryId String baseKey,
            @P("专家名称，可取：knowledge、itinerary、operations") String agentName,
            @P("交给这位专家的具体任务，要说清楚要它做什么") String task) {

        SpecialistRegistry.Specialist specialist = registry.find(agentName);
        if (specialist == null) {
            String msg = "错误：不存在名为「" + agentName + "」的专家。可选：" + registry.names();
            log.warn(msg);
            return msg;
        }

        // 委派次数上限（按「轮」计数，见 runCounts 的说明）
        Map<String, Integer> counts = currentRunCounts();
        int used = counts.getOrDefault(agentName, 0);
        if (used >= MAX_DELEGATIONS_PER_SPECIALIST) {
            metrics.degrade("delegation_limit");
            String msg = "错误：本轮编排内「" + agentName + "」已被委派 " + used
                    + " 次，达到上限（" + MAX_DELEGATIONS_PER_SPECIALIST
                    + "）。请基于已获得的结果作答，或改派其他专家。";
            log.warn("[SUPERVISOR] {}", msg);
            return msg;
        }
        int attempt = used + 1;
        counts.put(agentName, attempt);

        // Wave 6 · 子 Agent 用**独立记忆键**：任务描述已由 Supervisor 完整给出，
        // 专家不依赖共享的短期对话上下文，独立键反而避免了上下文串味。
        // 2026-10-29（D01）：baseKey 由 @ToolMemoryId 注入。原实现读 ThreadLocal，
        // 而工具跑在独立线程池里，读到的永远是空串 → 键退化成 "specialist:knowledge:"，
        // 所有游客共用一份专家记忆（跨用户偏好串号）。
        String specialistKey = "specialist:" + agentName + ":" + (baseKey == null ? "" : baseKey);

        log.info("[SUPERVISOR] 委派 -> {}（{}）本轮第 {} 次：{}",
                specialist.name(), specialist.title(), attempt, task);

        AgentLoop.Result result = agentLoop.runWith(
                specialistKey, specialistKey, task,
                registry.toolboxFor(specialist),
                registry.promptFor(specialist));

        log.info("[SUPERVISOR] {} 返回（{} 步 / {} 次工具调用）",
                specialist.name(), result.stepCount(), result.toolCallCount());
        return "【来自" + specialist.title() + "的回答】\n" + result.answer();
    }
}
