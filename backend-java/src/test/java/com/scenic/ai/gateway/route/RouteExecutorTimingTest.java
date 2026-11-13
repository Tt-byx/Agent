package com.scenic.ai.gateway.route;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 熔断计时的两个关键行为（2026-11-10 · 缺陷 17）。
 *
 * <p>这两个点都属于「配置改了但没人能看出对不对」的类型：
 * TTFT 和总时长在正常流量下差别很小（都是几百毫秒到几秒），
 * 只有长回答才会拉开 —— 而那时已经在误熔断了。
 */
class RouteExecutorTimingTest {

    @Test
    @DisplayName("缺陷 17b：没打首字点时，计时器回退成总时长（同步路径的行为）")
    void withoutFirstByte_fallsBackToTotal() throws Exception {
        RouteExecutor.RouteTiming timing = new RouteExecutor.RouteTiming();
        Thread.sleep(60);

        long elapsed = timing.elapsedForBreaker();

        assertFalse(timing.hasFirstByte());
        assertTrue(elapsed >= 50, "没打点时应当按「到现在为止」算，实际 " + elapsed + "ms");
    }

    @Test
    @DisplayName("缺陷 17b：打了首字点后，计时停在首字时刻 —— 长回答不再被算成慢调用")
    void withFirstByte_stopsAtFirstByte() throws Exception {
        RouteExecutor.RouteTiming timing = new RouteExecutor.RouteTiming();
        Thread.sleep(50);
        timing.markFirstByte();
        long atMark = timing.elapsedForBreaker();

        // 模拟「流继续跑很久」：首字之后又过了 200ms
        Thread.sleep(200);
        long later = timing.elapsedForBreaker();

        assertEquals(atMark, later,
                "打点之后计时应冻结在首字时刻；否则长回答会被误判成慢调用");
        assertTrue(later < 150,
                "首字约 50ms，不应当随后续流式输出增长到 " + later + "ms");
    }

    @Test
    @DisplayName("缺陷 17b：重复打点只认第一次")
    void markFirstByteIsIdempotent() throws Exception {
        RouteExecutor.RouteTiming timing = new RouteExecutor.RouteTiming();
        timing.markFirstByte();
        long first = timing.elapsedForBreaker();

        Thread.sleep(100);
        timing.markFirstByte();   // 第二个增量到达，不应覆盖
        long second = timing.elapsedForBreaker();

        assertEquals(first, second, "首字时刻只能记一次");
    }

    @Test
    @DisplayName("缺陷 17a：4xx 类异常被 ignoreExceptions 移出统计")
    void clientErrorsAreIgnored() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(1))
                .ignoreExceptions(IllegalArgumentException.class)
                .build();
        CircuitBreaker breaker = CircuitBreaker.of("test", config);

        // 4 个「请求本身有问题」的异常
        for (int i = 0; i < 4; i++) {
            breaker.onError(10, TimeUnit.MILLISECONDS, new IllegalArgumentException("400 bad request"));
        }

        assertEquals(0, breaker.getMetrics().getNumberOfFailedCalls(),
                "被忽略的异常既不算成功也不算失败，必须直接移出统计");
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(),
                "4xx 不该把候选打成「不可用」—— 它只是这几个请求有问题");
    }

    @Test
    @DisplayName("对照组：真正的服务端错误仍然计入失败率")
    void serverErrorsStillCount() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(1))
                .ignoreExceptions(IllegalArgumentException.class)
                .build();
        CircuitBreaker breaker = CircuitBreaker.of("test2", config);

        for (int i = 0; i < 4; i++) {
            breaker.onError(10, TimeUnit.MILLISECONDS, new IllegalStateException("500 server error"));
        }

        assertEquals(4, breaker.getMetrics().getNumberOfFailedCalls());
        assertEquals(CircuitBreaker.State.OPEN, breaker.getState(),
                "5xx 才是「模型不可用」，必须能触发熔断");
    }
}
