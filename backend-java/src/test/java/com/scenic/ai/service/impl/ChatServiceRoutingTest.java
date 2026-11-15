package com.scenic.ai.service.impl;

import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.agent.multi.MultiAgentOrchestrator;
import com.scenic.ai.dto.ChatRequest;
import com.scenic.ai.entity.ChatMessage;
import com.scenic.ai.entity.Conversation;
import com.scenic.ai.gateway.resilience.IdempotencyStore;
import com.scenic.ai.mapper.ChatMessageMapper;
import com.scenic.ai.mapper.ConversationMapper;
import com.scenic.ai.security.IdentityResolver;
import com.scenic.ai.service.dispatch.QueryDispatcher;
import com.scenic.ai.service.dispatch.RouteDecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 多 Agent 开关必须在<b>两条路径</b>上都生效。
 *
 * <p>为什么专门为这四行代码写测试：这个项目里「同步改了、流式没改」已经出过至少两次
 * （MODEL_ERROR 不落库只做了一半；本次的 chatStream 直接绕过编排器）。
 * 每次都是同一个形态 —— 两条路径各自实现，改的人只看见自己改的那条。
 *
 * <p>这里的断言方式是「互斥验证」：开关打开时，编排器必须被调用<b>且</b>单 Agent 入口
 * 一次都不能被碰。只验证「编排器被调用」是不够的 —— 如果两条都调了，用户会收到两份答案。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("多 Agent 开关：同步与流式必须一致")
class ChatServiceRoutingTest {

    private static final String SESSION_ID = "s-routing-1";
    private static final String MEMORY_KEY = "visitor:abc123";
    private static final String QUESTION = "灵山大佛有多高";

    @Mock private AgentLoop agentLoop;
    @Mock private MultiAgentOrchestrator orchestrator;
    @Mock private QueryDispatcher queryDispatcher;
    @Mock private IdentityResolver identityResolver;
    @Mock private IdempotencyStore idempotencyStore;
    @Mock private ConversationMapper conversationMapper;
    @Mock private ChatMessageMapper chatMessageMapper;
    @Mock private AgentLoop.StreamSink sink;

    @InjectMocks private ChatServiceImpl service;

    private ChatRequest request;

    @BeforeEach
    void setUp() {
        request = new ChatRequest();
        request.setMessage(QUESTION);
        request.setSessionId(SESSION_ID);

        Conversation existing = new Conversation();
        existing.setId(10L);
        existing.setSessionId(SESSION_ID);
        // userId 为 null：游客身份，归属校验直接放行（见 assertConversationOwnership）
        when(conversationMapper.selectOne(any())).thenReturn(existing);
        when(identityResolver.memoryKey(any())).thenReturn(MEMORY_KEY);
        when(chatMessageMapper.insert(any(ChatMessage.class))).thenReturn(1);
        // 本类只验「多 Agent 开关在两条路径上是否一致」，分流统一判 AGENT，
        // 让请求走到后面的编排分支。分流规则本身由 QueryDispatcherTest 覆盖。
        when(queryDispatcher.decide(anyString())).thenReturn(RouteDecision.AGENT);
    }

    private static AgentLoop.Result answer() {
        return new AgentLoop.Result("灵山大佛通高 88 米", List.of(), 1, true, "CONVERGED");
    }

    // ─────────────────────────── 同步路径 ───────────────────────────

    @Test
    @DisplayName("同步 · 开关开 → 走编排器，单 Agent 一次都不碰")
    void chatUsesOrchestratorWhenEnabled() {
        when(orchestrator.isEnabled()).thenReturn(true);
        when(orchestrator.orchestrate(anyString(), anyString(), anyString())).thenReturn(answer());

        service.chat(request);

        verify(orchestrator).orchestrate(SESSION_ID, MEMORY_KEY, QUESTION);
        verify(agentLoop, never()).run(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("同步 · 开关关 → 走单 Agent")
    void chatUsesSingleAgentWhenDisabled() {
        when(orchestrator.isEnabled()).thenReturn(false);
        when(agentLoop.run(anyString(), anyString(), anyString())).thenReturn(answer());

        service.chat(request);

        verify(agentLoop).run(SESSION_ID, MEMORY_KEY, QUESTION);
        verify(orchestrator, never()).orchestrate(anyString(), anyString(), anyString());
    }

    // ─────────────────────────── 流式路径 ───────────────────────────

    @Test
    @DisplayName("★ 回归 · 流式 · 开关开 → 必须走编排器（修复前这里完全绕过开关）")
    void streamUsesOrchestratorWhenEnabled() {
        when(orchestrator.isEnabled()).thenReturn(true);
        when(orchestrator.orchestrateStreaming(anyString(), anyString(), anyString(), any()))
                .thenReturn(answer());

        service.chatStream(request, sink);

        verify(orchestrator).orchestrateStreaming(SESSION_ID, MEMORY_KEY, QUESTION, sink);
        verify(agentLoop, never()).runStreaming(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("流式 · 开关关 → 走单 Agent")
    void streamUsesSingleAgentWhenDisabled() {
        when(orchestrator.isEnabled()).thenReturn(false);
        when(agentLoop.runStreaming(anyString(), anyString(), anyString(), any())).thenReturn(answer());

        service.chatStream(request, sink);

        verify(agentLoop).runStreaming(SESSION_ID, MEMORY_KEY, QUESTION, sink);
        verify(orchestrator, never()).orchestrateStreaming(anyString(), anyString(), anyString(), any());
    }

    // ─────────────────────── 分层分流 ───────────────────────

    @Test
    @DisplayName("快路径优先于 Agent：不调编排器、不调单 Agent，但必须写滑窗")
    void fastPathSkipsBothAgentPathsAndRecordsTurn() {
        when(queryDispatcher.decide(QUESTION)).thenReturn(RouteDecision.DIRECT);
        when(queryDispatcher.execute(QUESTION, RouteDecision.DIRECT))
                .thenReturn(Optional.of(new AgentLoop.Result(
                        "您好，我是灵山胜境 AI 导览。", List.of(), 0, true, "FAST_DIRECT")));
        when(orchestrator.isEnabled()).thenReturn(true);   // 即便多 Agent 开着也不该走

        service.chat(request);

        verify(queryDispatcher).execute(QUESTION, RouteDecision.DIRECT);
        verify(orchestrator, never()).orchestrate(anyString(), anyString(), anyString());
        verify(agentLoop, never()).run(anyString(), anyString(), anyString());

        // 快路径必须写滑窗：否则下一轮「它几点结束」找不到指代对象
        verify(agentLoop).rememberExternalTurn(SESSION_ID, QUESTION, "您好，我是灵山胜境 AI 导览。");
    }

    @Test
    @DisplayName("★ 快路径执行失败 → 回落到 Agent，用户不会收到 500")
    void fastPathFailureFallsBackToAgent() {
        when(queryDispatcher.decide(QUESTION)).thenReturn(RouteDecision.FIXED_WEATHER);
        // 工具挂了：execute 返回 empty，而不是抛异常
        when(queryDispatcher.execute(QUESTION, RouteDecision.FIXED_WEATHER))
                .thenReturn(Optional.empty());
        when(agentLoop.run(anyString(), anyString(), anyString())).thenReturn(answer());

        service.chat(request);

        verify(agentLoop).run(SESSION_ID, MEMORY_KEY, QUESTION);
        // 没成功的快路径不该写滑窗（Agent 自己会写，否则同一轮会被记两次）
        verify(agentLoop, never()).rememberExternalTurn(anyString(), anyString(), anyString());
    }
}
