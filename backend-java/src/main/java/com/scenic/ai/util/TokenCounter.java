package com.scenic.ai.util;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.stereotype.Component;

/**
 * Token 估算器（2026-11-09 引入）。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>改造前上下文预算按**字符数**算，而且裁剪时按「剩余字符 / 每条 200 字」估算能放几条。
 * 两个地方不靠谱：
 *
 * <ol>
 *   <li><b>字符 ≠ token</b>：中文一个汉字平均 1~2 token，英文一个单词约 1~1.3 token，
 *       数字和标点又不同。同样 1000 字的中文段落和英文段落，token 数能差一倍。</li>
 *   <li><b>按条数而不是按内容算</b>：一条 800 字的长回答和一条 20 字的「你好」
 *       被当成同样大小。真正占满窗口的是长回答，而被裁掉的却可能是几条短的问答 ——
 *       裁剪结果和实际占用脱节。</li>
 * </ol>
 *
 * <h3>为什么用 cl100k_base</h3>
 *
 * <p>项目主模型是 DeepSeek，它的 tokenizer 是自研的，没有公开的 JVM 实现。
 * cl100k_base 是 GPT-4 系的 BPE，和 DeepSeek 同属 BPE 家族，对中英文的切分**量级一致**，
 * 用来做预算控制足够（我们不需要精确到个位，只需要「大概装不装得下」）。
 *
 * <p><b>实测校准（2026-11-09）</b>：6 条消息、约 130 个中文字符，DeepSeek 返回
 * {@code prompt_tokens=136}。cl100k_base 对同样的中文通常算得更多（约 1 字 1~1.5 token），
 * 也就是说本估算**偏保守** —— 预算会比实际先用完。方向是安全的：
 * 宁可少带一轮历史，也不会超模型窗口。
 *
 * <p>词表打包在 jtokkit 的 jar 里，**离线可用**，不走网络。
 *
 * <p>性能：纯 CPU，几千字的文本在微秒级。一次对话调用 20 次左右（每次一条历史消息），
 * 相对 LLM 的秒级延迟可以忽略。
 */
@Component
public class TokenCounter {

    /**
     * 延迟加载的编码注册表 —— 只加载实际用到的那套词表。
     *
     * <p>不用 {@code newDefaultEncodingRegistry()}：那个会把 o200k 等几套词表都装进内存
     * （十几 MB），而项目只用 cl100k_base 一套。
     */
    private final Encoding encoding =
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);

    /**
     * 估算文本的 token 数。
     *
     * @param text 任意文本；{@code null} 或空串返回 0
     * @return token 数（估算值）
     */
    public int count(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return encoding.countTokens(text);
    }

    /**
     * 把文本截到不超过 {@code maxTokens} 个 token（2026-11-09 新增）。
     *
     * <p>用于工具输出兜底：工具返回值直接进 {@code ToolExecutionResultMessage}，
     * 原先完全不受任何预算约束（一次 1500 字，6 步 × 4 工具能堆到几万字）。
     *
     * <p>按 token 切而不是按字符切：中文 1 字约 1~1.5 token，按字符切会切不准；
     * 而且这里必须用 decode 还原，直接 substring 可能落在多字节字符中间。
     *
     * <p>代价：截断点可能落在句子中间。对「参考资料」这种结构化文本影响不大，
     * 且调用方会在末尾追加「已截断」提示，模型能意识到内容不完整。
     *
     * @return 截断后的文本；原文不超限时原样返回；{@code maxTokens <= 0} 返回空串
     */
    public String truncate(String text, int maxTokens) {
        if (text == null || text.isEmpty() || maxTokens <= 0) {
            return "";
        }
        // jtokkit 的 encode 返回自定义 IntArrayList（内部是 int[]），
        // 没有 subList，只能自己把前 N 个 token 挪进一个新容器。
        com.knuddels.jtokkit.api.IntArrayList tokens = encoding.encode(text);
        if (tokens.size() <= maxTokens) {
            return text;
        }
        com.knuddels.jtokkit.api.IntArrayList head =
                new com.knuddels.jtokkit.api.IntArrayList(maxTokens);
        for (int i = 0; i < maxTokens; i++) {
            head.add(tokens.get(i));
        }
        return stripBrokenTail(encoding.decode(head));
    }

    /**
     * 按**语义块边界**截断（2026-11-09 新增，缺陷 6）。
     *
     * <h3>为什么不能直接用 {@link #truncate}</h3>
     *
     * <p>{@code HybridRetriever.toContext} 花了大段注释论证「半句话比没有更糟」，
     * 为此专门选了「整块丢弃」而不是事后 substring。但上层 {@code capToolResult}
     * 又用 token 硬切一刀 —— 两层都截断、粒度不同，上层是最后一道，一定赢，
     * 于是「每条参考资料都完整」的承诺在最外层被破掉。
     *
     * <p>典型断头：
     *
     * <pre>
     * 【参考资料5】(来源: 灵山胜境介绍)
     * 灵山大佛通高 88 米，其中佛体 79 米、莲花瓣 9 米，加上台基
     * </pre>
     *
     * <p>模型读到的是「通高 88 米」这个事实，但后半句「总高 101.5 米」没了 ——
     * 它不会意识到这条资料不完整。
     *
     * <h3>怎么做</h3>
     *
     * <p>从后往前找块标记（{@code 【参考资料}），取「能装进预算的最后一块之前」。
     * 非分块结构（天气、票价这类短文本）退化为普通的 token 截断 ——
     * 它们本来就不会超，退化路径基本用不到。
     *
     * @param blockMarker 块标记前缀，例如 {@code 【参考资料}
     */
    public String truncateAtBlockBoundary(String text, int maxTokens, String blockMarker) {
        if (text == null || text.isEmpty() || maxTokens <= 0) {
            return "";
        }
        if (count(text) <= maxTokens) {
            return text;
        }
        if (blockMarker == null || blockMarker.isEmpty()) {
            return truncate(text, maxTokens);
        }

        java.util.List<Integer> starts = new java.util.ArrayList<>();
        int idx = text.indexOf(blockMarker);
        while (idx >= 0) {
            starts.add(idx);
            idx = text.indexOf(blockMarker, idx + blockMarker.length());
        }
        if (starts.isEmpty()) {
            return truncate(text, maxTokens);   // 不是分块结构
        }

        // 从后往前试：能不能保住前 k 块（k 从「除最后一块外的全部」递减到 1）
        for (int k = starts.size() - 1; k >= 1; k--) {
            String candidate = text.substring(0, starts.get(k)).stripTrailing();
            if (!candidate.isEmpty() && count(candidate) <= maxTokens) {
                return candidate;
            }
        }
        // 连第一块都装不下：退回 token 截断（此时「完整性」已无从谈起）
        return truncate(text, maxTokens);
    }

    /**
     * 去掉 decode 出来末尾的残缺字节。
     *
     * <p>BPE 的 token 边界**不等于字符边界** —— 一个汉字可能被切成 2~3 个 token，
     * 取前 N 个 token 再 decode 时，最后一个字符可能只还原出一半，
     * 表现为 U+FFFD（替换字符，俗称「问号方块」）。
     *
     * <p>不处理的话，截断结果会带着一个 � 出现在模型上下文里。
     */
    private static String stripBrokenTail(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\uFFFD') {
            end--;
        }
        return text.substring(0, end);
    }
}
