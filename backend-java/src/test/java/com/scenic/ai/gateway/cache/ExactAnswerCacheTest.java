package com.scenic.ai.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link ExactAnswerCache} 的读写与降级测试。
 *
 * <p>用内存 Map 模拟 Redis，而不是起一个真的 —— 因为这里要测的是
 * **key 的构造、TTL 的传递、异常时的降级**，这三件事和 Redis 本身无关。
 * 真 Redis 的行为（过期、淘汰）属于集成测试，不在这层。
 */
class ExactAnswerCacheTest {

    private final Map<String, String> store = new ConcurrentHashMap<>();
    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private ExactAnswerCache cache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        store.clear();

        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);

        // 用 Map 模拟 Redis 的 SET / GET / DEL，但不对 set 的签名做任何假设 ——
        // 只记录「哪个 key 写了什么」，TTL 单独用 ArgumentCaptor 验证
        doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));

        when(ops.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0, String.class)));
        when(redis.delete(anyString())).thenAnswer(inv -> store.remove(inv.getArgument(0, String.class)) != null);

        cache = new ExactAnswerCache(redis, new ObjectMapper());
    }

    private static CachedAnswer answer(String text) {
        return new CachedAnswer(text, "灵山大佛多高", "FACT", 1_700_000_000_000L, 1.0);
    }

    @Test
    @DisplayName("存入后能原样读出")
    void putThenGet() {
        cache.put("灵山大佛多高", 1, answer("通高 88 米"), 3600);

        Optional<CachedAnswer> got = cache.get("灵山大佛多高", 1);
        assertTrue(got.isPresent());
        assertEquals("通高 88 米", got.get().answer());
        assertEquals("FACT", got.get().ttlClass());
        assertEquals(1_700_000_000_000L, got.get().cachedAt());
    }

    @Test
    @DisplayName("TTL 按秒传给 Redis（不是毫秒）")
    void ttlPassedInSeconds() {
        cache.put("灵山大佛多高", 1, answer("通高 88 米"), 168 * 3600);

        org.mockito.ArgumentCaptor<Long> timeoutCaptor = org.mockito.ArgumentCaptor.forClass(Long.class);
        org.mockito.ArgumentCaptor<TimeUnit> unitCaptor = org.mockito.ArgumentCaptor.forClass(TimeUnit.class);
        org.mockito.Mockito.verify(ops)
                .set(anyString(), anyString(), timeoutCaptor.capture(), unitCaptor.capture());

        assertEquals(604800L, timeoutCaptor.getValue(),
                "168 小时必须传成 604800 秒；传成毫秒会变成 7 分钟");
        assertEquals(TimeUnit.SECONDS, unitCaptor.getValue());
    }

    @Test
    @DisplayName("版本不同 → key 不同 → 旧条目读不到")
    void versionIsolation() {
        cache.put("灵山大佛多高", 1, answer("通高 88 米"), 3600);

        assertTrue(cache.get("灵山大佛多高", 1).isPresent());
        assertTrue(cache.get("灵山大佛多高", 2).isEmpty(),
                "知识库 bump 到 2 之后，版本 1 写的缓存必须读不到");
    }

    @Test
    @DisplayName("query 不同 → key 不同")
    void queryIsolation() {
        cache.put("灵山大佛多高", 1, answer("通高 88 米"), 3600);

        assertTrue(cache.get("灵山梵宫多高", 1).isEmpty());
    }

    @Test
    @DisplayName("key 是定长 sha256，不含原文")
    void keyIsHashed() {
        String key = cache.buildKey("灵山大佛多高", 1);
        assertTrue(key.startsWith("cache:exact:"));
        assertEquals("cache:exact:".length() + 64, key.length(), "sha256 是 64 个十六进制字符");
        assertTrue(!key.contains("灵山"), "key 里不该出现用户输入的原文");
    }

    @Test
    @DisplayName("拼接不撞车：('ab',12) 与 ('ab1',2) 必须是不同 key")
    void noConcatenationCollision() {
        assertNotEquals(cache.buildKey("ab", 12), cache.buildKey("ab1", 2));
    }

    @Test
    @DisplayName("TTL ≤ 0 时不写入（避免写一条立刻过期的 key）")
    void zeroTtlSkipsWrite() {
        cache.put("灵山大佛多高", 1, answer("通高 88 米"), 0);
        assertTrue(store.isEmpty());
    }

    @Test
    @DisplayName("Redis 异常时读返回 empty、写静默失败（fail-open）")
    void redisFailureIsFailOpen() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(broken.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenThrow(new RuntimeException("connection refused"));
        doAnswer(inv -> {
            throw new RuntimeException("connection refused");
        }).when(ops).set(anyString(), anyString(), any(Long.class), any(TimeUnit.class));

        ExactAnswerCache brokenCache = new ExactAnswerCache(broken, new ObjectMapper());

        assertTrue(brokenCache.get("灵山大佛多高", 1).isEmpty());
        brokenCache.put("灵山大佛多高", 1, answer("x"), 3600);   // 不抛即通过
    }

    @Test
    @DisplayName("evict：删掉当前版本的条目")
    void evict() {
        cache.put("灵山大佛多高", 1, answer("通高 88 米"), 3600);
        String key = cache.buildKey("灵山大佛多高", 1);

        cache.evict("灵山大佛多高", 1);

        assertNull(store.get(key));
    }
}
