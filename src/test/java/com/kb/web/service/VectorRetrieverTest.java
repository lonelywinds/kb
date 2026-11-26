package com.kb.web.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * VectorRetriever 单测：mock VectorStore。
 * 钉行为：超采候选（topK×倍数）/ threshold 透传 / Document→Hit 映射 / null·空容错。
 */
class VectorRetrieverTest {

    private VectorStore vectorStore;
    private VectorRetriever retriever;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        retriever = new VectorRetriever(vectorStore, 0.3, 4);
    }

    @Test
    @DisplayName("召回：请求 topK×倍数候选，threshold 透传 Milvus")
    void recall_overSamplesWithThreshold() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        retriever.recall("怎么部署", 5);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        org.mockito.Mockito.verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK()).isEqualTo(20); // 5×4
        assertThat(captor.getValue().getSimilarityThreshold()).isEqualTo(0.3);
    }

    @Test
    @DisplayName("映射：Document metadata → SearchHit 字段")
    void recall_mapsHitFields() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                new Document("c00001_ab12", "正文甲", Map.of(
                        "chunk_id", "c00001_ab12",
                        "file_id", "f/1.docx",
                        "section_path", "第一节"))));

        List<SearchHit> hits = retriever.recall("q", 1);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).chunkId()).isEqualTo("c00001_ab12");
        assertThat(hits.get(0).fileId()).isEqualTo("f/1.docx");
        assertThat(hits.get(0).content()).isEqualTo("正文甲");
        assertThat(hits.get(0).score()).isZero(); // 普通构造的 Document 无 score → fallback 0.0
        assertThat(hits.get(0).chunkNo()).isEqualTo(1);
    }

    @Test
    @DisplayName("容错：similaritySearch 返回 null/空 → 空列表不 NPE")
    void recall_nullOrEmpty_tolerated() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(null);
        assertThat(retriever.recall("q", 5)).isEmpty();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        assertThat(retriever.recall("q", 5)).isEmpty();
    }
}
