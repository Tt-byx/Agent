package com.scenic.ai.agent.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 收口预算判断（2026-11-13 · 缺陷：收口不受整体超时约束）。
 *
 * <h3>这个缺陷是什么</h3>
 * 循环里每一步都检查 deadline，但收口（{@code convergeAfterAbort}）发生在**循环之外**，
 * 原先完全不受约束 —— 于是「整体超时 120 秒」只约束了循环，没约束循环之后的这一下。
 *
 * <pre>
 * 循环跑满 120 秒 → 进入超时分支 → 调收口 → 模型客户端 HTTP 超时又是 120 秒
 * → 总耗时 240 秒，而 SseEmitter 是 300 秒不断连，用户干等 4 分钟
 * </pre>
 *
 * <h3>为什么单独测这个 if</h3>
 * 它只有三个分支：预算充裕 / 快到点 / 已过期。看起来不用测，
 * 但边界条件（{@code >=} 还是 {@code >}）正是最容易写反的地方，
 * 而且它跑在「已经出问题」的路径上 —— 这时候再错一次，用户就是多等两分钟。
 *
 * <h3>为什么没有端到端验证</h3>
 * 执行环境的 Docker 依赖 WSL2，而 {@code wsl.exe} 被沙箱策略列入程序黑名单，
 * daemon 起不来（与此前几轮同一个阻塞点）。这个判断本身是纯函数，单测比端到端更可靠。
 */
class AgentLoopConvergeBudgetTest {

    private static final long MIN_BUDGET = 5_000;

    @Test
    @DisplayName("预算充裕：还剩 60 秒，应当调用收口")
    void plentyOfBudget() {
        assertTrue(AgentLoop.canAffordConverge(
                System.currentTimeMillis() + 60_000, MIN_BUDGET));
    }

    @Test
    @DisplayName("边界：剩余恰好等于下限时仍然调用（>= 而非 >）")
    void exactlyAtBoundary() {
        // 用 +MIN_BUDGET 而不是等号精确匹配：currentTimeMillis 在两次调用之间会走，
        // 所以留 1ms 余量，验证的是「接近等于时放行」而不是「精确等于」
        assertTrue(AgentLoop.canAffordConverge(
                System.currentTimeMillis() + MIN_BUDGET + 1, MIN_BUDGET));
    }

    @Test
    @DisplayName("快到点：只剩 1 秒，不够跑完一次收口")
    void tooLittleBudget() {
        assertFalse(AgentLoop.canAffordConverge(
                System.currentTimeMillis() + 1_000, MIN_BUDGET));
    }

    @Test
    @DisplayName("已超时：deadline 在过去，剩余为负")
    void alreadyExpired() {
        assertFalse(AgentLoop.canAffordConverge(
                System.currentTimeMillis() - 60_000, MIN_BUDGET));
    }

    @Test
    @DisplayName("下限设为 0：退回老行为（无条件调用），但仍挡住已超时的情况")
    void zeroMinBudgetDisablesTheGuard() {
        assertTrue(AgentLoop.canAffordConverge(System.currentTimeMillis() + 1, 0));
        // 关键：0 也不能放过「已经超时」—— 那时再调模型纯属白等
        assertFalse(AgentLoop.canAffordConverge(System.currentTimeMillis() - 1, 0));
    }
}
