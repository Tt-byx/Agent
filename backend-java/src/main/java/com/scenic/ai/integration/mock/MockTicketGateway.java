package com.scenic.ai.integration.mock;

import com.scenic.ai.demo.DemoIdGenerator;
import com.scenic.ai.integration.TicketGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 门票网关的演示实现（内存态，重启即清空）。
 *
 * <p>虽然是 mock，但这里刻意保留了真实票务系统的三条硬约束：
 * <ol>
 *   <li><b>询价与出票分离</b>：quote 不产生订单，book 才产生；</li>
 *   <li><b>quoteId 幂等</b>：同一个报价重复出票返回同一张订单，不重复扣库存；</li>
 *   <li><b>归属校验</b>：取消订单时必须 customerKey 一致，防止「知道订单号就能退别人的票」。</li>
 * </ol>
 *
 * <p>上线替换：新增 {@code HttpTicketGateway implements TicketGateway}，
 * 把 {@code demo.gateway.mode} 改为 {@code http} 即可，Tool 层不需要改。
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "mock", matchIfMissing = true)
@Slf4j
public class MockTicketGateway implements TicketGateway {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ConcurrentHashMap<String, Quote> quotes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Order> orders = new ConcurrentHashMap<>();
    /** quoteId -> orderId，用于幂等：同一报价只出一张票 */
    private final ConcurrentHashMap<String, String> orderByQuote = new ConcurrentHashMap<>();
    /**
     * 每日余票池（方案 §8.3 #4）：date → 已售张数。
     *
     * <p>为什么按「日期」而不是按「票种」建池：真实景区的日承载量是**总量控制**
     * （安全容量、索道/摆渡运力），票种只影响价格不影响配额。按票种分开算，
     * 反而会造出「成人票卖完了、学生票还剩 300」这种现场明显不对的状态。
     *
     * <p>为什么用 {@code computeIfAbsent} 惰性建池：跨零点后新的一天自然从 0 开始，
     * 不需要定时任务清理旧日期。
     */
    private final ConcurrentHashMap<LocalDate, Integer> soldByDate = new ConcurrentHashMap<>();
    private final DemoIdGenerator idGenerator;
    /** 每日总票量（演示值）。真实系统由票务中台下发，这里用配置模拟。 */
    private final int dailyCapacity;
    /** 「今天已经卖出去多少」：让演示一开场就能看到「余票不多」，而不必真的卖 180 张。 */
    private final int presoldToday;

    /**
     * 生产构造器：单据号取自全演示环境共享的 {@link DemoIdGenerator}。
     *
     * <p>必须显式标 {@code @Autowired}：本类另有一个给单测用的无参构造器，
     * 不标的话 Spring 看到两个候选会直接启动失败。
     */
    @Autowired
    public MockTicketGateway(DemoIdGenerator idGenerator,
                             @Value("${demo.ticket.daily-capacity:200}") int dailyCapacity,
                             @Value("${demo.ticket.presold-today:184}") int presoldToday) {
        this.idGenerator = idGenerator;
        this.dailyCapacity = Math.max(1, dailyCapacity);
        this.presoldToday = Math.max(0, Math.min(presoldToday, this.dailyCapacity));
    }

    /** 单测/非 Spring 场景：只有票务号生成器，余票用默认容量 */
    public MockTicketGateway(DemoIdGenerator idGenerator) {
        this(idGenerator, 200, 184);
    }

    /** 单测便捷构造器：不起 Spring 容器时自带一个生成器，保证「只测本网关」也能拿到合法单据号 */
    public MockTicketGateway() {
        this(new DemoIdGenerator(), 200, 184);
    }

    @Override
    public Quote quote(QuoteRequest request) {
        String type = request.visitorType() == null ? "adult" : request.visitorType();
        int count = Math.max(1, request.count());
        LocalDate date = request.visitDate() == null ? LocalDate.now() : request.visitDate();

        int unitPrice = unitPrice(type);
        String basis = priceBasis(type);

        // 能否预订 = 日期没过去 && 余票够。两条都得看：
        // 少看第一条会出现「昨天的票还能买」，少看第二条会出现「卖完了还能下单」。
        Stock stock = stock(date);
        boolean dateOk = !date.isBefore(LocalDate.now());
        boolean enough = count <= stock.remaining();
        boolean available = dateOk && enough;
        if (!dateOk) {
            basis = "游玩日期已经过去，无法预订";
        } else if (!enough) {
            basis = "当天余票不足，只剩 " + stock.remaining() + " 张，请减少人数或换个日期";
        }

        // 单据号前缀见 DemoIdGenerator：TQ=报价单，TO=门票订单，序号全局共享
        String quoteId = idGenerator.next("TQ");
        Quote quote = new Quote(quoteId, type, count, date, unitPrice, unitPrice * count, basis,
                available, stock.remaining());
        quotes.put(quoteId, quote);
        log.info("[MOCK-TICKET] quote {} type={} count={} date={} total={} available={} remaining={}",
                quoteId, type, count, date, quote.totalPrice(), available, stock.remaining());
        return quote;
    }

