package com.scenic.ai.agent.tools;

import com.scenic.ai.observability.AgentMetrics;
import com.scenic.ai.rag.retrieve.HybridRetriever;
import com.scenic.ai.rag.retrieve.RetrievalConfidence;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 知识库检索工具。
 *
 * <p>之前每一轮对话都是无条件的查知识库，浪费资源，。现在把查知识库变成一个可调用的工具，需要调用的时候才调用
 */
@Component
@Slf4j
public class KnowledgeTools {

    private final HybridRetriever hybridRetriever;
    private final RetrievalConfidence confidence;
    private final AgentMetrics metrics;

    public KnowledgeTools(HybridRetriever hybridRetriever,
                          RetrievalConfidence confidence,
                          AgentMetrics metrics) {
        this.hybridRetriever = hybridRetriever;
        this.confidence = confidence;
        this.metrics = metrics;
    }

    @Tool("检索灵山胜境景区的知识库，返回与问题最相关的资料片段。"
            + "当游客询问景区的历史、文化、景点介绍、景点参数、门票规则、游览路线、开放信息等**事实性问题**时，必须调用本工具获取依据，不要凭记忆回答。"
            + "闲聊、打招呼、以及问天气/票价计算/演出时刻这类有专用工具的问题，不要调用本工具。")
    public String searchKnowledgeBase(@P("检索用的查询语句，建议用游客原话或提炼后的关键词，例如：灵山大佛通高多少米") String query) {
        // 2026-11-09（缺陷 7）：改用 buildPromptContext —— 它除了文本，
        // 还返回「检索了几条 / 注入了几条 / 多少 token」。
        //
        // 原先只取 text，线上日志只有「命中 2371 字」，看不到「检索 5 条、注入 4 条」。
        // 下次预算配漂移（top-k 改成 8 但预算没跟上），评测能发现，线上毫无信号 ——
        // 而上一轮修的正是「静默不一致」。
        HybridRetriever.PromptContext ctx = hybridRetriever.buildPromptContext(query);
        String context = ctx.text();

        metrics.ragContext(ctx.injected().size(), ctx.retrieved());

        if (context == null || context.isBlank()) {
            String empty = "知识库中没有检索到与「" + query + "」相关的内容。";
            log.info("[TOOL] search_knowledge_base(query={}) -> {}", query, empty);
            return empty;
        }

        // 2026-11-17：补上「检索到了，但都不太相关」这个中间态。
        // 判定逻辑在 RetrievalConfidence 里 —— 评测用同一套，避免两边判据漂移。
        RetrievalConfidence.Verdict verdict = confidence.judge(ctx);
        if (verdict.lowConfidence()) {
            metrics.ragLowConfidence();
            // 文案刻意**不枚举**「餐饮/住宿/交通」这些类别 —— 实测知识库里是有餐饮内容的
            // （4 条切片），把一个「其实有资料、只是没检索到」的类别说成「景区之外」，
            // 等于用一句错误的前提去解释一次检索失败。
            String weak = "知识库里没有找到与「" + query + "」直接相关的内容"
                    + "（最高相关度 " + String.format("%.2f", verdict.top1()) + "，低于可信阈值）。"
                    + "请如实告诉游客你查不到这方面的信息，不要依据不相关的片段推测，也不要编造；"
                    + "如果游客确实需要，建议他向景区客服或工作人员确认。";
            log.warn("[TOOL] search_knowledge_base(query={}) -> 低置信度拒答"
                            + "（top1={}，topN={}，检索 {} 条）",
                    query, String.format("%.2f", verdict.top1()),
                    String.format("%.2f", verdict.topN()), ctx.retrieved());
            return weak;
        }

        log.info("[TOOL] search_knowledge_base(query={}) -> 检索 {} 条，注入 {} 条，{} token",
                query, ctx.retrieved(), ctx.injected().size(), ctx.tokens());
        var titles = ctx.injected().stream().map(chunk -> chunk.docTitle())
                .filter(title -> title != null && !title.isBlank()).distinct().limit(6).toList();
        return ToolCards.withCard(context, "knowledge_sources",
                java.util.Map.of("titles", titles, "retrieved", ctx.retrieved(), "injected", ctx.injected().size()));
    }
}
