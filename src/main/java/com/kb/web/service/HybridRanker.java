package com.kb.web.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 应用层混合重排（P1）：纯向量检索对关键词/专名/编号类查询弱（dense embedding 特性），
 * 召回 topK×倍数 候选后按 RRF（Reciprocal Rank Fusion）融合两路排名取 topK：
 *
 *   融合分 = 1/(rrfK+向量排名) + 1/(rrfK+关键词排名)
 *
 * 关键词路：中文无分词器，用 2-gram 滑窗 + 拉丁原词（空格/标点分隔）做包含匹配，
 * 按 gram 命中数排名——零依赖、对专名/编号查询生效，效果不如真 BM25 但成本近零。
 */
@Component
public class HybridRanker {

    private final int rrfK;

    public HybridRanker(@Value("${kb.search.rrf-k:60}") int rrfK) {
        this.rrfK = rrfK;
    }

    /** 融合重排：返回前 topK（融合分降序，同分按向量序稳定）。 */
    public List<SearchHit> rerank(String query, List<SearchHit> candidates, int topK) {
        if (candidates.size() <= topK) {
            return candidates.stream().sorted().toList();
        }
        Set<String> grams = grams(query);
        // 关键词路排名：命中数降序（命中 0 gram 排最后，序号按原序稳定）
        List<SearchHit> byKeyword = new ArrayList<>(candidates);
        byKeyword.sort(Comparator
                .comparingInt((SearchHit h) -> keywordHits(h, grams)).reversed());
        // 向量路排名：候选已按相似度降序（Milvus 返回序）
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
        return scored.stream().map(Scored::hit).limit(topK).toList();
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
