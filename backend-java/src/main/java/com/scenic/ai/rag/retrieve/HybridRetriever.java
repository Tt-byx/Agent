package com.scenic.ai.rag.retrieve;

import com.scenic.ai.util.TokenCounter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 混合检索（P4 核心）：向量路 + BM25 关键词路，用 **RRF** 融合，可选再接 rerank。
 *
 * RRF（Reciprocal Rank Fusion）不依赖两路分数量纲，只用排名：
 *   score(d) = Σ 1 / (k + rank_i(d))，k 取 60（论文推荐值）
 * 这正是它比"加权求和"更稳的原因 —— 向量相似度（0~1）和 BM25 分数（无上界）没法直接加权。
 */
@Service
@Slf4j
public class HybridRetriever {

    /** 检索模式，供 P4 对照实验使用 */
    public enum Mode {
        /** 纯向量（P3 现状） */
        VECTOR,
        /** 向量 + BM25 + RRF */
        HYBRID,
        /** 混合 + rerank */
        HYBRID_RERANK
    }

    public static final String VECTOR_KEY = "vector";
    public static final String HYBRID_KEY = "hybrid";
    public static final String HYBRID_RERANK_KEY = "hybrid+rerank";

    private static final int RRF_K = 60;

    private final RagRetriever vectorRetriever;
    private final Bm25Index bm25Index;
    private final Reranker reranker;
    private final int topK;
    private final int poolSize;

    /**
     * 注入提示词的 RAG 上下文预算，**token 口径**（2026-11-09 从字符改过来，缺陷 4）。
     *
     * <p>原先这里是字符数（{@code max-context-chars: 2500}），而 Agent 侧的
     * {@code max-tokens / max-tool-tokens} 都是 token —— 同一个上下文被两把尺子量：
     * <ul>
     *   <li>中文：1 字 ≈ 1 token，2500 字 ≈ 2500 token，基本对得上；</li>
     *   <li>英文：1 字符 ≈ 0.25 token，2500 字符只有 600~700 token → 浪费 2/3 预算；</li>
     *   <li>公式/表格/生僻字：可能反过来超 3000，直接撞上工具结果上限被砍。</li>
     * </ul>
     * 单位不统一时，同一份 2500 字的资料可能只用掉 1/4 预算，也可能超预算被截断。
     *
     * <p>改成 token 后，{@code capToolResult} 那边不需要「2500 字 ≈ 2500 token」
     * 这种口口相传的换算了 —— 两处用的是同一个 {@link TokenCounter}。
     */
    private final int maxContextTokens;
    private final TokenCounter tokenCounter;
    private final Mode defaultMode;

    public HybridRetriever(RagRetriever vectorRetriever,
                           Bm25Index bm25Index,
                           Reranker reranker,
                           @org.springframework.beans.factory.annotation.Value("${rag.top-k:5}") int topK,
                           @org.springframework.beans.factory.annotation.Value("${rag.pool-size:20}") int poolSize,
                           @org.springframework.beans.factory.annotation.Value("${rag.max-context-tokens:3200}") int maxContextTokens,
                           @org.springframework.beans.factory.annotation.Value("${rag.mode:hybrid+rerank}") String modeName,
                           TokenCounter tokenCounter) {
        this.vectorRetriever = vectorRetriever;
        this.bm25Index = bm25Index;
        this.reranker = reranker;
        this.topK = topK;
        this.poolSize = Math.max(poolSize, topK);
        this.maxContextTokens = maxContextTokens;
        this.tokenCounter = tokenCounter;
        this.defaultMode = parseMode(modeName);
        log.info("混合检索默认模式: {}，上下文预算 {} token", defaultMode, maxContextTokens);
    }

