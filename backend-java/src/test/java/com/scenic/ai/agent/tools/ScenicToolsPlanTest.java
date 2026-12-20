package com.scenic.ai.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.integration.mock.MockTicketGateway;
import com.scenic.ai.spot.SpotScheduleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两个「模型自己算不对」的工具：票型组合优化与下一场演出。
 *
 * <p><b>为什么值得单独测：</b>
 * <ul>
 *   <li>{@code calculateOptimalTicketPlan} 的输出是**前端按字段渲染的卡片**。
 *       字段名或数值口径一错（比如 baseline 用「人数 × 成人价」还是「分类合计」），
 *       演示时卡片上就会出现「省 ¥0」或者一个算错的总价 —— 观众不会说，但会不信。</li>
 *   <li>{@code getNextShowTime} 改造前硬编码 10:00 / 11:30 / 13:30 / 15:00，
 *       与真实场次（14:45 / 16:45）和前端页面都不一致。这里锁住「它读的是场次源」，
 *       防止哪天有人图省事又把手写时刻塞回来。</li>
 * </ul>
 *
 * <p>不起 Spring 容器：工具本身是纯计算 + 网关询价，手工装配即可。
 * 价格来自 {@code MockTicketGateway}，与生产同一套票价规则。
 */
class ScenicToolsPlanTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 场次数据与 spot-schedule.yml 同构（此处手写，避免测试依赖 YAML 解析细节） */
    private static SpotScheduleService schedule() {
        SpotScheduleService service = new SpotScheduleService();
        List<SpotScheduleService.Show> shows = new ArrayList<>();
        shows.add(show("jlgy-1000", "九龙灌浴", "10:00", false, false));
        shows.add(show("jlgy-1130", "九龙灌浴", "11:30", false, false));
        shows.add(show("jlgy-1445", "九龙灌浴", "14:45", false, false));
        shows.add(show("jlgy-1645", "九龙灌浴", "16:45", false, false));
        shows.add(show("jlgy-1300", "九龙灌浴", "13:00", false, true));
        shows.add(show("jxy-1100", "吉祥愿", "11:00", false, true));
        shows.add(show("jxy-1430", "吉祥愿", "14:30", false, false));
        shows.add(show("jxy-1600", "吉祥愿", "16:00", false, false));
        shows.sort(java.util.Comparator.comparing(SpotScheduleService.Show::getTime));
        service.setShows(shows);
        return service;
    }

    private static SpotScheduleService.Show show(String id, String name, String time,
                                                 boolean weekdayOnly, boolean weekendOnly) {
        SpotScheduleService.Show show = new SpotScheduleService.Show();
        show.setId(id);
        show.setName(name);
        show.setTime(time);
        show.setNote("");
        show.setWeekdayOnly(weekdayOnly);
        show.setWeekendOnly(weekendOnly);
        return show;
    }

    private static ScenicTools tools() {
        return new ScenicTools(schedule(), new MockTicketGateway());
    }

    /** 从工具返回值里拆出 ticket_plan 卡片 */
    private static JsonNode planCard(String raw) {
        String json = ToolCards.cardJsonPart(raw);
        assertNotNull(json, "应带 ticket_plan 卡片");
        try {
            JsonNode card = MAPPER.readTree(json);
            assertEquals("ticket_plan", card.path("type").asText());
            return card.path("data");
        } catch (Exception e) {
            throw new AssertionError("卡片 JSON 解析失败：" + json, e);
        }
    }

    @Test
    @DisplayName("混编同行人：2 成人 + 1 学生 + 1 位 70 岁老人 = ¥525，比全成人省 ¥315")
    void mixedPartyGetsOptimalPlan() {
        String raw = tools().calculateOptimalTicketPlan("2 成人、1 学生、1 位 70 岁老人");
        JsonNode data = planCard(raw);

        assertEquals(525, data.path("total").asInt());
        assertEquals(840, data.path("baselineTotal").asInt(), "基准 = 4 人 × 成人票 210");
        assertEquals(315, data.path("saving").asInt());

        JsonNode lines = data.path("lines");
        assertEquals(3, lines.size());

        JsonNode adult = lines.get(0);
        assertEquals("成人", adult.path("label").asText());
        assertEquals(2, adult.path("count").asInt());
        assertEquals(210, adult.path("unitPrice").asInt());
        assertEquals(420, adult.path("subtotal").asInt());
        assertEquals("成人票 210 元", adult.path("note").asText());

        JsonNode student = lines.get(1);
        assertEquals("学生", student.path("label").asText());
        assertEquals(105, student.path("unitPrice").asInt());
        assertEquals(105, student.path("subtotal").asInt());

        JsonNode senior = lines.get(2);
        assertEquals("70 岁以上老人", senior.path("label").asText());
        assertEquals(0, senior.path("unitPrice").asInt(), "70 岁以上免票");

        // 两条固定的免票提醒必须在：模型可能不转述，卡片要自己说清
        assertTrue(data.path("notes").toString().contains("70 岁以上老人凭身份证免票"));
        assertTrue(data.path("notes").toString().contains("身高 1.4 米以下儿童免票"));
    }

    @Test
    @DisplayName("全是成人：合计 = 基准，省 0 元（不要出现负数或假的优惠）")
    void allAdultsSavesNothing() {
        JsonNode data = planCard(tools().calculateOptimalTicketPlan("3 成人"));

        assertEquals(630, data.path("total").asInt());
        assertEquals(630, data.path("baselineTotal").asInt());
        assertEquals(0, data.path("saving").asInt());
        assertEquals(1, data.path("lines").size());
    }

    @Test
    @DisplayName("免票人群：2 成人 + 2 儿童 = ¥420，基准按 4 张成人票算")
    void freeTicketCategoriesReduceTotal() {
        JsonNode data = planCard(tools().calculateOptimalTicketPlan("2 成人、2 个儿童"));

        assertEquals(420, data.path("total").asInt());
        assertEquals(840, data.path("baselineTotal").asInt());
        assertEquals(420, data.path("saving").asInt());
        assertEquals(0, data.path("lines").get(1).path("unitPrice").asInt());
    }

    @Test
    @DisplayName("中文数量词也能解析：两个大人 + 一个学生")
    void parsesChineseNumerals() {
        JsonNode data = planCard(tools().calculateOptimalTicketPlan("两个大人、一个学生"));

        assertEquals(2, data.path("lines").get(0).path("count").asInt());
        assertEquals(105 + 420, data.path("total").asInt());
    }

    @Test
    @DisplayName("只听清人数、没听清构成：返回一句让模型重问的话，而不是猜一个票种")
    void unparsableCompositionAsksAgain() {
        String raw = tools().calculateOptimalTicketPlan("五个人");

        assertTrue(raw.contains("能再说一下"), raw);
        assertEquals(null, ToolCards.cardJsonPart(raw), "没算出来就不该给卡片");
    }

    @Test
    @DisplayName("超过 20 人：明确拒绝而不是算一张 100 人的卡片")
    void tooManyPeopleIsRejected() {
        String raw = tools().calculateOptimalTicketPlan("25 成人");

        assertTrue(raw.contains("最多"), raw);
        assertEquals(null, ToolCards.cardJsonPart(raw));
    }

    @Test
    @DisplayName("下一场演出读场次源：不再出现旧硬编码的 13:30 / 15:00")
    void nextShowTimeReadsScheduleSource() {
        String raw = tools().getNextShowTime("九龙灌浴");

        assertTrue(raw.contains("九龙灌浴"), raw);
        assertTrue(raw.contains("10:00") || raw.contains("都已经结束了")
                || raw.contains("今天没有场次"), raw);
        assertFalse(raw.contains("13:30"), "13:30 是改造前硬编码的错误场次：" + raw);
        assertFalse(raw.contains("15:00"), "15:00 同上：" + raw);
    }

    @Test
    @DisplayName("旧名《吉祥颂》：认出别名、答《吉祥愿》，并说明已停演")
    void oldShowNameIsAliased() {
        String raw = tools().getNextShowTime("吉祥颂");

        assertTrue(raw.contains("吉祥愿"), raw);
        assertTrue(raw.contains("停演"), "必须告诉游客旧节目已停演：" + raw);
    }

    @Test
    @DisplayName("场馆名不是演出：明确查不到，不能硬塞一个场次")
    void venueIsNotAShow() {
        String raw = tools().getNextShowTime("梵宫");

        assertTrue(raw.contains("没有找到"), raw);
        assertTrue(raw.contains("九龙灌浴") && raw.contains("吉祥愿"), "要给出可查询的清单：" + raw);
    }
}