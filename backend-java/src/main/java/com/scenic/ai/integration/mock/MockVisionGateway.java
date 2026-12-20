package com.scenic.ai.integration.mock;

import com.scenic.ai.demo.DemoIdGenerator;
import com.scenic.ai.integration.VisionGateway;
import com.scenic.ai.vision.VisionSpotLibrary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

/**
 * 拍照识景的演示实现：**特征库的替身**（方案 §6.3 S-04）。
 *
 * <p><b>它不是什么：</b>它不是真的图像识别 —— 没有神经网络、没有特征向量。
 * 所以响应里一定带 {@code source: "mock-vision"}，前端据此显示「演示识别」标签。
 * 这一点必须诚实：把这个能力说成「AI 看图」，懂行的观众一眼就能戳破。
 *
 * <p><b>它是什么：</b>一个行为上像特征库的替身，三条规则同时成立时才有结果：
 * <ol>
 *   <li><b>图片要过关</b>：非空、≥8KB、能被解码、最短边 ≥200px ——
 *       这对应真实特征检索的前置门槛（太小的图取不到特征，糊图匹配不到）；</li>
 *   <li><b>文件名有线索就优先</b>：游客常把照片存成 {@code IMG_大佛.jpg}，
 *       真实实现里 EXIF/相册分类也能提供这条线索；</li>
 *   <li><b>否则按内容哈希确定性挑一条</b>：同一张图每次结果一致（演示可重复），
 *       换一张图就换结果 —— 比随机数好，随机数会让「同一张照片识别出两个景点」。</li>
 * </ol>
 *
 * <p>换成真实实现时只需要新增 {@code VectorVisionGateway implements VisionGateway}，
 * Controller、前端卡片、卡片字段都不用动。
 */
@Component
@ConditionalOnProperty(prefix = "demo.gateway", name = "mode", havingValue = "mock", matchIfMissing = true)
@Slf4j
public class MockVisionGateway implements VisionGateway {

    /** 能取特征的最低字节数：小于它的图基本是缩略图/截图碎片 */
    private static final int MIN_BYTES = 8 * 1024;
    /** 最短边下限：真实特征库在 200px 以下召回率断崖式下跌 */
    private static final int MIN_SIDE = 200;

    private final VisionSpotLibrary library;
    private final DemoIdGenerator idGenerator;

    @Autowired
    public MockVisionGateway(VisionSpotLibrary library, DemoIdGenerator idGenerator) {
        this.library = library;
        this.idGenerator = idGenerator;
    }

    public MockVisionGateway(VisionSpotLibrary library) {
        this(library, new DemoIdGenerator());
    }

    @Override
    public Recognition recognize(byte[] bytes, String filename, String mimeType) {
        String imageRef = idGenerator.next("IMG");
        if (bytes == null || bytes.length < MIN_BYTES) {
            return Recognition.unrecognized("这张照片没传完整，再拍一张试试", imageRef);
        }
        if (mimeType != null && !mimeType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            return Recognition.unrecognized("只能识别照片，别的文件我认不出来", imageRef);
        }
        Integer side = shortestSide(bytes);
        if (side != null && side < MIN_SIDE) {
            return Recognition.unrecognized("画面太小、看不清，靠近一点或者换个角度再拍一张", imageRef);
        }

        List<VisionSpotLibrary.Spot> spots = library.spots();
        if (spots.isEmpty()) {
            return Recognition.unrecognized("景区图谱还没加载，稍后再试", imageRef);
        }

        VisionSpotLibrary.Spot hit = matchByFilename(filename, spots);
        double confidence;
        if (hit != null) {
            confidence = 0.97;
        } else {
            int index = Math.floorMod(fingerprint(bytes), spots.size());
            hit = spots.get(index);
            // 0.78~0.92：演示里固定范围，避免出现「0.99 置信度还认错」这种一眼假的数据
            confidence = 0.78 + (Math.floorMod(fingerprint(bytes), 15)) / 100.0;
        }

        log.info("[VISION] recognize {} ({} bytes, side={}) -> {} confidence={}",
                imageRef, bytes.length, side, hit.getName(), confidence);
        return new Recognition(true, null, imageRef, confidence, hit.getId(), hit.getName(),
                hit.getArea(), List.copyOf(hit.getTags()), hit.getSummary(),
                List.copyOf(hit.getHighlights()), hit.getTip(), hit.getGuide());
    }

    /** 文件名里带景点名或线索词（「大佛」「梵宫」）就直接认 */
    private VisionSpotLibrary.Spot matchByFilename(String filename, List<VisionSpotLibrary.Spot> spots) {
        if (filename == null || filename.isBlank()) {
            return null;
        }
        String name = filename.toLowerCase(Locale.ROOT);
        for (VisionSpotLibrary.Spot spot : spots) {
            if (name.contains(spot.getName().toLowerCase(Locale.ROOT))) {
                return spot;
            }
            for (String keyword : spot.getKeywords()) {
                if (keyword != null && !keyword.isBlank() && name.contains(keyword.toLowerCase(Locale.ROOT))) {
                    return spot;
                }
            }
        }
        return null;
    }

    /** SHA-256 前 4 字节当指纹：同一张图稳定，换图就变 */
    private static int fingerprint(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return ((digest[0] & 0xFF) << 24) | ((digest[1] & 0xFF) << 16)
                    | ((digest[2] & 0xFF) << 8) | (digest[3] & 0xFF);
        } catch (Exception e) {
            return bytes.length;
        }
    }

    /** 解不出来返回 null（某些手机 HEIC 走不到这里，前端已转 JPEG）；解出来就取最短边 */
    private static Integer shortestSide(byte[] bytes) {
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            BufferedImage image = ImageIO.read(in);
            return image == null ? null : Math.min(image.getWidth(), image.getHeight());
        } catch (IOException e) {
            return null;
        }
    }
}