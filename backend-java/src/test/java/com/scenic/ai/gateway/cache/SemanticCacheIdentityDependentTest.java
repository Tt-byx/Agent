package com.scenic.ai.gateway.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SemanticCache#looksIdentityDependent(String)} 的边界测试。
 *
 * <p><b>这个测试锁的是一个真实发生过的事故</b>（2026-11-09 端到端验证发现）：
 *
 * <pre>
 * 游客A  我最喜欢什么颜色？
 *        → 模型答「您最喜欢的颜色是蓝色，这个我记着呢」
 *        → 写进全局共享的语义缓存（答案里不含任何 PERSONAL_MARKERS）
 *
 * 游客B（不同身份、不同会话）
 *        我最喜欢什么颜色？
 *        → 向量相似度 1.000，命中
 *        → 拿到「蓝色」  ← 错答 + 隐私泄漏，而且看起来完全合理，用户无法察觉
 * </pre>
 *
 * <p>原防护只检查**答案**里有没有「你的偏好」「你之前」这类固定说法，
 * 而个性化的表达是无穷的，永远补不完。判断依据必须放到 **query 侧**：
 * 问句里有第一人称，答案就必然依赖提问者身份。
 */
class SemanticCacheIdentityDependentTest {

    @Test
    @DisplayName("第一人称问句：跳过缓存")
    void firstPersonIsIdentityDependent() {
        assertTrue(SemanticCache.looksIdentityDependent("我最喜欢什么颜色？"));
        assertTrue(SemanticCache.looksIdentityDependent("我叫什么名字"));
        assertTrue(SemanticCache.looksIdentityDependent("我刚才说的代号是什么"));
        assertTrue(SemanticCache.looksIdentityDependent("咱家孩子六岁，适合去哪"));
        assertTrue(SemanticCache.looksIdentityDependent("俺想知道开放时间"));
        assertTrue(SemanticCache.looksIdentityDependent("本人有学生证能优惠吗"));
    }

    @Test
    @DisplayName("第三方问句：正常缓存")
    void thirdPersonIsCacheable() {
        // 这些都不依赖「是谁在问」，答案对所有人一样
        assertFalse(SemanticCache.looksIdentityDependent("门票多少钱"));
        assertFalse(SemanticCache.looksIdentityDependent("灵山大佛有多高"));
        assertFalse(SemanticCache.looksIdentityDependent("灵山梵宫是哪一年建成的"));
        assertFalse(SemanticCache.looksIdentityDependent("景区开放时间"));
        assertFalse(SemanticCache.looksIdentityDependent("从无锡站怎么去灵山"));
    }

    @Test
    @DisplayName("有意的误判：「我想去灵山」也会跳过 —— 安全性优先")
    void intentionallyOverlyCautious() {
        // 这句其实通用，但含第一人称就跳过。代价是多一次模型调用，
        // 换来的是「绝不会把甲的信息发给乙」。方向必须偏保守。
        assertTrue(SemanticCache.looksIdentityDependent("我想去灵山玩两天，怎么安排"));
    }

    @Test
    @DisplayName("null / 空串 / 空白：不判为依赖身份")
    void handlesEmptyInput() {
        assertFalse(SemanticCache.looksIdentityDependent(null));
        assertFalse(SemanticCache.looksIdentityDependent(""));
        assertFalse(SemanticCache.looksIdentityDependent("   "));
    }
}
