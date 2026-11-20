package com.kb.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.kb.model.Chunk;
import com.kb.model.DocNode;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

/**
 * 阶段2步骤9：doc.json(+ocr/vl结果) → chunks.jsonl（唯一数据源头）。
 *
 * 适配实际文档结构：H3=章(47) → H4=节(732) → H5/H6=题目。
 * 切块策略：H4 为主要切块点；块超 800 字再按 H5/H6 或字数细分；
 * 图片节点的 OCR/VL 文本并入所在块。
 */
@Command(name = "chunk", description = "doc.json → chunks.jsonl")
public class ChunkCommand implements Callable<Integer> {

    @Parameters(paramLabel = "DOC_JSON", description = "parse 输出的 doc.json")
    File docJson;

    static final int MAX_CHARS = 800;

    /** 实测文档正文层级：H3=章, H4=节, H5/H6=题目级 → 题目级切块，章/节做路径。 */
    static final int PATH_TOP_LEVEL = 3;
    static final int CUT_LEVEL = 5;

    @Override
    public Integer call() throws Exception {
        File dataDir = docJson.getParentFile();
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        List<DocNode> nodes = mapper.readValue(docJson,
                mapper.getTypeFactory().constructCollectionType(List.class, DocNode.class));

        // 图片描述：OCR 优先，其次 VL
        Map<String, String> imgText = ImageTextLoader.load(dataDir);

        // 按 H3/H4 路径、H5/H6 切块
        List<Chunk> chunks = new ArrayList<>();
        String chapter = "";   // H3 路径
        String section = "";   // H4 路径
        List<DocNode> bucket = new ArrayList<>(); // 当前块
        int bucketStart = 0;

        for (DocNode n : nodes) {
            if ("heading".equals(n.type()) && n.level() != null) {
                int lv = n.level();
                if (lv == PATH_TOP_LEVEL) {          // H3 新章
                    flush(chunks, bucket, chapter + (section.isEmpty() ? "" : " > " + section), bucketStart, imgText);
                    bucket = new ArrayList<>();
                    chapter = n.text();
                    section = "";
                    bucketStart = n.index();
                    bucket.add(n);
                } else if (lv == PATH_TOP_LEVEL + 1) { // H4 新节
                    flush(chunks, bucket, chapter + (section.isEmpty() ? "" : " > " + section), bucketStart, imgText);
                    bucket = new ArrayList<>();
                    section = n.text();
                    bucketStart = n.index();
                    bucket.add(n);
                } else if (lv >= CUT_LEVEL) {          // H5/H6 新题目块
                    flush(chunks, bucket, chapter + (section.isEmpty() ? "" : " > " + section), bucketStart, imgText);
                    bucket = new ArrayList<>();
                    bucketStart = n.index();
                    bucket.add(n);
                } else {
                    if (bucket.isEmpty()) bucketStart = n.index();
                    bucket.add(n);
                }
            } else {
                if (bucket.isEmpty()) bucketStart = n.index();
                bucket.add(n);
            }
        }
        flush(chunks, bucket, chapter + (section.isEmpty() ? "" : " > " + section), bucketStart, imgText);

        // 写 chunks.jsonl（行模式：禁用缩进，保证一行一JSON）
        ObjectMapper lineMapper = new ObjectMapper();
        File out = new File(dataDir, "chunks.jsonl");
        try (var w = new java.io.PrintWriter(out, "UTF-8")) {
            for (Chunk c : chunks) {
                w.println(lineMapper.writeValueAsString(c));
            }
        }
        System.out.printf("完成: %d chunks -> %s%n", chunks.size(), out.getAbsolutePath());
        long over = chunks.stream().filter(c -> c.text().length() > MAX_CHARS).count();
        System.out.printf("块长分布: >%d字 %d块, 平均 %d字%n",
                MAX_CHARS, over, chunks.stream().mapToInt(c -> c.text().length()).sum() / Math.max(chunks.size(), 1));
        return 0;
    }

    private void flush(List<Chunk> chunks, List<DocNode> bucket, String chapter,
                       int startIdx, Map<String, String> imgText) {
        if (bucket.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        List<String> imgs = new ArrayList<>();
        for (DocNode n : bucket) {
            if ("heading".equals(n.type())) {
                sb.append("## ").append(n.text()).append('\n');
            } else if ("image".equals(n.type())) {
                String desc = imgText.getOrDefault(n.imagePath() != null ? File.separator + n.imagePath().replace("/", File.separator) : "", null);
                if (desc == null && n.imagePath() != null) {
                    desc = imgText.get(n.imagePath().replaceFirst("^images/", ""));
                }
                if (desc != null && !desc.isBlank()) {
                    sb.append("[图: ").append(desc).append("]\n");
                }
                if (n.imagePath() != null) imgs.add(n.imagePath());
            } else {
                sb.append(n.text()).append('\n');
            }
        }
        String text = sb.toString().strip();
        if (text.isBlank()) return;
        String id = "c%05d_%s".formatted(chunks.size(),
                Integer.toHexString((chapter + startIdx).hashCode() & 0xFFFFFF));
        // 超长块不再硬切（保留题目完整性），仅记录；检索阶段由 embedding 8K 窗口兜底
        chunks.add(Chunk.of(id, text, chapter, startIdx, String.join(";", imgs)));
    }

    /** 加载 OCR/VL 结果，key=图片文件名。 */
    static class ImageTextLoader {
        static Map<String, String> load(File dataDir) throws Exception {
            java.util.Map<String, String> m = new java.util.HashMap<>();
            loadInto(m, new File(dataDir, "ocr_results.jsonl"), "text", 50);
            loadInto(m, new File(dataDir, "vl_results.jsonl"), "desc", 0);
            return m;
        }

        static void loadInto(Map<String, String> m, File f, String field, int minChars) throws Exception {
            if (!f.exists()) return;
            try (var br = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(f), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    try {
                        var node = new ObjectMapper().readTree(line);
                        String img = node.path("image").asText();
                        String val = node.path(field).asText("");
                        if (!img.isEmpty() && val.length() >= minChars) {
                            m.put(img, val); // VL 后加载，覆盖同 key 的低质量 OCR
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }
}
