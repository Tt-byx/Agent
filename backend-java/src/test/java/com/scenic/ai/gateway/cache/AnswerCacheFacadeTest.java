package com.scenic.ai.gateway.cache;

import com.scenic.ai.observability.AgentMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AnswerCacheFacade} 的判定链测试（2026-11-10）。
 *
 * <p><b>为什么这层最需要测</b>：它把六七个组件的协作串成一条链，任何一个环节
 * 判反了，结果都是「静默错答」而不是异常 —— 单测是把这条链固定下来的唯一办法。
 *
 * <p>覆盖的判定点：
 * <ul>
 *   <li>mode=OFF 时**完全不碰缓存**（回归基线的定义就是这一条）</li>
 *   <li>条件 A（非首轮）、条件 B（注入了偏好）→ 必须 miss</li>
 *   <li>L1 命中优先于 L2</li>
 *   <li>L2 第一条候选被实体校验拒绝时，**必须继续看第二条**，而不是直接放弃</li>
 *   <li>SHADOW 模式：该查的照查，但结果不返回</li>
 *   <li>写入：条件不满足不写；实时工具不写；正常写两层且用**同一个 TTL**</li>
 * </ul>
 */
class AnswerCacheFacadeTest {

    private ExactAnswerCache exactCache;
    private SemanticCache semanticCache;
    private RagIndexVersion indexVersion;
    private AnswerCacheFacade facade;
    private SimpleMeterRegistry registry;

    private static final String QUERY = "灵山大佛有多高";
    private static final int VERSION = 3;

    @BeforeEach
    void setUp() {
        exactCache = mock(ExactAnswerCache.class);
        semanticCache = mock(SemanticCache.class);
        indexVersion = mock(RagIndexVersion.class);
        registry = new SimpleMeterRegistry();
        when(indexVersion.current()).thenReturn(VERSION);
        when(exactCache.get(anyString(), anyInt())).thenReturn(Optional.empty());
        when(semanticCache.candidates(anyString(), anyInt())).thenReturn(List.of());
        facade = build("on");
    }

    private AnswerCacheFacade build(String mode) {
        EntityExtractor extractor = new EntityExtractor();
        return new AnswerCacheFacade(
                exactCache, semanticCache,
                new EntityVerifier(extractor),
                new CacheNormalizer(),
                new CachePolicy(extractor, 168, 24, 72, 0.1),
                indexVersion,
                new AgentMetrics(registry),
                mode);
    }

    private static AnswerCacheFacade.CacheContext ctx(boolean firstTurn, int prefs) {
        return new AnswerCacheFacade.CacheContext(QUERY, "s1", firstTurn, prefs);
    }

    private static CachedAnswer answer(String text, String query, long ageMillis) {
        return new CachedAnswer(text, query, "FACT",
                System.currentTimeMillis() - ageMillis, 1.0);
    }

    // ─────────────────────────── 读 ───────────────────────────

