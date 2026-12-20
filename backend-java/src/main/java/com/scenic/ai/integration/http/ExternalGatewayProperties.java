package com.scenic.ai.integration.http;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 外部系统接入配置。
 *
 * <p>演示默认 {@code demo.gateway.mode=mock}，不会加载下面的 Http*Gateway。
 * 上线时把模式改成 {@code http}，并填好三个 base-url：
 *
 * <pre>
 * demo:
 *   gateway:
 *     mode: http
 *     ticket-base-url: https://ticketing.example.com/api
 *     dining-base-url: https://dining.example.com/api
 *     navigation-base-url: https://map.example.com/api
 * </pre>
 *
 * <p>接口契约见 {@code docs/外部系统对接说明.md}。
 */
@Data
@Component
@ConfigurationProperties(prefix = "demo.gateway")
public class ExternalGatewayProperties {

    /** mock / http */
    private String mode = "mock";

    private String ticketBaseUrl;
    private String diningBaseUrl;
    private String navigationBaseUrl;

    /** 外部接口超时（毫秒）。必须小于 agent.tool.timeout-ms，否则工具先超时。 */
    private int timeoutMs = 8000;

    /** 外部接口鉴权 key（可选；放环境变量，不要进仓库）。 */
    private String apiKey;

    /** 鉴权头名称，默认 Authorization。 */
    private String apiKeyHeader = "Authorization";
}
