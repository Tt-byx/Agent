package com.scenic.ai.agent.tools;

import com.scenic.ai.demo.DemoOrderService;
import com.scenic.ai.demo.DemoPaymentService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 订单与支付工具。
 *
 * <p><b>为什么「支付」也是工具，而不是纯前端行为：</b>
 * 游客更可能说的是「我还没付钱」「帮我把刚才那单付了」，而不是自己去翻订单页。
 * 让 Agent 能把「哪笔待支付」查出来、并把支付面板推到用户面前，
 * 这才是「办事」而不是「聊天」。
 *
 * <p><b>但工具只发起、不结算</b>：{@code payOrder} 产出的是一个待确认的支付尝试，
 * 真正扣款由游客在支付面板上点确认。这样模型即使理解错，也动不了钱。
 */
@Component
@Slf4j
public class OrderTools {

    private final DemoOrderService orderService;

    public OrderTools(DemoOrderService orderService) {
        this.orderService = orderService;
    }

    @Tool("查询游客自己的门票订单和餐厅预约，含支付状态。游客问「我订了哪些」「我的订单」「刚才的预约」时调用；"
            + "取消订单前如果不知道订单号，也先调用本工具。")
    public String listMyOrders(@ToolMemoryId String memoryKey) {
        String key = TicketBookingTools.customerKey(memoryKey);
        List<Map<String, Object>> tickets = orderService.listTickets(key);
        List<Map<String, Object>> reservations = orderService.listReservations(key);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tickets", tickets);
        data.put("reservations", reservations);

        StringBuilder text = new StringBuilder();
        if (tickets.isEmpty() && reservations.isEmpty()) {
            text.append("目前没有查到门票订单或餐厅预约。");
        } else {
            text.append("查到 ").append(tickets.size()).append(" 张门票订单、")
                    .append(reservations.size()).append(" 个餐厅预约：");
            for (Map<String, Object> item : tickets) {
                text.append("\n门票 ").append(item.get("orderId")).append("：")
                        .append(item.get("title")).append("，")
                        .append(item.get("visitDate")).append("，¥")
                        .append(item.get("amount")).append("，订单 ")
                        .append(item.get("status")).append("，支付 ")
                        .append(item.get("payStatusLabel"));
                if ("UNPAID".equals(item.get("payStatus"))) {
                    text.append("（").append(item.get("expireAt")).append(" 前有效）");
                }
            }
            for (Map<String, Object> item : reservations) {
                text.append("\n预约 ").append(item.get("reservationId")).append("：")
                        .append(item.get("restaurantName")).append("，").append(item.get("date"))
                        .append(" ").append(item.get("time")).append("，")
                        .append(item.get("partySize")).append(" 位，状态 ").append(item.get("status"));
            }
        }
        log.info("[TOOL] listMyOrders({}) -> {} tickets, {} reservations",
                key, tickets.size(), reservations.size());
        return ToolCards.withCard(text.toString(), "order_list", data);
    }

    @Tool("查询游客还没付款的门票订单。游客问「我是不是还没付钱」「哪笔没付」「还有待支付的吗」时调用；"
            + "支付前如果不知道订单号，先调用本工具。")
    public String listUnpaidOrders(@ToolMemoryId String memoryKey) {
        String key = TicketBookingTools.customerKey(memoryKey);
        List<Map<String, Object>> unpaid = orderService.listUnpaid(key);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orders", unpaid);
        data.put("count", unpaid.size());

        String text;
        if (unpaid.isEmpty()) {
            text = "没有待支付的门票订单。";
        } else {
            StringBuilder sb = new StringBuilder("有 " + unpaid.size() + " 笔待支付的门票订单：");
            for (Map<String, Object> item : unpaid) {
                sb.append("\n").append(item.get("orderId")).append("：")
                        .append(item.get("title")).append("，").append(item.get("visitDate"))
                        .append("，¥").append(item.get("amount"))
                        .append("，请在 ").append(item.get("expireAt")).append(" 前完成支付，超时会自动关单。");
            }
            text = sb.toString();
        }
        log.info("[TOOL] listUnpaidOrders({}) -> {}", key, unpaid.size());
        return ToolCards.withCard(text, "unpaid_list", data);
    }

    @Tool("发起门票订单支付。游客说「付钱」「去支付」「把刚才那单付了」时调用。"
            + "本工具只把支付面板推到游客面前，不会真的扣款；扣款需要游客在面板上自己确认。"
            + "不要替游客说「已支付成功」。")
    public String payOrder(
            @ToolMemoryId String memoryKey,
            @P("订单号，例如 TO20261209-0001；不确定时留空，系统会取最近一笔待支付订单") String orderId) {

        String key = TicketBookingTools.customerKey(memoryKey);
        String target = orderId;
        if (target == null || target.isBlank()) {
            List<Map<String, Object>> unpaid = orderService.listUnpaid(key);
            if (unpaid.isEmpty()) {
                return "没有找到待支付的订单。可以先调用 previewTicketOrder 生成订单。";
            }
            target = String.valueOf(unpaid.get(0).get("orderId"));
        }

        try {
            DemoPaymentService.Payment payment = orderService.preparePayment(target, key);
            Map<String, Object> data = new LinkedHashMap<>(payment.toMap());
            data.put("payStatus", DemoPaymentService.UNPAID);
            data.put("payStatusLabel", DemoOrderService.payLabel(DemoPaymentService.UNPAID));

            String text = ("已发起支付：订单 %s，金额 ¥%d，支付单 %s。"
                    + "请在支付面板上确认支付；%d 分钟内有效，超时订单会自动关闭。")
                    .formatted(payment.orderId(), payment.amount(), payment.paymentId(), 15);
            log.info("[TOOL] payOrder({}, {}) -> {} amount={}", key, target, payment.paymentId(), payment.amount());
            return ToolCards.withCard(text, "pay_order", data);
        } catch (IllegalArgumentException | IllegalStateException e) {
            // 直接把业务原因回给模型，让它能改口（比如订单已支付、已取消、免票）
            return e.getMessage();
        }
    }
}