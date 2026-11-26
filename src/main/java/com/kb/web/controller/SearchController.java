package com.kb.web.controller;

import com.kb.web.service.RagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 知识库检索/问答 API（下游"查"域）。
 *
 * GET /api/search?q=&topK=  纯检索（不调 LLM）：向量召回+RRF 混合重排的 topK 命中
 * GET /api/ask?q=&topK=     RAG 问答：检索 → context 组装 → qwen2.5 生成 + sources 溯源
 *
 * topK 缺省走 kb.search.top-k，超上限被 clamp（防大值拖爆 Milvus 与 LLM 窗口）。
 * 练手扩展点：多轮对话（指代改写）、SSE 流式、按 file_id 过滤、评估脚本。
 */
@Slf4j
@RequiredArgsConstructor
@RestController
public class SearchController {

    private final RagService ragService;

    @GetMapping("/api/search")
    public ResponseEntity<?> search(@RequestParam(name = "q") String q,
                                    @RequestParam(name = "topK", required = false) Integer topK) {
        if (q == null || q.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少检索词 q"));
        }
        List<com.kb.web.service.SearchHit> hits = ragService.search(q, topK);
        return ResponseEntity.ok(hits.stream().map(com.kb.web.service.SearchHit::toMap).toList());
    }

    @GetMapping("/api/ask")
    public ResponseEntity<?> ask(@RequestParam(name = "q") String q,
                                 @RequestParam(name = "topK", required = false) Integer topK) {
        if (q == null || q.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "缺少问题 q"));
        }
        return ResponseEntity.ok(ragService.ask(q, topK));
    }
}
