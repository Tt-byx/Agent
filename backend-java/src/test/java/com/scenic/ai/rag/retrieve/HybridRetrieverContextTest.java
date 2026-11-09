package com.scenic.ai.rag.retrieve;

import com.scenic.ai.rag.retrieve.RagRetriever.RetrievedChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HybridRetriever#toContext} 的预算裁剪测试。
 *
 * <p><b>这个测试锁的是缺陷 1</b>：配置 {@code rag.top-k: 5}，
 * 但 {@code rag.max-context-chars: 1500} 只装得下 3 块（单块约 420~475 字）。
 * 第 4、5 条被静默丢弃，而评测按 Recall@5 算分 —— 指标虚高，线上根本拿不到。
 *
 * <p>2026-11-09 把预算提到 2500，5 块能全装下。这个测试保证：
 * <ol>
 *   <li>预算够时注入条数 = 检索条数（配置与行为一致）</li>
 *   <li>预算不够时只注入前几条，且 injected 列表准确反映「模型看到了什么」</li>
 *   <li>第一条就超预算时仍然注入（否则预算配小 = 完全没有参考资料）</li>
 * </ol>
 */
class HybridRetrieverContextTest {

    /** 构造一个接近真实大小的块：正文 400 字 + 标题头，约 425 字 */
    private static RetrievedChunk chunk(int no) {
        // 用不同的填充字符，避免块之间内容重复影响断言
        return new RetrievedChunk("内容" + no + "x".repeat(398), "灵山胜境介绍" + no, 0.9);
    }

    private static List<RetrievedChunk> chunks(int n) {
        List<RetrievedChunk> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            list.add(chunk(i));
        }
        return list;
    }

    /** toContext 不依赖 Spring，直接 new 一个（其他字段用不到） */
    private static HybridRetriever retriever() {
        // 签名：vectorRetriever, bm25Index, reranker, topK, poolSize, maxContextChars, modeName
        return new HybridRetriever(null, null, null, 5, 20, 2500, "hybrid+rerank");
    }

    @Test
    @DisplayName("预算 2500：5 条全部注入（配置 top-k=5 与行为一致）")
    void injectsAllFiveWithinBudget() {
        List<RetrievedChunk> injected = new ArrayList<>();
        String text = retriever().toContext(chunks(5), 2500, injected);

        assertEquals(5, injected.size(),
                "2500 字应当装得下 5 块（每块约 425 字），实际注入 " + injected.size());
        assertTrue(text.contains("【参考资料5】"), "第 5 块的头也应当在文本里");
    }

    @Test
    @DisplayName("预算 1500（旧配置）：只注入 3 条，injected 如实反映")
    void oldBudgetOnlyInjectsThree() {
        List<RetrievedChunk> injected = new ArrayList<>();
        retriever().toContext(chunks(5), 1500, injected);

        assertEquals(3, injected.size(), "1500 字只装得下 3 块 —— 这正是缺陷 1 的现象");
        // 注入的必须是最前面的 3 条（按相关度排，不能跳着取）
        assertEquals("内容1", injected.get(0).text().substring(0, 3));
        assertEquals("内容3", injected.get(2).text().substring(0, 3));
    }

    @Test
    @DisplayName("第一条就超预算：仍然注入，不能变成「完全没有参考资料」")
    void alwaysInjectsFirstChunk() {
        List<RetrievedChunk> injected = new ArrayList<>();
        String text = retriever().toContext(chunks(3), 50, injected);

        assertEquals(1, injected.size());
        assertTrue(text.contains("【参考资料1】"));
        assertTrue(text.contains("内容1"));
    }

    @Test
    @DisplayName("空检索结果：返回空文本与空列表")
    void emptyChunks() {
        List<RetrievedChunk> injected = new ArrayList<>();
        String text = retriever().toContext(List.of(), 2500, injected);

        assertEquals("", text);
        assertTrue(injected.isEmpty());
    }

    @Test
    @DisplayName("injected 传 null 时不抛异常（老调用方兼容）")
    void nullInjectedIsSafe() {
        String text = retriever().toContext(chunks(2), 2500, null);
        assertTrue(text.contains("【参考资料2】"));
    }
}
