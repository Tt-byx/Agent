package com.scenic.ai;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@MapperScan("com.scenic.ai.mapper")
@EnableAsync
// 2026-12-09：演示支付需要「超时关单」兜底扫描（DemoOrderService#sweep），
// 没有这个注解 @Scheduled 不会生效 —— 表现是订单过期了还挂着待支付，演示时一眼假。
@EnableScheduling
public class ScenicAiApplication {

    public static void main(String[] args) {
        SpringApplication.run(ScenicAiApplication.class, args);
    }
}
