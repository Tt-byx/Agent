package com.scenic.ai.integration.http;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * HTTP 适配器的公共构造逻辑：base-url 校验、连接/读取超时、可选鉴权头。
 *
 * <p>三个适配器共用，避免「门票配了超时、餐厅忘了配」这类不一致。
 * 真实对接如果用的是 OAuth2 / 签名，改这一处即可。
 */
final class HttpGatewaySupport {

    private HttpGatewaySupport() {
    }

    static RestClient build(ExternalGatewayProperties properties, String baseUrl, String name) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException(
                    "demo.gateway.mode=http 时必须配置 demo.gateway." + name + "-base-url");
        }

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getTimeoutMs());
        factory.setReadTimeout(properties.getTimeoutMs());

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory);

        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            builder.defaultHeader(properties.getApiKeyHeader(), properties.getApiKey());
        }
        return builder.build();
    }
}
