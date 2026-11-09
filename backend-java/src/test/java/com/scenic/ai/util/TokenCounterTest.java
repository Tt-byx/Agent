package com.scenic.ai.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TokenCounter} 的边界测试。
 *
 * <p>这里**不**断言精确的 token 数 —— cl100k_base 不是 DeepSeek 的真实分词器，
 * 写死「这句话是 9 个 token」会让测试在升级词表后莫名其妙地红。
 * 断言的是一致性：空值安全、单调增长、中文与字数的量级关系。
 */
class TokenCounterTest {

    private final TokenCounter counter = new TokenCounter();

    @Test
    @DisplayName("null 与空串返回 0，不抛异常")
    void handlesEmptyInput() {
        assertEquals(0, counter.count(null));
        assertEquals(0, counter.count(""));
    }

    @Test
    @DisplayName("中文：token 数与字数同量级（1 token ≈ 1~3 字）")
    void chineseIsInSameOrderOfMagnitude() {
        String text = "灵山大佛通高八十八米，用铜七百二十五吨，由青铜铸造而成";
        int tokens = counter.count(text);

        assertTrue(tokens > 0, "非空文本必须算出正数");
        // 上限放宽到 2 倍字数：中文被切碎时会略多于字数，但不该出现数量级偏差
        assertTrue(tokens <= text.length() * 2,
                "中文 token 数不该超过字数的 2 倍，实际 " + tokens + " / " + text.length());
        assertTrue(tokens >= text.length() / 3,
                "中文 token 数不该低于字数的 1/3，实际 " + tokens + " / " + text.length());
    }

    @Test
    @DisplayName("英文：按子词切分，单词数级别")
    void englishCountsSubwords() {
        int tokens = counter.count("hello world");
        // "hello" + " world" 在 cl100k 里通常 2~3 个 token
        assertTrue(tokens >= 2 && tokens <= 4, "实际 " + tokens);
    }

    @Test
    @DisplayName("单调性：更长的文本不会算出更少的 token")
    void isMonotonic() {
        String shortText = "灵山大佛";
        String longText = "灵山大佛通高八十八米，用铜七百二十五吨";

        assertTrue(counter.count(longText) > counter.count(shortText));
    }

    @Test
    @DisplayName("字符数相同但内容不同，token 数可以不同（这正是换掉字符预算的原因）")
    void sameLengthCanDiffer() {
        String chinese = "灵山大佛有多高呀";      // 8 个汉字
        String ascii = "aaaaaaaa";                // 8 个 ASCII 字符

        int cn = counter.count(chinese);
        int en = counter.count(ascii);

        // 中文几乎必然比重复的单字符 ASCII 占更多 token；
        // 原来的 length() 预算把两者当成一样大，这就是「按字符算不准」的直接证据。
        assertTrue(cn > en, "中文 " + cn + " 应当多于同长度的 ASCII " + en);
    }

    @Test
    @DisplayName("truncate：未超限时原样返回")
    void truncateKeepsShortText() {
        String text = "灵山大佛通高88米";
        assertEquals(text, counter.truncate(text, 100));
    }

    @Test
    @DisplayName("truncate：超限时截断，且结果 token 数不超过上限")
    void truncateRespectsLimit() {
        String text = "灵山大佛通高八十八米，用铜七百二十五吨，".repeat(20);
        int before = counter.count(text);
        String cut = counter.truncate(text, 20);
        int after = counter.count(cut);

        assertTrue(after <= 20, "截断后应当 ≤ 20 token，实际 " + after);
        assertTrue(after < before, "长文本必须真的被截短");
        // 截断要落在字符边界上，不能出现乱码（decode 按 token 还原，天然安全）
        assertTrue(cut.startsWith("灵山大佛"), "开头内容应当保留");
    }

    @Test
    @DisplayName("truncate：maxTokens ≤ 0 或 null 返回空串")
    void truncateEdgeCases() {
        assertEquals("", counter.truncate(null, 10));
        assertEquals("", counter.truncate("灵山大佛", 0));
        assertEquals("", counter.truncate("灵山大佛", -5));
    }
}
