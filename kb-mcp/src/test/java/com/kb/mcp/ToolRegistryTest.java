package com.kb.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 注册表测试：重名拒绝、查找、声明序列化。 */
class ToolRegistryTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private ToolSpec spec(String name) {
        return new ToolSpec(name, "d", mapper.createObjectNode(), args -> "ok");
    }

    @Test
    @DisplayName("重名注册 fail-fast")
    void duplicateNames_rejected() {
        assertThatThrownBy(() -> new ToolRegistry(List.of(spec("a"), spec("a"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("工具重名");
    }

    @Test
    @DisplayName("find：命中返回 spec，未命中返回 null")
    void find_hitAndMiss() {
        ToolRegistry reg = new ToolRegistry(List.of(spec("search_kb")));
        assertThat(reg.find("search_kb")).isNotNull();
        assertThat(reg.find("nope")).isNull();
        assertThat(reg.findOptional("nope")).isEmpty();
        assertThat(reg.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("toToolListJson：声明按注册序序列化")
    void toolList_serialized() {
        ToolRegistry reg = new ToolRegistry(List.of(spec("b"), spec("a")));
        ArrayNode out = mapper.createArrayNode();
        reg.toToolListJson(mapper, out);
        JsonNode tools = (JsonNode) out;
        assertThat(tools.size()).isEqualTo(2);
        assertThat(tools.get(0).path("name").asText()).isEqualTo("b");
        assertThat(tools.get(1).path("name").asText()).isEqualTo("a");
        assertThat(tools.get(0).has("inputSchema")).isTrue();
    }

    @Test
    @DisplayName("KbToolSpecs.create：两个工具，schema 含 query required 与 top_k 约束")
    void kbToolSpecs_schemaShape() {
        HitFormatter formatter = new HitFormatter();
        KbSearchClient client = new KbSearchClient("http://h", uri -> "[]");
        List<ToolSpec> specs = KbToolSpecs.create(client, formatter);

        assertThat(specs).extracting(ToolSpec::name).containsExactly("search_kb", "ask_kb");
        ObjectNode schema = specs.get(0).inputSchema();
        assertThat(schema.path("required").toString()).contains("query");
        assertThat(schema.path("properties").has("top_k")).isTrue();
        assertThat(schema.path("properties").path("top_k").path("minimum").asInt()).isEqualTo(1);
    }
}
