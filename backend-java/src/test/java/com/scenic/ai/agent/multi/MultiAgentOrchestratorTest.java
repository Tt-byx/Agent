package com.scenic.ai.agent.multi;

import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.agent.core.AgentToolbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 编排器的两件事：开关在两条路径上是否都接通，以及委派计数的生命周期有没有管住。
 *
 * <p>{@link #orchestrateStreamingUsesSupervisorToolbox()} 是本轮修复的核心用例 ——
 * 它断言流式入口确实带着 Supervisor 的工具箱与提示词走进了 {@code runStreamingWith}。
 * 修复前 {@code ChatServiceImpl.chatStream} 直接调 {@code agentLoop.runStreaming}，
 * 这个调用<b>根本不会发生</b>，所以那个用例在修复前是红的。
 */
@DisplayName("编排器：流式接线与计数生命周期")
class MultiAgentOrchestratorTest {

    private AgentLoop agentLoop;
    private DelegationTool delegationTool;
    private AgentToolbox supervisorToolbox;
    private MultiAgentOrchestrator orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        agentLoop = mock(AgentLoop.class);
        delegationTool = mock(DelegationTool.class);

        AgentToolbox mainToolbox = mock(AgentToolbox.class);
        supervisorToolbox = mock(AgentToolbox.class);
        when(mainToolbox.withTools(any())).thenReturn(supervisorToolbox);
        when(supervisorToolbox.size()).thenReturn(1);

        SpecialistRegistry registry = mock(SpecialistRegistry.class);
        when(registry.all()).thenReturn(List.of());

        orchestrator = new MultiAgentOrchestrator(agentLoop, delegationTool, registry,
                mainToolbox, true, "prompts/scenic-agent-system.txt");
    }

    private static AgentLoop.Result answer() {
        return new AgentLoop.Result("答案", List.of(), 1, true, "CONVERGED");
    }

    @Test
    @DisplayName("同步：用 Supervisor 工具箱与提示词调 runWith")
    void orchestrateUsesSupervisorToolbox() {
        when(agentLoop.runWith(anyString(), anyString(), anyString(), eq(supervisorToolbox), anyString()))
                .thenReturn(answer());

        AgentLoop.Result result = orchestrator.orchestrate("s1", "visitor:a", "门票多少钱");

        assertSame("答案", result.answer());

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(agentLoop).runWith(eq("s1"), eq("visitor:a"), eq("门票多少钱"),
                eq(supervisorToolbox), prompt.capture());
        assertTrue(prompt.getValue().contains("调度者（Supervisor）"),
                "传给模型的必须是 Supervisor 提示词（含调度规则），而不是主 prompt");
    }

    @Test
    @DisplayName("★ 回归：流式也必须走 Supervisor 工具箱（原先完全绕过多 Agent）")
    void orchestrateStreamingUsesSupervisorToolbox() {
        AgentLoop.StreamSink sink = mock(AgentLoop.StreamSink.class);
        when(agentLoop.runStreamingWith(anyString(), anyString(), anyString(),
                eq(supervisorToolbox), anyString(), eq(sink))).thenReturn(answer());

        AgentLoop.Result result = orchestrator.orchestrateStreaming("s1", "visitor:a", "门票多少钱", sink);

        assertSame("答案", result.answer());

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(agentLoop).runStreamingWith(eq("s1"), eq("visitor:a"), eq("门票多少钱"),
                eq(supervisorToolbox), prompt.capture(), eq(sink));
        assertTrue(prompt.getValue().contains("调度者（Supervisor）"),
                "流式路径同样必须用 Supervisor 提示词");
    }

    @Test
    @DisplayName("每轮：beginRun → 执行 → endRun，顺序不可颠倒")
    void beginAndEndRunArePaired() {
        when(agentLoop.runWith(anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(answer());

        orchestrator.orchestrate("s1", "visitor:a", "q");

        InOrder order = inOrder(delegationTool, agentLoop);
        order.verify(delegationTool).beginRun();
        order.verify(agentLoop).runWith(anyString(), anyString(), anyString(), any(), anyString());
        order.verify(delegationTool).endRun();
    }

    @Test
    @DisplayName("执行抛异常时 endRun 仍然执行（finally 兜住）")
    void endRunRunsEvenWhenExecutionFails() {
        when(agentLoop.runWith(anyString(), anyString(), anyString(), any(), anyString()))
                .thenThrow(new IllegalStateException("模型全挂"));

        assertThrows(IllegalStateException.class,
                () -> orchestrator.orchestrate("s1", "visitor:a", "q"));

        verify(delegationTool).endRun();
    }

    @Test
    @DisplayName("流式同样：异常时 endRun 仍执行")
    void endRunRunsEvenWhenStreamingFails() {
        AgentLoop.StreamSink sink = mock(AgentLoop.StreamSink.class);
        when(agentLoop.runStreamingWith(anyString(), anyString(), anyString(), any(), anyString(), any()))
                .thenThrow(new IllegalStateException("流断了"));

        assertThrows(IllegalStateException.class,
                () -> orchestrator.orchestrateStreaming("s1", "visitor:a", "q", sink));

        verify(delegationTool).endRun();
    }
}
