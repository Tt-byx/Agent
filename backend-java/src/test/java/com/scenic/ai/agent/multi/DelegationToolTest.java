package com.scenic.ai.agent.multi;

import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.agent.core.AgentToolbox;
import com.scenic.ai.observability.AgentMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 委派计数的隔离语义。
 *
 * <p>这组用例的存在理由：原实现用 {@code ThreadLocal + 60 秒时间窗口}，
 * 在「同一个 Tomcat 线程先后处理两个请求」时会串号 —— 第二个用户被第一个用户的计数挡住。
 * 这类 bug 不会报错、不会抛异常，只是某个人莫名其妙收到「已达到上限」，
 * 而且上一版有单测覆盖「上限生效」，却没有一条覆盖「新一轮应该重新计数」。
 *
 * <p>所以 {@link #countsDoNotLeakAcrossRuns()} 是这组里最重要的一个，
 * 它直接复现了原缺陷的场景。
 */
@DisplayName("委派计数：按轮隔离，不跨请求残留")
class DelegationToolTest {

    private static final String MEMORY_KEY = "visitor:abc123";
    private static final SpecialistRegistry.Specialist KNOWLEDGE =
            new SpecialistRegistry.Specialist("knowledge", "景区知识顾问",
                    "回答景点知识", List.of(), "persona");
    private static final SpecialistRegistry.Specialist ITINERARY =
            new SpecialistRegistry.Specialist("itinerary", "行程规划师",
                    "规划游览路线", List.of(), "persona");

    private AgentLoop agentLoop;
    private DelegationTool tool;

    @BeforeEach
    void setUp() {
        agentLoop = mock(AgentLoop.class);
        when(agentLoop.runWith(any(), any(), any(), any(), any()))
                .thenReturn(new AgentLoop.Result("专家的回答", List.of(), 1, true, "CONVERGED"));

        SpecialistRegistry registry = mock(SpecialistRegistry.class);
        when(registry.find("knowledge")).thenReturn(KNOWLEDGE);
        when(registry.find("itinerary")).thenReturn(ITINERARY);
        when(registry.toolboxFor(any())).thenReturn(mock(AgentToolbox.class));
        when(registry.promptFor(any())).thenReturn("专家提示词");

        tool = new DelegationTool(agentLoop, registry, new AgentMetrics(new SimpleMeterRegistry()));
    }

    /** 委派一次；返回工具给模型的文本（被拒时以「错误：」开头） */
    private String delegate(String specialist) {
        return tool.delegateToSpecialist(MEMORY_KEY, specialist, "灵山大佛有多高");
    }

    private String delegate() {
        return delegate("knowledge");
    }

    @Test
    @DisplayName("同一轮内前两次放行，第三次被拒")
    void allowsTwoThenRejects() {
        tool.beginRun();
        try {
            assertFalse(delegate().startsWith("错误"), "第 1 次不该被拒");
            assertFalse(delegate().startsWith("错误"), "第 2 次不该被拒");
            String third = delegate();
            assertTrue(third.contains("达到上限"), "第 3 次应被拒，实际返回：" + third);
        } finally {
            tool.endRun();
        }
    }

    @Test
    @DisplayName("★ 回归：上一轮打满后，新一轮的第一次委派必须放行")
    void countsDoNotLeakAcrossRuns() {
        // ── 请求 A：把 knowledge 打满 ──
        tool.beginRun();
        try {
            delegate();
            delegate();
            assertTrue(delegate().contains("达到上限"), "A 的第 3 次应被拒");
        } finally {
            tool.endRun();
        }

        // ── 请求 B：同一个线程（测试里天然是同线程），必须从 0 开始 ──
        tool.beginRun();
        String firstOfRunB;
        try {
            firstOfRunB = delegate();
        } finally {
            tool.endRun();
        }

        assertFalse(firstOfRunB.startsWith("错误"),
                "新一轮的第一次委派必须放行 —— 原实现（ThreadLocal + 60s 窗口）"
                        + "在这里会让用户 B 收到「已被委派 2 次」，实际返回：" + firstOfRunB);
    }

    @Test
    @DisplayName("不同专家各自计数，互不占用额度")
    void countsPerSpecialist() {
        tool.beginRun();
        try {
            delegate("knowledge");
            delegate("knowledge");
            assertTrue(delegate("knowledge").contains("达到上限"));

            String other = delegate("itinerary");
            assertFalse(other.startsWith("错误"),
                    "knowledge 打满不影响 itinerary，实际返回：" + other);
        } finally {
            tool.endRun();
        }
    }

    @Test
    @DisplayName("endRun 之后计数表被清掉，同一线程再调不会带着旧计数")
    void endRunClearsState() {
        tool.beginRun();
        delegate();
        delegate();
        tool.endRun();

        // 不重新 beginRun 就直接调：走兜底路径，但至少不该读到刚才那 2 次
        String result = delegate();
        assertFalse(result.startsWith("错误"), "endRun 后旧计数必须消失，实际返回：" + result);
    }

    @Test
    @DisplayName("缺少 beginRun 时兜底建表，不抛 NPE")
    void fallsBackWithoutBeginRun() {
        String result = delegate();
        assertFalse(result.startsWith("错误"), "兜底路径应放行第一次，实际返回：" + result);
    }
}
