package com.scenic.ai.demo;

import com.scenic.ai.agent.tools.ToolCards;
import com.scenic.ai.dto.Result;
import com.scenic.ai.exception.ApiException;
import com.scenic.ai.security.IdentityResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 演示订单与支付接口。
 *
 * <p>前端「订单」Tab 和支付面板用它。身份仍然走 {@link IdentityResolver}：
 * 登录用户按 userId，游客按服务端签发的 visitorToken；两者都没有时退化为
 * {@code demo:anonymous}（只适合演示，生产环境应拒绝）。
 *
 * <p><b>为什么支付接口不接受金额参数：</b>
 * 金额一律由服务端从订单里取。如果前端能传金额，那这个演示就变成了
 * 「客户端说付多少就付多少」，是一眼能看穿的假实现。
 */
@RestController
@RequestMapping("/api/demo")
@Slf4j
public class DemoOrderController {

    private final DemoOrderService orderService;
    private final DemoPaymentService paymentService;
    private final IdentityResolver identityResolver;
    private final com.scenic.ai.integration.TicketGateway ticketGateway;
    private final com.scenic.ai.support.SupportService supportService;

    @org.springframework.beans.factory.annotation.Autowired
    public DemoOrderController(DemoOrderService orderService,
                               DemoPaymentService paymentService,
                               IdentityResolver identityResolver,
                               com.scenic.ai.integration.TicketGateway ticketGateway,
                               com.scenic.ai.support.SupportService supportService) {
        this.orderService = orderService;
        this.paymentService = paymentService;
        this.identityResolver = identityResolver;
        this.ticketGateway = ticketGateway;
        this.supportService = supportService;
    }

    /**
     * 单测便捷构造器：余票查询与投诉单用内存实现顶上。
     *
     * <p>为什么保留：契约测试（{@code NewApiContractTest}）只验证「返回结构与游客话术」，
     * 不需要 Spring 容器，也不需要真的接票务系统。为它装配五个依赖是纯负担。
     */
    public DemoOrderController(DemoOrderService orderService,
                               DemoPaymentService paymentService,
                               IdentityResolver identityResolver) {
        this(orderService, paymentService, identityResolver,
                new com.scenic.ai.integration.mock.MockTicketGateway(),
                new com.scenic.ai.support.SupportService());
    }

    public record CancelRequest(String orderId, String visitorToken, String reason) {}

    public record PayPrepareRequest(String orderId, String visitorToken) {}

    public record PayConfirmRequest(String paymentId, String result, String visitorToken) {}

    /** 确认/取消待确认单的请求体：只有身份凭证与（可选的）原因 */
    public record PreviewActionRequest(String visitorToken, String reason) {}

    @GetMapping("/orders")
    public Result<Map<String, Object>> orders(
            @RequestParam(value = "visitorToken", required = false) String visitorToken) {
        String customerKey = resolveCustomerKey(visitorToken);
        List<Map<String, Object>> tickets = orderService.listTickets(customerKey);
        List<Map<String, Object>> reservations = orderService.listReservations(customerKey);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("customerKey", customerKey);
        data.put("tickets", tickets);
        data.put("reservations", reservations);
        // 2026-12-11（方案 §6.3 S-01）：园内二消通票也进「我的订单」——
        // 游客心里的订单只有一栏，不会区分票务系统与二消中台
        data.put("passes", orderService.listPasses(customerKey));
        // 投诉 / 失物受理单（方案 §6.4）：「我的」页要能看到自己交过的服务单
        data.put("support", supportList(customerKey));
        data.put("unpaidCount", orderService.listUnpaid(customerKey).size());
        // 2026-12-11（方案 §8.3 #5）：把服务端时间一起下发。
        // 这样「订单页/聊天卡/我的」三处的倒计时与「三处显示一致」都用同一个时间基准，
        // 不必为了一次校准多发一个请求；前端也用它判断自己的数据是不是旧的。
        data.put("serverTime", com.scenic.ai.demo.DemoTimes.nowMs());
        data.put("demo", true);
        return Result.success(data);
    }

