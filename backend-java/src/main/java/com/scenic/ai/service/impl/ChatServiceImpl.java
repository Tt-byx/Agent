package com.scenic.ai.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.agent.core.AgentToolbox;
import com.scenic.ai.agent.core.ToolSelector;
import com.scenic.ai.agent.multi.MultiAgentOrchestrator;
import com.scenic.ai.dto.ChatRequest;
import com.scenic.ai.dto.ChatResponse;
import com.scenic.ai.entity.ChatMessage;
import com.scenic.ai.entity.Conversation;
import com.scenic.ai.exception.ApiException;
import com.scenic.ai.gateway.resilience.IdempotencyStore;
import com.scenic.ai.mapper.ChatMessageMapper;
import com.scenic.ai.mapper.ConversationMapper;
import com.scenic.ai.security.CurrentUser;
import com.scenic.ai.security.IdentityResolver;
import com.scenic.ai.service.ChatService;
import com.scenic.ai.service.dispatch.QueryDispatcher;
import com.scenic.ai.service.dispatch.RouteDecision;
import com.scenic.ai.util.SentimentAnalyzer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 对话入口（REST）。
 *
 * P7 起改为走 {@link AgentLoop}：由 Agent 自主决定是否检索知识库、是否调工具，
 * 并带最大步数、超时、异常自纠等可靠性保障。
 * （此前是「无条件先检索 → 单次模型调用」。）
 */
@Service
@Slf4j
public class ChatServiceImpl implements ChatService {

    @Autowired
    private AgentLoop agentLoop;

    @Autowired
    private MultiAgentOrchestrator multiAgentOrchestrator;

    /** 分层分流：决定这次请求要不要走 Agent 循环（2026-11-14） */
    @Autowired
    private QueryDispatcher queryDispatcher;

    @Autowired
    private IdentityResolver identityResolver;

    @Autowired
    private IdempotencyStore idempotencyStore;

    @Autowired
    private ConversationMapper conversationMapper;

    @Autowired
    private ChatMessageMapper chatMessageMapper;

    /**
     * 按意图裁剪工具集（方案 §2.7 ③）。
     *
     * <p>两个依赖都标 {@code required = false}：单测里用 Mockito 的 {@code @InjectMocks}
     * 手工装配这个类，缺依赖时应当**退化为全量工具**（改造前行为），
     * 而不是让一个「优化项」变成测试与运行时的必填依赖。缺了就走 {@code agentLoop.run(...)}。
     */
    @Autowired(required = false)
    private AgentToolbox agentToolbox;

    @Autowired(required = false)
    private ToolSelector toolSelector;

    /**
     * 给这一轮挑工具箱；返回 {@code null} 表示「不裁剪，用 AgentLoop 内置的全量工具箱」。
     *
     * <p>失败一律退回全量：裁剪是**优化**，不是**依赖** —— 和 {@code QueryDispatcher}
     * 的快路径同一条原则。工具白名单算错时，最坏后果是「这轮多看了几份工具说明」，
     * 而不是「游客要用的工具不见了」。
     */
    private AgentToolbox toolboxFor(String question) {
        if (agentToolbox == null || toolSelector == null) {
            return null;
        }
        try {
            return toolSelector.select(question, agentToolbox).toolbox();
        } catch (RuntimeException e) {
            log.warn("[TOOL-PLAN] 裁剪工具集失败，退回全量：{}", e.getMessage());
            return null;
        }
    }

