package com.kb.web.controller;

import com.kb.web.service.PooledChatModel;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * GET /api/llm-pool  生成位免费池状态：各成员可用性/最近错误/调用与失败计数。
 * failover 事后可见——池子不主动探测（L0），靠这里与周探活（tools/free_pool_probe.py）。
 */
@RequiredArgsConstructor
@RestController
public class LlmPoolController {

    private final PooledChatModel pooledChatModel;

    @GetMapping("/api/llm-pool")
    public ResponseEntity<?> status() {
        List<Map<String, Object>> members = pooledChatModel.snapshot();
        return ResponseEntity.ok(Map.of(
                "members", members,
                "fallbackCount", members.stream().filter(m -> !Boolean.TRUE.equals(m.get("primary"))).count()));
    }
}
