package com.scenic.ai.integration;

import java.util.List;

/**
 * 景区室内外导航的外部接缝。
 *
 * 演示网关使用 park-map.json 的插画坐标，时间为步行估计值。
 * <p>导航是只读动作，没有两阶段确认；但「从哪出发」需要明确 ——
 * 演示里默认以九龙灌浴为当前位置，并在卡片上标注，避免模型编造游客位置。
 */
public interface NavigationGateway {

    /** 设施类型：卫生间 / 医务室 / 母婴室 / 充电宝 / 观光车站 / 餐厅 / 出口。 */
    record Facility(String id, String name, String type, String area,
                    int x, int y, String description) {}

    /** 路径点，x/y 为 底图的示意坐标。 */
    record Point(String name, int x, int y) {}

    record Route(String from, String to, int distanceMeters, int walkMinutes,
                 List<Point> points, List<String> steps) {}

    List<Facility> facilities(String type);

    Route route(String fromName, String toName);

    /** 找离 fromName 最近的某类设施，并返回过去的路线。 */
    Route nearest(String type, String fromName);
}
