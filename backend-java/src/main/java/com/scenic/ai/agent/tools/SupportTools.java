package com.scenic.ai.agent.tools;

import com.scenic.ai.support.SupportService;
import com.scenic.ai.demo.DemoTimes;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 投诉与失物招领工具（方案 §6.4）。
 *
 * <p><b>为什么这两件事必须是工具，而不能靠模型「话说得好听」：</b>
 * 投诉和失物是景区里唯一两类「答错了比不答更糟」的求助 ——
 * <ul>
 *   <li>投诉要让游客拿到<b>受理单号</b>和<b>回复时限</b>。模型顺口说「我们会尽快处理」
 *       是零成本的承诺，游客事后无从追查；有单号、有 24 小时承诺，才算受理；</li>
 *   <li>失物要让游客知道<b>去哪认领、要报什么要素、多久有回音</b>。
 *       这一点最要紧：失物处、监控室、保洁清场是三条不同的线，
 *       模型凭空编一个「失物招领处在大门口」会把游客支去错的地方。</li>
 * </ul>
 *
 * <p>所以两个工具都只做三件事：<b>收要素 → 给单号 → 给下一步</b>，
 * 不负责「安慰」，也不负责「猜结果」。
 */
@Component
@Slf4j
public class SupportTools {

    private final SupportService support;

    public SupportTools(SupportService support) {
        this.support = support;
    }

    @Tool("提交投诉受理单。游客抱怨排队太久、服务态度、商家宰客、设施损坏、卫生问题时调用。"
            + "提交后会拿到受理单号和承诺回复时间；不要自己编造单号，也不要只说「会尽快处理」。")
    public String submitComplaint(
            @ToolMemoryId String memoryKey,
            @P("投诉对象或事项，一句话，例如：梵宫素斋馆排队一小时") String issue,
            @P("详细情况：时间、地点、经过，尽量用游客原话") String detail,
            @P("联系方式，可省略（游客没提供就不要追问）") String contact) {

        String key = TicketBookingTools.customerKey(memoryKey);
        SupportService.Ticket ticket = support.submit(SupportService.TYPE_COMPLAINT, key,
                issue, detail, "", contact);
        String text = "已受理你的投诉，受理单号 %s，%s 前会有人联系你核实处理。"
                .formatted(ticket.ticketId(), prettyDue(ticket.dueAt()))
                + "如果方便，补充一下发生的时间地点，处理会更快。";
        log.info("[TOOL] submitComplaint({}) -> {}", key, ticket.ticketId());
        return ToolCards.withCard(text, "support_ticket", card(ticket, List.of(
                "已受理，工单已流转到景区客服",
                "24 小时内电话或短信回复核实结果",
                "凭单号可在「我的」里查进度")));
    }

    @Tool("登记失物（手机、证件、包、儿童走失等）。游客说东西丢了、孩子走散了时调用。"
            + "登记后会拿到登记号和下一步去哪找；请如实说明认领流程，不要编造失物处位置。")
    public String reportLostItem(
            @ToolMemoryId String memoryKey,
            @P("丢了什么，例如：黑色双肩包 / 儿童（6 岁男孩，红色外套）") String itemName,
            @P("大概在哪里丢的 / 走散了，例如：梵宫二层出口、九龙灌浴看台") String lostPlace,
            @P("能帮助辨认的特征：颜色、品牌、挂件、孩子衣着等") String features,
            @P("联系方式，可省略") String contact) {

        String key = TicketBookingTools.customerKey(memoryKey);
        String place = lostPlace == null ? "" : lostPlace.strip();
        String detail = (features == null ? "" : features.strip());
        SupportService.Ticket ticket = support.submit(SupportService.TYPE_LOST, key,
                itemName, detail, place, contact);
        String text = "已登记失物，登记号 %s，%s 前会有结果。"
                .formatted(ticket.ticketId(), prettyDue(ticket.dueAt()))
                + (place.isEmpty() ? "" : "丢失地点记的是「" + place + "」，")
                + "下一步：① 就近找景区工作人员或到游客中心失物招领窗口报登记号；"
                + "② 如果是证件/手机，建议同时联系你入住的地方；"
                + "③ 找孩子请立刻在现场找穿制服的工作人员，我们这边同步登记。";
        log.info("[TOOL] reportLostItem({}) -> {} place={}", key, ticket.ticketId(), place);
        return ToolCards.withCard(text, "support_ticket", card(ticket, List.of(
                "已登记，信息同步到失物招领与保洁/安保",
                "2 小时内反馈是否捡到",
                "认领时报登记号 + 说明特征")));
    }

    @Tool("查询游客自己提交过的投诉与失物登记单（含单号、状态、承诺回复时间）。"
            + "游客问「我的投诉怎么样了」「刚才登记的失物」时调用。")
    public String listMySupportRequests(@ToolMemoryId String memoryKey) {
        String key = TicketBookingTools.customerKey(memoryKey);
        List<SupportService.Ticket> tickets = support.list(key);
        if (tickets.isEmpty()) {
            return "你名下还没有投诉或失物登记。需要的话告诉我发生了什么，我帮你登记。";
        }
        StringBuilder sb = new StringBuilder("你提交过的服务单：\n");
        for (SupportService.Ticket t : tickets) {
            sb.append("- ").append(t.ticketId()).append("｜")
                    .append(SupportService.typeLabel(t.type())).append("｜")
                    .append(t.title()).append("｜")
                    .append(SupportService.statusLabel(t.status())).append("｜")
                    .append("承诺 ").append(prettyDue(t.dueAt())).append(" 前回复\n");
        }
        return sb.toString();
    }

    /** 卡片字段与「我的」页共用一份定义，避免两端各写一套（同 DemoCards 的理由） */
    public static Map<String, Object> card(SupportService.Ticket ticket, List<String> steps) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ticketId", ticket.ticketId());
        data.put("type", ticket.type());
        data.put("typeLabel", SupportService.typeLabel(ticket.type()));
        data.put("title", ticket.title());
        data.put("detail", ticket.detail());
        data.put("place", ticket.place());
        data.put("status", ticket.status());
        data.put("statusLabel", SupportService.statusLabel(ticket.status()));
        data.put("createdAt", ticket.createdAt());
        data.put("dueAt", ticket.dueAt());
        data.put("dueAtMs", DemoTimes.epochMs(ticket.dueAt()));
        data.put("steps", new ArrayList<>(steps));
        return data;
    }

    /** 「2026-12-12 15:03」→「明天 15:03 / 今天 15:03 / 12-12 15:03」，游客读起来才有时间感 */
    static String prettyDue(String dueAt) {
        if (dueAt == null || dueAt.length() < 16) {
            return "";
        }
        String date = dueAt.substring(0, 10);
        String time = dueAt.substring(11, 16);
        String today = DemoTimes.now().toLocalDate().toString();
        String tomorrow = DemoTimes.now().toLocalDate().plusDays(1).toString();
        if (date.equals(today)) {
            return "今天 " + time;
        }
        if (date.equals(tomorrow)) {
            return "明天 " + time;
        }
        return dueAt.substring(5, 16);
    }
}