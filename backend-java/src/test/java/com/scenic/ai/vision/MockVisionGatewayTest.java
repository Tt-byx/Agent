package com.scenic.ai.vision;

import com.scenic.ai.demo.DemoIdGenerator;
import com.scenic.ai.integration.VisionGateway;
import com.scenic.ai.integration.mock.MockVisionGateway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 拍照识景的演示实现（方案 §6.3 S-04）。
 *
 * <p>这里断言的不是「识别得准」——演示实现本来就不是真识别。断言的是三条**行为契约**，
 * 它们决定了这个功能接真实模型时会不会翻车：
 * <ol>
 *   <li>认不出来必须如实说认不出来（不能硬凑一个景点，游客会顺着错名继续问）；</li>
 *   <li>同一张图结果稳定（演示可重复，也说明指纹不是随机数）；</li>
 *   <li>图片来源太差（太小 / 糊）时拒绝，而不是给一个低置信度的瞎猜。</li>
 * </ol>
 */
class MockVisionGatewayTest {

    private static VisionSpotLibrary library() {
        VisionSpotLibrary library = new VisionSpotLibrary();
        library.setSpots(List.of(
                spot("lshand", "灵山大佛", "大佛广场", List.of("大佛", "佛像")),
                spot("lsgong", "灵山梵宫", "梵宫广场", List.of("梵宫", "穹顶")),
                spot("jiulong", "九龙灌浴", "九龙广场", List.of("九龙", "喷泉"))));
        return library;
    }

    private static VisionSpotLibrary.Spot spot(String id, String name, String area,
                                               List<String> keywords) {
        VisionSpotLibrary.Spot s = new VisionSpotLibrary.Spot();
        s.setId(id);
        s.setName(name);
        s.setArea(area);
        s.setKeywords(keywords);
        s.setTags(List.of("地标"));
        s.setSummary("summary-" + id);
        s.setHighlights(List.of("看点一", "看点二"));
        s.setTip("tip-" + id);
        s.setGuide("guide-" + id);
        return s;
    }

    private static MockVisionGateway gateway() {
        return new MockVisionGateway(library(), new DemoIdGenerator());
    }

    /**
     * 造一张够大、够杂的 PNG。
     *
     * <p>为什么要**逐像素**随机而不是「一条一条色块」：色块图 PNG 压缩率极高，
     * 190×190 的色块图只有几 KB，会先被「字节数太小」那道门拦下 ——
     * 于是测不到「最短边不足」这条规则。逐像素噪声的压缩率接近 1，才能稳定越过 8KB 门槛。
     */
    private static byte[] image(int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(42);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                img.setRGB(x, y, random.nextInt(0xFFFFFF));
            }
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("文件名带景点名 → 直接认出来，并把讲解/看点一起返回")
    void filenameHintWins() {
        VisionGateway.Recognition r = gateway().recognize(
                image(640, 480), "IMG_灵山大佛.jpg", "image/jpeg");

        assertTrue(r.recognized());
        assertEquals("灵山大佛", r.name());
        assertEquals("lshand", r.spotId());
        assertTrue(r.confidence() > 0.9, "文件名强线索时置信度应更高");
        assertNotNull(r.guide());
        assertFalse(r.highlights().isEmpty());
        assertTrue(r.imageRef().startsWith("IMG"), "图片要有一个存档编号，便于追溯");
    }

    @Test
    @DisplayName("★ 同一张图识别结果稳定（演示可重复；不是随机数）")
    void sameImageSameResult() {
        MockVisionGateway gateway = gateway();
        byte[] bytes = image(640, 480);
        VisionGateway.Recognition first = gateway.recognize(bytes, "IMG_0001.jpg", "image/jpeg");
        VisionGateway.Recognition second = gateway.recognize(bytes, "IMG_0001.jpg", "image/jpeg");
        assertEquals(first.name(), second.name());
        // 图片编号每次都会变（那是流水号），识别结论必须一致
        assertTrue(first.imageRef().startsWith("IMG"));
    }

    @Test
    @DisplayName("★ 认不出来要如实说：图太小时拒绝，而不是瞎猜一个景点")
    void tooSmallImageIsRejected() {
        // 190×190 的噪声图：字节数够（>8KB，说明不是上传中断），但最短边不足 200px —— 正是「拍糊了/拍太远」
        VisionGateway.Recognition r = gateway().recognize(
                image(190, 190), "IMG_0002.jpg", "image/jpeg");
        assertFalse(r.recognized());
        assertNull(r.name());
        assertTrue(r.reason().contains("太小") || r.reason().contains("看不清"), "实际：" + r.reason());
    }

    @Test
    @DisplayName("没传完整（字节过小）也拒绝：对应「上传中断」这种真实故障")
    void truncatedUploadIsRejected() {
        VisionGateway.Recognition r = gateway().recognize(new byte[512], "x.jpg", "image/jpeg");
        assertFalse(r.recognized());
        assertTrue(r.reason().contains("再拍一张"), "实际：" + r.reason());
    }

    @Test
    @DisplayName("非图片文件拒绝（游客可能误传了 PDF）")
    void nonImageIsRejected() {
        VisionGateway.Recognition r = gateway().recognize(image(640, 480), "a.pdf",
                "application/pdf");
        assertFalse(r.recognized());
        assertTrue(r.reason().contains("只能识别照片"), "实际：" + r.reason());
    }

    @Test
    @DisplayName("图谱为空时优雅降级（yml 没加载进容器时不会 500）")
    void emptyLibraryDegrades() {
        VisionSpotLibrary empty = new VisionSpotLibrary();
        empty.setSpots(List.of());
        VisionGateway.Recognition r = new MockVisionGateway(empty, new DemoIdGenerator())
                .recognize(image(640, 480), "IMG_0003.jpg", "image/jpeg");
        assertFalse(r.recognized());
        assertTrue(r.reason().contains("图谱"));
    }
}