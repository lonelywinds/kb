package com.kb.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.kb.model.DocNode;
import org.apache.poi.xwpf.usermodel.*;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 阶段1步骤5：docx → 结构化 JSON + 图片目录。
 *
 * 实现：POI 遍历 XWPFDocument 的 body element（段落/表格），
 * 按文档顺序输出 DocNode；标题层级从段落样式识别（WPS 导出样式 id
 * 同时存在 "HeadingN" 和 "N" 两种形态）；图片按出现位置抽取保存。
 */
@Command(name = "parse", description = "docx → 结构化 JSON（段落+层级+图片）")
public class ParseCommand implements Callable<Integer> {

    @Parameters(paramLabel = "DOCX", description = "输入的 docx 文件")
    File docx;

    private static final Pattern HEADING = Pattern.compile("^(?:(?:heading|标题)\\s*|-)?(\\d)$", Pattern.CASE_INSENSITIVE);

    @Override
    public Integer call() throws Exception {
        File outDir = docx.getParentFile();
        File imagesDir = new File(outDir, "images");
        imagesDir.mkdirs();

        List<DocNode> nodes = new ArrayList<>();
        int idx = 0;
        int imgCount = 0;

        System.out.println("解析 " + docx + " ...");
        // 本文档含 1692 个 zip 条目(1678图)，超过 POI 防 zip 炸弹默认上限 1000，合法文档放行
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxFileCount(20000);
        try (XWPFDocument doc = new XWPFDocument(new java.io.FileInputStream(docx))) {

            // 样式id → 层级缓存
            for (IBodyElement el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph p) {
                    Integer level = headingLevel(doc, p);
                    String text = p.getText();
                    boolean hasImage = p.getRuns().stream()
                            .flatMap(r -> r.getEmbeddedPictures().stream()).findFirst().isPresent();

                    if (hasImage) {
                        for (XWPFRun run : p.getRuns()) {
                            for (XWPFPicture pic : run.getEmbeddedPictures()) {
                                XWPFPictureData pd = pic.getPictureData();
                                String name = String.format("img_%05d_%s", imgCount,
                                        sanitize(pd.getFileName() != null ? pd.getFileName() : "img"));
                                File f = new File(imagesDir, name);
                                try (OutputStream os = new FileOutputStream(f)) {
                                    os.write(pd.getData());
                                }
                                nodes.add(new DocNode(idx++, "image", null,
                                        "", "images/" + name));
                                imgCount++;
                            }
                        }
                        // 图片段落若同时带文字，追加文字节点
                        if (text != null && !text.isBlank()) {
                            nodes.add(new DocNode(idx++, "text", null, text.strip(), null));
                        }
                    } else if (level != null) {
                        if (text != null && !text.isBlank()) {
                            nodes.add(new DocNode(idx++, "heading", level, text.strip(), null));
                        }
                    } else {
                        if (text != null && !text.isBlank()) {
                            nodes.add(new DocNode(idx++, "text", null, text.strip(), null));
                        }
                    }
                } else if (el instanceof XWPFTable table) {
                    // 表格转为管道分隔文本，保持顺序
                    StringBuilder sb = new StringBuilder();
                    for (XWPFTableRow row : table.getRows()) {
                        List<String> cells = new ArrayList<>();
                        for (XWPFTableCell c : row.getTableCells()) {
                            cells.add(c.getText().strip());
                        }
                        sb.append(String.join(" | ", cells)).append('\n');
                    }
                    nodes.add(new DocNode(idx++, "text", null, "[表格]\n" + sb, null));
                }
            }
        }

        File json = new File(outDir, "doc.json");
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        mapper.writeValue(json, nodes);

        long headings = nodes.stream().filter(n -> "heading".equals(n.type())).count();
        long texts = nodes.stream().filter(n -> "text".equals(n.type())).count();
        System.out.printf("完成: %d 节点 (标题 %d, 正文 %d, 图片 %d)%n",
                nodes.size(), headings, texts, imgCount);
        System.out.println("输出: " + json.getAbsolutePath());
        return 0;
    }

    private Integer headingLevel(XWPFDocument doc, XWPFParagraph p) {
        String styleId = p.getStyleID();
        if (styleId == null) return null;
        Matcher m = HEADING.matcher(styleId.trim());
        if (m.matches()) return Integer.valueOf(m.group(1));
        // 通过样式表解析样式名（如 "heading 1"/"标题 1"）
        try {
            XWPFStyle s = doc.getStyles().getStyle(styleId);
            if (s != null && s.getName() != null) {
                Matcher m2 = HEADING.matcher(s.getName().trim());
                if (m2.matches()) return Integer.valueOf(m2.group(1));
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String sanitize(String name) {
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
