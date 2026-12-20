package com.scenic.ai.demo;

import com.scenic.ai.agent.tools.TicketBookingTools;
import com.scenic.ai.integration.mock.MockDiningGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 支付状态机的核心约束。
 *
 * <p>这些用例存在的意义：演示里「点了支付没反应」「超时了还挂着待支付」
 * 「取消之后还能付成功」是最容易被一眼看穿的三个问题。
 */
class DemoPaymentTest {

    /** 可控时钟：验证超时关单不必真的等 15 分钟 */
    private static final class TestClock implements Supplier<LocalDateTime> {
        private LocalDateTime now;

        TestClock() {
            this.now = LocalDateTime.now();
        }

        @Override
        public LocalDateTime get() {
            return now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }
    }

    private record Ctx(MockTicketGateway ticketGateway, MockDiningGateway diningGateway,
                       DemoPreviewService previews, DemoPaymentService payments,
                       DemoOrderService orders, TicketBookingTools tools, TestClock clock) {}

    private static Ctx ctx() {
        MockTicketGateway ticket = new MockTicketGateway();
        MockDiningGateway dining = new MockDiningGateway();
        DemoPreviewService previews = new DemoPreviewService();
        TestClock clock = new TestClock();
        DemoPaymentService payments = new DemoPaymentService(15, clock);
        DemoOrderService orders = new DemoOrderService(ticket, dining, payments, previews);
        return new Ctx(ticket, dining, previews, payments, orders,
                new TicketBookingTools(ticket, previews, orders), clock);
    }

    /** 走完整链路下一张成人票，返回订单号 */
    private static String bookAdultTicket(Ctx ctx, String customerKey) {
        ctx.tools().previewTicketOrder(customerKey, "成人", 2, LocalDate.now().plusDays(1).toString());
        String raw = ctx.tools().confirmTicketOrder(customerKey, "");
        assertTrue(raw.contains("出票成功"), raw);
        return ctx.ticketGateway().listOrders(customerKey).get(0).orderId();
    }

    @Test
    void paymentWindowOpensOnConfirmWithFifteenMinuteDeadline() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");

