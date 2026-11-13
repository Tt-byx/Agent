package com.scenic.ai.gateway.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 实体一致性校验（2026-11-10 · L2 语义命中的最后一道闸门）。
 *
 * <h3>它解决的是「阈值解决不了」的那类误命中</h3>
 * 语义缓存的判断依据是向量相似度，而下面这些问题的相似度高得离谱：
 *
 * <pre>
 * 灵山大佛有多高     0.97    灵山梵宫有多高        ← 句式一样，对象不同
 * 灵山大佛门票多少钱 0.96    灵山大佛有多高        ← 对象一样，问的东西不同
 * 两个大人多少钱     0.98    三个大人多少钱        ← 只差一个字，价格差一半
 * 带孩子怎么玩       0.97    带老人怎么玩          ← 只差一个字，路线完全不同
 * </pre>
 *
 * <p>把阈值抬到 0.99 能不能解决？能挡住一部分，但同时会把
 * 「灵山大佛多高 / 灵山大佛的高度是多少」这种**应该命中**的也挡掉。
 * 换句话说，阈值是一个「一刀切」的旋钮，而这四类错误需要的判断维度各不相同。
 * 所以换一个依据：**看两边说的是不是同一批东西**。
 *
 * <h3>四道判定（全部通过才放行）</h3>
 * <table border="1">
 *   <caption>判定规则</caption>
 *   <tr><th>编号</th><th>维度</th><th>规则</th><th>为什么这样定</th></tr>
 *   <tr><td>V1</td><td>景点</td><td>集合完全相等（空 == 空 也通过）</td>
 *       <td>「大佛 + 梵宫」的对比题与只问大佛的答案不同，不能用「有交集」放过</td></tr>
 *   <tr><td>V2</td><td>主题</td><td>必须有交集；任一方为空也拒绝</td>
 *       <td>「门票多少钱」和「门票价格」是 {门票} 与 {门票,价格}，有交集即同主题</td></tr>
 *   <tr><td>V3</td><td>数量</td><td>双方都非空时必须相等，任一方为空则跳过</td>
 *       <td>「两个/三个」是硬差异；但只有一方提数量是常见修饰，拒绝会误伤</td></tr>
 *   <tr><td>V4</td><td>人群</td><td>同上</td>
 *       <td>同上</td></tr>
 * </table>
 *
 * <p><b>V3/V4 为什么用「冲突才拒绝」而不是「必须相等」</b>：
 * 用户加不加「两个人」「带孩子」是常见修饰。
 * 「门票多少钱」与「两个人门票多少钱」在多数场景下答案相同，
 * 若强制相等，会把大量正常问法挡在门外，命中率会掉到没有意义。
 * 只有当**两边都给出了不同的值**时，才说明语义确实不同。
 *
 * <p><b>V2 为什么「都为空也拒绝」</b>：
 * 「怎么玩」和「有什么好玩的」两边都没有主题词，字面又很像，
 * 但前者要行程、后者要景点清单，答案不同。这类问题不该互相命中。
 * 代价是这类问法彻底不进缓存 —— 数量不多，可以接受。
 */
@Component
@Slf4j
public class EntityVerifier {

    private final EntityExtractor extractor;

    public EntityVerifier(EntityExtractor extractor) {
        this.extractor = extractor;
        log.info("实体校验器就绪：词典规模 {}", extractor.dictionarySize());
    }

    /**
     * @return true = 两个 query 说的是同一批实体，可以复用答案
     */
    public boolean isEquivalent(String query, String cachedQuery) {
        return verify(query, cachedQuery).pass();
    }

    /**
     * 带拒绝原因的完整判定，供日志与指标使用。
     *
     * @param query       本轮用户问题
     * @param cachedQuery 缓存条目里存的原始问题
     */
    public Verdict verify(String query, String cachedQuery) {
        if (query == null || cachedQuery == null) {
            return new Verdict(false, "entity", Set.of(), Set.of());
        }

        Set<String> spotsA = extractor.spots(query);
        Set<String> spotsB = extractor.spots(cachedQuery);

        // V1 景点：完全相等
        if (!spotsA.equals(spotsB)) {
            return reject("entity", spotsA, spotsB);
        }

        // V2 主题：必须有交集（含「任一方为空」）
        Set<String> topicsA = extractor.topics(query);
        Set<String> topicsB = extractor.topics(cachedQuery);
        if (topicsA.isEmpty() || topicsB.isEmpty() || disjoint(topicsA, topicsB)) {
            return reject("topic", spotsA, spotsB);
        }

        // V3 数量：双方都非空时必须相等
        Set<String> numbersA = extractor.quantities(query);
        Set<String> numbersB = extractor.quantities(cachedQuery);
        if (!numbersA.isEmpty() && !numbersB.isEmpty() && !numbersA.equals(numbersB)) {
            return reject("number", spotsA, spotsB);
        }

        // V4 人群：双方都非空时必须相等
        Set<String> crowdsA = extractor.crowds(query);
        Set<String> crowdsB = extractor.crowds(cachedQuery);
        if (!crowdsA.isEmpty() && !crowdsB.isEmpty() && !crowdsA.equals(crowdsB)) {
            return reject("people", spotsA, spotsB);
        }

        return new Verdict(true, "none", spotsA, spotsB);
    }

    private Verdict reject(String reason, Set<String> spotsA, Set<String> spotsB) {
        log.debug("[CACHE] 实体校验拒绝（reason={}）：{} vs {}", reason, spotsA, spotsB);
        return new Verdict(false, reason, spotsA, spotsB);
    }

    private static boolean disjoint(Set<String> a, Set<String> b) {
        for (String item : a) {
            if (b.contains(item)) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param pass    是否通过
     * @param reason  拒绝原因：entity / topic / number / people；通过时为 none
     * @param spotsA  本轮 query 的景点集合（排查用）
     * @param spotsB  缓存条目的景点集合（排查用）
     */
    public record Verdict(boolean pass, String reason,
                          Set<String> spotsA, Set<String> spotsB) {}
}
