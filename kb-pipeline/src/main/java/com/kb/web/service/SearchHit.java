package com.kb.web.service;

import java.util.Map;

/**
 * 检索命中（对外统一模型）：score 恒为向量相似度（0~1 余弦，可解释可核对）；
 * 混合重排、相邻合并只在检索链路内部使用，不外露派生分。
 * chunkNo 由 chunkId 前缀（c00001_xxx）解析，供相邻块合并判连续性。
 */
public record SearchHit(String chunkId, String fileId, String sectionPath,
                        String content, double score) implements Comparable<SearchHit> {

    public static SearchHit of(String chunkId, String fileId, String sectionPath,
                               String content, double score) {
        return new SearchHit(chunkId, fileId, sectionPath, content, score);
    }

    /** chunk 序号：c%05d_hash 的前 6 位；解析失败返回 -1（视为不可合并）。 */
    public int chunkNo() {
        try {
            return Integer.parseInt(chunkId().substring(1, 6));
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** 相邻合并的分组键：同文档同节才可能连续。 */
    public String groupKey() {
        return fileId() + "§" + sectionPath();
    }

    /** 检索元数据（API 输出用）。 */
    public Map<String, Object> toMap() {
        return Map.of(
                "chunkId", chunkId() == null ? "" : chunkId(),
                "fileId", fileId() == null ? "" : fileId(),
                "sectionPath", sectionPath() == null ? "" : sectionPath(),
                "content", content() == null ? "" : content(),
                "score", score());
    }

    @Override
    public int compareTo(SearchHit o) {
        return Double.compare(o.score(), this.score()); // 相似度降序
    }
}