    /**
     * 当前配置的默认模式对应的指标 key。
     *
     * <p>为什么需要：评测要按分类统计，但「三种模式 × 八个分类 = 24 组」
     * 数据太碎、读不出结论。分类维度只对**线上实际使用的模式**有意义 ——
     * 你关心的是「生产环境里价格类问题是不是特别差」，不是「纯向量模式下价格类多差」。
     *
     * <p>用配置驱动而不是硬编码 HYBRID_RERANK：如果哪天把 rag.mode 改回 vector，
     * 分类统计应该跟着变，否则统计的是没在跑的策略。
     */
    public String defaultModeKey() {
        return switch (defaultMode) {
            case VECTOR -> VECTOR_KEY;
            case HYBRID -> HYBRID_KEY;
            case HYBRID_RERANK -> HYBRID_RERANK_KEY;
        };
    }

    /**
     * 对话链路入口：按 `rag.mode` 配置的模式检索并拼装上下文。
     *
     * <p>2026-11-09：改为委托 {@link #buildPromptContext} —— 这样「生产用的文本」
     * 和「评测看的块」出自同一段代码，不会再出现「评测按 top-k=5 算、生产只注入 3 条」
     * 的口径分裂（缺陷 2）。
     */
    public String retrieveContext(String query) {
        return buildPromptContext(query).text();
    }

    /**
     * 一次检索的完整结果，供生产与评测共用。
     *
     * @param text      真正拼进提示词的文本
     * @param injected  真正拼进去的块（预算内、内容完整）
     * @param retrieved 检索一共返回了几条（injected 可能因为预算少于它）
     * @param tokens    注入文本的 token 数（2026-11-09 新增，让线上日志能报 token 而不是字符）
     * @param rerankApplied 本次的 {@code score} 是否来自 rerank
     *
     * <p><b>为什么必须带这个标记</b>（2026-11-17）：三种情况下 {@code score} 的量纲完全不同 ——
     * <ul>
     *   <li>rerank 成功 → {@code relevance_score}，0~1，可跨查询比较；</li>
     *   <li>hybrid（RRF 融合）→ {@code Σ 1/(60+rank)}，最大约 0.033，只是排名的函数；</li>
     *   <li>rerank 失败回退 → 向量分 / BM25 分，两路量纲还不一样。</li>
     * </ul>
     * 上层若不加区分地按「score &lt; 0.35 判为不相关」，在 RRF 下会 100% 命中 ——
     * 所有检索都被判成低置信度，知识库直接失效。所以判断必须以此标记为前提。
     */
    public record PromptContext(String text, List<RagRetriever.RetrievedChunk> injected,
                                int retrieved, int tokens, boolean rerankApplied) {}

    /**
     * 检索结果 + 分数来源。
     *
     * <p>{@code rerankApplied=false} 时，{@code chunks} 里的 score 来自向量路 / BM25 / RRF，
     * 量纲不可比，不能用来做相关性判断 —— 调用方应把它当「没有分数信息」处理。
     */
    public record RetrievalOutcome(List<RagRetriever.RetrievedChunk> chunks, boolean rerankApplied) {}

    /** 按配置的默认模式构建提示词上下文 */
    public PromptContext buildPromptContext(String query) {
        return buildPromptContext(query, defaultMode);
    }

    /**
     * 构建提示词上下文（可指定模式）。
     *
     * <p><b>为什么要有这个入口</b>：评测原先调 {@code retrieve()} 拿 top-k=5 条自己算指标，
     * 而生产调 {@code retrieveContext()} 只把预算内的 3 条拼进提示词。
     * 于是 Recall@5=0.907 里有一截是「检索到了但模型看不到」的虚高部分。
     * 现在两边都走这里，指标算在「模型看到的内容」上，口径不会再漂。
     */
    public PromptContext buildPromptContext(String query, Mode mode) {
        RetrievalOutcome outcome = retrieveWithMeta(query, mode);
        List<RagRetriever.RetrievedChunk> injected = new ArrayList<>();
        String text = toContext(outcome.chunks(), maxContextTokens, injected);
        return new PromptContext(text, injected, outcome.chunks().size(),
                tokenCounter.count(text), outcome.rerankApplied());
    }


