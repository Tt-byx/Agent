package com.scenic.ai.rag.ingest;

import com.scenic.ai.exception.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 切分器单元测试 —— 不依赖任何外部服务，可在 pgvector / embedding 未就绪时独立验证。
 */
class DocumentChunkerTest {

    private DocumentChunker chunker(int size, int overlap) {
        return new DocumentChunker(size, overlap, 2000);
    }

    @Test
    void blankTextYieldsNoChunks() {
        assertThat(chunker(10, 3).chunk(null)).isEmpty();
        assertThat(chunker(10, 3).chunk("   ")).isEmpty();
        assertThat(chunker(10, 3).chunk("\n\n\n")).isEmpty();
    }

    @Test
    void shortParagraphBecomesSingleChunkWithoutOverlap() {
        List<DocumentChunker.Chunk> chunks = chunker(100, 10).chunk("灵隐寺始建于东晋。");

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).text()).isEqualTo("灵隐寺始建于东晋。");
        assertThat(chunks.get(0).index()).isZero();
    }

    @Test
    void secondChunkIsPrefixedWithPreviousTail() {
        List<DocumentChunker.Chunk> chunks = chunker(10, 3).chunk("AAAAAA\n\nBBBBBB");

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).isEqualTo("AAAAAA");
        // 上一块尾部 3 字 + 本块内容
        assertThat(chunks.get(1).text()).isEqualTo("AAABBBBBB");
        assertThat(chunks.get(1).index()).isEqualTo(1);
    }

    @Test
    void oversizedParagraphIsSplitOnSentenceBoundary() {
        List<DocumentChunker.Chunk> chunks = chunker(12, 0).chunk("第一句。第二句。第三句。第四句。");

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).isEqualTo("第一句。第二句。第三句。");
        assertThat(chunks.get(1).text()).isEqualTo("第四句。");
    }

    @Test
    void singleOverlongSentenceIsHardSplit() {
        String overlongSentence = "甲".repeat(25) + "。";

        List<DocumentChunker.Chunk> chunks = chunker(10, 2).chunk(overlongSentence);

        // 26 字 / 步长 8 → 至少 4 块
        assertThat(chunks.size()).isGreaterThanOrEqualTo(3);
        assertThat(chunks.get(0).text()).hasSize(10);
    }

    @Test
    @DisplayName("★ 回归：超过单篇上限时明确拒绝，而不是静默截断")
    void oversizedTextIsRejectedNotTruncated() {
        DocumentChunker limited = new DocumentChunker(5, 0, 2);   // 上限 = 5×2 = 10 字符

        // 修复前：截断到 10 字后正常返回 2 个块，调用方看不出任何异常 ——
        // 知识库只进了前 10%，而导入结果「成功」。
        assertThatThrownBy(() -> limited.chunk("甲".repeat(100)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("100")
                .hasMessageContaining("10");
    }

    @Test
    @DisplayName("恰好等于上限时正常处理（边界不能被误杀）")
    void textExactlyAtLimitIsAccepted() {
        DocumentChunker limited = new DocumentChunker(5, 0, 2);   // 上限 10 字符

        assertThat(limited.chunk("甲".repeat(10))).isNotEmpty();
    }

    // ─────────────────── 硬切的重叠只能加一次（2026-11-16） ───────────────────

    /**
     * 造一个 900+ 字、不含中文句末标点的长串。
     *
     * <p>为什么要带序号：下面两个断言都基于「某两段文字是否相同」，
     * 如果内容本身有周期性（比如 "甲".repeat(n) 或 26 个字母循环），
     * 相邻的 50 字窗口可能天然相等，断言就会假阳性。
     * 加上递增序号后，任意两个不同的 50 字窗口内容必然不同。
     */
    private static String numberedSentence() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 220; i++) {
            sb.append('甲').append(i).append('乙');
        }
        return sb.toString();   // 约 990 字
    }

    @Test
    @DisplayName("★ 回归：硬切片的块内不能出现重复的重叠片段")
    void hardSplitDoesNotDoubleOverlap() {
        String sentence = numberedSentence();
        assertThat(sentence.length()).isGreaterThan(800);

        List<DocumentChunker.Chunk> chunks = chunker(400, 50).chunk(sentence);
        assertThat(chunks.size()).isGreaterThanOrEqualTo(2);

        for (int i = 1; i < chunks.size(); i++) {
            String text = chunks.get(i).text();
            if (text.length() >= 100) {
                // 修复前：块 i = 原句[i*350-50, i*350) + 原句[i*350-50, ...)
                // 前 50 字与随后 50 字完全相同 —— 同一段文字在一个块里出现两遍
                assertThat(text.substring(0, 50))
                        .as("块 %d 的前 50 字与紧随其后的 50 字相同，说明重叠被加了两次", i)
                        .isNotEqualTo(text.substring(50, 100));
            }
        }
    }

    @Test
    @DisplayName("★ 回归：总字数必须等于「原文 + 重叠 ×（块数-1）」，多了就是重复计入")
    void totalLengthEqualsSourcePlusOverlapPerBoundary() {
        String sentence = numberedSentence();

        List<DocumentChunker.Chunk> chunks = chunker(400, 50).chunk(sentence);

        int total = chunks.stream().mapToInt(c -> c.text().length()).sum();
        int expected = sentence.length() + 50 * (chunks.size() - 1);

        // 这个等式同时约束了两件事：每块都有重叠（不少），且只有一份（不多）。
        // 修复前 3 块的总长是 1190，而等式右边是 1090 —— 多出的 100 就是两份多余的 50 字。
        assertThat(total)
                .as("块数 %d，原文 %d 字", chunks.size(), sentence.length())
                .isEqualTo(expected);
    }

    @Test
    @DisplayName("英文段落也会走硬切（分句只认中文标点与换行，句号不算）")
    void englishParagraphTriggersHardSplit() {
        // 触发条件比「中文长句罕见」宽得多：SENTENCE_SPLIT 是 (?<=[。！？；\n])，
        // 英文句号不在其中，所以整段英文就是一个「句子」，超过 chunkSize 就直接硬切。
        String english = "The Ling Shan Grand Buddha is 88 meters tall. ".repeat(24);

        List<DocumentChunker.Chunk> chunks = chunker(400, 50).chunk(english);

        assertThat(chunks.size()).isGreaterThanOrEqualTo(2);
        for (int i = 1; i < chunks.size(); i++) {
            String text = chunks.get(i).text();
            if (text.length() >= 100) {
                assertThat(text.substring(0, 50))
                        .as("英文硬切片同样不能有块内重复（第 %d 块）", i)
                        .isNotEqualTo(text.substring(50, 100));
            }
        }
    }
}
