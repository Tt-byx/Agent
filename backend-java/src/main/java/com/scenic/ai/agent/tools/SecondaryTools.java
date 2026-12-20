package com.scenic.ai.agent.tools;

import com.scenic.ai.demo.DemoCards;
import com.scenic.ai.demo.DemoOrderService;
import com.scenic.ai.demo.DemoPreviewService;
import com.scenic.ai.integration.SecondaryGateway;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 二消（园内付费项目）工具：合单 + 一码通（方案 §6.3 S-01）。
 *
 * <p><b>它解决的是「一句话里有一串小钱」这个问题。</b>
 * 游客说「我们要坐观光车、租个讲解器、再买两盏莲花灯」，如果每个项目各下一单，
 * 就是三次确认、三次支付、三个码 —— 排队排三次，扫码扫三次。
 * 这里把多个项目合成**一单一次支付**，出单时给**一个**核销码。
 *
 * <p><b>同样遵守「询价与出单分离」：</b>{@code previewSecondaryOrder} 只锁价不产生通票，
 * 游客确认后才 {@code confirmSecondaryOrder}。理由和门票一致 ——
 * 模型最有把握出错的地方就是「数量」和「挑哪几项」。
 */
@Component
@Slf4j
public class SecondaryTools {

    /** 「观光车×2」「观光车 x 2」「观光车2份」都能吃进来 */
    private static final Pattern QTY = Pattern.compile("[×*xX\\s]*([0-9]{1,2})\\s*(份|个|张|人|盏|台|次)?");

    private final SecondaryGateway gateway;
    private final DemoPreviewService previews;
    private final DemoOrderService orders;

    public SecondaryTools(SecondaryGateway gateway, DemoPreviewService previews,
                          DemoOrderService orders) {
        this.gateway = gateway;
        this.previews = previews;
        this.orders = orders;
    }

    @Tool("列出园内二次消费项目（观光车、索道、电子讲解器、素斋套餐、祈福莲花灯、停车券），"
            + "含项目和价格。游客问「园内还要花什么钱」「观光车多少钱」「有什么可以买」时先调用它。")
    public String listSecondaryItems() {
        List<SecondaryGateway.Item> items = gateway.items();
        StringBuilder sb = new StringBuilder("园内二次消费项目（不含门票）：\n");
        for (SecondaryGateway.Item item : items) {
            sb.append("- ").append(item.name()).append("（").append(item.venue()).append("）¥")
                    .append(item.price()).append(" · ").append(item.note()).append('\n');
        }
        sb.append("这些项目可以合成一单、只付一次钱，出单后所有项目共用一个核销码。");
        return sb.toString();
    }

    @Tool("生成二消合单预览（把这几个园内项目合成一单，并共用一个核销码）。"
            + "游客要坐观光车、租讲解器、买莲花灯/素斋/停车券时调用。"
            + "必须先调本工具让游客看到项目和总价，游客确认后才能调 confirmSecondaryOrder。"
            + "不要跳过预览直接出单。")
    public String previewSecondaryOrder(
            @ToolMemoryId String memoryKey,
            @P("项目清单，写法「项目名×数量」，多个用逗号隔开，例如：观光车×2,莲花灯×2,讲解器×1；"
                    + "不确定名称时先调用 listSecondaryItems") String items) {

        String key = TicketBookingTools.customerKey(memoryKey);
        List<SecondaryGateway.ItemQty> request = parse(items);
        if (request.isEmpty()) {
            return "没听懂要买哪几项。园内可选：" + names() + "。请游客说清楚项目和数量。";
        }

        SecondaryGateway.Quote quote = gateway.quote(key, request);
        if (quote.lines().isEmpty()) {
            return "这几项现在都不售卖：" + String.join("、", quote.unavailable())
                    + "。请换别项目，或先调用 listSecondaryItems 看看有哪些。";
        }

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("quoteId", quote.quoteId());
        payload.put("totalPrice", String.valueOf(quote.totalPrice()));
        payload.put("lines", linesJson(quote.lines()));

        String summary = "二消合单 " + quote.lines().size() + " 项 · 合计 ¥" + quote.totalPrice();
        DemoPreviewService.Preview preview =
                previews.create(DemoPreviewService.TYPE_SECONDARY, key, summary, payload);

        String text = "已生成二消合单：" + describe(quote.lines())
                + "，合计 ¥" + quote.totalPrice() + "（这 " + quote.lines().size()
                + " 项共用 1 个核销码，一单付一次钱）。请游客确认后我出单。"
                + (quote.unavailable().isEmpty() ? "" : " 有项目当前不可售：" + String.join("、", quote.unavailable()) + "。");

        log.info("[TOOL] previewSecondaryOrder({}, {}) -> {} total={}", key, items,
                preview.previewId(), quote.totalPrice());
        return ToolCards.withCard(text, "secondary_preview", DemoCards.secondaryPreviewCard(quote, preview.previewId()));
    }

