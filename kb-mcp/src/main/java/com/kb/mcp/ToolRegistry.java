package com.kb.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 工具注册表：tools/list 的唯一真相源；重名注册直接拒绝（fail-fast）。 */
public final class ToolRegistry {

    private final Map<String, ToolSpec> tools = new LinkedHashMap<>();

    public ToolRegistry(List<ToolSpec> specs) {
        for (ToolSpec spec : specs) {
            if (tools.putIfAbsent(spec.name(), spec) != null) {
                throw new IllegalStateException("工具重名: " + spec.name());
            }
        }
    }

    public Optional<ToolSpec> findOptional(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /** 供协议层使用：null 表示未知工具（由调用方转 -32602）。 */
    ToolSpec find(String name) {
        return tools.get(name);
    }

    public int size() {
        return tools.size();
    }

    /** 序列化为 tools/list 的 tools 数组内容。 */
    void toToolListJson(ObjectMapper mapper, ArrayNode out) {
        for (ToolSpec spec : tools.values()) {
            ObjectNode t = out.addObject();
            t.put("name", spec.name());
            t.put("description", spec.description());
            t.set("inputSchema", spec.inputSchema());
        }
    }
}
