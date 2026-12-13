package com.kb.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 转发层测试：URL 拼接/编码、参数校验、不可达包装。UriFetcher 注入 lambda，零真网络。 */
class KbSearchClientTest {

    @Test
    @DisplayName("search：q 走 URL 编码，topK 拼接，路径正确")
    void search_buildsUrl() {
        AtomicReference<URI> seen = new AtomicReference<>();
        KbSearchClient client = new KbSearchClient("http://localhost:8080/",
                uri -> { seen.set(uri); return "[]"; });

        client.search("什么是 RRF 混合?", 5);

        assertThat(seen.get().toString())
                .isEqualTo("http://localhost:8080/api/search?q=%E4%BB%80%E4%B9%88%E6%98%AF+RRF+%E6%B7%B7%E5%90%88%3F&topK=5");
    }

    @Test
    @DisplayName("topK 为 null：不带参数，走服务端默认")
    void search_nullTopK_omitsParam() {
        AtomicReference<URI> seen = new AtomicReference<>();
        KbSearchClient client = new KbSearchClient(null, uri -> { seen.set(uri); return "[]"; });

        client.search("q", null);

        assertThat(seen.get().toString()).isEqualTo("http://localhost:8080/api/search?q=q");
    }

    @Test
    @DisplayName("base url 尾斜杠被剥掉；空值回落默认地址")
    void baseUrl_normalized() {
        AtomicReference<URI> seen = new AtomicReference<>();
        new KbSearchClient("http://host:9/", uri -> { seen.set(uri); return "[]"; }).search("q", null);
        assertThat(seen.get().toString()).startsWith("http://host:9/api/search");
    }

    @Test
    @DisplayName("ask：走 /api/ask")
    void ask_buildsUrl() {
        AtomicReference<URI> seen = new AtomicReference<>();
        new KbSearchClient("http://h", uri -> { seen.set(uri); return "{}"; }).ask("q", 3);
        assertThat(seen.get().getPath()).isEqualTo("/api/ask");
    }

    @Test
    @DisplayName("空检索词：McpToolException 且不发起请求")
    void blankQuery_throwsWithoutFetch() {
        AtomicReference<URI> seen = new AtomicReference<>();
        KbSearchClient client = new KbSearchClient("http://h", uri -> { seen.set(uri); return "[]"; });

        assertThatThrownBy(() -> client.search("  ", null))
                .isInstanceOf(McpToolException.class)
                .hasMessageContaining("缺少检索词");
        assertThat(seen.get()).isNull();
    }

    @Test
    @DisplayName("top_k 非正数：McpToolException")
    void nonPositiveTopK_throws() {
        KbSearchClient client = new KbSearchClient("http://h", uri -> "[]");
        assertThatThrownBy(() -> client.search("q", 0)).isInstanceOf(McpToolException.class);
        assertThatThrownBy(() -> client.ask("q", -1)).isInstanceOf(McpToolException.class);
    }

    @Test
    @DisplayName("fetcher 抛 IOException：包装成含 base url 的不可达提示")
    void ioFailure_wrappedWithHint() {
        KbSearchClient client = new KbSearchClient("http://localhost:8080",
                uri -> { throw new IOException("Connection refused"); });

        assertThatThrownBy(() -> client.search("q", null))
                .isInstanceOf(McpToolException.class)
                .hasMessageContaining("kb 后端不可达")
                .hasMessageContaining("http://localhost:8080")
                .hasMessageContaining("kb-pipeline 已启动");
    }

    @Test
    @DisplayName("正常响应：body 原样透传给格式化层")
    void success_passthrough() {
        KbSearchClient client = new KbSearchClient("http://h", uri -> "[{\"a\":1}]");
        assertThat(client.search("q", null)).isEqualTo("[{\"a\":1}]");
    }

    @Test
    @DisplayName("withHttpClient：JDK 真客户端往返（假 HttpServer 托底）")
    void withHttpClient_realRoundTrip() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> seenQuery = new AtomicReference<>();
        server.createContext("/api/search", exchange -> {
            seenQuery.set(exchange.getRequestURI().getQuery());
            byte[] body = "[{\"chunkId\":\"c00001_x\"}]".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            KbSearchClient client = KbSearchClient.withHttpClient(base);

            assertThat(client.search("rrf", 2)).contains("c00001_x");
            assertThat(seenQuery.get()).isEqualTo("q=rrf&topK=2");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("withHttpClient：非 2xx 包装为 McpToolException（含状态码）")
    void withHttpClient_non2xx_wrapped() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/search", exchange -> {
            byte[] body = "{\"error\":\"缺少检索词 q\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            KbSearchClient client = KbSearchClient.withHttpClient(base);

            assertThatThrownBy(() -> client.search("q", null))
                    .isInstanceOf(McpToolException.class)
                    .hasMessageContaining("kb 后端不可达")
                    .hasMessageContaining("HTTP 400");
        } finally {
            server.stop(0);
        }
    }
}
