package com.kb.mcp;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.Function;

/**
 * 工具契约：name/description/inputSchema 是声明面（将来外置成 JSON 配置的天然落点），
 * handler 是执行面。声明与执行分离，扩展第 3+ 个工具时只需追加一个 spec 实例。
 */
public record ToolSpec(String name, String description, ObjectNode inputSchema,
                       Function<ObjectNode, String> handler) {

    /** handler 入参：tools/call 的 arguments 对象（永非 null）；出参：给 agent 的文本结果。 */
    public interface ToolHandler extends Function<ObjectNode, String> {
    }
}
