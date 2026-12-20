package com.scenic.ai.service.dispatch;

import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.agent.tools.ScenicTools;
import com.scenic.ai.observability.AgentMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 分层分流器：能确定路径的请求不交给模型决策（2026-11-14）。
 *
 * <h2>设计原则：规则的边界要窄</h2>
 * <p>宁可<b>漏判</b>（走 Agent，多花一次调用），也不能<b>错判</b>
 * （用户问复杂问题，却收到「你好，有什么可以帮您」）。
 * 所以每条规则都要求「多条件同时命中」，并且显式排除需要判断的变体。
 *
 * <p>这条原则不是口号，它决定了下面每一个常量的取舍：
 * <ul>
 *   <li>{@link #SHOW_ENTITY} 里<b>没有</b>「梵宫」「灯光秀」—— 场次源
 *       （{@code resources/spot-schedule.yml} → {@code SpotScheduleService}）里
 *       只有九龙灌浴与吉祥愿。把「梵宫」放进来，「梵宫几点开门」就会命中
 *       「几点 + 梵宫」→ 去查演出时刻 → 返回「没有找到『梵宫』的演出信息」。
 *       这是典型的错判：**答了一个没人问的问题**。</li>
 *   <li>{@link #KNOWN_CITIES} 必须与 {@code ScenicTools.CITY_COORDS} 完全一致。
 *       两边不一致时，「杭州天气」会被静默答成「无锡天气」—— 用户不会报错，
 *       只会觉得这个系统在胡说。</li>
 *   <li>{@link #MULTI_INTENT} 把「演出几点开始，门票多少钱」这类多诉求问题赶回 Agent。
 *       快路径只会回答它认出来的那一个意图，其余诉求会被静默丢掉。</li>
 * </ul>
 *
 * <h2>为什么没有中间那层小模型分类</h2>
 * <p>需要标注数据、训练、部署、监控，收益是多覆盖一些长尾意图。但：
 * 规则层已经吃掉高频的明确请求，剩下的长尾交给 Agent 本来也不会答错。
 * 这一层的位置留在 {@link RouteDecision} 的注释里，数据够了可以直接插在
 * {@link #decide} 与 {@link #execute} 之间，不需要改调用方。
 *
 * <h2>快路径的两个约束（见 ChatServiceImpl 的调用点）</h2>
 * <ol>
 *   <li><b>要写滑窗</b>：不写的话下一轮的「它几点结束」找不到指代对象；</li>
 *   <li><b>不写答案缓存</b>：寒暄与天气是高频短答案，写进 pgvector 会把真正需要缓存的知识型答案挤掉。</li>
 * </ol>
 */
@Component
@Slf4j
public class QueryDispatcher {

    /** 整句匹配才算寒暄，且长度受限 —— 防止「你好，我想问下门票」被误判 */
    private static final Set<String> GREETINGS = Set.of(
            "你好", "您好", "hi", "hello", "在吗", "谢谢", "多谢",
            "再见", "拜拜", "好的", "收到", "嗯", "ok");

    /** 问时间的说法 */
    private static final List<String> TIME_ASK =
            List.of("几点", "什么时候", "何时", "开始时间", "还有多久", "多久开始", "下一场");

    /**
     * 有<b>排期</b>的演出实体。刻意不含「梵宫」「灯光秀」—— 它们没有场次数据，
     * 放进来会把「梵宫几点开门」骗到演出查询上去。见类注释。
     *
     * <p>「开演」放在这里而<b>不是</b> {@link #TIME_ASK}：它表达的是「演出」这个实体，
     * 不表达「问时间」。放错位置的后果是「还有多久开演」只命中时间词、命中不到实体词，
     * 被判成 AGENT —— 这正是单测第 10 条抓出来的。
     */
    private static final List<String> SHOW_ENTITY =
            List.of("演出", "表演", "场次", "开演", "九龙灌浴", "吉祥愿", "吉祥颂");

    /**
     * 排期表里的具体演出名，用于抽取查询目标（顺序即优先级）。
     *
     * <p>2026-12-10 · 场次源改到 {@code spot-schedule.yml}（见 {@code SpotScheduleService}）后，
     * 正式名是《吉祥愿》；《吉祥颂》已于 2026-01-20 起停演，但游客和模型都还在说旧名，
     * 所以旧名保留在名单里 —— 分流到同一个工具，由工具回答「已停演、现在叫吉祥愿」。
     * 删掉旧名会让「吉祥颂几点」掉回 AGENT 路径，多绕一圈还得不到更好的答案。
     */
    private static final List<String> SHOW_NAMES = List.of("九龙灌浴", "吉祥愿", "吉祥颂");

    /** 问「演出几点」但没点名时，默认答场次最多的那个 */
    private static final String DEFAULT_SHOW = "九龙灌浴";

    private static final List<String> WEATHER_ASK =
            List.of("天气", "气温", "下雨", "冷不冷", "热不热", "多少度", "有雨", "带伞");

    /** 一旦出现这些词，说明用户要的不是「天气数据」而是「判断」，必须交给 Agent */
    private static final List<String> WEATHER_JUDGE =
            List.of("适合", "要不要", "该不该", "建议", "值不值得", "能不能去", "穿什么衣服");

    /**
     * 多诉求信号：出现任何一个，说明问题不止「查一个数」，交给 Agent 综合回答。
     * 否则「演出几点开始，门票多少钱」只会答前半句，后半句被静默丢掉。
     */
    private static final List<String> MULTI_INTENT =
            List.of("门票", "多少钱", "票价", "价格", "路线", "怎么走", "推荐", "怎么玩", "攻略");

    /** 必须与 ScenicTools.CITY_COORDS 保持一致；不一致会导致「静默答错城市」 */
    private static final List<String> KNOWN_CITIES =
            List.of("无锡", "上海", "南京", "苏州", "杭州", "北京");

    /** 景区在无锡，游客问天气多半是问本地 */
    private static final String DEFAULT_CITY = "无锡";

    private static final String DIRECT_REPLY =
            "您好，我是灵山胜境 AI 导览。可以问我景点介绍、门票价格、演出时刻、游览路线，或者实时天气。";

    private final ScenicTools scenicTools;
    private final AgentMetrics metrics;
    private final boolean enabled;

    public QueryDispatcher(ScenicTools scenicTools,
                           AgentMetrics metrics,
                           @Value("${agent.dispatch.enabled:true}") boolean enabled) {
        this.scenicTools = scenicTools;
        this.metrics = metrics;
        this.enabled = enabled;
        log.info("[DISPATCH] 分流器就绪：enabled={}，城市 {} 个，寒暄词 {} 个",
                enabled, KNOWN_CITIES.size(), GREETINGS.size());
    }

    /**
     * 只做判定，不执行 —— 便于单测逐条对照标注样本。
     *
     * <p>分流指标在这里打点（而不是调用方）：决策是分流器的产物，
     * 谁调它都应该被统计到；放在调用方则会随入口数量重复实现。
     */
    public RouteDecision decide(String question) {
        RouteDecision decision = doDecide(question);
        metrics.routeDispatched(decision.name());
        if (decision.isFastPath()) {
            log.info("[DISPATCH] {} → {}（跳过 Agent 循环）", question, decision);
        }
        return decision;
    }

    private RouteDecision doDecide(String question) {
        if (!enabled || question == null || question.isBlank()) {
            return RouteDecision.AGENT;
        }
        String q = normalize(question);

        if (isPureGreeting(q)) {
            return RouteDecision.DIRECT;
        }

        // 多诉求优先排除：宁可漏判
        if (containsAny(q, MULTI_INTENT)) {
            return RouteDecision.AGENT;
        }

        if (containsAny(q, TIME_ASK) && containsAny(q, SHOW_ENTITY)) {
            return RouteDecision.FIXED_SHOW_TIME;
        }

        if (containsAny(q, WEATHER_ASK) && !containsAny(q, WEATHER_JUDGE)) {
            return RouteDecision.FIXED_WEATHER;
        }

        return RouteDecision.AGENT;
    }

    /**
     * 执行快路径。返回 {@link Optional#empty()} 表示「这次快路径没成，请回落 Agent」。
     *
     * <p><b>为什么返回 Optional 而不是直接抛</b>：快路径是<b>优化</b>，不是<b>依赖</b>。
     * 它失败时系统的行为应该等价于「没有这层优化」，而不是新增一个失败点。
     * Agent 路径本来就有完整的兜底（工具失败转成文本回灌给模型，模型自己换策略或如实说明）；
     * 快路径如果让异常穿透到 ChatServiceImpl，用户收到的就是 500 —— 一个原本不存在的故障。
     *
     * <p><b>注意这里的分层</b>：
     * <ul>
     *   <li>{@code decision} 不是快路径 → 抛 {@link IllegalArgumentException}，
     *       <b>不</b>被下面的 catch 吞掉。那是调用方的编程错误，静默回落会把 bug 藏起来；</li>
     *   <li>工具抛异常、或返回空答案 → 记 {@code dispatch_fast_path} 降级、返回 empty，
     *       由调用方回落到 Agent。</li>
     * </ul>
     *
     * <p>现状说明：目前三条快路径用到的两个工具里，{@code queryWeather} 内部已经
     * try/catch 了整个 HTTP 调用（失败返回文本），{@code getNextShowTime} 只查常量表。
     * 也就是说这层兜底<b>现在不会被触发</b> —— 它是防御性的，防的是「以后有人给工具加了
     * 远程调用或新的解析逻辑」。把它写在这里的成本是三行，不写的代价是某天线上多一个 500。
     */
    public Optional<AgentLoop.Result> execute(String question, RouteDecision decision) {
        if (!decision.isFastPath()) {
            // 编程错误，不是运行时故障 —— 不能被 catch 吞成「回落 Agent」
            throw new IllegalArgumentException("AGENT 路径不由此方法执行");
        }

        try {
            String answer = switch (decision) {
                case DIRECT -> DIRECT_REPLY;
                case FIXED_SHOW_TIME -> scenicTools.getNextShowTime(extractShow(question));
                case FIXED_WEATHER -> scenicTools.queryWeather(extractCity(question));
                // 上面 isFastPath 已拦住，走到这里说明枚举新增了快路径但忘了加分支
                case AGENT -> throw new IllegalStateException("unreachable");
            };

            // 空答案同样是「这次快路径没成」：把空字符串发给用户，比走一次 Agent 更糟
            if (answer == null || answer.isBlank()) {
                metrics.degrade("dispatch_fast_path");
                log.warn("[DISPATCH] 快路径 {} 返回空答案，回落 Agent", decision);
                return Optional.empty();
            }

            log.info("[DISPATCH] 快路径命中 {}，跳过 Agent 循环", decision);
            return Optional.of(new AgentLoop.Result(answer, List.of(), 0, true, "FAST_" + decision.name()));

        } catch (Exception e) {
            // 只 catch 工具与抽取逻辑的运行时故障；编程错误已经在上面拦掉了
            metrics.degrade("dispatch_fast_path");
            log.warn("[DISPATCH] 快路径 {} 执行失败，回落 Agent：{}", decision, e.getMessage(), e);
            return Optional.empty();
        }
    }

    // ─────────────────────────── 规则实现 ───────────────────────────

    /** 去掉空白与标点并转小写：让「你好！」「你好。」「HI」落到同一形态 */
    private String normalize(String s) {
        return s.replaceAll("[\\s，。！？、,.!?~…：:；;]", "").toLowerCase();
    }

    private boolean isPureGreeting(String q) {
        // 长度兜底：超过 6 个字的句子即使包含问候也不是纯寒暄
        return q.length() <= 6 && GREETINGS.contains(q);
    }

    private boolean containsAny(String text, List<String> words) {
        return words.stream().anyMatch(text::contains);
    }

    /** 先匹配具体演出名；都是泛称时兜底场次最多的那个 */
    private String extractShow(String question) {
        for (String show : SHOW_NAMES) {
            if (question.contains(show)) {
                return show;
            }
        }
        return DEFAULT_SHOW;
    }

    private String extractCity(String question) {
        return KNOWN_CITIES.stream()
                .filter(question::contains)
                .findFirst()
                .orElse(DEFAULT_CITY);
    }

    // ─────────────────────────── 仅测试可见 ───────────────────────────

    /** 供单测核对「分流器支持的城市」与「天气工具支持的城市」是否一致 */
    static List<String> knownCities() {
        return KNOWN_CITIES;
    }
}
