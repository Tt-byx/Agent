package com.scenic.ai.agent.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按意图裁剪工具集（方案 §2.7 ③）。
 *
 * <h2>要解决的问题：首 token 花在「看工具说明书」上</h2>
 * <p>27 个工具的 {@code @Tool} 描述 + 参数 schema 会随每次请求一起发给模型。
 * 实测这部分约 2.4~3k token —— 模型还没开始思考，就先读完一份说明手册。
 * 后果有两个：首字延迟抬高；工具越多，模型挑错工具的几率越大
 * （「问卫生间在哪」被答成「门票半价政策」这类）。
 *
 * <h2>做法：意图 → 白名单，但**边界要窄**</h2>
 * <p>和 {@code QueryDispatcher} 同一条原则：宁可漏判（退回全量工具，多花一点 token），
 * 也不能错判（把游客真正要用的工具裁掉了，模型只能编）。所以：
 * <ul>
 *   <li><b>命中多个意图 → 退回全量</b>。演示主线的「帮我把票和饭都订好」同时命中
 *       票务与餐饮，就必须让模型同时看得到两边的工具；</li>
 *   <li><b>没有命中任何意图 → 退回全量</b>。问候、追问、含糊的问题都属于这一类；</li>
 *   <li><b>确认 / 付款 / 查订单有自己的白名单</b>，否则游客只说「确认」时无从判断是哪种单；</li>
 *   <li><b>每个白名单都带知识库与记忆工具</b>：它们是所有意图的公共底座，
 *       裁掉它们省不了多少 token，却会让回答失去依据。</li>
 * </ul>
 *
 * <h2>为什么放在 ChatServiceImpl 调、而不是塞进 AgentLoop</h2>
 * <p>AgentLoop 已经有两个「可注入工具箱」的入口（多 Agent 编排用），
 * 裁剪只是**在调用前派生一个子工具箱**（{@code AgentToolbox.view}）。
 * 放进循环里会让「一次请求用哪套工具」这个决策散在两个地方，
 * 也会让多 Agent 的 Supervisor 莫名其妙被裁一次。
 */
@Component
@Slf4j
public class ToolSelector {

    /** 公共底座：任何意图都保留 */
    private static final List<String> BASE = List.of("searchKnowledgeBase", "rememberVisitorPreference");

    /** 意图 → 关键词（顺序即优先级，命中多个就走全量） */
    private static final Map<String, List<String>> INTENTS = new LinkedHashMap<>();
    /** 意图 → 允许的工具 */
    private static final Map<String, List<String>> PROFILES = new LinkedHashMap<>();

    static {
        INTENTS.put("SUPPORT", List.of("投诉", "抱怨", "不满意", "服务态度", "宰客", "坑人",
                "失物", "丢了", "遗失", "捡到", "走散", "走失", "找东西", "找孩子"));
        INTENTS.put("TICKET", List.of("门票", "买票", "订票", "票价", "半价", "免票", "余票", "出票",
                "学生票", "成人票", "老人票", "儿童票", "军人票", "入园", "预订门票", "预售",
                // 「把票和饭都订好」这种口语里，动作词和「票」是分开的（订+好），
                // 只认「订票」会漏判 —— 而漏判的代价是整句话被判成单意图（只剩餐厅工具）。
                "把票", "张票", "个票", "要票", "买张", "订张", "买两", "订两"));
        INTENTS.put("DINING", List.of("餐厅", "吃饭", "吃的", "好吃", "订位", "订餐", "餐位", "饭",
                "素斋馆", "素食馆", "午饭", "晚饭", "早饭", "点什么", "订个位", "订座", "个位子"));
        INTENTS.put("SECONDARY", List.of("二消", "观光车", "索道", "讲解器", "莲花灯", "祈福牌",
                "停车", "通票", "一码通", "核销", "园内买", "园内花"));
        INTENTS.put("NAV", List.of("行程", "规划", "离园", "晚到", "怎么走", "怎么去", "路线", "导航", "卫生间", "洗手间", "厕所",
                "医务室", "母婴室", "充电宝", "观光车站", "出口", "多远", "步行", "在哪个位置"));
        INTENTS.put("WEATHER", List.of("天气", "气温", "下雨", "多少度", "冷不冷", "热不热", "带伞"));
        INTENTS.put("ORDER", List.of("我的订单", "我订的", "待支付", "没付款", "付款", "支付", "付钱",
                "取消订单", "退票", "退订", "我的预约", "核销码在哪"));
        INTENTS.put("CONFIRM", List.of("确认", "就这个", "下单吧", "就它了", "定了吧", "付了吧"));
        INTENTS.put("GUIDE", List.of("介绍", "讲解", "历史", "典故", "好玩", "值得", "看点", "推荐",
                "游览顺序", "怎么玩", "攻略", "大佛", "梵宫", "九龙灌浴", "五印坛城", "祥符禅寺",
                "五智门", "多高", "多大", "演出", "场次", "几点"));

        PROFILES.put("SUPPORT", List.of("submitComplaint", "reportLostItem", "listMySupportRequests",
                "findNearestFacility"));
        PROFILES.put("TICKET", List.of("calculateTicketPrice", "calculateOptimalTicketPlan",
                "previewTicketOrder", "confirmTicketOrder", "listMyOrders"));
        PROFILES.put("DINING", List.of("listRestaurants", "previewRestaurantReservation",
                "confirmRestaurantReservation", "listMyOrders"));
        PROFILES.put("SECONDARY", List.of("listSecondaryItems", "previewSecondaryOrder",
                "confirmSecondaryOrder", "listMyPasses", "listMyOrders"));
        PROFILES.put("NAV", List.of("findNearestFacility", "planRoute", "checkSpotStatus",
                "recommendRoute", "planDay"));
        PROFILES.put("WEATHER", List.of("queryWeather", "planDay"));
        PROFILES.put("ORDER", List.of("listMyOrders", "listUnpaidOrders", "payOrder",
                "cancelTicketOrder", "cancelRestaurantReservation", "listMyPasses"));
        PROFILES.put("CONFIRM", List.of("confirmTicketOrder", "confirmRestaurantReservation",
                "confirmSecondaryOrder", "listMyOrders", "payOrder"));
        PROFILES.put("GUIDE", List.of("checkSpotStatus", "getNextShowTime", "recommendRoute", "planDay",
                "queryWeather"));
    }

