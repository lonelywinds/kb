package com.kb.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** 协议层纯方法测试：帧格式、方法分发、错误码、批量、通知。 */
class JsonRpcLoopTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private ToolRegistry registry;
    private AtomicBoolean exited;

    @BeforeEach
    void setUp() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ToolSpec echo = new ToolSpec("echo", "回声", schema,
                args -> "echo:" + args.path("query").asText());
        ToolSpec boom = new ToolSpec("boom", "必炸", schema,
                args -> { throw new McpToolException("kb 服务未启动"); });
        registry = new ToolRegistry(List.of(echo, boom));
        exited = new AtomicBoolean(false);
    }

    private JsonRpcLoop loop() {
        return new JsonRpcLoop(registry, () -> exited.set(true));
    }

    private JsonNode parse(String json) throws Exception {
        return mapper.readTree(json);
    }

    @Test
    @DisplayName("initialize：回显已知协议版本并声明 tools 能力")
    void initialize_echoesKnownVersion() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-03-26\"}}"));
        assertThat(r.path("result").path("protocolVersion").asText()).isEqualTo("2025-03-26");
        assertThat(r.path("result").path("capabilities").path("tools").has("listChanged")).isTrue();
        assertThat(r.path("result").path("serverInfo").path("name").asText()).isEqualTo("kb-mcp");
        assertThat(r.path("id").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("initialize：不认识的更高版本回退到本 server 支持版")
    void initialize_fallsBackOnUnknownVersion() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2099-01-01\"}}"));
        assertThat(r.path("result").path("protocolVersion").asText())
                .isEqualTo(JsonRpcLoop.SUPPORTED_PROTOCOL_VERSION);
    }

    @Test
    @DisplayName("initialized 通知：静默无应答")
    void initializedNotification_noReply() {
        assertThat(loop().handleRequest("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")).isNull();
    }

    @Test
    @DisplayName("exit 通知：触发退出钩子且无应答")
    void exitNotification_triggersHook() {
        assertThat(loop().handleRequest("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/exit\"}")).isNull();
        assertThat(exited).isTrue();
    }

    @Test
    @DisplayName("tools/list：返回全部工具声明（name/description/inputSchema）")
    void toolsList_returnsDeclarations() throws Exception {
        JsonNode r = parse(loop().handleRequest("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));
        JsonNode tools = r.path("result").path("tools");
        assertThat(tools.size()).isEqualTo(2);
        assertThat(tools.get(0).path("name").asText()).isEqualTo("echo");
        assertThat(tools.get(0).has("description")).isTrue();
        assertThat(tools.get(0).has("inputSchema")).isTrue();
    }

    @Test
    @DisplayName("tools/call 成功：content 文本 + isError=false")
    void toolsCall_success() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"echo\",\"arguments\":{\"query\":\"你好\"}}}"));
        assertThat(r.path("result").path("content").get(0).path("text").asText()).isEqualTo("echo:你好");
        assertThat(r.path("result").path("isError").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("tools/call 缺 arguments：按空对象处理不报错")
    void toolsCall_missingArguments_treatedAsEmpty() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\"}}"));
        assertThat(r.path("result").path("isError").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("工具抛 McpToolException：isError=true 且错误文本可读")
    void toolsCall_toolFailure_isError() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"boom\",\"arguments\":{}}}"));
        assertThat(r.path("result").path("isError").asBoolean()).isTrue();
        assertThat(r.path("result").path("content").get(0).path("text").asText()).contains("kb 服务未启动");
    }

    @Test
    @DisplayName("未知工具名：-32602")
    void toolsCall_unknownTool_32602() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"nope\",\"arguments\":{}}}"));
        assertThat(r.path("error").path("code").asInt()).isEqualTo(-32602);
    }

    @Test
    @DisplayName("未知方法：-32601")
    void unknownMethod_32601() throws Exception {
        JsonNode r = parse(loop().handleRequest("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"resources/list\"}"));
        assertThat(r.path("error").path("code").asInt()).isEqualTo(-32601);
    }

    @Test
    @DisplayName("非法 JSON：-32700")
    void malformedJson_32700() throws Exception {
        JsonNode r = parse(loop().handleRequest("{not json"));
        assertThat(r.path("error").path("code").asInt()).isEqualTo(-32700);
    }

    @Test
    @DisplayName("批量请求：逐条应答聚合成数组")
    void batch_aggregatesReplies() throws Exception {
        JsonNode r = parse(loop().handleRequest(
                "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"},"
                        + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"},"
                        + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"echo\",\"arguments\":{\"query\":\"x\"}}}]"));
        assertThat(r.isArray()).isTrue();
        assertThat(r.size()).isEqualTo(2);
        assertThat(r.get(0).path("id").asInt()).isEqualTo(1);
        assertThat(r.get(1).path("result").path("content").get(0).path("text").asText()).isEqualTo("echo:x");
    }

    @Test
    @DisplayName("未知通知（无 id）：静默忽略")
    void unknownNotification_silent() {
        assertThat(loop().handleRequest("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\"}")).isNull();
    }

    @Test
    @DisplayName("run()：stdin 逐行→stdout 应答帧，EOF 结束（真实流循环）")
    void run_readWriteLoop_overRealStreams() throws Exception {
        java.io.InputStream originalIn = System.in;
        java.io.PrintStream originalOut = System.out;
        try {
            System.setIn(new java.io.ByteArrayInputStream(
                    ("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}\n"
                            + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n"
                            + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                            + "\"params\":{\"name\":\"echo\",\"arguments\":{\"query\":\"流\"}}}\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            System.setOut(new java.io.PrintStream(out, true, "UTF-8"));

            loop().run();

            String[] frames = out.toString("UTF-8").strip().split("\n");
            assertThat(frames).hasSize(2);
            assertThat(mapper.readTree(frames[0]).path("result").path("serverInfo").has("name")).isTrue();
            assertThat(mapper.readTree(frames[1]).path("result").path("content").get(0).path("text").asText())
                    .isEqualTo("echo:流");
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
        }
    }
}
