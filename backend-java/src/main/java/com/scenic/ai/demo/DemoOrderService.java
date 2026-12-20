package com.scenic.ai.demo;

import com.scenic.ai.integration.DiningGateway;
import com.scenic.ai.integration.SecondaryGateway;
import com.scenic.ai.integration.TicketGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 演示订单编排层：把「票务/餐饮网关」和「支付状态机」拼成前端要的一张订单视图。
 *
 * <p><b>为什么要有这一层：</b>
 * 网关是外部系统的接缝，它只认 {@code Order / Reservation}；支付状态在
 * {@link DemoPaymentService}。前端要的是「这张票多少钱、付了没、还有多久过期」，
 * 这个拼装如果散在 Controller 和 Tool 里，两边迟早写出不一致的字段名。
 *
 * <p><b>超时关单为什么是两套机制：</b>
 * 定时扫描（每 30 秒）负责兜底，保证没人访问时资源也会释放；
 * 读取时惰性校验负责「用户一刷新就看到已关闭」，不用等下一次扫描。
 * 只靠定时会有最长 30 秒的过期窗口，只靠惰性则永远不会释放没人再看的订单。
 *
 * <p><b>为什么餐厅预约没有支付：</b>
 * 餐厅预约本身不收费（餐费到店结），硬给它造一个「定金」只会让演示失真。
 * 所以支付链路只挂在门票上；预约仍然保留「取消即释放座位」。
 */
@Service
@Slf4j
public class DemoOrderService {

    /** 支付窗口未关闭时的自动关单扫描间隔 */
    private static final long SWEEP_INTERVAL_MS = 30_000L;

    /** 卡片按钮（REST）的游客话术：不出现「预览单 / 归属 / 令牌」这类工程词 */
    private static final String NOT_FOUND =
            "这个订单找不到了，可能已经过期了，我帮你重新弄一个吧。";
    private static final String CANCELLED_ORDER =
            "这个订单已经取消了，要不要重新下一单？";
    private static final String EXPIRED_ORDER =
            "这个订单已经过期了，我帮你重新弄一个吧。";

    private final TicketGateway ticketGateway;
    private final DiningGateway diningGateway;
    private final SecondaryGateway secondaryGateway;
    private final DemoPaymentService payments;
    private final DemoPreviewService previews;

    /**
     * 生产构造器（方案 §6.3 S-01 起多一个二消网关）。
     *
     * <p>必须显式标 {@code @Autowired}：本类另有一个给单测用的四参构造器，
     * 不标的话 Spring 看到两个候选会直接启动失败。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public DemoOrderService(TicketGateway ticketGateway,
                            DiningGateway diningGateway,
                            SecondaryGateway secondaryGateway,
                            DemoPaymentService payments,
                            DemoPreviewService previews) {
        this.ticketGateway = ticketGateway;
        this.diningGateway = diningGateway;
        this.secondaryGateway = secondaryGateway;
        this.payments = payments;
        this.previews = previews;
    }

    /**
     * 单测便捷构造器：二消网关用内存实现顶上。
     *
     * <p>为什么保留它而不是让测试也去装配五个依赖：绝大多数用例关心的是
     * 「门票/餐厅的确认与幂等」，二消只是同一层里的第三个分支；
     * 每个用例都多 new 一个 Mock 只会让测试更难读，而不会覆盖更多东西。
     */
    public DemoOrderService(TicketGateway ticketGateway,
                            DiningGateway diningGateway,
                            DemoPaymentService payments,
                            DemoPreviewService previews) {
        this(ticketGateway, diningGateway,
                new com.scenic.ai.integration.mock.MockSecondaryGateway(), payments, previews);
    }

    /**
     * 确认结果：REST 确认接口与（将来的）其它出口共用。
     *
     * <p>为什么把「卡片 + 一句话话术」放在一起返回：卡片是给前端渲染的、
     * 话术是给人读的，两者必须描述同一件事（同一个订单号、同一个金额）。
     * 分开生成就会出现「卡里是 TO20261210-0012，气泡里写 TO20261210-0011」。
     *
     * @param repeated true = 这张单之前已经确认过，本次是幂等返回（没有重复下单）
     */
    public record Confirmation(String type, String cardType, String orderRef,
                               Map<String, Object> card, boolean repeated, String message) {}

