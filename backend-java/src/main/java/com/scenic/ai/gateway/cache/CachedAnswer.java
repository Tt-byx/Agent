package com.scenic.ai.gateway.cache;

/**
 * 缓存里的「一条问答」（2026-11-10）。
 *
 * <p>L1（Redis）与 L2（pgvector）存的是同一个结构，只是载体不同：
 * L1 存 JSON，L2 存 text + metadata。上层 {@code AnswerCacheFacade} 拿到它之后
 * 要做三件事 —— 实体校验（需要 {@code query}）、年龄统计（需要 {@code cachedAt}）、
 * 记录命中档位（需要 {@code ttlClass}）—— 所以这三个字段必须一起返回，
 * 不能只返回 {@code answer} 字符串。
 *
 * <p><b>为什么 {@code query} 存原始问题而不是归一化后的</b>：
 * 实体校验只看词，归一化与否结果一样；但日志和排查接口里要给人看，
 * 原始问题（含标点）比归一化结果好读。归一化只用于算 key。
 *
 * <p><b>2026-11-10 补 {@code score}</b>：原先 L2 命中时日志固定打 {@code score=0.000}，
 * 因为相似度在 {@code SemanticCache} 内部算完就丢了。后果是分不清
 * 「0.951 勉强过线」和「0.999 几乎一样」—— 调阈值时没有任何依据，
 * 也无法统计命中质量的分布。L1 的精确命中固定记 1.0。
 */
public record CachedAnswer(String answer, String query, String ttlClass, long cachedAt, double score) {

    /** 兼容历史条目：没有 ttlClass / cachedAt 时按 FACT、按「刚写入」处理 */
    public static CachedAnswer of(String answer, String query) {
        return new CachedAnswer(answer, query, CachePolicy.TtlClass.FACT.name(),
                System.currentTimeMillis(), 1.0);
    }

    /** L1 精确命中：字节级相同，相似度就是 1 */
    public static CachedAnswer exact(String answer, String query, String ttlClass, long cachedAt) {
        return new CachedAnswer(answer, query, ttlClass, cachedAt, 1.0);
    }
}
