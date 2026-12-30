package com.kb.web.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * HybridRanker 单测：两级重排（RRF 融合 → cross-encoder 精排）。
 * 钉行为：2-gram+拉丁原词切词 / 关键词路把专名命中块抬进 topK / 同分按向量序稳定 /
 * 候选少直通 / 精排按 rerank 分重排、降级回退 RRF 序、只送前 N 候选。
 */
class HybridRankerTest {

    /** enabled=false 的真实客户端：score 恒空 = 降级路径（现役 RRF 用例全走这条）。 */
    private static RerankClient disabledClient() {
        return new RerankClient(false, "http://127.0.0.1:1", Duration.ofMillis(100));
    }

    private final HybridRanker ranker = new HybridRanker(60, disabledClient(), 20);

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

    @Test
    @DisplayName("精排生效：rerank 分把 RRF 尾部块抬进 topK")
    void rerank_crossEncoder_reordersByRerankScore() {
        RerankClient client = mock(RerankClient.class);
        // RRF 序: c00001,c00002,c00003（关键词无信号，纯向量序）；rerank 认为第三块最相关
        when(client.score(anyString(), anyList()))
                .thenReturn(Optional.of(List.of(0.10, 0.50, 0.99)));
        HybridRanker r = new HybridRanker(60, client, 20);
        List<SearchHit> candidates = List.of(
                hit("c00001", "甲", 0.9), hit("c00002", "乙", 0.8), hit("c00003", "丙", 0.7));

        List<SearchHit> top = r.rerank("q", candidates, 2);

        assertThat(top).extracting(SearchHit::chunkId)
                .containsExactly("c00003", "c00002"); // rerank 分 0.99/0.50 进 top2，0.10 出局
    }

    @Test
    @DisplayName("精排降级：客户端返回空 → 保留 RRF 序")
    void rerank_crossEncoderDegraded_keepsRrfOrder() {
        RerankClient client = mock(RerankClient.class);
        when(client.score(anyString(), anyList())).thenReturn(Optional.empty());
        HybridRanker r = new HybridRanker(60, client, 20);
        List<SearchHit> candidates = List.of(
                hit("c00001", "甲", 0.9), hit("c00002", "乙", 0.8), hit("c00003", "丙", 0.7));

        List<SearchHit> top = r.rerank("q", candidates, 2);

        assertThat(top).extracting(SearchHit::chunkId)
                .containsExactly("c00001", "c00002"); // RRF（向量）序原样
    }

    @Test
    @DisplayName("候选截断：只送 RRF 前 rerankCandidates 条去精排")
    void rerank_shortlist_onlyFirstNCandidates() {
        RerankClient client = mock(RerankClient.class);
        when(client.score(anyString(), anyList())).thenReturn(Optional.empty());
        HybridRanker r = new HybridRanker(60, client, 2);
        List<SearchHit> candidates = List.of(
                hit("c00001", "甲", 0.9), hit("c00002", "乙", 0.8), hit("c00003", "丙", 0.7));

        r.rerank("q", candidates, 1);

        verify(client).score(anyString(), org.mockito.ArgumentMatchers.argThat(
                texts -> texts.size() == 2)); // 第三块没进精排名单
    }

    @Test
    @DisplayName("rerankScored 精排生效：top1RerankScore=最终第一名的精排分")
    void rerankScored_exposesTop1RerankScore() {
        RerankClient client = mock(RerankClient.class);
        when(client.score(anyString(), anyList()))
                .thenReturn(Optional.of(List.of(0.10, 0.50, 0.99)));
        HybridRanker r = new HybridRanker(60, client, 20);
        List<SearchHit> candidates = List.of(
                hit("c00001", "甲", 0.9), hit("c00002", "乙", 0.8), hit("c00003", "丙", 0.7));

        HybridRanker.Ranked ranked = r.rerankScored("q", candidates, 2);

        assertThat(ranked.hits()).extracting(SearchHit::chunkId)
                .containsExactly("c00003", "c00002");
        assertThat(ranked.top1RerankScore()).contains(0.99); // 最终 top1（c00003）的精排分
    }

