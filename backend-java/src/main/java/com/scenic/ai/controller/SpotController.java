package com.scenic.ai.controller;

import com.scenic.ai.dto.Result;
import com.scenic.ai.exception.ApiException;
import com.scenic.ai.spot.SpotScheduleService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 景区场次接口（方案 §3.4 §3.5）· 前端景区 Tab 的唯一数据来源。
 *
 * <p><b>为什么需要这个接口</b>：改造前「今天/明天」切换是假的 —— {@code SpotView.vue}
 * 里 {@code computed(() => SHOWS)} 根本没把 {@code day} 算进去，点「明天」只有底部说明文字变了，
 * 列表一模一样。现场点两下就会被戳穿。真接一份按日期算的数据源，这个交互才成立。
 *
 * <p><b>为什么身份都不用</b>：场次是公开信息，不区分游客与登录用户，
 * 因此这条接口在 {@code SecurityConfig} 里放行，不需要 {@code IdentityResolver}。
 *
 * <p>时间戳统一取服务端（方案 §8.3 #5）：前端用本机时钟做「距下一场还有多久」的差值，
 * 手机时间不准就会算出负数的倒计时 —— 所以把服务端的当前时间一起下发，让前端校准。
 */
@RestController
@RequestMapping("/api/spot")
@Slf4j
public class SpotController {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final SpotScheduleService schedule;

    public SpotController(SpotScheduleService schedule) {
        this.schedule = schedule;
    }

    /**
     * 某日的场次表。
     *
     * @param date {@code yyyy-MM-dd}，缺省为今天。也接受「今天」「明天」——
     *             前端切换按钮直接传词比在客户端算日期更稳（客户端时区/时钟可能不准）
     */
    @GetMapping("/shows")
    public Result<Map<String, Object>> shows(
            @RequestParam(value = "date", required = false) String date) {

        LocalDate day = parseDate(date);
        SpotScheduleService.DaySchedule view = schedule.on(day);

        List<Map<String, Object>> shows = view.shows().stream()
                .map(item -> {
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("id", item.id());
                    one.put("name", item.name());
                    one.put("time", item.time());
                    one.put("note", item.note());
                    one.put("status", item.status());
                    return one;
                })
                .toList();

        List<Map<String, Object>> venues = schedule.venues().stream()
                .map(venue -> {
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("name", venue.getName());
                    one.put("open", venue.getOpen());
                    one.put("close", venue.getClose());
                    one.put("note", venue.getNote());
                    return one;
                })
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", view.date().toString());
        data.put("weekday", view.weekday());
        data.put("isWeekend", view.weekend());
        data.put("shows", shows);
        data.put("venues", venues);
        // 服务端当前时间：前端据此算「距下一场还有多久」，避免本机时钟漂移
        data.put("updatedAt", LocalDateTime.now().format(TS));
        data.put("source", "spot-schedule.yml");
        log.info("[SPOT] 场次查询 {}（{}）-> {} 条", view.date(), view.weekday(), shows.size());
        return Result.success(data);
    }

    /** 缺省=今天；同时接受「今天」「明天」，让前端不必在客户端算日期 */
    private LocalDate parseDate(String date) {
        if (date == null || date.isBlank() || date.contains("今天")) {
            return LocalDate.now();
        }
        if (date.contains("明天")) {
            return LocalDate.now().plusDays(1);
        }
        if (date.contains("后天")) {
            return LocalDate.now().plusDays(2);
        }
        try {
            return LocalDate.parse(date.strip());
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest("日期格式不对：「" + date + "」，请用 yyyy-MM-dd，例如 "
                    + LocalDate.now() + "。");
        }
    }
}