    private static Mode parseMode(String name) {
        if (name == null || name.isBlank()) {
            return Mode.HYBRID_RERANK;
        }
        return switch (name.trim().toLowerCase()) {
            case "vector" -> Mode.VECTOR;
            case "hybrid" -> Mode.HYBRID;
            default -> Mode.HYBRID_RERANK;
        };
    }

    public List<RagRetriever.RetrievedChunk> retrieve(String query, Mode mode) {
        return retrieveWithMeta(query, mode).chunks();
    }

    /**
     * 同 {@link #retrieve}，但额外告诉调用方「这些 score 是不是 rerank 分」。
     *
     * <p>只有 {@code rerankApplied=true} 时，score 才可以按绝对值判断相关性 ——
     * 理由见 {@link PromptContext#rerankApplied()}。
     */
    public RetrievalOutcome retrieveWithMeta(String query, Mode mode) {
        if (mode == Mode.VECTOR) {
            return new RetrievalOutcome(vectorRetriever.retrieve(query), false);
        }

        // 1. 向量路（取候选池，先不设阈值）
        List<RagRetriever.RetrievedChunk> vectorHits = vectorRetriever.retrieve(query, poolSize, 0.0);
        // 2. 关键词路
        // D11：search 直接返回带内容的 Hit，不再需要拿 index 回查 ——
        // 原来 chunkAt(lexicalHits.get(rank).index()) 是一个「跨快照会失效」的句柄，
        // reload 之后同一个下标可能指向另一条切片。
        // D24：关键词路与向量路取同样大的候选池（poolSize），
        // 否则 RRF 融合时两路候选数差 4 倍（5 vs 20），关键词路的长尾命中永远进不了池子。
        List<Bm25Index.Hit> lexicalHits = bm25Index.search(query, poolSize);

        // 3. RRF 融合
        Map<String, Double> fusedScores = new LinkedHashMap<>();
        Map<String, RagRetriever.RetrievedChunk> byText = new HashMap<>();

        for (int rank = 0; rank < vectorHits.size(); rank++) {
            RagRetriever.RetrievedChunk chunk = vectorHits.get(rank);
            byText.putIfAbsent(chunk.text(), chunk);
            fusedScores.merge(chunk.text(), 1.0 / (RRF_K + rank + 1), Double::sum);
        }
        for (int rank = 0; rank < lexicalHits.size(); rank++) {
            Bm25Index.Hit hit = lexicalHits.get(rank);
            String text = hit.chunk().text();
            byText.putIfAbsent(text,
                    new RagRetriever.RetrievedChunk(text, hit.chunk().docTitle(), hit.score()));
            fusedScores.merge(text, 1.0 / (RRF_K + rank + 1), Double::sum);
        }

        List<RagRetriever.RetrievedChunk> merged = fusedScores.entrySet().stream()
                .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
                .map(e -> byText.get(e.getKey()))
                .toList();

        log.info("混合检索：向量 {} 条 + BM25 {} 条 → RRF 融合 {} 条", vectorHits.size(), lexicalHits.size(), merged.size());

        if (mode == Mode.HYBRID) {
            // RRF 分是 Σ 1/(60+rank)，最大约 0.033 —— 只是排名的函数，不能当相关性用
            return new RetrievalOutcome(merged.stream().limit(topK).toList(), false);
        }

        // 4. rerank（失败自动回退到融合结果）
        List<RagRetriever.RetrievedChunk> pool = merged.stream().limit(poolSize).toList();
        List<String> documents = pool.stream().map(RagRetriever.RetrievedChunk::text).toList();
        List<Reranker.Ranked> ranked = reranker.rerank(query, documents);

        if (ranked.isEmpty()) {
            // rerank 挂了，回退到融合结果 —— 此时 score 是向量 / BM25 原始分，量纲不可比
            return new RetrievalOutcome(pool.stream().limit(topK).toList(), false);
        }

        List<RagRetriever.RetrievedChunk> result = new ArrayList<>();
        for (Reranker.Ranked item : ranked) {
            if (item.index() < 0 || item.index() >= pool.size()) {
                continue;
            }
            RagRetriever.RetrievedChunk chunk = pool.get(item.index());
            result.add(new RagRetriever.RetrievedChunk(chunk.text(), chunk.docTitle(), item.relevanceScore()));
            if (result.size() >= topK) {
                break;
            }
        }
        // score = rerank 的 relevance_score，0~1，可以按绝对值判断相关性
        return new RetrievalOutcome(result, true);
    }