    /** 全量工具的「说明书体积」缓存：按名字记住每个工具的大致 token 数 */
    private final boolean enabled;

    public ToolSelector(@Value("${agent.tool-routing.enabled:true}") boolean enabled) {
        this.enabled = enabled;
        log.info("[TOOL-PLAN] 按意图裁剪工具集：enabled={}，{} 个意图白名单（命中多个或没命中都退回全量）",
                enabled, PROFILES.size());
    }

    /**
     * 裁剪结果。
     *
     * @param intent      命中的意图；{@code FULL} 表示没裁
     * @param toolbox     实际使用的工具箱
     * @param savedTokens 相比全量省下的 schema token（粗估，只用于日志/展示）
     */
    public record Plan(String intent, AgentToolbox toolbox, int toolCount, int fullCount,
                       int savedTokens) {
        public boolean reduced() {
            return toolCount < fullCount;
        }
    }

    /**
     * 给这轮问题挑一套工具。
     *
     * @param question 游客这一轮说的话
     * @param full     全量工具箱（Spring 主工具箱）
     */
    public Plan select(String question, AgentToolbox full) {
        if (!enabled || full == null || question == null || question.isBlank()) {
            return fullPlan("FULL", full);
        }
        Set<String> hit = classify(question);

        // 多个意图 = 一件事里有好几件要做（「订票 + 订饭」）→ 必须给全量，
        // 少给一个就会出现「模型只做了一半，还理直气壮地收尾」。
        if (hit.size() != 1) {
            if (hit.size() > 1) {
                log.info("[TOOL-PLAN] 命中多个意图 {}，退回全量工具集（{} 个）", hit, full.size());
            }
            return fullPlan("FULL", full);
        }

        String intent = hit.iterator().next();
        List<String> allowed = new ArrayList<>(BASE);
        allowed.addAll(PROFILES.get(intent));

        // 白名单里的名字必须真实存在：工具改名后这里会静默少一个 —— 那才是最隐蔽的事故
        List<String> existing = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String name : allowed) {
            if (full.toolNames().contains(name)) {
                existing.add(name);
            } else {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            log.warn("[TOOL-PLAN] 白名单里有不存在的工具 {}（工具改名了？），已跳过；"
                    + "缺工具可能导致该意图答不出来，请同步更新 ToolSelector", missing);
        }
        if (existing.size() < 2) {
            // 白名单失效（比如工具全被改名）时不能给模型一个空工具箱
            return fullPlan("FULL", full);
        }

        AgentToolbox sub = full.view(existing);
        int saved = specCost(full, full.toolNames()) - specCost(full, sub.toolNames());
        Plan plan = new Plan(intent, sub, sub.size(), full.size(), Math.max(0, saved));
        log.info("[TOOL-PLAN] intent={} 工具集 {}→{}，省约 {} token schema；本步工具：{}",
                intent, plan.fullCount(), plan.toolCount(), plan.savedTokens(), sub.toolNames());
        return plan;
    }

    private Plan fullPlan(String intent, AgentToolbox full) {
        return full == null
                ? new Plan(intent, null, 0, 0, 0)
                : new Plan(intent, full, full.size(), full.size(), 0);
    }

    /**
     * 判定这句话命中了哪些意图（包级可见：单测要逐条核对标注样本）。
     *
     * <p>返回 {@code Set} 而不是单个意图 —— 「命中几个」本身就是决策依据：
     * 0 个（判不出）和 2 个以上（一件事里好几件）都必须退回全量。
     */
    static Set<String> classify(String question) {
        Set<String> hit = new LinkedHashSet<>();
        if (question == null || question.isBlank()) {
            return hit;
        }
        String q = normalize(question);
        for (Map.Entry<String, List<String>> entry : INTENTS.entrySet()) {
            if (containsAny(q, entry.getValue())) {
                hit.add(entry.getKey());
            }
        }
        return hit;
    }

    /** 粗估「工具说明书」的 token：描述 + 参数 schema 的字符数 / 2（中文一字≈1 token，混合取 2 字/token） */
    private int specCost(AgentToolbox toolbox, List<String> names) {
        int chars = 0;
        for (dev.langchain4j.agent.tool.ToolSpecification spec : toolbox.specifications()) {
            if (!names.contains(spec.name())) {
                continue;
            }
            chars += spec.name().length();
            chars += spec.description() == null ? 0 : spec.description().length();
            chars += spec.parameters() == null ? 0 : spec.parameters().toString().length();
        }
        return chars / 2;
    }

    private static String normalize(String s) {
        return s.replaceAll("[\\s，。！？、,.!?~…：:；;]", "").toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** 仅测试可见：白名单里的每个名字都必须是真实工具（由单测对 AgentToolbox 的 toolNames 校验） */
    static Map<String, List<String>> profiles() {
        return PROFILES;
    }

    static List<String> base() {
        return BASE;
    }
}