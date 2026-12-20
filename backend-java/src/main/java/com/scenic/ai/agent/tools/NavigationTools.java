package com.scenic.ai.agent.tools;

import com.scenic.ai.integration.NavigationGateway;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 景区导航工具（只读）。
 *
 * <p>「找厕所」这种需求看起来简单，但它最能体现 Agent 和普通问答的差别：
 * 普通问答只会回一句「厕所在东侧」，Agent 会结合当前位置算出最近的一个、
 * 给出距离、步行时间和路线图。演示时这是最容易被观众感知的一类动作。
 */
@Component
@Slf4j
public class NavigationTools {

    private final NavigationGateway navigationGateway;

    public NavigationTools(NavigationGateway navigationGateway) {
        this.navigationGateway = navigationGateway;
    }

    @Tool("查询离游客当前位置最近的卫生间、医务室、母婴室、充电宝、观光车站、餐厅或出口，"
            + "并返回距离、步行时间和路线。游客问「厕所在哪」「最近的医务室」「怎么去餐厅」时调用。")
    public String findNearestFacility(
            @ToolMemoryId String memoryKey,
            @P("设施类型：卫生间、医务室、母婴室、充电宝、观光车站、餐厅、出口") String facilityType,
            @P("游客当前位置，例如：九龙灌浴、灵山大佛、梵宫、游客中心；不知道时填空字符串") String fromLocation) {

        String type = normalizeType(facilityType);
        String from = (fromLocation == null || fromLocation.isBlank()) ? "九龙灌浴" : fromLocation.strip();
        NavigationGateway.Route route = navigationGateway.nearest(type, from);

        Map<String, Object> data = routeData(route);
        data.put("facilityType", type);
        String text = "离「" + route.from() + "」最近的" + type + "是「" + route.to() + "」，"
                + "约 " + route.distanceMeters() + " 米，步行约 " + route.walkMinutes() + " 分钟。"
                + "路线：" + String.join("；", route.steps()) + "。";
        log.info("[TOOL] findNearestFacility({}, {}) -> {} ({}m)",
                type, from, route.to(), route.distanceMeters());
        return ToolCards.withCard(text, "navigation", data);
    }

    @Tool("规划景区内从 A 到 B 的步行路线。游客问「怎么去梵宫」「从大佛到五印坛城怎么走」时调用。")
    public String planRoute(
            @ToolMemoryId String memoryKey,
            @P("起点，例如：游客中心、九龙灌浴、灵山大佛、梵宫") String fromLocation,
            @P("终点，例如：梵宫、五印坛城、游客中心") String toLocation) {

        NavigationGateway.Route route = navigationGateway.route(fromLocation == null || fromLocation.isBlank() ? "九龙灌浴" : fromLocation, toLocation);
        Map<String, Object> data = routeData(route);
        String text = "从「" + route.from() + "」到「" + route.to() + "」约 "
                + route.distanceMeters() + " 米，步行约 " + route.walkMinutes() + " 分钟。"
                + "路线：" + String.join("；", route.steps()) + "。";
        log.info("[TOOL] planRoute({}, {}) -> {}m", fromLocation, toLocation, route.distanceMeters());
        return ToolCards.withCard(text, "navigation", data);
    }

    private Map<String, Object> routeData(NavigationGateway.Route route) {
        List<Map<String, Object>> points = new ArrayList<>();
        for (NavigationGateway.Point p : route.points()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", p.name());
            item.put("x", p.x());
            item.put("y", p.y());
            points.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("from", route.from());
        data.put("to", route.to());
        data.put("distanceMeters", route.distanceMeters());
        data.put("walkMinutes", route.walkMinutes());
        data.put("points", points);
        data.put("steps", route.steps());
        return data;
    }

    static String normalizeType(String type) {
        String t = type == null ? "" : type.strip();
        if (t.contains("厕所") || t.contains("洗手间") || t.contains("卫生间")) return "卫生间";
        if (t.contains("医务") || t.contains("医疗") || t.contains("急救")) return "医务室";
        if (t.contains("母婴") || t.contains("哺乳")) return "母婴室";
        if (t.contains("充电") || t.contains("充电宝")) return "充电宝";
        if (t.contains("观光车") || t.contains("车站") || t.contains("摆渡")) return "观光车站";
        if (t.contains("餐厅") || t.contains("吃饭") || t.contains("吃饭")) return "餐厅";
        if (t.contains("出口") || t.contains("大门") || t.contains("停车场")) return "出口";
        return t;
    }
}