    /**
     * 把上下文拼装成注入提示词的文本（格式与 P3 一致）。
     *
     * <p>2026-10-29（D23）：超预算时**整块丢弃**，不再事后一刀切。
     * 原实现是拼完整个字符串再 {@code substring(0, maxContextChars)}，
     * 截断点可能落在半句话、甚至半个词中间 —— 模型会读到
     * 「【参考资料5】(来源: …) 灵山大佛通高 88」这种断头内容，
     * 比少给一条参考资料更糟：它看起来像一条完整信息，但语义不完整。
     *
     * <p>现在逐块累加，放不下就停在这一块之前。这样每一条注入的参考资料都是完整的。
     *
     * <p><b>2026-11-09（缺陷 4）</b>：预算单位从「字符」改成「token」。
     * 同一段上下文原先被两把尺子量（这边字符、Agent 侧 token）：
     * 中文 1 字 ≈ 1 token 勉强对得上，英文 1 字符只有 0.25 token（浪费 2/3 预算），
     * 公式/表格又可能反过来超限。现在两处都走 {@link TokenCounter}。
     */
    public String toContext(List<RagRetriever.RetrievedChunk> chunks, int maxContextTokens) {
        return toContext(chunks, maxContextTokens, new ArrayList<>());
    }

    /**
     * 逐块拼装，并把**实际注入的块**收集到 {@code injected}。
     *
     * <p>{@code injected} 是评测口径的依据：只有进了提示词的块才算「模型看到了」。
     * 传 {@code null} 表示不关心（老调用方）。
     *
     * <p>2026-11-09（缺陷 1）：裁剪日志从 INFO 提到 WARN，并把「检索 N 条 / 注入 M 条」
     * 一起打出来。原来只有一句 INFO「自第 4 条起放不下」，压测和线上根本看不见 ——
     * 配置写 top-k=5、实际注入 3 条这种事，就这么静默了很久。
     */
    public String toContext(List<RagRetriever.RetrievedChunk> chunks, int maxContextTokens,
                            List<RagRetriever.RetrievedChunk> injected) {
        if (chunks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < chunks.size(); i++) {
            RagRetriever.RetrievedChunk chunk = chunks.get(i);
            String block = "【参考资料" + (i + 1) + "】(来源: " + chunk.docTitle() + ")\n" + chunk.text();
            // 2026-11-09（缺陷 4）：按 token 计，不再按字符。
            // 分隔符 "\n\n" 在 cl100k 里约 1 个 token，这里按 2 保守算（宁多留余量）。
            int cost = tokenCounter.count(block) + (sb.length() > 0 ? 2 : 0);
            if (used + cost > maxContextTokens) {
                if (sb.length() == 0) {
                    // 第一条就超预算：仍然给它，否则「预算配小了」会变成「完全没有参考资料」。
                    // 这是唯一保留的「超预算」路径，属于配置异常时的兜底。
                    log.warn("RAG 上下文预算 {} token 小于最小切片（{} token），仍注入第一条",
                            maxContextTokens, cost);
                    sb.append(block);
                    if (injected != null) {
                        injected.add(chunk);
                    }
                } else {
                    log.warn("RAG 上下文预算 {} token：检索 {} 条，只注入 {} 条（自第 {} 条起放不下）",
                            maxContextTokens, chunks.size(), i, i + 1);
                }
                break;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(block);
            used += cost;
            if (injected != null) {
                injected.add(chunk);
            }
        }
        return sb.toString();
    }
}
