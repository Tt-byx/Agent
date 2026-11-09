package com.scenic.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话摘要（2026-11-09 新增）。
 *
 * <p>一个会话一份，累积重写：每次滑窗溢出（{@code drain}）后，
 * 基于「旧摘要 + 新移出的消息」重新生成一份，覆盖旧值。
 *
 * <p><b>它是真相源，Redis 只是缓存</b>：
 * {@code memory:short:{sessionId}:summary} 过期后从这里恢复，
 * 否则用户几天后回到长会话，早期几十轮的内容会彻底消失。
 */
@Data
@TableName("conversation_summary")
public class ConversationSummary {

    /** 主键就是 sessionId —— 一个会话只有一份摘要，天然一对一 */
    @TableId(type = IdType.INPUT)
    private String sessionId;

    private String summary;

    private LocalDateTime updatedAt;
}
