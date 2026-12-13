package com.kb.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * kb REST 响应 → 紧凑纯文本（给 LLM 读，token 友好）。
 *
 * search：每条命中一行定位 + 截断正文；
 * ask：answer 全文 + sources 一行一条（溯源可核对）。
 */
public final class HitFormatter {

    /** 单块正文截断上限（字符）：足够 agent 判断语境，又不把无关块整段塞进上下文。 */
    static final int MAX_CONTENT_CHARS = 800;

    private final ObjectMapper mapper = new ObjectMapper();

    /** /api/search 响应（SearchHit 数组）→ 文本。 */
    public String formatHits(String json) {
        JsonNode arr = parse(json);
        if (!arr.isArray()) {
            throw new McpToolException("kb 返回非预期结构（期望数组）: " + abbreviate(json, 120));
        }
        if (arr.isEmpty()) {
            return "kb 无命中。可换检索词重试，或改用其他资料源。";
        }
        StringBuilder sb = new StringBuilder("kb 命中 ").append(arr.size()).append(" 条：\n");
        for (int i = 0; i < arr.size(); i++) {
            JsonNode hit = arr.get(i);
            sb.append('[').append(i + 1).append("] score=")
                    .append(String.format("%.3f", hit.path("score").asDouble(0)))
                    .append(' ').append(hit.path("fileId").asText("?"))
                    .append(" § ").append(hit.path("sectionPath").asText("?"))
                    .append(" (").append(hit.path("chunkId").asText("?")).append(")\n")
                    .append(abbreviate(hit.path("content").asText(""), MAX_CONTENT_CHARS))
                    .append('\n');
        }
        return sb.toString();
    }

    /** /api/ask 响应（Answer：question/answer/sources）→ 文本。 */
    public String formatAnswer(String json) {
        JsonNode node = parse(json);
        if (!node.isObject() || node.path("answer").isMissingNode()) {
            throw new McpToolException("kb 返回非预期结构（期望 Answer）: " + abbreviate(json, 120));
        }
        StringBuilder sb = new StringBuilder(node.path("answer").asText(""));
        JsonNode sources = node.path("sources");
        if (sources.isArray() && !sources.isEmpty()) {
            sb.append("\n--- sources ---");
            for (JsonNode hit : sources) {
                sb.append("\n[").append(hit.path("chunkId").asText("?")).append("] ")
                        .append(hit.path("fileId").asText("?"))
                        .append(" § ").append(hit.path("sectionPath").asText("?"))
                        .append(" score=").append(String.format("%.3f", hit.path("score").asDouble(0)));
            }
        }
        return sb.toString();
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (IOException e) {
            throw new McpToolException("kb 返回非 JSON: " + abbreviate(json, 120), e);
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
