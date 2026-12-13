package com.kb.web.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 向量召回（检索链路第一环）：问题 → bge-m3 embedding → Milvus 相似度检索。
 *
 * P0 基线：similarityThreshold 相似度下限，低于阈值的块不进候选（防噪声干扰 LLM）；
 * 召回带倍数（recall-multiplier）：混合重排需要超采候选，取 topK×倍数再精排。
 */
@Slf4j
@Component
public class VectorRetriever {


    private final VectorStore vectorStore;
    private final double similarityThreshold;
    private final int recallMultiplier;

    public VectorRetriever(VectorStore vectorStore,
                           @Value("${kb.search.similarity-threshold:0.3}") double similarityThreshold,
                           @Value("${kb.search.recall-multiplier:4}") int recallMultiplier) {
        this.vectorStore = vectorStore;
        this.similarityThreshold = similarityThreshold;
        this.recallMultiplier = recallMultiplier;
    }

    /** 召回 topK×倍数 候选（Milvus 按相似度降序返回）。 */
    public List<SearchHit> recall(String query, int topK) {
        int n = Math.max(1, topK * recallMultiplier);
        List<Document> docs = vectorStore.similaritySearch(SearchRequest.builder()
                .query(query)
                .topK(n)
                .similarityThreshold(similarityThreshold)
                .build());
        if (docs == null || docs.isEmpty()) {
            log.debug("向量召回 0 条（query={}，阈值 {}）", query, similarityThreshold);
            return List.of();
        }
        List<SearchHit> hits = docs.stream().map(this::toHit).toList();
        log.debug("向量召回 {} 条（上限 {}，阈值 {}）", hits.size(), n, similarityThreshold);
        return hits;
    }

    private SearchHit toHit(Document doc) {
        Map<String, Object> meta = doc.getMetadata();
        // Document.getScore() 可为 null（非检索链路构造的 Document 无分值），拆箱防 NPE
        double score = doc.getScore() != null ? doc.getScore() : 0.0;
        return SearchHit.of(
                str(meta.get("chunk_id")),
                str(meta.get("file_id")),
                str(meta.get("section_path")),
                doc.getText(),
                score);
    }

    private static String str(Object v) {
        return v instanceof String s ? s : null;
    }
}
