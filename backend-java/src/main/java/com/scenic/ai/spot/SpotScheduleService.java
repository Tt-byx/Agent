package com.scenic.ai.spot;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 景区演出场次的**唯一读取入口**（方案 §3.4 §3.5）。
 *
 * <p><b>为什么要有这个类：</b>改造前场次表有三份 —— 后端 {@code ScenicTools} 里一份常量、
 * 前端 {@code SpotView.vue} 里一份数组、景区公告里一份真值，三者互相矛盾。
 * 矛盾本身还不是最糟的，最糟的是「页面显示 08:00、导游说 10:00」，
 * 观众当场就能看穿。所以把「数据」和「读数据的规则」都收敛到这一处：
 * 数据在 {@code resources/spot-schedule.yml}，规则（平日/周末限定、固定停演日、排序）
 * 在这里。{@code GET /api/spot/shows} 与 {@code ScenicTools.getNextShowTime} 都调它。
 *
 * <p><b>为什么用 {@code @ConfigurationProperties} 而不是自己解析 YAML：</b>
 * 这样 yml 里写错字段名、把 {@code time} 写成 {@code Time}，应用启动就会报错，
 * 而不是等到演示现场「场次表是空的」。配置文件通过 {@code spring.config.import}
 * 引入（见 application.yml），不额外写解析代码。
 *
 * <p><b>为什么返回 record 而不是直接吐 {@link Show}：</b>
 * {@code Show} 是配置形态（存 {@code off-weekdays: [MON]} 这种规则字段），
 * {@code ShowItem} 是接口形态（{@code status} 已算好）。混用会让前端拿到
 * 一个「里面有规则字段但状态还得自己算」的对象 —— 规则就又会分叉。
 */
@Component
@ConfigurationProperties(prefix = "spot")
@Data
@Slf4j
public class SpotScheduleService {

    /** 场次正常开演 */
    public static final String STATUS_ON = "ON";
    /** 停演 / 维护 / 当日不排期 */
    public static final String STATUS_OFF = "OFF";

    /**
     * 旧名到新名的别名。
     *
     * <p>《吉祥颂》2026-01-20 起停演、升级为《吉祥愿》。游客和模型都还会说旧名，
     * 直接回「没有找到」等于把「知识过时」这件事丢给游客自己扛；
     * 认下旧名、答新场次，顺带告诉游客改名，才是真实服务该有的样子。
     */
    private static final Map<String, String> ALIASES = Map.of(
            "吉祥颂", "吉祥愿",
            "灵山吉祥颂", "吉祥愿"
    );

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("H:mm");

    /** 配置数据：场次 */
    private List<Show> shows = new ArrayList<>();

    /** 配置数据：场馆开放时间 */
    private List<Venue> venues = new ArrayList<>();

    @Data
    public static class Show {
        private String id;
        private String name;
        private String time;
        private String note;
        /** 仅平日有（周末无） */
        private boolean weekdayOnly;
        /** 仅周末有（平日无） */
        private boolean weekendOnly;
        /** 固定停演的星期，取值 MON/TUE/...；用于「周一设备检修」这类运营规则 */
        private List<String> offWeekdays = new ArrayList<>();
    }

    @Data
    public static class Venue {
        private String name;
        private String open;
        private String close;
        private String note;
    }

    /** 接口形态的一条场次：时间已归一化、状态已算好 */
    public record ShowItem(String id, String name, String time, String note, String status) {}

    /** 某一天的完整场次视图 */
    public record DaySchedule(LocalDate date, String weekday, boolean weekend, List<ShowItem> shows) {}

    @PostConstruct
    void init() {
        if (shows.isEmpty()) {
            // 不抛异常：场次源空着顶多是「查不到演出」，不该让整个导览服务起不来
            log.warn("[SPOT] 场次数据为空，请检查 resources/spot-schedule.yml 是否被正确 import");
            return;
        }
        // 按时间排序：接口返回的顺序就是页面渲染顺序，让前端不用再排一次
        shows.sort(Comparator.comparing(show -> parseTime(show.getTime())));
        log.info("[SPOT] 场次源就绪：{} 条场次 / {} 个演出 / {} 个场馆",
                shows.size(), names().size(), venues.size());
    }

    // ─────────────────────────── 读：按日期 ───────────────────────────

    /** 某一天的全部场次（含停演的，用 {@code status} 区分，前端可置灰）。 */
    public DaySchedule on(LocalDate date) {
        LocalDate day = date == null ? LocalDate.now() : date;
        List<ShowItem> items = new ArrayList<>();
        for (Show show : shows) {
            items.add(new ShowItem(show.getId(), show.getName(), show.getTime(),
                    show.getNote(), statusOf(show, day.getDayOfWeek())));
        }
        return new DaySchedule(day, weekdayName(day.getDayOfWeek()), isWeekend(day.getDayOfWeek()), items);
    }

