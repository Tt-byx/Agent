package com.scenic.ai.integration.mock;

import com.scenic.ai.demo.DemoIdGenerator;
import com.scenic.ai.demo.DemoTimes;
import com.scenic.ai.integration.SecondaryGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 二消网关的演示实现（方案 §6.3 S-01：二消合单 + 一码通）。
 *
 * <p>内存态，重启即清空；单据号与门票/餐厅/支付共用 {@link DemoIdGenerator} 的全局序号，
 * 所以「PV / TQ / TO / DH / DR / PAY / SP」在演示里不会撞号。
 *
 * <p><b>核销码为什么不像随机串：</b>演示要给观众念得出来、记得住。
 * {@code SP20261211-0007} 对应的码是 {@code LS-1211-0007} ——
 * 前缀 LS（灵山）+ 日期 + 序号，扫不出来时人工也能核。
 * 真实系统里这个码应该是加密签名的一次性 ticket（防伪、防重放），
 * 这一层留给真实二消中台，本层只保证「一个码覆盖多项目」的语义。
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "mock", matchIfMissing = true)
@Slf4j
public class MockSecondaryGateway implements SecondaryGateway {

    /** 园内付费项目清单（演示数据，价格与真实景区大致对齐） */
    private static final List<Item> CATALOG = List.of(
            new Item("SC-001", "观光车全景区通票", "游客中心 / 各站点", 50, "当日不限次乘坐"),
            new Item("SC-002", "索道上行单程", "灵山大佛站", 40, "上行一次，下行需另购"),
            new Item("SC-003", "电子讲解器租借", "游客中心", 20, "当日归还，超时按半天计"),
            new Item("SC-004", "灵山素斋套餐", "梵宫素斋馆", 68, "含三菜一汤，11:00-14:00 供应"),
            new Item("SC-005", "祈福莲花灯", "五印坛城", 30, "含姓名祈福牌"),
            new Item("SC-006", "停车场小车当日", "东 / 西停车场", 15, "以入场时间计，当日不限时"));

    private final Map<String, Item> byId = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, Quote> quotes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Pass> passes = new ConcurrentHashMap<>();
    /** quoteId → passId，出单幂等（模型重试、前端连点都不会多开通票） */
    private final ConcurrentHashMap<String, String> passByQuote = new ConcurrentHashMap<>();
    private final DemoIdGenerator idGenerator;

    @Autowired
    public MockSecondaryGateway(DemoIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
        CATALOG.forEach(item -> byId.put(item.itemId(), item));
    }

    /** 单测便捷构造器 */
    public MockSecondaryGateway() {
        this(new DemoIdGenerator());
    }

    @Override
    public List<Item> items() {
        return CATALOG;
    }

    @Override
    public Quote quote(String customerKey, List<ItemQty> request) {
        Map<String, Integer> merged = new LinkedHashMap<>();
        for (ItemQty qty : request == null ? List.<ItemQty>of() : request) {
            if (qty == null || qty.itemId() == null) {
                continue;
            }
            int count = Math.max(1, Math.min(10, qty.qty()));
            merged.merge(qty.itemId().strip(), count, Integer::sum);
        }

        List<Line> lines = new ArrayList<>();
        List<String> unavailable = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Integer> entry : merged.entrySet()) {
            Item item = byId.get(entry.getKey());
            if (item == null) {
                unavailable.add(entry.getKey());
                continue;
            }
            int qty = Math.min(10, entry.getValue());
            int subtotal = item.price() * qty;
            total += subtotal;
            lines.add(new Line(item.itemId(), item.name(), item.price(), qty, subtotal));
        }

        String quoteId = idGenerator.next("SQ");
        Quote quote = new Quote(quoteId, customerKey, List.copyOf(lines), total, List.copyOf(unavailable));
        quotes.put(quoteId, quote);
        log.info("[MOCK-SECONDARY] quote {} lines={} total={} unavailable={}",
                quoteId, lines.size(), total, unavailable);
        return quote;
    }

    @Override
    public synchronized Pass book(String quoteId, String customerKey) {
        Quote quote = quotes.get(quoteId);
        if (quote == null) {
            throw new IllegalArgumentException("二消报价单不存在或已过期（" + quoteId + "），请重新询价");
        }
        if (quote.lines().isEmpty()) {
            throw new IllegalStateException("这份合单里没有可售项目，请重新选择");
        }
        String existing = passByQuote.get(quoteId);
        if (existing != null) {
            log.info("[MOCK-SECONDARY] book {} 重复提交，返回已有通票 {}", quoteId, existing);
            return passes.get(existing);
        }

        String passId = idGenerator.next("SP");
        String code = codeOf(passId);
        String validUntil = DemoTimes.now().toLocalDate().atTime(23, 59, 59).format(DemoTimes.TS);
        Pass pass = new Pass(passId, code, customerKey, quote.lines(), quote.totalPrice(),
                "CONFIRMED", LocalDateTime.now().format(DemoTimes.TS), validUntil);
        passes.put(passId, pass);
        passByQuote.put(quoteId, passId);
        log.info("[MOCK-SECONDARY] book {} -> {} code={} total={}", quoteId, passId, code,
                quote.totalPrice());
        return pass;
    }

    @Override
    public Optional<Pass> findPass(String passId) {
        return Optional.ofNullable(passes.get(passId));
    }

    @Override
    public List<Pass> listPasses(String customerKey) {
        return passes.values().stream()
                .filter(p -> customerKey != null && customerKey.equals(p.customerKey()))
                .sorted(Comparator.comparing(Pass::createdAt).reversed())
                .toList();
    }

    @Override
    public Pass cancel(String passId, String customerKey, String reason) {
        Pass pass = passes.get(passId);
        if (pass == null) {
            throw new IllegalArgumentException("通票不存在：" + passId);
        }
        if (customerKey == null || !customerKey.equals(pass.customerKey())) {
            throw new IllegalStateException("无权操作该通票（归属不匹配）");
        }
        if ("CANCELLED".equals(pass.status())) {
            return pass;
        }
        Pass cancelled = new Pass(pass.passId(), pass.code(), pass.customerKey(), pass.lines(),
                pass.totalPrice(), "CANCELLED", pass.createdAt(), pass.validUntil());
        passes.put(passId, cancelled);
        log.info("[MOCK-SECONDARY] cancel {} reason={}", passId, reason);
        return cancelled;
    }

    /** SP20261211-0007 → LS-1211-0007：日期取月日，序号沿用，便于人工核对 */
    private static String codeOf(String passId) {
        int dash = passId.indexOf('-');
        if (dash < 0 || passId.length() < dash + 5) {
            return "LS-" + passId;
        }
        String seq = passId.substring(dash + 1);
        String date = passId.substring(2, dash);
        String mmdd = date.length() >= 8 ? date.substring(4, 8) : date;
        return "LS-" + mmdd + "-" + seq;
    }
}