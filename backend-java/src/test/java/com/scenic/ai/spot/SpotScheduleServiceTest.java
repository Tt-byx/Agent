package com.scenic.ai.spot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场次源（{@code spot-schedule.yml} → {@link SpotScheduleService}）的规则测试。
 *
 * <p><b>这个测试锁的是什么：</b>改造前场次表有三份互相矛盾（后端常量、前端数组、现场公告），
 * 而且「今天/明天」切换是假的 —— 切了日期但列表不变。这里锁住的是：
 * <ul>
 *   <li>平日/周末的差异**真的按日期算出来**（周末加场、周末限定）；</li>
 *   <li>《吉祥愿》周一停演这类运营规则来自配置，而不是散在代码里的 if；</li>
 *   <li>旧名《吉祥颂》能被识别并归一到《吉祥愿》—— 否则模型会对着旧名答「查不到」。</li>
 * </ul>
 *
 * <p>测试直接手工装配配置对象（不起 Spring 容器）：配置绑定本身由
 * {@code ScenicAiApplicationTests} 的上下文加载覆盖（bound 不上会启动失败），
 * 这里只验证规则计算，跑得快也不会因为环境变化假绿。
 */
class SpotScheduleServiceTest {
    @Test
    void dayPlanRespectsTimesAndDoesNotReserve() {
        var dining = new com.scenic.ai.integration.mock.MockDiningGateway();
        var planner = new com.scenic.ai.agent.tools.TripPlanner(schedule(), dining);
        var day = java.time.LocalDate.now().plusDays(7).with(java.time.DayOfWeek.TUESDAY);
        var before = dining.listSlots("R001", day);
        var request = new com.scenic.ai.agent.tools.TripPlanner.Request(day.toString(), "09:00","16:00",
                List.of("九龙灌浴@10:00","吉祥愿","灵山梵宫"),4,true,true,true);
        var plan = planner.solve(request);
        assertEquals(4, plan.visits().size());
        assertTrue(plan.exit().compareTo("16:00")<=0);
        assertEquals(before,dining.listSlots("R001",day));
        int cursor=540;
        for(var stop:plan.visits()){
            int start=java.time.LocalTime.parse(stop.start()).toSecondOfDay()/60;
            int buffer=stop.name().contains("灌浴") || stop.name().equals("吉祥愿") ? 10 : 0;
            assertTrue(start>=cursor+stop.walk()+buffer);
            cursor=java.time.LocalTime.parse(stop.end()).toSecondOfDay()/60;
        }
        var changed=planner.solve(new com.scenic.ai.agent.tools.TripPlanner.Request(day.toString(),"10:00","16:00",
                request.stops(),4,true,true,true));
        assertTrue(changed.warnings().stream().anyMatch(w->w.contains("九龙灌浴")));
        assertTrue(changed.visits().stream().noneMatch(v->v.name().contains("九龙灌浴")));
    }

    @Test
    void noInventedPerformanceOrImpossibleExit() {
        var planner = new com.scenic.ai.agent.tools.TripPlanner(schedule(),new com.scenic.ai.integration.mock.MockDiningGateway());
        var day=java.time.LocalDate.now().plusDays(7).with(java.time.DayOfWeek.MONDAY);
        var plan=planner.solve(new com.scenic.ai.agent.tools.TripPlanner.Request(day.toString(),"09:00","09:25",
                List.of("灵山大佛","吉祥愿"),1,false,false,false));
        assertTrue(plan.visits().isEmpty());
        assertEquals(2,plan.warnings().size());
        var card=planner.planDay(day.toString(),"09:00","16:00","九龙灌浴,五印坛城",2,false,false,false);
        assertTrue(card.contains("trip_plan"));
    }

    /** 与 resources/spot-schedule.yml 同构的最小数据：两场九龙灌浴 + 吉祥愿的三条规则 */
    private static SpotScheduleService schedule() {
        SpotScheduleService service = new SpotScheduleService();
        List<SpotScheduleService.Show> shows = new ArrayList<>();
        shows.add(show("jlgy-1000", "九龙灌浴", "10:00", false, false, null));
        shows.add(show("jlgy-1130", "九龙灌浴", "11:30", false, false, null));
        shows.add(show("jlgy-1445", "九龙灌浴", "14:45", false, false, null));
        shows.add(show("jlgy-1645", "九龙灌浴", "16:45", false, false, null));
        shows.add(show("jlgy-1300", "九龙灌浴", "13:00", false, true, null));
        shows.add(show("jxy-1100", "吉祥愿", "11:00", false, true, null));
        shows.add(show("jxy-1430", "吉祥愿", "14:30", false, false, List.of("MON")));
        shows.add(show("jxy-1600", "吉祥愿", "16:00", false, false, List.of("MON")));
        shows.sort(java.util.Comparator.comparing(SpotScheduleService.Show::getTime));
        service.setShows(shows);
        return service;
    }

