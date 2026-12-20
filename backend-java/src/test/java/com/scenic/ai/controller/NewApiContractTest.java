package com.scenic.ai.controller;

import com.scenic.ai.demo.DemoOrderController;
import com.scenic.ai.demo.DemoOrderService;
import com.scenic.ai.demo.DemoPaymentService;
import com.scenic.ai.demo.DemoPreviewService;
import com.scenic.ai.exception.GlobalExceptionHandler;
import com.scenic.ai.integration.mock.MockDiningGateway;
import com.scenic.ai.integration.mock.MockTicketGateway;
import com.scenic.ai.memory.LongTermMemory;
import com.scenic.ai.security.IdentityResolver;
import com.scenic.ai.security.JwtService;
import com.scenic.ai.spot.SpotScheduleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 新增三个接口的**响应契约**测试（前端照这份写）。
 *
 * <p>为什么用 standalone MockMvc 而不是 {...@code @SpringBootTest}：
 * 这些用例关心的是「JSON 长什么样」，不是「Spring 装配得对不对」——
 * 装配由 {@code ScenicAiApplicationTests} 的上下文加载覆盖（它同时验证了
 * {@code spot-schedule.yml} 的 {@code spring.config.import} 与 {@code @ConfigurationProperties} 绑定）。
 * 手工装配控制器跑得快，也不用等 MySQL/pgvector。
 *
 * <p><b>没被覆盖的一处</b>：{@code SecurityConfig} 里新加的 {@code /api/spot/**}、
 * {@code /api/memory/**} 放行规则不在 standalone 环境里生效（它不加载过滤链），
 * 属于配置审阅项，见交付说明。
 */
class NewApiContractTest {

    /** JWT 密钥只要 ≥32 字节即可；测试里固定一个，避免每次启动生成随机密钥 */
    private static final String JWT_SECRET = "0123456789abcdef0123456789abcdef";

    private static JwtService jwtService() {
        return new JwtService(JWT_SECRET, 86400, 604800);
    }

    private static IdentityResolver identityResolver() {
        return new IdentityResolver(jwtService());
    }

    // ─────────────────────────── 场次接口 ───────────────────────────

    private static SpotScheduleService schedule() {
        SpotScheduleService service = new SpotScheduleService();
        List<SpotScheduleService.Show> shows = new ArrayList<>();
        shows.add(show("jlgy-1000", "九龙灌浴", "10:00", false, false, null));
        shows.add(show("jlgy-1300", "九龙灌浴", "13:00", false, true, null));
        shows.add(show("jxy-1430", "吉祥愿", "14:30", false, false, List.of("MON")));
        shows.sort(java.util.Comparator.comparing(SpotScheduleService.Show::getTime));
        service.setShows(shows);
        return service;
    }

    private static SpotScheduleService.Show show(String id, String name, String time,
                                                 boolean weekdayOnly, boolean weekendOnly,
                                                 List<String> offWeekdays) {
        SpotScheduleService.Show show = new SpotScheduleService.Show();
        show.setId(id);
        show.setName(name);
        show.setTime(time);
        show.setNote("约 20 分钟");
        show.setWeekdayOnly(weekdayOnly);
        show.setWeekendOnly(weekendOnly);
        show.setOffWeekdays(offWeekdays == null ? List.of() : offWeekdays);
        return show;
    }

    private static MockMvc spotMvc() {
        return MockMvcBuilders.standaloneSetup(new SpotController(schedule()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("GET /api/spot/shows?date=周末：返回按日期算出的场次，周末加场为 ON")
    void spotShowsReturnsWeekendSchedule() throws Exception {
        spotMvc().perform(get("/api/spot/shows").param("date", "2026-12-12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.date").value("2026-12-12"))
                .andExpect(jsonPath("$.data.weekday").value("周六"))
                .andExpect(jsonPath("$.data.isWeekend").value(true))
                .andExpect(jsonPath("$.data.shows.length()").value(3))
                .andExpect(jsonPath("$.data.shows[0].id").value("jlgy-1000"))
                .andExpect(jsonPath("$.data.shows[0].name").value("九龙灌浴"))
                .andExpect(jsonPath("$.data.shows[0].time").value("10:00"))
                .andExpect(jsonPath("$.data.shows[0].status").value("ON"))
                .andExpect(jsonPath("$.data.shows[1].status").value("ON"))
                .andExpect(jsonPath("$.data.updatedAt").exists());
    }

    @Test
    @DisplayName("GET /api/spot/shows?date=周一：周末加场为 OFF，《吉祥愿》周一停演")
    void spotShowsMarksOffOnMonday() throws Exception {
        spotMvc().perform(get("/api/spot/shows").param("date", "2026-12-07"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.weekday").value("周一"))
                .andExpect(jsonPath("$.data.isWeekend").value(false))
                .andExpect(jsonPath("$.data.shows[1].time").value("13:00"))
                .andExpect(jsonPath("$.data.shows[1].status").value("OFF"))
                .andExpect(jsonPath("$.data.shows[2].status").value("OFF"));
    }

    @Test
    @DisplayName("GET /api/spot/shows 缺省日期 = 今天；非法日期返回 400 而不是 500")
    void spotShowsDefaultsToTodayAndRejectsBadDate() throws Exception {
        spotMvc().perform(get("/api/spot/shows"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.date").value(java.time.LocalDate.now().toString()));

        spotMvc().perform(get("/api/spot/shows").param("date", "2026/12/12"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("yyyy-MM-dd")));
    }

    // ─────────────────────────── 偏好接口 ───────────────────────────

    private static MockMvc memoryMvc(LongTermMemory memory) {
        return MockMvcBuilders.standaloneSetup(new MemoryController(memory, identityResolver()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("GET /api/memory/preferences 无身份：返回空列表 + 200（不是 401/500）")
    void preferencesWithoutIdentityReturnEmptyList() throws Exception {
        LongTermMemory memory = mock(LongTermMemory.class);
        when(memory.listAll(null)).thenReturn(List.of());

        memoryMvc(memory).perform(get("/api/memory/preferences"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.identity").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.count").value(0))
                .andExpect(jsonPath("$.data.preferences.length()").value(0));
    }

    @Test
    @DisplayName("GET /api/memory/preferences 带游客凭证：按解析出的 guest 键读自己的偏好")
    void preferencesWithGuestTokenReadOwnKey() throws Exception {
        LongTermMemory memory = mock(LongTermMemory.class);
        when(memory.listAll("guest-abc")).thenReturn(List.of(
                new LongTermMemory.PreferenceItem("8f14e45f-ceea-467f-a8d3-9d0d4e2f1a11",
                        "偏好历史文化典故", "2026-12-10 12:00:00")));

        String guestToken = jwtService().issueGuestToken("guest-abc");
        memoryMvc(memory).perform(get("/api/memory/preferences").param("visitorToken", guestToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.identity").value("guest-abc"))
                .andExpect(jsonPath("$.data.count").value(1))
                .andExpect(jsonPath("$.data.preferences[0].fact").value("偏好历史文化典故"))
                .andExpect(jsonPath("$.data.preferences[0].createdAt").value("2026-12-10 12:00:00"));
    }

    @Test
    @DisplayName("DELETE /api/memory/preferences/{id}：无身份拒绝；删不到返回 404；删成功返回 deleted=true")
    void deletePreferenceRules() throws Exception {
        LongTermMemory memory = mock(LongTermMemory.class);
        when(memory.delete(anyString(), anyString())).thenReturn(false);
        String guestToken = jwtService().issueGuestToken("guest-abc");

        memoryMvc(memory).perform(delete("/api/memory/preferences/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        memoryMvc(memory)
                .perform(delete("/api/memory/preferences/abc").param("visitorToken", guestToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不在")));

        when(memory.delete("guest-abc", "8f14e45f-ceea-467f-a8d3-9d0d4e2f1a11")).thenReturn(true);
        memoryMvc(memory)
                .perform(delete("/api/memory/preferences/8f14e45f-ceea-467f-a8d3-9d0d4e2f1a11")
                        .param("visitorToken", guestToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
    }

    // ─────────────────────────── 确认 / 取消接口 ───────────────────────────

    private record Booking(MockMvc mvc, MockTicketGateway tickets, DemoPreviewService previews,
                           JwtService jwt, String guestToken) {}

    private static Booking booking() {
        MockTicketGateway tickets = new MockTicketGateway();
        DemoPreviewService previews = new DemoPreviewService();
        DemoPaymentService payments = new DemoPaymentService(15,
                new com.scenic.ai.demo.DemoIdGenerator());
        DemoOrderService orders = new DemoOrderService(tickets, new MockDiningGateway(), payments, previews);
        JwtService jwt = jwtService();
        MockMvc mvc = MockMvcBuilders
                .standaloneSetup(new DemoOrderController(orders, payments,
                        new IdentityResolver(jwt)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        return new Booking(mvc, tickets, previews, jwt, jwt.issueGuestToken("guest-abc"));
    }

    /** 造一张真实可用的门票预览单（走 gateway 询价，与工具生成的一致） */
    private static String ticketPreview(Booking booking) {
        String quoteId = booking.tickets().quote(new com.scenic.ai.integration.TicketGateway.QuoteRequest(
                "adult", 2, java.time.LocalDate.now().plusDays(1))).quoteId();
        return booking.previews().create("ticket", "guest-abc", "成人票 × 2",
                Map.of("quoteId", quoteId)).previewId();
    }

    @Test
    @DisplayName("POST /api/demo/previews/{id}/confirm：出票并返回与 SSE tool_result 同构的卡片")
    void confirmPreviewReturnsToolResultShapedCard() throws Exception {
        Booking booking = booking();
        String previewId = ticketPreview(booking);

        booking.mvc().perform(post("/api/demo/previews/{id}/confirm", previewId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visitorToken\":\"" + booking.guestToken() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.type").value("ticket"))
                .andExpect(jsonPath("$.data.cardType").value("ticket_order"))
                // card 的信封结构与 SSE 里的 card 完全相同：{type, data}
                .andExpect(jsonPath("$.data.card.type").value("ticket_order"))
                .andExpect(jsonPath("$.data.card.data.orderId").exists())
                .andExpect(jsonPath("$.data.card.data.visitorType").value("成人票"))
                .andExpect(jsonPath("$.data.card.data.count").value(2))
                .andExpect(jsonPath("$.data.card.data.totalPrice").value(420))
                .andExpect(jsonPath("$.data.card.data.payStatus").value("UNPAID"))
                .andExpect(jsonPath("$.data.card.data.expireAt").exists())
                .andExpect(jsonPath("$.data.repeated").value(false))
                .andExpect(jsonPath("$.data.message").exists());
    }

    @Test
    @DisplayName("同一张预览单确认两次：第二次幂等返回同一张订单（repeated=true），不重复出票")
    void confirmPreviewIsIdempotent() throws Exception {
        Booking booking = booking();
        String previewId = ticketPreview(booking);
        String body = "{\"visitorToken\":\"" + booking.guestToken() + "\"}";

        String firstOrderId = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(booking.mvc()
                        .perform(post("/api/demo/previews/{id}/confirm", previewId)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andReturn().getResponse().getContentAsString())
                .path("data").path("card").path("data").path("orderId").asText();

        booking.mvc().perform(post("/api/demo/previews/{id}/confirm", previewId)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.repeated").value(true))
                .andExpect(jsonPath("$.data.card.data.orderId").value(firstOrderId));

        org.junit.jupiter.api.Assertions.assertEquals(1,
                booking.tickets().listOrders("guest-abc").size(), "不能重复出票");
    }

    @Test
    @DisplayName("POST /api/demo/previews/{id}/cancel：返回 previewId + CANCELLED；未知单号是 400 游客话术")
    void cancelPreviewReturnsCancelledStatus() throws Exception {
        Booking booking = booking();
        String previewId = ticketPreview(booking);

        booking.mvc().perform(post("/api/demo/previews/{id}/cancel", previewId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visitorToken\":\"" + booking.guestToken() + "\",\"reason\":\"先不订了\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.previewId").value(previewId))
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        booking.mvc().perform(post("/api/demo/previews/{id}/cancel", "PV20200101-0001")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("找不到")));
    }

    @Test
    @DisplayName("确认别人的单子：只回「找不到」，不泄漏这张单存在")
    void confirmForeignPreviewLooksLikeNotFound() throws Exception {
        Booking booking = booking();
        String previewId = ticketPreview(booking);
        String otherGuest = booking.jwt().issueGuestToken("guest-other");

        booking.mvc().perform(post("/api/demo/previews/{id}/confirm", previewId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visitorToken\":\"" + otherGuest + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("找不到")));
    }
}