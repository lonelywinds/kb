package com.kb.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/**
 * MCP stdio 协议层：逐行读 JSON-RPC 2.0 请求，按方法分发，响应写回 stdout。
 *
 * server 端最小实现面（其余方法一律 -32601）：
 *   initialize / notifications/initialized / tools/list / tools/call / notifications/exit
 *
 * 纪律：stdout 是协议专用通道——任何日志、异常栈只允许走 stderr；
 *       破坏此约定 = 污染协议帧 = 客户端断连。
 *
 * 可测性：handleRequest(String) 为纯方法（无 IO），run() 只做流循环。
 */
public final class JsonRpcLoop {

    /** 本 server 支持的最新协议版本；客户端请求更高版本时回退到它。 */
    static final String SUPPORTED_PROTOCOL_VERSION = "2025-03-26";

    private static final String SERVER_NAME = "kb-mcp";
    private static final String SERVER_VERSION = "0.0.1-SNAPSHOT";

    private final ObjectMapper mapper;
    private final ToolRegistry registry;
    /** 致命错误时终止进程的钩子；生产传 System::exit，测试传 no-op。 */
    private final Runnable exitHook;

    public JsonRpcLoop(ToolRegistry registry) {
        this(registry, () -> { });
    }

    public JsonRpcLoop(ToolRegistry registry, Runnable exitHook) {
        this.mapper = new ObjectMapper();
        this.registry = registry;
        this.exitHook = exitHook;
    }

    /** 主循环：stdin 逐行 → handleRequest → stdout；EOF 或 exit 通知返回。 */
    public void run() throws IOException {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
             BufferedWriter out = new BufferedWriter(
                     new OutputStreamWriter(System.out, StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String response = handleRequest(line);
                if (response == null) {
                    continue; // 通知（无 id）或空行：不回帧
                }
                out.write(response);
                out.write('\n');
                out.flush();
            }
        }
    }

    /**
     * 处理单行 JSON-RPC 消息。
     *
     * @return 应答帧的 JSON 文本；通知/无应答场景返回 null
     */
    String handleRequest(String line) {
        JsonNode msg;
        try {
            msg = mapper.readTree(line);
        } catch (IOException e) {
            // 解析失败属于协议级错误（-32700），用 id=null 应答
            return errorFrame(null, -32700, "Parse error: " + e.getMessage());
        }
        // 批量请求（JSON-RPC 2.0 batch）：逐条处理，聚合非空应答
        if (msg.isArray()) {
            ArrayNode batch = (ArrayNode) msg;
            ArrayNode replies = mapper.createArrayNode();
            for (JsonNode one : batch) {
                String r = handleNode(one);
                if (r != null) {
                    try {
                        replies.add(mapper.readTree(r));
                    } catch (IOException ignored) {
                        // handleNode 产物必为合法 JSON，不会走到
                    }
                }
            }
            return replies.isEmpty() ? null : replies.toString();
        }
        return handleNode(msg);
    }

    private String handleNode(JsonNode msg) {
        JsonNode id = msg.get("id");
        String method = msg.path("method").asText("");
        boolean isNotification = id == null || id.isNull();

        // notifications/initialized：握手完成信号，静默
        if ("notifications/initialized".equals(method)) {
            return null;
        }
        // notifications/exit：客户端要求退出
        if ("notifications/exit".equals(method)) {
            exitHook.run();
            return null;
        }

        if (isNotification) {
            return null; // 其余未知通知：按规范静默忽略
        }

        try {
            ObjectNode result = switch (method) {
                case "initialize" -> handleInitialize(msg.path("params"));
                case "tools/list" -> handleToolsList();
                case "tools/call" -> handleToolsCall(msg.path("params"));
                default -> null; // 落入下方 -32601
            };
            if (result == null) {
                return errorFrame(id, -32601, "Method not found: " + method);
            }
            return resultFrame(id, result);
        } catch (IllegalArgumentException e) {
            // 参数缺失/类型不符：-32602
            return errorFrame(id, -32602, "Invalid params: " + e.getMessage());
        } catch (RuntimeException e) {
            // 工具/服务意外异常：协议层兜底 -32603，细节走 stderr
            System.err.println("[kb-mcp] internal error: " + e);
            return errorFrame(id, -32603, "Internal error");
        }
    }

    private ObjectNode handleInitialize(JsonNode params) {
        // 版本协商：回显客户端版本；请求了不认识的更高版本则回退到本 server 支持版
        String requested = params.path("protocolVersion").asText(SUPPORTED_PROTOCOL_VERSION);
        String negotiated = "2024-11-05".equals(requested) || "2025-03-26".equals(requested)
                || "2025-06-18".equals(requested)
                ? requested : SUPPORTED_PROTOCOL_VERSION;

        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", negotiated);
        ObjectNode caps = result.putObject("capabilities");
        caps.putObject("tools").put("listChanged", false);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", SERVER_NAME);
        info.put("version", SERVER_VERSION);
        return result;
    }

    private ObjectNode handleToolsList() {
        ObjectNode result = mapper.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        registry.toToolListJson(mapper, tools);
        return result;
    }

    private ObjectNode handleToolsCall(JsonNode params) {
        String name = params.path("name").asText("");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("tools/call 缺少工具名 name");
        }
        JsonNode args = params.path("arguments");
        if (args.isMissingNode() || args.isNull()) {
            args = mapper.createObjectNode();
        }
        if (!args.isObject()) {
            throw new IllegalArgumentException("arguments 必须是对象");
        }

        ToolSpec spec = registry.find(name);
        if (spec == null) {
            throw new IllegalArgumentException("未知工具: " + name);
        }

        ObjectNode result = mapper.createObjectNode();
        try {
            String text = spec.handler().apply((ObjectNode) args);
            result.putArray("content").addObject().put("type", "text").put("text", text);
            result.put("isError", false);
        } catch (McpToolException e) {
            // 工具级失败（kb 服务未起/参数不合法等）：isError=true，让 agent 可读错误文本
            result.putArray("content").addObject().put("type", "text").put("text", e.getMessage());
            result.put("isError", true);
        }
        return result;
    }

    private String resultFrame(JsonNode id, ObjectNode result) {
        ObjectNode frame = mapper.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id);
        frame.set("result", result);
        return frame.toString();
    }

    private String errorFrame(JsonNode id, int code, String message) {
        ObjectNode frame = mapper.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id);
        ObjectNode err = frame.putObject("error");
        err.put("code", code);
        err.put("message", message);
        return frame.toString();
    }
}
