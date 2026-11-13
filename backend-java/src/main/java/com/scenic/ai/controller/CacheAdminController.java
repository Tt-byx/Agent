package com.scenic.ai.controller;

import com.scenic.ai.dto.Result;
import com.scenic.ai.gateway.cache.AnswerCacheFacade;
import com.scenic.ai.gateway.cache.CacheNormalizer;
import com.scenic.ai.gateway.cache.EntityExtractor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 缓存排查接口（2026-11-10 · 方案 §7.3）。
 *
 * <p><b>为什么需要它</b>：缓存出问题时，日志只能告诉你「命中了」或「没命中」，
 * 但排查的人想知道的是中间过程：
 *
 * <ul>
 *   <li>「为什么这个问题明明问过，却没命中？」→ 看实体校验是不是拒了、归一化成了什么</li>
 *   <li>「为什么命中了这条，答案明显不对？」→ 看它命中的是哪条 cachedQuery、相似度多少</li>
 * </ul>
 *
 * <p>这两类问题靠翻日志要很久，靠这个接口一次就能看清。
 *
 * <p><b>只读</b>：不写缓存、不改版本、不触发 LLM。可以放心在生产上按单个 query 调。
 *
 * <p>路径挂在 {@code /api/admin-ai/**} 下 —— 该前缀在 SecurityConfig 里已经要求 ADMIN 角色。
 */
@RestController
@RequestMapping("/api/admin-ai/cache")
@Slf4j
public class CacheAdminController {

    @Autowired
    private AnswerCacheFacade answerCache;

    @Autowired
    private CacheNormalizer normalizer;

    @Autowired
    private EntityExtractor extractor;

    /**
     * @param query       要排查的问题
     * @param firstTurn   假设它是不是首轮（默认 true —— 缓存只服务首轮问题）
     * @param preferenceCount 假设本轮注入了多少条长期偏好（默认 0）
     */
    @PostMapping("/verify")
    public Result<?> verify(@RequestParam String query,
                            @RequestParam(defaultValue = "true") boolean firstTurn,
                            @RequestParam(defaultValue = "0") int preferenceCount) {

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("query", query);
        report.put("normalized", normalizer.normalize(query));
        report.put("mode", answerCache.mode().name());
        report.put("indexVersion", answerCache.currentIndexVersion());
        report.put("firstTurn", firstTurn);
        report.put("preferenceCount", preferenceCount);

        // 四类实体：如果这里抽不出景点，说明词典漏词，实体校验会「空 == 空」直接放行
        report.put("entities", extractor.extractAll(query));

        AnswerCacheFacade.CacheContext ctx = new AnswerCacheFacade.CacheContext(
                query, "admin-probe", firstTurn, preferenceCount);

        Optional<AnswerCacheFacade.Hit> hit = answerCache.inspect(ctx);
        if (hit.isPresent()) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("layer", hit.get().layer());
            detail.put("score", hit.get().score());
            detail.put("cachedQuery", hit.get().cachedQuery());
            detail.put("ageHours", Math.round(hit.get().ageMillis() / 360_000.0) / 10.0);
            detail.put("answerPreview", abbreviate(hit.get().answer()));
            report.put("hit", detail);
            report.put("final", "hit");
        } else {
            report.put("hit", null);
            report.put("final", "miss");
            report.put("hint", missHint(firstTurn, preferenceCount));
        }

        log.info("[CACHE][ADMIN] 排查 query={} → {}", abbreviate(query), report.get("final"));
        return Result.success(report);
    }

    /** 给出「为什么没命中」的最可能原因，省掉一轮猜测 */
    private static String missHint(boolean firstTurn, int preferenceCount) {
        if (!firstTurn) {
            return "非首轮：缓存只服务会话首轮问题（条件 A）。追问的含义依赖上文，不能跨会话复用。";
        }
        if (preferenceCount > 0) {
            return "本轮注入了长期偏好（条件 B）：答案已经因人而异，不能共享。";
        }
        return "条件满足但 L1/L2 都没命中：可能是没缓存过、已过 TTL、"
                + "知识库版本已 bump，或候选被实体校验拒绝（看日志里的 reason）。";
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 120 ? text.substring(0, 120) + "..." : text;
    }
}
