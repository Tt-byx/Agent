package com.scenic.ai.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 启动期校验「分层超时」的层间关系（2026-11-09 · 缺陷 13 / R19）。
 *
 * <h3>为什么需要这个组件</h3>
 * 超时不是「配一个数」就完事，它是**三层**，而且必须**内层小于外层**：
 *
 * <pre>
 *   IO 层（物理）      HTTP 8s / JDBC statement 10s / 连接池 3s
 *        ↓ 必须更小
 *   工具层（调用方）    get(min(15s, 剩余 deadline))
 *        ↓ 必须更小
 *   整轮（兜底）       Agent 120s
 * </pre>
 *
 * <p>反过来会怎样：如果 JDBC statement timeout 是 30 秒、工具层是 15 秒，
 * 那么工具层 15 秒就放弃了，**SQL 还在数据库上跑 15 秒**，占着连接和工具线程。
 * 这正是缺陷 8 描述的「超时后线程继续跑」—— 只是卡点从 socket 挪到了 SQL。
 * 这个错误在运行期完全看不出来：日志会说「工具超时」，指标会说「超时 +1」，
 * 没有人知道库里还挂着一句 SQL。
 *
 * <p>所以启动时就检查一遍，配颠倒了直接 WARN 出来 —— 比上线后查一周要好。
 */
@Component
@Slf4j
public class TimeoutLayeringReporter {

    public TimeoutLayeringReporter(
            @Value("${agent.timeout-seconds:120}") long agentTimeoutSeconds,
            @Value("${agent.tool.timeout-ms:15000}") long toolTimeoutMs,
            @Value("${spring.datasource.hikari.connection-timeout:30000}") long connTimeoutMs,
            @Value("${mybatis-plus.configuration.default-statement-timeout:0}") int statementTimeoutSeconds,
            @Value("${pgvector.connect-timeout-ms:5000}") long pgConnectTimeoutMs,
            @Value("${embedding.timeout-seconds:30}") long embeddingTimeoutSeconds) {

        long agentMs = agentTimeoutSeconds * 1000L;
        long statementMs = statementTimeoutSeconds * 1000L;

        log.info("超时分三层：IO [HTTP 8000 / JDBC {} / 连接池 {}(MySQL) {}ms(pgvector)] "
                        + "< 工具 {}ms（且不超过剩余 deadline）< 整轮 {}ms",
                statementMs == 0 ? "未设(0=无限)" : statementMs,
                connTimeoutMs, pgConnectTimeoutMs,
                toolTimeoutMs, agentMs);

        // 1) IO 层必须比工具层更快失败，否则工具放弃了、底层还在跑
        if (statementMs > 0 && statementMs >= toolTimeoutMs) {
            log.warn("[TIMEOUT] JDBC statement-timeout {}ms ≥ 工具超时 {}ms —— "
                            + "工具放弃后 SQL 仍在库里执行，连接与线程被白占。"
                            + "请把 default-statement-timeout 调到小于 {}(秒)。",
                    statementMs, toolTimeoutMs, toolTimeoutMs / 1000);
        }
        if (connTimeoutMs >= toolTimeoutMs) {
            log.warn("[TIMEOUT] 连接池 connection-timeout {}ms ≥ 工具超时 {}ms —— "
                            + "池被占满时，工具线程会先卡在「拿连接」上，"
                            + "「15 秒超时」又变成「超时后线程继续跑」。",
                    connTimeoutMs, toolTimeoutMs);
        }
        if (embeddingTimeoutSeconds * 1000L >= toolTimeoutMs) {
            log.warn("[TIMEOUT] embedding 超时 {}ms ≥ 工具超时 {}ms —— "
                            + "知识库检索里的向量化调用会比工具层更晚放弃。",
                    embeddingTimeoutSeconds * 1000L, toolTimeoutMs);
        }

        // 2) 工具层必须比整轮更短，否则「整轮 120s」形同虚设
        if (toolTimeoutMs >= agentMs) {
            log.warn("[TIMEOUT] 工具超时 {}ms ≥ 整轮超时 {}ms —— "
                            + "单个工具就能耗尽整轮预算，deadline 来不及拦截。",
                    toolTimeoutMs, agentMs);
        }

        log.info("[TIMEOUT] 层间关系校验完成（内层 < 外层 才成立）");
    }
}
