package com.scenic.ai.integration;

import java.util.List;

/**
 * 「拍照识景」的外部接缝（方案 §6.3 S-04）。
 *
 * <p><b>为什么这是一个网关而不是直接写进 Controller：</b>
 * 「这张照片是哪儿」在真实系统里有三种完全不同的实现路径，
 * 而且它们的成本、延迟、准确率差一个量级：
 * <ol>
 *   <li><b>特征库 + 向量检索</b>（最快、最省，需要先建景区图片库）；</li>
 *   <li><b>多模态大模型</b>（免建库、能答没见过的角度，但慢、贵、可能编）；</li>
 *   <li><b>二维码 / 定位辅助</b>（园区里其实到处都是导览牌，扫一下就知道在哪）。</li>
 * </ol>
 * 把选择权留在这一层，Controller 与前端卡片都不用改。
 *
 * <p><b>为什么必须允许「认不出来」：</b>这不是失败路径，是正常路径。
 * 游客拍的可能是自己、是饭、是一只猫。硬凑一个景点名比说「我没认出来」更糟 ——
 * 他会顺着错误的名字继续问，然后得到一整套错的讲解。
 * 所以 {@link Recognition#recognized()} 为 false 时，前端应该给的是
 * 「靠近一点/换个角度再拍一张」，而不是一个勉强的答案。
 */
public interface VisionGateway {

    /**
     * 识别结果。
     *
     * @param recognized 是否认出了景点；false 时 {@code reason} 说明原因（太模糊/不是景区画面）
     * @param confidence 置信度 0~1；演示实现里它是「图谱匹配度」，不是真实模型概率
     * @param guide      即时讲解（3~5 句，可直接展示给游客）
     */
    record Recognition(boolean recognized, String reason, String imageRef, double confidence,
                       String spotId, String name, String area, List<String> tags,
                       String summary, List<String> highlights, String tip, String guide) {

        public static Recognition unrecognized(String reason, String imageRef) {
            return new Recognition(false, reason, imageRef, 0, null, null, null, List.of(),
                    null, List.of(), null, null);
        }
    }

    /**
     * @param bytes    图片原始字节
     * @param filename 原始文件名（游客手机里常带着「大佛」这类线索，真实实现也会用到）
     * @param mimeType content-type，例如 image/jpeg
     */
    Recognition recognize(byte[] bytes, String filename, String mimeType);
}