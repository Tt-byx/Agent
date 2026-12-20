package com.scenic.ai.demo;

import com.scenic.ai.integration.TicketGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 每日余票池（方案 §8.3 #4）。
 *
 * <p>库存是**最容易写出「金额对了、数量错了」**的一块，而且错了演示也看不出来 ——
 * 直到某天余票被算成负数，或者退了票却没回补，页面上写着「售罄」而实际一张没卖。
 * 这里把四件事钉住：配额生效、卖完拦下、退票回补、重复出票不重复扣。
 */
class TicketInventoryTest {

    /** 受控网关：总票量 20、今天已售 18 → 今天只剩 2 张 */
    private static MockTicketGateway gateway() {
        return new MockTicketGateway(new DemoIdGenerator(), 20, 18);
    }

    @Test
    @DisplayName("余票 = 总票量 - 今天已售（演示一开场就能看到「只剩 2 张」）")
    void stockReflectsPresold() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Stock stock = gateway.stock(LocalDate.now());
        assertEquals(20, stock.capacity());
        assertEquals(18, stock.sold());
        assertEquals(2, stock.remaining());
        assertFalse(stock.soldOut());
    }

    @Test
    @DisplayName("明天没有预置销量 → 余票等于总票量")
    void tomorrowIsFull() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Stock stock = gateway.stock(LocalDate.now().plusDays(1));
        assertEquals(20, stock.remaining());
    }

    @Test
    @DisplayName("★ 余票不足时询价直接返回不可订，并说清还剩几张（而不是笼统说「不可预订」）")
    void quoteRejectsWhenNotEnough() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Quote quote = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 5, LocalDate.now()));

        assertFalse(quote.available());
        assertTrue(quote.priceBasis().contains("余票不足"), "实际：" + quote.priceBasis());
        assertTrue(quote.priceBasis().contains("2"), "应说清只剩几张，实际：" + quote.priceBasis());
        assertEquals(2, quote.remaining());
    }

    @Test
    @DisplayName("出票扣余票；同一报价重复出票不重复扣")
    void bookDecrementsOnce() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Quote quote = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 2, LocalDate.now()));
        assertTrue(quote.available(), "2 张正好是用剩下的 2 张");

        gateway.book(new TicketGateway.BookRequest(quote.quoteId(), "user:1", null, null));
        assertEquals(0, gateway.stock(LocalDate.now()).remaining());

        // 幂等重试：不能再扣一次（否则余票会被算成负数）
        gateway.book(new TicketGateway.BookRequest(quote.quoteId(), "user:1", null, null));
        assertEquals(0, gateway.stock(LocalDate.now()).remaining());
    }

    @Test
    @DisplayName("卖出最后一张后，新报价立刻变成不可订（现场「卖完了」就是这个语义）")
    void soldOutAfterLastTicket() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Quote last = gateway.quote(
                new TicketGateway.QuoteRequest("child", 2, LocalDate.now()));
        gateway.book(new TicketGateway.BookRequest(last.quoteId(), "user:1", null, null));
        assertTrue(gateway.stock(LocalDate.now()).soldOut());

        TicketGateway.Quote next = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 1, LocalDate.now()));
        assertFalse(next.available());
        assertEquals(0, next.remaining());
    }

    @Test
    @DisplayName("★ 退票把票放回余票池（支付超时自动关单也走这条路）")
    void cancelRestoresStock() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Quote quote = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 2, LocalDate.now()));
        TicketGateway.Order order = gateway.book(
                new TicketGateway.BookRequest(quote.quoteId(), "user:1", null, null));
        assertEquals(0, gateway.stock(LocalDate.now()).remaining());

        gateway.cancel(order.orderId(), "user:1", "支付超时");
        assertEquals(2, gateway.stock(LocalDate.now()).remaining(), "退票必须回补库存");

        // 幂等：连点两次取消不会把库存加两遍
        gateway.cancel(order.orderId(), "user:1", "支付超时");
        assertEquals(2, gateway.stock(LocalDate.now()).remaining());
    }

    @Test
    @DisplayName("出票前又核一次余票：询价到出票之间被别人买走时不能建单（否则出现「有单无票」）")
    void bookRechecksStock() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Quote mine = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 2, LocalDate.now()));
        TicketGateway.Quote other = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 2, LocalDate.now()));

        // 另一个游客先抢走 2 张
        gateway.book(new TicketGateway.BookRequest(other.quoteId(), "user:2", null, null));
        assertEquals(0, gateway.stock(LocalDate.now()).remaining());

        assertThrows(IllegalStateException.class,
                () -> gateway.book(new TicketGateway.BookRequest(mine.quoteId(), "user:1", null, null)));
        assertTrue(gateway.listOrders("user:1").isEmpty(), "余票不足时不能留下脏单");
    }

    @Test
    @DisplayName("过去的日期不可订（与余票无关，两条规则各管一段）")
    void pastDateRejected() {
        MockTicketGateway gateway = gateway();
        TicketGateway.Quote quote = gateway.quote(
                new TicketGateway.QuoteRequest("adult", 1, LocalDate.now().minusDays(1)));
        assertFalse(quote.available());
        assertTrue(quote.priceBasis().contains("已经过去"));
    }
}