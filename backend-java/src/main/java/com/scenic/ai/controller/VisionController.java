package com.scenic.ai.controller;

import com.scenic.ai.dto.Result;
import com.scenic.ai.exception.ApiException;
import com.scenic.ai.integration.VisionGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 拍照识景（方案 §6.3 S-04）。
 *
 * <p><b>为什么这是一个独立接口，而不是一个 Agent 工具：</b>
 * 模型看不到图片 —— 它没有多模态输入。让模型「调工具识图」的话，
 * 它只能拿到一段文本描述，反而多一层不确定性。所以链路是：
 * <pre>
 *   前端拍照 → 压缩 → POST /api/vision/recognize → 直接给结论（含讲解）
 *          ↳ 游客点「让导游讲讲这里」→ 这条消息才进 Agent（走知识库，回答更细）
 * </pre>
 * 识图交给专门的一层，讲解交给 Agent —— 各做各擅长的事。
 *
 * <p><b>响应为什么带 {@code source}：</b>当前实现是演示替身，
 * 前端据此显示「演示识别」标签。等接真实特征库/多模态模型时只换 {@code VisionGateway} 实现，
 * 前端一行不用改；而观众从第一天起就知道这个能力的真实性边界。
 */
@RestController
@RequestMapping("/api/vision")
@Slf4j
public class VisionController {

    /** 演示上限：手机原图一般 3~8MB，前端已压缩到 1024px；20MB 足够兜住没压缩的情况 */
    private static final long MAX_BYTES = 20L * 1024 * 1024;

    private final VisionGateway visionGateway;

    public VisionController(VisionGateway visionGateway) {
        this.visionGateway = visionGateway;
    }

    @PostMapping("/recognize")
    public Result<Map<String, Object>> recognize(
            @RequestParam(value = "file", required = false) MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("没有收到照片，请重新拍一张");
        }
        if (file.getSize() > MAX_BYTES) {
            throw ApiException.badRequest("照片太大了，请重拍一张或换个角度");
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            log.warn("[VISION] 读取上传文件失败：{}", e.getMessage());
            throw ApiException.badRequest("照片读取失败，请重新拍一张");
        }

        long start = System.currentTimeMillis();
        VisionGateway.Recognition recognition = visionGateway.recognize(
                bytes, file.getOriginalFilename(), file.getContentType());
        log.info("[VISION] {} => recognized={} spot={} {}ms", file.getOriginalFilename(),
                recognition.recognized(), recognition.name(), System.currentTimeMillis() - start);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("recognized", recognition.recognized());
        data.put("source", "mock-vision");
        data.put("imageRef", recognition.imageRef());
        if (recognition.recognized()) {
            data.put("confidence", recognition.confidence());
            data.put("spotId", recognition.spotId());
            data.put("spotName", recognition.name());
            data.put("area", recognition.area());
            data.put("tags", recognition.tags());
            data.put("summary", recognition.summary());
            data.put("highlights", recognition.highlights());
            data.put("tip", recognition.tip());
            data.put("guideText", recognition.guide());
        } else {
            data.put("reason", recognition.reason());
        }
        return Result.success(data);
    }
}