        DemoPaymentService.PayState state = ctx.orders().payState(orderId);
        assertNotNull(state, "出票后应打开支付窗口");
        assertEquals(DemoPaymentService.UNPAID, state.payStatus());
        assertEquals(420, state.amount());
        assertEquals(ctx.clock().get().plusMinutes(15).format(DemoPaymentService.TS), state.expireAt());
    }

    @Test
    void prepareReusesPendingPaymentInsteadOfCreatingDuplicates() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");

        DemoPaymentService.Payment first = ctx.orders().preparePayment(orderId, "user:1");
        DemoPaymentService.Payment second = ctx.orders().preparePayment(orderId, "user:1");

        assertEquals(first.paymentId(), second.paymentId(), "连点两次应复用同一张支付单");
        assertEquals(DemoPaymentService.PENDING, first.status());
    }

    @Test
    void successfulPaymentMarksOrderPaidAndIsIdempotent() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment payment = ctx.orders().preparePayment(orderId, "user:1");

        DemoPaymentService.Payment ok = ctx.payments().confirm(payment.paymentId(), "user:1", "success");
        assertEquals(DemoPaymentService.SUCCESS, ok.status());
        assertEquals(DemoPaymentService.PAID, ctx.orders().payState(orderId).payStatus());

        // 重复回调（前端连点 / 网络重试）不能变成第二次扣款
        DemoPaymentService.Payment again = ctx.payments().confirm(payment.paymentId(), "user:1", "success");
        assertEquals(DemoPaymentService.SUCCESS, again.status());
        assertEquals(1, ctx.payments().paymentsOf("user:1").size());
    }

    @Test
    void failedPaymentLeavesOrderPayableForRetry() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment first = ctx.orders().preparePayment(orderId, "user:1");

        DemoPaymentService.Payment failed = ctx.payments().confirm(first.paymentId(), "user:1", "fail");
        assertEquals(DemoPaymentService.FAILED, failed.status());
        assertEquals(DemoPaymentService.UNPAID, ctx.orders().payState(orderId).payStatus(),
                "支付失败不等于订单失败");

        // 换一张支付单重试，这次成功
        DemoPaymentService.Payment retry = ctx.orders().preparePayment(orderId, "user:1");
        assertTrue(!retry.paymentId().equals(first.paymentId()), "失败后重试应新建支付单");
        ctx.payments().confirm(retry.paymentId(), "user:1", "success");
        assertEquals(DemoPaymentService.PAID, ctx.orders().payState(orderId).payStatus());
    }

    @Test
    void cancelledPaymentCanBeRetried() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment payment = ctx.orders().preparePayment(orderId, "user:1");

        ctx.payments().confirm(payment.paymentId(), "user:1", "cancel");
        assertEquals(DemoPaymentService.UNPAID, ctx.orders().payState(orderId).payStatus());
        assertTrue(ctx.orders().listUnpaid("user:1").size() == 1, "取消支付后订单仍应待支付");
    }

    @Test
    void concurrentConfirmOfOnePaymentSucceedsExactlyOnce() throws Exception {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment payment = ctx.orders().preparePayment(orderId, "user:1");

        // 模拟前端连点 / 网络重试：同一张支付单被并发回调多次
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<String>> calls = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            calls.add(() -> {
                start.await();
                return ctx.payments().confirm(payment.paymentId(), "user:1", "success").status();
            });
        }
        List<Future<String>> futures = new java.util.ArrayList<>();
        for (Callable<String> call : calls) {
            futures.add(pool.submit(call));
        }
        start.countDown();
        for (Future<String> future : futures) {
            assertEquals(DemoPaymentService.SUCCESS, future.get());
        }
        pool.shutdownNow();

        assertEquals(DemoPaymentService.PAID, ctx.orders().payState(orderId).payStatus());
        assertEquals(1, ctx.payments().paymentsOf("user:1").size(), "并发回调不应产生第二张支付单");
    }

    @Test
    void expiredWindowAutoClosesOrderAndReturnsTicket() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment payment = ctx.orders().preparePayment(orderId, "user:1");

        ctx.clock().advance(Duration.ofMinutes(16));
        ctx.orders().sweep();

        assertEquals(DemoPaymentService.CLOSED, ctx.orders().payState(orderId).payStatus());
        assertEquals("CANCELLED", ctx.ticketGateway().findOrder(orderId).orElseThrow().status(),
                "超时未支付应自动退票");
        // 窗口关闭后到达的成功回调必须被拒绝
        DemoPaymentService.Payment late = ctx.payments().confirm(payment.paymentId(), "user:1", "success");
        assertEquals(DemoPaymentService.CANCELLED, late.status(), "关单后不能再支付成功");
    }

    @Test
    void prepareAfterExpiryTellsUserToReorder() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        ctx.clock().advance(Duration.ofMinutes(16));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ctx.orders().preparePayment(orderId, "user:1"));
        assertTrue(e.getMessage().contains("重新下单"), e.getMessage());
    }

    @Test
    void cancelClosesWindowBeforeReturningTicket() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment payment = ctx.orders().preparePayment(orderId, "user:1");

        ctx.orders().cancel(orderId, "user:1", "行程有变");

        assertEquals("CANCELLED", ctx.ticketGateway().findOrder(orderId).orElseThrow().status());
        assertEquals(DemoPaymentService.CLOSED, ctx.orders().payState(orderId).payStatus());
        DemoPaymentService.Payment after = ctx.payments().confirm(payment.paymentId(), "user:1", "success");
        assertEquals(DemoPaymentService.CANCELLED, after.status(), "取消后支付窗口必须已关闭");
    }

    @Test
    void freeTicketDoesNotOpenPaymentWindow() {
        Ctx ctx = ctx();
        ctx.tools().previewTicketOrder("user:1", "儿童", 2, LocalDate.now().plusDays(1).toString());
        ctx.tools().confirmTicketOrder("user:1", "");

        String orderId = ctx.ticketGateway().listOrders("user:1").get(0).orderId();
        assertNull(ctx.orders().payState(orderId), "0 元订单不应生成支付窗口");
        assertEquals("FREE", ctx.orders().listTickets("user:1").get(0).get("payStatus"));
        assertThrows(IllegalStateException.class, () -> ctx.orders().preparePayment(orderId, "user:1"));
    }

    @Test
    void unpaidListOnlyContainsUnpaidTickets() {
        Ctx ctx = ctx();
        String paidOrder = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment p = ctx.orders().preparePayment(paidOrder, "user:1");
        ctx.payments().confirm(p.paymentId(), "user:1", "success");

        String unpaidOrder = bookAdultTicket(ctx, "user:1");
        List<Map<String, Object>> unpaid = ctx.orders().listUnpaid("user:1");

        assertEquals(1, unpaid.size());
        assertEquals(unpaidOrder, unpaid.get(0).get("orderId"));
        assertTrue(!paidOrder.equals(unpaid.get(0).get("orderId")));
    }

    @Test
    void paymentOfAnotherVisitorIsRejected() {
        Ctx ctx = ctx();
        String orderId = bookAdultTicket(ctx, "user:1");
        DemoPaymentService.Payment payment = ctx.orders().preparePayment(orderId, "user:1");

        assertThrows(IllegalStateException.class,
                () -> ctx.payments().confirm(payment.paymentId(), "user:2", "success"));
        assertThrows(IllegalStateException.class,
                () -> ctx.orders().preparePayment(orderId, "user:2"));
        assertEquals(DemoPaymentService.UNPAID, ctx.orders().payState(orderId).payStatus());
    }
}