package com.scenic.ai.rag.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 评测集加载的校验。
 *
 * <p><b>为什么值得单独测</b>：评测集的格式完全靠 Tab 分隔，没有任何 schema 约束。
 * 多一个空格、把中文逗号当分隔符、少写一列 —— 都不会报错，只会静默地
 * 「读少一道题」或「分类全变成未分类」，然后你拿着一份错的指标去做技术决策。
 *
 * <p>所以这里不测检索逻辑（那要 Docker + pgvector），只测**数据契约**：
 * 题数、分类列是否被读到、每道题是否有期望事实。
 *
 * <p>构造参数传 null 是刻意的：{@code loadDataset()} 不碰检索器也不碰
 * embedding 模型，它只读 classpath 里的 TSV。用 null 能证明这一点，
 * 也避免了为了跑一个文件解析测试而启动整个 Spring 上下文。
 */
class RagEvalDatasetTest {

    private final RagEvalRunner runner = new RagEvalRunner(null, null, null);

    @Test
    @DisplayName("评测集能被完整加载，且每道题都有问题和期望事实")
    void datasetLoadsCompletely() {
        List<RagEvalRunner.Item> items = runner.loadDataset();

        assertFalse(items.isEmpty(), "评测集不该为空");
        assertTrue(items.size() >= 100,
                "题数应 ≥ 100（v2 目标），当前 " + items.size());

        for (RagEvalRunner.Item item : items) {
            assertFalse(item.question().isBlank(),
                    "第 " + item.no() + " 题没有题干");
            assertFalse(item.expectedFact().isBlank(),
                    "第 " + item.no() + " 题没有期望事实：" + item.question());
        }
    }

    @Test
    @DisplayName("分类列被正确读取（这是 2026-11-08 修掉的缺陷）")
    void categoryColumnIsRead() {
        List<RagEvalRunner.Item> items = runner.loadDataset();

        long uncategorized = items.stream()
                .filter(i -> "未分类".equals(i.category()))
                .count();
        assertEquals(0, uncategorized,
                "有 " + uncategorized + " 道题没有分类，说明 TSV 第三列缺失或格式不对");

        // 分布应覆盖主要分类，防止「整列读错位」这种低级但隐蔽的错误
        Map<String, Long> dist = items.stream()
                .collect(Collectors.groupingBy(RagEvalRunner.Item::category, Collectors.counting()));
        for (String expected : List.of("fact", "price", "culture", "concept")) {
            assertTrue(dist.getOrDefault(expected, 0L) > 0,
                    "分类 " + expected + " 数量为 0，实际分布：" + dist);
        }
    }

    @Test
    @DisplayName("题号连续且从 1 开始（注释行不占用题号）")
    void numberingIsContiguous() {
        List<RagEvalRunner.Item> items = runner.loadDataset();
        for (int i = 0; i < items.size(); i++) {
            assertEquals(i + 1, items.get(i).no(),
                    "题号不连续：第 " + (i + 1) + " 个元素的 no 是 " + items.get(i).no());
        }
    }
}