    /** 流式路径的「裁剪 → 跑循环」一步到位（与同步路径同一套退回逻辑） */
    private AgentLoop.Result runStreamingRouted(String sessionId, String memoryKey, String question,
                                                AgentLoop.StreamSink sink) {
        AgentToolbox routed = toolboxFor(question);
        return routed == null
                ? agentLoop.runStreaming(sessionId, memoryKey, question, sink)
                : agentLoop.runStreamingWithToolbox(sessionId, memoryKey, question, routed, sink);
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        Long currentUserId = CurrentUser.id();   // 游客未登录时为 null

        // ── Wave 4 · 幂等：同一身份 + 同一 requestId 只真正执行一次 ──
        // 作用域用「服务端认定的身份」而不是请求里声明的 visitorId，避免 A 用 B 的 requestId 拿到 B 的结果。
        // 2026-10-29（D17）：身份统一由 IdentityResolver 判定；拿不到可信身份就**放弃幂等**，
        // 不再退化到共享的 "anonymous" 命名空间（否则两个匿名用户用同一 requestId 会互相命中答案）。
        String idemKey = null;
        if (request.getRequestId() != null && !request.getRequestId().isBlank()) {
            String scope = identityResolver.resolve(request.getVisitorToken()).idempotencyScope();
            idemKey = idempotencyStore.buildKey(scope, request.getRequestId());
            // buildKey 在 scope 为空时返回 null —— 此时整个过程跳过幂等，直接走正常链路
        }

        if (idemKey != null) {
            ChatResponse firstResult = idempotencyStore.find(idemKey);
            if (firstResult != null) {
                log.info("[IDEMPOTENT] requestId={} 已处理过，直接返回首次结果（不再调用模型）",
                        request.getRequestId());
                return firstResult;
            }
            if (!idempotencyStore.tryLock(idemKey)) {
                // 已有同请求在处理中：明确拒绝，而不是并发重复跑一遍
                throw ApiException.conflict("相同的请求正在处理中，请勿重复提交");
            }
        }

        // 1. 处理会话ID（Wave 0：增加归属校验与 userId 回填）
        String sessionId = request.getSessionId();
        Long conversationId;

        if (sessionId == null || sessionId.isBlank()) {
            sessionId = UUID.randomUUID().toString();
            conversationId = createConversation(sessionId, request.getMessage(), currentUserId);
        } else {
            Conversation conversation = conversationMapper.selectOne(
                    new LambdaQueryWrapper<Conversation>()
                            .eq(Conversation::getSessionId, sessionId)
            );
            if (conversation == null) {
                conversationId = createConversation(sessionId, request.getMessage(), currentUserId);
            } else {
                assertConversationOwnership(conversation, currentUserId);
                conversationId = conversation.getId();
            }
        }

        // 2. 保存用户消息（含情感分析）
        ChatMessage userMsg = new ChatMessage();
        userMsg.setConversationId(conversationId);
        userMsg.setRole("user");
        userMsg.setContent(request.getMessage());
        userMsg.setSentiment(SentimentAnalyzer.analyze(request.getMessage()));
        chatMessageMapper.insert(userMsg);
        // 2026-12-11 · 每轮都刷新会话的 updatedAt：侧边栏「历史会话」按它排序，
        // 不刷的话聊了一小时的会话仍停在首次创建的时间，排在列表最后面。
        touchConversation(conversationId);

        // 3. 分层分流（2026-11-14）：能确定路径的请求不交给模型决策。
        //
        //    规则层只覆盖三条明确路径（寒暄 / 演出时刻 / 纯天气），其余全部兜底给 Agent。
        //    误判的代价不对称 —— 漏判只是多一次模型调用，错判是「问了复杂问题却收到一句你好」。
        //    所以 QueryDispatcher 的每条规则都要求多条件同时命中，详见它的类注释。
        //
        //    Wave 0：隔离键不再信任客户端声明的 visitorId，见 resolveMemoryKey
        String memoryKey = resolveMemoryKey(request);

        RouteDecision decision = queryDispatcher.decide(request.getMessage());

        // 快路径失败（工具抛异常 / 返回空答案）时 execute 返回 empty，这里**回落到 Agent**。
        // 快路径是**优化**不是**依赖**：它整体失效时，行为等价于「没有这层优化」，
        // 而不是在系统里多出一个 500。
        AgentLoop.Result fast = decision.isFastPath()
                ? queryDispatcher.execute(request.getMessage(), decision).orElse(null)
                : null;

        AgentLoop.Result result;
        if (fast != null) {
            result = fast;
            // 快路径**必须**写滑窗：否则下一轮「它几点结束」找不到指代对象。
            // 但**不写答案缓存** —— 寒暄与天气是高频短答案，塞进 pgvector
            // 会把真正需要缓存的知识型答案挤掉（容量有限）。
            agentLoop.rememberExternalTurn(sessionId, request.getMessage(), result.answer());
        } else {
            // 默认单 Agent（ReAct）；开启 agent.multi 后走 Supervisor 编排。
            // 走这条分支的可能是「分流判了 AGENT」，也可能是「快路径没成」——
            // 两种情况对用户是同一件事，所以不需要分开处理。
            //
            // 2026-12-11（方案 §2.7 ③）：单 Agent 路径先按意图裁剪工具集。
            // 多 Agent 路径不走裁剪 —— Supervisor 的工具箱只有一个委派工具，
            // 专家各自的白名单由 SpecialistRegistry 负责，那是另一套分工。
            AgentToolbox routed = multiAgentOrchestrator.isEnabled()
                    ? null : toolboxFor(request.getMessage());
            if (multiAgentOrchestrator.isEnabled()) {
                result = multiAgentOrchestrator.orchestrate(sessionId, memoryKey, request.getMessage());
            } else if (routed != null) {
                result = agentLoop.runWithToolbox(sessionId, memoryKey, request.getMessage(), routed);
            } else {
                result = agentLoop.run(sessionId, memoryKey, request.getMessage());
            }
        }
        log.info("Agent 执行完成：{} 步、{} 次工具调用、收敛={}、终止原因={}",
                result.stepCount(), result.toolCallCount(), result.converged(), result.stopReason());

        String reply = result.answer();

        // 4. 保存 AI 回复（含情感分析）
        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setConversationId(conversationId);
        aiMsg.setRole("assistant");
        aiMsg.setContent(reply);
        aiMsg.setSentiment(SentimentAnalyzer.analyze(reply));
        // 2026-11-09 · 与流式路径对齐：MODEL_ERROR 的 answer 是统一错误话术，不落库。
        //
        // 原先只有流式路径有这个判断，同步路径直接 insert —— 于是「抱歉，AI 服务暂时不可用」
        // 被当成一条真实的 AI 回答存进了 chat_message。后果有两个：
        //   1. 用户刷新会话，历史里多一条自己从没见过的「回答」
        //   2. 会话记忆持久化后，回源会把它**带进模型上下文** ——
        //      模型看到自己上次答的是「服务不可用」，容易被带偏语气
        //
        // 这是同一条注释（上面那行「失败收口不落库」）在两条路径上只实现了一半。
        if ("MODEL_ERROR".equals(result.stopReason())) {
            log.warn("本轮为 MODEL_ERROR 收口，跳过 AI 回复落库（避免污染历史对话）");
        } else {
            chatMessageMapper.insert(aiMsg);
        }

        ChatResponse response = new ChatResponse(reply, sessionId);
        if (idemKey != null) {
            // 成功：落幂等结果并释放占位锁。
            // 失败路径不落结果，锁由 TTL（默认 60s）自动过期，客户端可安全重试。
            //
            // 2026-11-09：MODEL_ERROR 要**立刻解锁但不落结果** ——
            // 既不能让用户重试时被 409 挡 60 秒，也不能把「服务不可用」当成幂等结果返回。
            if ("MODEL_ERROR".equals(result.stopReason())) {
                idempotencyStore.unlock(idemKey);
            } else {
                idempotencyStore.saveAndUnlock(idemKey, response);
            }
        }
        return response;
    }