    /** 投诉 / 失物受理单列表（与工具卡片字段同源：{@code SupportTools.card}） */
    private List<Map<String, Object>> supportList(String customerKey) {
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (com.scenic.ai.support.SupportService.Ticket ticket : supportService.list(customerKey)) {
            items.add(com.scenic.ai.agent.tools.SupportTools.card(ticket, List.of()));
        }
        return items;
    }

    /**
     * 某天的余票（方案 §8.3 #4）。
     *
     * <p>景区页要显示「今日余票」，对话里询价也要用它 —— 两边读同一个网关，
     * 才不会出现「页面写还剩 12 张、导游说卖完了」。
     */
    @GetMapping("/ticket-stock")
    public Result<Map<String, Object>> ticketStock(
            @RequestParam(value = "date", required = false) String date) {
        java.time.LocalDate day;
        try {
            day = date == null || date.isBlank()
                    ? java.time.LocalDate.now() : java.time.LocalDate.parse(date.strip());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("日期格式不对：" + date + "，请用 yyyy-MM-dd");
        }
        com.scenic.ai.integration.TicketGateway.Stock stock = ticketGateway.stock(day);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("date", day.toString());
        data.put("capacity", stock.capacity());
        data.put("sold", stock.sold());
        data.put("remaining", stock.remaining());
        data.put("soldOut", stock.soldOut());
        data.put("unlimited", stock.remaining() == Integer.MAX_VALUE);
        return Result.success(data);
    }

    // ─────────────────── 卡片按钮直连（方案 §4.2） ───────────────────

