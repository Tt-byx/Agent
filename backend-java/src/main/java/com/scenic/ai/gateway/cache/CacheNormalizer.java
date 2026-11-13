package com.scenic.ai.gateway.cache;

import org.springframework.stereotype.Component;

/**
 * 缓存键的文本归一化（2026-11-10 · L1 精确匹配的前置步骤）。
 *
 * <p><b>职责边界：只做「同一个问题换个写法」的归一，不做语义归一。</b>
 * 同义词替换、分词、纠错都不在这里 —— 那是 L2 语义层的职责。
 * L1 只认「字节级重复」，所以归一化越保守越好：多归一会把不同的问题合成同一个键，
 * 而合成错误的代价是**直接返回别人的答案**。
 *
 * <p><b>为什么必须有这一步</b>：用户在手机上打字，全角半角混用、句末带问号、
 * 多打一个空格是常态。不做归一的话，
 * 「灵山大佛有多高」「灵山大佛有多高？」「灵山大佛有多高 」
 * 会变成三个不同的 key，L1 的命中率会低到没意义（而每次写入都要多存一条）。
 *
 * <p><b>规则（严格按顺序）</b>：
 * <ol>
 *   <li>strip 首尾空白</li>
 *   <li>全角转半角（数字、字母、标点）</li>
 *   <li>连续空白压成一个空格</li>
 *   <li>去掉句末标点（。！？.!?~～）</li>
 *   <li>ASCII 转小写；中文不动</li>
 * </ol>
 *
 * <p><b>中文为什么不转小写</b>：中文没有大小写概念，{@code toLowerCase()} 对汉字是空操作，
 * 但对全角字母有副作用（会先被第 2 步转成半角）。顺序固定成「先全角转半角、再转小写」，
 * 结果才是确定的。
 */
@Component
public class CacheNormalizer {

    /** 全角可见字符起点 U+FF01（！） */
    private static final char FULLWIDTH_START = '\uFF01';
    /** 全角可见字符终点 U+FF5E（～） */
    private static final char FULLWIDTH_END = '\uFF5E';
    /** 全角与半角的码位差：U+FF01 - U+0021 */
    private static final int FULLWIDTH_OFFSET = 0xFEE0;
    /** 全角空格 U+3000，单独处理（不在上面那个连续区间里） */
    private static final char IDEOGRAPHIC_SPACE = '\u3000';

    /** 句末标点：只在结尾剥离，出现在句中的保留（「真的吗？那门票呢」中间的问号有语义） */
    private static final String TRAILING_PUNCTUATION = "。！？.!?~～";

    /**
     * 归一化。任何输入都不抛异常：{@code null} / 空串原样返回空串。
     *
     * @param query 用户原始输入
     * @return 用于计算缓存 key 的规范形式
     */
    public String normalize(String query) {
        if (query == null) {
            return "";
        }
        String s = query.strip();
        if (s.isEmpty()) {
            return "";
        }

        s = toHalfWidth(s);
        s = s.replaceAll("\\s+", " ").strip();
        s = stripTrailingPunctuation(s);
        s = asciiToLowerCase(s);
        return s;
    }

    /** 全角转半角：U+FF01~U+FF5E 减 0xFEE0，全角空格单独换成半角空格 */
    private static String toHalfWidth(String s) {
        char[] chars = s.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char c = chars[i];
            if (c == IDEOGRAPHIC_SPACE) {
                chars[i] = ' ';
            } else if (c >= FULLWIDTH_START && c <= FULLWIDTH_END) {
                chars[i] = (char) (c - FULLWIDTH_OFFSET);
            }
        }
        return new String(chars);
    }

    /** 反复剥离句末标点：「真的吗？？？」→「真的吗」 */
    private static String stripTrailingPunctuation(String s) {
        int end = s.length();
        while (end > 0 && TRAILING_PUNCTUATION.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(0, end).strip();
    }

    /**
     * 只把 ASCII 字母转小写。
     *
     * <p>不用 {@code String.toLowerCase()}：它会受默认 Locale 影响
     * （土耳其语的 {@code "I".toLowerCase()} 是 {@code "ı"}），
     * 会让同一份缓存在不同 JVM 参数下算出不同的 key。
     */
    private static String asciiToLowerCase(String s) {
        char[] chars = s.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char c = chars[i];
            if (c >= 'A' && c <= 'Z') {
                chars[i] = (char) (c + ('a' - 'A'));
            }
        }
        return new String(chars);
    }
}
