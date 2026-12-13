package com.kb.mcp;

/** 工具执行失败（服务不可达/参数不合法/响应异常）：转 MCP isError=true 的文本，不炸协议层。 */
public class McpToolException extends RuntimeException {
    public McpToolException(String message) {
        super(message);
    }

    public McpToolException(String message, Throwable cause) {
        super(message, cause);
    }
}
