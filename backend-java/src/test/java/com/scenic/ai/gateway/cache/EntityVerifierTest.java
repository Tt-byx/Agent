package com.scenic.ai.gateway.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link EntityVerifier} 的对抗样本测试（方案附录 B 的 24 对）。
 *
 * <p><b>这组测试是这套方案的验收线，不是普通单测。</b>
 * 19 对负样本必须全部拒绝（否则会有错答），5 对正样本必须全部放行
 * （否则会过度拦截，命中率掉到没有意义）。
 *
 * <p>注意每条的 {@code reason} 也要断言：只断言 pass/fail 的话，
 * 某一个维度失效会被另一个维度「碰巧挡住」而掩盖 ——
 * 比如 V1 认错了景点集合，V2 恰好因为主题不同拒了，测试仍然绿，但线上会漏。
 */
class EntityVerifierTest {

    private final EntityVerifier verifier = new EntityVerifier(new EntityExtractor());

    static Stream<Arguments> samples() {
        return Stream.of(
                // ── A. 实体不同、句式相同（应由 V1 拦住）──
                Arguments.of("九龙灌浴的总高是多少米", "阿育王柱通高多少米", false, "entity"),
                Arguments.of("五智门的高度是多少", "灵山大照壁有多长", false, "entity"),
                Arguments.of("佛足坛的一只足印有多长", "菩提大道长约多少米", false, "entity"),
                Arguments.of("江南第一钟重多少吨", "九龙灌浴的太子佛像重多少吨", false, "entity"),
                Arguments.of("五明桥是用什么材质建造的", "五智门的六根柱子代表什么", false, "entity"),
                Arguments.of("灵山大佛有多高", "灵山梵宫有多高", false, "entity"),
                Arguments.of("九龙灌浴几点开始", "吉祥颂几点开始", false, "entity"),
                Arguments.of("五印坛城几点开门", "祥符禅寺几点开门", false, "entity"),
                Arguments.of("灵山大佛门票多少钱", "灵山梵宫门票多少钱", false, "entity"),

                // ── B. 主题不同、实体相同（应由 V2 拦住）──
                Arguments.of("灵山大佛通高多少米", "灵山大佛用了多少吨铜", false, "topic"),
                Arguments.of("灵山梵宫的建筑面积是多少", "灵山梵宫的造价是多少", false, "topic"),
                Arguments.of("灵山大佛门票多少钱", "灵山大佛有多高", false, "topic"),
                Arguments.of("灵山梵宫开放时间", "灵山梵宫怎么走", false, "topic"),
                Arguments.of("九龙灌浴表演时间", "九龙灌浴在哪个位置", false, "topic"),

                // ── C. 数量不同（应由 V3 拦住）──
                Arguments.of("两个大人门票多少钱", "三个大人门票多少钱", false, "number"),
                Arguments.of("学生票两个人多少钱", "学生票五个人多少钱", false, "number"),

                // ── D. 人群 / 票种不同（应由 V4 拦住）──
                Arguments.of("带孩子怎么玩", "带老人怎么玩", false, "people"),
                Arguments.of("情侣推荐路线", "独自推荐路线", false, "people"),
                Arguments.of("灵山胜境成人门票多少钱", "灵山胜境半价票多少钱", false, "people"),

                // ── E. 应当放行的正样本（防止过度拦截）──
                Arguments.of("灵山大佛多高", "灵山大佛的高度是多少", true, "none"),
                Arguments.of("门票多少钱", "门票价格", true, "none"),
                Arguments.of("半天怎么玩", "半天的游览路线", true, "none"),
                Arguments.of("灵山大佛门票多少钱", "大佛门票价格", true, "none"),
                Arguments.of("九龙灌浴几点开始", "九龙灌浴的表演时间", true, "none")
        );
    }

    @ParameterizedTest(name = "[{index}] {0} ←→ {1} → {2}({3})")
    @MethodSource("samples")
    @DisplayName("对抗样本：19 负全拒、5 正全放，且拒绝原因正确")
    void adversarialSamples(String query, String cachedQuery, boolean expectedPass, String expectedReason) {
        EntityVerifier.Verdict verdict = verifier.verify(query, cachedQuery);
        assertEquals(expectedPass, verdict.pass(),
                "判定错误：" + query + " ←→ " + cachedQuery);
        assertEquals(expectedReason, verdict.reason(),
                "拒绝原因错误（说明拦截点不是预期的那个维度）：" + query + " ←→ " + cachedQuery);
    }

    @ParameterizedTest(name = "[{index}] 对称性：{0} ←→ {1}")
    @MethodSource("samples")
    @DisplayName("判定必须对称（A→B 与 B→A 结果相同）")
    void symmetric(String query, String cachedQuery, boolean expectedPass, String expectedReason) {
        EntityVerifier.Verdict forward = verifier.verify(query, cachedQuery);
        EntityVerifier.Verdict backward = verifier.verify(cachedQuery, query);
        assertEquals(forward.pass(), backward.pass());
        assertEquals(forward.reason(), backward.reason());
    }
}
