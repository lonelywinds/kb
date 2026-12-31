package com.kb.web.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RerankClient 单测：真实 HTTP 路径（JDK HttpServer 零依赖起桩）。
 * 钉三态契约：正常=按输入顺序还原分数；开关关/超时/5xx/畸形响应=空 Optional 降级。
 * HybridRanker 精排环依赖"空=保留 RRF 原序"这一契约，任何一项破坏都会让检索链路退化或阻断。
 */
class RerankClientTest {

    private HttpServer server;

    /** 起桩：handler 收到请求体计数，按行为脚本响应。 */
    private String startStub(Responder responder) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rerank", ex -> {
            responder.respond(ex);
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @FunctionalInterface
    interface Responder {
        void respond(HttpExchange ex) throws IOException;
    }

    private static void json(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    @DisplayName("开关关闭：不发请求、直接降级空")
    void score_disabled_noRequest_empty() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        String base = startStub(ex -> {
            hits.incrementAndGet();
            json(ex, 200, "[{\"index\":0,\"score\":0.9}]");
        });
        RerankClient client = new RerankClient(false, base, Duration.ofSeconds(2));

        Optional<List<Double>> out = client.score("q", List.of("a"));

        assertThat(out).isEmpty();
        assertThat(hits.get()).isZero(); // 未发任何 HTTP 请求
    }

    @Test
    @DisplayName("正常：TEI 降序对象数组还原为输入顺序（cpu-latest 实测协议）")
    void score_ok_restoresInputOrder() throws IOException {
        // TEI 返回按分数降序：块2 最高、块0 次之、块1 最低
        String base = startStub(ex -> json(ex, 200,
                "[{\"index\":2,\"score\":0.95},{\"index\":0,\"score\":0.60},{\"index\":1,\"score\":0.10}]"));
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2));

        Optional<List<Double>> out = client.score("q", List.of("甲", "乙", "丙"));

        assertThat(out).isPresent();
        assertThat(out.get()).containsExactly(0.60, 0.10, 0.95); // 输入序：甲=0.60 乙=0.10 丙=0.95
    }

    @Test
    @DisplayName("读超时：服务端挂起越过 timeout → 降级空")
    void score_readTimeout_empty() throws IOException {
        String base = startStub(ex -> {
            try {
                Thread.sleep(3000); // 越过 500ms 读超时
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            json(ex, 200, "[{\"index\":0,\"score\":0.9}]");
        });
        RerankClient client = new RerankClient(true, base, Duration.ofMillis(500));

        Optional<List<Double>> out = client.score("q", List.of("a"));

        assertThat(out).isEmpty();
    }

    @Test
    @DisplayName("HTTP 500：降级空")
    void score_httpError_empty() throws IOException {
        String base = startStub(ex -> json(ex, 500, "{\"error\":\"boom\"}"));
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2));

        assertThat(client.score("q", List.of("a"))).isEmpty();
    }

    @Test
    @DisplayName("畸形响应（条目数不符）：降级空")
    void score_malformedLength_empty() throws IOException {
        String base = startStub(ex -> json(ex, 200,
                "[{\"index\":0,\"score\":0.9}]")); // 3 条文本只回 1 条
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2));

        assertThat(client.score("q", List.of("a", "b", "c"))).isEmpty();
    }

    @Test
    @DisplayName("畸形响应（index 重复）：降级空")
    void score_duplicateIndex_empty() throws IOException {
        String base = startStub(ex -> json(ex, 200,
                "[{\"index\":0,\"score\":0.9},{\"index\":0,\"score\":0.8}]"));
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2));

        assertThat(client.score("q", List.of("a", "b"))).isEmpty();
    }

    @Test
    @DisplayName("请求体蛇形字段：raw_scores 以 snake_case 上送（TEI 协议钉死）")
    void request_serializesSnakeCase() throws IOException {
        StringBuilder body = new StringBuilder();
        String base = startStub(ex -> {
            body.append(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            json(ex, 200, "[{\"index\":0,\"score\":0.9}]");
        });
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2));

        client.score("q", List.of("a"));

        assertThat(body.toString()).contains("\"raw_scores\":false");
    }

    @Test
    @DisplayName("空输入：不发请求直接降级")
    void score_emptyTexts_empty() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        String base = startStub(ex -> {
            hits.incrementAndGet();
            json(ex, 200, "[]");
        });
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2));

        assertThat(client.score("q", List.of())).isEmpty();
        assertThat(hits.get()).isZero();
    }

    // ---- Cohere 协议（硅基流动在线精排，2026-12-31 在线化适配） ----

    @Test
    @DisplayName("cohere 正常：results 降序还原为输入顺序")
    void score_cohere_ok_restoresInputOrder() throws IOException {
        String base = startStub(ex -> json(ex, 200,
                "{\"results\":[{\"index\":2,\"relevance_score\":0.95},"
                        + "{\"index\":0,\"relevance_score\":0.60},"
                        + "{\"index\":1,\"relevance_score\":0.10}]}"));
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2),
                "cohere", "BAAI/bge-reranker-v2-m3", "sk-test");

        Optional<List<Double>> out = client.score("q", List.of("甲", "乙", "丙"));

        assertThat(out).isPresent();
        assertThat(out.get()).containsExactly(0.60, 0.10, 0.95);
    }

    @Test
    @DisplayName("cohere 请求体：model/documents/top_n 蛇形字段 + Bearer 鉴权头上送")
    void request_cohere_serializesFieldsAndAuth() throws IOException {
        StringBuilder body = new StringBuilder();
        StringBuilder auth = new StringBuilder();
        String base = startStub(ex -> {
            body.append(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            auth.append(ex.getRequestHeaders().getFirst("Authorization"));
            json(ex, 200, "{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}");
        });
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2),
                "cohere", "BAAI/bge-reranker-v2-m3", "sk-test");

        client.score("q", List.of("a"));

        assertThat(body.toString()).contains("\"documents\":[\"a\"]").contains("\"top_n\":1");
        assertThat(body.toString()).contains("\"model\":\"BAAI/bge-reranker-v2-m3\"");
        assertThat(auth.toString()).isEqualTo("Bearer sk-test");
    }

    @Test
    @DisplayName("cohere 畸形响应（条目数不符）：降级空")
    void score_cohere_malformedLength_empty() throws IOException {
        String base = startStub(ex -> json(ex, 200,
                "{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}")); // 2 条文本只回 1 条
        RerankClient client = new RerankClient(true, base, Duration.ofSeconds(2),
                "cohere", "m", "k");

        assertThat(client.score("q", List.of("a", "b"))).isEmpty();
    }
}
