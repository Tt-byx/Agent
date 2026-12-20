package com.scenic.ai.integration;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 门票系统的外部接缝。
 *
 * <p><b>为什么是接口而不是直接写一个 Tool：</b>
 * Tool 是给模型看的「话术层」，它应该只关心「游客要订票」；
 * 真正的库存、锁座、支付、出票、退票属于票务系统。
 * 把两者拆开之后，演示期用 {@code MockTicketGateway}，上线时新增一个
 * {@code HttpTicketGateway} 并在配置里切换 {@code demo.gateway.mode=http} 即可，
 * Tool、Prompt、前端卡片一行都不用改。
 *
 * <p><b>两阶段语义：</b>
 * {@link #quote} 只询价并生成一个 {@code quoteId}（不占库存、不产生订单），
 * {@link #book} 才真正出票。这样 Agent 可以先把「日期、票种、人数、总价」拿给游客确认，
 * 确认之后再调用 {@link #book} —— 避免模型一冲动就下单。
 *
 * <p><b>幂等：</b>
 * 同一个 {@code quoteId} 重复 {@link #book} 必须返回同一张订单（而不是重复出票）。
 * 这是演示也能验证的硬约束：网络重试、用户连点、Agent 重试都靠它兜底。
 */
public interface TicketGateway {

    /** 询价请求。visitorType 已由 Tool 归一化为 adult / student / senior / child / military。 */
    record QuoteRequest(String visitorType, int count, LocalDate visitDate) {}

    /** 询价结果。quoteId 是后续出票的唯一凭据。 */
    record Quote(String quoteId, String visitorType, int count, LocalDate visitDate,
                 int unitPrice, int totalPrice, String priceBasis, boolean available,
                 int remaining) {}

    /**
     * 某一天的余票池（方案 §8.3 #4）。
     *
     * <p>为什么单独一个读方法，而不是把余票塞进 {@link Quote}：余票是「这一天的公共状态」，
     * 游客在景区页、在对话里、在订票前都想看到它，而不只是询价时才知道。
     * 两边都读同一个 {@link #stock} 才不会出现「页面说还剩 12 张，导游说卖完了」。
     *
     * @param remaining 剩余可售张数；{@link Integer#MAX_VALUE} 表示不限量（真实网关未接库存时）
     */
    record Stock(LocalDate date, int capacity, int sold, int remaining) {
        public boolean soldOut() {
            return remaining <= 0;
        }
    }

    /** 出票请求。 */
    record BookRequest(String quoteId, String customerKey, String visitorName, String phone) {}

    /** 订单。status: CONFIRMED / CANCELLED。 */
    record Order(String orderId, String quoteId, String customerKey, String visitorType,
                 int count, LocalDate visitDate, int totalPrice, String status, String createdAt) {}

    Quote quote(QuoteRequest request);

    Order book(BookRequest request);

    Order cancel(String orderId, String customerKey, String reason);

    Optional<Order> findOrder(String orderId);

    List<Order> listOrders(String customerKey);

    /**
     * 查询某天的余票。
     *
     * <p><b>默认实现是「不限量」</b>：真实票务系统的库存通常由对方持有，
     * 不是每个对接方都会开放余票查询接口。默认值让 {@code HttpTicketGateway}
     * 不必被迫实现一个它可能拿不到的东西 —— 拿不到余票时，行为与改造前完全一致
     * （照常询价、照常出票，只是少了「余票不足」这条提示）。
     */
    default Stock stock(LocalDate date) {
        return new Stock(date, 0, 0, Integer.MAX_VALUE);
    }
}
