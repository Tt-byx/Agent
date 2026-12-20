package com.scenic.ai.demo;

import com.scenic.ai.integration.DiningGateway;
import com.scenic.ai.integration.SecondaryGateway;
import com.scenic.ai.integration.TicketGateway;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 演示卡片的**字段定义（唯一一份）**。
 *
 * <p><b>为什么单独抽出来：</b>同一张「已出票」卡片有两个出口 ——
 * 对话走 SSE（{@code tool_result} 事件里带 {@code {"type":...,"data":{...}}}）、
 * 卡片按钮走 REST（{@code POST /api/demo/previews/{id}/confirm}）。
 * 两个出口各写一遍字段名，就一定会漂移：改了一处忘了另一处，
 * 表现是「对话里出来的卡片有钱数，点按钮确认出来的卡片没有」——
 * 前端渲染同一张卡片却要写两套兼容，最后谁都不敢改。
 *
 * <p>所以字段只在这里定义一次：{@code TicketBookingTools} /
 * {@code DiningTools}（对话路径）与 {@code DemoOrderController}（REST 路径）都调这里，
 * 两边产出**逐字段相同**的 JSON。
 *
 * <p>注意：这里只负责 {@code data} 部分（卡片内容），外层信封
 * {@code {"type":"ticket_order","data":{...}}} 由 {@code ToolCards.withCard} 负责 ——
 * 保持「工具返回字符串 + 卡片信封」的既有约定不变。
 */
public final class DemoCards {

    private DemoCards() {
    }

    /**
     * 门票订单卡（出票成功后）。
     *
     * @param pay 支付窗口；{@code null} 表示免票订单（0 元不打开支付窗口，
     *            否则演示里会出现「免票订单还要支付 0 元」这种一眼假的流程）
     */
    public static Map<String, Object> ticketOrderCard(TicketGateway.Order order, String previewId,
                                                     DemoPaymentService.PayState pay) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", order.orderId());
        if (previewId != null) {
            data.put("previewId", previewId);
        }
        data.put("visitorType", DemoOrderService.typeLabel(order.visitorType()));
        data.put("count", order.count());
        data.put("visitDate", order.visitDate().toString());
        data.put("totalPrice", order.totalPrice());
        data.put("status", order.status());
        data.put("createdAt", order.createdAt());
        if (pay == null) {
            data.put("payStatus", "FREE");
            data.put("payStatusLabel", "免票");
        } else {
            data.put("payStatus", pay.payStatus());
            data.put("payStatusLabel", DemoOrderService.payLabel(pay.payStatus()));
            data.put("expireAt", pay.expireAt());
            // 2026-12-11（方案 §8.3 #5）：绝对时刻，前端倒计时只用它 ——
            // 墙上时间字符串要前端自己按本机时区解释，手机时钟一歪倒计时就错。
            data.put("expireAtMs", DemoTimes.epochMs(pay.expireAt()));
            data.put("paymentId", pay.paymentId());
        }
        return data;
    }

    /**
     * 二消合单**预览**卡（还没出码）。
     *
     * <p>线路与门票一致：先给项目清单与总价，游客确认后才出通票。
     * 卡片上不出现核销码 —— 码是「已出单」的凭据，预览阶段就显示一个码会让游客以为已经买好了。
     */
    public static Map<String, Object> secondaryPreviewCard(SecondaryGateway.Quote quote,
                                                          String previewId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("previewId", previewId);
        data.put("status", "PREVIEW");
        data.put("lines", lines(quote.lines()));
        data.put("totalPrice", quote.totalPrice());
        data.put("unavailable", quote.unavailable());
        data.put("oneCode", true);
        return data;
    }

    /**
     * 一码通凭证卡（已出单）。
     *
     * @param pay 支付窗口；{@code null} 表示合计 0 元（不可能，但保持与门票卡同构）
     */
    public static Map<String, Object> secondaryPassCard(SecondaryGateway.Pass pass, String previewId,
                                                       DemoPaymentService.PayState pay) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("passId", pass.passId());
        if (previewId != null) {
            data.put("previewId", previewId);
        }
        data.put("code", pass.code());
        data.put("lines", lines(pass.lines()));
        data.put("totalPrice", pass.totalPrice());
        data.put("status", pass.status());
        data.put("validUntil", pass.validUntil());
        data.put("validUntilMs", DemoTimes.epochMs(pass.validUntil()));
        data.put("createdAt", pass.createdAt());
        data.put("oneCode", true);
        if (pay == null) {
            data.put("payStatus", "FREE");
            data.put("payStatusLabel", "免支付");
        } else {
            data.put("payStatus", pay.payStatus());
            data.put("payStatusLabel", DemoOrderService.payLabel(pay.payStatus()));
            data.put("expireAt", pay.expireAt());
            data.put("expireAtMs", DemoTimes.epochMs(pay.expireAt()));
            data.put("paymentId", pay.paymentId());
        }
        return data;
    }

    /** 合单行：卡片只渲染这个最小集，加字段要同步改前端的 secondary 卡片 */
    private static List<Map<String, Object>> lines(List<SecondaryGateway.Line> lines) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (SecondaryGateway.Line line : lines) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("itemId", line.itemId());
            item.put("name", line.name());
            item.put("price", line.price());
            item.put("qty", line.qty());
            item.put("subtotal", line.subtotal());
            out.add(item);
        }
        return out;
    }

    /** 餐厅预约卡（落单成功后）。餐厅预约本身不收费，所以没有 payStatus 字段 */
    public static Map<String, Object> reservationCard(DiningGateway.Reservation reservation,
                                                     String previewId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reservationId", reservation.reservationId());
        if (previewId != null) {
            data.put("previewId", previewId);
        }
        data.put("restaurantName", reservation.restaurantName());
        data.put("date", reservation.date().toString());
        data.put("time", reservation.time());
        data.put("partySize", reservation.partySize());
        data.put("status", reservation.status());
        data.put("createdAt", reservation.createdAt());
        return data;
    }
}