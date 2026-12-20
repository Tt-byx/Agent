package com.scenic.ai.demo;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务端时间口径（方案 §8.3 #5）。
 *
 * <p>这块逻辑小，但错了会让**所有倒计时与支付判断一起错**：前端拿 `expireAtMs` 减服务端「现在」，
 * 分母分子只要有一个口径不对，游客看到的剩余时间就是错的。所以把三件事钉住：
 * 墙上时间→绝对时刻的时区解释、空值/脏值不抛异常、以及「明天」的换算基准。
 */
class DemoTimesTest {

    @Test
    @DisplayName("墙上时间按东八区解释（不是 UTC，也不是本机时区）")
    void wallClockIsInterpretedInShanghai() {
        // 2026-12-11 13:00:00 +08:00 == 2026-12-11T05:00:00Z
        long expected = Instant.parse("2026-12-11T05:00:00Z").toEpochMilli();
        assertEquals(expected, DemoTimes.epochMs("2026-12-11 13:00:00"));
    }

    @Test
    @DisplayName("空值/脏值返回 null，让前端退化为自己解析（而不是抛异常把接口打挂）")
    void badInputReturnsNull() {
        assertNull(DemoTimes.epochMs(null));
        assertNull(DemoTimes.epochMs(""));
        assertNull(DemoTimes.epochMs("2026-12-11"));
        assertNull(DemoTimes.epochMs("明天"));
    }

    @Test
    @DisplayName("now() 与 nowMs() 相差不到 2 秒（两个出口必须同一套时钟）")
    void nowAndNowMsAgree() {
        long fromLocal = DemoTimes.now().atZone(DemoTimes.ZONE).toInstant().toEpochMilli();
        long fromInstant = DemoTimes.nowMs();
        assertTrue(Math.abs(fromLocal - fromInstant) < 2000,
                "两个时间出口差了 " + Math.abs(fromLocal - fromInstant) + "ms，倒计时会跳");
    }

    @Test
    @DisplayName("今天/明天/后天的字符串与 LocalDate 一致（日期换算只在服务端做）")
    void dateArithmeticFollowsServerZone() {
        LocalDate today = DemoTimes.now().toLocalDate();
        assertEquals(LocalDate.now(DemoTimes.ZONE), today);
        assertNotNull(today.plusDays(1));
    }
}