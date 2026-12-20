package com.scenic.ai.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scenic.ai.agent.tools.DiningTools;
import com.scenic.ai.agent.tools.TicketBookingTools;
import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.integration.mock.MockDiningGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 卡片按钮直连 REST 后的三条硬约束（方案 §4.2 §2.5）。
 *
 * <p>为什么这些用例必须存在：确认/取消从「走 Agent」改成「直连 REST」之后，
 * 原来由工具承担的三件事（幂等、归属校验、卡片字段）现在有**两条**路径在走。
 * 两条路径一旦出现分歧，表现就是「对话里确认出来的卡片有金额，点按钮确认出来的没有」——
 * 前端要么写两套兼容，要么干脆不渲染，演示时看起来像功能坏了。
 *
 * <p>所以这里锁三件事：
 * <ol>
 *   <li><b>幂等</b>：连点两次确认只出一张票，第二次是 {@code repeated=true} 的同构卡片；</li>
 *   <li><b>字段同构</b>：REST 产出的卡片与工具产出的卡片，**字段集合完全一致**；</li>
 *   <li><b>归属</b>：别人的预览单确认不了；已出票的单子不能在预览阶段取消。</li>
 * </ol>
 */
class DemoPreviewActionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Ctx(MockTicketGateway tickets, MockDiningGateway dining,
                       DemoPreviewService previews, DemoOrderService orders,
                       TicketBookingTools ticketTools, DiningTools diningTools) {}

    private static Ctx ctx() {
        MockTicketGateway tickets = new MockTicketGateway();
        MockDiningGateway dining = new MockDiningGateway();
        DemoPreviewService previews = new DemoPreviewService();
        DemoPaymentService payments = new DemoPaymentService(15);
        DemoOrderService orders = new DemoOrderService(tickets, dining, payments, previews);
        return new Ctx(tickets, dining, previews, orders,
                new TicketBookingTools(tickets, previews, orders),
                new DiningTools(dining, previews, orders));
    }

    private static String tomorrow() {
        return LocalDate.now().plusDays(1).toString();
    }

    /** 从工具返回的卡片信封里取 data 的一个字段（预览卡里含 previewId） */
    private static String cardField(String raw, String field) {
        try {
            JsonNode card = MAPPER.readTree(ToolCards.cardJsonPart(raw));
            return card.path("data").path(field).asText();
        } catch (Exception e) {
            throw new AssertionError("卡片 JSON 解析失败：" + raw, e);
        }
    }

    // ─────────────────────────── 确认：幂等 ───────────────────────────

    @Test
    @DisplayName("点按钮确认门票：出票 + 支付窗口 + 同构卡片；连点两次只出一张票")
    void confirmTicketIsIdempotent() {
        Ctx ctx = ctx();
        String raw = ctx.ticketTools().previewTicketOrder("user:1", "成人", 2, tomorrow());
        String previewId = cardField(raw, "previewId");

        DemoOrderService.Confirmation first = ctx.orders().confirm(previewId, "user:1");
        assertEquals("ticket", first.type());
        assertEquals("ticket_order", first.cardType());
        assertFalse(first.repeated());
        assertEquals(1, ctx.tickets().listOrders("user:1").size(), "确认后应正好一张订单");

        Map<String, Object> card = first.card();
        assertEquals(first.orderRef(), card.get("orderId"));
        assertEquals("成人票", card.get("visitorType"));
        assertEquals(2, card.get("count"));
        assertEquals(420, card.get("totalPrice"));
        assertEquals("CONFIRMED", card.get("status"));
        assertEquals(DemoPaymentService.UNPAID, card.get("payStatus"), "出票只是占位，钱还没收");
        assertNotNull(card.get("expireAt"), "待支付订单必须带支付截止时间");
        assertNotNull(card.get("paymentId"));

        // 前端连点 / 网络重试：第二次拿到的必须是同一张订单
        DemoOrderService.Confirmation again = ctx.orders().confirm(previewId, "user:1");
        assertTrue(again.repeated(), "第二次确认应标记为幂等返回");
        assertEquals(first.orderRef(), again.orderRef());
        assertEquals(1, ctx.tickets().listOrders("user:1").size(), "不能重复出票");
    }

    @Test
    @DisplayName("点按钮确认餐厅：落单 + 卡片与工具同构；连点两次只落一个单")
    void confirmDiningIsIdempotent() {
        Ctx ctx = ctx();
        LocalDate date = LocalDate.now().plusDays(1);
        String raw = ctx.diningTools().previewRestaurantReservation("user:1", "灵山素食馆",
                date.toString(), "12:00", 2);
        String previewId = cardField(raw, "previewId");

        DemoOrderService.Confirmation first = ctx.orders().confirm(previewId, "user:1");
        assertEquals("dining", first.type());
        assertEquals("dining_reservation", first.cardType());
        assertEquals(1, ctx.dining().listReservations("user:1").size());

        Map<String, Object> card = first.card();
        assertEquals(first.orderRef(), card.get("reservationId"));
        assertEquals("灵山素食馆", card.get("restaurantName"));
        assertEquals("12:00", card.get("time"));
        assertEquals(2, card.get("partySize"));
        assertFalse(card.containsKey("payStatus"), "餐厅预约不收费，不该有支付字段");

        DemoOrderService.Confirmation again = ctx.orders().confirm(previewId, "user:1");
        assertTrue(again.repeated());
        assertEquals(1, ctx.dining().listReservations("user:1").size(), "不能重复占座");
    }

    // ─────────────────────────── 确认：卡片字段同构 ───────────────────────────

    @Test
    @DisplayName("REST 确认出来的卡片与工具（SSE）产出的卡片字段集合完全一致")
    void restCardHasSameFieldsAsToolCard() throws Exception {
        Ctx ctx = ctx();

        // 路径 A：走工具（对话里点「确认」最终走的就是这条）
        String previewA = cardField(
                ctx.ticketTools().previewTicketOrder("user:1", "成人", 2, tomorrow()), "previewId");
        String toolRaw = ctx.ticketTools().confirmTicketOrder("user:1", previewA);
        Set<String> toolFields = dataFields(ToolCards.cardJsonPart(toolRaw));

        // 路径 B：走 REST（卡片按钮直连）
        String previewB = cardField(
                ctx.ticketTools().previewTicketOrder("user:1", "成人", 2, tomorrow()), "previewId");
        Set<String> restFields = new HashSet<>(ctx.orders().confirm(previewB, "user:1").card().keySet());

        assertEquals(toolFields, restFields,
                "两条路径产出的卡片字段必须完全一致，否则前端要写两套渲染");
    }

    private static Set<String> dataFields(String cardJson) throws Exception {
        JsonNode data = MAPPER.readTree(cardJson).path("data");
        Set<String> fields = new HashSet<>();
        data.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    // ─────────────────────────── 取消 ───────────────────────────

    @Test
    @DisplayName("取消待确认单：状态变 CANCELLED，重复取消幂等，取消后不能再确认")
    void cancelPreviewIsIdempotentAndBlocksConfirm() {
        Ctx ctx = ctx();
        String previewId = cardField(
                ctx.ticketTools().previewTicketOrder("user:1", "成人", 1, tomorrow()), "previewId");

        Map<String, Object> cancelled = ctx.orders().cancelPreview(previewId, "user:1", "先不订了");
        assertEquals(previewId, cancelled.get("previewId"));
        assertEquals("CANCELLED", cancelled.get("status"));

        // 连点「再想想」：第二次仍然返回已取消，不报错
        Map<String, Object> again = ctx.orders().cancelPreview(previewId, "user:1", null);
        assertEquals("CANCELLED", again.get("status"));

        assertThrows(IllegalStateException.class, () -> ctx.orders().confirm(previewId, "user:1"));
        assertTrue(ctx.tickets().listOrders("user:1").isEmpty(), "取消的只是待确认单，不该产生订单");
    }

    @Test
    @DisplayName("已出票的单子不能在待确认阶段取消 —— 要走取消订单（先关支付窗口）")
    void cancelAfterConfirmIsRejected() {
        Ctx ctx = ctx();
        String previewId = cardField(
                ctx.ticketTools().previewTicketOrder("user:1", "成人", 1, tomorrow()), "previewId");
        ctx.orders().confirm(previewId, "user:1");

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ctx.orders().cancelPreview(previewId, "user:1", "想退"));
        assertTrue(e.getMessage().contains("订单"), e.getMessage());
    }

    // ─────────────────────────── 归属 ───────────────────────────

    @Test
    @DisplayName("别人的预览单确认不了，且对外只说「找不到」，不泄漏这张单存在")
    void foreignPreviewCannotBeConfirmed() {
        Ctx ctx = ctx();
        String previewId = cardField(
                ctx.ticketTools().previewTicketOrder("user:1", "成人", 1, tomorrow()), "previewId");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ctx.orders().confirm(previewId, "user:2"));
        assertTrue(e.getMessage().contains("找不到"), e.getMessage());
        assertTrue(ctx.tickets().listOrders("user:2").isEmpty());
    }

    // ─────────────────────────── 登录后归属迁移（方案 §2.5） ───────────────────────────

    @Test
    @DisplayName("游客登录：只迁移未确认的待确认单，已确认的不动")
    void migrateOwnerMovesOnlyPendingPreviews() {
        Ctx ctx = ctx();
        String guestKey = "guest-51007d0a20f8453b";

        String ticketPreview = cardField(
                ctx.ticketTools().previewTicketOrder(guestKey, "成人", 2, tomorrow()), "previewId");
        String diningPreview = cardField(ctx.diningTools().previewRestaurantReservation(guestKey,
                "灵山素食馆", LocalDate.now().plusDays(1).toString(), "12:00", 2), "previewId");

        // 游客在登录前就确认了其中一张（另一张还没点）
        ctx.orders().confirm(diningPreview, guestKey);

        int moved = ctx.previews().migrateOwner(guestKey, "user:9");
        assertEquals(1, moved, "只有仍未确认的那一张该迁移");

        // 迁移后：登录用户能直接确认，不用再点一次
        DemoOrderService.Confirmation confirmation = ctx.orders().confirm(ticketPreview, "user:9");
        assertFalse(confirmation.repeated());

        // 已确认那张仍归游客所有（订单/预约本身记的就是当时的归属），迁移不该碰它
        assertEquals(DemoPreviewService.STATUS_CONFIRMED,
                ctx.previews().get(diningPreview, guestKey).status());
    }

    @Test
    @DisplayName("没有游客身份或键相同：迁移是空操作，不能把别人的单子搬过来")
    void migrateOwnerIsNoOpOnBadInput() {
        Ctx ctx = ctx();
        assertEquals(0, ctx.previews().migrateOwner(null, "user:1"));
        assertEquals(0, ctx.previews().migrateOwner("user:1", "user:1"));
        assertEquals(0, ctx.previews().migrateOwner("guest-none", "user:1"));
    }
}