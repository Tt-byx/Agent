package com.scenic.ai.rag.retrieve;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 检索置信度判定（2026-11-17）。
 *
 * <p>补上「检索到了，但都不太相关」这个中间态。在此之前只有「一条都没检索到」
 * 才算否定信号 —— 只要返回了任意几条，哪怕 rerank 分都在 0.2~0.3，也会原样拼进提示词。
 * 模型拿到 5 条不相关的资料，要么硬找点什么答（幻觉），要么说「资料里没有」（靠运气）。
 *
 * <h2>为什么单独成类，而不是写在 KnowledgeTools 里</h2>
 * <p>因为<b>评测也要用同一套判据</b>。如果线上一个判断、评测另一个判断，
 * 会出现「离线拒答率 95%、线上照样编」的分裂 —— 这个项目在检索口径上已经踩过一次
 * （评测按 top-k=5 算、生产只注入 3 条，见 HybridRetriever#buildPromptContext 的注释）。
 * 判定只有一处实现，改阈值时两边一起变。
 *
 * <h2>判据：两个条件同时满足才拒</h2>
 * <ol>
 *   <li>{@code top1 < absoluteFloor} —— 最好的那条都不够好；</li>
 *   <li>{@code top1 - topN < relativeGap} —— 首尾分差很小，没有一条明显突出，
 *       说明是「一堆都不相关」而不是「一条勉强相关、其余是噪声」。</li>
 * </ol>
 * 宁可漏判不可错判：漏判只是把不相关的资料给了模型（和改造前一样），
 * 错判是把本该答出来的问题拒掉。
 *
 * <h2>前提：分数必须可比</h2>
 * <p>只在 {@code rerankApplied=true} 时判断。RRF 融合分是 {@code Σ 1/(60+rank)}，
 * 最大约 0.033 —— 拿它跟 0.35 比会 100% 命中，整个知识库被判死。
 * rerank 挂掉回退时分数同样不可比，也不判断。
 */
@Component
@Slf4j
public class RetrievalConfidence {

    private final boolean enabled;
    private final double absoluteFloor;
    private final double relativeGap;

    public RetrievalConfidence(
            @Value("${rag.confidence.enabled:true}") boolean enabled,
            @Value("${rag.confidence.absolute-floor:0.35}") double absoluteFloor,
            @Value("${rag.confidence.relative-gap:0.08}") double relativeGap) {
        this.enabled = enabled;
        this.absoluteFloor = absoluteFloor;
        this.relativeGap = relativeGap;
        log.info("[RAG] 置信度判定就绪：enabled={}，绝对下限={}，相对分差={}",
                enabled, absoluteFloor, relativeGap);
    }

    /**
     * 判定结果。
     *
     * @param lowConfidence 是否判为「都不相关」
     * @param top1          最高分（未判断时为 0，不代表真实分数）
     * @param topN          最低分
     */
    public record Verdict(boolean lowConfidence, double top1, double topN) {
        public double gap() {
            return top1 - topN;
        }
    }

    /**
     * 对一次检索结果做判定。
     *
     * <p>三种情况直接返回「不低置信度」（即放行）：
     * 开关关掉、分数不可比（rerank 未生效）、没有任何注入的切片。
     * 最后一种属于「一条都没检索到」，由调用方自己的空值分支处理，
     * 不该混进「低置信度」的计数里 —— 那两个指标回答的是不同问题。
     */
    public Verdict judge(HybridRetriever.PromptContext ctx) {
        if (!enabled || !ctx.rerankApplied() || ctx.injected().isEmpty()) {
            return new Verdict(false, 0.0, 0.0);
        }
        List<RagRetriever.RetrievedChunk> chunks = ctx.injected();
        double top1 = chunks.stream().mapToDouble(RagRetriever.RetrievedChunk::score).max().orElse(0.0);
        double topN = chunks.stream().mapToDouble(RagRetriever.RetrievedChunk::score).min().orElse(0.0);
        boolean low = top1 < absoluteFloor && (top1 - topN) < relativeGap;
        return new Verdict(low, top1, topN);
    }
}
