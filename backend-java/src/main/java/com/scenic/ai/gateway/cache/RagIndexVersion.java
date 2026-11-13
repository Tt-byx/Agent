package com.scenic.ai.gateway.cache;

import com.scenic.ai.exception.RedisShortCircuitException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 知识库索引版本号（2026-11-10 · 让「知识库更新后旧答案失效」成为可能）。
 *
 * <h3>没有它会发生什么</h3>
 * 语义缓存存的是「问题 + 当时生成的答案」。答案的内容来自知识库。
 * 知识库一改（比如门票从 210 调到 220），缓存里的旧答案**完全不知道自己已经过时** ——
 * 它会继续被命中，直到 TTL 到点。FACT 类的 TTL 是 7 天，也就是说
 * **票价改了一周内，缓存仍在给游客报旧价**。
 *
 * <p>用版本号把这件事变成一次原子操作：
 * <pre>
 * 写入缓存时   metadata.index_version = 当前版本
 * 读取缓存时   filter: index_version == 当前版本
 * 知识库变更   version++    → 所有旧条目一次性失效（不用扫表、不用删数据）
 * </pre>
 *
 * <h3>为什么不删旧数据</h3>
 * 删数据要先查出「哪些属于旧版本」再批量删，慢、且删一半失败会留下混合状态。
 * 版本号只是让它们**不再被读到**，靠 TTL 自然淘汰。写一次 integer，零风险。
 *
 * <h3>为什么版本号必须是「单调递增的整数」而不是时间戳</h3>
 * 时间戳在多实例、时钟回拨、批量导入时可能重复或倒退。
 * 递增整数由一个地方产生（本类），语义清晰。
 *
 * <p><b>本类不做 Redis 重连或定期刷新</b>：版本号在内存里，启动读一次、bump 写一次。
 * 当前是单实例部署（见方案 §2.2 非目标），多实例一致性不在范围内。
 * 如果将来要扩多实例，改法是在 {@link #current()} 里加一个短 TTL 的本地缓存 + 定期拉取。
 */
@Component
@Slf4j
public class RagIndexVersion {

    private static final String KEY = "rag:index:version";
    private static final int DEFAULT_VERSION = 1;

    private final AtomicInteger version;
    private final StringRedisTemplate redis;

    public RagIndexVersion(StringRedisTemplate redis) {
        this.redis = redis;
        this.version = new AtomicInteger(loadFromRedis());

        if (version.get() == DEFAULT_VERSION) {
            log.info("[INDEX] 知识库索引版本：{}（{}）", version.get(),
                    "Redis 无记录，按首次启动处理");
        } else {
            log.info("[INDEX] 知识库索引版本：{}（从 Redis 恢复）", version.get());
        }
    }

    /** 当前版本。读的是内存，不查 Redis —— 它在每次缓存读写时都会被调用 */
    public int current() {
        return version.get();
    }

    /**
     * 版本自增并写回 Redis。
     *
     * <p><b>只在知识库内容真正变化时调用</b>：导入完成、删除完成、手工重建完成。
     * 不要在每次查询或每次 reload 时调 —— 那会让缓存命中率归零。
     *
     * @return 新版本号
     */
    public int bump() {
        int next = version.incrementAndGet();
        try {
            redis.opsForValue().set(KEY, String.valueOf(next));
        } catch (Exception e) {
            // 刻意**不** rethrow（连 RedisShortCircuitException 也不）：
            // 这个组件在启动期构造，Redis 没起来时抛异常会让整个应用起不来；
            // bump 的调用方是文档导入/重建，那些操作已经成功了，
            // 不该因为「版本号写不进去」而回滚一次成功的导入。
            // 缓存层整体是 fail-open 的，版本号丢了最多是旧缓存多活一会儿。
            log.warn("[INDEX] 版本号写回 Redis 失败（本进程仍用 {}，重启后会回退）: {}",
                    next, e.getMessage());
        }
        log.warn("[INDEX] 知识库索引版本 bump：{} → {}，所有旧版本缓存条目立即失效",
                next - 1, next);
        return next;
    }

    private int loadFromRedis() {
        try {
            String raw = redis.opsForValue().get(KEY);
            if (raw == null || raw.isBlank()) {
                return DEFAULT_VERSION;
            }
            return Math.max(DEFAULT_VERSION, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            log.warn("[INDEX] 版本号格式非法（{}），按 {} 处理", e.getMessage(), DEFAULT_VERSION);
            return DEFAULT_VERSION;
        } catch (Exception e) {
            // 刻意**不** rethrow：这个组件在启动期构造，Redis 没起来时抛异常会让应用起不来。
            // 缓存层整体是 fail-open 的，版本号读不到就用默认值，等 Redis 恢复后 bump 会重新建立。
            log.warn("[INDEX] 版本号读取失败，使用默认值 {}（缓存将按冷启动处理）: {}",
                    DEFAULT_VERSION, e.getMessage());
            return DEFAULT_VERSION;
        }
    }
}
