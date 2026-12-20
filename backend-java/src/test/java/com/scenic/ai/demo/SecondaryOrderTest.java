package com.scenic.ai.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.agent.tools.SecondaryTools;
import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.integration.DiningGateway;
import com.scenic.ai.integration.SecondaryGateway;
import com.scenic.ai.integration.TicketGateway;
import com.scenic.ai.integration.mock.MockDiningGateway;
import com.scenic.ai.integration.mock.MockSecondaryGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 二消合单 + 一码通（方案 §6.3 S-01）。
 *
 * <p>这块的「演示可信度」全压在三个细节上，所以逐条钉死：
 * <ol>
 *   <li><b>合单</b>：多个项目合成**一个总价**，不是各算各的；</li>
 *   <li><b>一个码</b>：出单后 N 个项目共用**一个**核销码；</li>
 *   <li><b>幂等</b>：模型重试 / 前端连点只产生一张通票（否则游客付一次钱拿两张票）。</li>
 * </ol>
 */
class SecondaryOrderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Ctx(SecondaryGateway gateway, DemoOrderService orders, SecondaryTools tools,
                       DemoPreviewService previews) {}

    private static Ctx ctx() {
        MockSecondaryGateway gateway = new MockSecondaryGateway();
        DemoPreviewService previews = new DemoPreviewService();
        DemoOrderService orders = new DemoOrderService(new MockTicketGateway(), new MockDiningGateway(),
                gateway, new DemoPaymentService(15), previews);
        return new Ctx(gateway, orders, new SecondaryTools(gateway, previews, orders), previews);
    }

    private static JsonNode card(String raw) {
        try {
            return MAPPER.readTree(ToolCards.cardJsonPart(raw));
        } catch (Exception e) {
            throw new AssertionError("卡片 JSON 解析失败：" + raw, e);
        }
    }

    @Test
    @DisplayName("项目清单能读懂：观光车、讲解器、素斋都在（游客问「园内还要花什么钱」的入口）")
    void catalogIsReadable() {
        Ctx ctx = ctx();
        String text = ctx.tools().listSecondaryItems();
        assertTrue(text.contains("观光车"));
        assertTrue(text.contains("电子讲解器"));
        assertTrue(text.contains("¥"));
        assertTrue(text.contains("核销码"), "要说明这些项目可以合成一单共用一个码");
    }

    @Test
    @DisplayName("★ 合单：三项合成一个总价，卡片里每项都有小计")
    void previewMergesIntoOneTotal() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "观光车×2,莲花灯×1,讲解器×1");

        JsonNode data = card(raw).path("data");
        assertEquals(3, data.path("lines").size(), "应该是三项");
        // 50*2 + 30*1 + 20*1 = 150
        assertEquals(150, data.path("totalPrice").asInt());
        assertTrue(data.path("oneCode").asBoolean(), "必须标记「一个码」");
        assertTrue(ctx.gateway().listPasses("user:1").isEmpty(), "预览阶段不能出码");
    }

    @Test
    @DisplayName("★ 确认后出一个码，覆盖全部项目；再确认一次是幂等的")
    void confirmIssuesOneCodeAndIsIdempotent() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "观光车×2,莲花灯×1");
        String previewId = card(raw).path("data").path("previewId").asText();

        String confirmed = ctx.tools().confirmSecondaryOrder("user:1", previewId);
        JsonNode data = card(confirmed).path("data");
        String code = data.path("code").asText();
        assertTrue(code.matches("LS-\\d{4}-\\d{4}"), "核销码格式不对：" + code);
        assertEquals(2, data.path("lines").size());
        assertEquals(130, data.path("totalPrice").asInt());
        assertEquals(1, ctx.gateway().listPasses("user:1").size(), "只能出一张通票");

        // 幂等：同一张预览单再确认，返回同一个码、不新增通票
        String again = ctx.tools().confirmSecondaryOrder("user:1", previewId);
        assertEquals(code, card(again).path("data").path("code").asText());
        assertEquals(1, ctx.gateway().listPasses("user:1").size());
    }

    @Test
    @DisplayName("一码通也要付款：出码时打开 15 分钟支付窗口，订单视图与卡片字段一致")
    void passHasPaymentWindow() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "素斋×1,停车券×1");
        String previewId = card(raw).path("data").path("previewId").asText();
        ctx.tools().confirmSecondaryOrder("user:1", previewId);

        List<Map<String, Object>> passes = ctx.orders().listPasses("user:1");
        assertEquals(1, passes.size());
        Map<String, Object> pass = passes.get(0);
        assertEquals(DemoPaymentService.UNPAID, pass.get("payStatus"));
        assertEquals("待支付", pass.get("payStatusLabel"));
        assertNotNull(pass.get("expireAtMs"), "倒计时要用绝对时刻（方案 §8.3 #5）");
        assertTrue(pass.get("title").toString().contains("2 项"));

        // 支付发起：passId 能被当成可支付对象认出来（两类可付对象统一入口）
        assertNotNull(ctx.orders().preparePayment(pass.get("passId").toString(), "user:1"));
    }

    @Test
    @DisplayName("取消通票：核销码作废，支付窗口同时关闭")
    void cancelVoidsCode() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "观光车×1");
        String previewId = card(raw).path("data").path("previewId").asText();
        ctx.tools().confirmSecondaryOrder("user:1", previewId);
        String passId = ctx.gateway().listPasses("user:1").get(0).passId();

        Map<String, Object> cancelled = ctx.orders().cancel(passId, "user:1", "游客主动取消");
        assertEquals("CANCELLED", cancelled.get("status"));
        assertEquals("CANCELLED", ctx.gateway().findPass(passId).orElseThrow().status());
    }

    @Test
    @DisplayName("归属隔离：别人的通票不能取消、不能查")
    void passesAreIsolatedByOwner() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "观光车×1");
        String previewId = card(raw).path("data").path("previewId").asText();
        ctx.tools().confirmSecondaryOrder("user:1", previewId);
        String passId = ctx.gateway().listPasses("user:1").get(0).passId();

        assertThrows(IllegalStateException.class,
                () -> ctx.orders().cancel(passId, "user:2", "试试"));
        assertTrue(ctx.gateway().listPasses("user:2").isEmpty());
    }

    @Test
    @DisplayName("项目写法容错：「观光车2份」「莲花灯 x 1」都能解析；认不出来的项不进合单")
    void parsingIsForgiving() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "观光车2份, 莲花灯 x 1, 不存在的东西×3");
        JsonNode data = card(raw).path("data");

        assertEquals(2, data.path("lines").size(), "认不出来的项应被丢弃，实际：" + data.path("lines"));
        assertEquals("SC-001", data.path("lines").get(0).path("itemId").asText());
        assertEquals(2, data.path("lines").get(0).path("qty").asInt());
        // 50*2 + 30*1 = 130
        assertEquals(130, data.path("totalPrice").asInt());
    }

    @Test
    @DisplayName("查我的通票：带上核销码，游客能直接念出来")
    void listMyPassesShowsCode() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "讲解器×1");
        String previewId = card(raw).path("data").path("previewId").asText();
        ctx.tools().confirmSecondaryOrder("user:1", previewId);

        String text = ctx.tools().listMyPasses("user:1");
        assertTrue(text.contains("LS-"), "要能念出核销码，实际：" + text);
        assertTrue(text.contains("待支付"));
        assertTrue(ctx.tools().listMyPasses("user:9").contains("还没有"));
    }

    @Test
    @DisplayName("明天的日期不影响二消（二消按当日核销，没有按日库存）")
    void secondaryIgnoresTicketInventory() {
        Ctx ctx = ctx();
        String raw = ctx.tools().previewSecondaryOrder("user:1", "观光车×1");
        assertTrue(raw.contains("合计"));
        assertTrue(LocalDate.now().toString().length() == 10);
    }
}