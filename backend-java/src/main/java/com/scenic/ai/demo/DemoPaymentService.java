package com.scenic.ai.demo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 演示用的支付状态机。
 *
 * <p><b>为什么支付要单独一层，而不是塞进 {@code TicketGateway}：</b>
 * 票务系统的接口描述的是「询价 / 出票 / 退票」，
 * 支付是收单侧的事（微信支付、支付宝），两者的失败语义和幂等键都不一样。
 * 塞在一起会让 {@code HttpTicketGateway} 在对接真实票务系统时被迫实现一个它管不了的支付流程。
 * 所以支付状态留在演示层，网关保持干净 —— 这也让将来接真实支付时只换这一层。
 *
 * <p><b>状态设计：</b>
 * <ul>
 *   <li>订单侧 {@code payStatus}：{@code UNPAID → PAID}，或 {@code UNPAID → CLOSED}（超时/取消），
 *       {@code PAID → REFUNDED}（已支付后取消）；</li>
 *   <li>支付单侧 {@code status}：{@code PENDING → SUCCESS / FAILED / CANCELLED}。</li>
 * </ul>
 * 两者分开的好处是：支付失败不等于订单失败。游客可以换一次再付，
 * 订单仍然有效，直到 15 分钟窗口关闭。
 *
 * <p><b>并发：</b>单机内存态，用 {@code synchronized} 模拟数据库的条件更新（CAS）。
 * 多实例部署时必须换成 DB 的
 * {@code UPDATE ... WHERE status='PENDING'}，否则两台机器会各扣一次。
 *
 * <p><b>为什么刷新按钮不会重复扣款：</b> 同一个订单只要还有 PENDING 支付单就直接复用，
 * 不新建；{@code confirm} 对已终态的支付单是幂等的，重复调用原样返回。
 */
@Service
@Slf4j
public class DemoPaymentService {

    /** 订单侧支付状态 */
    public static final String UNPAID = "UNPAID";
    public static final String PAID = "PAID";
    public static final String CLOSED = "CLOSED";
    public static final String REFUNDED = "REFUNDED";

