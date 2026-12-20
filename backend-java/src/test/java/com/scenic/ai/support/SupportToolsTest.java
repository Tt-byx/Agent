package com.scenic.ai.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.agent.tools.SupportTools;
import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.demo.DemoIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 投诉与失物（方案 §6.4）。
 *
 * <p>这两类求助的验收标准和「订票」不一样：重点不是办成，而是**游客拿到一个能追问的凭据**。
 * 所以这里断言的是：单号前缀对、承诺时限分开（投诉 24h / 失物 2h）、卡片字段能支撑下一步。
 */
class SupportToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static SupportTools tools() {
        return new SupportTools(new SupportService(new DemoIdGenerator()));
    }

    private static JsonNode card(String raw) {
        try {
            return MAPPER.readTree(ToolCards.cardJsonPart(raw));
        } catch (Exception e) {
            throw new AssertionError("卡片 JSON 解析失败：" + raw, e);
        }
    }

    @Test
    @DisplayName("投诉：拿到 TS 单号 + 24 小时承诺，卡片带三步处理流程")
    void complaintReturnsTicketId() {
        String raw = tools().submitComplaint("user:1", "梵宫素斋馆排队一小时", "今天 12:10 取号后等了 60 分钟",
                "13800000000");
        JsonNode data = card(raw).path("data");

        assertTrue(data.path("ticketId").asText().startsWith("TS"), "投诉单号应以 TS 开头");
        assertEquals("COMPLAINT", data.path("type").asText());
        assertEquals("投诉受理", data.path("typeLabel").asText());
        assertEquals("已受理", data.path("statusLabel").asText());
        assertEquals(3, data.path("steps").size());
        assertTrue(data.path("title").asText().contains("素斋馆"));
        assertTrue(data.path("dueAtMs").asLong() > 0, "截止时刻要给绝对毫秒（前端倒计时用）");
        assertTrue(raw.contains("24 小时") || data.path("dueAt").asText().contains("-"),
                "要说清承诺回复时间");
    }

    @Test
    @DisplayName("失物：拿到 LF 单号 + 2 小时承诺（失物比投诉更急，时限不能一样）")
    void lostItemReturnsCaseId() {
        String raw = tools().reportLostItem("user:1", "黑色双肩包", "梵宫二层出口",
                "左侧口袋有个蓝色挂件", "");
        JsonNode data = card(raw).path("data");

        assertTrue(data.path("ticketId").asText().startsWith("LF"), "失物单号应以 LF 开头");
        assertEquals("LOST", data.path("type").asText());
        assertEquals("失物登记", data.path("typeLabel").asText());
        assertTrue(raw.contains("下一步"), "要说清下一步怎么做");
        assertTrue(raw.contains("梵宫二层出口"), "丢失地点要回显，游客才能核对");
    }

    @Test
    @DisplayName("两个时限确实不同：投诉 24 小时、失物 2 小时")
    void dueAtDiffersByType() {
        SupportService service = new SupportService(new DemoIdGenerator());
        java.time.LocalDateTime complaintDue = java.time.LocalDateTime.parse(
                service.submit(SupportService.TYPE_COMPLAINT, "user:1", "排队久", "", "", "").dueAt(),
                com.scenic.ai.demo.DemoTimes.TS);
        java.time.LocalDateTime lostDue = java.time.LocalDateTime.parse(
                service.submit(SupportService.TYPE_LOST, "user:1", "行李", "", "", "").dueAt(),
                com.scenic.ai.demo.DemoTimes.TS);
        long complaintHours = java.time.Duration.between(
                com.scenic.ai.demo.DemoTimes.now(), complaintDue).toHours();
        long lostHours = java.time.Duration.between(
                com.scenic.ai.demo.DemoTimes.now(), lostDue).toHours();
        // 用「小时数取整」比较会有毫秒误差（提交与断言之间过了几毫秒），
        // 这里按区间断言：投诉约 24 小时、失物约 2 小时，两者的量级必须差一个数量级。
        assertTrue(complaintHours >= 23 && complaintHours <= 24, "投诉承诺应为 24 小时，实际 " + complaintHours);
        assertTrue(lostHours >= 1 && lostHours <= 2, "失物承诺应为 2 小时，实际 " + lostHours);
        assertTrue(lostDue.isBefore(complaintDue), "失物必须比投诉更快承诺");
    }

    @Test
    @DisplayName("查进度：自己交过的单都在，别人的看不到")
    void listIsIsolated() {
        SupportTools tools = tools();
        tools.submitComplaint("user:1", "设施损坏", "五印坛城台阶护栏松动", "");
        tools.reportLostItem("user:1", "水杯", "游客中心", "白色保温杯", "");

        String mine = tools.listMySupportRequests("user:1");
        assertTrue(mine.contains("投诉受理"));
        assertTrue(mine.contains("失物登记"));
        assertTrue(mine.contains("TS"));
        assertTrue(mine.contains("LF"));

        assertTrue(tools.listMySupportRequests("user:2").contains("还没有"));
    }

    @Test
    @DisplayName("空标题有兜底：模型没传 title 时也要生成一张像样的单子")
    void emptyTitleFallsBack() {
        SupportService service = new SupportService(new DemoIdGenerator());
        SupportService.Ticket ticket = service.submit(SupportService.TYPE_COMPLAINT, "user:1",
                "  ", "详情", "", "");
        assertEquals("投诉受理", ticket.title());
        List<SupportService.Ticket> list = service.list("user:1");
        assertEquals(1, list.size());
    }
}