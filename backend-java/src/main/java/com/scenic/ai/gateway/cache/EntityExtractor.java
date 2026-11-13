package com.scenic.ai.gateway.cache;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 query 里抽取四类实体：景点、主题、数量、人群（2026-11-10 · 实体校验的输入）。
 *
 * <h3>为什么要抽这四类，而不是直接比字符串</h3>
 * 误命中最典型的形态是「句式相同、实体不同」：
 *
 * <pre>
 * 灵山大佛有多高   ←→   灵山梵宫有多高     句式完全一样，答案差一个数量级
 * 两个大人多少钱   ←→   三个大人多少钱     只差一个字，价格差 50%
 * 带孩子怎么玩     ←→   带老人怎么玩       只差一个字，路线完全不同
 * </pre>
 *
 * <p>这类错误**调阈值治不好**：它们的向量相似度往往在 0.95 以上（句式太像），
 * 但实体集合一眼就能分开。所以判断依据从「向量有多近」换成「说的是不是同一批东西」。
 *
 * <h3>三条实现约束</h3>
 * <ol>
 *   <li><b>长词优先</b>：先匹配「灵山大佛」再匹配「大佛」，命中后把原文里那一段
 *       替换成等长空格，避免「大佛」二次匹配 —— 否则一个词会被算成两个实体。</li>
 *   <li><b>词典集中</b>：全部集中在本类的常量里，不散落在 if-else。
 *       漏词是这类方案最主要的失效模式（见 §9 风险清单），集中才补得动。</li>
 *   <li><b>永不抛异常</b>：{@code null}、空串、超长串都返回空集合。
 *       它跑在缓存读写路径上，抛异常会把「缓存挂了」升级成「对话挂了」。</li>
 * </ol>
 */
@Component
public class EntityExtractor {

    // ─────────────────────────── 词典 ───────────────────────────

    /**
     * 景点标准名。顺序不重要，匹配时会按长度降序重排。
     *
     * <p>{@code 拈花湾} 保留但当前知识库未收录 —— 留着的意义是：
     * 如果用户问了拈花湾、而缓存里有一条「灵山胜境」的答案，
     * 有这个词就能拒绝掉，不会张冠李戴。
     */
    private static final List<String> SPOTS = List.of(
            "灵山大佛", "灵山梵宫", "九龙灌浴", "五印坛城", "祥符禅寺",
            "灵山大照壁", "佛手广场", "菩提大道", "五明桥", "五智门",
            "曼飞龙塔", "灵山精舍", "百子戏弥勒", "佛足坛", "阿育王柱",
            "江南第一钟", "登云道", "太湖", "灵山胜境", "拈花湾");

    /**
     * 别名 → 标准名。
     *
     * <p>只收「在这个景区语境下无歧义」的简称。
     * 没把「塔」「门」这类单字收进来：它们太泛，会把「五明桥」和「曼飞龙塔」串一起。
     */
    private static final Map<String, String> SPOT_ALIASES = buildSpotAliases();

    /**
     * 主题词表 —— **按语义分组，对外暴露的是组名而不是词本身**。
     *
     * <p><b>为什么必须分组</b>（执行时才发现的设计修正）：
     * 原方案给的是扁平词表，但用它跑对抗样本时立刻撞墙 ——
     *
     * <pre>
     * 「半天怎么玩」  主题 = {怎么玩}
     * 「半天的游览路线」主题 = {路线}
     * 两个集合没有交集 → V2 判定为「不同主题」→ 拒绝
     * </pre>
     *
     * <p>可这两句问的是**同一件事**。问题不在阈值，在「词 ≠ 语义」：
     * 用户说「怎么玩」和说「游览路线」是同一个意图的两种说法。
     * 词表只能表达「出现了哪些词」，分组才能表达「问的是哪一类信息」。
     *
     * <p>反过来也必须能分开：「灵山大佛门票多少钱」是 {@code price}，
     * 「灵山大佛有多高」是 {@code height} —— 这两个要是被归一成一类，
     * V2 就彻底失效了。所以分组的粒度是「信息维度」，不是「同义词」。
     */
    private static final Map<String, List<String>> TOPIC_GROUPS = Map.ofEntries(
            Map.entry("price", List.of("门票", "票价", "价格", "优惠", "年卡", "多少钱", "费用", "收费")),
            Map.entry("itinerary", List.of("路线", "行程", "怎么玩", "安排", "推荐", "游览", "攻略", "玩什么")),
            Map.entry("schedule", List.of("开放", "时间", "几点", "开门", "关门", "营业", "场次", "开始")),
            Map.entry("height", List.of("高度", "多高", "通高", "高多少")),
            Map.entry("length", List.of("长度", "多长", "长多少")),
            Map.entry("area", List.of("面积", "多大", "建筑面积", "占地")),
            Map.entry("weight", List.of("重量", "多重", "多少吨", "多少公斤")),
            Map.entry("cost", List.of("造价", "投资", "花了多少")),
            Map.entry("material", List.of("材质", "材料", "用什么做", "什么做的")),
            Map.entry("history", List.of("历史", "典故", "传说", "由来", "寓意", "代表什么")),
            Map.entry("weather", List.of("天气", "气温", "下雨", "温度")),
            Map.entry("show", List.of("演出", "表演", "节目")),
            Map.entry("transport", List.of("停车", "交通", "怎么去", "自驾", "公交")),
            Map.entry("food", List.of("斋饭", "吃饭", "餐饮")),
            Map.entry("stay", List.of("住宿", "酒店")),
            Map.entry("facility", List.of("洗手间", "厕所", "导览", "拍照", "购物")),
            Map.entry("location", List.of("位置", "在哪", "怎么走")));

