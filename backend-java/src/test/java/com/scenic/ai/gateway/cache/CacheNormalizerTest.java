package com.scenic.ai.gateway.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link CacheNormalizer} 的边界测试。
 *
 * <p><b>这个类为什么值得单独测</b>：它是 L1 精确缓存的 key 生成器。
 * 归一化多做了，两个不同问题会算出同一个 key，直接返回别人的答案；
 * 归一化少做了，「灵山大佛有多高」和「灵山大佛有多高？」变成两条缓存，命中率腰斩。
 * 两个方向的错误都不会抛异常，只会在线上表现为「命中率不对」或「偶尔答非所问」。
 */
class CacheNormalizerTest {

    private final CacheNormalizer normalizer = new CacheNormalizer();

    @Test
    @DisplayName("全角转半角：数字、字母、标点")
    void fullWidthToHalfWidth() {
        assertEquals("abc 123", normalizer.normalize("ａｂｃ　１２３"));
        assertEquals("门票210元", normalizer.normalize("门票２１０元"));
    }

    @Test
    @DisplayName("连续空白压成一个空格")
    void collapseWhitespace() {
        assertEquals("灵山大佛 多高", normalizer.normalize("  灵山大佛    多高  "));
    }

    @Test
    @DisplayName("句末标点反复剥离")
    void stripTrailingPunctuation() {
        assertEquals("灵山大佛有多高", normalizer.normalize("灵山大佛有多高？"));
        assertEquals("灵山大佛有多高", normalizer.normalize("灵山大佛有多高？？？"));
        assertEquals("门票多少钱", normalizer.normalize("门票多少钱！"));
    }

    @Test
    @DisplayName("句中标点保留（「真的吗？那门票呢」的问号有语义）")
    void keepInnerPunctuation() {
        assertEquals("真的吗?那门票呢", normalizer.normalize("真的吗？那门票呢"));
    }

    @Test
    @DisplayName("ASCII 转小写，中文不动")
    void asciiLowerCase() {
        assertEquals("abc灵山大佛", normalizer.normalize("ABC灵山大佛"));
    }

    @Test
    @DisplayName("同一句话的不同写法归一后完全相同")
    void differentSpellingsConverge() {
        String a = normalizer.normalize("灵山大佛有多高");
        String b = normalizer.normalize(" 灵山大佛有多高？ ");
        String c = normalizer.normalize("灵山大佛有多高！！");
        assertEquals(a, b);
        assertEquals(a, c);
    }

    @Test
    @DisplayName("null / 空串 / 纯标点：返回空串，不抛异常")
    void nullAndBlank() {
        assertEquals("", normalizer.normalize(null));
        assertEquals("", normalizer.normalize(""));
        assertEquals("", normalizer.normalize("   "));
        assertEquals("", normalizer.normalize("？？？"));
    }
}
