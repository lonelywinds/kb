package com.kb.pipeline;

import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFPicture;
import org.apache.poi.xwpf.usermodel.XWPFPictureData;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * parse：docx 文件流 → 结构化 {@link DocNode} 序列 + 图片二进制。
 *
 * POI 按文档顺序遍历 body elements（段落/表格）；标题层级取自段落样式 id/样式名
 * （兼容 WPS 导出的 "Heading1"/"标题1"/"-1" 等形态）；图片按出现位置抽出，路径 key
 * 与 DocNode.imagePath 一致，二进制交调用方决定去向（如转存 MinIO）；表格压平为
 * 管道分隔文本节点。仅支持 .docx（pdf/txt 等接入时按类型分流）。
 */
@Service
public class ParseService {

    /** 抽出图片的虚拟目录前缀（DocNode.imagePath 与 MinIO 旁挂描述的 key 共用此约定）。 */
    public static final String IMAGE_DIR = "images/";

    /** 样式 id/名 → 标题层级 1-6。 */
    private static final Pattern HEADING =
            Pattern.compile("^(?:(?:heading|标题)\\s*|-)?([1-6])$", Pattern.CASE_INSENSITIVE);

    /**
     * POI 防_zip炸弹_默认上限 1000 条目：真实长文档（图多的 docx 一图一 zip 条目）会被误杀，
     * 放宽到 2 万（POI 全局静态项，对本应用无副作用——我们只解析用户上传的文档）。
     */
    private static final int MAX_ZIP_ENTRIES = 20_000;

    /** parse 产物：结构化节点 + 抽出的图片（key=DocNode.imagePath 一致）。 */
    public record ParseResult(List<DocNode> nodes, Map<String, byte[]> images) {
    }

    public ParseResult parse(InputStream in, String filename) {
        if (filename == null || !filename.toLowerCase().endsWith(".docx")) {
            throw new IllegalArgumentException("parse 仅支持 .docx，收到: " + filename);
        }
        ZipSecureFile.setMaxFileCount(MAX_ZIP_ENTRIES);
        List<DocNode> nodes = new ArrayList<>();
        Map<String, byte[]> images = new LinkedHashMap<>();
        int idx = 0;
        int imgCount = 0;
        try (XWPFDocument doc = new XWPFDocument(in)) {
            for (IBodyElement el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph p) {
                    String text = p.getText();
                    List<XWPFPicture> pics = p.getRuns().stream()
                            .flatMap(r -> r.getEmbeddedPictures().stream()).toList();
                    if (!pics.isEmpty()) {
                        for (XWPFPicture pic : pics) {
                            XWPFPictureData pd = pic.getPictureData();
                            String name = IMAGE_DIR + String.format("img_%05d_%s", imgCount++,
                                    sanitize(pd.getFileName() != null ? pd.getFileName() : "img"));
                            images.put(name, pd.getData());
                            nodes.add(new DocNode(idx++, "image", null, "", name));
                        }
                        if (notBlank(text)) { // 图片段落同时带文字时，文字单独成节点
                            nodes.add(new DocNode(idx++, "text", null, text.strip(), null));
                        }
                    } else if (notBlank(text)) {
                        Integer level = headingLevel(doc, p);
                        String stripped = text.strip();
                        if (level != null) {
                            nodes.add(new DocNode(idx++, "heading", level, stripped, null));
                        } else {
                            nodes.add(new DocNode(idx++, "text", null, stripped, null));
                        }
                    }
                } else if (el instanceof XWPFTable table) {
                    nodes.add(new DocNode(idx++, "text", null, flatten(table), null));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("docx 解析失败: " + filename + ": " + e.getMessage(), e);
        }
        return new ParseResult(List.copyOf(nodes), Map.copyOf(images));
    }

    /** 标题层级：先看段落样式 id，再查样式表里的样式名。 */
    private Integer headingLevel(XWPFDocument doc, XWPFParagraph p) {
        Integer lv = matchHeading(p.getStyleID());
        if (lv != null) return lv;
        try {
            XWPFStyle s = doc.getStyles().getStyle(p.getStyleID());
            return s == null ? null : matchHeading(s.getName());
        } catch (Exception e) {
            return null; // 样式表缺损坏段落：按正文处理
        }
    }

    private Integer matchHeading(String s) {
        if (s == null) return null;
        var m = HEADING.matcher(s.trim());
        return m.matches() ? Integer.valueOf(m.group(1)) : null;
    }

    /** 表格 → "[表格]\n" + 行管道分隔文本（检索友好、保持顺序）。 */
    private static String flatten(XWPFTable table) {
        StringBuilder sb = new StringBuilder("[表格]\n");
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell c : row.getTableCells()) {
                cells.add(c.getText().strip());
            }
            sb.append(String.join(" | ", cells)).append('\n');
        }
        return sb.toString();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String sanitize(String name) {
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
