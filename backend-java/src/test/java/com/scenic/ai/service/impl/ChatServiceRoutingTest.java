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
}