    /**
     * Wave 5 · 流式对话。会话处理、归属校验、落库与非流式**完全共用**，
     * 差别只有「答案怎么产出」——由 {@code AgentLoop.runStreaming} 以增量回调给出。
     *
     * 注意：流式路径**不接入幂等** —— SSE 的响应是增量流，无法像整段响应那样缓存复用；
     * 防重复提交仍由限流与前端控制（这一点写进 ADR，避免被误认为遗漏）。
     */
    @Override
    public void chatStream(ChatRequest request, AgentLoop.StreamSink sink) {
        Long currentUserId = CurrentUser.id();

        String sessionId = request.getSessionId();
        Long conversationId;
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = UUID.randomUUID().toString();
            conversationId = createConversation(sessionId, request.getMessage(), currentUserId);
        } else {
            Conversation conversation = conversationMapper.selectOne(
                    new LambdaQueryWrapper<Conversation>()
                            .eq(Conversation::getSessionId, sessionId));
            if (conversation == null) {
                conversationId = createConversation(sessionId, request.getMessage(), currentUserId);
            } else {
                assertConversationOwnership(conversation, currentUserId);
                conversationId = conversation.getId();
            }
        }

        ChatMessage userMsg = new ChatMessage();
        userMsg.setConversationId(conversationId);
        userMsg.setRole("user");
        userMsg.setContent(request.getMessage());
        userMsg.setSentiment(SentimentAnalyzer.analyze(request.getMessage()));
        chatMessageMapper.insert(userMsg);
        // 2026-12-11 · 每轮都刷新会话的 updatedAt：侧边栏「历史会话」按它排序，
        // 不刷的话聊了一小时的会话仍停在首次创建的时间，排在列表最后面。
        touchConversation(conversationId);

