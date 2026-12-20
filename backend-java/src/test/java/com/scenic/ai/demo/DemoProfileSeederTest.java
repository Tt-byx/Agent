package com.scenic.ai.demo;

import com.scenic.ai.entity.User;
import com.scenic.ai.integration.mock.MockDiningGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import com.scenic.ai.mapper.UserMapper;
import com.scenic.ai.memory.LongTermMemory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * demo 账号「常客档案」的预置逻辑（方案 §8.5）。
 *
 * <p><b>为什么要测这个：</b>这条能力的全部价值在于「观众点开就有东西」。
 * 如果它只在某台机器上碰巧种成功、或者重启一次就少一张订单，演示现场就只能靠运气。
 * 这里用 Mock 掉的 {@code UserMapper} + 真实的内存网关把整条链路跑一遍，
 * 锁三件事：
 * <ol>
 *   <li><b>数据完整</b>：1 已支付 / 1 已取消 / 1 待支付 + 1 餐厅预约 + 3 条偏好；</li>
 *   <li><b>幂等</b>：重复触发不会种第二遍（demo 账号会重启、会重复部署）；</li>
 *   <li><b>隔离</b>：只写 {@code user:{demoId}}，一个字节都不写到真实游客名下。</li>
 * </ol>
 *
 * <p>用真实网关而不是往 Map 里塞假数据 —— 这正是被实现约束住的那一点：
 * 预置出来的订单必须与游客自己下单**同源同形状**，否则演示时第一眼看到的
 * 就是几张缺字段的卡片。
 */
class DemoProfileSeederTest {

    /** 模拟 MySQL 的 user 表：第一次 select 为空 → insert 后拿到 id，再 select 就有值 */
    private static UserMapper userMapper() {
        UserMapper mapper = mock(UserMapper.class);
        AtomicReference<User> stored = new AtomicReference<>();
        when(mapper.selectOne(any())).thenAnswer(invocation -> stored.get());
        when(mapper.insert(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(7L);
            stored.set(user);
            return 1;
        });
        return mapper;
    }

    private record Ctx(DemoProfileSeeder seeder, MockTicketGateway tickets,
                       MockDiningGateway dining, DemoOrderService orders,
                       LongTermMemory memory) {}

    private static Ctx ctx() {
        MockTicketGateway tickets = new MockTicketGateway();
        MockDiningGateway dining = new MockDiningGateway();
        DemoPaymentService payments = new DemoPaymentService(15);
        DemoPreviewService previews = new DemoPreviewService();
        DemoOrderService orders = new DemoOrderService(tickets, dining, payments, previews);

        LongTermMemory memory = mock(LongTermMemory.class);
        when(memory.listAll("user:7")).thenReturn(List.of(
                new LongTermMemory.PreferenceItem("id-1", "偏好历史文化典故", "2026-12-10 12:00:00"),
                new LongTermMemory.PreferenceItem("id-2", "带小孩出行，需要亲子路线", "2026-12-10 12:00:01"),
                new LongTermMemory.PreferenceItem("id-3", "已办年卡（398 元，365 天，含停车免票）",
                        "2026-12-10 12:00:02")));

        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenReturn("$2a$10$demo-hash");

        DemoProfileSeeder seeder = new DemoProfileSeeder(userMapper(), encoder, tickets, dining,
                orders, payments, memory, true);
        return new Ctx(seeder, tickets, dining, orders, memory);
    }

    @Test
    @DisplayName("种一份完整档案：3 张门票（已支付/已取消/待支付）+ 1 条餐厅预约")
    void seedsFullOrderHistory() {
        Ctx ctx = ctx();
        ctx.seeder().seed();

        List<Map<String, Object>> orders = ctx.orders().listTickets("user:7");
        assertEquals(3, orders.size(), "应有 3 张门票订单，实际：" + orders);

        assertTrue(orders.stream().anyMatch(o -> "PAID".equals(o.get("payStatus"))),
                "要有 1 张已支付的门票（演示「我的订单」里的成功态）");
        assertTrue(orders.stream().anyMatch(o -> "CANCELLED".equals(o.get("status"))),
                "要有 1 张已取消的门票（演示完整状态机）");
        assertTrue(orders.stream().anyMatch(o -> "UNPAID".equals(o.get("payStatus"))),
                "要有 1 张待支付门票（订单 Tab 的倒计时样本）");

        // 待支付那张必须带截止时间，否则前端倒计时没有数据源
        Map<String, Object> unpaid = orders.stream()
                .filter(o -> "UNPAID".equals(o.get("payStatus"))).findFirst().orElseThrow();
        assertTrue(unpaid.get("expireAt") != null, "待支付订单要带支付截止时间");

        assertEquals(1, ctx.dining().listReservations("user:7").size(), "要有 1 条已确认的餐厅预约");
    }

    @Test
    @DisplayName("种 3 条长期偏好：全部写在 user:{demoId} 名下")
    void seedsPreferencesUnderDemoKey() {
        Ctx ctx = ctx();
        ctx.seeder().seed();

        verify(ctx.memory()).remember("user:7", "偏好历史文化典故");
        verify(ctx.memory()).remember("user:7", "带小孩出行，需要亲子路线");
        verify(ctx.memory()).remember("user:7", "已办年卡（398 元，365 天，含停车免票）");
        verify(ctx.memory(), times(3)).remember(eq("user:7"), any());
    }

    @Test
    @DisplayName("重复触发幂等：不会种第二遍（重启/重复部署都不该让数据翻倍）")
    void seedingIsIdempotent() {
        Ctx ctx = ctx();
        ctx.seeder().seed();
        ctx.seeder().seed();

        assertEquals(3, ctx.orders().listTickets("user:7").size(), "第二次触发不该再出订单");
        assertEquals(1, ctx.dining().listReservations("user:7").size());
    }

    @Test
    @DisplayName("只写 demo 账号：真实游客的归属键一个字节都没被写")
    void doesNotPolluteRealVisitors() {
        Ctx ctx = ctx();
        ctx.seeder().seed();

        assertTrue(ctx.tickets().listOrders("user:1").isEmpty(), "真实登录用户不该有预置订单");
        assertTrue(ctx.tickets().listOrders("guest-abc").isEmpty(), "游客不该有预置订单");
        assertTrue(ctx.dining().listReservations("guest-abc").isEmpty());
    }
}