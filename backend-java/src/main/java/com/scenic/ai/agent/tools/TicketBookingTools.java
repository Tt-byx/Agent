package com.scenic.ai.agent.tools;

import com.scenic.ai.demo.DemoOrderService;
import com.scenic.ai.demo.DemoPreviewService;
import com.scenic.ai.integration.TicketGateway;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 门票预订工具（写操作）。
 *
 * <p><b>为什么拆成 preview / confirm 两个工具：</b>
 * 大模型最危险的行为是「把话说满然后直接扣款」。把它拆成两步之后，
 * 模型只能先生成一张没有副作用的预览单，游客确认后才有权出票。
 * 即使模型在预览阶段说错人数，游客也能在卡片上看见并纠正。
 *
 * <p>记忆键 {@code @ToolMemoryId} 由 AgentLoop 注入（登录用户 user:id，游客 visitor token 里的 id），
 * 用来隔离每个人的订单，防止「知道订单号就能退别人的票」。
 */
@Component
@Slf4j
public class TicketBookingTools {

    private final TicketGateway ticketGateway;
    private final DemoPreviewService previewService;
    private final DemoOrderService orderService;

    public TicketBookingTools(TicketGateway ticketGateway, DemoPreviewService previewService,
                              DemoOrderService orderService) {
        this.ticketGateway = ticketGateway;
        this.previewService = previewService;
        this.orderService = orderService;
    }

    @Tool("生成门票预订预览（不产生订单、不扣款）。当游客要订门票、买票、问能不能预订时调用。"
            + "必须先调用本工具，把日期、票种、人数、总价告诉游客并等待确认；"
            + "不要跳过预览直接调用 confirmTicketOrder。")
    public String previewTicketOrder(
            @ToolMemoryId String memoryKey,
            @P("游客类型：成人、学生、老人、儿童、军人（默认成人）") String visitorType,
            @P("人数，正整数，例如 2") int count,
            @P("游玩日期。可以直接传「今天」「明天」「后天」，系统会换算成具体日期；也可以传 yyyy-MM-dd。不要自己算日期，模型算日期容易差一天。") String visitDate) {

        String key = customerKey(memoryKey);
        String type = normalizeType(visitorType);
        LocalDate date;
        try {
            date = parseDate(visitDate);
        } catch (Exception e) {
            return "日期格式不对：「" + visitDate + "」。请用 yyyy-MM-dd 重新生成预览。";
        }
        if (count <= 0 || count > 20) {
            return "人数需要在 1~20 之间，当前是 " + count + "。";
        }

        TicketGateway.Quote quote = ticketGateway.quote(
                new TicketGateway.QuoteRequest(type, count, date));
        if (!quote.available()) {
            // 余票不足也是「不可预订」的一种，但要给出具体差多少，游客才知道该减几张
            String reason = "这个日期暂时不能预订：" + quote.priceBasis() + "。"
                    + (quote.remaining() > 0 && quote.remaining() < count
                    ? "（当天还剩 " + quote.remaining() + " 张，你把人数调到这个数以内我就能出单）" : "");
            return ToolCards.withCard(reason, "booking_issue", Map.of("kind","ticket","name",typeLabel(type),
                    "date",date.toString(),"count",count,"reason",reason,"status","WAITING_USER"));
        }

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("quoteId", quote.quoteId());
        payload.put("visitorType", type);
        payload.put("count", String.valueOf(count));
        payload.put("visitDate", date.toString());
        payload.put("unitPrice", String.valueOf(quote.unitPrice()));
        payload.put("totalPrice", String.valueOf(quote.totalPrice()));

        String summary = typeLabel(type) + " × " + count + " · " + date
                + " · 合计 ¥" + quote.totalPrice();
        DemoPreviewService.Preview preview = previewService.create("ticket", key, summary, payload);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("previewId", preview.previewId());
        data.put("expireAt", preview.expiresAt());
        data.put("expireAtMs", com.scenic.ai.demo.DemoTimes.epochMs(preview.expiresAt()));
        data.put("visitorType", typeLabel(type));
        data.put("count", count);
        data.put("visitDate", date.toString());
        data.put("unitPrice", quote.unitPrice());
        data.put("totalPrice", quote.totalPrice());
        data.put("priceBasis", quote.priceBasis());
        // 2026-12-11（方案 §8.3 #4）：余票也上卡片 —— 游客能看到「今天只剩 16 张」，
        // 才会理解为什么多订几张会被拦下来；只写「不可预订」等于让人猜。
        data.put("remaining", quote.remaining());
        data.put("stockNote", stockNote(date, quote.remaining()));
        data.put("status", "PREVIEW");

        String text = "已生成待确认门票订单：%s × %d，游玩日期 %s，单价 ¥%d，合计 ¥%d"
                .formatted(typeLabel(type), count, date, quote.unitPrice(), quote.totalPrice())
                + (stockNote(date, quote.remaining()).isEmpty() ? "。" : "（" + stockNote(date, quote.remaining()) + "）。")
                + "请游客确认后再出票。";
        log.info("[TOOL] previewTicketOrder({}, {}, {}, {}) -> {}", key, type, count, date, preview.previewId());
        return ToolCards.withCard(text, "ticket_preview", data);
    }