    /** 支付单状态 */
    public static final String PENDING = "PENDING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    public static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 一张支付单。
     *
     * @param expireAt 所属订单的支付截止时间（冗余一份，前端不用再查订单）
     */
    public record Payment(String paymentId, String orderId, String customerKey, int amount,
                          String subject, String status, String createdAt, String finishedAt,
                          String failReason, String expireAt) {

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("paymentId", paymentId);
            map.put("orderId", orderId);
            map.put("amount", amount);
            map.put("subject", subject);
            map.put("status", status);
            map.put("createdAt", createdAt);
            map.put("expireAt", expireAt);
            // 2026-12-11：同时给绝对时刻，前端倒计时不再依赖本机时钟（方案 §8.3 #5）
            map.put("expireAtMs", DemoTimes.epochMs(expireAt));
            if (finishedAt != null) {
                map.put("finishedAt", finishedAt);
            }
            if (failReason != null) {
                map.put("failReason", failReason);
            }
            return map;
        }
    }

    /** 订单侧支付窗口。customerKey/amount/subject 冗余保存，重试时不用再查订单。 */
    public record PayState(String orderId, String customerKey, int amount, String subject,
                           String payStatus, String expireAt, String paymentId) {
    }

    private final ConcurrentHashMap<String, Payment> payments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PayState> states = new ConcurrentHashMap<>();

    /** 支付单号与订单/预约共用全局序号（方案 §8.3 #2），不再自己数一套 */
    private final DemoIdGenerator idGenerator;

    private final int ttlMinutes;
    private final Supplier<LocalDateTime> clock;

    /**
     * 生产构造器。
     *
     * <p>必须显式标 {@code @Autowired}：这个类有两个构造函数（另一个是给测试换时钟的），
     * 不标的话 Spring 找不到唯一的候选，会直接以
     * 「No default constructor found」启动失败。
     */
    @Autowired
    public DemoPaymentService(@Value("${demo.preview.ttl-minutes:15}") int ttlMinutes,
                              DemoIdGenerator idGenerator) {
        this(ttlMinutes, idGenerator, LocalDateTime::now);
    }

    /** 测试用：把时钟换成可控的，才能验证超时关单而不用真的等 15 分钟 */
    DemoPaymentService(int ttlMinutes, Supplier<LocalDateTime> clock) {
        this(ttlMinutes, new DemoIdGenerator(), clock);
    }

    /** 测试用：只要一个 TTL，时钟用系统时钟（大量用例只需要「15 分钟窗口」这个前提） */
    DemoPaymentService(int ttlMinutes) {
        this(ttlMinutes, new DemoIdGenerator(), LocalDateTime::now);
    }

    DemoPaymentService(int ttlMinutes, DemoIdGenerator idGenerator, Supplier<LocalDateTime> clock) {
        this.ttlMinutes = ttlMinutes;
        this.idGenerator = idGenerator;
        this.clock = clock;
    }

    // ─────────────────────────── 写 ───────────────────────────

    /**
     * 打开支付窗口（出票成功后由工具调用）。
     *
     * <p>幂等：同一个订单重复调用不会重置截止时间，也不会多开一张支付单 ——
     * 否则模型重试一次就把游客的支付时间续上 15 分钟，等于免费延时。
     */
    public synchronized PayState open(String orderId, String customerKey, int amount, String subject) {
        PayState existing = states.get(orderId);
        if (existing != null) {
            return existing;
        }
        LocalDateTime now = clock.get();
        String expireAt = now.plusMinutes(ttlMinutes).format(TS);
        Payment payment = createPayment(orderId, customerKey, amount, subject, expireAt, now);
        PayState state = new PayState(orderId, customerKey, amount, subject, UNPAID, expireAt, payment.paymentId());
        states.put(orderId, state);
        payments.put(payment.paymentId(), payment);
        log.info("[DEMO-PAY] open order={} amount={} payment={} expireAt={}",
                orderId, amount, payment.paymentId(), expireAt);
        return state;
    }

    /**
     * 发起/复用一次支付尝试。
     *
     * @return 复用的或新建的 PENDING 支付单；订单不存在支付窗口时返回 empty
     * @throws IllegalStateException 窗口已关闭或已支付
     */
    public synchronized Optional<Payment> prepare(String orderId) {
        PayState state = states.get(orderId);
        if (state == null) {
            return Optional.empty();
        }
        if (PAID.equals(state.payStatus())) {
            throw new IllegalStateException("该订单已经支付完成，不需要重复支付");
        }
        if (!UNPAID.equals(state.payStatus())) {
            throw new IllegalStateException("该订单的支付窗口已关闭，请重新下单");
        }
        if (isExpired(state)) {
            closeInternal(state, "支付超时");
            throw new IllegalStateException("支付窗口已超时，订单已关闭，请重新下单");
        }
        Payment pending = pendingOf(orderId);
        if (pending != null) {
            return Optional.of(pending);
        }
        LocalDateTime now = clock.get();
        Payment payment = createPayment(state.orderId(), state.customerKey(), state.amount(),
                state.subject(), state.expireAt(), now);
        payments.put(payment.paymentId(), payment);
        states.put(orderId, new PayState(state.orderId(), state.customerKey(), state.amount(),
                state.subject(), state.payStatus(), state.expireAt(), payment.paymentId()));
        log.info("[DEMO-PAY] prepare order={} payment={}", orderId, payment.paymentId());
        return Optional.of(payment);
    }

    /**
     * 支付结果回调（演示环境是前端点按钮触发）。
     *
     * @param result {@code success} / {@code fail} / {@code cancel}
     * @return 该支付单的最新状态；对已终态的支付单是幂等的
     */
    public synchronized Payment confirm(String paymentId, String customerKey, String result) {
        Payment payment = payments.get(paymentId);
        if (payment == null) {
            throw new IllegalArgumentException("支付单不存在：" + paymentId);
        }
        if (customerKey == null || !customerKey.equals(payment.customerKey())) {
            throw new IllegalStateException("无权操作该支付单（归属不匹配）");
        }
        if (!PENDING.equals(payment.status())) {
            // 幂等：重复回调（前端重试、用户连点）直接返回已有结果，不再改状态
            return payment;
        }

        String now = clock.get().format(TS);
        String action = result == null ? "" : result.strip().toLowerCase();
        switch (action) {
            case "success" -> {
                PayState state = states.get(payment.orderId());
                if (state == null || !UNPAID.equals(state.payStatus()) || isExpired(state)) {
                    // 窗口已关闭却收到成功回调：不能把订单置为已支付，否则关单后还能「付成功」
                    Payment rejected = with(payment, CANCELLED, now, "支付窗口已关闭，本次支付未生效");
                    payments.put(paymentId, rejected);
                    log.warn("[DEMO-PAY] confirm {} 到达时窗口已关闭，已拒绝", paymentId);
                    return rejected;
                }
                Payment success = with(payment, SUCCESS, now, null);
                payments.put(paymentId, success);
                states.put(state.orderId(), new PayState(state.orderId(), state.customerKey(),
                        state.amount(), state.subject(), PAID, state.expireAt(), paymentId));
                // 同一订单若还有别的 PENDING（并发点了两次支付），一并置为取消
                for (Payment other : payments.values()) {
                    if (other.orderId().equals(state.orderId())
                            && !other.paymentId().equals(paymentId)
                            && PENDING.equals(other.status())) {
                        payments.put(other.paymentId(), with(other, CANCELLED, now, "订单已由另一笔支付完成"));
                    }
                }
                log.info("[DEMO-PAY] success order={} payment={}", state.orderId(), paymentId);
                return success;
            }
            case "fail" -> {
                Payment failed = with(payment, FAILED, now, "支付未成功，请重新发起");
                payments.put(paymentId, failed);
                log.info("[DEMO-PAY] fail order={} payment={}", payment.orderId(), paymentId);
                return failed;
            }
            case "cancel" -> {
                Payment cancelled = with(payment, CANCELLED, now, "游客取消了支付");
                payments.put(paymentId, cancelled);
                log.info("[DEMO-PAY] cancel order={} payment={}", payment.orderId(), paymentId);
                return cancelled;
            }
            default ->
                    throw new IllegalArgumentException("不支持的支付结果：" + result + "（只接受 success / fail / cancel）");
        }
    }

    /**
     * 关闭订单支付窗口（取消订单、超时关单）。
     *
     * <p>已支付的订单被取消时状态变成 {@code REFUNDED}，而不是 {@code CLOSED} ——
     * 两者的业务含义不同：一个是「没付过，关掉了」，一个是「付过了，退回去了」。
     */
    public synchronized Optional<PayState> close(String orderId, String reason) {
        PayState state = states.get(orderId);
        if (state == null) {
            return Optional.empty();
        }
        return Optional.of(closeInternal(state, reason));
    }

    /** 扫描所有超时未支付的订单，返回被关闭的 orderId 列表（由调用方去释放票/座位） */
    public synchronized List<String> sweep() {
        List<String> closed = new ArrayList<>();
        LocalDateTime now = clock.get();
        for (PayState state : new ArrayList<>(states.values())) {
            if (UNPAID.equals(state.payStatus()) && expired(state, now)) {
                closeInternal(state, "支付超时");
                closed.add(state.orderId());
                log.info("[DEMO-PAY] sweep 关闭超时订单 {}", state.orderId());
            }
        }
        return closed;
    }

    // ─────────────────────────── 读 ───────────────────────────

    public Optional<PayState> stateOf(String orderId) {
        return Optional.ofNullable(states.get(orderId));
    }

    public Optional<Payment> paymentOf(String paymentId) {
        return Optional.ofNullable(payments.get(paymentId));
    }

    public boolean isExpired(PayState state) {
        return expired(state, clock.get());
    }

    public List<Payment> paymentsOf(String customerKey) {
        return payments.values().stream()
                .filter(p -> p.customerKey() != null && p.customerKey().equals(customerKey))
                .sorted(Comparator.comparing(Payment::createdAt).reversed())
                .toList();
    }

    // ─────────────────────────── 内部 ───────────────────────────

    private PayState closeInternal(PayState state, String reason) {
        String now = clock.get().format(TS);
        String payStatus = PAID.equals(state.payStatus()) ? REFUNDED : CLOSED;
        for (Payment p : payments.values()) {
            if (p.orderId().equals(state.orderId()) && PENDING.equals(p.status())) {
                payments.put(p.paymentId(), with(p, CANCELLED, now, reason));
            }
        }
        PayState closed = new PayState(state.orderId(), state.customerKey(), state.amount(),
                state.subject(), payStatus, state.expireAt(), state.paymentId());
        states.put(state.orderId(), closed);
        log.info("[DEMO-PAY] close order={} -> {} ({})", state.orderId(), payStatus, reason);
        return closed;
    }

    private Payment createPayment(String orderId, String customerKey, int amount, String subject,
                                  String expireAt, LocalDateTime now) {
        String paymentId = idGenerator.next("PAY");
        return new Payment(paymentId, orderId, customerKey, amount, subject, PENDING,
                now.format(TS), null, null, expireAt);
    }

    private Payment with(Payment old, String status, String finishedAt, String failReason) {
        return new Payment(old.paymentId(), old.orderId(), old.customerKey(), old.amount(),
                old.subject(), status, old.createdAt(), finishedAt, failReason, old.expireAt());
    }

    private Payment pendingOf(String orderId) {
        return payments.values().stream()
                .filter(p -> p.orderId().equals(orderId) && PENDING.equals(p.status()))
                .findFirst().orElse(null);
    }

    private boolean expired(PayState state, LocalDateTime now) {
        String expireAt = state.expireAt();
        if (expireAt == null || expireAt.isBlank()) {
            return false;
        }
        return LocalDateTime.parse(expireAt, TS).isBefore(now);
    }
}