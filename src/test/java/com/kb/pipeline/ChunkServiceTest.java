package com.kb.pipeline;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ChunkService 单测：纯内存 DocNode 列表 → Chunk 断言，无文件/无容器依赖。
 * 行为迁移自 ChunkCommandTest（picocli 时代黑盒钉子，随 service 化重建）。
 *
 * 同时钉死三条现状行为（改动前先看这里）：
 *   1. OCR 文本 <50 字不进合并库（OCR_MIN_CHARS），稀疏图靠 VL 描述兜底；
 *   2. H3/H4 标题节点各自单独成块（"孤儿标题块"，纯标题无正文，检索噪音源）；
 *   3. 无描述图片不产正文，但 images 元数据保留在所在块。
 */
class ChunkServiceTest {

    private final ChunkService service = new ChunkService(ChunkService.DEFAULT_EMBED_HARD_LIMIT);

    // ---- 切块层级 ----

    @Test
    @DisplayName("H3章/H4节/H5题目三层结构：H3/H4 各自单独成块，内容按 H5 切块，路径=章 > 节，id 格式稳定")
    void h3h4h5_hierarchy_cutsAtH5() {
        List<Chunk> chunks = service.chunk(List.of(
                node(0, "heading", 3, "第1章", null),
                node(1, "heading", 4, "1.1 节", null),
                node(2, "heading", 5, "题目A", null),
                node(3, "text", null, "内容A", null),
                node(4, "heading", 5, "题目B", null),
                node(5, "text", null, "内容B", null)));

        // 现状：H3、H4 标题各自成孤儿块（下一层级到来时刷出只含标题的 bucket）
        assertThat(chunks).hasSize(4);
        assertThat(chunks.get(0).text()).isEqualTo("## 第1章");
        assertThat(chunks.get(0).sectionPath()).isEqualTo("第1章");
        assertThat(chunks.get(1).text()).isEqualTo("## 1.1 节");
        assertThat(chunks.get(1).sectionPath()).isEqualTo("第1章 > 1.1 节");
        // 内容块按 H5 切
        assertThat(chunks.get(2).text()).contains("## 题目A").contains("内容A");
        assertThat(chunks.get(2).sectionPath()).isEqualTo("第1章 > 1.1 节");
        assertThat(chunks.get(3).text()).contains("## 题目B").contains("内容B");
        assertThat(chunks).allMatch(c -> c.id().matches("^c\\d{5}_[0-9a-f]{1,6}$"));
    }

