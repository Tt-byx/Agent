package com.scenic.ai.demo;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.scenic.ai.entity.User;
import com.scenic.ai.integration.DiningGateway;
import com.scenic.ai.integration.TicketGateway;
import com.scenic.ai.mapper.UserMapper;
import com.scenic.ai.memory.LongTermMemory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * demo 账号的「常客档案」预置（方案 §8.5）。
 *
 * <p><b>为什么这是投入产出比最高的一条：</b>演示账号是空的 —— 点「我的」是空白、
 * 「导游记住的偏好」是空白、订单页也是空白。系统最有说服力的三项能力
 * （跨会话记忆、订单状态机、待支付倒计时）**全都没有东西可看**。
 * 观众只能听你说「它记得我」，看不到。
 *
 * <p><b>为什么走真实网关流程、而不是往 Map 里塞几条假数据：</b>
 * 直接塞 map 会让「演示数据」和「真实下单产生的数据」出现两套形状 ——
 * 一旦某天订单卡片多了一个字段，seed 出来的那几张就是缺字段的，
 * 而它们恰好是观众第一眼看到的那几张。这里走 quote → book → 打开支付窗口 →
 * prepare → confirm 的完整链路，产出的数据与游客自己下单**逐字段一致**。
 *
 * <p><b>幂等：</b>账号按 username 查（存在就不再插入）；订单先看该身份名下有没有，
 * 有就跳过（网关是内存态，重启后本来也会清空重种）；偏好靠
 * {@link LongTermMemory#remember} 自带的语义去重，重复启动不会写两条一样的。
 *
 * <p><b>隔离：</b>只写 {@code user:{demoId}} 这一个键，不碰任何真实游客。
 *
 * <p><b>失败只记日志：</b>预置数据是「锦上添花」，MySQL 或 pgvector 没起来时
 * 绝不能让整个应用起不来 —— 那是「为了演示好看而弄挂了服务」。
 */
@Component
@Slf4j
public class DemoProfileSeeder {

    /** 演示账号：前端「一键进演示账号」用的就是这组 */
    private static final String DEMO_USERNAME = "demo";
    private static final String DEMO_PASSWORD = "demo123456";

    /** 3 条「常客档案」偏好：覆盖历史文化 / 亲子 / 年卡权益三种不同话题 */
    private static final List<String> DEMO_PREFERENCES = List.of(
            "偏好历史文化典故",
            "带小孩出行，需要亲子路线",
            "已办年卡（398 元，365 天，含停车免票）"
    );

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final TicketGateway ticketGateway;
    private final DiningGateway diningGateway;
    private final DemoOrderService orderService;
    private final DemoPaymentService payments;
    private final LongTermMemory longTermMemory;
    private final boolean enabled;

    public DemoProfileSeeder(UserMapper userMapper,
                             PasswordEncoder passwordEncoder,
                             TicketGateway ticketGateway,
                             DiningGateway diningGateway,
                             DemoOrderService orderService,
                             DemoPaymentService payments,
                             LongTermMemory longTermMemory,
                             @Value("${demo.seed.enabled:false}") boolean enabled) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.ticketGateway = ticketGateway;
        this.diningGateway = diningGateway;
        this.orderService = orderService;
        this.payments = payments;
        this.longTermMemory = longTermMemory;
        this.enabled = enabled;
    }

    /**
     * 启动完成后种数据。
     *
     * <p>选 {@link ApplicationReadyEvent} 而不是 {@code @PostConstruct}：
     * 这里要用到 {@code DemoPaymentService} 的定时扫描、以及懒加载的 pgvector 连接池，
     * 容器全部就绪之后再动它们才安全。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        if (!enabled) {
            log.info("[DEMO-SEED] demo.seed.enabled=false，跳过演示档案预置");
            return;
        }
        try {
            User demo = ensureDemoUser();
            if (demo == null || demo.getId() == null) {
                log.warn("[DEMO-SEED] 没有可用 demo 账号，跳过预置数据");
                return;
            }
            String memoryKey = "user:" + demo.getId();
            int orders = seedOrders(memoryKey);
            int preferences = seedPreferences(memoryKey);
            log.info("[DEMO-SEED] 演示档案就绪：账号 {}（{}）｜订单+预约 {} 张｜偏好 {} 条",
                    DEMO_USERNAME, memoryKey, orders, preferences);
        } catch (Exception e) {
            // 依赖（MySQL/pgvector）没起来是常态，预置数据失败不该阻断启动。
            // 日志打到根因：Hikari/MyBatis 的包装异常 getMessage() 往往是 null，
            // 只记外层消息会变成「失败：null」，排查时等于什么都没说。
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            log.warn("[DEMO-SEED] 预置演示数据失败（不影响启动）: {}: {}",
                    root.getClass().getSimpleName(), root.getMessage());
        }
    }

    // ─────────────────────────── 账号 ───────────────────────────

    /** 确保 demo 账号存在；已存在则直接返回（幂等） */
    private User ensureDemoUser() {
        User existing = userMapper.selectOne(
                new LambdaQueryWrapper<User>().eq(User::getUsername, DEMO_USERNAME));
        if (existing != null) {
            return existing;
        }
        User user = new User();
        user.setUsername(DEMO_USERNAME);
        // 与 AuthController 一致走 BCrypt：演示账号也要能通过正常的登录链路，
        // 不能因为「是预置的」就留明文
        user.setPassword(passwordEncoder.encode(DEMO_PASSWORD));
        user.setNickname("小林");
        user.setRole("visitor");
        user.setStatus(1);
        user.setCreatedAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userMapper.insert(user);
        log.info("[DEMO-SEED] 已创建演示账号 {}（id={}），密码见交付文档", DEMO_USERNAME, user.getId());
        return user;
    }

    // ─────────────────────────── 订单 ───────────────────────────

    /**
     * 种 1 已支付门票 + 1 餐厅预约 + 1 已取消门票 + 1 待支付门票。
     *
     * <p>「待支付」那笔刻意只开支付窗口、不走支付：它是订单 Tab 一进去就能看到的
     * 倒计时，也是演示「15 分钟自动关单」的活样本。重启会刷新窗口，正好适合演示前重启。
     *
     * @return 该身份名下最终的订单 + 预约总数
     */
    private int seedOrders(String customerKey) {
        int existing = ticketGateway.listOrders(customerKey).size()
                + diningGateway.listReservations(customerKey).size();
        if (existing > 0) {
            log.info("[DEMO-SEED] demo 名下已有 {} 张订单/预约，跳过订单预置（幂等）", existing);
            return existing;
        }

        LocalDate today = LocalDate.now();
        LocalDate tomorrow = today.plusDays(1);

        // ① 已支付门票订单：quote → book → 开窗 → prepare → confirm(success)
        payTicket(customerKey, "adult", 2, tomorrow);

        // ② 已确认餐厅预约：锁位 → 落单
        reserveDining(customerKey, tomorrow);

        // ③ 已取消门票订单：走 orderService.cancel（先关支付窗口再退票），
        //    这样「已取消」那张的支付状态也是「已关闭」，与被取消的真实订单一致
        cancelTicket(customerKey, "senior", 1, today);

        // ④ 待支付门票订单：只开支付窗口，不付款
        leaveUnpaid(customerKey, "student", 1, today.plusDays(2));

        return ticketGateway.listOrders(customerKey).size()
                + diningGateway.listReservations(customerKey).size();
    }

    /** 已支付门票：完整走一遍「出票 → 开支付窗口 → 发起支付 → 支付成功」 */
    private void payTicket(String customerKey, String visitorType, int count, LocalDate date) {
        TicketGateway.Order order = book(customerKey, visitorType, count, date);
        orderService.openPaymentWindow(order.orderId(), customerKey, order.totalPrice(),
                subject(visitorType, count, date));
        DemoPaymentService.Payment payment = orderService.preparePayment(order.orderId(), customerKey);
        // 归属用订单的 customerKey：支付单也是这个人的，越权校验才能一路通过
        payments.confirm(payment.paymentId(), customerKey, "success");
        log.info("[DEMO-SEED] 已支付门票 {}（{}）", order.orderId(), order.totalPrice());
    }

    /** 已确认餐厅预约：锁位 → 落单（餐厅不收费，没有支付步骤） */
    private void reserveDining(String customerKey, LocalDate date) {
        DiningGateway.Availability hold = diningGateway.hold("R001", date, "12:00", 2);
        if (!hold.available()) {
            log.warn("[DEMO-SEED] 灵山素食馆 {} 12:00 锁位失败，跳过餐厅预约", date);
            return;
        }
        DiningGateway.Reservation reservation = diningGateway.reserve(
                new DiningGateway.ReserveRequest(hold.holdId(), customerKey, null, null));
        log.info("[DEMO-SEED] 餐厅预约 {}（{} {}）", reservation.reservationId(),
                reservation.date(), reservation.time());
    }

    /** 已取消门票：出票后走取消链路，支付窗口同步关闭 */
    private void cancelTicket(String customerKey, String visitorType, int count, LocalDate date) {
        TicketGateway.Order order = book(customerKey, visitorType, count, date);
        orderService.cancel(order.orderId(), customerKey, "行程有变");
        log.info("[DEMO-SEED] 已取消门票 {}", order.orderId());
    }

    /** 待支付门票：只打开 15 分钟支付窗口，故意不付款 —— 订单 Tab 的倒计时样本 */
    private void leaveUnpaid(String customerKey, String visitorType, int count, LocalDate date) {
        TicketGateway.Order order = book(customerKey, visitorType, count, date);
        DemoPaymentService.PayState pay = orderService.openPaymentWindow(order.orderId(),
                customerKey, order.totalPrice(), subject(visitorType, count, date));
        log.info("[DEMO-SEED] 待支付门票 {}（¥{}，{} 前有效）", order.orderId(),
                order.totalPrice(), pay == null ? "-" : pay.expireAt());
    }

    /** 询价 + 出票。价格一律来自网关，预置数据与游客真实下单同源 */
    private TicketGateway.Order book(String customerKey, String visitorType, int count, LocalDate date) {
        TicketGateway.Quote quote = ticketGateway.quote(
                new TicketGateway.QuoteRequest(visitorType, count, date));
        return ticketGateway.book(new TicketGateway.BookRequest(
                quote.quoteId(), customerKey, null, null));
    }

    private String subject(String visitorType, int count, LocalDate date) {
        return DemoOrderService.typeLabel(visitorType) + " × " + count + " · " + date;
    }

    // ─────────────────────────── 偏好 ───────────────────────────

    /**
     * 种 3 条长期偏好。
     *
     * <p>重复启动不会写重：{@link LongTermMemory#remember} 自带语义去重
     * （相似度 ≥ 0.95 视为同一条）。
     *
     * @return 该身份名下最终的偏好条数
     */
    private int seedPreferences(String customerKey) {
        for (String fact : DEMO_PREFERENCES) {
            longTermMemory.remember(customerKey, fact);
        }
        int count = longTermMemory.listAll(customerKey).size();
        log.info("[DEMO-SEED] 偏好 {} 条（目标 {} 条）", count, DEMO_PREFERENCES.size());
        return count;
    }
}