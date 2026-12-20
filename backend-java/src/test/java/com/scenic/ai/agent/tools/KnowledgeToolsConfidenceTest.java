package com.scenic.ai.agent.tools;

import com.scenic.ai.observability.AgentMetrics;
import com.scenic.ai.rag.retrieve.HybridRetriever;
import com.scenic.ai.rag.retrieve.RagRetriever;
import com.scenic.ai.rag.retrieve.RetrievalConfidence;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 低置信度判断（2026-11-17）。
 *
 * <p>用例里的分数不是编的，是 2026-11-17 用真实 rerank 服务实测出来的几组 ——
 * 断言和线上分布对得上，阈值改动时能立刻看出会不会误杀。
 *
 * <p>最关键的一条是 {@link #rrfScoresNeverTriggerRejection()}：
 * 如果阈值判断不区分分数来源，RRF 分（最大约 0.033）会 100% 低于 0.35，
 * 整个知识库被判死。这条用例是那道防线的守门人。
 */
@DisplayName("知识库检索：低置信度拒答")
class KnowledgeToolsConfidenceTest {

    private static final String CONTEXT = "【参考资料1】(来源: 灵山志)\n灵山大佛通高 88 米。";
    private static final String QUERY = "灵山大佛通高多少米";

    private HybridRetriever retriever;
    private SimpleMeterRegistry registry;
    private KnowledgeTools tools;

    @BeforeEach
    void setUp() {
        retriever = mock(HybridRetriever.class);
        registry = new SimpleMeterRegistry();
        tools = new KnowledgeTools(retriever,
                new RetrievalConfidence(true, 0.35, 0.08),
                new AgentMetrics(registry));
    }

    /** 造一个 PromptContext：scores 按传入顺序，rerank=true */
    private static HybridRetriever.PromptContext ctx(boolean rerankApplied, double... scores) {
        List<RagRetriever.RetrievedChunk> chunks = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            chunks.add(new RagRetriever.RetrievedChunk("片段" + i, "灵山志", scores[i]));
        }
        return new HybridRetriever.PromptContext(CONTEXT, chunks, scores.length, 120, rerankApplied);
    }

    private String ask(String q, HybridRetriever.PromptContext context) {
        when(retriever.buildPromptContext(anyString())).thenReturn(context);
        return tools.searchKnowledgeBase(q);
    }

    private double lowConfidenceCount() {
        var counter = registry.find("scenic.rag.low_confidence").counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("库内问题（0.99 起）：原样返回资料")
    void highScoresPassThrough() {
        // 实测「灵山大佛通高多少米」：0.992 0.969 0.968 0.933 0.903
        String result = ask(QUERY, ctx(true, 0.992, 0.969, 0.968, 0.933, 0.903));

        assertThat(ToolCards.cardJsonPart(result)).contains("knowledge_sources", "灵山志").doesNotContain("片段");
        assertThat(ToolCards.textPart(result)).isEqualTo(CONTEXT);
        assertThat(lowConfidenceCount()).isZero();
    }

    @Test
    @DisplayName("★ 库外/无信息（0.05 起）：拒答，且不把片段交给模型")
    void lowScoresAreRejected() {
        // 实测「大佛有电梯吗」：0.053 0.017 0.012 0.011 0.010
        String result = ask("大佛有电梯吗", ctx(true, 0.053, 0.017, 0.012, 0.011, 0.010));

        assertThat(result).contains("没有找到");
        assertThat(result).doesNotContain("参考资料1");    // 片段一个字都不给
        assertThat(lowConfidenceCount()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("top1 低但有一条明显突出（gap 大）：放行，让模型自己判断")
    void lowTop1WithBigGapPasses() {
        // 实测「灵山有缆车吗」：0.304 0.208 0.181 0.154 0.123
        // top1 低于 0.35，但 gap=0.181 > 0.08 —— 说明有一条相对突出，可能是「园内交通」的片段，
        // 给模型反而能答出「没有缆车，但有观光车」。
        String result = ask("灵山有缆车吗", ctx(true, 0.304, 0.208, 0.181, 0.154, 0.123));

        assertThat(ToolCards.textPart(result)).isEqualTo(CONTEXT);
        assertThat(lowConfidenceCount()).isZero();
    }

    @Test
    @DisplayName("分数很平但整体很高（梵宫）：放行 —— gap 小不等于不相关")
    void flatButHighScoresPass() {
        // 实测「灵山梵宫有什么特色」：0.994 0.993 0.987 0.984 0.978
        String result = ask("灵山梵宫有什么特色", ctx(true, 0.994, 0.993, 0.987, 0.984, 0.978));

        assertThat(ToolCards.textPart(result)).isEqualTo(CONTEXT);
    }

    // ─────────────────── 防线：不能拿不可比的分数做判断 ───────────────────

    @Test
    @DisplayName("★ RRF/向量分（rerank 未生效）永不拒答 —— 否则知识库整体判死")
    void rrfScoresNeverTriggerRejection() {
        // RRF 分 = Σ1/(60+rank)，最大约 0.033。若不加 rerankApplied 判断，
        // 这些分数全部低于 0.35 且 gap 极小 → 每一次检索都会被拒答。
        String result = ask(QUERY, ctx(false, 0.0328, 0.0320, 0.0315, 0.0310, 0.0305));

        assertThat(ToolCards.textPart(result)).isEqualTo(CONTEXT);
        assertThat(lowConfidenceCount()).isZero();
    }

    @Test
    @DisplayName("开关关掉：即使分数很低也放行（退回改造前行为）")
    void disabledNeverRejects() {
        KnowledgeTools off = new KnowledgeTools(retriever,
                new RetrievalConfidence(false, 0.35, 0.08),
                new AgentMetrics(registry));
        when(retriever.buildPromptContext(anyString())).thenReturn(ctx(true, 0.02, 0.01));

        assertThat(ToolCards.textPart(off.searchKnowledgeBase(QUERY))).isEqualTo(CONTEXT);
    }

    @Test
    @DisplayName("一条都没检索到：走原有空分支，不算低置信度")
    void emptyContextUsesOriginalBranch() {
        HybridRetriever.PromptContext empty =
                new HybridRetriever.PromptContext("", List.of(), 0, 0, true);

        String result = ask(QUERY, empty);

        assertThat(result).contains("没有检索到");
        assertThat(lowConfidenceCount()).isZero();   // 两个指标要分开算
    }

    @Test
    @DisplayName("单条结果：gap=0，只看绝对下限")
    void singleChunkUsesAbsoluteFloorOnly() {
        // 单条 0.02 → top1 低、gap=0 → 拒
        assertThat(ask(QUERY, ctx(true, 0.02))).contains("没有找到");
        // 单条 0.9 → 放行
        assertThat(ToolCards.textPart(ask(QUERY, ctx(true, 0.9)))).isEqualTo(CONTEXT);
    }
}