    private static SpotScheduleService.Show show(String id, String name, String time,
                                                 boolean weekdayOnly, boolean weekendOnly,
                                                 List<String> offWeekdays) {
        SpotScheduleService.Show show = new SpotScheduleService.Show();
        show.setId(id);
        show.setName(name);
        show.setTime(time);
        show.setNote("");
        show.setWeekdayOnly(weekdayOnly);
        show.setWeekendOnly(weekendOnly);
        show.setOffWeekdays(offWeekdays == null ? List.of() : offWeekdays);
        return show;
    }

    /** 2026-12-10 是周四（平日） */
    private static final LocalDate THURSDAY = LocalDate.of(2026, 12, 10);
    /** 2026-12-12 是周六 */
    private static final LocalDate SATURDAY = LocalDate.of(2026, 12, 12);
    /** 2026-12-07 是周一（《吉祥愿》圣坛检修日） */
    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);

    @Test
    @DisplayName("平日：九龙灌浴 4 场在演，周末加场的 13:00 与 11:00 标记为 OFF")
    void weekdaySkipsWeekendOnlyShows() {
        SpotScheduleService.DaySchedule day = schedule().on(THURSDAY);

        assertEquals("周四", day.weekday());
        assertFalse(day.weekend());
        // on() 返回**全部**条目，用 status 区分是否开演 —— 前端才能把停演场次置灰而不是凭空消失
        assertEquals(8, day.shows().size());

        List<String> onTimes = day.shows().stream()
                .filter(item -> SpotScheduleService.STATUS_ON.equals(item.status()))
                .map(SpotScheduleService.ShowItem::time)
                .toList();
        assertEquals(List.of("10:00", "11:30", "14:30", "14:45", "16:00", "16:45"), onTimes);

        List<String> offTimes = day.shows().stream()
                .filter(item -> SpotScheduleService.STATUS_OFF.equals(item.status()))
                .map(SpotScheduleService.ShowItem::time)
                .toList();
        assertEquals(List.of("11:00", "13:00"), offTimes, "11:00 与 13:00 都是周末加场");
    }

    @Test
    @DisplayName("周末：九龙灌浴多一场 13:00，吉祥愿多一场 11:00")
    void weekendAddsExtraShows() {
        SpotScheduleService.DaySchedule day = schedule().on(SATURDAY);

        assertEquals("周六", day.weekday());
        assertTrue(day.weekend());
        List<String> onTimes = day.shows().stream()
                .filter(item -> SpotScheduleService.STATUS_ON.equals(item.status()))
                .map(SpotScheduleService.ShowItem::time)
                .toList();
        assertEquals(List.of("10:00", "11:00", "11:30", "13:00", "14:30", "14:45", "16:00", "16:45"),
                onTimes);
    }

    @Test
    @DisplayName("周一：《吉祥愿》全部 OFF（圣坛设备检修），而不是从列表里消失")
    void mondayMarksJiXiangYuanOff() {
        SpotScheduleService.DaySchedule day = schedule().on(MONDAY);

        List<SpotScheduleService.ShowItem> jiXiangYuan = day.shows().stream()
                .filter(item -> "吉祥愿".equals(item.name()))
                .toList();
        assertEquals(3, jiXiangYuan.size(), "停演也要返回条目，前端才能显示「周一停演」");
        assertTrue(jiXiangYuan.stream().allMatch(item ->
                SpotScheduleService.STATUS_OFF.equals(item.status())));
    }

    @Test
    @DisplayName("下一场只从 ON 的场次里算：周一不会推给游客一个停演场次")
    void openTimesOfSkipsOffShows() {
        SpotScheduleService service = schedule();

        assertEquals(List.of(LocalTime.of(14, 30), LocalTime.of(16, 0)),
                service.openTimesOf("吉祥愿", THURSDAY));
        assertTrue(service.openTimesOf("吉祥愿", MONDAY).isEmpty(), "周一停演，不能据此算「下一场」");
        assertEquals(5, service.openTimesOf("九龙灌浴", SATURDAY).size());
    }

    @Test
    @DisplayName("旧名归一到新名：吉祥颂 → 吉祥愿；场馆名不归一到任何演出")
    void canonicalNameHandlesAlias() {
        SpotScheduleService service = schedule();

        assertEquals("吉祥愿", service.canonicalName("吉祥颂"));
        assertEquals("吉祥愿", service.canonicalName("灵山吉祥颂"));
        assertEquals("吉祥愿", service.canonicalName("吉祥愿"));
        assertEquals("九龙灌浴", service.canonicalName("九龙"));
        assertNull(service.canonicalName("梵宫"), "梵宫是场馆不是演出，不能硬塞一个场次给它");
        assertNull(service.canonicalName("灯光秀"));
    }

    @Test
    @DisplayName("演出名清单按声明顺序给出，用于「目前可查询：…」话术")
    void namesKeepDeclarationOrder() {
        assertEquals(List.of("九龙灌浴", "吉祥愿"), schedule().names());
    }
}