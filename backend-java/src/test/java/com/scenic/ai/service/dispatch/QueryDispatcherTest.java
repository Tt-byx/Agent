package com.scenic.ai.service.dispatch;

import com.scenic.ai.agent.core.AgentLoop;
import com.scenic.ai.agent.tools.ScenicTools;
import com.scenic.ai.observability.AgentMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 分流规则的标注样本集（30 条）。
 *
 * <p>这组用例的核心不是「覆盖率」，而是<b>误判边界</b>：
 * 快路径错判的代价远高于漏判（漏判多花一次模型调用，用户无感；
 * 错判是「问了复杂问题，收到一句你好」）。所以下面标注为 AGENT 的样本，
 * 每一条都对应一个真实会被规则误吞的句式，且断言是<b>严格</b>的 ——
 * 错判一条就红，不做「允许 1 条」的宽容。
 *
 * <p>带 ★ 的四条是设计规则时踩过的坑，注释写明了「不这么改会怎样」。
 */
@DisplayName("分层分流：30 条标注样本")
class QueryDispatcherTest {

    private ScenicTools scenicTools;
    private SimpleMeterRegistry meterRegistry;
    private QueryDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        scenicTools = mock(ScenicTools.class);
        meterRegistry = new SimpleMeterRegistry();
        dispatcher = new QueryDispatcher(scenicTools, new AgentMetrics(meterRegistry), true);
    }

    /** 读降级指标的计数：快路径失败必须可见，否则线上分不清「规则错」还是「工具挂」 */
    private double degradeCount(String type) {
        io.micrometer.core.instrument.Counter counter =
                meterRegistry.find("scenic.degrade").tag("type", type).counter();
        return counter == null ? 0 : counter.count();
    }

    /** 30 条样本：问题 → 期望决策 */
    static Stream<Arguments> samples() {
        return Stream.of(
                // ── DIRECT：纯寒暄，整句匹配且 ≤6 字 ──
                Arguments.of("你好", RouteDecision.DIRECT),
                Arguments.of("您好！", RouteDecision.DIRECT),
                Arguments.of("在吗", RouteDecision.DIRECT),
                Arguments.of("谢谢", RouteDecision.DIRECT),
                Arguments.of("OK", RouteDecision.DIRECT),
                Arguments.of("再见", RouteDecision.DIRECT),

                // ── FIXED_SHOW_TIME：问时间 + 有排期的演出实体 ──
                Arguments.of("九龙灌浴几点开始", RouteDecision.FIXED_SHOW_TIME),
                Arguments.of("吉祥颂什么时候演", RouteDecision.FIXED_SHOW_TIME),
                Arguments.of("演出几点", RouteDecision.FIXED_SHOW_TIME),
                Arguments.of("还有多久开演", RouteDecision.FIXED_SHOW_TIME),
                Arguments.of("下一场表演是什么时候", RouteDecision.FIXED_SHOW_TIME),

                // ── FIXED_WEATHER：问天气数据，且不含「要不要去」这类判断 ──
                Arguments.of("今天天气怎么样", RouteDecision.FIXED_WEATHER),
                Arguments.of("无锡天气", RouteDecision.FIXED_WEATHER),
                Arguments.of("现在气温多少度", RouteDecision.FIXED_WEATHER),
                Arguments.of("会下雨吗", RouteDecision.FIXED_WEATHER),
                Arguments.of("杭州天气", RouteDecision.FIXED_WEATHER),

                // ── AGENT：其余全部兜底 ──
                Arguments.of("灵山大佛有多高", RouteDecision.AGENT),
                Arguments.of("门票多少钱", RouteDecision.AGENT),
                // ★ 梵宫没有演出排期。SHOW_ENTITY 若包含「梵宫」，这句会命中
                //   「几点 + 梵宫」→ 查演出 → 返回「没有找到『梵宫』的演出信息」。
                Arguments.of("梵宫几点开门", RouteDecision.AGENT),
                // 「天气」能答，但「适合去吗」要判断 —— 判据是 WEATHER_JUDGE
                Arguments.of("今天天气适合去灵山吗", RouteDecision.AGENT),
                // ★ 多诉求：只答带伞会丢掉「路线」那半句，MULTI_INTENT 把它赶回 Agent
                Arguments.of("需要带伞吗，顺便推荐个路线", RouteDecision.AGENT),
                // ★ 长度兜底：6 字以内才算纯寒暄，这句 10 个字
                Arguments.of("你好，我想问下门票", RouteDecision.AGENT),
                Arguments.of("两个大人一个小孩门票多少", RouteDecision.AGENT),
                Arguments.of("带孩子怎么玩", RouteDecision.AGENT),
                // 「几点」在，但没有演出实体 —— 问的是景点开放时间
                Arguments.of("灵山大佛几点开门", RouteDecision.AGENT),
                // ★ 同时问了演出时刻和票价：只答一半等于答错
                Arguments.of("演出几点开始，门票多少钱", RouteDecision.AGENT),
                Arguments.of("附近有什么好吃的", RouteDecision.AGENT),
                Arguments.of("停车方便吗", RouteDecision.AGENT),
                Arguments.of("", RouteDecision.AGENT),
                Arguments.of("帮我规划一条半天的路线", RouteDecision.AGENT)
        );
    }

    @ParameterizedTest(name = "[{index}] 「{0}」→ {1}")
    @MethodSource("samples")
    @DisplayName("每条样本的判定必须与标注一致")
    void decideMatchesLabel(String question, RouteDecision expected) {
        assertEquals(expected, dispatcher.decide(question),
                "分流判定与标注不一致：「" + question + "」");
    }

    @Test
    @DisplayName("样本总数必须是 30 条（防止有人删样本让测试变绿）")
    void sampleCountIsThirty() {
        assertEquals(30, samples().count());
    }

    // ─────────────────────── 结构性检查 ───────────────────────

    @Test
    @DisplayName("分流器的城市清单必须与天气工具完全一致，否则会静默答错城市")
    @SuppressWarnings("unchecked")
    void citiesMustMatchWeatherTool() throws Exception {
        Field field = ScenicTools.class.getDeclaredField("CITY_COORDS");
        field.setAccessible(true);
        Map<String, double[]> coords = (Map<String, double[]>) field.get(null);

        assertEquals(Set.copyOf(QueryDispatcher.knownCities()), coords.keySet(),
                "QueryDispatcher.KNOWN_CITIES 与 ScenicTools.CITY_COORDS 不一致："
                        + "两边各维护一份清单，迟早会漂移，而漂移的表现是「问杭州答无锡」");
    }

    // ─────────────────────── 执行快路径 ───────────────────────

    @Test
    @DisplayName("DIRECT 返回固定话术，stopReason 带 FAST_ 前缀")
    void executesDirect() {
        AgentLoop.Result result = dispatcher.execute("你好", RouteDecision.DIRECT).orElseThrow();

        assertTrue(result.answer().contains("灵山胜境"));
        assertEquals(0, result.stepCount());
        assertEquals("FAST_DIRECT", result.stopReason());
    }

    @Test
    @DisplayName("FIXED_WEATHER 把城市传给天气工具，答案原样返回")
    void executesWeatherWithCity() {
        when(scenicTools.queryWeather("杭州")).thenReturn("杭州当前天气：晴，气温 12.0℃");

        AgentLoop.Result result = dispatcher.execute("杭州天气", RouteDecision.FIXED_WEATHER)
                .orElseThrow();

        assertEquals("杭州当前天气：晴，气温 12.0℃", result.answer());
        assertEquals("FAST_FIXED_WEATHER", result.stopReason());
    }

    @Test
    @DisplayName("没提城市时默认无锡（景区所在地）")
    void executesWeatherWithDefaultCity() {
        when(scenicTools.queryWeather("无锡")).thenReturn("无锡当前天气：多云");

        AgentLoop.Result result = dispatcher.execute("今天天气怎么样", RouteDecision.FIXED_WEATHER)
                .orElseThrow();

        assertEquals("无锡当前天气：多云", result.answer());
    }

    @Test
    @DisplayName("FIXED_SHOW_TIME 优先抽具体演出名，泛称时兜底九龙灌浴")
    void executesShowTime() {
        when(scenicTools.getNextShowTime("吉祥颂")).thenReturn("吉祥颂 下一场 14:00");
        when(scenicTools.getNextShowTime("九龙灌浴")).thenReturn("九龙灌浴 下一场 15:00");

        assertEquals("吉祥颂 下一场 14:00",
                dispatcher.execute("吉祥颂什么时候演", RouteDecision.FIXED_SHOW_TIME)
                        .orElseThrow().answer());
        // 「演出几点」没点名 —— 兜底场次最多的那个
        assertEquals("九龙灌浴 下一场 15:00",
                dispatcher.execute("演出几点", RouteDecision.FIXED_SHOW_TIME)
                        .orElseThrow().answer());
    }

    @Test
    @DisplayName("AGENT 决策不允许走 execute（编程错误，不能被 catch 吞成回落）")
    void executeRejectsAgent() {
        assertThrows(IllegalArgumentException.class,
                () -> dispatcher.execute("灵山大佛有多高", RouteDecision.AGENT));
    }

    // ─────────────────── 快路径失败：必须回落，不能变成 500 ───────────────────

    @Test
    @DisplayName("工具抛异常时返回 empty，异常不穿透到调用方")
    void toolFailureReturnsEmpty() {
        when(scenicTools.queryWeather("无锡"))
                .thenThrow(new IllegalStateException("天气接口 503"));

        Optional<AgentLoop.Result> result =
                dispatcher.execute("无锡天气", RouteDecision.FIXED_WEATHER);

        assertTrue(result.isEmpty(),
                "快路径是优化不是依赖：失败必须交回调用方回落 Agent，而不是抛出去变成 500");
    }

    @Test
    @DisplayName("工具返回空答案时同样回落（把空字符串发给用户比走一次 Agent 更糟）")
    void blankAnswerReturnsEmpty() {
        when(scenicTools.getNextShowTime("九龙灌浴")).thenReturn("   ");

        assertTrue(dispatcher.execute("九龙灌浴几点", RouteDecision.FIXED_SHOW_TIME).isEmpty());
    }

    @Test
    @DisplayName("失败会打 dispatch_fast_path 降级指标")
    void failureIsMeasured() {
        when(scenicTools.queryWeather("无锡")).thenThrow(new RuntimeException("boom"));

        dispatcher.execute("无锡天气", RouteDecision.FIXED_WEATHER);

        assertTrue(degradeCount("dispatch_fast_path") > 0,
                "降级必须可见，否则线上分不清「规则判错了」和「工具挂了」");
    }

    @Test
    @DisplayName("成功路径不打降级指标（否则告警会被噪声淹没）")
    void successDoesNotDegrade() {
        when(scenicTools.queryWeather("无锡")).thenReturn("无锡当前天气：多云");

        dispatcher.execute("无锡天气", RouteDecision.FIXED_WEATHER);

        assertEquals(0.0, degradeCount("dispatch_fast_path"), 0.0);
    }

    // ─────────────────────── 开关 ───────────────────────

    @Test
    @DisplayName("分流关闭时全部走 Agent，行为与改造前一致")
    void disabledFallsBackToAgent() {
        QueryDispatcher off = new QueryDispatcher(scenicTools,
                new AgentMetrics(new SimpleMeterRegistry()), false);

        assertEquals(RouteDecision.AGENT, off.decide("你好"));
        assertEquals(RouteDecision.AGENT, off.decide("今天天气怎么样"));
        assertEquals(RouteDecision.AGENT, off.decide("九龙灌浴几点"));
        assertFalse(off.decide("你好").isFastPath());
    }

    @Test
    @DisplayName("isFastPath 的语义：只有 AGENT 是慢路径")
    void isFastPathSemantics() {
        assertTrue(RouteDecision.DIRECT.isFastPath());
        assertTrue(RouteDecision.FIXED_SHOW_TIME.isFastPath());
        assertTrue(RouteDecision.FIXED_WEATHER.isFastPath());
        assertFalse(RouteDecision.AGENT.isFastPath());
    }
}
