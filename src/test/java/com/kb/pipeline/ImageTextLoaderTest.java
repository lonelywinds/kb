package com.kb.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ImageTextLoader 行为钉子（纯 jsonl 解析器，无 IO——数据源由调用方从 MinIO 取流）：
 * 1. ocr/vl 分别读 text/desc 字段，key 补 images/ 前缀（对齐 DocNode.imagePath）
 * 2. 坏行跳过不炸（2026-11-25 DLT 回灌混垃圾行的教训直接落成防线）
 * 3. null 流 / 空流 → 空记录（无旁挂是常态，不该挡入库）
 * 4. 字段不全的行跳过
 */
class ImageTextLoaderTest {

    private final ImageTextLoader loader = new ImageTextLoader(new ObjectMapper());

    private ByteArrayInputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("jsonl 解析：ocr/vl 分别读 text/desc 字段，key 补 images/ 前缀")
    void parse_readsBothStreamsAndPrefixesKeys() {
        var texts = loader.parse(
                stream("{\"image\":\"img_00000_a.png\",\"chars\":60,\"text\":\"OCR 识别文本\"}\n"
                        + "{\"image\":\"img_00001_b.png\",\"chars\":30,\"text\":\"碎文本\"}\n"),
                stream("{\"image\":\"img_00002_c.png\",\"desc\":\"VL 语义描述\"}\n"));

        assertThat(texts.ocr()).containsOnlyKeys("images/img_00000_a.png", "images/img_00001_b.png")
                .containsEntry("images/img_00000_a.png", "OCR 识别文本");
        assertThat(texts.vl()).containsOnlyKeys("images/img_00002_c.png")
                .containsEntry("images/img_00002_c.png", "VL 语义描述");
    }

    @Test
    @DisplayName("坏行（非 JSON）跳过不炸，合法行保留")
    void parse_skipsMalformedLines() {
        var texts = loader.parse(
                stream("TimeoutException: connection reset by peer\n"
                        + "{\"image\":\"img_00000_a.png\",\"text\":\"合法行\"}\n"),
                null);

        assertThat(texts.ocr()).containsOnlyKeys("images/img_00000_a.png");
        assertThat(texts.vl()).isEmpty();
    }

    @Test
    @DisplayName("null 流 → 空记录，不抛异常")
    void parse_nullStreamsReturnEmpty() {
        var texts = loader.parse(null, null);

        assertThat(texts.ocr()).isEmpty();
        assertThat(texts.vl()).isEmpty();
    }

    @Test
    @DisplayName("空行与字段不全的行跳过")
    void parse_skipsBlankAndIncompleteLines() {
        var texts = loader.parse(null,
                stream("\n{\"image\":\"img_00009_x.png\"}\n"
                        + "{\"image\":\"img_00010_y.png\",\"desc\":\"完整描述\"}\n"));

        assertThat(texts.vl()).containsOnlyKeys("images/img_00010_y.png");
    }

    @Test
    @DisplayName("流读不了（抛 IOException）→ 显式失败，不静默吞")
    void parse_unreadableStreamThrows() {
        var broken = new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
                throw new java.io.IOException("boom");
            }
        };

        assertThatThrownBy(() -> loader.parse(broken, null))
                .isInstanceOf(IllegalStateException.class);
    }
}
