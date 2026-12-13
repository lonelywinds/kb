package com.kb.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 格式化层测试：截断、空命中、异常结构。 */
class HitFormatterTest {

    private final HitFormatter formatter = new HitFormatter();

    @Test
    @DisplayName("formatHits：定位行 + 正文，含 score/fileId/sectionPath/chunkId")
    void formatHits_multiHits() {
        String json = """
                [
                  {"chunkId":"c00042_ab","fileId":"doc1","sectionPath":"一、总则","content":"第一条内容","score":0.834},
                  {"chunkId":"c00043_cd","fileId":"doc1","sectionPath":"一、总则","content":"第二条内容","score":0.712}
                ]
                """;
        String out = formatter.formatHits(json);
        assertThat(out).contains("kb 命中 2 条");
        assertThat(out).contains("[1] score=0.834 doc1 § 一、总则 (c00042_ab)");
        assertThat(out).contains("第一条内容");
        assertThat(out).contains("[2] score=0.712");
    }

    @Test
    @DisplayName("formatHits：正文超限截断到 800 字符并加省略号")
    void formatHits_truncatesLongContent() {
        String longText = "长".repeat(1000);
        String json = "[{\"chunkId\":\"c00001_x\",\"fileId\":\"d\",\"sectionPath\":\"s\",\"content\":\""
                + longText + "\",\"score\":0.9}]";
        String out = formatter.formatHits(json);
        assertThat(out).contains("长".repeat(HitFormatter.MAX_CONTENT_CHARS) + "…");
        assertThat(out).doesNotContain("长".repeat(HitFormatter.MAX_CONTENT_CHARS + 1));
    }

    @Test
    @DisplayName("formatHits：空数组给出可行动的提示文本")
    void formatHits_emptyArray_actionableHint() {
        assertThat(formatter.formatHits("[]")).contains("kb 无命中");
    }

    @Test
    @DisplayName("formatHits：非数组/非 JSON 抛 McpToolException")
    void formatHits_badInput_throws() {
        assertThatThrownBy(() -> formatter.formatHits("{\"unexpected\":1}"))
                .isInstanceOf(McpToolException.class)
                .hasMessageContaining("非预期结构");
        assertThatThrownBy(() -> formatter.formatHits("not-json"))
                .isInstanceOf(McpToolException.class)
                .hasMessageContaining("非 JSON");
    }

    @Test
    @DisplayName("formatAnswer：answer 全文 + sources 溯源行")
    void formatAnswer_withSources() {
        String json = """
                {"question":"q","answer":"答案是 A。",
                 "sources":[{"chunkId":"c00001_x","fileId":"d","sectionPath":"s","content":"c","score":0.82}]}
                """;
        String out = formatter.formatAnswer(json);
        assertThat(out).startsWith("答案是 A。");
        assertThat(out).contains("--- sources ---");
        assertThat(out).contains("[c00001_x] d § s score=0.820");
    }

    @Test
    @DisplayName("formatAnswer：无 sources 时只有答案无溯源段")
    void formatAnswer_noSources() {
        String out = formatter.formatAnswer("{\"question\":\"q\",\"answer\":\"ans\",\"sources\":[]}");
        assertThat(out).isEqualTo("ans");
    }

    @Test
    @DisplayName("formatAnswer：缺 answer 字段抛 McpToolException")
    void formatAnswer_missingAnswer_throws() {
        assertThatThrownBy(() -> formatter.formatAnswer("{\"question\":\"q\"}"))
                .isInstanceOf(McpToolException.class);
    }
}
