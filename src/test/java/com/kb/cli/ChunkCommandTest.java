package com.kb.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.model.Chunk;
import com.kb.model.DocNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ChunkCommand 黑盒单测：@TempDir 造 doc.json(+ocr/vl jsonl) → 跑 call() → 断言 chunks.jsonl。
 * 不 mock、不依赖 Milvus/Ollama，纯文件级验证切块逻辑。
 *
 * 同时钉死三条现状行为（改动前先看这里）：
 *   1. OCR 文本 <50 字不进合并库（minChars=50），稀疏图靠 vl_results.jsonl 兜底；
 *   2. H3/H4 标题节点各自单独成块（"孤儿标题块"，纯标题无正文，约占全库 23%，检索噪音源）；
 *   3. 无描述图片不产正文，但 images 元数据保留在所在块。
 */
class ChunkCommandTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path dir;

    private File docJson;

    @BeforeEach
    void setUp() {
        docJson = dir.resolve("doc.json").toFile();
    }

    // ---- 切块层级 ----

    @Test
    @DisplayName("H3章/H4节/H5题目三层结构：H3/H4 各自单独成块，内容按 H5 切块，路径=章 > 节，id 格式稳定")
    void h3h4h5_hierarchy_cutsAtH5() throws Exception {
        writeDoc(
                node(0, "heading", 3, "第1章", null),
                node(1, "heading", 4, "1.1 节", null),
                node(2, "heading", 5, "题目A", null),
                node(3, "text", null, "内容A", null),
                node(4, "heading", 5, "题目B", null),
                node(5, "text", null, "内容B", null));

        List<Chunk> chunks = runChunk();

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
    void h3_withoutH4_sectionPathIsChapterOnly() throws Exception {
        writeDoc(
                node(0, "heading", 3, "第2章", null),
                node(1, "text", null, "无节正文", null));

        List<Chunk> chunks = runChunk();

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).sectionPath()).isEqualTo("第2章");
        assertThat(chunks.get(0).text()).contains("无节正文");
    }

    @Test
    @DisplayName("低于切块层级的标题（H1/H2）并入当前块，不触发切块")
    void lowLevelHeading_mergedNotCut() throws Exception {
        writeDoc(
                node(0, "heading", 3, "第3章", null),
                node(1, "heading", 4, "3.1 节", null),
                node(2, "heading", 2, "低层级标题", null),
                node(3, "text", null, "正文", null));

        List<Chunk> chunks = runChunk();

        // 现状：H3 孤儿块 + (H4+低层级标题+正文) 合并块
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).text()).isEqualTo("## 第3章");
        assertThat(chunks.get(1).text()).contains("## 3.1 节").contains("## 低层级标题").contains("正文");
    }

    // ---- 图片文本合并 ----

    @Test
    @DisplayName("OCR 文本 ≥50 字：描述以 [图: ...] 并入块正文，images 元数据记录路径")
    void image_withDenseOcr_merged() throws Exception {
        writeDoc(
                node(0, "heading", 3, "第4章", null),
                node(1, "heading", 4, "4.1 节", null),
                node(2, "image", null, "", "images/img_00001_a.png"),
                node(3, "text", null, "图后正文", null));
        String ocr = "图".repeat(60); // ≥50 字，进入合并库
        writeJsonl("ocr_results.jsonl",
                M.writeValueAsString(Map.of("image", "img_00001_a.png", "text", ocr)));

        List<Chunk> chunks = runChunk();

        assertThat(chunks).hasSize(2); // 第1块为 H3 孤儿块
        assertThat(chunks.get(1).text()).contains("[图: " + ocr + "]").contains("图后正文");
        assertThat(chunks.get(1).images()).contains("images/img_00001_a.png");
    }

    @Test
    @DisplayName("OCR <50 字（稀疏图）被过滤，VL 描述兜底——依赖 vl_batch 只对稀疏图跑 VL 的前置约定")
    void sparseOcr_fallsBackToVl() throws Exception {
        writeDoc(
                node(0, "heading", 3, "第5章", null),
                node(1, "heading", 4, "5.1 节", null),
                node(2, "image", null, "", "images/img_00001_b.png"),
                node(3, "text", null, "正文", null));
        writeJsonl("ocr_results.jsonl",
                M.writeValueAsString(Map.of("image", "img_00001_b.png", "text", "图".repeat(40)))); // <50 被丢
        writeJsonl("vl_results.jsonl",
                M.writeValueAsString(Map.of("image", "img_00001_b.png", "desc", "VL描述：部署拓扑")));

        List<Chunk> chunks = runChunk();

        assertThat(chunks).hasSize(2); // 第1块为 H3 孤儿块
        assertThat(chunks.get(1).text()).contains("[图: VL描述：部署拓扑]");
        assertThat(chunks.get(1).text()).doesNotContain("图".repeat(40));
    }

    @Test
    @DisplayName("无描述图片不产正文，但 images 路径保留在所在块元数据")
    void imageOnly_noDesc_keepsMetadata() throws Exception {
        writeDoc(
                node(0, "heading", 3, "第6章", null),
                node(1, "heading", 4, "6.1 节", null),
                node(2, "image", null, "", "images/img_00001_c.png"));

        List<Chunk> chunks = runChunk();

        assertThat(chunks).hasSize(2); // 第1块为 H3 孤儿块
        assertThat(chunks.get(1).text()).isEqualTo("## 6.1 节"); // 图无描述，正文只剩节标题
        assertThat(chunks.get(1).images()).contains("images/img_00001_c.png");
    }

    // ---- 块长策略 ----

    @Test
    @DisplayName("超 800 字的块不硬切（保留题目完整性，靠 embedding 8K 窗口兜底）")
    void overlongChunk_notSplit() throws Exception {
        String longText = "字".repeat(900);
        writeDoc(
                node(0, "heading", 3, "第7章", null),
                node(1, "heading", 4, "7.1 节", null),
                node(2, "heading", 5, "题目", null),
                node(3, "text", null, longText, null));

        List<Chunk> chunks = runChunk();

        assertThat(chunks).hasSize(3); // H3 孤儿块 + H4 孤儿块 + 内容块
        assertThat(chunks.get(2).text().length()).isGreaterThan(900);
    }

    // ---- helpers ----

    /** 同包直赋 picocli 的 package-private 参数字段，不走 CommandLine 装配。 */
    private List<Chunk> runChunk() throws Exception {
        ChunkCommand cmd = new ChunkCommand();
        cmd.docJson = docJson;
        cmd.call();
        return readChunks();
    }

    private List<Chunk> readChunks() throws Exception {
        List<Chunk> out = new ArrayList<>();
        try (var br = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(dir.resolve("chunks.jsonl").toFile()), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.isBlank()) out.add(M.readValue(line, Chunk.class));
            }
        }
        return out;
    }

    private void writeDoc(DocNode... nodes) throws Exception {
        M.writeValue(docJson, List.of(nodes));
    }

    private void writeJsonl(String name, String... lines) throws Exception {
        try (var w = new java.io.PrintWriter(dir.resolve(name).toFile(), "UTF-8")) {
            for (String l : lines) w.println(l);
        }
    }

    private static DocNode node(int idx, String type, Integer level, String text, String imagePath) {
        return new DocNode(idx, type, level, text, imagePath);
    }
}
