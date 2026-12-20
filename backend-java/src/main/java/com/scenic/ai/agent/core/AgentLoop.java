package com.scenic.ai.agent.core;

import com.scenic.ai.observability.AgentMetrics;
import com.scenic.ai.gateway.cache.AnswerCacheFacade;
import com.scenic.ai.memory.LongTermMemory;
import com.scenic.ai.memory.ShortTermMemory;
import com.scenic.ai.util.TokenCounter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * P7 · ReAct Agent 循环（reason → act → observe），由本项目**自己实现**而不是交给框架黑盒。
 *
 * P8 叠加的三块能力：
 *   1. **语义缓存**：命中直接返回，跳过整条链路（延迟秒级→毫秒级，省一次完整模型调用）；
 *   2. **三层记忆**：短期滑窗（Redis）+ 会话摘要（Redis）+ 长期偏好（pgvector），
 *      在每轮开始时注入系统提示词；
 *   3. **可观测**：每次循环、每次工具调用、缓存命中、记忆写入都打点。
 *
 * 可靠性设计（P7 验收要求）：
 *   - **最大步数**：`agent.max-steps`，防止模型反复调工具陷入死循环；
 *   - **整体超时**：`agent.timeout-seconds`，每步开始前检查，超时即降级返回；
 *   - **工具异常回灌**：由 {@link AgentToolbox#execute} 转成错误文本，模型能读到并自纠；
 *   - **模型异常降级**：模型调用失败返回友好提示，不让请求崩掉；
 *   - **强制收口**：达到步数上限后，去掉工具再问一次，让模型基于已有观察作答。
 */
@Service
@Slf4j
public class AgentLoop {

    /** 单步记录 */
    public record Step(int step, String toolName, String arguments, String observation, boolean failed) {}

    /** 一轮 Agent 执行结果 */
    public record Result(String answer, List<Step> steps, int stepCount, boolean converged, String stopReason) {
        public int toolCallCount() {
            return steps.size();
        }
    }

    private static final String FALLBACK_ANSWER = "抱歉，我这边暂时没能组织出合适的回答，能换个问法再试一次吗？";
    private static final String MODEL_ERROR_ANSWER = "抱歉，AI 服务暂时不可用，请稍后再试。";

    private final ChatModel chatModel;
    private final AgentToolbox toolbox;
    private final ShortTermMemory shortTermMemory;
    private final LongTermMemory longTermMemory;
    /**
     * 2026-11-10：缓存的唯一入口。
     *
     * <p>改造前这里注入的是 {@code SemanticCache}，AgentLoop 自己判断
     * 「有没有用实时工具」「要不要写缓存」。现在那些判定全部收进 facade ——
     * 这个类只负责提供两个它才知道的事实：**是不是首轮**、**注入了多少条长期偏好**。
     */
    private final AnswerCacheFacade answerCache;
    private final AgentMetrics metrics;
    private final String baseSystemPrompt;
    private final int maxSteps;
    private final long timeoutSeconds;
    private final int maxToolsPerStep;
    /**
     * 上下文 token 预算（2026-11-09 起统一为 token 口径，原先是字符）。
     *
     * <p>预算覆盖「system 固定部分（人设 + 长期偏好 + 摘要）+ 历史消息」，
     * 超出时从**最旧的轮次**开始丢弃。人设不可丢，所以历史拿到的永远是剩余预算。
     */
    private final int maxContextTokens;
    /** token 估算器（cl100k_base），用于预算计算与裁剪 */
    private final TokenCounter tokenCounter;

    /**
     * 本次请求所有工具结果的**累计** token 上限（2026-11-09，缺陷 3）。
     *
     * <p>为什么需要：{@code maxContextTokens} 只管 system + 历史消息，
     * 而工具结果是**另一条路**直接 {@code messages.add(ToolExecutionResultMessage...)} 的 ——
     * 它不进那个预算。
     *
     * <p>最坏情况：6 步 × 每步最多 4 个工具 × 每次 1500 字 ≈ 36000 字，
     * 是「10000 token 预算」的三四倍。就算只调两次知识库（先查景点、再查门票规则），
     * 也已经 3000 字。真正决定上下文上限的，是
     * {@code maxSteps × maxToolsPerStep × 单次工具输出}，而这三个数原先没有任何一处联合校验。
     */
    private final int maxToolTokens;

    /** 单次工具结果的 token 上限。超过即截断并标注，避免一条就吃掉整个预算。 */
    private final int maxToolResultTokens;

    /**
     * 收口调用的最低剩余预算（2026-11-13 · 缺陷：收口不受整体超时约束）。
     *
     * <p>剩余预算低于这个值时，不调模型，直接给兜底话术 ——
     * 一次收口调用正常要 2~5 秒，剩余预算比这还少，大概率跑不完。
     * 而模型客户端的 HTTP 超时是 120 秒，真等下去最坏能把「120 秒的整体预算」
     * 拖成 240 秒。
     */
    private final long convergeMinBudgetMs;
    /** Wave 5 · 流式路径专用（SSE）；同步路径仍用 chatModel */
    private final StreamingChatModel streamingChatModel;
    /** 2026-10-29（D13）· 摘要异步执行（单线程，保证同一会话的摘要串行、不互相覆盖） */
    private final Executor summaryExecutor;

    public AgentLoop(ChatModel chatModel,
                     StreamingChatModel streamingChatModel,
                     AgentToolbox toolbox,
                     ShortTermMemory shortTermMemory,
                     LongTermMemory longTermMemory,
                     AnswerCacheFacade answerCache,
                     AgentMetrics metrics,
                     @Qualifier("summaryExecutor") Executor summaryExecutor,
                     @Value("${agent.max-steps:6}") int maxSteps,
                     @Value("${agent.timeout-seconds:120}") long timeoutSeconds,
                     @Value("${agent.max-tools-per-step:4}") int maxToolsPerStep,
                     @Value("${agent.context.max-tokens:10000}") int maxContextTokens,
                     @Value("${agent.context.max-tool-tokens:10000}") int maxToolTokens,
                     @Value("${agent.context.max-tool-result-tokens:3400}") int maxToolResultTokens,
                     @Value("${agent.converge-min-budget-ms:5000}") long convergeMinBudgetMs,
                     TokenCounter tokenCounter,
                     @Value("${agent.system-prompt:prompts/scenic-agent-system.txt}") String systemPromptPath)
            throws IOException {
        this.chatModel = chatModel;
        this.streamingChatModel = streamingChatModel;
        this.toolbox = toolbox;
        this.shortTermMemory = shortTermMemory;
        this.longTermMemory = longTermMemory;
        this.answerCache = answerCache;
        this.metrics = metrics;
        this.summaryExecutor = summaryExecutor;
        this.maxSteps = Math.max(maxSteps, 1);
        this.timeoutSeconds = timeoutSeconds;
        // Wave 1 · 单步工具上限：模型一次返回过多工具调用会放大延迟与成本
        this.maxToolsPerStep = Math.max(1, maxToolsPerStep);
        // 上下文预算：下限 256 token。配置写错（比如填了 0）时不至于把历史全关掉，
        // 但也不设太高 —— 人设本身就占 ~1000 token，预算小于它时历史自然是空的，
        // 那是正确降级（人设必留），不需要在这里兜。
        this.maxContextTokens = Math.max(256, maxContextTokens);
        this.tokenCounter = tokenCounter;
        // 工具结果预算：累计上限至少要比单次上限大，否则第一条就被截断没有意义
        this.maxToolResultTokens = Math.max(100, maxToolResultTokens);
        this.convergeMinBudgetMs = Math.max(0, convergeMinBudgetMs);
        this.maxToolTokens = Math.max(this.maxToolResultTokens, maxToolTokens);
        log.info("上下文预算：{} token（工具结果累计 {} / 单次 {}），最坏总上下文约 {} token",
                maxContextTokens, this.maxToolTokens, this.maxToolResultTokens,
                maxContextTokens + this.maxToolTokens);
        // 从 classpath（类路径）中读取一个文本文件，把它的全部内容作为字符串加载到内存，赋值给 baseSystemPrompt 字段
        this.baseSystemPrompt = new ClassPathResource(systemPromptPath)
                .getContentAsString(StandardCharsets.UTF_8);
        log.info("AgentLoop 就绪：最大步数 {}，整体超时 {}s，单步工具上限 {}，工具 {} 个",
                this.maxSteps, this.timeoutSeconds, this.maxToolsPerStep, toolbox.size());
    }

    public Result run(String sessionId, String userMessage) {
        return run(sessionId, sessionId, userMessage);
    }

    /**
     * @param memoryKey 长期记忆的归属键：登录用户 = userId，匿名 = 前端持久化的 visitorId，
     *                  退化为 sessionId（此时记忆只在本会话内有效）
     */
    public Result run(String sessionId, String memoryKey, String userMessage) {
        return runWith(sessionId, memoryKey, userMessage, toolbox, baseSystemPrompt);
    }

    /**
     * 用**指定的工具箱**跑一轮，系统提示词仍用内置人设（2026-12-11）。
     *
     * <p>用途只有一个：按意图裁剪工具集（{@link ToolSelector}）。
     * 裁出来的子工具箱由调用方派生，循环本身不需要知道「为什么这套工具只有 6 个」——
     * 它只需要照常跑 ReAct、照常回灌工具异常。这也是不把裁剪逻辑写进循环的原因：
     * 「一次请求用哪套工具」属于路由决策，和「怎么跑循环」是两件事。
     *
     * <p>与 {@link #runWith} 的区别：那个方法要连提示词一起换（多 Agent 的 Supervisor 用它），
     * 这里只换工具。两个方法分开写，是为了让调用点一眼看出「换的是什么」。
     */
    public Result runWithToolbox(String sessionId, String memoryKey, String userMessage,
                                 AgentToolbox agentToolbox) {
        return runWith(sessionId, memoryKey, userMessage, agentToolbox, baseSystemPrompt);
    }

    /**
     * P9 · 可注入工具箱与系统提示词的循环入口。
     * 多 Agent 编排时：Supervisor 传「只含委派工具」的工具箱，各专家传「按名单裁剪」的工具箱。
     */
    public Result runWith(String sessionId, String memoryKey, String userMessage,
                          AgentToolbox agentToolbox, String systemPrompt) {
        metrics.runStarted();

        // ===== 组装 system 文本 =====
        // 2026-11-09：近期对话不再拼进 system 文本，而是还原成真实的
        // UserMessage / AiMessage 按顺序排进消息数组。模型不必再从「游客: …」这种
        // 文字前缀里推断谁说的，轮次结构由消息本身的 role 表达。
        //
        // 2026-11-10：**先只取长期偏好，不拼 system**。
        // 缓存的条件 B 只需要「有没有注入偏好」这个数字，而拼完整 system 还要
        // 读一次会话摘要（Redis GET）+ 字符串拼接 —— 缓存命中时这些都是白做的。
        // 所以顺序是：recall → 查缓存 → 命中就返回（不拼）→ 未命中才拼。
        boolean firstTurn = shortTermMemory.size(sessionId) == 0;
        List<String> preferences = recallPreferences(memoryKey, userMessage);

        // ===== P8：语义缓存命中则直接返回，跳过整条链路 =====
        AnswerCacheFacade.CacheContext cacheCtx = new AnswerCacheFacade.CacheContext(
                userMessage, sessionId, firstTurn, preferences.size());
        var cached = answerCache.lookup(cacheCtx);
        if (cached.isPresent()) {
            // D16：命中缓存也要记进滑窗，否则下一轮的指代（"它"）无处可解。
            // 2026-11-09：改用 rememberTurn —— 缓存命中也必须检查窗口，
            // 否则热门问题反复命中时，滑窗外的内容既不在 recent() 里、也没进摘要（会彻底消失）。
            // syncFallback=false：这类请求要的就是快，不能为摘要同步调 LLM。
            rememberTurn(sessionId, userMessage, cached.get(), false);
            log.info("[CACHE] 命中，跳过 Agent 循环（question={}）", userMessage);
            return new Result(cached.get(), List.of(), 0, true, "CACHE_HIT");
        }

        // 未命中，现在才值得拼 system
        String systemText = withGuestWriteGuard(
                assembleSystem(systemPrompt, sessionId, preferences), memoryKey);
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from(systemText));
        // 剩余预算归零而不是留负数：system 本身超预算时（配置填得很小），
        // 负数进 selectWindow 虽然也能靠「至少保留最近 1 轮」兜住，
        // 但日志打出「上下文预算 -300 token」会让人以为哪里算错了。
        int historyBudget = Math.max(0, maxContextTokens - tokenCounter.count(systemText));
        messages.addAll(loadRecentMessages(sessionId, historyBudget));
        messages.add(UserMessage.from(userMessage));

        // 2026-11-09（缺陷 3）：本次请求工具结果的累计占用，用于 capToolResult 的闸门 2
        int toolTokensUsed = 0;

        List<Step> trace = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;

        for (int step = 1; step <= maxSteps; step++) {
            if (System.currentTimeMillis() > deadline) {
                log.warn("Agent 整体超时（{}s），已执行 {} 步，降级返回", timeoutSeconds, step - 1);
                metrics.runAborted();
                String closing = convergeAfterAbort(messages, deadline);
                // D16：超时也记录（有内容才记），下一轮才有上下文
                recordDegradedTurn(sessionId, userMessage, closing);
                return new Result(closing, trace, step - 1, false, "TIMEOUT");
            }

            AiMessage aiMessage;
            long modelStart = System.currentTimeMillis();
            try {
                ChatResponse response = chatModel.chat(ChatRequest.builder()
                        .messages(messages)
                        .toolSpecifications(agentToolbox.specifications())
                        .build());
                aiMessage = response.aiMessage();
                // Wave 3：token 计数已下移到 RoutedChatModel —— 只有路由层知道本次回答
                // 实际由哪个候选产出，成本才能按模型（flash / pro）归因
            } catch (Exception e) {
                metrics.agentStep(step, "model", System.currentTimeMillis() - modelStart);
                log.error("Agent 第 {} 步模型调用失败: {}", step, e.getMessage(), e);
                metrics.runAborted();
                // 2026-11-10（缺陷 14/15）：请求级失败。与调用级的
                // scenic.llm.route.calls{result=failure} 并列 ——
                // 那个数说「模型自身失败了几次」，这个数说「用户遇到了几次失败」。
                metrics.runFailed();
                metrics.degrade("model");
                return new Result(MODEL_ERROR_ANSWER, trace, step - 1, false, "MODEL_ERROR");
            }
            // Wave 3 · 单步耗时：回答「整轮延迟耗在哪一步、是模型慢还是工具慢」
            metrics.agentStep(step, "model", System.currentTimeMillis() - modelStart);
            messages.add(aiMessage);

            // 终止条件：模型不再请求工具，说明它认为可以作答了
            if (!aiMessage.hasToolExecutionRequests()) {
                String answer = aiMessage.text();
                if (answer == null || answer.isBlank()) {
                    answer = FALLBACK_ANSWER;
                }
                metrics.runConverged();
                rememberTurn(sessionId, userMessage, answer);
                // 2026-11-10：写入判定全部收进 facade（条件 A/B/C + 答案侧兜底 + TTL 分类）。
                // 这里只负责把「本轮用了哪些工具」这个只有它知道的事实传进去。
                answerCache.store(cacheCtx, answer,
                        trace.stream().map(Step::toolName).distinct().toList());
                log.info("Agent 收敛：共 {} 步、{} 次工具调用", step, trace.size());
                return new Result(answer, trace, step, true, "CONVERGED");
            }

            // act → observe
            // 记忆归属键通过 execute 的第二个参数（memoryId）传给工具，
            // 由 @ToolMemoryId 标注的参数接收 —— 不再依赖 ThreadLocal（D01：工具跑在
            // 独立线程池里，ThreadLocal 跨不过去，记忆写入曾经因此 100% 失败）
            List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
            // Wave 1 · 单步工具数上限：超出部分不执行，直接以失败文本回灌，
            // 让模型知道"这一步要的太多了"，而不是无限放大本步的耗时与成本。
            if (requests.size() > maxToolsPerStep) {
                log.warn("第 {} 步请求了 {} 个工具，超过单步上限 {}，仅执行前 {} 个",
                        step, requests.size(), maxToolsPerStep, maxToolsPerStep);
            }
            for (int i = 0; i < requests.size(); i++) {
                ToolExecutionRequest request = requests.get(i);

                if (i >= maxToolsPerStep) {
                    metrics.toolFailed(request.name());
                    String rejected = "工具「" + request.name() + "」执行失败：单步工具调用数超过上限（"
                            + maxToolsPerStep + "），本次未执行。请在下一步再调用它。";
                    trace.add(new Step(step, request.name(), request.arguments(), rejected, true));
                    messages.add(ToolExecutionResultMessage.from(request, rejected));
                    continue;
                }

                // Wave 3：工具指标带工具名，并记录单步耗时（phase=tool）
                metrics.toolCalled(request.name());
                long toolStart = System.currentTimeMillis();
                // 2026-11-09（缺陷 10）：把 deadline 传下去 —— 原先只在每步开头检查一次，
                // 单步 4 个工具 × 15 秒 = 60 秒能整段越过它（总耗时实际 180 秒）。
                // 现在每个工具执行前都会看剩余预算，单次等待也不会超过它。
                String observation = agentToolbox.execute(request, memoryKey, deadline);
                metrics.agentStep(step, "tool", System.currentTimeMillis() - toolStart);
                boolean failed = observation.contains("执行失败：");
                if (failed) {
                    metrics.toolFailed(request.name());
                }
                trace.add(new Step(step, request.name(), request.arguments(), observation, failed));
                // 2026-11-09（缺陷 3）：工具结果也进预算。原先这里直接 add 原文，
                // 6 步 × 4 工具 × 1500 字能堆到几万字，完全绕过 maxContextTokens。
                CappedToolResult capped = capToolResult(observation, toolTokensUsed, request.name());
                toolTokensUsed += capped.tokens();
                messages.add(ToolExecutionResultMessage.from(request, capped.text()));
            }
        }

        log.warn("Agent 达到最大步数 {}，触发强制收口", maxSteps);
        metrics.runAborted();
        String closing = convergeAfterAbort(messages, deadline);
        // D16：步数上限也记录（有内容才记）
        recordDegradedTurn(sessionId, userMessage, closing);
        return new Result(closing, trace, maxSteps, false, "MAX_STEPS");
    }

    /**
     * Wave 5 · 流式输出回调（由 SSE 端点实现）。
     *
     * 事件语义：
     *   onStepStart → 某步开始（前端可提示"正在检索/思考"）
     *   onToken     → **正式回答**的增量文本
     *   onDiscard   → 撤销某步已显示的文本（该步其实在请求工具，不是最终答案）
     *   onStepEnd   → 某步结束（usedTools 标明该步是否调了工具）
     *   onDone      → 最终完整答案（前端用它做兜底校验）
     */
    public interface StreamSink {
        /**
         * 会话标识下发（Wave 5 补漏）。
         *
         * 为什么需要：sessionId 由**服务端**在首次对话时生成（见 ChatServiceImpl.chatStream），
         * 若不下发给前端，前端就无从把后续消息关联到同一会话 —— 表现为「每次提问都新建会话，
         * 历史对话列表里一堆一条消息的会话」，且客户端重放时可能命中别人的会话归属校验。
         * 因此在会话确定后、生成开始前，先把它推给前端。
         */
        default void onSession(String sessionId) {}

        default void onStepStart(int step) {}

        void onToken(int step, String token);

        default void onDiscard(int step) {}

        default void onStepEnd(int step, boolean usedTools) {}

        // 仅传递计数、耗时和工具名，不输出参数、用户记忆或模型上下文。
        default void onExecution(java.util.Map<String, Object> event) {}

        /**
         * 2026-12-10 · 步结束，并带上这一步**实际调用过的工具名**。
         *
         * <p>为什么要多这个参数：前端原来只能显示「第 N 步：已调用工具」，
         * 观众看不出 Agent 在干什么（是查门票、订餐厅还是算路线），
         * 感知上就是「卡住了」。带上工具名之后，前端可以翻成
         * 「已查询 3 项：门票价格 · 餐厅座位 · 步行距离」这样的摘要。
         *
         * <p>默认实现转调两参版本 —— 测试桩、后台任务等不关心 UI 的调用方不用改。
         */
        default void onStepEnd(int step, boolean usedTools, java.util.List<String> tools) {
            onStepEnd(step, usedTools);
        }

        /**
         * 工具产出的结构化卡片（JSON）。
         *
         * <p>默认空实现：测试桩、后台任务等不关心 UI 的调用方不用改。
         * 卡片不进入模型上下文 —— AgentToolbox 已经把 CARD_JSON 信封拆掉，
         * 模型只看到自然语言 observation。前端用它渲染订单/预约/地图卡片。
         */
        default void onToolResult(int step, String toolName, String cardJson) {
        }

        void onDone(String answer);

        void onError(String message);

        /**
         * 2026-10-29（D14）· 客户端是否已经离开。
         *
         * <p>默认 {@code false}：同步路径没有「取消」这个概念，其它实现（测试桩）也不必被迫关心它。
         * SSE 路径由 {@code ChatController} 绑定到 emitter 的断连标记上。
         *
         * <p>为什么需要这个回调：{@code push()} 在 send 失败时会置位「客户端已断」，
         * 但那个标记只在 push 内部自查 —— 循环完全不知道。于是用户关掉页面后，
         * 服务端照样跑满 120 秒、照样调工具、照样烧 token。流式接口比同步更糟：
         * 同步接口至少「写响应失败」会让请求早点结束，流式的写失败被 push 吞掉了。
         */
        default boolean isCancelled() {
            return false;
        }
    }

    /**
     * Wave 5 · 流式执行（SSE 路径）。与 {@link #runWith} 同构 ——
     * 同样的步数上限、整体超时、工具执行与异常回灌、记忆与缓存写入、强制收口，
     * 唯一区别是**模型输出以增量回调实时推给前端**，因此首字延迟不再等于整轮耗时。
     *
     * 两个关键取舍（写在这里，因为它们决定了这套实现能不能用）：
     *
     *   ① **只推 onPartialResponse**。本项目的 DeepSeek flash 会输出大量推理 token
     *      （实测占输出的大头），它们走 onPartialThinking 回调 —— 这里不作实现（默认丢弃）。
     *      否则用户会看到满屏内部思考。这是流式在本项目能用的前提。
     *
     *   ② **推流时无法预判哪一步是最终答案**。所以约定「每步 token 带 step 标记；
     *      步结束时若该步请求了工具，就发 onDiscard(step) 让前端撤销」——
     *      正确性由这个撤销协议兜底，而不是靠猜测。
     */
    public Result runStreaming(String sessionId, String memoryKey, String question, StreamSink sink) {
        return runStreamingWith(sessionId, memoryKey, question, toolbox, baseSystemPrompt, sink);
    }

    /** 流式版本的工具箱覆盖（与 {@link #runWithToolbox} 对称，供按意图裁剪使用） */
    public Result runStreamingWithToolbox(String sessionId, String memoryKey, String question,
                                          AgentToolbox agentToolbox, StreamSink sink) {
        return runStreamingWith(sessionId, memoryKey, question, agentToolbox, baseSystemPrompt, sink);
    }

    /**
     * 带工具箱与 system prompt 覆盖的流式版本 —— 与 {@link #runWith} 对称，
     * 供多 Agent 的 Supervisor 使用（它的工具箱里只有一个委派工具，提示词也不同）。
     *
     * <p><b>2026-11-13</b>：新增这个方法之前，流式路径<b>没有</b>覆盖入口，
     * 于是 {@code ChatServiceImpl.chatStream} 只能调无覆盖版本 ——
     * 多 Agent 开关对 SSE 完全无效，而且没有任何报错或日志（详见
     * {@code MultiAgentOrchestrator#orchestrateStreaming} 的说明）。
     *
     * <p>实现上刻意让<b>参数名与字段名相同</b>：方法体是从 {@code runStreaming} 原样搬来的，
     * 里面的 {@code toolbox.specifications()}、{@code toolbox.execute(...)}、
     * {@code assembleSystem(baseSystemPrompt, ...)} 因此不需要任何改动，
     * 直接指向参数而不是字段。改名为 {@code agentToolbox}（runWith 就是这么做的）
     * 虽然更符合「别遮蔽字段」的常规建议，但会让这段 200 行的循环体多出十几处机械替换 ——
     * 在这种「只加一层参数」的改动里，<b>改得越少，改错的机会越少</b>。
     */
    public Result runStreamingWith(String sessionId, String memoryKey, String question,
                                   AgentToolbox toolbox, String baseSystemPrompt, StreamSink sink) {
        metrics.runStarted();

        // 1. 只取长期偏好（缓存的条件 B 需要），先不拼 system —— 理由见 runWith
        boolean firstTurn = shortTermMemory.size(sessionId) == 0;
        List<String> preferences = recallPreferences(memoryKey, question);

        // 2. 缓存命中：流式路径同样受益（直接给完整答案，不再调模型）
        AnswerCacheFacade.CacheContext cacheCtx = new AnswerCacheFacade.CacheContext(
                question, sessionId, firstTurn, preferences.size());
        java.util.Optional<String> cached = answerCache.lookup(cacheCtx);
        if (cached.isPresent()) {
            String answer = cached.get();
            // D16：命中缓存同样要记进滑窗（与同步路径一致）。
            // 2026-11-09：与同步路径一样改用 rememberTurn，缓存命中也检查窗口。
            rememberTurn(sessionId, question, answer, false);
            // 缓存命中也以 token 事件下发：前端只维护一条渲染路径（收到 token 就追加），
            // 不必为「缓存命中」单独写分支。内容与 done 完全一致，只是少了逐字延迟。
            sink.onExecution(java.util.Map.of("kind", "cache"));
            sink.onToken(0, answer);
            sink.onDone(answer);
            return new Result(answer, List.of(), 0, true, "CACHE_HIT");
        }

        sink.onExecution(java.util.Map.of("kind", "selection", "total", this.toolbox.size(), "selected", toolbox.size()));
        String systemText = withGuestWriteGuard(
                assembleSystem(baseSystemPrompt, sessionId, preferences), memoryKey);

        // 与同步路径同一套三段式（见 runWith）：改了这里必须同步改那里，
        // 否则流式与非流式看到的历史结构不一致，同一个问题两条路径答得不一样。
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(SystemMessage.from(systemText));
        // 与 runWith 同样的归零处理（剩余预算可能为负）
        int historyBudget = Math.max(0, maxContextTokens - tokenCounter.count(systemText));
        messages.addAll(loadRecentMessages(sessionId, historyBudget));
        messages.add(UserMessage.from(question));

        // 与 runWith 同一套工具结果预算（缺了这里，流式就是无底洞）
        int toolTokensUsed = 0;

        List<Step> trace = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;

        for (int step = 1; step <= maxSteps; step++) {
            // D14：每一步开始前先看客户端还在不在。放在模型调用**之前**而不是之后，
            // 是为了真正省掉下一次模型调用 —— 那才是成本大头。
            if (sink.isCancelled()) {
                metrics.degrade("client_gone");
                log.info("[STREAM] 客户端已断开，第 {} 步前中止（已执行 {} 步、{} 次工具调用）",
                        step, step - 1, trace.size());
                return new Result("", trace, step - 1, false, "CLIENT_GONE");
            }
            if (System.currentTimeMillis() > deadline) {
                log.warn("[STREAM] Agent 整体超时（{}s），已执行 {} 步，收口返回", timeoutSeconds, step - 1);
                metrics.runAborted();
                String closing = convergeAfterAbort(messages, deadline);
                recordDegradedTurn(sessionId, question, closing);
                sink.onDone(closing);
                return new Result(closing, trace, step - 1, false, "TIMEOUT");
            }

            sink.onStepStart(step);
            long modelStart = System.currentTimeMillis();
            final int currentStep = step;

            java.util.concurrent.atomic.AtomicReference<ChatResponse> responseRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Throwable> errorRef =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

            try {
                streamingChatModel.chat(
                        ChatRequest.builder()
                                .messages(messages)
                                .toolSpecifications(toolbox.specifications())
                                .build(),
                        new dev.langchain4j.model.chat.response.StreamingChatResponseHandler() {
                            @Override
                            public void onPartialResponse(String partialResponse) {
                                // 只推正式回答；推理增量走 onPartialThinking（此处不实现 = 丢弃）
                                sink.onToken(currentStep, partialResponse);
                            }

                            @Override
                            public void onCompleteResponse(ChatResponse response) {
                                responseRef.set(response);
                                latch.countDown();
                            }

                            @Override
                            public void onError(Throwable error) {
                                errorRef.set(error);
                                latch.countDown();
                            }
                        });

                if (!latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new java.util.concurrent.TimeoutException("流式模型调用超时");
                }
                if (errorRef.get() != null) {
                    throw new RuntimeException(errorRef.get());
                }
            } catch (Exception e) {
                metrics.agentStep(step, "model", System.currentTimeMillis() - modelStart);
                log.error("[STREAM] 第 {} 步模型调用失败: {}", step, e.getMessage(), e);
                metrics.runAborted();
                metrics.runFailed();
                metrics.degrade("model");
                sink.onError(MODEL_ERROR_ANSWER);
                return new Result(MODEL_ERROR_ANSWER, trace, step - 1, false, "MODEL_ERROR");
            }
            metrics.agentStep(step, "model", System.currentTimeMillis() - modelStart);

            ChatResponse response = responseRef.get();
            var modelEvent = new java.util.LinkedHashMap<String, Object>();
            modelEvent.put("kind", "model");
            modelEvent.put("step", step);
            modelEvent.put("ms", System.currentTimeMillis() - modelStart);
            if (response != null && response.tokenUsage() != null) {
                modelEvent.put("tokens", response.tokenUsage().totalTokenCount());
            }
            sink.onExecution(modelEvent);
            AiMessage aiMessage = response == null ? null : response.aiMessage();
            if (aiMessage == null) {
                metrics.runAborted();
                sink.onError(MODEL_ERROR_ANSWER);
                return new Result(MODEL_ERROR_ANSWER, trace, step - 1, false, "MODEL_ERROR");
            }
            messages.add(aiMessage);

            // 终止条件：模型不再请求工具 → 这一步的文本就是最终答案（已边收边推给前端）
            if (!aiMessage.hasToolExecutionRequests()) {
                String answer = aiMessage.text();
                if (answer == null || answer.isBlank()) {
                    answer = FALLBACK_ANSWER;
                }
                metrics.runConverged();
                rememberTurn(sessionId, question, answer);
                // 同同步路径：判定全部收进 facade，这里只传本轮用到的工具名
                answerCache.store(cacheCtx, answer,
                        trace.stream().map(Step::toolName).distinct().toList());
                sink.onStepEnd(step, false, java.util.List.of());
                sink.onDone(answer);
                log.info("[STREAM] Agent 收敛：共 {} 步、{} 次工具调用", step, trace.size());
                return new Result(answer, trace, step, true, "CONVERGED");
            }

            // 该步请求了工具 → 它的增量文本不是给用户的答案，通知前端撤销
            sink.onDiscard(step);

            // 同同步路径：memoryKey 走 execute 的 memoryId 参数，不再用 ThreadLocal（D01）
            List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
            // 2026-12-10：收集这一步实际执行过的工具名，随 onStepEnd 下发给前端做进度摘要
            List<String> usedToolNames = new ArrayList<>();
            if (requests.size() > maxToolsPerStep) {
                log.warn("[STREAM] 第 {} 步请求了 {} 个工具，超过单步上限 {}",
                        step, requests.size(), maxToolsPerStep);
            }
            for (int i = 0; i < requests.size(); i++) {
                ToolExecutionRequest request = requests.get(i);

                // D14：逐个工具检查。已经断连就不必再发起剩下的工具调用。
                // 这里直接 return 而不是 break —— break 会让循环继续，下一步模型会收到
                // 「有 tool_calls 却没有对应 tool 结果」的非法消息序列。
                if (sink.isCancelled()) {
                    metrics.degrade("client_gone");
                    log.info("[STREAM] 客户端已断开，跳过剩余 {} 个工具调用", requests.size() - i);
                    return new Result("", trace, step, false, "CLIENT_GONE");
                }

                if (i >= maxToolsPerStep) {
                    metrics.toolFailed(request.name());
                    String rejected = "工具「" + request.name() + "」执行失败：单步工具调用数超过上限（"
                            + maxToolsPerStep + "），本次未执行。请在下一步再调用它。";
                    trace.add(new Step(step, request.name(), request.arguments(), rejected, true));
                    messages.add(ToolExecutionResultMessage.from(request, rejected));
                    continue;
                }

                metrics.toolCalled(request.name());
                usedToolNames.add(request.name());
                long toolStart = System.currentTimeMillis();
                // 2026-11-09（缺陷 10）：与同步路径同一套 —— 每个工具执行前检查剩余预算。
                // 流式路径更脆弱：sseExecutor 只有 8 条线程，一条被卡 60 秒就少 1/8 并发。
                //
                // 2026-12-08：用 executeDetailed 拆出「模型文本」与「前端卡片」。
                // 卡片不进入 messages —— 否则模型会看到 JSON 并可能在回答里复述。
                AgentToolbox.Outcome outcome = toolbox.executeDetailed(request, memoryKey, deadline);
                String observation = outcome.text();
                metrics.agentStep(step, "tool", System.currentTimeMillis() - toolStart);
                boolean failed = observation.contains("执行失败：");
                sink.onExecution(java.util.Map.of("kind", "tool", "step", step, "name", request.name(),
                        "ms", System.currentTimeMillis() - toolStart, "failed", failed));
                if (failed) {
                    metrics.toolFailed(request.name());
                }
                trace.add(new Step(step, request.name(), request.arguments(), observation, failed));
                CappedToolResult capped = capToolResult(observation, toolTokensUsed, request.name());
                toolTokensUsed += capped.tokens();
                messages.add(ToolExecutionResultMessage.from(request, capped.text()));
                if (outcome.hasCard()) {
                    sink.onToolResult(step, request.name(), outcome.cardJson());
                }
            }
            sink.onStepEnd(step, true, usedToolNames);
        }

        log.warn("[STREAM] 达到最大步数 {}，触发强制收口", maxSteps);
        metrics.runAborted();
        String closing = convergeAfterAbort(messages, deadline);
        recordDegradedTurn(sessionId, question, closing);
        sink.onDone(closing);
        return new Result(closing, trace, maxSteps, false, "MAX_STEPS");
    }

    /**
     * 组装 system 文本：**人设 + 长期偏好 + 会话摘要**（都是纯文本，留在 system 里）。
     *
     * <p>优先级：基础人设（必留）→ 长期偏好（跨会话，按 memoryKey）→ 会话摘要（按 sessionId）。
     *
     * <h3>2026-11-09 · 近期对话从 system 里搬走</h3>
     *
     * <p>本方法原来还负责把最近几轮拼成「游客: …／导游: …」的文本塞进 system。
     * 那样做的问题：模型看到的是一段**带角色前缀的散文**，它得自己从文字里推断
     * 「哪句是用户说的、哪句是自己答的」，而对话轮次本该由消息结构本身表达。
     * 现在近期轮次由 {@link #loadRecentMessages} 返回结构化的
     * {@code UserMessage} / {@code AiMessage}，按真实顺序排进消息数组。
     *
     * <p>所以本方法只剩「准备静态背景」这一件事，返回值**不含任何历史对话**。
     *
     * <p>Wave 6 留下的约束仍在：短期记忆与摘要都按 <b>sessionId</b> 读写
     * （不能用 memoryKey —— 登录用户的 memoryKey 是 {@code user:{id}}，永远不等于会话 ID，
     * 那样短期记忆会形同虚设）。
     */
    /**
     * 只取长期偏好，**不拼 system**。
     *
     * <p>2026-11-10 从 {@code buildSystemMessage} 里拆出来，因为缓存的条件 B
     * 只需要「有没有注入偏好」这个数字。而拼完整 system 还要读一次会话摘要
     * （Redis GET）并做字符串拼接 —— 缓存命中时这些都是白做的。
     *
     * <p>拆开之后，命中路径的成本是「一次 recall」，未命中路径与原来完全一致。
     */
    private List<String> recallPreferences(String memoryKey, String query) {
        List<String> preferences = longTermMemory.recall(memoryKey, query);
        metrics.memoryRecalled(preferences.size());
        return preferences;
    }

    /**
     * 游客态的工具闸门。
     *
     * <p><b>2026-12-10 收窄过一次：允许 preview，仍禁止 confirm/支付/取消。</b>
     * 上一版是「游客一个写工具都不给用」，理由是预览单挂在 {@code guest-xxx} 身份上、
     * 登录后按 {@code user:{id}} 确认会「归属不匹配」。代价是演示主线「一句话办三件事」
     * 在游客态只出得了一张导航卡 —— 观众看不到 Agent 办事。
     *
     * <p>现在 {@code AuthController.login} 会把该游客名下的**未确认预览单**迁移到
     * {@code user:{id}}（{@code DemoPreviewService.migrateOwner}），那条理由消失了。
     * 于是闸门按「这一步有没有副作用」重划：
     * <ul>
     *   <li><b>放行</b> previewTicketOrder / previewRestaurantReservation —— 预览不产生订单、不扣款、不占库存；</li>
     *   <li><b>禁止</b> confirm / pay / cancel / 查订单 —— 这些必须绑定真实账号，</li>
     * </ul>
     *
     * <p>前端在卡片按钮上也有拦截（双保险），但真正不可绕过的这一层在后端 ——
     * 模型可以被诱导，prompt 可以被越权，这里的判断不会。
     *
     * @param memoryKey 登录用户是 {@code user:{id}}，游客是 {@code guest-xxx} 或 null
     */
    private String withGuestWriteGuard(String systemText, String memoryKey) {
        if (memoryKey != null && memoryKey.startsWith("user:")) {
            return systemText;
        }
        String guard = """
                【当前身份：游客（未登录）】
                可以正常回答问路、景点、票价、演出时间、开放时间这类咨询。
                1. 游客要订门票、预约餐厅时，**照常先调用 previewTicketOrder / previewRestaurantReservation
                   生成预览卡**，然后告诉他「登录后点卡片上的确认就能出票」。
                   不要因为没有登录就跳过预览 —— 单子会在登录时自动迁移到他的账号。
                2. 禁止调用需要账号的工具：confirmTicketOrder、confirmRestaurantReservation、
                   cancelTicketOrder、cancelRestaurantReservation、payOrder、listMyOrders、listUnpaidOrders。
                   游客要求支付、取消或查订单时，回答一句：请先在底部「我的」里登录，登录后我马上帮你办。
                3. 不要说「你得先登录我才办」这类把人挡在门外的话。

                """;
        return guard + systemText;
    }

    /**
     * 拼 system 文本：人设 + 长期偏好 + 会话摘要。
     *
     * <p>不包含任何历史对话 —— 近期轮次由 {@link #loadRecentMessages} 返回结构化的
     * {@code UserMessage} / {@code AiMessage}，按真实顺序排进消息数组。
     *
     * <p>Wave 6 留下的约束仍在：短期记忆与摘要都按 <b>sessionId</b> 读写
     * （不能用 memoryKey —— 登录用户的 memoryKey 是 {@code user:{id}}，永远不等于会话 ID，
     * 那样短期记忆会形同虚设）。
     */
    private String assembleSystem(String basePrompt, String sessionId, List<String> preferences) {
        StringBuilder sb = new StringBuilder(basePrompt);

        // 1) 长期偏好（跨会话共享，按 memoryKey 取，由调用方传入）
        if (!preferences.isEmpty()) {
            sb.append("\n\n【关于这位游客的长期偏好（来自历史对话，可主动利用）】\n");
            for (int i = 0; i < preferences.size(); i++) {
                sb.append(i + 1).append(". ").append(preferences.get(i)).append('\n');
            }
        }

        // 2) 会话摘要（会话内上下文，按 sessionId）
        String summary = shortTermMemory.summary(sessionId);
        if (summary != null && !summary.isBlank()) {
            sb.append("\n\n【本会话此前内容的摘要】\n").append(summary).append('\n');
        }

        return sb.toString();
    }

    /**
     * 读取近期对话并映射成**结构化消息**（2026-11-09 新增）。
     *
     * <p>职责单一：Redis 里的 {@link ShortTermMemory.Turn} → {@code UserMessage} / {@code AiMessage}。
     * 数据来源、轮次边界对齐都复用 {@link ShortTermMemory#recent}（它内部已经做了
     * {@code alignToTurnBoundary}），这里只多做一件事：**按 token 预算裁掉最旧的轮次**。
     *
     * <p>为什么不截断单条内容：截断会制造「半句话」，模型可能把被截断的回答当成完整事实
     * （D23 在 RAG 侧修过同类问题）。预算控制改用「整条丢弃」——宁可少几轮，
     * 也不要留半条。代价是单条特别长时会占掉较多预算，由 {@link #selectWindow} 的
     * 「至少保留最近 1 轮」兜底。
     *
     * @param tokenBudget 可用的 token 预算（已经扣掉 system 固定部分），≤0 表示没有余量
     */
    private List<ChatMessage> loadRecentMessages(String sessionId, int tokenBudget) {
        List<ShortTermMemory.Turn> turns = shortTermMemory.recent(sessionId);
        if (turns.isEmpty()) {
            return List.of();
        }

        List<ShortTermMemory.Turn> window = selectWindow(turns, tokenBudget, tokenCounter::count);
        if (window.size() < turns.size()) {
            metrics.degrade("context_trim");
            log.info("上下文预算 {} token：短期滑窗由 {} 条收敛为最近 {} 条",
                    tokenBudget, turns.size(), window.size());
        }

        List<ChatMessage> result = new ArrayList<>(window.size());
        for (ShortTermMemory.Turn turn : window) {
            if ("user".equals(turn.role())) {
                result.add(UserMessage.from(turn.content()));
            } else {
                // langchain4j 1.20.1 里这个类叫 AiMessage（更新版本才改名为 AssistantMessage）。
                // 用 AiMessage 而非 AssistantMessage，是因为项目现有 import 与 AgentLoop
                // 其余位置（step 循环里取 aiMessage）都基于它，混用会多一层类型转换。
                result.add(AiMessage.from(turn.content()));
            }
        }
        return result;
    }

    /**
     * 按 token 预算从**最新往回**选一段窗口。
     *
     * <p>三条规则，按优先级：
     *
     * <ol>
     *   <li><b>新的优先</b>：从最后一条往前累加，装不下就停 —— 越近的对话越相关。</li>
     *   <li><b>至少保留最近 1 轮</b>（2 条）：预算配得再小，也要让模型看到刚才说了什么，
     *       否则「那它门票多少钱」这类追问会彻底失去指代对象。</li>
     *   <li><b>窗口必须以 user 开头</b>：裁剪的落点可能正好在一条 assistant 上，
     *       那就成了一段「导游先说一句、没有对应的提问」的历史（D20 修过同一个坑，
     *       这里在裁剪后重新对齐一次，因为裁剪会破坏 {@code recent()} 已经对齐好的边界）。</li>
     * </ol>
     *
     * <p>包级可见 + 计数器作为参数传入（{@code ToIntFunction}），是为了能脱离 Redis 单测：
     * 裁剪逻辑是这次改造里唯一有分支的地方，值得有测试盯着。
     *
     * @param turns   按时间正序的轮次（最旧 → 最新）
     * @param budget  token 预算
     * @param counter 文本 → token 数的估算函数
     */
    static List<ShortTermMemory.Turn> selectWindow(List<ShortTermMemory.Turn> turns, int budget,
                                                   java.util.function.ToIntFunction<String> counter) {
        if (turns == null || turns.isEmpty()) {
            return List.of();
        }

        int used = 0;
        int from = turns.size();
        for (int i = turns.size() - 1; i >= 0; i--) {
            int cost = counter.applyAsInt(turns.get(i).content());
            int kept = turns.size() - i;          // 含当前这条，已经保留的条数
            // kept > 2 才检查预算：最近 2 条（1 轮）无条件保留
            if (kept > 2 && used + cost > budget) {
                break;
            }
            used += cost;
            from = i;
        }

        // 对齐到 user 边界：窗口开头是 assistant 时往后挪（丢弃这条没有提问的回答）
        while (from < turns.size() && "assistant".equals(turns.get(from).role())) {
            from++;
        }
        return turns.subList(from, turns.size());
    }

    /** 工具结果被截断时追加的说明，让模型知道内容不完整，而不是当成全文。 */
    private static final String TRUNCATED_MARK = "\n（工具输出超出预算，后续内容已省略）";

    /** 知识库上下文的分块标记。截断时以它为边界，保证不切碎单条参考资料。 */
    private static final String CHUNK_MARKER = "【参考资料";

    /** 工具结果预算守卫的返回：最终进消息的文本 + 它实际占的 token。 */
    private record CappedToolResult(String text, int tokens) {}

    /**
     * 工具结果的预算守卫（2026-11-09，缺陷 3）。
     *
     * <p><b>要解决的问题</b>：{@code maxContextTokens} 只约束 system + 历史消息，
     * 工具结果是另一条路直接进 {@code ToolExecutionResultMessage} 的，原先完全不受控。
     * 6 步 × 4 工具 × 每次 1500 字 ≈ 36000 字，比整个对话预算还大几倍。
     *
     * <p><b>两道闸门</b>：
     * <ol>
     *   <li>单次上限：一条工具结果不能吃掉整个预算（默认 2000 token）</li>
     *   <li>累计上限：本次请求所有工具结果加起来不超过（默认 5000 token）</li>
     * </ol>
     *
     * <p>选中「截断」而不是「丢弃」，是因为工具结果的前半段通常最有信息量
     * （知识库切片按相关度排，越靠前越相关）；末尾追加「已截断」标记，
     * 模型能意识到内容不完整，不会把它当全文引用。
     *
     * <p>累计超限时改为返回一句省略说明：此时前面的工具结果已经足够，
     * 再塞一条长文本只会稀释注意力。
     *
     * @param alreadyUsed 本次请求此前所有工具结果已占的 token
     */
    private CappedToolResult capToolResult(String observation, int alreadyUsed, String toolName) {
        if (observation == null || observation.isEmpty()) {
            return new CappedToolResult("", 0);
        }

        String text = observation;
        int cost = tokenCounter.count(observation);

        // 闸门 1：单次上限
        if (cost > maxToolResultTokens) {
            text = cutWithMark(observation, maxToolResultTokens);
            cost = tokenCounter.count(text);
            metrics.degrade("tool_output_trim");
            log.warn("[TOOL] {} 输出 {} token 超过单次上限 {}，已截断到 {}",
                    toolName, tokenCounter.count(observation), maxToolResultTokens, cost);
        }

        // 闸门 2：累计上限
        int remaining = maxToolTokens - alreadyUsed;
        if (remaining <= 0) {
            metrics.degrade("tool_budget_exhausted");
            log.warn("[TOOL] 本轮工具输出累计已达 {} token，{} 的结果被省略", maxToolTokens, toolName);
            String omitted = "（本次请求的工具输出总量已达上限，该结果已省略。请基于已有信息直接回答。）";
            return new CappedToolResult(omitted, tokenCounter.count(omitted));
        }
        if (cost > remaining) {
            text = cutWithMark(text, remaining);
            cost = tokenCounter.count(text);
            metrics.degrade("tool_output_trim");
            log.warn("[TOOL] {} 结果触发累计预算，截断到 {} token（剩余 {}）",
                    toolName, cost, remaining);
        }
        return new CappedToolResult(text, cost);
    }

    /**
     * 按**语义块边界**截断工具输出（2026-11-09，缺陷 6）。
     *
     * <p>为什么不能直接 {@code tokenCounter.truncate}：
     * {@code HybridRetriever.toContext} 花了大段注释论证「半句话比没有更糟」，
     * 为此专门选了「整块丢弃」；但上层这里按 token 硬切一刀，把最后一条
     * 参考资料切成半句 —— 两层都截断、粒度不同，上层是最后一道，一定赢，
     * 于是「每条资料都完整」的承诺在最外层被破掉。
     *
     * <p>典型断头：
     * <pre>
     * 【参考资料5】(来源: 灵山胜境介绍)
     * 灵山大佛通高 88 米，其中佛体 79 米、莲花瓣 9 米，加上台基
     * </pre>
     * 模型不会意识到这条资料不完整。
     *
     * <p>知识库结果（含「【参考资料」标记）按块边界切；天气/票价这类
     * 非结构化短文本本来就不会超，退化为普通 token 截断即可。
     */
    private String cutWithMark(String text, int maxTokens) {
        String cut = tokenCounter.truncateAtBlockBoundary(text, maxTokens, CHUNK_MARKER);
        // 真的截短了才加说明；否则「原文本来就不长」会平白多一行提示
        return cut.length() < text.length() ? cut + TRUNCATED_MARK : cut;
    }

    /**
     * 只记录本轮，**不触发摘要**。
     *
     * <p>2026-10-29（D16）：缓存命中 / 整体超时 / 达到步数上限这三条路径原先都不记录，
     * 于是下一轮出现「那它门票多少钱」时，"它"在滑窗里找不到指代对象 —— 上下文断裂。
     * 缓存省掉的是「**生成**」，不该省掉「**记录**」：记录是对话系统的基本义务，不是额外开销。
     *
     * <p>为什么刻意不摘要：摘要要调一次 LLM（最坏 120s）。在已经超时的路径上再调一次，
     * 等于把超时的请求拖得更久。这三条路径本来就不是「正常轮次」，跳过摘要是最小惊讶的选择。
     */
    private void recordTurn(String sessionId, String question, String answer) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        shortTermMemory.append(sessionId, "user", question);
        shortTermMemory.append(sessionId, "assistant", answer);
    }

    /**
     * 降级路径（超时 / 步数上限）的记录：只有真的产出了内容才写。
     * 力竭时返回的是统一的道歉话术，把它当一条「AI 回答」记进滑窗，
     * 下一轮模型会看到自己刚道过歉，容易继续道歉。
     */
    private void recordDegradedTurn(String sessionId, String question, String answer) {
        if (FALLBACK_ANSWER.equals(answer)) {
            return;
        }
        recordTurn(sessionId, question, answer);
    }

    /**
     * 记录本轮，并在超出滑窗时把溢出部分摘要化。
     *
     * <p>2026-11-09（缺陷修复）：<b>缓存命中路径也要走这里</b>。
     * 原先缓存命中只调 {@link #recordTurn}（只写 Redis，不检查窗口），
     * 于是热门问题反复命中时会出现一个隐蔽的空洞：
     *
     * <pre>
     * max-turns=10 → 滑窗只保留最近 20 条
     * 第 11 轮起，旧消息既不在 recent() 里，也没被 drain 去摘要
     * （drain 只在 rememberTurn 里触发，而缓存命中走的是 recordTurn）
     * → 早期对话彻底消失，模型「忘了」用户最开始说了什么
     * </pre>
     *
     * <p>实测复现过：20 轮里 19 轮命中缓存时，第 20 轮回溯第 1 轮
     * 答成了第 15 轮的内容。
     *
     * @param syncFallback 摘要队列满时是否同步执行。见 {@link #submitSummary}。
     */
    private void rememberTurn(String sessionId, String question, String answer, boolean syncFallback) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        recordTurn(sessionId, question, answer);

        long size = shortTermMemory.size(sessionId);
        // Wave 6 · 修 B3：窗口容量来自配置（memory.short-term.max-turns），不再硬编码 20
        int window = shortTermMemory.windowSize();
        if (size > window) {
            List<ShortTermMemory.Turn> drained = shortTermMemory.drain(sessionId, size - window);
            submitSummary(sessionId, drained, syncFallback);
        }
    }

    /** 正常收敛路径：队列满时宁可慢一点，也要把已 drain 的消息摘要掉。 */
    private void rememberTurn(String sessionId, String question, String answer) {
        rememberTurn(sessionId, question, answer, true);
    }

    /**
     * 供<b>快路径</b>调用：不经过 Agent 循环产出的答案也要记进滑窗（2026-11-14）。
     *
     * <p><b>为什么必须记</b>：{@code rememberTurn} 不只是写 Redis，它还负责
     * 「窗口溢出 → 触发摘要」。快路径如果跳过这一步，会出现这种断裂：
     *
     * <pre>
     * 用户：今天天气怎么样     （快路径，答完就走）
     * 用户：那适合去灵山吗     （走 Agent，但滑窗里没有上一轮）
     *       → 模型不知道「那」指什么，只能反问
     * </pre>
     *
     * <p><b>为什么 syncFallback=false</b>：快路径的全部意义就是快。摘要要调一次模型，
     * 同步等它跑完等于把省下来的延迟又还回去。异步提交即可 —— 摘要晚几百毫秒没有影响，
     * 因为它服务的是「下一轮」的上下文，不是本轮的回答。
     *
     * <p><b>为什么不直接把 rememberTurn 改 public</b>：它有两个重载，其中一个默认
     * {@code syncFallback=true}（同步摘要）。对外暴露时选错重载就是一次性能回归，
     * 所以给一个语义明确、默认参数正确的入口。
     */
    public void rememberExternalTurn(String sessionId, String question, String answer) {
        rememberTurn(sessionId, question, answer, false);
    }

    /**
     * 把摘要任务提交到后台（D13）。
     *
     * <p>原实现是**同步**调 {@code summarize()}：答案早就生成好了，用户却要等摘要模型跑完才拿到响应；
     * 更糟的是这段耗时挂在 deadline 检查**之外**（deadline 只在 for 循环开头看一次，
     * 收敛后直接 return，不会再回到检查点）—— 超时机制根本管不到它。
     * 结果 {@code agent.timeout-seconds=120} 的真实最坏等待是 120s（循环）+ 120s（摘要）。
     *
     * <p>用单线程执行器：同一会话的两次摘要必须串行。摘要的写法是「读旧摘要 → 拼新内容 → 覆盖写回」，
     * 并发跑必然后写覆盖先写，丢掉一批对话。
     *
     * <p>队列满时降级为同步执行：此时 {@code drain} 已经把消息从 Redis 移除了，
     * 摘要是它们唯一的去处 —— 宁可这一轮慢一点，也不能丢掉。
     */
    private void submitSummary(String sessionId, List<ShortTermMemory.Turn> drained) {
        submitSummary(sessionId, drained, true);
    }

    /**
     * @param syncFallback 队列满时是否同步执行摘要。
     *
     * <p><b>正常收敛 → true</b>：{@code drain} 已经把消息从 Redis 移除了，
     * 摘要失败就等于永久丢失，宁可那一轮慢一点。
     *
     * <p><b>缓存命中 → false</b>：这类请求的卖点就是快（60ms 量级），
     * 为了一次摘要同步调 LLM 会拖到二三十秒，比丢摘要更糟。
     * 队列积压到 200 说明系统已经严重过载，此时再同步执行只会雪崩。
     */
    private void submitSummary(String sessionId, List<ShortTermMemory.Turn> drained, boolean syncFallback) {
        if (drained == null || drained.isEmpty()) {
            return;
        }
        try {
            summaryExecutor.execute(() -> summarize(sessionId, drained));
        } catch (RejectedExecutionException e) {
            if (syncFallback) {
                log.warn("摘要队列已满，降级为同步执行（宁可慢，也不丢已移出滑窗的 {} 条消息）",
                        drained.size());
                summarize(sessionId, drained);
            } else {
                // 缓存命中路径：牺牲这一次摘要，保住响应速度
                log.warn("摘要队列已满，缓存命中路径放弃本次摘要（{} 条消息未进摘要）", drained.size());
            }
        }
    }

    /** 把溢出的旧对话摘要化（best-effort，失败不影响主流程） */
    private void summarize(String sessionId, List<ShortTermMemory.Turn> drained) {
        if (drained == null || drained.isEmpty()) {
            return;
        }
        try {
            StringBuilder transcript = new StringBuilder();
            String previous = shortTermMemory.summary(sessionId);
            if (previous != null && !previous.isBlank()) {
                transcript.append("已有摘要：").append(previous).append("\n\n新增对话：\n");
            }
            for (ShortTermMemory.Turn turn : drained) {
                transcript.append(turn.role().equals("user") ? "游客: " : "导游: ")
                        .append(abbreviate(turn.content(), 300)).append('\n');
            }

            AiMessage result = chatModel.chat(ChatRequest.builder()
                    .messages(
                            SystemMessage.from("你是会议纪要助手。请把下面的对话压缩成不超过 150 字的要点摘要，"
                                    + "保留游客的兴趣偏好、已得到的结论和未解决的问题。只输出摘要本身。"),
                            UserMessage.from(transcript.toString())
                    ).build()).aiMessage();

            String summary = result.text();
            if (summary != null && !summary.isBlank()) {
                shortTermMemory.setSummary(sessionId, summary.strip());
                // 带上线程名：这是「摘要在后台线程跑、不占请求线程」的直接证据（D13）
                log.info("[MEMORY] 会话摘要已更新（{} 条旧消息被摘要化，线程={}）",
                        drained.size(), Thread.currentThread().getName());
            }
        } catch (Exception e) {
            log.warn("会话摘要生成失败（不影响主流程）: {}", e.getMessage());
        }
    }

    private String abbreviate(String text, int max) {        if (text == null) {
            return "";
        }
        String flat = text.replace("\r", "").replace("\n", " ").strip();
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }

    /**
     * 收口调用是否还有足够预算（抽成静态方法是为了可单测）。
     *
     * <p>边界用 {@code >=}：剩余预算恰好等于下限时仍然调用 ——
     * 那个值是「一次收口大概要多久」的估计，不是硬性不可逾越的线，
     * 卡在等号上直接放弃没有道理。
     *
     * <p>deadline 已经过去时 {@code deadline - now} 是负数，自然不通过。
     */
    static boolean canAffordConverge(long deadline, long minBudgetMs) {
        return deadline - System.currentTimeMillis() >= minBudgetMs;
    }

    /**
     * 去掉工具再问一次，让模型基于已拿到的信息收口。
     *
     * <p><b>2026-11-13 修复</b>：原先这个方法**完全不受 deadline 约束**。
     * 循环里的每一步都检查剩余预算，但收口发生在循环之外 ——
     * 于是「整体超时 120 秒」只约束了循环，没约束循环之后的这一下。
     *
     * <p>最坏情况：循环跑满 120 秒 → 进入超时分支 → 调收口 →
     * 模型客户端的 HTTP 超时又是 120 秒 → <b>总耗时 240 秒</b>。
     * 而 SseEmitter 的超时是 300 秒，连接不断，用户就是干等 4 分钟。
     *
     * <p>修法是承认「收口是尽力而为」：剩余预算不足 {@code converge-min-budget-ms} 时
     * 直接返回兜底话术，不为一次大概率超时的调用再等一轮。
     *
     * <p><b>这仍然不是硬超时</b>：剩余预算充裕时，这次调用最坏还能等满模型客户端的
     * HTTP 超时（120 秒）。要彻底封死得把它扔进带超时的线程池，
     * 但那时「步数收口」会多一个线程池的开销，而它通常根本不超时 —— 不划算。
     * 真正会出问题的是「超时分支 + 剩余预算很少」，那种情况被下面的判断挡住了。
     *
     * @param deadline 本轮的整体截止时刻（epoch millis）
     */
    private String convergeAfterAbort(List<ChatMessage> messages, long deadline) {
        if (!canAffordConverge(deadline, convergeMinBudgetMs)) {
            log.warn("[CONVERGE] 收口预算不足（剩余 {}ms < {}ms），跳过模型调用直接兜底",
                    deadline - System.currentTimeMillis(), convergeMinBudgetMs);
            return FALLBACK_ANSWER;
        }

        List<ChatMessage> closing = new ArrayList<>(messages);
        closing.add(UserMessage.from(
                "（系统提示）已达到本次任务的执行步数上限。请**只根据上面已经获得的信息**给出最终回答。"
                        + "如果信息仍然不足，如实说明还缺什么、建议游客怎么做，不要再请求调用任何工具。"));
        try {
            AiMessage finalMessage = chatModel.chat(ChatRequest.builder().messages(closing).build()).aiMessage();
            String text = finalMessage.text();
            return (text == null || text.isBlank()) ? FALLBACK_ANSWER : text;
        } catch (Exception e) {
            log.error("强制收口时模型调用失败: {}", e.getMessage(), e);
            return FALLBACK_ANSWER;
        }
    }
}
