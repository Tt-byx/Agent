package com.scenic.ai.agent.core;

import com.scenic.ai.observability.AgentMetrics;
import com.scenic.ai.gateway.route.RetryPolicy;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentToolbox} 的分层超时行为测试（2026-11-09 · 缺陷 8~13）。
 *
 * <p><b>为什么要专门测这一层</b>：这四条缺陷有一个共同点 ——
 * <b>正常路径永远测不出来</b>。工具都很快、池子都很空时，代码看起来完全正常。
 * 只有把超时压到 200ms、把池压到 1 个槽，问题才会现形：
 *
 * <ul>
 *   <li>缺陷 9：{@code CallerRunsPolicy} 让 {@code submit()} 同步跑完，
 *       {@code get(15s)} 面对已完成的 Future，超时永不触发。要复现必须让池满。</li>
 *   <li>缺陷 8：{@code cancel(true)} 之后线程还在不在，只有「不响应中断的工具」能证明。</li>
 *   <li>缺陷 10：deadline 只在步首检查，单步内串行工具能整段越过它。</li>
 *   <li>缺陷 11：超时到底重试不重试，必须能数清工具被调用了几次。</li>
 * </ul>
 */
class AgentToolboxTimeoutTest {

    /** 探针工具：记录被调用次数，并能「不响应中断」地睡满指定时长 */
    static class ProbeTools {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger finished = new AtomicInteger();
        final CountDownLatch firstEntered = new CountDownLatch(1);

        @Tool("计数器：只用来验证工具有没有被真正执行")
        public String count() {
            calls.incrementAndGet();
            return "ok";
        }