    /**
     * 某个演出在某一天的开演时刻，**只取 {@code ON} 的**。
     *
     * <p>{@code getNextShowTime} 用它算「下一场」：把停演场次留在列表里，
     * 就会出现「下一场 14:30」而当天其实周一停演 —— 比不答还糟。
     */
    public List<LocalTime> openTimesOf(String showName, LocalDate date) {
        LocalDate day = date == null ? LocalDate.now() : date;
        String canonical = canonicalName(showName);
        if (canonical == null) {
            return List.of();
        }
        List<LocalTime> times = new ArrayList<>();
        for (Show show : shows) {
            if (!canonical.equals(show.getName())) {
                continue;
            }
            if (STATUS_ON.equals(statusOf(show, day.getDayOfWeek()))) {
                times.add(parseTime(show.getTime()));
            }
        }
        times.sort(Comparator.naturalOrder());
        return times;
    }

    /** 场次源里出现过的演出名，顺序即声明顺序（用作「可查询：A、B」的话术） */
    public List<String> names() {
        Set<String> ordered = new LinkedHashSet<>();
        for (Show show : shows) {
            ordered.add(show.getName());
        }
        return List.copyOf(ordered);
    }

    /**
     * 把游客/模型给的名字归一化到配置里的正式名。
     *
     * <p>三级匹配：完全相等 → 旧名别名 → 包含。返回 {@code null} 表示这个演出不在场次源里
     * （例如「梵宫」是场馆不是演出），调用方应据此回「查不到」，而不是硬塞一个场次。
     */
    public String canonicalName(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        String name = input.strip();
        if (names().contains(name)) {
            return name;
        }
        if (ALIASES.containsKey(name)) {
            return ALIASES.get(name);
        }
        for (Map.Entry<String, String> alias : ALIASES.entrySet()) {
            if (name.contains(alias.getKey())) {
                return alias.getValue();
            }
        }
        for (String known : names()) {
            if (name.contains(known) || known.contains(name)) {
                return known;
            }
        }
        return null;
    }

    /** 场馆信息（接口原样返回，前端头部用） */
    public List<Venue> venues() {
        return List.copyOf(venues);
    }

    // ─────────────────────────── 内部规则 ───────────────────────────

    /**
     * 一条场次在某天是 ON 还是 OFF。
     *
     * <p>三条规则互相独立，任一命中即 OFF：周末限定撞上平日 / 平日限定撞上周末 /
     * 落在固定停演日。判据全部来自配置，**不在这里写死任何演出名** ——
     * 写死会让「新增一场演出」重新变成改代码。
     */
    private String statusOf(Show show, DayOfWeek day) {
        boolean weekend = isWeekend(day);
        if (show.isWeekendOnly() && !weekend) {
            return STATUS_OFF;
        }
        if (show.isWeekdayOnly() && weekend) {
            return STATUS_OFF;
        }
        if (show.getOffWeekdays() != null
                && show.getOffWeekdays().stream().anyMatch(raw -> isSameDay(raw, day))) {
            return STATUS_OFF;
        }
        return STATUS_ON;
    }

    /**
     * 判断配置里的停演日是不是今天。
     *
     * <p>这里**不能直接拿 {@code DayOfWeek.name()} 去比**：yml 里写的是 {@code MON}，
     * 而 {@code name()} 返回 {@code MONDAY} —— 一开始就是这么写的，
     * 结果是「周一停演」这条规则静默失效（页面显示 14:30 有演出，人去了却是空的）。
     * 所以两边都做归一化，并且顺手支持中文写法：这份文件是运营手工改的，
     * 让他记住 ISO 全名不现实。
     */
    private boolean isSameDay(String raw, DayOfWeek day) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String value = raw.strip().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "MON", "MONDAY", "周一", "星期一" -> day == DayOfWeek.MONDAY;
            case "TUE", "TUESDAY", "周二", "星期二" -> day == DayOfWeek.TUESDAY;
            case "WED", "WEDNESDAY", "周三", "星期三" -> day == DayOfWeek.WEDNESDAY;
            case "THU", "THURSDAY", "周四", "星期四" -> day == DayOfWeek.THURSDAY;
            case "FRI", "FRIDAY", "周五", "星期五" -> day == DayOfWeek.FRIDAY;
            case "SAT", "SATURDAY", "周六", "星期六" -> day == DayOfWeek.SATURDAY;
            case "SUN", "SUNDAY", "周日", "星期日", "周天", "星期天" -> day == DayOfWeek.SUNDAY;
            default -> false;
        };
    }

    public static boolean isWeekend(DayOfWeek day) {
        return day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY;
    }

    /** 中文星期。刻意不用 {@code getDisplayName}：那要配 Locale，容器里容易拿到英文 */
    public static String weekdayName(DayOfWeek day) {
        return switch (day) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    private LocalTime parseTime(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("spot-schedule.yml 里有一条场次没写 time");
        }
        return LocalTime.parse(value.strip(), TIME);
    }
}