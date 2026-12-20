package com.scenic.ai.demo;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 演示环境的**时间口径**（唯一一份）。
 *
 * <p><b>为什么需要它：</b>订单、支付窗口、预览单里的时间都是
 * {@code yyyy-MM-dd HH:mm:ss} 这种「无时区的墙上时间」，前端拿到后要靠
 * {@code new Date(str.replace(' ', 'T'))} 自己解释 —— 而手机时钟本身可能是错的
 * （模拟器、旅行中没联网校时、用户手动改过时间）。时钟一歪，两个后果立刻出现：
 * <ol>
 *   <li>「剩余 14:59」的倒计时一开始就是错的，甚至直接显示已过期；</li>
 *   <li>本地时间快了几分钟时，游客点「去支付」会被服务端判成「窗口已关闭」，
 *       而他屏幕上明明还在倒计时。</li>
 * </ol>
 *
 * <p>所以后端统一把关键时间**同时**给出两份：给人看的墙上时间字符串
 * （{@code expireAt}）和给机器算的绝对时刻（{@code expireAtMs}，epoch 毫秒）。
 * 前端倒计时只用后者，再配 {@code GET /api/time} 下发服务端当前时间做一次偏差校正，
 * 于是「手机时钟不准」不再影响倒计时与支付判断。
 */
public final class DemoTimes {

    /** 与 {@code spring.jackson.time-zone} 一致：景区在无锡，全链路按东八区解释 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private DemoTimes() {
    }

    /** 墙上时间字符串 → epoch 毫秒；空值或格式不对返回 {@code null}（前端退化为自己解析） */
    public static Long epochMs(String wallClock) {
        if (wallClock == null || wallClock.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(wallClock, TS).atZone(ZONE).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }

    public static long nowMs() {
        return Instant.now().toEpochMilli();
    }
}