package com.scenic.ai.vision;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;

/**
 * 拍照识景的景点图谱（数据在 {@code resources/vision-spots.yml}）。
 *
 * <p>与 {@code SpotScheduleService} 同一套思路：**数据与规则分开、数据可被运营直接改**。
 * 这里只负责把 yml 绑成对象，识别规则在 {@code MockVisionGateway}。
 *
 * <p>为什么不用 `@ConfigurationProperties` 的 record 绑定：景点条目有 10 个字段，
 * 而且以后大概率会加（比如「拍照点位」「最佳时间」）。用可变 POJO 的好处是
 * 加一个可选字段不需要动构造器与所有调用点。
 */
@Component
@ConfigurationProperties(prefix = "vision")
@Data
@Slf4j
public class VisionSpotLibrary {

    /** 图谱条目 */
    @Data
    public static class Spot {
        private String id;
        private String name;
        private String area;
        private List<String> tags = new ArrayList<>();
        /** 文件名/描述里的线索词，用于「游客把照片存成 IMG_大佛.jpg」这种真实场景 */
        private List<String> keywords = new ArrayList<>();
        private String summary;
        private List<String> highlights = new ArrayList<>();
        private String tip;
        private String guide;
    }

    private List<Spot> spots = new ArrayList<>();

    @PostConstruct
    void logReady() {
        if (spots.isEmpty()) {
            log.warn("[VISION] 景点图谱为空（vision-spots.yml 未加载？），拍照识景会一律回「没认出来」");
            return;
        }
        log.info("[VISION] 景点图谱就绪：{} 个景点（{}）", spots.size(),
                spots.stream().map(Spot::getName).reduce((a, b) -> a + "、" + b).orElse(""));
    }

    public List<Spot> spots() {
        return spots;
    }
}