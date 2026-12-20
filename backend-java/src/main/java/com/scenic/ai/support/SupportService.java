package com.scenic.ai.support;

import com.scenic.ai.demo.DemoIdGenerator;
import com.scenic.ai.demo.DemoTimes;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 投诉与失物招领的受理台账（方案 §6.4：补「投诉 / 失物」两类高频求助技能）。
 *
 * <h3>为什么这两件事值得各给一个工具</h3>
 * 景区里最高频的两类「办不成的事」就是它们：
 * <ul>
 *   <li><b>投诉</b>：排队太久、某店宰客、设施坏了 —— 游客要的是「有人受理、有单号、
 *       知道多久回复」，而不是听模型说一句「很抱歉给您带来不便」；</li>
 *   <li><b>失物</b>：手机/证件/儿童走失 —— 游客要的是「登记要素、去哪认领、多久有回音」。
 *       这类求助有一个致命特点：<b>回答错了比不回答更糟</b>（比如把游客支到错的失物处）。</li>
 * </ul>
 * 所以两个工具都是「受理 + 给单号 + 给下一步」，而不是让模型自由发挥。
 *
 * <h3>为什么受理单要落在这里而不是直接回一句「已记录」</h3>
 * 「已记录」是模型最容易说、也最没有意义的承诺。有一张有单号、有到期时间、
 * 能被「我的」页查到的单子，才是「受理」这件事的最小可信证据。
 * 演示环境里这张单子存在内存；真实系统里它应该进工单系统（这里留了接缝）。
 */
@Service
@Slf4j
public class SupportService {

    /** 投诉受理 */
    public static final String TYPE_COMPLAINT = "COMPLAINT";
    /** 失物登记 */
    public static final String TYPE_LOST = "LOST";

    public static final String STATUS_ACCEPTED = "ACCEPTED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    /**
     * 一张受理单。
     *
     * @param title   一句话事项（投诉摘要 / 失物名称）
     * @param detail  详细描述
     * @param place   发生地点 / 丢失地点
     * @param dueAt   承诺回复时间（墙上时间）：投诉 24 小时，失物 2 小时
     */
    public record Ticket(String ticketId, String type, String customerKey, String title,
                         String detail, String place, String contact, String status,
                         String createdAt, String dueAt) {}

    private final ConcurrentHashMap<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final DemoIdGenerator idGenerator;

    @Autowired
    public SupportService(DemoIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
    }

    public SupportService() {
        this(new DemoIdGenerator());
    }

    /**
     * 受理一张单子。
     *
     * <p>投诉 24 小时内回复、失物 2 小时内 —— 失物是时间敏感的（保洁清场、监控回放有时效），
     * 把这两件事的承诺时间设成一样，本身就是对业务不熟。
     *
     * @param customerKey 归属键（游客登录后是 {@code user:{id}}，游客态是 {@code guest-xxx}）
     */
    public Ticket submit(String type, String customerKey, String title, String detail,
                         String place, String contact) {
        boolean lost = TYPE_LOST.equals(type);
        String prefix = lost ? "LF" : "TS";
        String ticketId = idGenerator.next(prefix);
        LocalDateTime now = DemoTimes.now();
        String dueAt = now.plusHours(lost ? 2 : 24).format(DemoTimes.TS);
        Ticket ticket = new Ticket(ticketId, type, customerKey,
                title == null || title.isBlank() ? (lost ? "失物登记" : "投诉受理") : title.strip(),
                detail == null ? "" : detail.strip(),
                place == null ? "" : place.strip(),
                contact == null ? "" : contact.strip(),
                STATUS_ACCEPTED, now.format(DemoTimes.TS), dueAt);
        tickets.put(ticketId, ticket);
        log.info("[SUPPORT] 受理 {} type={} customer={} title={}", ticketId, type, customerKey,
                ticket.title());
        return ticket;
    }

    public List<Ticket> list(String customerKey) {
        return tickets.values().stream()
                .filter(t -> customerKey != null && customerKey.equals(t.customerKey()))
                .sorted(Comparator.comparing(Ticket::createdAt).reversed())
                .toList();
    }

    public Optional<Ticket> find(String ticketId) {
        return Optional.ofNullable(tickets.get(ticketId));
    }

    /** 状态中文标签（卡片与话术共用一份，避免「已受理」和「受理中」两种说法并存） */
    public static String statusLabel(String status) {
        return switch (status == null ? "" : status) {
            case STATUS_CANCELLED -> "已撤销";
            default -> "已受理";
        };
    }

    public static String typeLabel(String type) {
        return TYPE_LOST.equals(type) ? "失物登记" : "投诉受理";
    }
}