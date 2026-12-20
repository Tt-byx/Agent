package com.scenic.ai.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工具卡片的编码约定。
 *
 * <p>LangChain4j 的 {@code @Tool} 方法只能返回字符串，但前端要的是结构化卡片。
 * 这里用一个**只在服务端拆开**的信封把两者放在一起：
 *
 * <pre>
 * 给模型看的自然语言
 * &lt;&lt;&lt;CARD_JSON&gt;&gt;&gt;
 * {"type":"ticket_preview","data":{...}}
 * &lt;&lt;&lt;END_CARD_JSON&gt;&gt;&gt;
 * </pre>
 *
 * <p>{@code AgentToolbox} 在执行完工具后会把信封拆掉：
 * 自然语言进模型上下文，JSON 通过 SSE 的 {@code tool_result} 事件直达前端。
 * 这样模型既不会被 JSON 干扰，也不会把卡片内容复述成一段难看的文字。
 */
public final class ToolCards {

    public static final String START = "\n<<<CARD_JSON>>>\n";
    public static final String END = "\n<<<END_CARD_JSON>>>";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolCards() {
    }

    public static String withCard(String text, String type, Map<String, Object> data) {
        try {
            return text + START + MAPPER.writeValueAsString(envelope(type, data)) + END;
        } catch (Exception e) {
            // 序列化失败不能影响主流程：退化为纯文本，卡片不展示
            return text;
        }
    }

    /**
     * 卡片信封 {@code {"type":...,"data":{...}}} —— 与 SSE {@code tool_result}
     * 事件里的 {@code card} 字段**完全同构**。
     *
     * <p>2026-12-10 新增：确认/取消按钮改走 REST（方案 §4.2）之后，卡片有两个出口 ——
     * 对话里由 {@link #withCard} 拼成字符串塞进工具返回值，REST 里由控制器直接返回对象。
     * 信封结构只在这里定义一次，否则两个出口迟早会一边多包一层、一边少包一层，
     * 前端渲染同一张卡片却要写两套判断。
     */
    public static Map<String, Object> envelope(String type, Map<String, Object> data) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("type", type);
        card.put("data", data);
        return card;
    }

    /** 从工具返回值里拆出自然语言部分。 */
    public static String textPart(String raw) {
        if (raw == null) {
            return "";
        }
        int start = raw.indexOf(START);
        if (start < 0) {
            return raw;
        }
        int end = raw.indexOf(END, start);
        return (end < 0 ? raw.substring(0, start) : raw.substring(0, start)).strip();
    }

    /** 从工具返回值里拆出卡片 JSON；没有卡片返回 null。 */
    public static String cardJsonPart(String raw) {
        if (raw == null) {
            return null;
        }
        int start = raw.indexOf(START);
        if (start < 0) {
            return null;
        }
        int end = raw.indexOf(END, start);
        if (end < 0) {
            return null;
        }
        String json = raw.substring(start + START.length(), end).strip();
        return json.isEmpty() ? null : json;
    }
}