        String memoryKey = resolveMemoryKey(request);
        // Wave 5 补漏：会话确定后立刻把 sessionId 下发给前端，
        // 否则前端拿不到它，无法把后续消息归到同一会话（详见 StreamSink#onSession）。
        sink.onSession(sessionId);
        // 3. 与同步路径**同一个开关**：默认单 Agent，开启 agent.multi 后走 Supervisor 编排。
        //
        // 2026-11-13 修正：原先这里直接调 agentLoop.runStreaming(...)，完全绕过了
        // multiAgentOrchestrator —— 表现为「打开多 Agent 之后，走 SSE 的用户依然是单 Agent」，
        // 没有报错也没有日志，只是同一个问题在网页上和 Postman 里答得不一样。
        // 这类「两条路径只改了一条」的漏点，和 MODEL_ERROR 不落库那次是同一个成因。
        AgentLoop.Result result = multiAgentOrchestrator.isEnabled()
                ? multiAgentOrchestrator.orchestrateStreaming(sessionId, memoryKey, request.getMessage(), sink)
                : runStreamingRouted(sessionId, memoryKey, request.getMessage(), sink);

        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setConversationId(conversationId);
        aiMsg.setRole("assistant");
        aiMsg.setContent(result.answer());
        aiMsg.setSentiment(SentimentAnalyzer.analyze(result.answer()));
        // 失败收口（MODEL_ERROR 时 answer 是统一的错误话术）不落库：
        // 否则用户刷新会话时会把"服务暂时不可用"当成一条真实的 AI 回答，也被计入统计口径。
        // TIMEOUT / MAX_STEPS 会产出降级但有意义的回答，仍落库。
        if ("CLIENT_GONE".equals(result.stopReason())) {
            // D14：客户端已离开，答案没有送到任何人眼前。落库只会让历史里多出一条
            // 没人看过的回复，用户下次打开还会以为「我当时问过、它答过」。
            log.info("[STREAM] 客户端已断开，跳过 AI 回复落库");
        } else if (!"MODEL_ERROR".equals(result.stopReason())) {
            chatMessageMapper.insert(aiMsg);
        } else {
            log.warn("[STREAM] 本轮为 MODEL_ERROR 收口，跳过 AI 回复落库（避免污染历史对话）");
        }

