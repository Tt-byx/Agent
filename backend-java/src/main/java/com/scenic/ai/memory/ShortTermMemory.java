package com.scenic.ai.memory;

import com.scenic.ai.exception.RedisShortCircuitException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * P8 · 短期记忆（Redis 滑窗）。
 *
 * 存每轮对话的「用户一条 + 助手一条」，按会话隔离，滑动窗口只保留最近 N 轮。
 * 溢出的旧消息交给摘要层；摘要本身也存在 Redis（key = short:{id}:summary）。
 *
 * 设计要点：
 *   - **读写都不抛异常**：Redis 挂了只影响记忆，不能影响问答主流程（降级为无记忆）；
 *   - key 带过期时间，避免无人清理的会话无限占用内存。
 */
@Component
@Slf4j
public class ShortTermMemory {

    private static final String KEY_PREFIX = "memory:short:";
    private static final String SUMMARY_KEY = "memory:short:%s:summary";
    private static final Duration TTL = Duration.ofHours(24);

    /**
     * 2026-10-29（D21）· 追加 + 续期打包成一次 Lua 调用。
     *
     * <p>原实现是两条命令：{@code rightPush} 然后 {@code expire}。若第二条失败（网络抖动、
     * 客户端超时、连接被中间件掐断），这个 key 就**永久没有 TTL** —— 会话记忆会一直驻留，
     * 而类注释还写着「key 带过期时间，避免无人清理的会话无限占用内存」。
     *
     * <p>Redis 执行 Lua 时是单线程原子的：要么两条都生效，要么都不生效。
     * 而且只在服务端算一次，比两次往返省一个 RTT。
     */
    private static final DefaultRedisScript<Long> APPEND_SCRIPT = new DefaultRedisScript<>(
            "redis.call('RPUSH', KEYS[1], ARGV[1]) "
                    + "redis.call('EXPIRE', KEYS[1], ARGV[2]) "
                    + "return 1",
            Long.class);

