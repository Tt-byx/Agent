package com.scenic.ai.controller;

import com.scenic.ai.demo.DemoTimes;
import com.scenic.ai.dto.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务端时间（方案 §8.3 #5）。
 *
 * <p>前端用它做两件事，都不是「查个时间这么简单」：
 * <ol>
 *   <li><b>校正倒计时</b>：支付窗口 15 分钟，卡片上要显示「剩余 14:32」。
 *       如果直接拿手机时钟减服务端给的 {@code expireAt}，手机快 8 分钟，
 *       游客会看到一个已经开始倒计时的窗口；手机慢 8 分钟，他会在服务端已经关单之后
 *       还在那儿等一个「还剩 7 分钟」的假倒计时，点支付才被告知「窗口已关闭」。</li>
 *   <li><b>解释「明天」</b>：日期换算全在服务端做（{@code 今天/明天/后天}），
 *       前端不需要知道时区差异。</li>
 * </ol>
 *
 * <p>响应同时给 {@code epochMs}（机器用）与 {@code iso}（人看/日志用）：
 * 只给字符串的话，前端还得自己 {@code new Date()} 一次，又把本机时区混进来了。
 */
@RestController
@RequestMapping("/api")
public class TimeController {

    @GetMapping("/time")
    public Result<Map<String, Object>> serverTime() {
        Instant now = Instant.now();
        ZonedDateTime zoned = now.atZone(DemoTimes.ZONE);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("epochMs", now.toEpochMilli());
        data.put("iso", zoned.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        data.put("zone", DemoTimes.ZONE.getId());
        data.put("offsetSeconds", zoned.getOffset().getTotalSeconds());
        return Result.success(data);
    }
}