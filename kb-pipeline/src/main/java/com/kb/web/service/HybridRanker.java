package com.kb.web.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 应用层混合重排：两级排序。
 *
 * 第一级 RRF（Reciprocal Rank Fusion）——纯向量检索对关键词/专名/编号类查询弱（dense
 * embedding 特性），召回 topK×倍数 候选后按两路排名融合：
 *
 *   融合分 = 1/(rrfK+向量排名) + 1/(rrfK+关键词排名)
 *
 * 关键词路：中文无分词器，用 2-gram 滑窗 + 拉丁原词（空格/标点分隔）做包含匹配，
 * 按 gram 命中数排名——零依赖、对专名/编号查询生效，效果不如真 BM25 但成本近零。
 *
 * 第二级 cross-encoder 精排（kb.search.rerank.enabled）——RRF 前N 候选送 bge-reranker-v2-m3
 * 逐对细读重排序，取 topK。D4 判据实测（2026-12-14，tools/rerank-compare-tei.json）：
 * guard 0.75→0.875 / hard MRR +22.7%，全层无回退。
 *
 * 只排序不过滤：曾评估 rerank 分阈值挡库外误报，实测库内命中分低至 0.038（"这文档讲什么"
 * 类模糊题）与库外误报 0.139 区间重叠，无干净分界——过滤交给上游向量阈值（similarity-threshold）。
 *
 * 降级契约：精排客户端返回空（开关关/超时/5xx/畸形响应）即保留 RRF 序——增益环故障不阻断检索。
 */
@Component
public class HybridRanker {

    private final int rrfK;
    private final RerankClient rerankClient;
    private final int rerankCandidates;

    public HybridRanker(@Value("${kb.search.rrf-k:60}") int rrfK,
                        RerankClient rerankClient,
                        @Value("${kb.search.rerank.candidates:20}") int rerankCandidates) {
        this.rrfK = rrfK;
        this.rerankClient = rerankClient;
        this.rerankCandidates = rerankCandidates;
    }

    /** 两级重排结果：hits=最终 topK；top1RerankScore=最终第一名的精排分（降级/直通为空，拒答门用）。 */
    public record Ranked(List<SearchHit> hits, Optional<Double> top1RerankScore) {
    }

    /** 两级重排（不带分数视图）：search 等只需命中序的调用方用。 */
    public List<SearchHit> rerank(String query, List<SearchHit> candidates, int topK) {
        return rerankScored(query, candidates, topK).hits();
    }

    /** 两级重排（带最终 top1 精排分）：ask 走这条，喂拒答门。 */
    public Ranked rerankScored(String query, List<SearchHit> candidates, int topK) {
        return rerankScoredMulti(query, Map.of(query, candidates), topK);
    }

    /**
     * 多查询两级重排（两阶段检索完整入口，2026-12-30）：每个查询组各自 fusedRank
     * （组内向量+关键词两路 RRF，用组内分数——组内同查询可比），组间按排名 RRF 融合
     * （1/(rrfK+组内排名) 加和）——排名融合天然免疫跨组分数体系不可比（原查询与改写
     * 查询的 vec 分不可混排，活体首版教训：混排把 first-pass 边缘 gold 挤出精排池）。
     * 同块跨组去重，vec 分取各组最大（同一块两查询下的最强信号）。
     * 精排始终用主查询（原问题）打分——门判与生成的口径不随改写变。
     *
     * @param mainQuery      主查询（原问题）：精排与最终序的打分基准
     * @param candidateGroups 查询→该查询召回的候选；LinkedHashMap 保组序（首组=原查询，同分时优先）
     */
    public Ranked rerankScoredMulti(String mainQuery, Map<String, List<SearchHit>> candidateGroups, int topK) {
        Map<String, SearchHit> byId = new LinkedHashMap<>();
        Map<String, Double> bestVec = new LinkedHashMap<>();
        List<List<SearchHit>> orders = new ArrayList<>();
        for (Map.Entry<String, List<SearchHit>> group : candidateGroups.entrySet()) {
            List<SearchHit> order = fusedRank(group.getKey(), group.getValue());
            orders.add(order);
            for (SearchHit h : order) {
                byId.putIfAbsent(h.chunkId(), h);
                bestVec.merge(h.chunkId(), h.score(), Math::max);
            }
        }
        if (byId.size() <= topK) { // 与单查询直通分支同语义：候选不过量不精排
            return new Ranked(byId.values().stream().sorted().toList(), Optional.empty());
        }
        Map<String, Double> fusedScore = new LinkedHashMap<>();
        for (List<SearchHit> order : orders) {
            for (int i = 0; i < order.size(); i++) { // 组内排名从 1 记（+1 与 fusedRank 口径一致）
                fusedScore.merge(order.get(i).chunkId(), 1.0 / (rrfK + i + 1), Double::sum);
            }
        }
        List<SearchHit> fused = fusedScore.entrySet().stream()
                .sorted(Comparator.comparingDouble(Map.Entry<String, Double>::getValue).reversed())
                .map(e -> withScore(byId.get(e.getKey()), bestVec.get(e.getKey())))
                .toList();
        List<SearchHit> shortlist = fused.stream().limit(rerankCandidates).toList();
        return crossEncoderRank(mainQuery, shortlist, topK);
    }

