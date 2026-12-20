package com.scenic.ai.agent.tools;

import com.scenic.ai.demo.DemoCards;
import com.scenic.ai.demo.DemoOrderService;
import com.scenic.ai.demo.DemoPreviewService;
import com.scenic.ai.integration.DiningGateway;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 餐厅预约工具（写操作）。
 *
 * <p>和门票一样是两阶段：先 hold（锁位）生成预览卡，游客确认后再 reserve（落单）。
 * 锁位有 15 分钟有效期，过期后必须重新选时段 —— 这是真实餐厅系统最基本的行为。
 */
@Component
@Slf4j
public class DiningTools {

    private final DiningGateway diningGateway;
    private final DemoPreviewService previewService;
    /**
     * 落单逻辑复用 {@link DemoOrderService}：卡片上的「确认预订」按钮走 REST 时调的是同一段，
     * 两条路径不会各自写一份「reserve 之后要做什么」。
     */
    private final DemoOrderService orderService;

    public DiningTools(DiningGateway diningGateway, DemoPreviewService previewService,
                       DemoOrderService orderService) {
        this.diningGateway = diningGateway;
        this.previewService = previewService;
        this.orderService = orderService;
    }

    @Tool("列出景区内的餐厅、位置、人均消费和特色。游客问「有什么好吃的」「哪家餐厅」时调用。")
    public String listRestaurants() {
        List<DiningGateway.Restaurant> restaurants = diningGateway.listRestaurants();
        List<Map<String, Object>> items = new ArrayList<>();
        StringBuilder text = new StringBuilder("景区内有 " + restaurants.size() + " 家餐厅：");
        for (DiningGateway.Restaurant r : restaurants) {
            text.append("\n").append(r.name()).append("（").append(r.area()).append("，人均 ")
                    .append(r.avgPrice()).append(" 元）：").append(r.feature());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.id());
            item.put("name", r.name());
            item.put("area", r.area());
            item.put("cuisine", r.cuisine());
            item.put("avgPrice", r.avgPrice());
            item.put("openHours", r.openHours());
            item.put("feature", r.feature());
            item.put("rating", r.rating());
            items.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("restaurants", items);
        return ToolCards.withCard(text.toString(), "restaurant_list", data);
    }

    @Tool("生成餐厅预约预览（锁位，不落正式预约）。当游客要预约餐厅、订位、问某餐厅有没有位时调用。"
            + "必须先调用本工具，把餐厅、日期、时间、人数告诉游客并等待确认；"
            + "不要跳过预览直接调用 confirmRestaurantReservation。")
    public String previewRestaurantReservation(
            @ToolMemoryId String memoryKey,
            @P("餐厅名称，例如：灵山素食馆、祥符禅寺素面馆、拈花湾·禅食坊") String restaurantName,
            @P("用餐日期。可以直接传「今天」「明天」「后天」，系统会换算；也可以传 yyyy-MM-dd。不要自己算日期。") String visitDate,
            @P("用餐时间，24 小时制 HH:mm，例如 12:00") String time,
            @P("用餐人数，正整数") int partySize) {

        String key = TicketBookingTools.customerKey(memoryKey);
        LocalDate date;
        try {
            date = TicketBookingTools.parseDate(visitDate);
        } catch (Exception e) {
            return "日期格式不对：「" + visitDate + "」。请用 yyyy-MM-dd。";
        }
        String normalizedTime = normalizeTime(time);
        if (partySize <= 0 || partySize > 20) {
            return "用餐人数需要在 1~20 之间，当前是 " + partySize + "。";
        }

        DiningGateway.Restaurant restaurant = findRestaurant(restaurantName);
        if (restaurant == null) {
            return "没有找到「" + restaurantName + "」这家餐厅。" + listRestaurants();
        }

        List<DiningGateway.Slot> slots = diningGateway.listSlots(restaurant.id(), date);
        boolean offered = slots.stream().anyMatch(s -> s.time().equals(normalizedTime) && s.remaining() >= partySize);
        DiningGateway.Availability availability = offered
                ? diningGateway.hold(restaurant.id(), date, normalizedTime, partySize) : null;
        if (availability == null || !availability.available()) {
            if (offered) slots = diningGateway.listSlots(restaurant.id(), date);
            var alternatives = slots.stream().filter(s -> s.remaining() >= partySize && !s.time().equals(normalizedTime))
                    .map(DiningGateway.Slot::time).distinct().sorted().toList();
            String text = restaurant.name() + " " + date + " " + normalizedTime + " 未开放或座位不够，尚未预约。"
                    + (alternatives.isEmpty() ? "当天暂无可选时段。" : "可选时段：" + String.join("、", alternatives))
                    + "请等待游客选择，不要重做其他任务。";
            return ToolCards.withCard(text, "booking_issue", Map.of("kind","dining",
                    "name",restaurant.name(),"date",date.toString(),"time",normalizedTime,
                    "count",partySize,"options",alternatives,"status","WAITING_USER"));
        }

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("holdId", availability.holdId());
        payload.put("restaurantId", restaurant.id());
        payload.put("restaurantName", restaurant.name());
        payload.put("date", date.toString());
        payload.put("time", normalizedTime);
        payload.put("partySize", String.valueOf(partySize));

        String summary = restaurant.name() + " · " + date + " " + normalizedTime + " · " + partySize + " 位";
        DemoPreviewService.Preview preview = previewService.create("dining", key, summary, payload);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("previewId", preview.previewId());
        data.put("expireAt", preview.expiresAt());
        data.put("expireAtMs", com.scenic.ai.demo.DemoTimes.epochMs(preview.expiresAt()));
        data.put("restaurantName", restaurant.name());
        data.put("area", restaurant.area());
        data.put("cuisine", restaurant.cuisine());
        data.put("date", date.toString());
        data.put("time", normalizedTime);
        data.put("partySize", partySize);
        data.put("avgPrice", restaurant.avgPrice());
        data.put("status", "PREVIEW");

        String text = "已为「" + restaurant.name() + "」锁位：" + date + " " + normalizedTime
                + "，" + partySize + " 位。位置在" + restaurant.area()
                + "，人均约 " + restaurant.avgPrice() + " 元。请游客确认后我再落单。";
        log.info("[TOOL] previewRestaurantReservation({}, {}, {}, {}, {}) -> {}",
                key, restaurant.name(), date, normalizedTime, partySize, preview.previewId());
        return ToolCards.withCard(text, "dining_preview", data);
    }

