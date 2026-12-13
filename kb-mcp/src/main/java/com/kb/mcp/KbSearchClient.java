package com.kb.mcp;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * kb 后端 REST 的薄转发：GET /api/search 与 /api/ask。
 *
 * 可测性：HTTP 发送抽为 UriFetcher 函数接口，测试注入 lambda，
 * 真实现走 JDK HttpClient（连接 5s / 请求 60s——ask 链路含本地 qwen 生成，慢是正常的）。
 */
public final class KbSearchClient {

    /** GET 一个 URI 返回 body；非 2xx 抛异常。生产=JDK HttpClient，测试=lambda。 */
    @FunctionalInterface
    public interface UriFetcher {
        String fetch(URI uri) throws IOException, InterruptedException;
    }

    public static final String DEFAULT_BASE_URL = "http://localhost:8080";
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    private final String baseUrl;
    private final UriFetcher fetcher;

    public KbSearchClient(String baseUrl, UriFetcher fetcher) {
        this.baseUrl = baseUrl == null || baseUrl.isBlank()
                ? DEFAULT_BASE_URL : baseUrl.replaceAll("/+$", "");
        this.fetcher = fetcher;
    }

    /** 生产用工厂：JDK HttpClient 实现。 */
    public static KbSearchClient withHttpClient(String baseUrl) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        return new KbSearchClient(baseUrl, uri -> {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new IOException("HTTP " + resp.statusCode() + ": " + abbreviate(resp.body(), 200));
            }
            return resp.body();
        });
    }

    /** 纯检索（不调 LLM）：返回命中块 JSON 数组原文。 */
    public String search(String query, Integer topK) {
        return get("/api/search", query, topK);
    }

    /** RAG 问答（kb 本地 qwen 生成 + sources 溯源）：返回 Answer JSON 原文。 */
    public String ask(String query, Integer topK) {
        return get("/api/ask", query, topK);
    }

    private String get(String path, String query, Integer topK) {
        if (query == null || query.isBlank()) {
            throw new McpToolException("缺少检索词 query");
        }
        StringBuilder url = new StringBuilder(baseUrl).append(path)
                .append("?q=").append(URLEncoder.encode(query, java.nio.charset.StandardCharsets.UTF_8));
        if (topK != null) {
            if (topK <= 0) {
                throw new McpToolException("top_k 必须为正整数，收到: " + topK);
            }
            url.append("&topK=").append(topK);
        }
        try {
            return fetcher.fetch(URI.create(url.toString()));
        } catch (IOException | InterruptedException e) {
            // 连不上 = kb 服务没起（最常见）；线程中断不重试，直接让 agent 看到原因
            throw new McpToolException(
                    "kb 后端不可达（" + baseUrl + "）——请确认 kb-pipeline 已启动。原因: " + e.getMessage(), e);
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