    @Tool("确认门票预订并出票。只有在游客明确说「确认」「就这个」「下单吧」之后才能调用；"
            + "previewId 可以是 previewTicketOrder 返回的预览号；不确定时留空，系统会使用最近一张待确认单。"
            + "不要自己编造预览号。")
    public String confirmTicketOrder(
            @ToolMemoryId String memoryKey,
            @P("预览号，例如 PV20261208-0001；不确定时留空") String previewId) {

        String key = customerKey(memoryKey);
        DemoPreviewService.Preview preview;
        if (previewId == null || previewId.isBlank()) {
            preview = previewService.findLatest(key, "ticket");
            if (preview == null) {
                return "没有找到待确认的门票预览单。请先调用 previewTicketOrder 生成预览，再让游客确认。";
            }
        } else {
            preview = previewService.require(previewId, key, "ticket");
        }

        // 出票流程收在 DemoOrderService，卡片字段收在 DemoCards ——
        // 卡片上的「确认预订」按钮走 REST，也调同一段逻辑，
        // 两条路径不会各自写一份「出票顺序」和「卡片字段」，也就不会漂移
        DemoOrderService.Confirmation confirmation = orderService.confirmTicket(preview);
        Map<String, Object> data = confirmation.card();
        int totalPrice = totalPriceOf(data);

        String text;
        if (confirmation.repeated()) {
            text = "这张预览单已经出过票了：" + confirmation.orderRef() + "，没有重复下单。";
        } else if (totalPrice <= 0) {
            text = "出票成功。订单号 %s，%s × %d，游玩日期 %s，合计 ¥0（免票）。凭订单号入园。"
                    .formatted(data.get("orderId"), data.get("visitorType"),
                            data.get("count"), data.get("visitDate"));
        } else {
            text = ("出票成功，订单号 %s，%s × %d，游玩日期 %s，合计 ¥%d。"
                    + "还没付款：请在卡片上完成支付，%d 分钟内有效；超时未支付会自动关单退票。")
                    .formatted(data.get("orderId"), data.get("visitorType"), data.get("count"),
                            data.get("visitDate"), totalPrice, 15);
        }
        log.info("[TOOL] confirmTicketOrder({}, {}) -> {} repeated={}", key, preview.previewId(),
                confirmation.orderRef(), confirmation.repeated());
        return ToolCards.withCard(text, "ticket_order", data);
    }

    @Tool("取消门票订单。游客要求退票、取消订单时调用。需要先知道订单号；"
            + "如果不确定订单号，先调用 listMyOrders 查询。")
    public String cancelTicketOrder(
            @ToolMemoryId String memoryKey,
            @P("订单号，例如 TO20261208-0001") String orderId,
            @P("取消原因，可省略") String reason) {

        String key = customerKey(memoryKey);
        String why = reason == null || reason.isBlank() ? "游客主动取消" : reason;
        // 必须走 orderService 而不是直接 ticketGateway.cancel：它会先关支付窗口再退票。
        // 反过来会出现「票已退，但支付窗口还开着，几秒后支付成功」的不一致。
        Map<String, Object> data = orderService.cancel(orderId, key, why);
        String text = "订单 %s 已取消，支付窗口已关闭，票额已退回。".formatted(orderId);
        return ToolCards.withCard(text, "ticket_order", data);
    }

    /** 卡片里的 totalPrice 是 Object（Map 结构），取整数用于「要不要走支付」的判断 */
    private static int totalPriceOf(Map<String, Object> card) {
        Object value = card.get("totalPrice");
        return value instanceof Number number ? number.intValue() : 0;
    }

    static String normalizeType(String visitorType) {
        String t = visitorType == null ? "" : visitorType.strip();
        if (t.contains("学生") || t.contains("未成年")) return "student";
        if (t.contains("老人") || t.contains("老年")) return "senior";
        if (t.contains("儿童") || t.contains("小孩")) return "child";
        if (t.contains("军人") || t.contains("残疾")) return "military";
        return "adult";
    }

    static String typeLabel(String type) {
        return switch (type == null ? "adult" : type) {
            case "student" -> "学生票";
            case "senior" -> "老人票";
            case "child" -> "儿童票";
            case "military" -> "军人/残疾人票";
            default -> "成人票";
        };
    }

    static LocalDate parseDate(String value) {
        if (value == null || value.isBlank() || value.contains("今天")) {
            return LocalDate.now();
        }
        if (value.contains("明天")) {
            return LocalDate.now().plusDays(1);
        }
        if (value.contains("后天")) {
            return LocalDate.now().plusDays(2);
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式不对：" + value);
        }
    }

    static String customerKey(String memoryKey) {
        return memoryKey == null || memoryKey.isBlank() ? "demo:anonymous" : memoryKey;
    }

    /**
     * 余票话术：什么时候该提「还剩几张」。
     *
     * <p>余票充足时（＞30 张）刻意**不提** —— 每张卡片都飘一句「只剩 200 张」，观众会当噪声。
     * 只在这一天真的紧张时才说，游客才会把它当信息看待。
     */
    static String stockNote(LocalDate date, int remaining) {
        if (remaining == Integer.MAX_VALUE || remaining <= 0 || remaining > 30) {
            return "";
        }
        return "当天余票 " + remaining + " 张";
    }
}
