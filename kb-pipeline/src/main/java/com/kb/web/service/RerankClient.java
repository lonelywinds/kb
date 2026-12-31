package com.kb.web.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
 * cross-encoder 精排客户端：双协议——本地 TEI 形 sidecar（/rerank，texts/score）或
 * 硅基流动 Cohere 形在线端点（/v1/rerank，documents/relevance_score，bge-reranker-v2-m3 免费档）。
 *
 * 在线化背景（2026-12-31 对拍实验 tools/rerank_online_probe.py）：同模型异栈分数漂移
 * mean |Δ|=0.0076、拒答门峡谷完整（absent 0.1362 vs direct 0.9565 夹住 0.15 门不重标定）、
 * 延迟 304ms vs 本地 2377ms。ECS 迁移（无 GPU）后 cohere 为唯一可路径。
 *
 * 三态约定（调用方 HybridRanker 精排环依赖此契约）：
 * - 正常：按【输入顺序】返回每条文本的相关性分（0~1 sigmoid，越相关越高）
 * - 空 Optional：降级信号——开关关闭 / 超时 / HTTP 异常 / 响应畸形。
 *   精排是增益环不是必经环，收到空即保留 RRF 原序，检索永不因精排故障而阻断。
 *
 * 两协议响应的 index/scores 都按分数降序排列，此处按 index 还原为输入顺序。
 */
@Component
public class RerankClient {

    private static final Logger log = LoggerFactory.getLogger(RerankClient.class);

    /** 精排端点协议。 */
    enum Protocol {
        TEI, COHERE;

        static Protocol parse(String v) {
            return v != null && v.trim().equalsIgnoreCase("cohere") ? COHERE : TEI;
        }
    }

    private final boolean enabled;
    private final Protocol protocol;
    private final String model;
    private final String apiKey;
    private final RestClient restClient;

    public RerankClient(@Value("${kb.search.rerank.enabled:false}") boolean enabled,
                        @Value("${kb.search.rerank.base-url:http://localhost:8081}") String baseUrl,
                        @Value("${kb.search.rerank.timeout:PT2S}") Duration timeout) {
        this(enabled, baseUrl, timeout, "tei", null, null);
    }

    @Autowired
    public RerankClient(@Value("${kb.search.rerank.enabled:false}") boolean enabled,
                        @Value("${kb.search.rerank.base-url:http://localhost:8081}") String baseUrl,
                        @Value("${kb.search.rerank.timeout:PT2S}") Duration timeout,
                        @Value("${kb.search.rerank.protocol:tei}") String protocol,
                        @Value("${kb.search.rerank.model:}") String model,
                        @Value("${kb.search.rerank.api-key:}") String apiKey) {
        this.enabled = enabled;
        this.protocol = Protocol.parse(protocol);
        this.model = model;
        this.apiKey = apiKey;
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

    /** 硅基流动 /v1/rerank（Cohere 形）请求体。 */
    record CohereRequest(String model, String query, List<String> documents,
                         @JsonProperty("top_n") int topN) {
    }

    /**
     * TEI /rerank 响应体：对象数组按分数降序（cpu-latest 实测协议，2026-12-14 容器冒烟钉死；
     * 旧版 TEI 是 {"index":[...],"scores":[...]} 平行数组——以真实容器为准，勿回改）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Item(int index, double score) {
    }

    /** Cohere 形响应：{"results":[{"index":i,"relevance_score":s}...]}。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record CohereItem(int index, @JsonProperty("relevance_score") double score) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record CohereResponse(List<CohereItem> results) {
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
            List<Item> resp;
            if (protocol == Protocol.COHERE) {
                CohereResponse body = restClient.post()
                        .uri("/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .headers(h -> {
                            if (apiKey != null && !apiKey.isBlank()) {
                                h.setBearerAuth(apiKey);
                            }
                        })
                        .body(new CohereRequest(model, query, texts, texts.size()))
                        .retrieve()
                        .body(CohereResponse.class);
                resp = body == null || body.results() == null ? null
                        : body.results().stream().map(it -> new Item(it.index(), it.score())).toList();
            } else {
                resp = restClient.post()
                        .uri("/rerank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(new Request(query, texts))
                        .retrieve()
                        .body(new ParameterizedTypeReference<List<Item>>() {
                        });
            }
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