    /** 同块换 vec 分（去重时取跨组最大）：record 不可变，建新实例。 */
    private static SearchHit withScore(SearchHit h, double score) {
        return h.score() == score ? h : new SearchHit(h.chunkId(), h.fileId(), h.sectionPath(),
                h.content(), score);
    }

    /** 第一级：RRF 融合向量路与关键词路（融合分降序，同分按向量序稳定）。 */
    private List<SearchHit> fusedRank(String query, List<SearchHit> candidates) {
        Set<String> grams = grams(query);
        List<SearchHit> byKeyword = new ArrayList<>(candidates);
        byKeyword.sort(Comparator
                .comparingInt((SearchHit h) -> keywordHits(h, grams)).reversed());
        List<SearchHit> byVector = candidates.stream().sorted().toList();

        record Scored(SearchHit hit, double fused, int vectorRank) {
        }
        List<Scored> scored = new ArrayList<>();
        for (SearchHit h : candidates) {
            int vr = byVector.indexOf(h);
            int kr = byKeyword.indexOf(h);
            double fused = 1.0 / (rrfK + vr + 1) + 1.0 / (rrfK + kr + 1);
            scored.add(new Scored(h, fused, vr));
        }
        scored.sort(Comparator.comparingDouble(Scored::fused).reversed()
                .thenComparingInt(Scored::vectorRank)); // 同分稳定：向量序优先
        return scored.stream().map(Scored::hit).toList();
    }

    /** 第二级：cross-encoder 精排；降级（空分）回退 RRF 序。top1 精排分随结果带出。 */
    private Ranked crossEncoderRank(String query, List<SearchHit> shortlist, int topK) {
        Optional<List<Double>> scores = rerankClient.score(query, texts(shortlist));
        if (scores.isEmpty()) {
            return new Ranked(shortlist.stream().limit(topK).toList(), Optional.empty());
        }
        record Pair(SearchHit hit, double score, int rrfRank) {
        }
        List<Pair> pairs = new ArrayList<>();
        for (int i = 0; i < shortlist.size(); i++) {
            pairs.add(new Pair(shortlist.get(i), scores.get().get(i), i));
        }
        pairs.sort(Comparator.comparingDouble(Pair::score).reversed()
                .thenComparingInt(Pair::rrfRank)); // 同分稳定：RRF 序优先
        return new Ranked(pairs.stream().map(Pair::hit).limit(topK).toList(),
                pairs.isEmpty() ? Optional.empty() : Optional.of(pairs.get(0).score()));
    }

    private static List<String> texts(List<SearchHit> hits) {
        return hits.stream().map(h -> h.content() == null ? "" : h.content()).toList();
    }

    /** 查询切词：拉丁/数字原词（≥2 字符）+ 中文 2-gram 滑窗，去重保序。 */
    static Set<String> grams(String query) {
        Set<String> out = new LinkedHashSet<>();
        for (String token : query.split("[\\s，。；：、！？,.:;!?()（）\\[\\]]+")) {
            if (token.isEmpty()) {
                continue;
            }
            if (token.matches("[A-Za-z0-9_\\-]+")) { // 编号/专名原词整进
                out.add(token.toLowerCase());
            }
            for (int i = 0; i < token.length() - 1; i++) { // 2-gram 滑窗
                out.add(token.substring(i, i + 2).toLowerCase());
            }
        }
        return out;
    }

    /** 块文本关键词命中数（小写包含匹配）。 */
    private static int keywordHits(SearchHit h, Set<String> grams) {
        if (grams.isEmpty() || h.content() == null) {
            return 0;
        }
        String content = h.content().toLowerCase();
        int n = 0;
        for (String g : grams) {
            if (content.contains(g)) {
                n++;
            }
        }
        return n;
    }
}