    /**
     * 2026-11-09 · 回填脚本：**只在 key 不存在时**写入。
     *
     * <p>为什么必须是「不存在才写」而不是直接 RPUSH：
     * 回源是「读 Redis 失败 → 查库 → 写回 Redis」三步，中间有窗口。
     * 如果 A 查库期间 B 已经往 key 里写了新消息，A 回来再 RPUSH 就会**重复追加**；
     * 如果 A 用 DEL + RPUSH 覆盖，则会**丢掉 B 刚写的那条**。
     * 用 EXISTS 守卫后：谁先到谁生效，后来的直接放弃回填（本轮照样用查库结果回答）。
     *
     * <p>参数：ARGV[1] = TTL 秒，ARGV[2..] = 消息 JSON。
     */
    private static final DefaultRedisScript<Long> BACKFILL_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end "
                    + "for i = 2, #ARGV do redis.call('RPUSH', KEYS[1], ARGV[i]) end "
                    + "redis.call('EXPIRE', KEYS[1], ARGV[1]) "
                    + "return 1",
            Long.class);

    /**
     * 2026-11-10 · 滑窗出队：LRANGE + LTRIM 打包成一次 Lua 调用。
     *
     * <p>原实现是两条命令：{@code range} 取、{@code trim} 删。两条之间任何一个环节出问题，
     * 状态都会不一致：
     * <ul>
     *   <li><b>取成功、删失败</b>（网络抖动 / 客户端超时）→ 这批消息既被摘要、又留在滑窗里，
     *       下一轮会被**再取一次**，摘要里出现重复内容；</li>
     *   <li><b>删成功、进程在解析或摘要前崩掉</b> → 消息从 Redis 消失了，摘要里也没有，
     *       属于**永久丢失**（MySQL 里还有原文，但滑窗已经跳过它们）。</li>
     * </ul>
     *
     * <p>Redis 执行 Lua 时是单线程原子的：取和删要么都生效、要么都不生效。
     *
     * <p><b>这个脚本修不了什么</b>：它只保证「取走」与「删除」是一个原子步。
     * 取走之后、摘要写回之前如果进程崩溃，那批消息仍然会丢 ——
     * 真正的 at-least-once 需要「先入待摘要队列、摘要成功再确认」，那是另一个量级的改动。
     * 这里先消除最容易发生的那一半：两条命令之间的不一致。
     */
    private static final DefaultRedisScript<List> DRAIN_SCRIPT = new DefaultRedisScript<>(
            "local items = redis.call('LRANGE', KEYS[1], 0, ARGV[1] - 1) "
                    + "if #items > 0 then redis.call('LTRIM', KEYS[1], #items, -1) end "
                    + "return items",
            List.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    /** 持久底座：Redis 过期后从这里恢复（2026-11-09 新增） */
    private final ConversationHistoryStore historyStore;
    private final int maxTurns;

    public record Turn(String role, String content) {}

    public ShortTermMemory(StringRedisTemplate redis,
                           ObjectMapper objectMapper,
                           ConversationHistoryStore historyStore,
                           @Value("${memory.short-term.max-turns:10}") int maxTurns) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.historyStore = historyStore;
        this.maxTurns = Math.max(maxTurns, 1);
        log.info("短期记忆就绪：滑窗 {} 轮（窗口容量 {} 条消息），Redis 未命中时回源 MySQL",
                maxTurns, windowSize());
    }

    /**
     * 滑窗容量（消息条数，1 轮 = 2 条）。
     *
     * Wave 6 · 修 B3：此前 `AgentLoop` 里硬编码了 20 条，与这里的 maxTurns 各说各话；
     * 而配置项 `summarize-threshold` 先被 clamp 到 maxTurns×2、又被赋给一个**从未被读取**的字段 ——
     * 是一个「看起来能调、实际是死的」配置（比没有配置更误导）。
     * 现在窗口容量**只由 `max-turns` 决定**，并从记忆组件统一对外提供。
     */
    public int windowSize() {
        return maxTurns * 2;
    }

    public void append(String sessionId, String role, String content) {
        if (sessionId == null || sessionId.isBlank() || content == null || content.isBlank()) {
            return;
        }
        try {
            String key = KEY_PREFIX + sessionId;
            // D21：RPUSH + EXPIRE 原子化（见 APPEND_SCRIPT 的注释）
            redis.execute(APPEND_SCRIPT,
                    java.util.List.of(key),
                    objectMapper.writeValueAsString(new Turn(role, content)),
                    String.valueOf(TTL.toSeconds()));
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("短期记忆写入失败（不影响主流程）: {}", e.getMessage());
        }
    }

    /** 最近 N 轮的消息（按时序升序） */
    public List<Turn> recent(String sessionId) {
        return recent(sessionId, maxTurns);
    }

    public List<Turn> recent(String sessionId, int turns) {
        List<Turn> result = new ArrayList<>();
        if (sessionId == null || sessionId.isBlank()) {
            return result;
        }
        try {
            String key = KEY_PREFIX + sessionId;
            Long size = redis.opsForList().size(key);
            if (size == null || size == 0) {
                // 2026-11-09：Redis 里没有（24h 过期 / 换实例 / 首次访问）→ 回源 MySQL。
                // 这是「几天后回到同一个会话窗口还能接着聊」的关键一步。
                return recoverFromDb(sessionId, turns);
            }
            long start = Math.max(0L, size - turns * 2L);
            List<String> raw = redis.opsForList().range(key, start, size - 1);
            if (raw == null) {
                return result;
            }
            for (String item : raw) {
                try {
                    result.add(objectMapper.readValue(item, Turn.class));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("短期记忆读取失败，尝试从数据库恢复: {}", e.getMessage());
            // Redis 抖动（非短路）时不要直接「降级为无记忆」——库里的历史还在，读它更好
            return recoverFromDb(sessionId, turns);
        }
        return alignToTurnBoundary(result);
    }

    /**
     * Redis 未命中时的回源：查 MySQL → 回填 Redis → 返回。
     *
     * <p>回填的意义不只是「让下一次快」——它还让后续的 {@code append} / {@code drain}
     * 有一个连续的 list 可操作。否则这一轮用的是查库结果，下一轮 append 却写进一个空 list，
     * 滑窗就从「10 轮」退化成「1 轮」。
     */
    private List<Turn> recoverFromDb(String sessionId, int turns) {
        try {
            List<Turn> loaded = historyStore.loadRecentTurns(sessionId, turns * 2);
            if (loaded.isEmpty()) {
                return List.of();
            }
            List<Turn> usable = dropTrailingUser(loaded);
            backfillRedis(sessionId, usable);
            log.info("[MEMORY] 会话记忆从数据库恢复：{} 条消息（Redis 已过期或未预热）", usable.size());
            return alignToTurnBoundary(usable);
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("会话记忆恢复失败（降级为无记忆）: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 丢掉结尾孤立的 user 消息。
     *
     * <p>数据库里可能出现「有提问、没有回答」的尾巴：模型调用失败（MODEL_ERROR）时
     * {@code ChatServiceImpl} 不落 assistant 消息（避免把错误话术当成真实回答）。
     * 这条 user 如果被带进滑窗，模型会看到一句**没人回应**的提问，
     * 而本轮又会追加一条新的 user —— 连续两条用户消息，语义混乱。
     */
    private static List<Turn> dropTrailingUser(List<Turn> turns) {
        if (!turns.isEmpty() && "user".equals(turns.get(turns.size() - 1).role())) {
            return new ArrayList<>(turns.subList(0, turns.size() - 1));
        }
        return turns;
    }

    /** 回填 Redis（EXISTS 守卫，避免覆盖并发写入的新消息） */
    private void backfillRedis(String sessionId, List<Turn> turns) {
        if (turns.isEmpty()) {
            return;
        }
        try {
            List<String> args = new ArrayList<>(turns.size() + 1);
            args.add(String.valueOf(TTL.toSeconds()));
            for (Turn turn : turns) {
                args.add(objectMapper.writeValueAsString(turn));
            }
            Long written = redis.execute(BACKFILL_SCRIPT,
                    java.util.List.of(KEY_PREFIX + sessionId), args.toArray());
            if (written != null && written == 0L) {
                log.debug("[MEMORY] 回源期间 Redis 已被并发写入，跳过回填（不覆盖新消息）");
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("会话记忆回填 Redis 失败（本次直接使用数据库结果）: {}", e.getMessage());
        }
    }

    /**
     * 2026-10-29（D20）· 把窗口对齐到「轮」的边界。
     *
     * <p>窗口是按条数往回退的（{@code size - turns*2}）。当 list 长度是**奇数**时，
     * 退到的起点会落在 assistant 上，窗口就变成「导游先说一句，没有对应的提问」：
     *
     * <pre>
     * 导游: 灵山大佛通高88米……      ← 孤立的开头，模型不知道在回答什么
     * 游客: 那门票多少钱
     * 导游: 成人票210元
     * </pre>
     *
     * <p>奇数长度的可达路径：模型返回空 {@code text()} 时 assistant 那条被前置校验挡掉、
     * 或 Redis 抖动导致第二条 append 丢失。
     *
     * <p>在**读取侧**兜底而不是在写入侧保证成对：窗口的职责就是「给我一段能读的对话」，
     * 这个约束应该由窗口自己保证，而不是要求写入方永远不出错。
     */
    private List<Turn> alignToTurnBoundary(List<Turn> turns) {
        if (!turns.isEmpty() && "assistant".equals(turns.get(0).role())) {
            return new ArrayList<>(turns.subList(1, turns.size()));
        }
        return turns;
    }

    public long size(String sessionId) {
        try {
            Long size = redis.opsForList().size(KEY_PREFIX + sessionId);
            return size == null ? 0 : size;
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            // 2026-10-29（D19）· 这里必须打日志。返回 0 在语义上有二义性 ——
            // 「这轮没有记忆」和「我不知道有多少」混在一起，调用方无法区分。
            // 更糟的是 0 会被 AgentLoop 当成「没超窗」从而跳过摘要；等 Redis 恢复后
            // 一次 drain 一大批，单次摘要的 token 成本可能翻十倍。
            log.warn("短期记忆长度读取失败（按 0 处理，本轮会跳过摘要）: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * 取出最旧的 count 条（用于摘要后移出滑窗）。
     *
     * <p>2026-10-29（D10）：这里必须挡住 {@code count <= 0}。
     * Redis 的 {@code LRANGE key 0 -1} 语义是「**取全部**」，不是「空范围」——
     * 原实现 {@code range(key, 0, count - 1)} 在 {@code count == 0} 时会变成
     * {@code range(key, 0, -1)}，先取走全部、再 {@code trim(size, -1)} 把整个 list 清空。
     * 也就是说「取 0 条」的实际行为是「取走全部并清空」。
     *
     * <p>当前调用方（{@code AgentLoop}）有 {@code size > window} 守卫，所以 count 至少为 1，
     * 这个问题暂时不可达。但签名允许传 0，且失败是**静默的**（catch 吞掉异常、trim 成功后连日志都没有）——
     * 将来把守卫从 {@code >} 改成 {@code >=} 就是一次无声的全量记忆清空。
     * 所有「取 N 条」的 API 都该在入口挡住非正数。
     *
     * <p>2026-11-10：取 + 删改为一次 Lua 调用（见 {@link #DRAIN_SCRIPT}），
     * 消除「取到了但没删掉」「删掉了但没取到」这两种中间态。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public List<Turn> drain(String sessionId, long count) {
        List<Turn> drained = new ArrayList<>();
        // D10 守卫：非正数直接返回，绝不交给 Redis 的负索引语义去处理
        if (count <= 0 || sessionId == null || sessionId.isBlank()) {
            return drained;
        }
        try {
            List<String> raw = redis.execute(
                    DRAIN_SCRIPT,
                    java.util.List.of(KEY_PREFIX + sessionId),
                    String.valueOf(count));
            if (raw == null || raw.isEmpty()) {
                return drained;
            }
            for (String item : raw) {
                try {
                    drained.add(objectMapper.readValue(item, Turn.class));
                } catch (Exception ignored) {
                    // 单条脏数据不能让整批丢掉。注意它已经从 list 里删除了，
                    // 这里只能记日志（原文在 MySQL 里还有，可人工对账）。
                    log.warn("短期记忆滑出时跳过一条无法解析的消息");
                }
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("短期记忆滑出失败: {}", e.getMessage());
        }
        return drained;
    }

    /**
     * 写入会话摘要：**先落库，再写缓存**（2026-11-09 改为双写）。
     *
     * <p>顺序不能反：MySQL 成功、Redis 失败时，24h 后还能从库里恢复；
     * 反过来则是「缓存里有值、库里没有」—— 缓存一过期，摘要永久丢失。
     *
     * <p>为什么摘要是「累积重写」：每次滑窗溢出都把「旧摘要 + 新移出的消息」
     * 交给模型重写一份，覆盖旧值。所以这里只需要一次 upsert，没有版本链。
     */
    public void setSummary(String sessionId, String summary) {
        if (sessionId == null || sessionId.isBlank() || summary == null || summary.isBlank()) {
            return;
        }
        boolean persisted = historyStore.saveSummary(sessionId, summary);
        try {
            redis.opsForValue().set(String.format(SUMMARY_KEY, sessionId), summary, TTL);
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("摘要写 Redis 失败（已落库，下次读取会回源）: {}", e.getMessage());
        }
        if (!persisted) {
            log.warn("摘要未落库，24h 后可能丢失（Redis 里仍有临时副本）");
        }
    }

    /**
     * 读会话摘要：Redis 未命中则回源 MySQL 并回填。
     *
     * <p>这是「聊了 30 轮、三天后回来还记得前 20 轮」的关键 ——
     * 摘要原先只在 Redis，24h 后与短期记忆一起消失。
     *
     * <p>D19 的老问题顺带解决了：原先 Redis 读失败会返回 null，
     * {@code summarize()} 以为「没有旧摘要」于是覆盖写，历史摘要就丢了。
     * 现在读失败会去库里拿，拿不到才是真的没有。
     */
    public String summary(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        String key = String.format(SUMMARY_KEY, sessionId);
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null && !cached.isBlank()) {
                return cached;
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.warn("会话摘要读 Redis 失败，改读数据库: {}", e.getMessage());
        }

        String fromDb = historyStore.loadSummary(sessionId);
        if (fromDb == null) {
            return null;
        }
        try {
            redis.opsForValue().set(key, fromDb, TTL);
            log.info("[MEMORY] 会话摘要从数据库恢复（{} 字）", fromDb.length());
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("摘要回填 Redis 失败（本次直接用数据库结果）: {}", e.getMessage());
        }
        return fromDb;
    }
}
