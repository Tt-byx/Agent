package com.scenic.ai.integration.http;

import com.scenic.ai.integration.TicketGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Optional;

/**
 * 门票系统的 HTTP 适配器骨架。
 *
 * <p><b>默认不启用</b>：只有 {@code demo.gateway.mode=http} 时才装配。
 * 这里给出的是「和外部系统约定好即可工作」的最小实现；
 * 真实对接时通常只需要改三处：鉴权头、错误码映射、字段名映射。
 *
 * <p>外部契约（详见 docs/外部系统对接说明.md）：
 * <pre>
 * POST /tickets/quote        {visitorType,count,visitDate} -> Quote
 * POST /tickets/orders       {quoteId,customerKey,visitorName,phone} -> Order
 * POST /tickets/orders/{id}/cancel {customerKey,reason} -> Order
 * GET  /tickets/orders/{id}  -> Order
 * GET  /tickets/orders?customerKey=xxx -> Order[]
 * </pre>
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "http")
@Slf4j
public class HttpTicketGateway implements TicketGateway {

    private final RestClient client;

    public HttpTicketGateway(ExternalGatewayProperties properties) {
        this.client = HttpGatewaySupport.build(properties, properties.getTicketBaseUrl(), "ticket");
        log.info("[TICKET-GATEWAY] HTTP 模式：{}", properties.getTicketBaseUrl());
    }

    @Override
    public Quote quote(QuoteRequest request) {
        return client.post().uri("/tickets/quote")
                .body(request).retrieve().body(Quote.class);
    }

    @Override
    public Order book(BookRequest request) {
        return client.post().uri("/tickets/orders")
                .body(request).retrieve().body(Order.class);
    }

    @Override
    public Order cancel(String orderId, String customerKey, String reason) {
        return client.post().uri("/tickets/orders/{id}/cancel", orderId)
                .body(new CancelRequest(customerKey, reason))
                .retrieve().body(Order.class);
    }

    @Override
    public Optional<Order> findOrder(String orderId) {
        return Optional.ofNullable(
                client.get().uri("/tickets/orders/{id}", orderId)
                        .retrieve().body(Order.class));
    }

    @Override
    public List<Order> listOrders(String customerKey) {
        Order[] orders = client.get().uri("/tickets/orders?customerKey={key}", customerKey)
                .retrieve().body(Order[].class);
        return orders == null ? List.of() : List.of(orders);
    }

    private record CancelRequest(String customerKey, String reason) {}
}