    // ─────────────────────────── 查询 ───────────────────────────

    /** 门票订单视图（含支付状态）。 */
    public List<Map<String, Object>> listTickets(String customerKey) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (TicketGateway.Order order : ticketGateway.listOrders(customerKey)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "ticket");
            item.put("orderId", order.orderId());
            item.put("title", typeLabel(order.visitorType()) + " × " + order.count());
            item.put("visitorType", typeLabel(order.visitorType()));
            item.put("count", order.count());
            item.put("visitDate", order.visitDate().toString());
            item.put("amount", order.totalPrice());
            item.put("totalPrice", order.totalPrice());
            item.put("status", order.status());
            item.put("createdAt", order.createdAt());

            DemoPaymentService.PayState pay = payState(order.orderId());
            if ("CANCELLED".equals(order.status())) {
                // 订单已取消时，支付窗口同步显示为关闭/已退，避免前端出现「已取消但待支付」
                item.put("payStatus", pay == null ? DemoPaymentService.CLOSED : pay.payStatus());
                item.put("payStatusLabel", payLabel(pay == null ? DemoPaymentService.CLOSED : pay.payStatus()));
            } else if (order.totalPrice() <= 0) {
                item.put("payStatus", "FREE");
                item.put("payStatusLabel", "免票");
            } else if (pay == null) {
                item.put("payStatus", DemoPaymentService.UNPAID);
                item.put("payStatusLabel", payLabel(DemoPaymentService.UNPAID));
            } else {
                item.put("payStatus", pay.payStatus());
                item.put("payStatusLabel", payLabel(pay.payStatus()));
                item.put("expireAt", pay.expireAt());
                // 2026-12-11（方案 §8.3 #5）：订单页倒计时同样只用绝对时刻
                item.put("expireAtMs", DemoTimes.epochMs(pay.expireAt()));
                item.put("paymentId", pay.paymentId());
            }
            items.add(item);
        }
        return items;
    }

    /**
     * 园内二消通票视图（一码通）。
     *
     * <p>为什么和门票放在同一个列表接口里返回：游客心里的「我的订单」只有一栏，
     * 他不会去分辨「这是票务系统还是二消中台」。分成两个接口、两个页面，
     * 表现就是「聊天里说买了观光车票，订单页里找不到」。
     */
    public List<Map<String, Object>> listPasses(String customerKey) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (SecondaryGateway.Pass pass : secondaryGateway.listPasses(customerKey)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "pass");
            item.put("passId", pass.passId());
            item.put("code", pass.code());
            item.put("title", "园内通票 · " + pass.lines().size() + " 项");
            item.put("lineText", pass.lines().stream()
                    .map(l -> l.name() + " × " + l.qty())
                    .reduce((a, b) -> a + "、" + b).orElse(""));
            item.put("totalPrice", pass.totalPrice());
            item.put("status", pass.status());
            item.put("statusLabel", "CANCELLED".equals(pass.status()) ? "已取消" : "待核销");
            item.put("validUntil", pass.validUntil());
            item.put("validUntilMs", DemoTimes.epochMs(pass.validUntil()));
            item.put("createdAt", pass.createdAt());

            DemoPaymentService.PayState pay = pass.totalPrice() <= 0 ? null : payState(pass.passId());
            if ("CANCELLED".equals(pass.status())) {
                item.put("payStatus", pay == null ? DemoPaymentService.CLOSED : pay.payStatus());
                item.put("payStatusLabel", payLabel(pay == null ? DemoPaymentService.CLOSED : pay.payStatus()));
            } else if (pay == null) {
                item.put("payStatus", "FREE");
                item.put("payStatusLabel", "免支付");
            } else {
                item.put("payStatus", pay.payStatus());
                item.put("payStatusLabel", payLabel(pay.payStatus()));
                item.put("expireAt", pay.expireAt());
                item.put("expireAtMs", DemoTimes.epochMs(pay.expireAt()));
                item.put("paymentId", pay.paymentId());
            }
            items.add(item);
        }
        return items;
    }

    /** 餐厅预约视图（免费，没有支付字段）。 */
    public List<Map<String, Object>> listReservations(String customerKey) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (DiningGateway.Reservation r : diningGateway.listReservations(customerKey)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "reservation");
            item.put("reservationId", r.reservationId());
            item.put("title", r.restaurantName() + " · " + r.date() + " " + r.time());
            item.put("restaurantName", r.restaurantName());
            item.put("date", r.date().toString());
            item.put("time", r.time());
            item.put("partySize", r.partySize());
            item.put("status", r.status());
            item.put("createdAt", r.createdAt());
            item.put("payStatus", "FREE");
            item.put("payStatusLabel", "免预付");
            items.add(item);
        }
        return items;
    }

    /** 待支付的门票订单。 */
    public List<Map<String, Object>> listUnpaid(String customerKey) {
        return listTickets(customerKey).stream()
                .filter(i -> "CONFIRMED".equals(i.get("status")))
                .filter(i -> DemoPaymentService.UNPAID.equals(i.get("payStatus")))
                .toList();
    }

    /** 订单的支付窗口；未支付且已超时则在这里顺手关单。 */
    public DemoPaymentService.PayState payState(String orderId) {
        Optional<DemoPaymentService.PayState> found = payments.stateOf(orderId);
        if (found.isEmpty()) {
            return null;
        }
        DemoPaymentService.PayState state = found.get();
        if (DemoPaymentService.UNPAID.equals(state.payStatus()) && payments.isExpired(state)) {
            payments.close(orderId, "支付超时");
            release(orderId, "支付超时，订单已自动关闭");
            return payments.stateOf(orderId).orElse(state);
        }
        return state;
    }

    // ─────────────────────────── 支付 ───────────────────────────

    /**
     * 打开支付窗口（出票成功后由工具调用）。
     *
     * <p>金额为 0 的订单（儿童免票、军人免票）不打开窗口 —— 否则演示里会出现
     * 「免票订单还要支付 0 元」这种一眼假的流程。
     */
    public DemoPaymentService.PayState openPaymentWindow(String orderId, String customerKey,
                                                         int amount, String subject) {
        if (amount <= 0) {
            return null;
        }
        return payments.open(orderId, customerKey, amount, subject);
    }

    /**
     * 发起一次支付（前端「去支付」或 Agent 的 payOrder 工具）。
     *
     * <p><b>可支付对象有两类</b>：门票订单、园内二消通票（一码通）。
     * 这里先按门票找，找不到再按通票找 —— 不用前端传「我这是哪一类」，
     * 因为传了也只是把服务端已经知道的事再声明一遍，还会多一个不一致的机会。
     *
     * @throws IllegalStateException 订单已取消 / 已支付 / 窗口已关闭
     */
    public DemoPaymentService.Payment preparePayment(String orderId, String customerKey) {
        Optional<TicketGateway.Order> ticket = ticketGateway.findOrder(orderId);
        if (ticket.isPresent()) {
            return prepareTicketPayment(ticket.get(), customerKey);
        }

        SecondaryGateway.Pass pass = secondaryGateway.findPass(orderId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "只支持门票与园内通票支付，没有找到订单：" + orderId));
        if (customerKey == null || !customerKey.equals(pass.customerKey())) {
            throw new IllegalStateException("无权操作该订单（归属不匹配）");
        }
        if ("CANCELLED".equals(pass.status())) {
            throw new IllegalStateException("这张通票已取消，无法支付");
        }
        if (pass.totalPrice() <= 0) {
            throw new IllegalStateException("这张通票不需要支付");
        }
        openPaymentWindow(pass.passId(), customerKey, pass.totalPrice(),
                "园内通票（" + pass.lines().size() + " 项）");
        DemoPaymentService.PayState state = payState(pass.passId());
        if (state != null && DemoPaymentService.CLOSED.equals(state.payStatus())) {
            throw new IllegalStateException("支付窗口已结束，订单已关闭，请重新下单");
        }
        return payments.prepare(pass.passId())
                .orElseThrow(() -> new IllegalStateException("支付窗口不存在，请重新下单"));
    }

    /** 门票订单的支付发起（与改造前完全一致，只是被抽出来复用） */
    private DemoPaymentService.Payment prepareTicketPayment(TicketGateway.Order order,
                                                            String customerKey) {
        if (customerKey == null || !customerKey.equals(order.customerKey())) {
            throw new IllegalStateException("无权操作该订单（归属不匹配）");
        }
        if ("CANCELLED".equals(order.status())) {
            throw new IllegalStateException("订单已取消，无法支付");
        }
        if (order.totalPrice() <= 0) {
            throw new IllegalStateException("该订单是免票订单，不需要支付");
        }

        openPaymentWindow(order.orderId(), customerKey, order.totalPrice(), subjectOf(order));
        DemoPaymentService.PayState state = payState(order.orderId());
        if (state != null && DemoPaymentService.CLOSED.equals(state.payStatus())) {
            throw new IllegalStateException("支付窗口已结束，订单已关闭，请重新下单");
        }
        return payments.prepare(order.orderId())
                .orElseThrow(() -> new IllegalStateException("支付窗口不存在，请重新下单"));
    }

    // ─────────────────────────── 取消 ───────────────────────────

    /**
     * 取消订单：先关支付窗口，再退票/退座。
     *
     * <p>顺序不能反：如果先退票再关支付窗口，中间那几毫秒里前端仍能发起支付，
     * 于是「票已经退了但支付还成功」。
     */
    public Map<String, Object> cancel(String orderId, String customerKey, String reason) {
        String why = reason == null || reason.isBlank() ? "游客主动取消" : reason;
        Optional<TicketGateway.Order> ticket = ticketGateway.findOrder(orderId);
        if (ticket.isPresent()) {
            TicketGateway.Order order = ticket.get();
            if (!customerKey.equals(order.customerKey())) {
                throw new IllegalStateException("无权取消该订单（归属不匹配）");
            }
            payments.close(orderId, why);
            TicketGateway.Order cancelled = "CANCELLED".equals(order.status())
                    ? order : ticketGateway.cancel(orderId, customerKey, why);
            return listTickets(customerKey).stream()
                    .filter(i -> orderId.equals(i.get("orderId")))
                    .findFirst()
                    .orElseGet(() -> Map.of("orderId", cancelled.orderId(), "status", cancelled.status()));
        }

        Optional<DiningGateway.Reservation> reservation = diningGateway.findReservation(orderId);
        if (reservation.isPresent()) {
            if (!customerKey.equals(reservation.get().customerKey())) {
                throw new IllegalStateException("无权取消该预约（归属不匹配）");
            }
            DiningGateway.Reservation cancelled = "CANCELLED".equals(reservation.get().status())
                    ? reservation.get() : diningGateway.cancel(orderId, customerKey, why);
            return Map.of("reservationId", cancelled.reservationId(),
                    "status", cancelled.status(), "type", "reservation");
        }

        // 园内二消通票：先关支付窗口，再作废核销码（顺序与门票一致，理由见方法注释）
        Optional<SecondaryGateway.Pass> pass = secondaryGateway.findPass(orderId);
        if (pass.isPresent()) {
            SecondaryGateway.Pass found = pass.get();
            if (customerKey == null || !customerKey.equals(found.customerKey())) {
                throw new IllegalStateException("无权取消该通票（归属不匹配）");
            }
            payments.close(orderId, why);
            SecondaryGateway.Pass cancelled = "CANCELLED".equals(found.status())
                    ? found : secondaryGateway.cancel(orderId, customerKey, why);
            return listPasses(customerKey).stream()
                    .filter(i -> orderId.equals(i.get("passId")))
                    .findFirst()
                    .orElseGet(() -> Map.of("passId", cancelled.passId(), "status", cancelled.status()));
        }

        throw new IllegalArgumentException("订单或预约不存在：" + orderId);
    }

    // ─────────────────── 待确认单 → 订单（卡片按钮直连，方案 §4.2） ───────────────────

    /**
     * 确认一张待确认单 —— 门票还是餐厅由单子自己的 {@code type} 决定。
     *
     * <p><b>为什么确认按钮不该走 LLM：</b>点「确认预订」却要走一次完整模型推理
     * （实测 5~10 秒），而预览单里日期、票种、人数、总价全都已经算好了，
     * 这一步压根不需要模型决策。直连 REST 后是 200 毫秒级，观众直接感知为「这系统好快」。
     * 模型路径（{@code confirmTicketOrder} 工具）保留作兜底：游客直接说「确认」时仍走 Agent。
     *
     * <p><b>为什么不传 expectedType：</b>调用方只有 previewId，单子的类型就是它自己的字段；
     * 让前端再传一个「我认为它是门票单」既没有校验价值（值都是它自己填的），
     * 又多一个会不一致的入参。
     *
     * @throws IllegalArgumentException 单子不存在 / 不属于这个身份（两者对游客说同一句话）
     * @throws IllegalStateException    已取消 / 已过期
     */
    public Confirmation confirm(String previewId, String customerKey) {
        DemoPreviewService.Preview preview = previewForAction(previewId, customerKey);
        return switch (preview.type()) {
            case DemoPreviewService.TYPE_TICKET -> confirmTicket(preview);
            case DemoPreviewService.TYPE_DINING -> confirmDining(preview);
            case DemoPreviewService.TYPE_SECONDARY -> confirmSecondary(preview);
            default -> throw new IllegalStateException(NOT_FOUND);
        };
    }

    /**
     * 确认门票单：出票 → 标记已确认 → 打开支付窗口。
     *
     * <p>幂等：已确认的单子直接从网关按 {@code orderRef} 取回订单并返回同构卡片，
     * 不再调 {@code book}。网关自己也有 quoteId 幂等兜底，两层都挡住「重复出票」。
     */
    public Confirmation confirmTicket(DemoPreviewService.Preview preview) {
        String key = preview.customerKey();
        if (DemoPreviewService.STATUS_CONFIRMED.equals(preview.status())) {
            return repeatConfirmTicket(preview);
        }

        TicketGateway.Order order = ticketGateway.book(new TicketGateway.BookRequest(
                preview.payload().get("quoteId"), key, null, null));
        previews.markConfirmed(preview.previewId(), order.orderId());

        // 出票只是「锁定并占位」，钱还没收。真正收款在这一步打开 15 分钟支付窗口，
        // 卡片上直接给「去支付」按钮 —— 这样 Agent/按钮都不会替游客扣钱。
        DemoPaymentService.PayState pay = openPaymentWindow(order.orderId(), key,
                order.totalPrice(), subjectOf(order));

        String message = order.totalPrice() <= 0
                ? "出票成功！订单号 %s，%s × %d，游玩日期 %s，免票入园，凭订单号进。"
                .formatted(order.orderId(), typeLabel(order.visitorType()), order.count(),
                        order.visitDate())
                : "出票成功！订单号 %s，%s × %d，游玩日期 %s，合计 ¥%d，请在 15 分钟内完成支付。"
                .formatted(order.orderId(), typeLabel(order.visitorType()), order.count(),
                        order.visitDate(), order.totalPrice());

        log.info("[DEMO-ORDER] 从待确认单 {} 出票 -> {} pay={}", preview.previewId(),
                order.orderId(), pay == null ? "FREE" : pay.payStatus());
        return new Confirmation(DemoPreviewService.TYPE_TICKET, "ticket_order", order.orderId(),
                DemoCards.ticketOrderCard(order, preview.previewId(), pay), false, message);
    }

    /** 确认餐厅预约：落单 → 标记已确认（餐厅不收费，所以没有支付窗口）。 */
    public Confirmation confirmDining(DemoPreviewService.Preview preview) {
        String key = preview.customerKey();
        if (DemoPreviewService.STATUS_CONFIRMED.equals(preview.status())) {
            return repeatConfirmDining(preview);
        }

        DiningGateway.Reservation reservation = diningGateway.reserve(
                new DiningGateway.ReserveRequest(preview.payload().get("holdId"), key, null, null));
        previews.markConfirmed(preview.previewId(), reservation.reservationId());

        String message = "预约成功！%s，%s %s，%s 位，到店报预约号就行。".formatted(
                reservation.restaurantName(), reservation.date(), reservation.time(),
                reservation.partySize());
        log.info("[DEMO-ORDER] 从待确认单 {} 落单 -> {}", preview.previewId(),
                reservation.reservationId());
        return new Confirmation(DemoPreviewService.TYPE_DINING, "dining_reservation",
                reservation.reservationId(),
                DemoCards.reservationCard(reservation, preview.previewId()), false, message);
    }

    /**
     * 确认二消合单：出一个**一码通**，并打开支付窗口（合单一次付清）。
     *
     * <p>与门票的差别只有一句：门票是「一个订单对应一个入园凭证」，
     * 这里是「一个码对应 N 个项目」—— 所以支付窗口挂在 passId 上，
     * 后续 {@link #preparePayment} 要能把它当成可支付对象认出来。
     */
    public Confirmation confirmSecondary(DemoPreviewService.Preview preview) {
        String key = preview.customerKey();
        if (DemoPreviewService.STATUS_CONFIRMED.equals(preview.status())) {
            return repeatConfirmSecondary(preview);
        }

        SecondaryGateway.Pass pass = secondaryGateway.book(
                preview.payload().get("quoteId"), key);
        previews.markConfirmed(preview.previewId(), pass.passId());

        DemoPaymentService.PayState pay = openPaymentWindow(pass.passId(), key, pass.totalPrice(),
                "园内通票（" + pass.lines().size() + " 项）");

        String message = pass.totalPrice() <= 0
                ? "一码通出单成功！核销码 %s，共 %d 项，今天 23:59 前有效。"
                .formatted(pass.code(), pass.lines().size())
                : "一码通出单成功！核销码 %s，共 %d 项，合计 ¥%d，请先在 15 分钟内完成支付；"
                .formatted(pass.code(), pass.lines().size(), pass.totalPrice())
                + "付完后把这一张码出示给观光车、讲解器、素斋各处的工作人员就行。";

        log.info("[DEMO-ORDER] 从二消合单 {} 出码 -> {} code={} pay={}", preview.previewId(),
                pass.passId(), pass.code(), pay == null ? "FREE" : pay.payStatus());
        return new Confirmation(DemoPreviewService.TYPE_SECONDARY, "secondary_pass", pass.passId(),
                DemoCards.secondaryPassCard(pass, preview.previewId(), pay), false, message);
    }

    /** 幂等返回：已出过码的二消合单，按 orderRef 取回通票 */
    private Confirmation repeatConfirmSecondary(DemoPreviewService.Preview preview) {
        SecondaryGateway.Pass pass = secondaryGateway.findPass(preview.orderRef())
                .orElseThrow(() -> new IllegalStateException(
                        "这张合单已经出过码了（" + preview.orderRef() + "），请到订单页查看核销码。"));
        DemoPaymentService.PayState pay = pass.totalPrice() <= 0 ? null : payState(pass.passId());
        log.info("[DEMO-ORDER] 二消合单 {} 已出过码，幂等返回 {}", preview.previewId(), pass.passId());
        return new Confirmation(DemoPreviewService.TYPE_SECONDARY, "secondary_pass", pass.passId(),
                DemoCards.secondaryPassCard(pass, preview.previewId(), pay), true,
                "这张合单已经出过码了：" + pass.code() + "，没有重复出单。");
    }

    /**
     * 取消待确认单（只允许 {@code PREVIEW} 状态）。
     *
     * <p>已出票的单子不在这里取消：那张单对应真实订单，要走 {@link #cancel} ——
     * 它得先关支付窗口再退票。在待确认阶段「取消」一个已出票订单，
     * 会出现「票退了但支付窗口还开着，几秒后支付成功」的不一致。
     *
     * @return {@code {previewId, status: CANCELLED}}
     */
    public Map<String, Object> cancelPreview(String previewId, String customerKey, String reason) {
        DemoPreviewService.Preview preview;
        try {
            preview = previews.get(previewId, customerKey);
        } catch (IllegalStateException notOwner) {
            // 与 confirm 一致：归属不符对游客说成「找不到」，不泄漏「这张单存在」
            throw new IllegalArgumentException(NOT_FOUND);
        }
        if (preview == null) {
            throw new IllegalArgumentException(NOT_FOUND);
        }
        if (DemoPreviewService.STATUS_CANCELLED.equals(preview.status())) {
            return cancelledPreview(preview.previewId());
        }
        if (!DemoPreviewService.STATUS_PREVIEW.equals(preview.status())) {
            throw new IllegalStateException(
                    "这个订单已经出票了，在待确认阶段取消不了；要取消的话去「订单」里点取消。");
        }
        previews.cancel(preview.previewId(), customerKey);
        log.info("[DEMO-ORDER] 取消待确认单 {} customer={} reason={}", previewId, customerKey,
                reason == null || reason.isBlank() ? "游客主动放弃" : reason);
        return cancelledPreview(preview.previewId());
    }

    private Map<String, Object> cancelledPreview(String previewId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("previewId", previewId);
        data.put("status", DemoPreviewService.STATUS_CANCELLED);
        return data;
    }

    /**
     * 取一张可以被「确认/取消」的单子，并把各种失败翻译成游客话术。
     *
     * <p>归属不符对外说成「找不到」：否则「这个订单存在但不是你的」本身就是信息泄漏。
     */
    private DemoPreviewService.Preview previewForAction(String previewId, String customerKey) {
        DemoPreviewService.Preview preview;
        try {
            preview = previews.get(previewId, customerKey);
        } catch (IllegalStateException notOwner) {
            throw new IllegalArgumentException(NOT_FOUND);
        }
        if (preview == null) {
            throw new IllegalArgumentException(NOT_FOUND);
        }
        if (DemoPreviewService.STATUS_CANCELLED.equals(preview.status())) {
            throw new IllegalStateException(CANCELLED_ORDER);
        }
        if (DemoPreviewService.STATUS_PREVIEW.equals(preview.status()) && previews.isExpired(preview)) {
            throw new IllegalStateException(EXPIRED_ORDER);
        }
        return preview;
    }

    /** 幂等返回：已确认过的门票单，从网关取回订单，不重复出票 */
    private Confirmation repeatConfirmTicket(DemoPreviewService.Preview preview) {
        TicketGateway.Order order = ticketGateway.findOrder(preview.orderRef())
                .orElseThrow(() -> new IllegalStateException(
                        "这张票已经出过了（订单号 " + preview.orderRef() + "），请到订单页查看。"));
        // 走过 payState 而不是直接读状态：超时未付的订单要顺手关单并显示「已关闭」，
        // 否则游客点一次「确认」会看到一张已过期却仍显示「待支付」的卡片
        DemoPaymentService.PayState pay = order.totalPrice() <= 0 ? null : payState(order.orderId());
        log.info("[DEMO-ORDER] 待确认单 {} 已出过票，幂等返回 {}", preview.previewId(), order.orderId());
        return new Confirmation(DemoPreviewService.TYPE_TICKET, "ticket_order", order.orderId(),
                DemoCards.ticketOrderCard(order, preview.previewId(), pay), true,
                "这张单已经出过票了：" + order.orderId() + "，没有重复下单。");
    }

    /** 幂等返回：已落单的餐厅预约 */
    private Confirmation repeatConfirmDining(DemoPreviewService.Preview preview) {
        DiningGateway.Reservation reservation = diningGateway.findReservation(preview.orderRef())
                .orElseThrow(() -> new IllegalStateException(
                        "这个预约已经落过单了（预约号 " + preview.orderRef() + "），请到订单页查看。"));
        log.info("[DEMO-ORDER] 待确认单 {} 已落过单，幂等返回 {}", preview.previewId(),
                reservation.reservationId());
        return new Confirmation(DemoPreviewService.TYPE_DINING, "dining_reservation",
                reservation.reservationId(),
                DemoCards.reservationCard(reservation, preview.previewId()), true,
                "这个预约已经落过单了：" + reservation.reservationId() + "，没有重复预约。");
    }

    // ─────────────────────────── 超时关单 ───────────────────────────

    /** 兜底扫描：没人访问时也要释放资源 */
    @Scheduled(fixedDelay = SWEEP_INTERVAL_MS)
    public void sweep() {
        List<String> closed = payments.sweep();
        for (String orderId : closed) {
            release(orderId, "支付超时，订单已自动关闭");
        }
        if (!closed.isEmpty()) {
            log.info("[DEMO-ORDER] 超时关单 {} 笔：{}", closed.size(), closed);
        }
    }

    /** 释放下游资源：门票退票、餐厅座位回滚。两类订单互斥，用 findOrder 判断类型。 */
    private void release(String orderId, String reason) {
        Optional<TicketGateway.Order> ticket = ticketGateway.findOrder(orderId);
        if (ticket.isPresent()) {
            if (!"CANCELLED".equals(ticket.get().status())) {
                try {
                    ticketGateway.cancel(orderId, ticket.get().customerKey(), reason);
                } catch (Exception e) {
                    // 关单失败只记日志：定时任务不能因为一笔失败就停掉整个扫描
                    log.warn("[DEMO-ORDER] 释放门票订单 {} 失败：{}", orderId, e.getMessage());
                }
            }
            return;
        }
        Optional<DiningGateway.Reservation> reservation = diningGateway.findReservation(orderId);
        if (reservation.isPresent() && !"CANCELLED".equals(reservation.get().status())) {
            try {
                diningGateway.cancel(orderId, reservation.get().customerKey(), reason);
            } catch (Exception e) {
                log.warn("[DEMO-ORDER] 释放餐厅预约 {} 失败：{}", orderId, e.getMessage());
            }
            return;
        }
        // 二消合单超时：作废核销码，别让游客在关单后还能拿码去核销
        Optional<SecondaryGateway.Pass> pass = secondaryGateway.findPass(orderId);
        if (pass.isPresent() && !"CANCELLED".equals(pass.get().status())) {
            try {
                secondaryGateway.cancel(orderId, pass.get().customerKey(), reason);
            } catch (Exception e) {
                log.warn("[DEMO-ORDER] 释放园内通票 {} 失败：{}", orderId, e.getMessage());
            }
        }
    }

    // ─────────────────────────── 工具 ───────────────────────────

    private String subjectOf(TicketGateway.Order order) {
        return typeLabel(order.visitorType()) + " × " + order.count() + " · " + order.visitDate();
    }

    public static String payLabel(String payStatus) {
        return switch (payStatus == null ? "" : payStatus) {
            case DemoPaymentService.PAID -> "已支付";
            case DemoPaymentService.CLOSED -> "已关闭";
            case DemoPaymentService.REFUNDED -> "已退款";
            case "FREE" -> "免票";
            default -> "待支付";
        };
    }

    public static String typeLabel(String visitorType) {
        return switch (visitorType == null ? "adult" : visitorType) {
            case "student" -> "学生票";
            case "senior" -> "老人票";
            case "child" -> "儿童票";
            case "military" -> "军人/残疾人票";
            default -> "成人票";
        };
    }
}