package com.kb.pipeline;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.poi.util.Units;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ParseService 单测：测试内用 POI 现造 docx（内存字节数组），断言 DocNode 结构与图片抽取。
 * 不依赖真实文件与 minio。
 */
class ParseServiceTest {

    private final ParseService service = new ParseService();

    @Test
    @DisplayName("标题样式识别层级、正文成 text 节点、顺序保持")
    void parse_headingsAndText_ordered() throws Exception {
        byte[] docx = buildDoc(doc -> {
            heading(doc, "Heading2", "第一章 总则");
            para(doc, "正文段落一");
            heading(doc, "heading 3", "1.1 节"); // 小写+空格形态
            para(doc, "正文段落二");
        });

        ParseService.ParseResult result = service.parse(stream(docx), "手册.docx");

        assertThat(result.nodes()).containsExactly(
                new DocNode(0, "heading", 2, "第一章 总则", null),
                new DocNode(1, "text", null, "正文段落一", null),
                new DocNode(2, "heading", 3, "1.1 节", null),
                new DocNode(3, "text", null, "正文段落二", null));
        assertThat(result.images()).isEmpty();
    }

    @Test
    @DisplayName("WPS 形态样式 id（-1）与标题名（标题3）都能识别层级")
    void parse_wpsStyleForms_recognized() throws Exception {
        byte[] docx = buildDoc(doc -> {
            heading(doc, "-1", "WPS一级");
            heading(doc, "标题3", "WPS三级");
        });

        List<DocNode> nodes = service.parse(stream(docx), "wps.docx").nodes();

        assertThat(nodes.get(0).type()).isEqualTo("heading");
        assertThat(nodes.get(0).level()).isEqualTo(1);
        assertThat(nodes.get(1).level()).isEqualTo(3);
    }

    @Test
    @DisplayName("表格压平为 [表格] 文本节点，单元格管道分隔")
    void parse_table_flattenedToText() throws Exception {
        byte[] docx = buildDoc(doc -> {
            XWPFTable table = doc.createTable(1, 2);
            XWPFTableRow row = table.getRow(0);
            row.getCell(0).setText("名称");
            row.getCell(1).setText("值");
        });

        List<DocNode> nodes = service.parse(stream(docx), "t.docx").nodes();

        assertThat(nodes).hasSize(1);
        assertThat(nodes.get(0).type()).isEqualTo("text");
        assertThat(nodes.get(0).text()).isEqualTo("[表格]\n名称 | 值\n");
    }

    @Test
    @DisplayName("图片按位置抽取：image 节点带路径、二进制进 images 映射")
    void parse_images_extracted() throws Exception {
        byte[] pic = new byte[]{1, 2, 3}; // addPicture 只存字节不解码
        byte[] docx = buildDoc(doc -> {
            para(doc, "图前文字");
            XWPFParagraph p = doc.createParagraph();
            XWPFRun run = p.createRun();
            run.addPicture(new ByteArrayInputStream(pic),
                    org.apache.poi.xwpf.usermodel.Document.PICTURE_TYPE_PNG,
                    "部署图.png", Units.toEMU(10), Units.toEMU(10));
        });

        ParseService.ParseResult result = service.parse(stream(docx), "t.docx");

        assertThat(result.nodes()).hasSize(2);
        assertThat(result.nodes().get(1).type()).isEqualTo("image");
        String imagePath = result.nodes().get(1).imagePath();
        assertThat(imagePath).startsWith("images/img_00000_").endsWith(".png");
        assertThat(result.images()).containsEntry(imagePath, pic);
    }

    @Test
    @DisplayName("非 docx 文件名：IllegalArgumentException 快速失败")
    void parse_nonDocx_throwsIllegalArgument() {
        assertThatThrownBy(() -> service.parse(stream(new byte[0]), "scan.pdf"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅支持 .docx");
    }

    // ---- helpers：内存现造 docx ----

    @FunctionalInterface
    interface DocBuilder {
        void build(XWPFDocument doc) throws Exception;
    }

    private static byte[] buildDoc(DocBuilder builder) throws Exception {
        XWPFDocument doc = new XWPFDocument();
        builder.build(doc);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        doc.write(bos);
        return bos.toByteArray();
    }

    private static void heading(XWPFDocument doc, String styleId, String text) {
        XWPFParagraph p = doc.createParagraph();
        p.setStyle(styleId);
        p.createRun().setText(text);
    }

    private static void para(XWPFDocument doc, String text) {
        doc.createParagraph().createRun().setText(text);
    }

    private static InputStream stream(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }
}
