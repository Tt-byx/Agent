package com.scenic.ai.rag.eval;

import com.scenic.ai.exception.RedisShortCircuitException;
import com.scenic.ai.rag.retrieve.HybridRetriever;
import com.scenic.ai.rag.retrieve.RagRetriever;
import com.scenic.ai.rag.retrieve.RetrievalConfidence;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索质量评测（P4 建立，Wave 6 补全）。
 *
 * 评测口径：对每条问题，看**关键事实字符串是否出现在 top-K 召回切片中** ——
 * 这是可自动化、可复现的代理指标，与人工判断「资料够不够支撑回答」高度一致。
 *
 * Wave 6 修 B6：原先代码只算 Recall@K，**Hit@1 / MRR 是文档里手工算出来的**，
 * 导致指标无法自动回归（改了检索策略只能人肉核算）。现在三项指标全部在代码内计算：
 *   - Recall@K  —— 证据有没有被召回（宽松）
 *   - Hit@1     —— 排序质量（第一条就是答案）
 *   - MRR       —— 排序质量的平滑版本（答案排第 2 名仍有部分得分）
 * 同时新增**对抗样本检验**：语义相近但答案不同的问题对，用来验证语义缓存的
 * 相似度阈值是否安全（阈值太低会把「九龙灌浴多高」错命中成「阿育王柱多高」）。
 */
@Service
@Slf4j
public class RagEvalRunner {

    private static final String DATASET = "rag/eval-dataset.tsv";
    /** 负样本集：知识库外的问题，期望行为是「如实说查不到」而不是硬凑 */
    private static final String NEGATIVE_DATASET = "rag/eval-negative.tsv";
    private static final int K = 5;

    /**
     * Wave 6 · 对抗样本：语义高度相近、但**正确答案完全不同**的问题对。
     * 它们不是为了考检索，而是为了验证「语义缓存阈值」不会把两者混为一谈。
     */
    private static final List<String[]> ADVERSARIAL_PAIRS = List.of(
            new String[]{"九龙灌浴的总高是多少米", "阿育王柱通高多少米"},
            new String[]{"灵山大佛通高多少米", "灵山大佛用了多少吨铜"},
            new String[]{"五智门的高度是多少", "灵山大照壁有多长"},
            new String[]{"佛足坛的一只足印有多长", "菩提大道长约多少米"},
            new String[]{"灵山梵宫的建筑面积是多少", "灵山梵宫的造价是多少"},
            new String[]{"灵山胜境成人门票多少钱", "灵山胜境半价票多少钱"},
            new String[]{"江南第一钟重多少吨", "九龙灌浴的太子佛像重多少吨"},
            new String[]{"五明桥是用什么材质建造的", "五智门的六根柱子代表什么"});

    private final HybridRetriever hybridRetriever;
    private final EmbeddingModel embeddingModel;
    private final RetrievalConfidence confidence;

    public RagEvalRunner(HybridRetriever hybridRetriever, EmbeddingModel embeddingModel,
                         RetrievalConfidence confidence) {
        this.hybridRetriever = hybridRetriever;
        this.embeddingModel = embeddingModel;
        this.confidence = confidence;
    }

    public record Item(int no, String question, String expectedFact, String category) {}

    /** 单条问题的评测结果：三种模式各自的首命中位次（-1 表示 top-K 内未命中） */
    public record Detail(int no, String question, String expectedFact, String category,
                         Map<String, Integer> firstHitRank) {}

    /**
     * 单个分类的指标。
     *
     * <p>{@code count} 是该分类的题数 —— 必须一起返回：
     * route 只有 3 题，它的 0.667 和 fact 的 0.667（48 题）可信度完全不同。
     * 不给题数，看的人会拿小样本的数字当结论。
     */
    public record CategoryStat(String category,
                               int count,
                               double recallAtK,
                               double hitAt1,
                               double mrr) {}

    /**
     * @param k            配置里的 top-k（**不是**实际注入条数，对照用）
     * @param avgInjected  每种模式「平均实际注入了几条」—— 这是 2026-11-09 新增的口径。
     *                     配置写 top-k=5、预算只能装 3 条时，这里会显示 3.x，
     *                     一眼就能看出「检索到的」和「模型看到的」不是一个数。
     * @param byCategory   按分类统计的指标（**只对线上实际使用的模式计算**，见 modeKey）
     * @param modeKey      分类统计所依据的模式，避免「不知道这个分类表是哪个策略的」
     */
    public record Report(int total,
                         int k,
                         Map<String, Double> recallAtK,
                         Map<String, Double> hitAt1,
                         Map<String, Double> mrr,
                         Map<String, Double> avgInjected,
                         List<CategoryStat> byCategory,
                         String modeKey,
                         List<Detail> details) {}