        log.info("[STREAM] 对话完成：{} 步、{} 次工具调用、收敛={}、终止原因={}",
                result.stepCount(), result.toolCallCount(), result.converged(), result.stopReason());
    }

    /**
     * 刷新会话的「最后活跃时间」。
     *
     * <p>侧边栏的历史会话按 {@code updatedAt} 倒序排（和豆包/DeepSeek 的会话列表同一个规则）。
     * 只靠 createConversation 写入的那一次，聊得久的会话会一直沉在列表底部。
     *
     * <p>失败只记日志：这只是列表排序，不能因为它把一次正常对话打挂。
     */
    private void touchConversation(Long conversationId) {
        if (conversationId == null) {
            return;
        }
        try {
            Conversation touch = new Conversation();
            touch.setId(conversationId);
            touch.setUpdatedAt(LocalDateTime.now());
            conversationMapper.updateById(touch);
        } catch (Exception e) {
            log.warn("刷新会话时间失败 conversationId={}：{}", conversationId, e.getMessage());
        }
    }

    private Long createConversation(String sessionId, String message, Long userId) {
        Conversation conversation = new Conversation();
        conversation.setSessionId(sessionId);
        // Wave 0 · 修 B8：REST 链路原先不回填 userId，导致会话在「我的会话」里查不到
        conversation.setUserId(userId);
        conversation.setTitle(message.substring(0, Math.min(20, message.length())));
        try {
            conversationMapper.insert(conversation);
            return conversation.getId();
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Wave 2 · B9：并发下两个请求可能同时判定「会话不存在」而各自创建。
            // 表上已有唯一索引 uk_session_id 兜底，这里让冲突方**复用已存在的会话**，
            // 而不是把 500 抛给游客（原实现就是后者）。
            Conversation existing = conversationMapper.selectOne(
                    new LambdaQueryWrapper<Conversation>().eq(Conversation::getSessionId, sessionId));
            if (existing == null) {
                throw e;
            }
            log.info("[CONVERSATION] session_id={} 并发创建冲突，复用已存在会话 id={}",
                    sessionId, existing.getId());
            return existing.getId();
        }
    }

    /**
     * Wave 0 · 会话归属校验。
     *
     * 修复的问题：sessionId 由客户端提供且无归属检查，枚举 sessionId 即可往他人会话里写消息。
     * 规则：
     *   - 会话已归属他人 → 403；
     *   - 历史无主会话（改造前 REST 建的 userId 为空）→ 首次由登录用户继续时回填归属，
     *     避免历史数据全部作废。
     */
    private void assertConversationOwnership(Conversation conversation, Long currentUserId) {
        Long owner = conversation.getUserId();
        if (owner == null) {
            if (currentUserId != null) {
                conversation.setUserId(currentUserId);
                conversation.setUpdatedAt(LocalDateTime.now());
                conversationMapper.updateById(conversation);
            }
            return;
        }
        if (!owner.equals(currentUserId)) {
            throw ApiException.forbidden("该会话不属于当前账号");
        }
    }

    /**
     * Wave 0 · 隔离键解析（修 B5：原先直接采用客户端声明的 visitorId，可伪造读他人长期记忆）。
     *
     * 两级策略（2026-11-09 删掉原第三级）：
     *   1. 已登录 → user:{id}，**完全忽略**客户端声明；
     *   2. 游客 → 只认服务端签发凭证（/api/auth/guest）里的 visitorId；
     *   3. 无有效身份 → **返回 null，长期记忆关闭**。
     *
     * <p>原第三级是「退化为 sessionId，记忆只在本会话内有效」。删掉的理由：
     * sessionId 是 ChatRequest 里的客户端字段（只做字符集校验，谁都能填），
     * 而匿名会话的 user_id 为 null、归属检查直接放行 —— 于是「指定别人的 sessionId」
     * 就能读到对方会话写下的偏好，和 B5 是同一类问题。
     * 何况它写进去基本也读不到（前端只存内存、服务端每次新 UUID），纯属白烧 embedding。
     *
     * <p>短期记忆与摘要仍按 sessionId 读写，**不受影响**；删的只是跨会话偏好。
     *
     * <p>2026-10-29（D05）：判断逻辑下沉到 {@link IdentityResolver}，与限流链路共用同一份实现 ——
     * 否则「记忆链路不信 visitorId、限流链路信 visitorId」这种不一致还会再长出来。
     */
    private String resolveMemoryKey(ChatRequest request) {
        return identityResolver.memoryKey(request.getVisitorToken());
    }
}