    @Tool("确认餐厅预约。只有在游客明确说「确认」「就这个」之后才能调用；"
            + "previewId 可以是 previewRestaurantReservation 返回的预览号；不确定时留空，系统会使用最近一张待确认单。"
            + "不要自己编造预览号。")
    public String confirmRestaurantReservation(
            @ToolMemoryId String memoryKey,
            @P("预览号，例如 PV20261208-0002；不确定时留空") String previewId) {

        String key = TicketBookingTools.customerKey(memoryKey);
        DemoPreviewService.Preview preview;
        if (previewId == null || previewId.isBlank()) {
            preview = previewService.findLatest(key, "dining");
            if (preview == null) {
                return "没有找到待确认的餐厅预览单。请先调用 previewRestaurantReservation 生成预览。";
            }
        } else {
            preview = previewService.require(previewId, key, "dining");
        }

        // 落单 + 卡片字段都收在 demo 层（DemoOrderService / DemoCards），
        // 卡片按钮的 REST 确认走同一段逻辑，字段不会漂移
        DemoOrderService.Confirmation confirmation = orderService.confirmDining(preview);
        Map<String, Object> data = confirmation.card();
        String text = confirmation.repeated()
                ? "这个预约已经落单了：" + confirmation.orderRef() + "，没有重复预约。"
                : "预约成功。预约号 %s，%s，%s %s，%s 位。请按预约时间到店，报手机号或预约号即可。"
                .formatted(data.get("reservationId"), data.get("restaurantName"),
                        data.get("date"), data.get("time"), data.get("partySize"));
        log.info("[TOOL] confirmRestaurantReservation({}, {}) -> {} repeated={}", key,
                preview.previewId(), confirmation.orderRef(), confirmation.repeated());
        return ToolCards.withCard(text, "dining_reservation", data);
    }

    @Tool("取消餐厅预约。游客要求取消订位时调用；不确定预约号时先调用 listMyOrders。")
    public String cancelRestaurantReservation(
            @ToolMemoryId String memoryKey,
            @P("预约号，例如 DR20261208-0001") String reservationId,
            @P("取消原因，可省略") String reason) {

        String key = TicketBookingTools.customerKey(memoryKey);
        DiningGateway.Reservation reservation = diningGateway.cancel(reservationId, key,
                reason == null || reason.isBlank() ? "游客主动取消" : reason);
        Map<String, Object> data = DemoCards.reservationCard(reservation, null);
        String text = "预约 " + reservation.reservationId() + " 已取消，座位已释放。";
        return ToolCards.withCard(text, "dining_reservation", data);
    }

    private DiningGateway.Restaurant findRestaurant(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String n = name.strip();
        for (DiningGateway.Restaurant r : diningGateway.listRestaurants()) {
            if (n.contains(r.name()) || r.name().contains(n)
                    || (r.area() != null && n.contains(r.area()))) {
                return r;
            }
        }
        return null;
    }

    static String normalizeTime(String value) {
        if (value == null || value.isBlank()) {
            return "12:00";
        }
        String t = value.strip().replace("：", ":")
                .replace("中午", "").replace("上午", "").replace("下午", "");
        if (t.endsWith("点半")) {
            t = t.substring(0, t.length() - 2) + ":30";
        } else if (t.endsWith("点")) {
            t = t.substring(0, t.length() - 1) + ":00";
        }
        if (t.matches("\\d{1,2}")) {
            t = String.format("%02d:00", Integer.parseInt(t));
        } else if (t.matches("\\d{1,2}:\\d{1,2}")) {
            String[] parts = t.split(":");
            t = String.format("%02d:%02d", Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        }
        return t;
    }
}
