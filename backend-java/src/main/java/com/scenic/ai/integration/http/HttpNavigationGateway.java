package com.scenic.ai.integration.http;

import com.scenic.ai.integration.NavigationGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * 景区导航系统的 HTTP 适配器骨架（默认不启用）。
 *
 * <p>外部契约：
 * <pre>
 * GET  /navigation/facilities?type=卫生间   -> Facility[]
 * GET  /navigation/route?from=&to=          -> Route
 * GET  /navigation/nearest?type=&from=      -> Route
 * </pre>
 *
 * <p>如果外部地图返回的是 polyline（而不是 points 数组），
 * 在 {@link #nearest} 里解码后转换成 {@link Route#points()} 即可，前端无需改动。
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "http")
@Slf4j
public class HttpNavigationGateway implements NavigationGateway {

    private final RestClient client;

    public HttpNavigationGateway(ExternalGatewayProperties properties) {
        this.client = HttpGatewaySupport.build(properties, properties.getNavigationBaseUrl(), "navigation");
        log.info("[NAV-GATEWAY] HTTP 模式：{}", properties.getNavigationBaseUrl());
    }

    @Override
    public List<Facility> facilities(String type) {
        Facility[] list = client.get()
                .uri("/navigation/facilities?type={type}", type)
                .retrieve().body(Facility[].class);
        return list == null ? List.of() : List.of(list);
    }

    @Override
    public Route route(String fromName, String toName) {
        return client.get()
                .uri("/navigation/route?from={from}&to={to}", fromName, toName)
                .retrieve().body(Route.class);
    }

    @Override
    public Route nearest(String type, String fromName) {
        return client.get()
                .uri("/navigation/nearest?type={type}&from={from}", type, fromName)
                .retrieve().body(Route.class);
    }
}
