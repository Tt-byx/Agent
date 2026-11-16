package com.scenic.ai.rag.ingest;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 文档切分器 —— 自 Python 版 {@code text_chunker.py} 演进而来。
 *
 * 策略：
 *   先按空行分段 → 超长段落按句子切 → 超长句子按字数硬切
 *   → **相邻短段合并**（A3：避免标题/表格行各自成碎片，实测把平均片长从 50 字拉到 300+ 字）
 *   → 相邻 chunk 之间加尾巴重叠。
 */
@Component
@Slf4j
public class DocumentChunker {

    /** 段落分隔：空行（允许中间有空白） */
    private static final Pattern PARAGRAPH_SPLIT = Pattern.compile("\\n\\s*\\n");

    /** 句子分隔：在中文句末标点或换行之后切分（零宽后顾断言） */
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[。！？；\\n])");

    private final int chunkSize;
    private final int overlap;
    private final int maxChunks;

    public DocumentChunker(
            @Value("${rag.chunk-size:400}") int chunkSize,
            @Value("${rag.chunk-overlap:50}") int overlap,
            @Value("${rag.max-chunks-per-doc:2000}") int maxChunks) {
        this.chunkSize = Math.max(chunkSize, 1);
        this.overlap = Math.max(overlap, 0);
        this.maxChunks = Math.max(maxChunks, 1);
    }

    /** 切片结果 */
    public record Chunk(String text, int index) {}

    public List<Chunk> chunk(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }

        String text = rawText.strip();

        // 防止超大文件产生过多 chunk
        int maxTextLen = maxChunks * chunkSize;
        if (text.length() > maxTextLen) {
            log.warn("文本过长（{} 字符），截断至 {} 字符", text.length(), maxTextLen);
            text = text.substring(0, maxTextLen);
        }

        List<String> rawChunks = new ArrayList<>();
        for (String paragraph : PARAGRAPH_SPLIT.split(text)) {
            String para = paragraph.strip();
            if (para.isEmpty()) {
                continue;
            }
            if (para.length() <= chunkSize) {
                rawChunks.add(para);
                continue;
            }
            splitOversizedParagraph(para, rawChunks);
        }

        // A3 · 合并相邻短段：纯段落切分会把标题、表格行这类短段落切成碎片
        // （实测 6020 字切出 120 片、平均 50 字），严重拉低检索信噪比。
        // 策略：相邻段落拼接，直到接近 chunkSize 才断开；合并后仍保证每片 ≤ chunkSize。
        List<String> merged = new ArrayList<>(rawChunks.size());
        StringBuilder buf = new StringBuilder();
        for (String piece : rawChunks) {
            if (buf.length() > 0 && buf.length() + piece.length() + 1 > chunkSize) {
                merged.add(buf.toString());
                buf.setLength(0);
            }
            if (buf.length() > 0) {
                buf.append('\n');
            }
            buf.append(piece);
            if (buf.length() >= chunkSize) {
                merged.add(buf.toString());
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) {
            merged.add(buf.toString());
        }
        rawChunks = merged;

        // 加相邻重叠（除第一个 chunk 外，前面拼上一块的尾部）
        List<Chunk> result = new ArrayList<>(rawChunks.size());
        for (int i = 0; i < rawChunks.size(); i++) {
            String chunk = rawChunks.get(i);
            if (i > 0 && overlap > 0) {
                String prev = rawChunks.get(i - 1);
                String overlapText = prev.length() > overlap
                        ? prev.substring(prev.length() - overlap)
                        : prev;
                chunk = overlapText + chunk;
            }
            result.add(new Chunk(chunk, i));
        }

        log.info("文本切片完成：{} 个 chunk（原文 {} 字符，chunkSize={}, overlap={}）",
                result.size(), text.length(), chunkSize, overlap);
        return result;
    }

    private void splitOversizedParagraph(String para, List<String> out) {
        StringBuilder current = new StringBuilder();
        for (String rawSentence : SENTENCE_SPLIT.split(para)) {
            String sentence = rawSentence.strip();
            if (sentence.isEmpty()) {
                continue;
            }
            if (current.length() + sentence.length() <= chunkSize) {
                current.append(sentence);
                continue;
            }

            if (current.length() > 0) {
                out.add(current.toString());
            }

            if (sentence.length() > chunkSize) {
                // 单句仍然超长：按字数硬切。
                //
                // 2026-11-16 修复：step 用 chunkSize，**不**减去 overlap。
                //
                // 原实现用 chunkSize - overlap（350），硬切片之间天然带 50 字重叠；
                // 但主流程第 ③ 步又给每块拼上「上一块末尾 50 字」——
                // 硬切产生的第 2 片及之后，开头会连着出现两遍同样的 50 字：
                //
                //   块2 = 原句[350,400) + 原句[350,750)
                //         └── 同一个 50 字片段，在同一个块里出现两次 ──┘
                //
                // 后果有两个：① embedding 把这段内容重复加权；
                // ② 块长从 400 涨到 450，索引体积多 12.5%。
                //
                // 为什么选择「这里不加重叠」而不是「硬切后跳过第 ③ 步」：
                // 后者要给 List<String> 额外带一份「这片是硬切来的」标记，
                // 主流程与合并阶段都得认这个标记；而重叠本该只有**一个**负责人 ——
                // 第 ③ 步对普通块和硬切片一视同仁，规则只有一条，读代码的人不用记例外。
                //
                // 触发条件比「中文长句」宽：SENTENCE_SPLIT 只认 。！？；与换行，
                // 英文段落一个句号都不认，整段就是一个「句子」——
                // 一段 500 词的英文必然走到这里。
                for (int i = 0; i < sentence.length(); i += chunkSize) {
                    out.add(sentence.substring(i, Math.min(i + chunkSize, sentence.length())));
                }
                current.setLength(0);
            } else {
                current.setLength(0);
                current.append(sentence);
            }
        }
        if (current.length() > 0) {
            out.add(current.toString());
        }
    }
}