    @Test
    @DisplayName("H3 后无 H4：section_path 只含章名，不带 ' > ' 尾巴")
    void h3_withoutH4_sectionPathIsChapterOnly() {
        List<Chunk> chunks = service.chunk(List.of(
                node(0, "heading", 3, "第2章", null),
                node(1, "text", null, "无节正文", null)));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).sectionPath()).isEqualTo("第2章");
        assertThat(chunks.get(0).text()).contains("无节正文");
    }

    @Test
    @DisplayName("低于切块层级的标题（H1/H2）并入当前块，不触发切块")
    void lowLevelHeading_mergedNotCut() {
        List<Chunk> chunks = service.chunk(List.of(
                node(0, "heading", 3, "第3章", null),
                node(1, "heading", 4, "3.1 节", null),
                node(2, "heading", 2, "低层级标题", null),
                node(3, "text", null, "正文", null)));

        // 现状：H3 孤儿块 + (H4+低层级标题+正文) 合并块
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).isEqualTo("## 第3章");
        assertThat(chunks.get(1).text()).contains("## 3.1 节").contains("## 低层级标题").contains("正文");
    }

    // ---- 图片文本合并 ----

    @Test
    @DisplayName("OCR 文本 ≥50 字：描述以 [图: ...] 并入块正文，images 元数据记录路径")
    void image_withDenseOcr_merged() {
        String ocr = "图".repeat(60); // ≥ OCR_MIN_CHARS，进入合并库
        List<Chunk> chunks = service.chunk(
                List.of(
                        node(0, "heading", 3, "第4章", null),
                        node(1, "heading", 4, "4.1 节", null),
                        node(2, "image", null, "", "images/img_00001_a.png"),
                        node(3, "text", null, "图后正文", null)),
                Map.of("images/img_00001_a.png", ocr));

        assertThat(chunks).hasSize(2); // 第1块为 H3 孤儿块
        assertThat(chunks.get(1).text()).contains("[图: " + ocr + "]").contains("图后正文");
        assertThat(chunks.get(1).images()).contains("images/img_00001_a.png");
    }

    @Test
    @DisplayName("OCR <50 字（稀疏图）被过滤，VL 描述兜底覆盖")
    void sparseOcr_fallsBackToVl() {
        String sparse = "图".repeat(40); // < OCR_MIN_CHARS
        Map<String, String> merged = service.mergeImageText(
                Map.of("img_b.png", sparse),
                Map.of("img_b.png", "VL描述：部署拓扑"));

        assertThat(merged).containsOnlyKeys("img_b.png").containsValue("VL描述：部署拓扑");
        assertThat(merged.get("img_b.png")).doesNotContain(sparse);

        List<Chunk> chunks = service.chunk(
                List.of(
                        node(0, "heading", 3, "第5章", null),
                        node(1, "heading", 4, "5.1 节", null),
                        node(2, "image", null, "", "images/img_00001_b.png"),
                        node(3, "text", null, "正文", null)),
                Map.of("images/img_00001_b.png", "VL描述：部署拓扑"));

        assertThat(chunks).hasSize(2); // 第1块为 H3 孤儿块
        assertThat(chunks.get(1).text()).contains("[图: VL描述：部署拓扑]");
        assertThat(chunks.get(1).text()).doesNotContain(sparse);
    }

    @Test
    @DisplayName("无描述图片不产正文，但 images 路径保留在所在块元数据")
    void imageOnly_noDesc_keepsMetadata() {
        List<Chunk> chunks = service.chunk(List.of(
                node(0, "heading", 3, "第6章", null),
                node(1, "heading", 4, "6.1 节", null),
                node(2, "image", null, "", "images/img_00001_c.png")));

        assertThat(chunks).hasSize(2); // 第1块为 H3 孤儿块
        assertThat(chunks.get(1).text()).isEqualTo("## 6.1 节"); // 图无描述，正文只剩节标题
        assertThat(chunks.get(1).images()).contains("images/img_00001_c.png");
    }

    // ---- 块长策略 ----

    @Test
    @DisplayName("超 800 字的块不按目标粒度硬切（嵌入硬上限 1700 内保留题目完整性）")
    void overlongChunk_notSplit() {
        String longText = "字".repeat(900);
        List<Chunk> chunks = service.chunk(List.of(
                node(0, "heading", 3, "第7章", null),
                node(1, "heading", 4, "7.1 节", null),
                node(2, "heading", 5, "题目", null),
                node(3, "text", null, longText, null)));

        assertThat(chunks).hasSize(3); // H3 孤儿块 + H4 孤儿块 + 内容块
        assertThat(chunks.get(2).text().length()).isGreaterThan(900);
    }

    @Test
    @DisplayName("超硬上限（1700 字符）的桶 flush 时按节点粒度强制拆分：子块 id 带 -sN 后缀、不产超限块、路径保留")
    void overHardLimitBucket_splitByNodes() {
        List<DocNode> nodes = new ArrayList<>(List.of(
                node(0, "heading", 3, "第8章", null),
                node(1, "heading", 4, "8.1 节", null),
                node(2, "heading", 5, "长题目", null)));
        int idx = 3;
        for (int i = 0; i < 30; i++) {
            nodes.add(node(idx++, "text", null, "段" + i + "：" + "字".repeat(300), null));
        }

        List<Chunk> chunks = service.chunk(nodes);

        // 每段估长 ~311（303 字 + 8），上限 1700 → 首片含题目+5 段、余片各 5 段 → 30 段拆 6 片
        assertThat(chunks).hasSize(8); // H3 孤儿 + H4 孤儿 + 6 个拆分块
        assertThat(chunks.get(2).id()).endsWith("-s1");
        assertThat(chunks.get(7).id()).endsWith("-s6");
        assertThat(chunks).allSatisfy(c -> {
            if (c.id().contains("-s")) {
                assertThat(c.text().length()).isLessThanOrEqualTo(ChunkService.DEFAULT_EMBED_HARD_LIMIT);
                assertThat(c.sectionPath()).isEqualTo("第8章 > 8.1 节");
            }
        });
        assertThat(chunks.get(2).text()).startsWith("## 长题目"); // 题目并入首片，不落单
    }

    @Test
    @DisplayName("单个超长文本节点（无标题长文/超长表格）按行聚合二次切，题目并入首片，不产超限块")
    void singleGiantNode_splitByLines() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            lines.add("行" + i + "：" + "内".repeat(200));
        }
        List<Chunk> chunks = service.chunk(List.of(
                node(0, "heading", 3, "第9章", null),
                node(1, "heading", 4, "9.1 节", null),
                node(2, "heading", 5, "长节", null),
                node(3, "text", null, String.join("\n", lines), null)));

        // 每行估长 ~205（~204 字 + 1），上限 1700 → 每 8 行一片 → 40 行拆 5 片
        assertThat(chunks).hasSize(7); // H3 孤儿 + H4 孤儿 + 5 个拆分块
        assertThat(chunks.get(2).id()).endsWith("-s1");
        assertThat(chunks.get(6).id()).endsWith("-s5");
        // 题目并入首片，不落单成孤儿块
        assertThat(chunks.get(2).text()).startsWith("## 长节");
        assertThat(chunks).allSatisfy(c -> {
            if (c.id().contains("-s")) {
                assertThat(c.text().length()).isLessThanOrEqualTo(ChunkService.DEFAULT_EMBED_HARD_LIMIT);
            }
        });
    }

    private static DocNode node(int idx, String type, Integer level, String text, String imagePath) {
        return new DocNode(idx, type, level, text, imagePath);
    }
}
