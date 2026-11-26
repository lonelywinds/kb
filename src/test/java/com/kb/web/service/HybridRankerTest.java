package com.kb.web.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HybridRanker 单测：RRF 融合重排。
 * 钉行为：2-gram+拉丁原词切词 / 关键词路把专名命中块抬进 topK / 同分按向量序稳定 / 候选少直通。
 */
class HybridRankerTest {

    private final HybridRanker ranker = new HybridRanker(60);

    private static SearchHit hit(String chunkId, String content, double score) {
        return SearchHit.of(chunkId, "f/1.docx", "第一节", content, score);
    }

    @Test
    @DisplayName("切词：拉丁/编号原词整进 + 中文 2-gram 滑窗")
    void grams_splitsLatinAndChineseBigrams() {
        Set<String> g = HybridRanker.grams("部署 流程 KB-123");

        assertThat(g).contains("kb-123");   // 拉丁原词（含连字符）
        assertThat(g).contains("部署");      // 中文 2-gram
        assertThat(g).contains("流程");
        assertThat(g).doesNotContain(" ");   // 空格被拆掉
    }

    @Test
    @DisplayName("关键词路生效：专名命中块（向量分最低）被 RRF 抬进 topK")
    void rerank_keywordHit_promotedIntoTopK() {
        String q = "KB-123 是什么";
        List<SearchHit> candidates = List.of(
                hit("c00001", "完全无关的正文内容啊", 0.85),
                hit("c00002", "另一个也不沾边的块", 0.80),
                hit("c00003", "KB-123 是部署编号", 0.60)); // 向量分最低但专名命中

        List<SearchHit> top = ranker.rerank(q, candidates, 2);

        assertThat(top).hasSize(2);
        assertThat(top).extracting(SearchHit::chunkId)
                .contains("c00003"); // 若纯按向量序它会被挤出 top2
    }

    @Test
    @DisplayName("同分稳定：查询与块全无交集 → 保持向量相似度序")
    void rerank_noKeywordSignal_keepsVectorOrder() {
        List<SearchHit> candidates = List.of(
                hit("c00001", "甲", 0.9),
                hit("c00002", "乙", 0.8),
                hit("c00003", "丙", 0.7));

        List<SearchHit> top = ranker.rerank("完全不相干的问题", candidates, 3);

        assertThat(top).extracting(SearchHit::chunkId)
                .containsExactly("c00001", "c00002", "c00003");
    }

    @Test
    @DisplayName("候选不超过 topK：直通排序（不融合）")
    void rerank_fewCandidates_sortedPassThrough() {
        List<SearchHit> candidates = List.of(hit("c00002", "乙", 0.8), hit("c00001", "甲", 0.9));

        List<SearchHit> top = ranker.rerank("q", candidates, 5);

        assertThat(top).extracting(SearchHit::chunkId)
                .containsExactly("c00001", "c00002");
    }
}
