package com.scenic.ai.demo;

import com.scenic.ai.agent.tools.DiningTools;
import com.scenic.ai.agent.tools.NavigationTools;
import com.scenic.ai.agent.tools.TicketBookingTools;
import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.integration.DiningGateway;
import com.scenic.ai.integration.TicketGateway;
import com.scenic.ai.integration.mock.MockDiningGateway;
import com.scenic.ai.integration.mock.MockNavigationGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 演示写操作的核心约束：
 * 预览不落单、确认后幂等、取消后释放容量、归属隔离。
 */
class DemoBookingTest {
    @Test
    void retryOnlyDiningOnceWhilePreservingTicket() {
        var previews = new DemoPreviewService();
        var dining = new MockDiningGateway();
        var meals = diningTools(dining, previews);
        var tickets = ticketTools(new MockTicketGateway(),previews);
        var day=LocalDate.now().plusDays(1);
        tickets.previewTicketOrder("user:1","成人",2,day.toString());
        var original=previews.findLatest("user:1","ticket");
        assertNotNull(original);
        assertTrue(meals.previewRestaurantReservation("user:1","灵山素食馆",day.toString(),"12:15",2).contains("booking_issue"));
        var ids=org.mockito.Mockito.mock(com.scenic.ai.security.IdentityResolver.class);
        var limits=org.mockito.Mockito.mock(com.scenic.ai.gateway.resilience.RateLimiter.class);
        org.mockito.Mockito.when(ids.memoryKey(null)).thenReturn("user:1");
        org.mockito.Mockito.when(limits.allow("preview:user:1","visitor")).thenReturn(true);
        var api=new BookingRecoveryController(meals,tickets,ids,new com.fasterxml.jackson.databind.ObjectMapper(),limits);
        var retry=new BookingRecoveryController.Retry(java.util.UUID.randomUUID(),"dining","灵山素食馆",day,"12:30",2,null);
        var first=api.retry(retry).getData();
        assertEquals("dining_preview",first.path("type").asText());
        assertEquals(first,api.retry(retry).getData());
        assertEquals(original,previews.findLatest("user:1","ticket"));
        assertEquals(22,dining.listSlots("R001",day).stream().filter(s->s.time().equals("12:30")).findFirst().orElseThrow().remaining());
        assertTrue(dining.listReservations("user:1").isEmpty());
    }

    /** 出票后要开支付窗口，所以工具需要 DemoOrderService；测试里用手工装配，不起 Spring 容器 */
    private static TicketBookingTools ticketTools(MockTicketGateway gateway, DemoPreviewService previews) {
        DemoPaymentService payments = new DemoPaymentService(15);
        DemoOrderService orders = new DemoOrderService(gateway, new MockDiningGateway(), payments, previews);
        return new TicketBookingTools(gateway, previews, orders);
    }

    /** 餐厅工具同样依赖 DemoOrderService（落单逻辑与卡片按钮 REST 共用同一段） */
    private static DiningTools diningTools(MockDiningGateway gateway, DemoPreviewService previews) {
        DemoOrderService orders = new DemoOrderService(new MockTicketGateway(), gateway,
                new DemoPaymentService(15), previews);
        return new DiningTools(gateway, previews, orders);
    }

    @Test
    void ticketPreviewDoesNotCreateOrderUntilConfirmed() {
        MockTicketGateway gateway = new MockTicketGateway();
        DemoPreviewService previews = new DemoPreviewService();
        TicketBookingTools tools = ticketTools(gateway, previews);

        String raw = tools.previewTicketOrder("user:1", "成人", 2,
                LocalDate.now().plusDays(1).toString());

        assertTrue(raw.contains("待确认"));
        assertTrue(raw.contains("420"), "两张成人票应为 420 元");
        assertNotNull(ToolCards.cardJsonPart(raw), "应带 ticket_preview 卡片");
        assertTrue(gateway.listOrders("user:1").isEmpty(), "预览阶段不能产生订单");

        String confirmed = tools.confirmTicketOrder("user:1", "");
        assertTrue(confirmed.contains("出票成功"));
        assertEquals(1, gateway.listOrders("user:1").size());

        // 同一张预览单再次确认：返回同一订单，不重复出票
        String again = tools.confirmTicketOrder("user:1", "");
        assertTrue(again.contains("已经出过票"), "重复确认应是幂等的");
        assertEquals(1, gateway.listOrders("user:1").size());
    }

