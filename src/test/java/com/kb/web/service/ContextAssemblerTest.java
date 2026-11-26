package com.kb.web.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ContextAssembler 单测：相邻合并 / 保险丝 / 来源标注。
 * 钉行为：同文档同节连续 chunkNo 合并、跳号/跨节不合并、超限整块丢弃、[来源N] 与 used 一致。
 */
class ContextAssemblerTest {

    private final ContextAssembler assembler = new ContextAssembler(6000);

    private static SearchHit hit(String chunkId, String content, double score) {
        return SearchHit.of(chunkId, "f/1.docx", "第一节", content, score);
    }

    @Test
    @DisplayName("相邻合并：同文档同节 chunkNo 连续 → 拼接一块，score 取 max")
    void assemble_mergesAdjacentChunks() {
        List<SearchHit> ranked = List.of(
                hit("c00001_ab", "第一块内容", 0.9),
                hit("c00002_cd", "第二块内容", 0.7)); // 连续序号（相似度低也合并）

        ContextAssembler.Assembled a = assembler.assemble(ranked);

        assertThat(a.used()).hasSize(1);
        assertThat(a.used().get(0).content()).contains("第一块内容").contains("第二块内容");
        assertThat(a.used().get(0).score()).isEqualTo(0.9);
        assertThat(a.promptContext()).contains("[来源1]").doesNotContain("[来源2]");
    }

    @Test
    @DisplayName("跳号/跨节不合并：c00001+c00003 各自成块")
    void assemble_keepsNonAdjacentSeparate() {
        List<SearchHit> ranked = List.of(
                hit("c00001_ab", "块一", 0.9),
                SearchHit.of("c00003_xx", "f/1.docx", "第一节", "块三", 0.8));

        ContextAssembler.Assembled a = assembler.assemble(ranked);

        assertThat(a.used()).hasSize(2);
        assertThat(a.promptContext()).contains("[来源1]").contains("[来源2]");
    }

    @Test
    @DisplayName("不同文档/不同节不合并（groupKey 隔离）")
    void assemble_isolatesByGroupKey() {
        List<SearchHit> ranked = List.of(
                hit("c00001_ab", "甲文档块", 0.9),
                SearchHit.of("c00002_cd", "f/2.docx", "第一节", "乙文档块", 0.8));

        ContextAssembler.Assembled a = assembler.assemble(ranked);

        assertThat(a.used()).hasSize(2);
    }

    @Test
    @DisplayName("保险丝：超 max-context-chars 后续块整块丢弃，不截半块")
    void assemble_fuseDropsOverflowChunks() {
        ContextAssembler tight = new ContextAssembler(120);
        String fat = "长".repeat(80);
        List<SearchHit> ranked = List.of(hit("c00001_ab", fat, 0.9), hit("c00002_cd", fat, 0.8));

        ContextAssembler.Assembled a = tight.assemble(ranked);

        assertThat(a.used()).hasSize(1);
        assertThat(a.dropped()).isEqualTo(1);
        assertThat(a.promptContext()).contains("[来源1]").doesNotContain("[来源2]");
    }

    @Test
    @DisplayName("空输入：空 context、used 空、dropped 0")
    void assemble_emptyInput() {
        ContextAssembler.Assembled a = assembler.assemble(List.of());

        assertThat(a.promptContext()).isEmpty();
        assertThat(a.used()).isEmpty();
        assertThat(a.dropped()).isZero();
    }

    @Test
    @DisplayName("chunkId 缺失/畸形：chunkNo=-1 视为不可合并，不炸")
    void assemble_badChunkId_notMerged() {
        List<SearchHit> ranked = List.of(
                SearchHit.of(null, "f/1.docx", "第一节", "无ID块", 0.9),
                hit("c00001_ab", "正常块", 0.8));

        ContextAssembler.Assembled a = assembler.assemble(ranked);

        assertThat(a.used()).hasSize(2); // 不合并也不抛
    }
}
