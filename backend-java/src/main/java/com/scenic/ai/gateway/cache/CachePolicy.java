package com.scenic.ai.gateway.cache;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 缓存的 TTL 策略（2026-11-10 · 分档 + 确定性抖动）。
 *
 * <h3>为什么要分档</h3>
 * 原来的 TTL 是一刀切 24 小时。这个数字对两类内容是错的：
 *
 * <pre>
 * 「门票多少钱」  景区调价是季度级事件，24 小时其实是**过度保守** ——
 *                 同一份答案本可以服务更久，白白多跑几次模型
 * 「大佛有多高」  通高 88 米是十几年不变的事实，24 小时**极度保守**
 * 「半天怎么玩」  路线推荐依赖开放时间与演出场次，72 小时比较合适
 * </pre>
 *
 * <p>一刀切的问题不在于「太长」或「太短」，而在于**用一个数字回答三个不同的问题**。
 * 分档之后，FACT 类能活 7 天，PRICE 类仍然 24 小时 —— 总 token 成本下降，
 * 而最容易过时的那类（票价）反而比原来管得更紧。
 *
 * <h3>为什么抖动必须是确定性的</h3>
 * 如果写入时用 {@code ThreadLocalRandom} 算 TTL，读的时候又算一次，会得到不同的值 ——
 * 同一份缓存一会儿过期一会儿不过期。这不是「随机」，这是「不确定」。
 *
 * <p>正确做法是：抖动只由 **key 本身** 决定。同一个 key 永远得到同一个系数，
 * 不同的 key 散布在 [0.9, 1.1] 区间里。
 * 这样既避免了「同一批写入同时过期造成瞬时穿透」，又保证了读路径可复现。
 *
 * <p><b>TTL 只在一处计算</b>：本类。L1 与 L2 用同一个返回值 ——
 * 两层各自算一遍是这个方案里最容易埋下的分叉（改了一处忘另一处）。
 */
@Component
public class CachePolicy {

    /** TTL 档位。名字与缓存 metadata 里的 ttl_class 一致，不要随意改（改了历史条目会读不出来） */
    public enum TtlClass {
        /** 稳定事实：景点参数、历史典故。7 天 */
        FACT,
        /** 价格类：门票、票价、优惠。24 小时 */
        PRICE,
        /** 路线类：行程规划、游览顺序。72 小时 */
        ROUTE
    }

    private final EntityExtractor extractor;
    private final long factHours;
    private final long priceHours;
    private final long routeHours;
    private final double jitterRatio;

    public CachePolicy(EntityExtractor extractor,
                       @Value("${cache.semantic.ttl.fact-hours:168}") long factHours,
                       @Value("${cache.semantic.ttl.price-hours:24}") long priceHours,
                       @Value("${cache.semantic.ttl.route-hours:72}") long routeHours,
                       @Value("${cache.semantic.jitter-ratio:0.1}") double jitterRatio) {
        this.extractor = extractor;
        this.factHours = Math.max(1, factHours);
        this.priceHours = Math.max(1, priceHours);
        this.routeHours = Math.max(1, routeHours);
        // 抖动上限 50%：再大就会让「7 天」变成「3.5 天」，失去分档的意义
        this.jitterRatio = Math.min(0.5, Math.max(0.0, jitterRatio));
        org.slf4j.LoggerFactory.getLogger(CachePolicy.class).info(
                "缓存 TTL 策略：FACT={}h, PRICE={}h, ROUTE={}h, 抖动=±{}%",
                this.factHours, this.priceHours, this.routeHours, (int) (this.jitterRatio * 100));
    }

    /**
     * 判定档位。取「最短」的那个 —— 一个问题同时问票价和景点参数时，按票价算。
     *
     * @param toolsUsed 本轮调用的工具名，用来识别路线类
     */
    public TtlClass classify(String query, List<String> toolsUsed) {
        Set<String> topics = extractor.topics(query);
        if (topics.contains("price")) {
            return TtlClass.PRICE;
        }
        if (topics.contains("itinerary")
                || (toolsUsed != null && toolsUsed.contains("recommendRoute"))) {
            return TtlClass.ROUTE;
        }
        return TtlClass.FACT;
    }

    /**
     * 该档位的基础 TTL（秒）
     */
    public long baseSeconds(TtlClass ttlClass) {
        long hours = switch (ttlClass) {
            case PRICE -> priceHours;
            case ROUTE -> routeHours;
            case FACT -> factHours;
        };
        return hours * 3600L;
    }

    /**
     * 生效 TTL = 基础 TTL × 确定性抖动系数。
     *
     * @param key 用于计算抖动的稳定标识（通常是归一化后的 query）。
     *            **不要传 {@code query.hashCode()} 之外的随机量** —— 那样读路径复现不了。
     */
    public long effectiveTtlSeconds(TtlClass ttlClass, String key) {
        long base = baseSeconds(ttlClass);
        if (jitterRatio <= 0 || key == null || key.isEmpty()) {
            return base;
        }
        // floorMod 保证非负：[0,20] - 10 → [-10, 10]
        int bucket = Math.floorMod(key.hashCode(), 21) - 10;
        double factor = 1.0 + (bucket / 10.0) * jitterRatio;
        return Math.max(60L, (long) (base * factor));   // 最短不低于 1 分钟，避免算出 0
    }

    /** 从 metadata 里的字符串还原档位；无法识别时按 FACT（向后兼容历史条目） */
    public static TtlClass parseClass(String raw) {
        if (raw == null) {
            return TtlClass.FACT;
        }
        try {
            return TtlClass.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return TtlClass.FACT;
        }
    }
}