    @Test
    void ticketOrderIsIsolatedByCustomerAndCanBeCancelled() {
        MockTicketGateway gateway = new MockTicketGateway();
        DemoPreviewService previews = new DemoPreviewService();
        TicketBookingTools tools = ticketTools(gateway, previews);

        tools.previewTicketOrder("user:1", "学生", 1, LocalDate.now().plusDays(1).toString());
        tools.confirmTicketOrder("user:1", "");
        TicketGateway.Order order = gateway.listOrders("user:1").get(0);

        assertTrue(gateway.listOrders("user:2").isEmpty(), "别人的订单查不到");
        try {
            gateway.cancel(order.orderId(), "user:2", "越权测试");
            throw new AssertionError("越权取消应该被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("无权"));
        }

        TicketGateway.Order cancelled = gateway.cancel(order.orderId(), "user:1", "行程有变");
        assertEquals("CANCELLED", cancelled.status());
    }

    @Test
    void diningHoldReserveAndCancelRestoresCapacity() {
        MockDiningGateway gateway = new MockDiningGateway();
        DemoPreviewService previews = new DemoPreviewService();
        DiningTools tools = diningTools(gateway, previews);

        LocalDate date = LocalDate.now().plusDays(1);
        int before = gateway.listSlots("R001", date).stream()
                .filter(s -> s.time().equals("12:00")).findFirst().orElseThrow().remaining();

        String raw = tools.previewRestaurantReservation("user:1", "灵山素食馆",
                date.toString(), "12点", 2);
        assertTrue(raw.contains("锁位"));
        assertNotNull(ToolCards.cardJsonPart(raw));
        assertTrue(gateway.listReservations("user:1").isEmpty(), "锁位阶段不能产生预约");

        String confirmed = tools.confirmRestaurantReservation("user:1", "");
        assertTrue(confirmed.contains("预约成功"));
        assertEquals(1, gateway.listReservations("user:1").size());

        // 重复确认幂等
        String again = tools.confirmRestaurantReservation("user:1", "");
        assertTrue(again.contains("已经落单"));
        assertEquals(1, gateway.listReservations("user:1").size());

        DiningGateway.Reservation reservation = gateway.listReservations("user:1").get(0);
        gateway.cancel(reservation.reservationId(), "user:1", "测试取消");

        int after = gateway.listSlots("R001", date).stream()
                .filter(s -> s.time().equals("12:00")).findFirst().orElseThrow().remaining();
        assertEquals(before, after, "取消预约后座位应释放");
    }

    @Test
    void diningUnavailableSlotReturnsAlternatives() {
        MockDiningGateway gateway = new MockDiningGateway();
        DemoPreviewService previews = new DemoPreviewService();
        DiningTools tools = diningTools(gateway, previews);
        String date = LocalDate.now().plusDays(1).toString();

        // 第一单占 20 位（单时段容量 24），第二单再要 20 位就会超容量
        tools.previewRestaurantReservation("user:1", "灵山素食馆", date, "12:00", 20);
        tools.confirmRestaurantReservation("user:1", "");

        String raw = tools.previewRestaurantReservation("user:2", "灵山素食馆",
                date, "12:00", 20);
        assertTrue(raw.contains("座位不够"), "剩余 4 位时应拒绝 20 人");
        String issue = ToolCards.cardJsonPart(raw);
        assertTrue(issue.contains("booking_issue") && issue.contains("12:30"));
        assertFalse(issue.contains("previewId"), "未锁位时不能生成待确认单");
        assertNull(previews.findLatest("user:2", "dining"));
    }

    @Test
    void nearestToiletReturnsRouteCard() {
        MockNavigationGateway gateway = new MockNavigationGateway();
        NavigationTools tools = new NavigationTools(gateway);

        String raw = tools.findNearestFacility("user:1", "厕所", "九龙灌浴");
        assertTrue(raw.contains("卫生间"));
        assertTrue(raw.contains("米"));
        assertNotNull(ToolCards.cardJsonPart(raw));
        assertFalse(raw.contains("执行失败"));
    }

    @Test
    void previewExpiresOrBelongsToSomeoneElse() {
        DemoPreviewService previews = new DemoPreviewService();
        DemoPreviewService.Preview p = previews.create("ticket", "user:1", "test", java.util.Map.of());
        assertNotNull(previews.findLatest("user:1", "ticket"));
        assertNull(previews.findLatest("user:2", "ticket"), "别人的预览单查不到");
        try {
            previews.require(p.previewId(), "user:2", "ticket");
            throw new AssertionError("越权访问应被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("无权"));
        }
    }

    @Test
    void ticketPricingMatchesExistingRules() {
        MockTicketGateway gateway = new MockTicketGateway();
        List<TicketGateway.Quote> quotes = List.of(
                gateway.quote(new TicketGateway.QuoteRequest("adult", 1, LocalDate.now())),
                gateway.quote(new TicketGateway.QuoteRequest("student", 1, LocalDate.now())),
                gateway.quote(new TicketGateway.QuoteRequest("child", 2, LocalDate.now())),
                gateway.quote(new TicketGateway.QuoteRequest("senior", 1, LocalDate.now()))
        );
        assertEquals(210, quotes.get(0).totalPrice());
        assertEquals(105, quotes.get(1).totalPrice());
        assertEquals(0, quotes.get(2).totalPrice());
        assertEquals(105, quotes.get(3).totalPrice());
    }
}