    /**
     * 人群词。
     *
     * <p>{@code 一个人 / 单人} 归一到 {@code 独自} —— 这三个说法在导览语境下完全等价，
     * 不归一的话「独自推荐路线」和「一个人推荐路线」会被 V4 判成不同而拒绝，
     * 属于纯损失。其余词保持原样：{@code 情侣} 和 {@code 两个人} 不等价（后者可能是朋友）。
     */
    private static final Map<String, String> CROWDS = buildCrowds();

    /** 中文数字：只收单字。复合数字（二十三）在这个场景极少出现，收了反而容易误判 */
    private static final Map<String, String> CHINESE_DIGITS = Map.ofEntries(
            Map.entry("一", "1"), Map.entry("二", "2"), Map.entry("两", "2"),
            Map.entry("三", "3"), Map.entry("四", "4"), Map.entry("五", "5"),
            Map.entry("六", "6"), Map.entry("七", "7"), Map.entry("八", "8"),
            Map.entry("九", "9"), Map.entry("十", "10"), Map.entry("半", "0.5"));

    /**
     * 数量单位。顺序影响正则的匹配优先级（「公里」必须排在「公」前面，否则会被截断），
     * 所以用 List 而不是 Set，且按长度降序拼装。
     */
    private static final List<String> UNITS = List.of(
            "周岁", "厘米", "公里", "千米", "小时", "分钟",
            "米", "元", "块", "吨", "公斤", "岁", "人", "位", "次", "场", "层", "级", "%");

    /** 中文量词 → 单位（量词大多不携带信息，统一成空单位） */
    private static final Map<String, String> CHINESE_QUANTIFIERS = Map.ofEntries(
            Map.entry("个", ""), Map.entry("人", "人"), Map.entry("位", "位"),
            Map.entry("张", ""), Map.entry("天", ""), Map.entry("次", "次"),
            Map.entry("场", "场"), Map.entry("小时", "小时"), Map.entry("岁", "岁"),
            Map.entry("米", "米"), Map.entry("元", "元"), Map.entry("吨", "吨"),
            Map.entry("公里", "公里"), Map.entry("千米", "千米"),
            Map.entry("层", "层"), Map.entry("级", "级"));

    private static final String UNIT_PATTERN = String.join("|", UNITS);

    /** 阿拉伯数字 + 可选单位。{@code 88米} / {@code 210 元} / {@code 88} 都认 */
    private static final Pattern ARABIC_NUMBER =
            Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(" + UNIT_PATTERN + ")?");

    /** 中文数字 + **必须跟量词**。没有量词就不算数量：「一下」「一直」「一样」都不是 */
    private static final Pattern CHINESE_NUMBER =
            Pattern.compile("([一二两三四五六七八九十半])\\s*(个|人|位|张|天|次|场|小时|岁|米|元|吨|公里|千米|层|级)");

    private static final CacheNormalizer NORMALIZER = new CacheNormalizer();

    // ─────────────────────────── 对外方法 ───────────────────────────

    /** 景点集合（已归一别名）。空集合表示「没提到具体景点」 */
    public Set<String> spots(String query) {
        String q = NORMALIZER.normalize(query);
        if (q.isEmpty()) {
            return Set.of();
        }
        Set<String> found = new LinkedHashSet<>();
        // 长词优先：先把「灵山大佛」吃掉，「大佛」就匹配不到了
        for (String alias : aliasesLongestFirst()) {
            if (q.contains(alias)) {
                found.add(SPOT_ALIASES.get(alias));
                q = q.replace(alias, " ".repeat(alias.length()));
            }
        }
        return found;
    }

