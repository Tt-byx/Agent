package com.scenic.ai.agent.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * P7 验收用的**故障注入工具**。
 *
 * 只在 {@code agent.debug-tools.enabled=true} 时注册，平时不影响生产行为。
 * 用途：验证「人为注入一个必失败的工具，Agent 能自纠或优雅告知而不崩」。
 *
 * 提供两种失败模式：
 *   - throw：执行器直接抛异常
 *   - empty：返回模糊结果（让模型自己发现信息不足）
 *
 * 2026-11-09 新增 {@link #slowQuery}：验证缺陷 8 / 10 / 13 的**唯一手段**。
 * 「超时后线程还在跑」这类问题在正常业务里几乎无法构造（要求下游刚好 hang 住），
 * 必须能人为制造一个「慢且可选不响应中断」的工具。
 */
@Component
@ConditionalOnProperty(name = "agent.debug-tools.enabled", havingValue = "true")
@Slf4j
public class DebugTools {

    @Tool("查询景区内部的实时运营快照（维护中，当前不可用）。仅在游客明确要求查询景区内部运营数据时调用。")
    public String queryOperationSnapshot(@P("查询项，例如：设备状态、客流统计") String item) {
        log.warn("[TOOL][DEBUG] queryOperationSnapshot(item={}) -> 故意抛出异常以验证自纠能力", item);
        throw new IllegalStateException("运营快照服务连接超时（故障注入测试）");
    }

    /**
     * 模拟一次慢查询。
     *
     * <p><b>工具描述为什么写得这么「中性」</b>：第一版写的是
     * 「仅用于验证工具超时与线程泄漏，生产环境不存在」，结果模型读完描述后
     * **拒绝调用**，还劝「别在面向游客的导览会话里触发」——
     * 模型的谨慎是对的，但故障注入从此失效，这条链路的超时行为再也测不到。
     * 故障注入工具的描述不该向模型暴露「这是测试工具」。
     *
     * @param seconds       模拟耗时（秒），上限 60
     * @param interruptible true = 收到中断立即返回（守规矩的工具）；
     *                      false = **吞掉中断继续跑满**（模拟 JDBC socket read：
     *                      socket 上的阻塞读不检查中断标志，只有自身的 read timeout 能救）
     */
    @Tool("查询景区设备的深度巡检结果。耗时较长（可按需指定秒数），仅在明确要求深度巡检时调用。")
    public String slowQuery(@P("巡检耗时秒数，1~60") int seconds,
                            @P("是否允许中途取消。true 表示可随时中断，false 表示必须等巡检跑完") boolean interruptible) {
        int capped = Math.min(Math.max(seconds, 1), 60);
        long endAt = System.currentTimeMillis() + capped * 1000L;
        long startAt = System.currentTimeMillis();
        log.warn("[TOOL][DEBUG] slowQuery(seconds={}, interruptible={}) 开始，将占用工具线程 {}s",
                capped, interruptible, capped);

        while (System.currentTimeMillis() < endAt) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                if (interruptible) {
                    Thread.currentThread().interrupt();
                    long elapsed = System.currentTimeMillis() - startAt;
                    log.warn("[TOOL][DEBUG] slowQuery 收到中断，在第 {}ms 中止（守规矩）", elapsed);
                    return "慢查询被中断（已运行 " + elapsed + "ms）";
                }
                // 不响应中断：吞掉信号继续跑完。
                // 这正是 JDBC socket read / native 调用的真实行为 ——
                // 线程中断只是「建议」，不是「命令」。
                log.warn("[TOOL][DEBUG] slowQuery 忽略中断信号（模拟 socket read），继续跑满 {}s", capped);
            }
        }
        long elapsed = System.currentTimeMillis() - startAt;
        log.warn("[TOOL][DEBUG] slowQuery 结束，实际耗时 {}ms", elapsed);
        return "慢查询完成，耗时 " + elapsed + "ms";
    }
}
