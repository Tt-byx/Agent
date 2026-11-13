package com.scenic.ai.gateway.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SemanticCache#looksContextDependent(String)} 的边界测试。
 *
 * <p><b>为什么这个测试重要</b>：语义缓存是**跨用户共享**的（全局 5000 条，TTL 24h）。
 * 缓存键是 query 文本的向量，而指代词的语义由上下文决定 —— 同一个字符串在不同会话里
 * 指向不同实体时，会命中别人写的答案，给出**对象错误的正确答案**。
 *
 * <pre>
 * 会话1  灵山大佛有多高 → 它用了多少铜 → 缓存「它用了多少铜」= 725 吨（大佛）
 * 会话2  灵山梵宫有多高 → 它用了多少铜 → 命中！返回 725 吨（用户问的是梵宫）
 * </pre>
 *
 * <p>这个错误最危险的地方是「看起来完全合理」，用户无法察觉。
 *
 * <p>测试分三组：
 * <ol>
 *   <li>必须跳过的（含指代 / 省略式追问）</li>
 *   <li>必须放行的（自包含问题）—— 过度跳过会让缓存命中率塌掉</li>
 *   <li>已知误判（记录在案，方向安全）</li>
 * </ol>
 */
class SemanticCacheContextDependentTest {

    @Test
    @DisplayName("含指代词 → 依赖上下文，必须跳过缓存")
    void anaphorsAreContextDependent() {
        String[] queries = {
                "它用了多少铜",
                "它有多高",
                "那个景点开放到几点",
                "这个要门票吗",
                "这些都在哪里",
                "那里的停车方便吗",
                "他说的那个表演几点开始",
                "上述景点怎么走",
                "刚才提到的寺庙叫什么",
        };
        for (String q : queries) {
            assertTrue(SemanticCache.looksContextDependent(q),
                    "应判定为依赖上下文：" + q);
        }
    }

    @Test
    @DisplayName("过短的省略式追问 → 依赖上下文，必须跳过缓存")
    void shortEllipsisIsContextDependent() {
        // 这些都没有具体对象，答案完全取决于上一轮在聊什么
        String[] queries = {"多少钱", "哪个好", "怎么走", "要多久", "几点开始"};
        for (String q : queries) {
            assertTrue(SemanticCache.looksContextDependent(q),
                    "应判定为依赖上下文：" + q);
        }
    }

    @Test
    @DisplayName("自包含问题 → 放行，正常走缓存")
    void selfContainedQueriesAreCacheable() {
        String[] queries = {
                "灵山大佛有多高",
                "灵山大佛通高多少米",
                "灵山梵宫是什么时候建成的",
                "九龙灌浴的表演时间是几点",
                "灵山胜境门票多少钱",
                "从无锡站到灵山怎么走",
                "景区里有吃饭的地方吗",
                "五智门的设计理念是什么",
                // 短但含主题词 —— 不能因为短就跳过
                "门票多少",
                "开放时间",
                "停车方便吗",
        };
        for (String q : queries) {
            assertFalse(SemanticCache.looksContextDependent(q),
                    "应判定为自包含：" + q);
        }
    }

    @Test
    @DisplayName("空值与空白 → 不判为依赖上下文（交给上游的 blank 检查处理）")
    void nullAndBlankAreNotContextDependent() {
        assertFalse(SemanticCache.looksContextDependent(null));
        assertFalse(SemanticCache.looksContextDependent(""));
        assertFalse(SemanticCache.looksContextDependent("   "));
    }

    @Test
    @DisplayName("已知误判：含「他」的常见词也会被跳过 —— 方向安全，记录在案")
    void knownFalsePositives() {
        // 「其他景点」其实确实依赖上下文（其他 = 除了刚才说的），误判方向是对的
        assertTrue(SemanticCache.looksContextDependent("其他景点有什么"));

        // 这些是真误判：自包含，但含「他」/ 过短无主题词。
        // 代价只是少一次缓存命中（多走一次真实链路），不会给出错误答案。
        assertTrue(SemanticCache.looksContextDependent("吉他表演有吗"));

        // 说明：如果将来误判率高到影响命中率，再考虑改用分词或规则升级，
        // 但绝不能为了「多命中」而放过含指代的 query —— 那是正确性问题。
    }
}
