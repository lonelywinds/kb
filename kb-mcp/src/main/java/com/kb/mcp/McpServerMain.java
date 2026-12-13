package com.kb.mcp;

/**
 * 入口：java -jar kb-mcp.jar（stdio MCP server）。
 *
 * 环境变量：
 *   KB_BASE_URL —— kb 后端地址，缺省 http://localhost:8080
 *
 * 纪律：stdout 专用于协议帧；本类与全模块禁止向 stdout 打印任何日志/异常。
 */
public final class McpServerMain {

    public static void main(String[] args) {
        String baseUrl = System.getenv("KB_BASE_URL");
        ToolRegistry registry = new ToolRegistry(
                KbToolSpecs.create(KbSearchClient.withHttpClient(baseUrl), new HitFormatter()));
        System.err.println("[kb-mcp] starting, kb base url = "
                + (baseUrl == null || baseUrl.isBlank() ? KbSearchClient.DEFAULT_BASE_URL : baseUrl));
        try {
            new JsonRpcLoop(registry, () -> System.exit(0)).run();
        } catch (Exception e) {
            System.err.println("[kb-mcp] fatal: " + e);
            System.exit(1);
        }
    }

    private McpServerMain() {
    }
}
