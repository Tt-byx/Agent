package com.scenic.ai.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.exception.RedisShortCircuitException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * L1 精确匹配缓存（2026-11-10 · Redis String）。
 *
 * <h3>为什么语义缓存之外还要一层精确缓存</h3>
 * 语义缓存的每次查询都要先算 embedding（一次 HTTP，100~200ms），
 * 再在 pgvector 里做向量检索。而游客的真实提问有相当一部分是**字节级重复**的：
 * 「门票多少钱」「大佛多高」「洗手间在哪」这类高频问题，
 * 一个人问完下一个人接着问，文本一字不差。
 *
 * <p>为这些请求付 200ms 的 embedding 是不必要的。L1 用一次 Redis GET（通常 &lt; 5ms）
 * 把它们挡在前面，L2 只在 L1 未命中时才启动。
 *
 * <h3>为什么 key 用 sha256 而不是把 query 直接拼进去</h3>
 * <ul>
 *   <li>长度：query 可能几十上百字，Redis 的 key 越短越省内存、越省网络</li>
 *   <li>安全：query 会进入 Redis 的 KEYS 空间，原样存意味着用户输入直接出现在运维视野里</li>
 *   <li>一致：sha256 定长，不受编码/空白细微差异影响（归一化之后仍然一致）</li>
 * </ul>
 *
 * <h3>为什么 key 里要带 scope 与 version</h3>
 * <ul>
 *   <li>{@code scope}：现在只有 {@code public}。预留给将来做用户级缓存 ——
 *       如果 key 里不含 scope，将来加用户维度时必须先清空全表，否则会串。</li>
 *   <li>{@code indexVersion}：知识库一改，旧 key 自然不再被算出（版本号变了），
 *       连 DEL 都不需要，TTL 到点自己消失。</li>
 * </ul>
 *
 * <p><b>fail-open</b>：Redis 任何异常都返回 {@code empty}，绝不让「缓存不可用」升级成
 * 「对话不可用」。唯一的例外是 {@link RedisShortCircuitException} —— 它代表 Redis 已经
 * 被判定为不可用，继续等只会拖慢请求，必须冒泡到上层快速失败。
 */
@Component
@Slf4j
public class ExactAnswerCache {

    private static final String KEY_PREFIX = "cache:exact:";
    private static final String SCOPE_PUBLIC = "public";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public ExactAnswerCache(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        log.info("L1 精确缓存就绪：前缀 {}（sha256 key，TTL 与 L2 一致）", KEY_PREFIX);
    }

    /**
     * @param normalizedQuery {@link CacheNormalizer#normalize(String)} 的结果
     * @param indexVersion    当前知识库版本
     */
    public Optional<CachedAnswer> get(String normalizedQuery, int indexVersion) {
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return Optional.empty();
        }
        String key = buildKey(normalizedQuery, indexVersion);
        try {
            String raw = redis.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(raw, CachedAnswer.class));
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("[CACHE] L1 读取失败（降级为未命中）: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * @param ttlSeconds 生效 TTL（已含抖动），由 CachePolicy 统一算好传进来 ——
     *                   两层必须用同一个值，否则会出现「L1 过期了 L2 还在」这种分叉
     */
    public void put(String normalizedQuery, int indexVersion, CachedAnswer answer, long ttlSeconds) {
        if (normalizedQuery == null || normalizedQuery.isBlank() || answer == null) {
            return;
        }
        if (ttlSeconds <= 0) {
            // 算出来 0 或负数说明配置有问题，宁可不写也不要写一个「立刻过期」的 key
            log.warn("[CACHE] L1 TTL 非法（{}s），跳过写入：{}", ttlSeconds, abbreviate(normalizedQuery));
            return;
        }
        String key = buildKey(normalizedQuery, indexVersion);
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(answer),
                    ttlSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("[CACHE] L1 写入失败（不影响本轮回答）: {}", e.getMessage());
        }
    }

    /** 管理端强制刷新用：删掉某个 query 在**当前版本**下的精确缓存 */
    public void evict(String normalizedQuery, int indexVersion) {
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return;
        }
        try {
            redis.delete(buildKey(normalizedQuery, indexVersion));
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);
            log.warn("[CACHE] L1 删除失败: {}", e.getMessage());
        }
    }

    /**
     * key = {@code cache:exact:sha256(normalizedQuery|scope|version)}
     *
     * <p>用 {@code |} 作分隔符而不是直接拼接：不加分隔的话
     * （query="ab", version=12）与（query="ab1", version=2）会算出同一个串。
     * 虽然 sha256 之后看不出区别，但**输入**已经撞了。
     */
    String buildKey(String normalizedQuery, int indexVersion) {
        String material = normalizedQuery + "|" + SCOPE_PUBLIC + "|" + indexVersion;
        return KEY_PREFIX + sha256(material);
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须实现的算法，走到这里说明运行环境有问题
            throw new IllegalStateException("JVM 不支持 SHA-256", e);
        }
    }

    private static String abbreviate(String text) {
        return text.length() > 30 ? text.substring(0, 30) + "..." : text;
    }
}
