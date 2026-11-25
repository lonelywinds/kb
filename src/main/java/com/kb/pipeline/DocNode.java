package com.kb.pipeline;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * parse 阶段输出的结构化文档节点。
 * 每个节点 = 一个段落/标题/图片占位，按顺序数组保存全文档。
 */
public record DocNode(
        @JsonProperty("index") int index,            // 全文顺序索引
        @JsonProperty("type") String type,           // heading | text | image
        @JsonProperty("level") Integer level,        // 标题层级 1-6，仅 heading
        @JsonProperty("text") String text,           // 正文文本或图片描述
        @JsonProperty("image_path") String imagePath // 图片文件相对路径，仅 image
) {
}
