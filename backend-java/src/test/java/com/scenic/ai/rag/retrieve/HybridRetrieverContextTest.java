package com.scenic.ai.rag.retrieve;

import com.scenic.ai.rag.retrieve.RagRetriever.RetrievedChunk;
import com.scenic.ai.util.TokenCounter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HybridRetriever#toContext} 的预算裁剪测试。
 *
 * <p><b>缺陷 1</b>：配置 {@code rag.top-k: 5}，但预算装不下 5 块时，
 * 第 4、5 条被静默丢弃，而评测按 Recall@5 算分 —— 指标虚高，线上拿不到。
 * 这个测试保证 injected 列表如实反映「模型看到了什么」。
 *
 * <p><b>缺陷 4</b>：预算单位从字符改成 token。所以这里**不断言具体的块数**——
 * 一块 400 字的中文和 400 个 ASCII 字符，token 数差好几倍，
 * 写死「预算 1500 就注入 3 条」会让测试在词表或内容微调后莫名其妙地红。
 * 断言的是关系：大预算全装、极小预算兜底一条、中间预算只注入前缀。
 */
class HybridRetrieverContextTest {

    /** 用中文填充：cl100k 下 1 汉字 ≈ 1 token，比重复 ASCII 更稳定 */
    private static RetrievedChunk chunk(int no) {
        return new RetrievedChunk("灵山大佛通高八十八米用铜七百二十五吨".repeat(8),
                "灵山胜境介绍" + no, 0.9);
    }

    private static List<RetrievedChunk> chunks(int n) {
        List<RetrievedChunk> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            list.add(chunk(i));
        }
        return list;
    }

    /** toContext 不依赖 Spring，直接 new 一个（检索相关字段用不到） */
    private static HybridRetriever retriever() {
        // 签名：vectorRetriever, bm25Index, reranker, topK, poolSize,
        //       maxContextTokens, modeName, tokenCounter
        return new HybridRetriever(null, null, null, 5, 20,
                2700, "hybrid+rerank", new TokenCounter());
    }

    @Test
    @DisplayName("预算充足：5 条全部注入（配置 top-k=5 与行为一致）")
    void injectsAllFiveWithinBudget() {
        List<RetrievedChunk> injected = new ArrayList<>();
        String text = retriever().toContext(chunks(5), 100_000, injected);

        assertEquals(5, injected.size(), "预算给到 10 万 token，5 块必须全进");
        assertTrue(text.contains("【参考资料5】"), "第 5 块的头也应当在文本里");
    }

    @Test
    @DisplayName("极小预算：仍然注入第一条，不能变成「完全没有参考资料」")
    void alwaysInjectsFirstChunk() {
        List<RetrievedChunk> injected = new ArrayList<>();
        String text = retriever().toContext(chunks(5), 1, injected);

        assertEquals(1, injected.size());
        assertTrue(text.contains("【参考资料1】"));
    }

    @Test
    @DisplayName("中间预算：只注入前缀，injected 与实际文本一致")
    void partialBudgetInjectsPrefixOnly() {
        List<RetrievedChunk> all = chunks(5);
        TokenCounter counter = new TokenCounter();

        // 单块大小：用同样格式估一次，避免写死 token 数
        String sample = "【参考资料1】(来源: " + all.get(0).docTitle() + ")\n" + all.get(0).text();
        int blockTokens = counter.count(sample);
        int budget = blockTokens * 3 + blockTokens / 2;   // 够 3 块、不够 4 块

        List<RetrievedChunk> injected = new ArrayList<>();
        retriever().toContext(all, budget, injected);

        assertEquals(3, injected.size(),
                "预算 = 3.5 块，应当只注入 3 条（实际 " + injected.size()
                        + "，单块 " + blockTokens + " token）");
        // 注入的必须是最前面的 3 条，不能跳着取
        assertTrue(injected.get(0).docTitle().endsWith("1"));
        assertTrue(injected.get(2).docTitle().endsWith("3"));
    }

    @Test
    @DisplayName("空检索结果：返回空文本与空列表")
    void emptyChunks() {
        List<RetrievedChunk> injected = new ArrayList<>();
        String text = retriever().toContext(List.of(), 2700, injected);

        assertEquals("", text);
        assertTrue(injected.isEmpty());
    }

    @Test
    @DisplayName("injected 传 null 时不抛异常（老调用方兼容）")
    void nullInjectedIsSafe() {
        String text = retriever().toContext(chunks(2), 100_000, null);
        assertTrue(text.contains("【参考资料2】"));
    }
}