    @Test
    @DisplayName("mode=OFF：完全不碰缓存（回归基线）")
    void offNeverTouchesCache() {
        AnswerCacheFacade offFacade = build("off");

        assertTrue(offFacade.lookup(ctx(true, 0)).isEmpty());
        offFacade.store(ctx(true, 0), "通高 88 米", List.of("searchKnowledgeBase"));

        verify(exactCache, never()).get(anyString(), anyInt());
        verify(semanticCache, never()).candidates(anyString(), anyInt());
        verify(exactCache, never()).put(anyString(), anyInt(), any(), anyLong());
        verify(semanticCache, never()).store(anyString(), anyString(), anyString(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("条件 A：非首轮直接 miss（追问的含义依赖上文）")
    void nonFirstTurnMisses() {
        when(exactCache.get(anyString(), anyInt()))
                .thenReturn(Optional.of(answer("通高 88 米", QUERY, 1000)));

        assertTrue(facade.lookup(ctx(false, 0)).isEmpty());
        verify(exactCache, never()).get(anyString(), anyInt());
    }

    @Test
    @DisplayName("条件 B：注入了长期偏好就 miss（答案已经因人而异）")
    void preferenceInjectedMisses() {
        assertTrue(facade.lookup(ctx(true, 2)).isEmpty());
        verify(exactCache, never()).get(anyString(), anyInt());
    }

    @Test
    @DisplayName("L1 命中：直接返回，不再查 L2")
    void l1HitShortCircuits() {
        when(exactCache.get(anyString(), eq(VERSION)))
                .thenReturn(Optional.of(answer("通高 88 米", QUERY, 60_000)));

        Optional<String> got = facade.lookup(ctx(true, 0));

        assertTrue(got.isPresent());
        assertEquals("通高 88 米", got.get());
        verify(semanticCache, never()).candidates(anyString(), anyInt());
    }

    @Test
    @DisplayName("L1 miss + L2 命中且实体一致：返回")
    void l2HitWithMatchingEntities() {
        when(semanticCache.candidates(anyString(), eq(VERSION)))
                .thenReturn(List.of(answer("通高 88 米", "大佛有多高", 120_000)));

        Optional<String> got = facade.lookup(ctx(true, 0));

        assertTrue(got.isPresent(), "「大佛有多高」与「灵山大佛有多高」是同一批实体，应当放行");
        assertEquals("通高 88 米", got.get());
    }

    @Test
    @DisplayName("L2 第一条被实体校验拒绝 → 继续看第二条（不是直接放弃）")
    void l2SkipsRejectedCandidateAndTriesNext() {
        // 第一条是梵宫（景点不同，V1 拒绝），第二条才是大佛
        when(semanticCache.candidates(anyString(), eq(VERSION))).thenReturn(List.of(
                answer("梵宫高 66.5 米", "灵山梵宫有多高", 1000),
                answer("大佛通高 88 米", "灵山大佛的高度", 2000)));

        Optional<String> got = facade.lookup(ctx(true, 0));

        assertTrue(got.isPresent(), "第一条被拒后必须继续看第二条，否则一次误排序就是一次 miss");
        assertEquals("大佛通高 88 米", got.get());
    }

    @Test
    @DisplayName("L2 全部候选被拒 → miss（宁可多跑一次模型，也不给错答案）")
    void l2AllRejectedMisses() {
        when(semanticCache.candidates(anyString(), eq(VERSION))).thenReturn(List.of(
                answer("梵宫高 66.5 米", "灵山梵宫有多高", 1000),
                answer("门票 210 元", "灵山大佛门票多少钱", 2000)));

        assertTrue(facade.lookup(ctx(true, 0)).isEmpty());
    }

    @Test
    @DisplayName("实体校验能挡住「句式相同、实体不同」")
    void entityMismatchBlocked() {
        when(semanticCache.candidates(anyString(), eq(VERSION)))
                .thenReturn(List.of(answer("梵宫高 66.5 米", "灵山梵宫有多高", 1000)));

        assertTrue(facade.lookup(ctx(true, 0)).isEmpty(),
                "问题问的是大佛，缓存里是梵宫 —— 相似度再高也不能返回");
    }

    @Test
    @DisplayName("SHADOW：照查照校验，但不返回结果")
    void shadowDoesNotReturnButRecords() {
        AnswerCacheFacade shadow = build("shadow");
        when(exactCache.get(anyString(), eq(VERSION)))
                .thenReturn(Optional.of(answer("通高 88 米", QUERY, 1000)));

        Optional<String> got = shadow.lookup(ctx(true, 0));

        assertTrue(got.isEmpty(), "影子模式的核心语义：命中也不返回");
        assertEquals(1.0, registry.counter("scenic.cache.shadow.hits",
                "layer", "exact").count(), 0.001);
    }

    // ─────────────────────────── 写 ───────────────────────────

    @Test
    @DisplayName("写入：条件 A 不满足（非首轮）→ 不写")
    void storeSkipsNonFirstTurn() {
        facade.store(ctx(false, 0), "通高 88 米", List.of("searchKnowledgeBase"));

        verify(exactCache, never()).put(anyString(), anyInt(), any(), anyLong());
        verify(semanticCache, never()).store(anyString(), anyString(), anyString(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("写入：条件 C 不满足（用了实时工具）→ 不写")
    void storeSkipsRealtimeTools() {
        facade.store(ctx(true, 0), "今天 26 度", List.of("queryWeather"));

        verify(exactCache, never()).put(anyString(), anyInt(), any(), anyLong());
        verify(semanticCache, never()).store(anyString(), anyString(), anyString(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("写入：正常路径写两层，且两层用同一个 TTL")
    void storeWritesBothLayersWithSameTtl() {
        facade.store(ctx(true, 0), "通高 88 米", List.of("searchKnowledgeBase"));

        org.mockito.ArgumentCaptor<Long> l1Ttl = org.mockito.ArgumentCaptor.forClass(Long.class);
        org.mockito.ArgumentCaptor<Long> l2Ttl = org.mockito.ArgumentCaptor.forClass(Long.class);

        verify(exactCache).put(anyString(), eq(VERSION), any(CachedAnswer.class), l1Ttl.capture());
        verify(semanticCache).store(anyString(), eq("通高 88 米"), eq("FACT"),
                eq(VERSION), l2Ttl.capture());

        assertEquals(l1Ttl.getValue(), l2Ttl.getValue(),
                "L1 与 L2 必须用同一个 TTL —— 各算一遍会出现「L1 过期了 L2 还在」的分叉");
    }

    @Test
    @DisplayName("TTL 分档：票价 24h、路线 72h、事实 168h（含抖动）")
    void ttlClassifiedByTopic() {
        // 票价类
        facade.store(new AnswerCacheFacade.CacheContext("灵山大佛门票多少钱", "s", true, 0),
                "210 元", List.of("searchKnowledgeBase"));
        // 路线类
        facade.store(new AnswerCacheFacade.CacheContext("半天怎么玩", "s", true, 0),
                "建议先去大佛", List.of("recommendRoute"));
        // 事实类
        facade.store(ctx(true, 0), "通高 88 米", List.of("searchKnowledgeBase"));

        org.mockito.ArgumentCaptor<Long> ttl = org.mockito.ArgumentCaptor.forClass(Long.class);
        verify(semanticCache, org.mockito.Mockito.times(3))
                .store(anyString(), anyString(), anyString(), anyInt(), ttl.capture());

        List<Long> values = ttl.getAllValues();
        // 抖动 ±10%：24h 落在 [21.6, 26.4] 小时
        assertTrue(values.get(0) >= (long) (24 * 3600 * 0.9) && values.get(0) <= (long) (24 * 3600 * 1.1),
                "票价类应落在 24h±10%，实际 " + values.get(0) + "s");
        assertTrue(values.get(1) >= (long) (72 * 3600 * 0.9) && values.get(1) <= (long) (72 * 3600 * 1.1),
                "路线类应落在 72h±10%，实际 " + values.get(1) + "s");
        assertTrue(values.get(2) >= (long) (168 * 3600 * 0.9) && values.get(2) <= (long) (168 * 3600 * 1.1),
                "事实类应落在 168h±10%，实际 " + values.get(2) + "s");
    }

    @Test
    @DisplayName("抖动是确定性的：同一个 query 两次算出的 TTL 完全一样")
    void jitterIsDeterministic() {
        CachePolicy policy = new CachePolicy(new EntityExtractor(), 168, 24, 72, 0.1);
        long a = policy.effectiveTtlSeconds(CachePolicy.TtlClass.FACT, QUERY);
        long b = policy.effectiveTtlSeconds(CachePolicy.TtlClass.FACT, QUERY);
        assertEquals(a, b, "读路径要能复现同一个过期时刻，抖动不能是随机的");
    }
}
