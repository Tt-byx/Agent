package com.scenic.ai.demo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 演示用的「待确认单」存储。
 *
 * <p>它的存在是为了把「Agent 想下单」和「游客已经确认」分开：
 * 工具第一次只生成一张 {@code PREVIEW} 状态的预览单，卡片上渲染「确认预订」按钮；
 * 只有游客确认之后，Agent 才会拿 previewId 去调用 confirm。
 *
 * <p>这不是为了演示而演示 —— 真实系统里这叫「预授权/锁座」，
 * 没有它就会出现「模型理解错人数，直接扣款出票」的事故。
 *
 * <p><b>状态机：</b>{@code PREVIEW → CONFIRMED}（确认出票/落单）、
 * {@code PREVIEW → CANCELLED}（游客点了取消）。已确认的不能取消，已取消的不能再确认。
 *
 * <p><b>2026-12-10 · 为什么需要 {@link #migrateOwner}：</b>
 * 归属键在登录前后会变（游客 {@code guest-xxx} → 登录后 {@code user:{id}}），
 * 而 {@link #require} 会做归属校验。游客态点「确认预订」→ 弹登录 → 登录成功，
 * 若不做迁移，那张刚生成的预览单就「凭空失效」了 —— 演示里最刺眼的失败。
 * 迁移只搬 {@code PREVIEW} 且未过期的单子：已确认/已取消的归属已经确定，
 * 再过期的搬过去也用不了，搬了只是脏数据。
 *
 * <p>内存态：重启即清空；单机演示足够，多实例部署需换成 Redis/DB。
 */
@Service
@Slf4j
public class DemoPreviewService {

    public record Preview(String previewId, String type, String customerKey, String status,
                          String summary, Map<String, String> payload,
                          String createdAt, String expiresAt, String orderRef) {}

    public static final String STATUS_PREVIEW = "PREVIEW";
    public static final String STATUS_CONFIRMED = "CONFIRMED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    /** 单据类型：门票预览单 */
    public static final String TYPE_TICKET = "ticket";
    /** 单据类型：餐厅预约预览单 */
    public static final String TYPE_DINING = "dining";
    /** 单据类型：二消合单预览单（观光车/讲解器/素斋等合成一单，方案 §6.3 S-01） */
    public static final String TYPE_SECONDARY = "secondary";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int TTL_MINUTES = 15;

    private final ConcurrentHashMap<String, Preview> previews = new ConcurrentHashMap<>();

    /** 预览单号与订单/支付单共用全局序号（方案 §8.3 #2） */
    private final DemoIdGenerator idGenerator;

    /** 生产构造器：单号取自全演示环境共享的生成器 */
    @Autowired
    public DemoPreviewService(DemoIdGenerator idGenerator) {
        this.idGenerator = idGenerator;
    }

    /** 单测便捷构造器：不起 Spring 容器时自带一个生成器 */
    public DemoPreviewService() {
        this(new DemoIdGenerator());
    }

    public Preview create(String type, String customerKey, String summary, Map<String, String> payload) {
        String previewId = idGenerator.next("PV");
        LocalDateTime now = LocalDateTime.now();
        Preview preview = new Preview(previewId, type, customerKey, STATUS_PREVIEW, summary,
                new LinkedHashMap<>(payload), now.format(TS),
                now.plusMinutes(TTL_MINUTES).format(TS), null);
        previews.put(previewId, preview);
        log.info("[DEMO-PREVIEW] create {} type={} customer={}", previewId, type, customerKey);
        return preview;
    }

    /**
     * 严格取单：存在 + 类型匹配 + 归属匹配 + 未过期，任一不满足即抛异常。
     *
     * <p>写工具（confirm 类）用它 —— 工具会把异常文本回灌给模型，模型据此改口。
     */
    public Preview require(String previewId, String customerKey, String expectedType) {
        Preview preview = previews.get(previewId);
        if (preview == null) {
            throw new IllegalArgumentException("预览单不存在或已过期：" + previewId);
        }
        if (!preview.type().equals(expectedType)) {
            throw new IllegalStateException("预览单类型不匹配：期望 " + expectedType + "，实际 " + preview.type());
        }
        if (preview.customerKey() == null || !preview.customerKey().equals(customerKey)) {
            throw new IllegalStateException("无权操作该预览单（归属不匹配）");
        }
        if (isExpired(preview)) {
            throw new IllegalStateException("预览单已过期，请重新生成");
        }
        return preview;
    }

    /**
     * 宽松取单：只校验「存在 + 归属」，不看状态、不看是否过期。
     *
     * <p>为什么需要它：REST 确认接口要比 {@link #require} 多办两件事 ——
     * ① 已确认的单子要幂等返回已有订单（那张单的过期时间早就过了）；
     * ② 过期/已取消要给出**各自不同的**游客话术，而不是笼统一句「已过期」。
     * 这些判断需要拿到单子本身，所以校验逻辑留在调用方。
     *
     * <p>归属不匹配抛 {@link IllegalStateException}（与 {@code require} 一致），
     * 但调用方应把它对游客说成「找不到」—— 不泄漏「这个订单存在但不是你的」。
     *
     * @return 不存在返回 {@code null}
     */
    public Preview get(String previewId, String customerKey) {
        Preview preview = previews.get(previewId);
        if (preview == null) {
            return null;
        }
        if (preview.customerKey() == null || !preview.customerKey().equals(customerKey)) {
            throw new IllegalStateException("无权操作该预览单（归属不匹配）");
        }
        return preview;
    }

    /**
     * 找该游客最近一张仍处于 PREVIEW 状态的单子。
     *
     * <p>用途：游客用「确认」二字口头确认时，模型手里不一定有预览号。
     * 让 confirm 工具在 previewId 为空时回退到最近一张，既避免模型编造编号，
     * 也避免「游客说了确认，模型却因为没有 ID 而无法出票」的演示事故。
     * 只取 PREVIEW 状态，已确认/已取消的不会被再次命中。
     */
    public Preview findLatest(String customerKey, String type) {
        return previews.values().stream()
                .filter(p -> type.equals(p.type()))
                .filter(p -> customerKey.equals(p.customerKey()))
                // 已取消的不再参与「最近一张」；已确认的要保留，用于 confirm 重试的幂等返回
                .filter(p -> !STATUS_CANCELLED.equals(p.status()))
                .filter(p -> !isExpired(p))
                // 2026-12-09 修复：createdAt 只精确到秒，同一秒内连开两张预览单时
                // 排序是并列的，max() 会返回先遇到的那张（可能是已经出过票的旧单），
                // 于是「第二次确认」拿到的是旧预览号，回一句「已经出过票了」。
                // 预览号是 PV{日期}-{递增序号}，同前缀下字符串比较等价于序号比较，用它做二级排序。
                .max(java.util.Comparator.comparing(Preview::createdAt)
                        .thenComparing(Preview::previewId))
                .orElse(null);
    }

    public Preview markConfirmed(String previewId, String orderRef) {
        return update(previewId, STATUS_CONFIRMED, orderRef);
    }

    /**
     * 取消预览单（REST「取消」按钮）。
     *
     * <p>只允许取消 {@code PREVIEW}：已确认的单子对应真实订单，要走「取消订单」那条链路
     * （它要先关支付窗口再退票）；已取消的直接返回，保证前端连点是幂等的。
     */
    public synchronized Preview cancel(String previewId, String customerKey) {
        Preview preview = get(previewId, customerKey);
        if (preview == null) {
            throw new IllegalArgumentException("预览单不存在或已过期：" + previewId);
        }
        if (STATUS_CANCELLED.equals(preview.status())) {
            // 幂等：游客连点两次「取消」，第二次直接返回同一张已取消单
            return preview;
        }
        if (!STATUS_PREVIEW.equals(preview.status())) {
            throw new IllegalStateException(
                    "预览单已经出票/落单，不能在这里取消：" + preview.status());
        }
        log.info("[DEMO-PREVIEW] cancel {} customer={}", previewId, customerKey);
        return update(previewId, STATUS_CANCELLED, preview.orderRef());
    }

    /**
     * 把某个归属键名下的待确认单迁移到另一个归属键（游客登录后的归属迁移，方案 §2.5）。
     *
     * <p>典型场景：游客态生成预览卡 → 点「确认预订」→ 弹登录 → 登录成功。
     * 登录后 memoryKey 从 {@code guest-xxx} 变成 {@code user:{id}}，
     * 不迁移的话 {@link #require} 会以「归属不匹配」拒绝，游客得重新点一遍 ——
     * 而这正是演示脚本第 2 步「不用再点一次」要避免的。
     *
     * <p>只迁 {@code PREVIEW} 且未过期的：已确认/已取消的归属已经是既成事实
     * （订单/预约本身记着当时的 customerKey），过期的迁过去也用不了。
     *
     * @return 实际迁移的条数
     */
    public synchronized int migrateOwner(String fromKey, String toKey) {
        if (fromKey == null || fromKey.isBlank() || toKey == null || toKey.isBlank()
                || fromKey.equals(toKey)) {
            return 0;
        }
        int moved = 0;
        for (Preview preview : previews.values()) {
            if (!STATUS_PREVIEW.equals(preview.status())) {
                continue;
            }
            if (!fromKey.equals(preview.customerKey())) {
                continue;
            }
            if (isExpired(preview)) {
                continue;
            }
            // record 不可变，迁移 = 生成一张新单覆盖旧的；previewId 保持不变，前端手里的按钮不用换
            Preview migrated = new Preview(preview.previewId(), preview.type(), toKey,
                    preview.status(), preview.summary(), preview.payload(),
                    preview.createdAt(), preview.expiresAt(), preview.orderRef());
            previews.put(preview.previewId(), migrated);
            moved++;
        }
        if (moved > 0) {
            log.info("[DEMO-PREVIEW] 归属迁移 {} → {}，{} 张待确认单", fromKey, toKey, moved);
        }
        return moved;
    }

    /** 是否已过期（对外暴露：REST 层要给「过期」一句专门的游客话术） */
    public boolean isExpired(Preview preview) {
        return LocalDateTime.parse(preview.expiresAt(), TS).isBefore(LocalDateTime.now());
    }

    private synchronized Preview update(String previewId, String status, String orderRef) {
        Preview old = previews.get(previewId);
        if (old == null) {
            return null;
        }
        Preview updated = new Preview(old.previewId(), old.type(), old.customerKey(), status,
                old.summary(), old.payload(), old.createdAt(), old.expiresAt(), orderRef);
        previews.put(previewId, updated);
        return updated;
    }
}