package com.scenic.ai.demo;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 演示单据号的**唯一生成器**（方案 §8.3 #2）。
 *
 * <p><b>为什么要收口到一个生成器：</b>改造前 {@code MockTicketGateway} 与
 * {@code MockDiningGateway} 各有一个 {@code AtomicInteger}，{@code DemoPaymentService}
 * 和 {@code DemoPreviewService} 又各有一个。前缀不同虽然不会真的编号重复，
 * 但代价是**每加一种单据（合单 BO、演出票 SH、退款 RF）就要再起一个计数器**，
 * 号段各自为政。演示时的破绽不在「重号」，而在「满屏都是 -0001」——
 * 观众看到的是一堆局部计数器，而不是一个真实系统的全局流水。
 *
 * <p>现在所有单据（TQ 报价 / TO 门票订单 / DH 锁位 / DR 餐厅预约 / PAY 支付单 /
 * PV 预览单 / 以后新增的前缀）都从这里取号，**全局单调递增**，
 * 演示里能自然出现 {@code TO20261210-0007} 这种「今天第 7 张单」的真实感。
 *
 * <p><b>格式不变</b>：{@code 前缀 + yyyyMMdd + "-" + 4 位序号}。
 * 现有测试和前端都按 {@code ^[A-Z]{2}\d{8}-\d{4}$} 这种形状识别单据号，
 * 换格式等于让「查询订单」「去支付」这些按钮全部失效，所以这里只合并计数器、不改格式。
 * 序号超过 9999 时自然变成 5 位（不会截断），宁可难看也不能重号。
 *
 * <p>内存态：重启后序号从 1 重新开始，与各 Mock 网关「重启即清空」的语义一致。
 *
 * <p><b>为什么放在 demo 包而不是 integration 包：</b>生产环境的单据号由票务/餐饮系统
 * 自己下发，这个生成器**只在演示态存在**。{@code integration.mock} 各网关引用它，
 * 属于演示脚手架内部的共享，不构成「业务层依赖具体网关实现」的接缝倒挂 ——
 * 真实接缝仍然是 {@code TicketGateway} / {@code DiningGateway} 两个接口。
 */
@Component
public class DemoIdGenerator {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 全局序号：跨网关、跨单据类型共享，保证「今天第 N 张单」在全系统唯一 */
    private final AtomicInteger seq = new AtomicInteger(0);

    /**
     * 生成下一个单据号。
     *
     * @param prefix 单据前缀，例如 {@code TO}（门票订单）、{@code DR}（餐厅预约）
     * @return 形如 {@code TO20261210-0001}
     */
    public String next(String prefix) {
        return prefix + LocalDate.now().format(DAY) + "-"
                + String.format("%04d", seq.incrementAndGet());
    }
}