    @Tool("确认二消合单并生成一码通。只有在游客明确说「确认」「就这个」「下单吧」之后才能调用；"
            + "不确定预览号就留空，系统会用最近一张待确认的二消合单。不要自己编造预览号。")
    public String confirmSecondaryOrder(
            @ToolMemoryId String memoryKey,
            @P("合单预览号，例如 PV20261211-0003；不确定时留空") String previewId) {

        String key = TicketBookingTools.customerKey(memoryKey);
        DemoPreviewService.Preview preview;
        if (previewId == null || previewId.isBlank()) {
            preview = previews.findLatest(key, DemoPreviewService.TYPE_SECONDARY);
            if (preview == null) {
                return "没有找到待确认的二消合单。请先调用 previewSecondaryOrder 生成合单。";
            }
        } else {
            preview = previews.require(previewId, key, DemoPreviewService.TYPE_SECONDARY);
        }

        DemoOrderService.Confirmation confirmation = orders.confirmSecondary(preview);
        String text = confirmation.repeated()
                ? "这张合单已经出过码了：" + confirmation.orderRef() + "，没有重复出单。"
                : confirmation.message();
        log.info("[TOOL] confirmSecondaryOrder({}, {}) -> {} repeated={}", key,
                preview.previewId(), confirmation.orderRef(), confirmation.repeated());
        return ToolCards.withCard(text, "secondary_pass", confirmation.card());
    }

    @Tool("查询游客自己的一码通（园内二消通票）：核销码、包含哪些项目、付款与有效期。"
            + "游客问「我的观光车票」「核销码在哪」「园内买的项目」时调用。")
    public String listMyPasses(@ToolMemoryId String memoryKey) {
        String key = TicketBookingTools.customerKey(memoryKey);
        List<Map<String, Object>> passes = orders.listPasses(key);
        if (passes.isEmpty()) {
            return "你名下还没有园内二消通票。需要的话我可以帮你把观光车、讲解器、素斋这些合成一单。";
        }
        StringBuilder sb = new StringBuilder("你名下的园内通票：\n");
        for (Map<String, Object> pass : passes) {
            sb.append("- 核销码 ").append(pass.get("code")).append("｜")
                    .append(pass.get("title")).append("｜合计 ¥").append(pass.get("totalPrice"))
                    .append("｜").append(pass.get("payStatusLabel"))
                    .append("｜状态 ").append(pass.get("statusLabel")).append('\n');
        }
        return sb.toString();
    }

    // ─────────────────────────── 解析与文案 ───────────────────────────

    /** 「观光车×2,莲花灯」→ [SC-001×2, SC-005×1]；认不出来的项直接丢弃（由调用方提示） */
    List<SecondaryGateway.ItemQty> parse(String items) {
        if (items == null || items.isBlank()) {
            return List.of();
        }
        Map<String, Integer> merged = new LinkedHashMap<>();
        for (String token : items.split("[,，、;；/]")) {
            String name = token.strip();
            if (name.isEmpty()) {
                continue;
            }
            int qty = 1;
            Matcher m = QTY.matcher(name);
            if (m.find()) {
                try {
                    qty = Math.max(1, Integer.parseInt(m.group(1)));
                } catch (NumberFormatException ignored) {
                    qty = 1;
                }
                name = name.substring(0, m.start()).strip();
            }
            SecondaryGateway.Item item = match(name);
            if (item == null) {
                continue;
            }
            merged.merge(item.itemId(), qty, Integer::sum);
        }
        List<SecondaryGateway.ItemQty> request = new ArrayList<>();
        merged.forEach((id, qty) -> request.add(new SecondaryGateway.ItemQty(id, Math.min(10, qty))));
        return request;
    }

    /** 「项目简称 → 项目 id」：游客和模型都不会说全称（「停车」「讲解器」「莲花灯」） */
    private static final java.util.Map<String, String> ALIASES = new java.util.LinkedHashMap<>();

    static {
        ALIASES.put("停车", "SC-006");
        ALIASES.put("车票", "SC-006");
        ALIASES.put("观光车", "SC-001");
        ALIASES.put("游园车", "SC-001");
        ALIASES.put("通票", "SC-001");
        ALIASES.put("索道", "SC-002");
        ALIASES.put("缆车", "SC-002");
        ALIASES.put("讲解器", "SC-003");
        ALIASES.put("讲解", "SC-003");
        ALIASES.put("导览器", "SC-003");
        ALIASES.put("素斋", "SC-004");
        ALIASES.put("斋饭", "SC-004");
        ALIASES.put("套餐", "SC-004");
        ALIASES.put("莲花灯", "SC-005");
        ALIASES.put("祈福", "SC-005");
    }

    private SecondaryGateway.Item match(String name) {
        // 1) 简称表优先：「停车券」→ 停车场小车当日、「莲花灯」→ 祈福莲花灯
        for (java.util.Map.Entry<String, String> alias : ALIASES.entrySet()) {
            if (name.contains(alias.getKey())) {
                return gateway.items().stream()
                        .filter(item -> item.itemId().equals(alias.getValue()))
                        .findFirst().orElse(null);
            }
        }
        // 2) 全称/包含关系兜底
        for (SecondaryGateway.Item item : gateway.items()) {
            String itemName = item.name();
            if (name.contains(itemName) || itemName.contains(name)) {
                return item;
            }
        }
        return null;
    }

    private String names() {
        return gateway.items().stream().map(SecondaryGateway.Item::name)
                .reduce((a, b) -> a + "、" + b).orElse("");
    }

    static String describe(List<SecondaryGateway.Line> lines) {
        List<String> parts = new ArrayList<>();
        for (SecondaryGateway.Line line : lines) {
            parts.add(line.name() + " × " + line.qty());
        }
        return String.join("、", parts);
    }

    private static String linesJson(List<SecondaryGateway.Line> lines) {
        StringBuilder sb = new StringBuilder();
        for (SecondaryGateway.Line line : lines) {
            if (!sb.isEmpty()) {
                sb.append('|');
            }
            sb.append(line.itemId()).append(':').append(line.qty());
        }
        return sb.toString();
    }
}