package com.scenic.ai.controller;

import com.scenic.ai.dto.Result;
import com.scenic.ai.exception.ApiException;
import com.scenic.ai.memory.LongTermMemory;
import com.scenic.ai.security.IdentityResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「导游记住的偏好」读接口（方案 §4.4）。
 *
 * <p><b>为什么这个能力必须可见：</b>跨会话记忆是这套系统最有说服力的能力，
 * 但改造前「我的」页点「导游记住的偏好」只会弹登录，登录成功后**什么也不显示** ——
 * 不可见 = 不存在。演示时最有价值的那句话（「它还记得我带孩子来」）根本说不出口。
 *
 * <p><b>身份怎么定：</b>一律走 {@link IdentityResolver} ——
 * 登录用户按 JWT 里的 userId，游客按服务端签发的 {@code visitorToken}。
 * 客户端**不能**通过参数声明「我是谁」，那等于让别人随便读他人偏好。
 *
 * <p><b>无身份返回空列表而不是 401：</b>这是「我的」页的一个区块，
 * 401 会让整页变成错误态；而且「你还没有偏好」在语义上也是真的。
 * 真正的越权在删除接口上收口 —— 没有可信身份时拒绝删除。
 */
@RestController
@RequestMapping("/api/memory")
@Slf4j
public class MemoryController {

    private final LongTermMemory longTermMemory;
    private final IdentityResolver identityResolver;

    public MemoryController(LongTermMemory longTermMemory, IdentityResolver identityResolver) {
        this.longTermMemory = longTermMemory;
        this.identityResolver = identityResolver;
    }

    /**
     * 列出当前身份记住的偏好（最新在前）。
     *
     * @param visitorToken 游客凭证；登录用户可不传（身份来自 JWT）
     */
    @GetMapping("/preferences")
    public Result<Map<String, Object>> preferences(
            @RequestParam(value = "visitorToken", required = false) String visitorToken) {

        String memoryKey = identityResolver.memoryKey(visitorToken);
        List<LongTermMemory.PreferenceItem> preferences = longTermMemory.listAll(memoryKey);

        Map<String, Object> data = new LinkedHashMap<>();
        // identity 显式回传：排查「为什么偏好是空的」时，第一个要看的就是归属键对不对
        data.put("identity", memoryKey);
        data.put("count", preferences.size());
        data.put("preferences", preferences);
        log.info("[MEMORY] 偏好列表查询 identity={} -> {} 条", memoryKey, preferences.size());
        return Result.success(data);
    }

    /**
     * 删除自己的一条偏好。
     *
     * <p>没身份时直接拒绝：允许「无身份删除」等于给了一个不需要凭证的删除入口。
     * 删除失败（id 不属于这个人 / 已不存在）按 404 处理，但对游客只说「这条偏好不在了」——
     * 不区分「不存在」与「不是你的」，否则这个接口就成了探测别人记忆 id 的工具。
     */
    @DeleteMapping("/preferences/{id}")
    public Result<Map<String, Object>> delete(
            @PathVariable("id") String id,
            @RequestParam(value = "visitorToken", required = false) String visitorToken) {

        String memoryKey = identityResolver.memoryKey(visitorToken);
        if (memoryKey == null || memoryKey.isBlank()) {
            throw ApiException.badRequest("还没认出你是谁，请先登录，或者用游客身份访问。");
        }
        if (!longTermMemory.delete(memoryKey, id)) {
            throw ApiException.notFound("这条偏好不在了，可能已经删掉了。");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("deleted", true);
        log.info("[MEMORY] 偏好已删除 identity={} id={}", memoryKey, id);
        return Result.success(data);
    }
}