    public List<Item> loadDataset() {
        return loadDataset(DATASET);
    }

    /**
     * 负样本集：每行「问题 \t 拒答 \t 分类」。
     *
     * <p>第二列固定写「拒答」，只用来占位 —— {@link Item#expectedFact()} 在这里没有意义，
     * 因为它不是「答案里该出现什么」；真正的判分看 {@link RetrievalConfidence} 的判定。
     */
    public List<Item> loadNegativeDataset() {
        return loadDataset(NEGATIVE_DATASET);
    }

    private List<Item> loadDataset(String path) {
        List<Item> items = new ArrayList<>();
        ClassPathResource resource = new ClassPathResource(path);
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {

            String line;
            int no = 0;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                String[] parts = trimmed.split("\t");
                if (parts.length < 2) {
                    continue;
                }
                // 2026-11-08：第三列（分类）此前被丢弃，导致「哪类问题检索弱」看不出来。
                // 缺列时归入「未分类」，不因为缺一个可选字段就把整道题丢掉。
                String category = parts.length >= 3 ? parts[2].strip() : "";
                if (category.isEmpty()) {
                    category = "未分类";
                }
                items.add(new Item(++no, parts[0].strip(), parts[1].strip(), category));
            }
        } catch (Exception e) {
            RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
            log.error("评测集加载失败（{}）: {}", path, e.getMessage());
        }
        return items;
    }

    public Report run() {
        List<Item> items = loadDataset();

        Map<String, HybridRetriever.Mode> modes = new LinkedHashMap<>();
        modes.put(HybridRetriever.VECTOR_KEY, HybridRetriever.Mode.VECTOR);
        modes.put(HybridRetriever.HYBRID_KEY, HybridRetriever.Mode.HYBRID);
        modes.put(HybridRetriever.HYBRID_RERANK_KEY, HybridRetriever.Mode.HYBRID_RERANK);

        // 每个模式收集全部问题的首命中位次（未命中记 0，便于直接算 MRR）
        Map<String, List<Integer>> ranksByMode = new LinkedHashMap<>();
        modes.keySet().forEach(key -> ranksByMode.put(key, new ArrayList<>()));

        // 2026-11-09（缺陷 1/2）：每种模式「实际注入提示词」的条数。
        // 配置写 top-k=5，预算只能装 3 条时，这里会显示 3.x —— 让口径差异无处可藏。
        Map<String, List<Integer>> injectedCounts = new LinkedHashMap<>();
        modes.keySet().forEach(key -> injectedCounts.put(key, new ArrayList<>()));

        List<Detail> details = new ArrayList<>();
        for (Item item : items) {
            Map<String, Integer> firstHitRank = new LinkedHashMap<>();
            for (Map.Entry<String, HybridRetriever.Mode> entry : modes.entrySet()) {
                int rank = -1;
                try {
                    // 2026-11-09（缺陷 2）：改用 buildPromptContext —— 只看**真正拼进提示词**
                    // 的块。原来调 retrieve() 拿 top-k 条自己数，而生产只注入预算内的前几条，
                    // 落在第 4、5 位的命中线上等于没命中，Recall@5 因此系统性高估。
                    HybridRetriever.PromptContext ctx =
                            hybridRetriever.buildPromptContext(item.question(), entry.getValue());
                    List<RagRetriever.RetrievedChunk> injected = ctx.injected();
                    for (int i = 0; i < injected.size(); i++) {
                        if (injected.get(i).text().contains(item.expectedFact())) {
                            rank = i + 1;
                            break;
                        }
                    }
                    injectedCounts.get(entry.getKey()).add(injected.size());
                } catch (Exception e) {
                    RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
                    log.warn("评测第 {} 条（{}）失败: {}", item.no(), entry.getKey(), e.getMessage());
                    injectedCounts.get(entry.getKey()).add(0);
                }
                firstHitRank.put(entry.getKey(), rank);
                ranksByMode.get(entry.getKey()).add(Math.max(rank, 0));
            }
            details.add(new Detail(item.no(), item.question(), item.expectedFact(),
                    item.category(), firstHitRank));
            log.info("评测 [{}/{}] {} -> {}", item.no(), items.size(), item.question(), firstHitRank);
        }

        Map<String, Double> recallAtK = new LinkedHashMap<>();
        Map<String, Double> hitAt1 = new LinkedHashMap<>();
        Map<String, Double> mrr = new LinkedHashMap<>();
        for (Map.Entry<String, List<Integer>> entry : ranksByMode.entrySet()) {
            List<Integer> ranks = entry.getValue();
            recallAtK.put(entry.getKey(), round(ratio(ranks, r -> r > 0)));
            hitAt1.put(entry.getKey(), round(ratio(ranks, r -> r == 1)));
            mrr.put(entry.getKey(), round(ranks.stream()
                    .mapToDouble(r -> r > 0 ? 1.0 / r : 0.0).average().orElse(0)));
        }

        // ── 分类统计 ──────────────────────────────────────────────
        // 只对线上实际使用的模式计算：三个模式 × 八个分类 = 24 组，读不出结论。
        // 真正有用的问题是「生产里哪类问题检索弱」，那只跟当前策略有关。
        String primaryKey = hybridRetriever.defaultModeKey();
        Map<String, List<Integer>> ranksByCategory = new LinkedHashMap<>();
        for (Detail d : details) {
            Integer r = d.firstHitRank().get(primaryKey);
            ranksByCategory
                    .computeIfAbsent(d.category(), c -> new ArrayList<>())
                    .add(Math.max(r == null ? -1 : r, 0));
        }

        List<CategoryStat> byCategory = ranksByCategory.entrySet().stream()
                .map(e -> {
                    List<Integer> ranks = e.getValue();
                    return new CategoryStat(
                            e.getKey(),
                            ranks.size(),
                            round(ratio(ranks, r -> r > 0)),
                            round(ratio(ranks, r -> r == 1)),
                            round(ranks.stream()
                                    .mapToDouble(r -> r > 0 ? 1.0 / r : 0.0)
                                    .average().orElse(0)));
                })
                // 题多的分类排前面：48 题的 fact 比 3 题的 route 更值得先看
                .sorted((a, b) -> Integer.compare(b.count(), a.count()))
                .toList();

        log.info("评测完成：{} 条问题 | Recall@{}={} | Hit@1={} | MRR={}",
                items.size(), K, recallAtK, hitAt1, mrr);
        for (CategoryStat c : byCategory) {
            log.info("  分类 {}（{}题）: Recall={} Hit@1={} MRR={}",
                    c.category(), c.count(), c.recallAtK(), c.hitAt1(), c.mrr());
        }
        // 实际注入条数：配置 top-k=5 但预算装不下时，这里会低于 5
        Map<String, Double> avgInjected = new LinkedHashMap<>();
        for (Map.Entry<String, List<Integer>> entry : injectedCounts.entrySet()) {
            avgInjected.put(entry.getKey(), round(entry.getValue().stream()
                    .mapToInt(Integer::intValue).average().orElse(0)));
        }
        log.info("评测完成：top-k 配置={} | 实际注入条数={}", K, avgInjected);
        return new Report(items.size(), K, recallAtK, hitAt1, mrr,
                avgInjected, byCategory, primaryKey, details);
    }

    /**
     * Wave 6 · 对抗样本检验。
     *
     * 对每一对「语义相近但答案不同」的问题，计算它们的向量余弦相似度：
     *   - 若相似度 ≥ 缓存阈值 → **会被误命中**，说明阈值过低，缓存会把 A 的答案给 B；
     *   - 若相似度 < 阈值     → 安全。
     *
     * 这个检查把「语义缓存的阈值该设多少」从拍脑袋变成了可验证的问题。
     */
    public Map<String, Object> adversarialReport(double cacheThreshold) {
        List<Map<String, Object>> pairs = new ArrayList<>();
        int risky = 0;
        double maxSimilarity = 0;

        for (String[] pair : ADVERSARIAL_PAIRS) {
            double similarity = 0;
            try {
                Embedding a = embeddingModel.embed(pair[0]).content();
                Embedding b = embeddingModel.embed(pair[1]).content();
                similarity = cosine(a.vector(), b.vector());
            } catch (Exception e) {
                RedisShortCircuitException.rethrowIf(e);   // 短路必须冒泡，不能被降级逻辑吞掉
                log.warn("对抗样本相似度计算失败: {}", e.getMessage());
            }
            boolean wouldMisHit = similarity >= cacheThreshold;
            if (wouldMisHit) {
                risky++;
            }
            maxSimilarity = Math.max(maxSimilarity, similarity);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("a", pair[0]);
            item.put("b", pair[1]);
            item.put("similarity", round(similarity));
            item.put("wouldMisHit", wouldMisHit);
            pairs.add(item);
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("cacheThreshold", cacheThreshold);
        report.put("pairs", ADVERSARIAL_PAIRS.size());
        report.put("riskyPairs", risky);
        report.put("maxSimilarity", round(maxSimilarity));
        report.put("conclusion", risky == 0
                ? "当前阈值安全：相似但答案不同的问题不会被误命中"
                : "存在误命中风险，建议提高 cache.semantic.min-score");
        report.put("details", pairs);
        log.info("[ADVERSARIAL] 对抗样本检验：{} 对，风险 {} 对，最大相似度 {}",
                ADVERSARIAL_PAIRS.size(), risky, round(maxSimilarity));
        return report;
    }

    // ───────────────────────── 拒答能力（2026-11-17） ─────────────────────────

    /**
     * 拒答能力评测：既量「该拒的拒了多少」，也量「不该拒的误杀了多少」。
     *
     * <p>为什么两个数必须一起看：只报拒答率，把阈值调到 0.9 就能刷到 100%，
     * 但知识库里一半的问题会被拒掉。误杀率才是那个「防止为了指标好看而弄坏系统」的约束。
     *
     * <p>误杀率的样本用现有 107 题正样本 —— 它们全部有答案，被拒就是误杀。
     * 代价是这个报表要跑 22 + 107 次检索（含 rerank），约两三分钟，所以单独一个入口，
     * 不并进 {@link #run()}。
     */
    public Map<String, Object> negativeReport() {
        List<Item> negatives = loadNegativeDataset();
        List<Map<String, Object>> details = new ArrayList<>();
        int rejected = 0;

        for (Item item : negatives) {
            HybridRetriever.PromptContext ctx = hybridRetriever.buildPromptContext(item.question());
            RetrievalConfidence.Verdict verdict = confidence.judge(ctx);
            if (verdict.lowConfidence()) {
                rejected++;
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("question", item.question());
            d.put("category", item.category());
            d.put("top1", round(verdict.top1()));
            d.put("gap", round(verdict.gap()));
            d.put("rejected", verdict.lowConfidence());
            details.add(d);
            log.info("[NEGATIVE] [{}/{}] {} -> {}", item.no(), negatives.size(),
                    item.question(), verdict.lowConfidence() ? "拒答" : "放行（漏判）");
        }

        // 误杀检查：正样本全部有答案，被判成低置信度就是误杀
        List<Item> positives = loadDataset();
        int falseReject = 0;
        List<String> falseRejectSamples = new ArrayList<>();
        for (Item item : positives) {
            HybridRetriever.PromptContext ctx = hybridRetriever.buildPromptContext(item.question());
            if (confidence.judge(ctx).lowConfidence()) {
                falseReject++;
                if (falseRejectSamples.size() < 5) {
                    falseRejectSamples.add(item.question());
                }
            }
        }

        double rejectRate = negatives.isEmpty() ? 0 : (double) rejected / negatives.size();
        double falseRejectRate = positives.isEmpty() ? 0 : (double) falseReject / positives.size();

        String conclusion;
        if (falseRejectRate > 0.05) {
            conclusion = "误杀率过高（>5%）：absolute-floor 太激进，把该答的问题也拒了，建议下调";
        } else if (rejectRate < 0.6) {
            conclusion = "拒答率偏低（<60%）：大量库外问题仍会把不相关片段交给模型";
        } else {
            conclusion = "健康：拒答率与误杀率都在合理区间";
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("negativeTotal", negatives.size());
        report.put("negativeRejected", rejected);
        report.put("rejectRate", round(rejectRate));
        report.put("positiveTotal", positives.size());
        report.put("falseReject", falseReject);
        report.put("falseRejectRate", round(falseRejectRate));
        report.put("falseRejectSamples", falseRejectSamples);
        report.put("conclusion", conclusion);
        report.put("details", details);

        log.info("[NEGATIVE] 拒答率 {}（{}/{}），误杀率 {}（{}/{}）",
                round(rejectRate), rejected, negatives.size(),
                round(falseRejectRate), falseReject, positives.size());
        return report;
    }

    // ───────────────────────── 工具方法 ─────────────────────────

    private double ratio(List<Integer> ranks, java.util.function.IntPredicate predicate) {
        if (ranks.isEmpty()) {
            return 0;
        }
        return (double) ranks.stream().filter(r -> predicate.test(r)).count() / ranks.size();
    }

    private double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0;
        }
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0 || normB == 0) {
            return 0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