    @Test
    @DisplayName("rerankScored 降级：top1RerankScore 为空（拒答门据此走单门回退）")
    void rerankScored_degraded_emptyScore() {
        RerankClient client = mock(RerankClient.class);
        when(client.score(anyString(), anyList())).thenReturn(Optional.empty());
        HybridRanker r = new HybridRanker(60, client, 20);
        List<SearchHit> candidates = List.of(
                hit("c00001", "甲", 0.9), hit("c00002", "乙", 0.8), hit("c00003", "丙", 0.7));

        HybridRanker.Ranked ranked = r.rerankScored("q", candidates, 2);

        assertThat(ranked.hits()).extracting(SearchHit::chunkId)
                .containsExactly("c00001", "c00002"); // RRF 序原样
        assertThat(ranked.top1RerankScore()).isEmpty();
    }

    @Test
    @DisplayName("rerankScored 候选直通（≤topK 不精排）：top1RerankScore 为空")
    void rerankScored_fewCandidates_emptyScore() {
        HybridRanker.Ranked ranked = ranker.rerankScored("q",
                List.of(hit("c00002", "乙", 0.8), hit("c00001", "甲", 0.9)), 5);

        assertThat(ranked.hits()).extracting(SearchHit::chunkId)
                .containsExactly("c00001", "c00002");
        assertThat(ranked.top1RerankScore()).isEmpty();
    }

    @Test
    @DisplayName("多查询组间 RRF：同块跨组融合分两路加和居首，去重后 vec 分取跨组最大")
    void rerankScoredMulti_dedupsAndFusesByRank() {
        String q1 = "怎么部署 服务";
        java.util.LinkedHashMap<String, List<SearchHit>> groups = new java.util.LinkedHashMap<>();
        groups.put(q1, List.of(hit("c00001", "内容甲", 0.90), hit("c00002", "内容乙", 0.80),
                hit("c00003", "内容丙", 0.70)));
        groups.put("改写 查询", List.of(hit("c00002", "内容乙", 0.95), hit("c00004", "内容丁", 0.60)));

        HybridRanker.Ranked ranked = ranker.rerankScoredMulti(q1, groups, 2); // 4 唯一块 > 2，走融合

        // c00002 融合分=1/61+1/62（两路排名）> c00001=1/61 —— 组间 RRF 把双路块抬到第一
        assertThat(ranked.hits()).extracting(SearchHit::chunkId)
                .containsExactly("c00002", "c00001");
        assertThat(ranked.hits().get(0).score()).isEqualTo(0.95); // 跨组取最大 vec 分
        assertThat(ranked.hits()).hasSize(2); // 4 进 2 出：c00002 去重
    }

    @Test
    @DisplayName("多查询精排用主查询：cross-encoder 只收主查询的打分请求")
    void rerankScoredMulti_crossEncoderScoresWithMainQuery() {
        RerankClient client = mock(RerankClient.class);
        HybridRanker multiRanker = new HybridRanker(60, client, 20);
        when(client.score(anyString(), anyList()))
                .thenReturn(Optional.of(List.of(0.9, 0.8, 0.7, 0.6))); // 4 唯一块 4 个分
        java.util.LinkedHashMap<String, List<SearchHit>> groups = new java.util.LinkedHashMap<>();
        groups.put("原问题", List.of(hit("c00001", "甲", 0.9), hit("c00002", "乙", 0.8),
                hit("c00003", "丙", 0.7)));
        groups.put("改写词", List.of(hit("c00004", "丁", 0.6)));

        multiRanker.rerankScoredMulti("原问题", groups, 2);

        verify(client).score(org.mockito.ArgumentMatchers.eq("原问题"), anyList()); // 不用改写词打分
    }
}
