package com.kb.web.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * cross-encoder 精排客户端：TEI 容器 /rerank 端点（bge-reranker-v2-m3，CPU 模式不占显存）。
 *
 * 三态约定（调用方 HybridRanker 精排环依赖此契约）：
 * - 正常：按【输入顺序】返回每条文本的相关性分（0~1 sigmoid，越相关越高）
 * - 空 Optional：降级信号——开关关闭 / 超时 / HTTP 异常 / 响应畸形。
 *   精排是增益环不是必经环，收到空即保留 RRF 原序，检索永不因精排故障而阻断。
 *
 * TEI 响应的 index/scores 按分数降序排列，此处按 index 还原为输入顺序。
 */
@Component
public class RerankClient {

    private static final Logger log = LoggerFactory.getLogger(RerankClient.class);

    private final boolean enabled;
    private final RestClient restClient;

    public RerankClient(@Value("${kb.search.rerank.enabled:false}") boolean enabled,
                        @Value("${kb.search.rerank.base-url:http://localhost:8081}") String baseUrl,
                        @Value("${kb.search.rerank.timeout:PT2S}") Duration timeout) {
        this.enabled = enabled;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) timeout.toMillis());
        factory.setReadTimeout((int) timeout.toMillis());
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }

    /** TEI /rerank 请求体。raw_scores=false：返回 sigmoid 归一分（与向量相似度同量纲直觉）。 */
    record Request(String query, List<String> texts,
                   @JsonProperty("raw_scores") boolean rawScores) {
        Request(String query, List<String> texts) {
            this(query, texts, false);
        }
    }

    /**
     * TEI /rerank 响应体：对象数组按分数降序（cpu-latest 实测协议，2026-12-14 容器冒烟钉死；
     * 旧版 TEI 是 {"index":[...],"scores":[...]} 平行数组——以真实容器为准，勿回改）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Item(int index, double score) {
    }

    /**
     * 批量精排打分。
     *
     * @param query 用户查询
     * @param texts 候选块文本（顺序即调用方持有的候选序）
     * @return 每条文本的相关性分（与 texts 等长、同序）；降级时为空
     */
    public Optional<List<Double>> score(String query, List<String> texts) {
        if (!enabled || texts == null || texts.isEmpty()) {
            return Optional.empty();
        }
        try {
            List<Item> resp = restClient.post()
                    .uri("/rerank")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Request(query, texts))
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<Item>>() {
                    });
            return toOrderedScores(resp, texts.size());
        } catch (Exception e) {
            log.warn("rerank 降级，保留 RRF 原序: q={} n={} cause={}", query, texts.size(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 按 index 把降序分数还原成输入顺序；index 缺项/越界/重复视为畸形响应 → 降级。 */
    private Optional<List<Double>> toOrderedScores(List<Item> resp, int expected) {
        if (resp == null || resp.size() != expected) {
            return Optional.empty();
        }
        List<Double> ordered = new ArrayList<>(Collections.nCopies(expected, 0.0));
        boolean[] seen = new boolean[expected];
        for (Item item : resp) {
            int at = item.index();
            if (at < 0 || at >= expected || seen[at]) {
                return Optional.empty(); // 越界或重复：畸形，不可信
            }
            seen[at] = true;
            ordered.set(at, item.score());
        }
        return Optional.of(ordered);
    }
}
