package com.scenic.ai.agent.core;

import dev.langchain4j.agent.tool.Tool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按意图裁剪工具集（方案 §2.7 ③）的两条底线。
 *
 * <p>这层逻辑最大的风险不是「没裁到」，而是**裁错了**：
 * <ul>
 *   <li>白名单里写了一个不存在的工具名（工具改名后最容易发生）——
 *       后果是某个意图下模型少一个工具，表现为「它突然不会订票了」，而且没有任何错误日志；</li>
 *   <li>把「多意图」判成单意图 —— 后果是演示主线「票和饭都订好」只做了一半。</li>
 * </ul>
 * 两条都在这里用真实工具表 + 真实句子钉住，不依赖 Spring 容器。
 */
class ToolSelectorTest {

    /** 反射扫出所有 {@code @Tool} 方法名 —— 与 AgentToolbox 用 ToolSpecifications 得到的是同一批 */
    private static Set<String> realToolNames() {
        Set<String> names = new HashSet<>();
        String[] classes = {
                "com.scenic.ai.agent.tools.ScenicTools",
                "com.scenic.ai.agent.tools.TripPlanner",
                "com.scenic.ai.agent.tools.KnowledgeTools",
                "com.scenic.ai.agent.tools.MemoryTools",
                "com.scenic.ai.agent.tools.NavigationTools",
                "com.scenic.ai.agent.tools.DiningTools",
                "com.scenic.ai.agent.tools.TicketBookingTools",
                "com.scenic.ai.agent.tools.OrderTools",
                "com.scenic.ai.agent.tools.SecondaryTools",
                "com.scenic.ai.agent.tools.SupportTools",
                "com.scenic.ai.agent.tools.DebugTools",
        };
        for (String className : classes) {
            try {
                Class<?> clazz = Class.forName(className);
                for (Method method : clazz.getDeclaredMethods()) {
                    if (method.isAnnotationPresent(Tool.class)) {
                        names.add(method.getName());
                    }
                }
            } catch (ClassNotFoundException e) {
                // 故障注入工具是可选的，缺了不算错
            }
        }
        return names;
    }

    @Test
    @DisplayName("每个白名单里的工具名都必须真实存在（工具改名后这里必须炸）")
    void everyWhitelistedToolExists() {
        Set<String> real = realToolNames();
        assertFalse(real.isEmpty(), "一个工具都没扫到，说明反射路径写错了");

        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : ToolSelector.profiles().entrySet()) {
            for (String name : entry.getValue()) {
                if (!real.contains(name)) {
                    missing.add(entry.getKey() + " → " + name);
                }
            }
        }
        for (String name : ToolSelector.base()) {
            if (!real.contains(name)) {
                missing.add("BASE → " + name);
            }
        }
        assertTrue(missing.isEmpty(),
                "白名单引用了不存在的工具（工具改名了？同步更新 ToolSelector）：" + missing);
    }

    @Test
    @DisplayName("每个意图的工具体量控制在 3~8 个（这就是「降首 token」的验收标准）")
    void profileSizeIsBounded() {
        for (Map.Entry<String, List<String>> entry : ToolSelector.profiles().entrySet()) {
            int size = entry.getValue().size() + ToolSelector.base().size();
            assertTrue(size >= 3, entry.getKey() + " 白名单过小（" + size + "），可能裁掉了必须的工具");
            assertTrue(size <= 8, entry.getKey() + " 白名单过大（" + size + "），失去了裁剪意义");
        }
    }

    @Test
    @DisplayName("单意图能judged：门票/餐厅/导航/演出/天气/订单/投诉/二消")
    void singleIntentClassification() {
        assertEquals(Set.of("TICKET"), ToolSelector.classify("门票多少钱"));
        assertEquals(Set.of("TICKET"), ToolSelector.classify("帮我订两张明天的成人票"));
        assertEquals(Set.of("DINING"), ToolSelector.classify("有什么好吃的"));
        assertEquals(Set.of("DINING"), ToolSelector.classify("帮我订个位"));
        assertEquals(Set.of("NAV"), ToolSelector.classify("最近的卫生间在哪"));
        assertEquals(Set.of("SUPPORT"), ToolSelector.classify("我要投诉排队太久"));
        assertEquals(Set.of("SUPPORT"), ToolSelector.classify("我手机丢了怎么办"));
        // 投诉的同时提到餐厅（「投诉素斋馆」）会命中两个意图 → 退回全量。
        // 这是有意的保守：漏判只是多带几份工具说明，裁错会让模型办不成事。
        assertTrue(ToolSelector.classify("我要投诉素斋馆").size() > 1);
        assertEquals(Set.of("SECONDARY"), ToolSelector.classify("观光车多少钱"));
        assertEquals(Set.of("CONFIRM"), ToolSelector.classify("确认"));
    }

    @Test
    @DisplayName("★ 演示主线「把票和饭都订好」必须判成多意图（→ 退回全量，不能只带一半工具）")
    void demoMainLineIsMultiIntent() {
        assertTrue(ToolSelector.classify("明天订两张成人票，再约中午12点灵山素食馆两位")
                .containsAll(Set.of("TICKET", "DINING")));
        Set<String> hit = ToolSelector.classify("明天来，帮我把票和饭都订好");
        assertTrue(hit.contains("TICKET"), "应命中 TICKET，实际 " + hit);
        assertTrue(hit.contains("DINING"), "应命中 DINING，实际 " + hit);
        assertTrue(hit.size() > 1, "多意图必须退回全量工具集，实际 " + hit);
    }

    @Test
    @DisplayName("判不出意图的句子返回空集（调用方据此退回全量）")
    void unknownQuestionHasNoIntent() {
        assertTrue(ToolSelector.classify("你好").isEmpty());
        assertTrue(ToolSelector.classify("").isEmpty());
        assertTrue(ToolSelector.classify(null).isEmpty());
        assertTrue(ToolSelector.classify("你能做什么").isEmpty());
    }
}