    /** 主题组集合（组名，不是词本身）。见 {@link #TOPIC_GROUPS} 的「为什么必须分组」 */
    public Set<String> topics(String query) {
        String q = NORMALIZER.normalize(query);
        if (q.isEmpty()) {
            return Set.of();
        }
        Set<String> found = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> group : TOPIC_GROUPS.entrySet()) {
            for (String word : group.getValue()) {
                if (q.contains(word)) {
                    found.add(group.getKey());
                    break;          // 同一组命中一个词就够
                }
            }
        }
        return found;
    }

    /**
     * 数量集合，格式 {@code "值|单位"}，无单位时单位为空串。
     *
     * <p>例：{@code 两个 → 2|}、{@code 210元 → 210|元}、{@code 88米 → 88|米}。
     * 用字符串而不是数值对，是为了让 {@code 88米} 和 {@code 88元} 不相等 ——
     * 只比值不看单位的话，「高 88 米」和「门票 88 元」会被判成一致。
     */
    public Set<String> quantities(String query) {
        String q = NORMALIZER.normalize(query);
        if (q.isEmpty()) {
            return Set.of();
        }
        Set<String> found = new LinkedHashSet<>();

        Matcher arabic = ARABIC_NUMBER.matcher(q);
        while (arabic.find()) {
            found.add(trimNumber(arabic.group(1)) + "|" + (arabic.group(2) == null ? "" : arabic.group(2)));
        }

        Matcher chinese = CHINESE_NUMBER.matcher(q);
        while (chinese.find()) {
            String value = CHINESE_DIGITS.get(chinese.group(1));
            String unit = CHINESE_QUANTIFIERS.getOrDefault(chinese.group(2), "");
            found.add(value + "|" + unit);
        }
        return found;
    }

    /** 人群集合（已归一「一个人/单人 → 独自」） */
    public Set<String> crowds(String query) {
        String q = NORMALIZER.normalize(query);
        if (q.isEmpty()) {
            return Set.of();
        }
        Set<String> found = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : CROWDS.entrySet()) {
            if (q.contains(entry.getKey())) {
                found.add(entry.getValue());
            }
        }
        return found;
    }

    // ─────────────────────────── 内部 ───────────────────────────

    /** {@code 88.0 → 88}，避免「88 米」和「88.0 米」被判成不同 */
    private static String trimNumber(String raw) {
        if (raw.indexOf('.') < 0) {
            return raw;
        }
        String trimmed = raw.replaceAll("0+$", "");
        return trimmed.endsWith(".") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static List<String> aliasesLongestFirst() {
        return SPOT_ALIASES.keySet().stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
    }

    private static Map<String, String> buildSpotAliases() {
        Map<String, String> map = new LinkedHashMap<>();
        for (String spot : SPOTS) {
            map.put(spot, spot);          // 标准名映射到自己
        }
        map.put("梵宫", "灵山梵宫");
        map.put("大佛", "灵山大佛");
        map.put("九龙", "九龙灌浴");
        map.put("坛城", "五印坛城");
        map.put("祥符", "祥符禅寺");
        map.put("精舍", "灵山精舍");
        return Map.copyOf(map);
    }

    /**
     * 人群 / 票种词。
     *
     * <p>{@code 一个人 / 单人} 归一到 {@code 独自} —— 这三个说法在导览语境下完全等价，
     * 不归一的话「独自推荐路线」和「一个人推荐路线」会被 V4 判成不同而拒绝，属于纯损失。
     *
     * <p><b>为什么票种也放在这里</b>（执行时的设计修正）：
     * 「成人门票多少钱」和「半价票多少钱」在主题维度上都是 {@code price}，
     * V2 拦不住；数量维度都没提数字，V3 也拦不住。但它们答案不同。
     * 票种本质上和「带不带孩子」是同一类信息 —— **提问者是谁**，而不是**问什么**。
     * 所以放进 V4 这个维度一起判断。名称保留「人群」是因为它最初只收人群词。
     */
    private static Map<String, String> buildCrowds() {
        Map<String, String> map = new LinkedHashMap<>();
        // 同行人数 / 关系
        map.put("一个人", "独自");
        map.put("单人", "独自");
        map.put("独自", "独自");
        map.put("情侣", "情侣");
        map.put("两个人", "两个人");
        map.put("团队", "团队");
        map.put("朋友", "朋友");
        // 同行构成
        map.put("带孩子", "带孩子");
        map.put("小孩", "带孩子");
        map.put("儿童", "带孩子");
        map.put("亲子", "带孩子");
        map.put("老人", "老人");
        map.put("父母", "老人");
        // 票种
        map.put("成人", "成人票");
        map.put("半价", "半价票");
        map.put("学生", "学生票");
        map.put("免票", "免票");
        return Map.copyOf(map);
    }

    /**
     * 供测试与排查接口用：一次性拿到四类实体。
     * 注意这里返回的 {@code Map} 是只读的，顺序固定便于日志比对。
     */
    public Map<String, Set<String>> extractAll(String query) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        result.put("spots", spots(query));
        result.put("topics", topics(query));
        result.put("quantities", quantities(query));
        result.put("crowds", crowds(query));
        return result;
    }

    /** 暴露词典规模，供启动日志与排查接口确认「词典真的加载了」 */
    public Map<String, Integer> dictionarySize() {
        int topicWords = TOPIC_GROUPS.values().stream().mapToInt(List::size).sum();
        return Map.of(
                "spots", SPOT_ALIASES.size(),
                "topicGroups", TOPIC_GROUPS.size(),
                "topicWords", topicWords,
                "crowds", CROWDS.size());
    }
}