    /**
     * 出票并**扣减每日余票**。
     *
     * <p>三个必须守住的顺序：
     * <ol>
     *   <li>先判幂等（同一报价重复出票不重复占库存），再扣库存；
     *       顺序反了，模型重试一次就白扣一批票，余票池会凭空变少；</li>
     *   <li>扣库存与建订单在同一个 {@code synchronized} 里 ——
     *       两个游客同时抢最后 1 张，不能都成功；</li>
     *   <li>余票不足时**不能建订单**：否则出现「订单已出、票没了」的脏单。</li>
     * </ol>
     */
    @Override
    public synchronized Order book(BookRequest request) {
        Quote quote = quotes.get(request.quoteId());
        if (quote == null) {
            throw new IllegalArgumentException("报价单不存在或已过期（" + request.quoteId() + "），请重新询价");
        }
        if (!quote.available()) {
            throw new IllegalStateException("该日期不可预订：" + quote.priceBasis());
        }

        // 幂等：同一报价重复出票，返回第一张订单
        String existingId = orderByQuote.get(quote.quoteId());
        if (existingId != null) {
            log.info("[MOCK-TICKET] book {} 重复提交，返回已有订单 {}", quote.quoteId(), existingId);
            return orders.get(existingId);
        }

        // 询价到出票之间可能被别人买走了（预览单最长 15 分钟），这里再核一次
        Stock stock = stock(quote.visitDate());
        if (quote.count() > stock.remaining()) {
            throw new IllegalStateException("当天余票不足，只剩 " + stock.remaining()
                    + " 张，请减少人数或换个日期");
        }
        soldByDate.merge(quote.visitDate(), quote.count(), Integer::sum);

        String orderId = idGenerator.next("TO");
        Order order = new Order(orderId, quote.quoteId(), request.customerKey(), quote.visitorType(),
                quote.count(), quote.visitDate(), quote.totalPrice(), "CONFIRMED",
                LocalDateTime.now().format(TS));
        orders.put(orderId, order);
        orderByQuote.put(quote.quoteId(), orderId);
        log.info("[MOCK-TICKET] book {} -> {} total={} remainingAfter={}", quote.quoteId(), orderId,
                quote.totalPrice(), stock(quote.visitDate()).remaining());
        return order;
    }

    /**
     * 退票并**把票放回余票池**。
     *
     * <p>为什么退票必须回补库存：支付超时自动关单、游客主动取消，都会走到这里。
     * 不回补的话，演示跑到第 5 轮余票就凭空少几张，最后「明明没人买却显示无票」。
     * 已取消的订单直接返回，避免连点两次取消把库存加两遍。
     */
    @Override
    public synchronized Order cancel(String orderId, String customerKey, String reason) {
        Order order = orders.get(orderId);
        if (order == null) {
            throw new IllegalArgumentException("订单不存在：" + orderId);
        }
        if (order.customerKey() == null || !order.customerKey().equals(customerKey)) {
            throw new IllegalStateException("无权取消该订单（订单归属不匹配）");
        }
        if ("CANCELLED".equals(order.status())) {
            return order;
        }
        Order cancelled = new Order(order.orderId(), order.quoteId(), order.customerKey(),
                order.visitorType(), order.count(), order.visitDate(), order.totalPrice(),
                "CANCELLED", order.createdAt());
        orders.put(orderId, cancelled);
        soldByDate.compute(order.visitDate(), (date, sold) ->
                Math.max(0, (sold == null ? 0 : sold) - order.count()));
        log.info("[MOCK-TICKET] cancel {} reason={} remainingAfter={}", orderId, reason,
                stock(order.visitDate()).remaining());
        return cancelled;
    }

    @Override
    public Stock stock(LocalDate date) {
        LocalDate day = date == null ? LocalDate.now() : date;
        int sold = soldByDate.computeIfAbsent(day, d ->
                d.equals(LocalDate.now()) ? presoldToday : 0);
        int remaining = Math.max(0, dailyCapacity - sold);
        return new Stock(day, dailyCapacity, sold, remaining);
    }

    @Override
    public Optional<Order> findOrder(String orderId) {
        return Optional.ofNullable(orders.get(orderId));
    }

    @Override
    public List<Order> listOrders(String customerKey) {
        return orders.values().stream()
                .filter(o -> customerKey != null && customerKey.equals(o.customerKey()))
                .sorted(Comparator.comparing(Order::createdAt).reversed())
                .toList();
    }

    private int unitPrice(String type) {
        return switch (type) {
            case "student", "senior" -> 105;
            case "child", "military" -> 0;
            default -> 210;
        };
    }

    private String priceBasis(String type) {
        return switch (type) {
            case "student" -> "学生/未成年人半价票 105 元";
            case "senior" -> "60-69 周岁老人半价票 105 元（70 周岁以上免票）";
            case "child" -> "6 周岁以下或 1.4 米以下儿童免票";
            case "military" -> "现役军人/残疾人免票";
            default -> "成人票 210 元";
        };
    }
}
