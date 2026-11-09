package com.scenic.ai.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.scenic.ai.entity.ChatMessage;
import com.scenic.ai.entity.Conversation;
import com.scenic.ai.exception.RedisShortCircuitException;
import com.scenic.ai.mapper.ChatMessageMapper;
import com.scenic.ai.mapper.ConversationMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话历史的**持久底座**（2026-11-09 新增）。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>短期记忆原先只存在 Redis（{@code memory:short:{sessionId}}，TTL 24h）。
 * 后果是：用户今天聊完，三天后回到同一个会话窗口，模型完全不认识他 ——
 * 「失忆」。而 Redis 的 24h 过期是**设计如此**（避免无人清理的会话占内存），
 * 不该为了持久化把它改成永不过期。
 *
 * <p>正确的分层是：
 *
 * <pre>
 *   Redis   → 热缓存：命中就用，60ms 级
 *   MySQL   → 持久底座：Redis 没有就回源，再回填 Redis
 * </pre>
 *
 * <h3>为什么不用新建表</h3>
 *
 * <p>{@code chat_message} 表**早就存了每一条消息**（{@code ChatServiceImpl} 在两个写库点
 * 各 insert 一次），{@code conversation} 表有 {@code session_id} 唯一索引。
 * 也就是说数据一直都在，缺的只是「读路径没查它」。所以这里只做读取，不碰写入。
 *
 * <h3>摘要为什么不恢复</h3>
 *
 * <p>摘要（{@code memory:short:{sessionId}:summary}）同样在 Redis 里，24h 后一起过期。
 * 这次**没有**把它持久化，代价是：过期后回来只能拿到最近 {@code max-turns} 轮，
 * 更早的内容不再是「摘要」而是「没有」。
 *
 * <p>接受这个降级的原因：
 * <ol>
 *   <li>滑窗本来就只带最近 10 轮，摘要是压缩更早内容的优化，不是必需；</li>
 *   <li>跨会话的**长期偏好**存在 pgvector（{@code visitor_memory}），不受 TTL 影响 ——
 *       「带小孩」「喜欢历史」这类真正需要记住的东西还在；</li>
 *   <li>加持久化要改表结构，而 schema.sql 在 MySQL 上不会自动执行，迁移成本与收益不匹配。</li>
 * </ol>
 */
@Component
@Slf4j
public class ConversationHistoryStore {

    private final ConversationMapper conversationMapper;
    private final ChatMessageMapper chatMessageMapper;

    public ConversationHistoryStore(ConversationMapper conversationMapper,
                                    ChatMessageMapper chatMessageMapper) {
        this.conversationMapper = conversationMapper;
        this.chatMessageMapper = chatMessageMapper;
    }

    /**
     * 从 MySQL 读最近 {@code maxMessages} 条消息，按时序升序返回。
     *
     * <p>只取 {@code user} / {@code assistant} 两种角色 —— {@code system} 消息（如果有）
     * 不属于对话历史，塞进滑窗会让模型以为用户说过那些话。
     *
     * <p>实现是「先按 id 倒序取 N 条，再反转」，不是「正序取全部再截尾」：
     * 长会话（几百条）时前者只读 N 行，后者要把整段历史拉进内存。
     *
     * @return 空列表表示「没有这个会话」或「读失败」，调用方按无记忆处理
     */
    public List<ShortTermMemory.Turn> loadRecentTurns(String sessionId, int maxMessages) {
        if (sessionId == null || sessionId.isBlank() || maxMessages <= 0) {
            return List.of();
        }
        try {
            Conversation conversation = conversationMapper.selectOne(
                    new LambdaQueryWrapper<Conversation>()
                            .eq(Conversation::getSessionId, sessionId));
            if (conversation == null) {
                // 会话还没落库（或者 sessionId 是客户端瞎填的）——不是错误，按无记忆处理
                return List.of();
            }

            List<ChatMessage> latest = chatMessageMapper.selectList(
                    new LambdaQueryWrapper<ChatMessage>()
                            .eq(ChatMessage::getConversationId, conversation.getId())
                            .in(ChatMessage::getRole, "user", "assistant")
                            .orderByDesc(ChatMessage::getId)
                            .last("LIMIT " + maxMessages));
            if (latest == null || latest.isEmpty()) {
                return List.of();
            }

            List<ShortTermMemory.Turn> turns = new ArrayList<>(latest.size());
            for (int i = latest.size() - 1; i >= 0; i--) {
                ChatMessage m = latest.get(i);
                if (m.getContent() == null || m.getContent().isBlank()) {
                    continue;   // 历史脏数据：空内容进滑窗会变成一条「用户什么也没说」
                }
                turns.add(new ShortTermMemory.Turn(m.getRole(), m.getContent()));
            }
            return turns;
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("会话历史从数据库恢复失败（本轮降级为无记忆）: {}", e.getMessage());
            return List.of();
        }
    }
}