    /**
     * 确认一张待确认单（门票出票 / 餐厅落单）。
     *
     * <p><b>为什么这条接口不经过模型</b>：卡片上点「确认预订」时，日期、票种、人数、总价
     * 早已在预览单里算好了，走一次 Agent 只是把同样的事实重新推理一遍，
     * 代价是 5~10 秒的等待。直连 REST 后是 200 毫秒级 —— 演示时观众直接感知为「这系统好快」。
     * 模型路径（{@code confirmTicketOrder} 工具）**保留作兜底**：游客直接说「确认」时仍走 Agent。
     *
     * <p><b>幂等</b>：已确认过的单子返回 {@code repeated=true} 与已有订单的同构卡片，
     * 不重复出票。前端连点、网络重试、回退后再点，看到的都是同一张订单。
     *
     * @param previewId 预览单号（预览卡的 {@code previewId}）
     * @param request   可选，带 {@code visitorToken} 时用游客身份；不带则退化为 demo:anonymous
     */
    @PostMapping("/previews/{previewId}/confirm")
    public Result<Map<String, Object>> confirmPreview(
            @PathVariable("previewId") String previewId,
            @RequestBody(required = false) PreviewActionRequest request) {

        String customerKey = resolveCustomerKey(request == null ? null : request.visitorToken());
        try {
            DemoOrderService.Confirmation confirmation = orderService.confirm(previewId, customerKey);

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", confirmation.type());
            data.put("cardType", confirmation.cardType());
            // card 与 SSE tool_result 里的 card **完全同构**（同一个信封构造方法），
            // 前端两条路径可以共用同一个卡片组件
            data.put("card", ToolCards.envelope(confirmation.cardType(), confirmation.card()));
            data.put("message", confirmation.message());
            data.put("previewId", previewId);
            data.put("repeated", confirmation.repeated());
            log.info("[DEMO-ORDER] 卡片确认 {} by {} -> {}（repeated={}）", previewId, customerKey,
                    confirmation.orderRef(), confirmation.repeated());
            return Result.success(data);
        } catch (IllegalArgumentException | IllegalStateException e) {
            // service 里的文案已经是游客话术（「这个订单已经过期了…」），直接透传
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /**
     * 取消一张**尚未确认**的单子。
     *
     * <p>已出票的订单不在这里取消：它要走 {@code POST /api/demo/orders/cancel}，
     * 那条路径会先关支付窗口再退票。在待确认阶段取消一个已出票订单，
     * 会留下「票退了但支付窗口还开着」的不一致。
     */
    @PostMapping("/previews/{previewId}/cancel")
    public Result<Map<String, Object>> cancelPreview(
            @PathVariable("previewId") String previewId,
            @RequestBody(required = false) PreviewActionRequest request) {

        String customerKey = resolveCustomerKey(request == null ? null : request.visitorToken());
        try {
            Map<String, Object> data = orderService.cancelPreview(previewId, customerKey,
                    request == null ? null : request.reason());
            log.info("[DEMO-ORDER] 卡片取消 {} by {}", previewId, customerKey);
            return Result.success(data);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /** 取消订单/预约：关支付窗口 → 退票/退座 */
    @PostMapping("/orders/cancel")
    public Result<Map<String, Object>> cancel(@RequestBody CancelRequest request) {
        String customerKey = resolveCustomerKey(request == null ? null : request.visitorToken());
        if (request == null || request.orderId() == null || request.orderId().isBlank()) {
            throw ApiException.badRequest("缺少订单号");
        }
        try {
            Map<String, Object> data = orderService.cancel(request.orderId(), customerKey, request.reason());
            log.info("[DEMO-ORDER] cancel {} by {}", request.orderId(), customerKey);
            return Result.success(data);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /** 发起一次支付：返回 paymentId + 金额 + 截止时间，前端据此弹支付面板 */
    @PostMapping("/pay/prepare")
    public Result<Map<String, Object>> prepare(@RequestBody PayPrepareRequest request) {
        String customerKey = resolveCustomerKey(request == null ? null : request.visitorToken());
        if (request == null || request.orderId() == null || request.orderId().isBlank()) {
            throw ApiException.badRequest("缺少订单号");
        }
        try {
            DemoPaymentService.Payment payment = orderService.preparePayment(request.orderId(), customerKey);
            return Result.success(payment.toMap());
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /**
     * 支付结果回调（演示环境由前端按钮触发）。
     *
     * <p>result 只接受 {@code success} / {@code fail} / {@code cancel}；
     * 对已经终态的支付单是幂等的 —— 前端连点两次不会扣两次。
     */
    @PostMapping("/pay/confirm")
    public Result<Map<String, Object>> confirm(@RequestBody PayConfirmRequest request) {
        String customerKey = resolveCustomerKey(request == null ? null : request.visitorToken());
        if (request == null || request.paymentId() == null || request.paymentId().isBlank()) {
            throw ApiException.badRequest("缺少支付单号");
        }
        try {
            DemoPaymentService.Payment payment =
                    paymentService.confirm(request.paymentId(), customerKey, request.result());
            return Result.success(payment.toMap());
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    /** 支付状态轮询（前端吊起支付面板后兜底刷新） */
    @GetMapping("/pay/{paymentId}")
    public Result<Map<String, Object>> payment(@PathVariable("paymentId") String paymentId,
                                               @RequestParam(value = "visitorToken", required = false)
                                               String visitorToken) {
        String customerKey = resolveCustomerKey(visitorToken);
        return paymentService.paymentOf(paymentId)
                .filter(p -> p.customerKey() != null && p.customerKey().equals(customerKey))
                .map(p -> Result.success(p.toMap()))
                .orElseGet(() -> {
                    throw ApiException.notFound("支付单不存在：" + paymentId);
                });
    }

    private String resolveCustomerKey(String visitorToken) {
        String key = identityResolver.memoryKey(visitorToken);
        if (key == null || key.isBlank()) {
            // 演示兜底：生产环境应返回 401，让游客先领凭证
            return "demo:anonymous";
        }
        return key;
    }
}