package com.kb.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * kb 的两个工具声明（description 是给消费端 agent 看的使用说明，措辞影响其选择行为）：
 *
 * search_kb —— 纯检索（向量召回+RRF 混合重排+相邻块合并，不调 LLM）。
 *              推荐 agent 默认用它拿原文块后自己综合，质量取决于模型自身。
 * ask_kb    —— kb 后端本地小模型生成 + sources 溯源。
 *              作为对照/快速通道，小模型答案需 agent 复核。
 */
public final class KbToolSpecs {

    private KbToolSpecs() {
    }

    public static List<ToolSpec> create(KbSearchClient client, HitFormatter formatter) {
        ObjectMapper mapper = new ObjectMapper();
        return List.of(
                new ToolSpec(
                        "search_kb",
                        "检索本地知识库（200 万字云文档已切块入库）。纯检索不生成，返回按相关度排序的原文块"
                                + "（score 为 0~1 余弦相似度）。拿到块后自行综合回答并引用来源。"
                                + "查本地资料优先用本工具。",
                        schema(mapper),
                        args -> formatter.formatHits(
                                client.search(args.path("query").asText(""), intOrNull(args, "top_k")))),
                new ToolSpec(
                        "ask_kb",
                        "知识库 RAG 问答（检索 + kb 本地小模型生成，附 sources 溯源）。"
                                + "小模型答案可能有误，用于快速对照，重要结论以 search_kb 原文块为准。",
                        schema(mapper),
                        args -> formatter.formatAnswer(
                                client.ask(args.path("query").asText(""), intOrNull(args, "top_k")))));
    }

    private static ObjectNode schema(ObjectMapper mapper) {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("query").put("type", "string")
                .put("description", "检索词/问题，自然语言即可");
        props.putObject("top_k").put("type", "integer")
                .put("minimum", 1)
                .put("description", "返回条数上限，缺省用服务端默认（已 clamp 防爆窗口）");
        schema.putArray("required").add("query");
        return schema;
    }

    private static Integer intOrNull(ObjectNode args, String field) {
        return args.path(field).isNumber() ? args.path(field).asInt() : null;
    }
}
