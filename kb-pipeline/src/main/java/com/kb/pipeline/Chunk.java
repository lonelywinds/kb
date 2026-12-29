package com.kb.pipeline;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * chunk 阶段产物（一行 = 一个 Chunk）。
 *
 * 纪律：本类型是切块结果的唯一数据源头。向量库（Milvus）只是衍生物，
 * 可随时全量重建；换 embedding 模型或换向量库都从 ingest 重跑。
 */
public record Chunk(
        @JsonProperty("id") String id,                     // 稳定ID：序号 + (fileId+章节路径+起始index) hash
        @JsonProperty("text") String text,                 // chunk 正文（含图片描述合并）
        @JsonProperty("section_path") String sectionPath,  // 元数据：章节路径，如 "第3章 > 3.2 架构"
        @JsonProperty("doc_index") int docIndex,           // 元数据：原文位置（起始节点index）
        @JsonProperty("images") String images              // 元数据：关联图片路径，多个用分号分隔
) {
}
