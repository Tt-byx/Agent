package com.scenic.ai.gateway.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EntityExtractor} 的边界测试。
 *
 * <p>重点覆盖三类容易出错的地方：
 * <ol>
 *   <li><b>长短词</b>：「灵山大佛」不能同时被识别成「灵山大佛」和「大佛」两个实体</li>
 *   <li><b>中文数字</b>：「一下」「一直」不能被当成数量，只有「两个」「三个人」才算</li>
 *   <li><b>单位</b>：「88 米」和「88 元」不能相等，否则高 88 米会被当成门票 88 元</li>
 * </ol>
 */
class EntityExtractorTest {

    private final EntityExtractor extractor = new EntityExtractor();

    @Test
    @DisplayName("景点：长词优先，一个词只算一个实体")
    void spotsLongestFirst() {
        // 「灵山大佛」命中后不能再匹配「大佛」
        assertEquals(Set.of("灵山大佛"), extractor.spots("灵山大佛有多高"));
        assertEquals(Set.of("灵山大佛"), extractor.spots("大佛有多高"));
        assertEquals(Set.of("灵山梵宫"), extractor.spots("梵宫门票多少钱"));
    }

    @Test
    @DisplayName("景点：多个实体全部抽出")
    void spotsMultiple() {
        assertEquals(Set.of("灵山大佛", "灵山梵宫"),
                extractor.spots("灵山大佛和灵山梵宫哪个值得去"));
    }

    @Test
    @DisplayName("景点：没说具体景点时返回空集")
    void spotsEmpty() {
        assertTrue(extractor.spots("门票多少钱").isEmpty());
        assertTrue(extractor.spots("").isEmpty());
        assertTrue(extractor.spots(null).isEmpty());
    }

    @Test
    @DisplayName("景点：别名归一（祥符 → 祥符禅寺）")
    void spotAlias() {
        assertEquals(Set.of("祥符禅寺"), extractor.spots("祥符几点开门"));
        assertEquals(Set.of("九龙灌浴"), extractor.spots("九龙几点开始"));
    }

    @Test
    @DisplayName("主题：同一语义的不同说法归到同一组")
    void topicsGrouping() {
        // 「怎么玩」与「游览路线」是同一类，必须归到同一组
        assertEquals(extractor.topics("半天怎么玩"), extractor.topics("半天的游览路线"));
        // 「门票多少钱」与「门票价格」是同一类
        assertEquals(extractor.topics("门票多少钱"), extractor.topics("门票价格"));
    }

    @Test
    @DisplayName("主题：不同信息维度必须分开")
    void topicsDistinct() {
        assertTrue(java.util.Collections.disjoint(
                extractor.topics("灵山大佛有多高"), extractor.topics("灵山大佛门票多少钱")));
        assertTrue(java.util.Collections.disjoint(
                extractor.topics("灵山梵宫的建筑面积"), extractor.topics("灵山梵宫的造价")));
    }

    @Test
    @DisplayName("数量：阿拉伯数字带单位")
    void quantitiesArabic() {
        assertEquals(Set.of("210|元"), extractor.quantities("门票210元"));
        assertEquals(Set.of("88|米"), extractor.quantities("高88米"));
        assertEquals(Set.of("2|小时"), extractor.quantities("玩2小时够吗"));
    }

    @Test
    @DisplayName("数量：单位不同则不相等（88 米 ≠ 88 元）")
    void quantitiesUnitMatters() {
        assertTrue(java.util.Collections.disjoint(
                extractor.quantities("高88米"), extractor.quantities("门票88元")));
    }

    @Test
    @DisplayName("数量：中文数字必须带量词，「一下」「一直」不算")
    void quantitiesChineseNeedsQuantifier() {
        assertEquals(Set.of("2|"), extractor.quantities("两个大人"));
        assertEquals(Set.of("0.5|"), extractor.quantities("半天怎么玩"));
        assertTrue(extractor.quantities("我就问一下").isEmpty());
        assertTrue(extractor.quantities("一直想去").isEmpty());
    }

    @Test
    @DisplayName("人群：一个人 / 单人 / 独自 归一到同一档")
    void crowdsNormalized() {
        assertEquals(Set.of("独自"), extractor.crowds("一个人怎么玩"));
        assertEquals(Set.of("独自"), extractor.crowds("独自推荐路线"));
        assertEquals(Set.of("独自"), extractor.crowds("单人门票"));
    }

    @Test
    @DisplayName("人群：带孩子 / 小孩 / 亲子 归一到同一档")
    void crowdsChildren() {
        assertEquals(extractor.crowds("带孩子怎么玩"), extractor.crowds("小孩怎么玩"));
        assertEquals(extractor.crowds("带孩子怎么玩"), extractor.crowds("亲子路线"));
    }

    @Test
    @DisplayName("票种：成人 / 半价 / 学生 是不同档")
    void ticketTypes() {
        assertEquals(Set.of("成人票"), extractor.crowds("成人门票多少钱"));
        assertEquals(Set.of("半价票"), extractor.crowds("半价票多少钱"));
        assertEquals(Set.of("学生票"), extractor.crowds("学生票多少钱"));
    }

    @Test
    @DisplayName("null / 空串：四个方法都返回空集，不抛异常")
    void nullSafe() {
        assertTrue(extractor.spots(null).isEmpty());
        assertTrue(extractor.topics(null).isEmpty());
        assertTrue(extractor.quantities(null).isEmpty());
        assertTrue(extractor.crowds(null).isEmpty());
        assertTrue(extractor.spots("").isEmpty());
    }
}
