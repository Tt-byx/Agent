package com.scenic.ai.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.scenic.ai.entity.ConversationSummary;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface ConversationSummaryMapper extends BaseMapper<ConversationSummary> {

    /**
     * 写入或覆盖摘要（一个会话一份）。
     *
     * <p>为什么不走 {@code selectById → update/insert}：那是两次往返，
     * 并发摘要（同一会话理论上被 {@code summaryExecutor} 单线程串行，但
     * 重启/多实例时可能并行）会撞主键。
     * {@code ON DUPLICATE KEY UPDATE} 是一条原子语句，天然幂等。
     *
     * <p>{@code VALUES(summary)} 在 MySQL 8.0.20 起被标记为 deprecated
     * （推荐用 {@code AS new} 别名），但仍然可用；这里保留旧语法是为了兼容 5.7。
     */
    @Insert("INSERT INTO conversation_summary (session_id, summary) "
            + "VALUES (#{sessionId}, #{summary}) "
            + "ON DUPLICATE KEY UPDATE summary = VALUES(summary), updated_at = CURRENT_TIMESTAMP")
    int upsert(@Param("sessionId") String sessionId, @Param("summary") String summary);

    /** 只取摘要文本，不加载整行（{@code selectById} 会带出 updated_at，没必要） */
    @Select("SELECT summary FROM conversation_summary WHERE session_id = #{sessionId}")
    String selectSummary(@Param("sessionId") String sessionId);
}