        /**
         * 睡满 millis，并**吞掉中断信号继续睡** —— 精确模拟 JDBC socket read：
         * socket 上的阻塞读不检查中断标志，只有自身的 read timeout 能救。
         */
        @Tool("顽固睡眠：忽略中断，用于验证超时后线程是否还在占用池")
        public String stubbornSleep(@P("毫秒") int millis) {
            calls.incrementAndGet();
            firstEntered.countDown();
            long endAt = System.currentTimeMillis() + millis;
            while (System.currentTimeMillis() < endAt) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    // 关键：吞掉中断，继续跑。这就是「不可中断工具」。
                }
            }
            finished.incrementAndGet();
            return "done";
        }
    }

    private static ToolExecutionRequest req(String name, String args) {
        return ToolExecutionRequest.builder().id("t1").name(name).arguments(args).build();
    }

    private static AgentMetrics metrics(SimpleMeterRegistry registry) {
        return new AgentMetrics(registry);
    }

    private static RetryPolicy retry() {
        return new RetryPolicy(2, 10, 30);
    }

    @Test
    @DisplayName("缺陷 10：deadline 已过时，工具一次都不执行（而不是执行完再发现超时）")
    void deadlineAlreadyPassed_skipsExecution() {
        ProbeTools tools = new ProbeTools();
        AgentToolbox box = AgentToolbox.forTest(List.of(tools),
                5_000, 1, false, 0, 2, 4, 16, retry(), metrics(new SimpleMeterRegistry()));

        String result = box.execute(req("count", "{}"), null,
                System.currentTimeMillis() - 1);

        assertTrue(result.contains("时间预算已经用尽"),
                "应当直接回灌「预算用尽」，实际：" + result);
        assertEquals(0, tools.calls.get(),
                "deadline 已过时工具不该被执行 —— 否则「检查」就只是事后告知");
    }

    @Test
    @DisplayName("缺陷 10：单次等待不超过剩余 deadline（不是各自跑满 15 秒）")
    void singleCallNeverExceedsRemainingDeadline() {
        ProbeTools tools = new ProbeTools();
        // 单次配额 5 秒，但 deadline 只剩 300ms —— 实际等待必须取 300ms
        AgentToolbox box = AgentToolbox.forTest(List.of(tools),
                5_000, 1, false, 0, 2, 4, 16, retry(), metrics(new SimpleMeterRegistry()));

        long start = System.currentTimeMillis();
        String result = box.execute(req("stubbornSleep", "{\"millis\":2000}"), null,
                start + 300);
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(result.contains("执行超时"), "应当回灌超时，实际：" + result);
        assertTrue(elapsed < 1_500,
                "应当按剩余预算 300ms 放弃，而不是跑满单次配额 5 秒；实际 " + elapsed + "ms");
    }

    @Test
    @DisplayName("缺陷 8：超时后线程仍在跑 → 记录 orphan 指标（池被侵蚀的证据）")
    void timeoutWhileThreadStillRunning_recordsOrphanMetric() throws Exception {
        ProbeTools tools = new ProbeTools();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // 单次 150ms 就放弃；观察器 600ms 时看线程还在不在（工具要睡 1500ms，肯定还在）
        AgentToolbox box = AgentToolbox.forTest(List.of(tools),
                150, 1, false, 600, 2, 4, 16, retry(), metrics(registry));

        long start = System.currentTimeMillis();
        String result = box.execute(req("stubbornSleep", "{\"millis\":1500}"), null,
                Long.MAX_VALUE);
        long callElapsed = System.currentTimeMillis() - start;

        assertTrue(result.contains("执行超时"), "应当回灌超时，实际：" + result);
        assertTrue(callElapsed < 900,
                "调用方应当在 150ms 左右返回，不能等工具睡完；实际 " + callElapsed + "ms");

        // 等观察器结算（600ms 时判定，工具 1500ms 才结束）
        Thread.sleep(900);

        var summary = registry.find("scenic.agent.tool.orphan_threads").summary();
        assertNotNull(summary, "必须记录 orphan 指标 —— 没有它，线程泄漏完全是静默的");
        assertEquals(1, (int) summary.count(), "应当有 1 次孤儿观测");

        assertEquals(0, tools.finished.get(),
                "600ms 时工具还没跑完 —— 这正是「调用方已放弃、线程仍在占用池」的状态");
    }

    @Test
    @DisplayName("缺陷 9：池满时快速拒绝（AbortPolicy），不让调用线程同步跑完工具")
    void poolSaturated_failsFastInsteadOfRunningOnCallerThread() throws Exception {
        ProbeTools tools = new ProbeTools();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // 1 个槽 + 1 个排队位 = 最多容纳 2 个任务，第 3 个必被拒
        AgentToolbox box = AgentToolbox.forTest(List.of(tools),
                10_000, 1, false, 0, 1, 1, 1, retry(), metrics(registry));

        ExecutorService caller = Executors.newFixedThreadPool(2);
        try {
            // 前两个请求占满「1 跑 + 1 排队」，每个工具要睡 2 秒
            for (int i = 0; i < 2; i++) {
                caller.submit(() -> box.execute(
                        req("stubbornSleep", "{\"millis\":2000}"), null, Long.MAX_VALUE));
            }
            assertTrue(tools.firstEntered.await(2, TimeUnit.SECONDS), "第一个任务应当已开始执行");
            Thread.sleep(200);   // 给第二个任务足够时间进队列

            long start = System.currentTimeMillis();
            String result = box.execute(req("stubbornSleep", "{\"millis\":2000}"), null,
                    Long.MAX_VALUE);
            long elapsed = System.currentTimeMillis() - start;

            assertTrue(result.contains("暂时不可用"),
                    "池满时应当回灌「系统繁忙」，实际：" + result);
            assertTrue(elapsed < 500,
                    "必须是快速拒绝。若走 CallerRunsPolicy，调用线程会同步跑满 2 秒，"
                            + "get() 拿到已完成结果、超时彻底失效；实际耗时 " + elapsed + "ms");

            var rejected = registry.find("scenic.agent.tool.rejected").counter();
            assertNotNull(rejected, "拒绝必须被计数 —— 它是背压的显式信号");
            assertEquals(1.0, rejected.count(), 0.001);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    @DisplayName("缺陷 11：默认超时不重试（无法确认下游副作用）")
    void timeout_doesNotRetryByDefault() {
        ProbeTools tools = new ProbeTools();
        AgentToolbox box = AgentToolbox.forTest(List.of(tools),
                120, 3, false, 0, 2, 4, 16, retry(), metrics(new SimpleMeterRegistry()));

        String result = box.execute(req("stubbornSleep", "{\"millis\":800}"), null,
                Long.MAX_VALUE);

        assertTrue(result.contains("执行超时"), "实际：" + result);
        assertEquals(1, tools.calls.get(),
                "默认 retry-on-timeout=false：即使 max-attempts=3，超时也只执行 1 次");
    }

    @Test
    @DisplayName("缺陷 11：显式打开开关后，超时才按 max-attempts 重试")
    void timeout_retriesWhenExplicitlyEnabled() {
        ProbeTools tools = new ProbeTools();
        AgentToolbox box = AgentToolbox.forTest(List.of(tools),
                100, 2, true, 0, 2, 4, 16, retry(), metrics(new SimpleMeterRegistry()));

        String result = box.execute(req("stubbornSleep", "{\"millis\":800}"), null,
                Long.MAX_VALUE);

        assertTrue(result.contains("执行超时"), "实际：" + result);
        assertEquals(2, tools.calls.get(),
                "retry-on-timeout=true 且 max-attempts=2 时，应当执行 2 次");
    }
}
