package com.kb.pipeline;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MagicBytes 行为钉子：8 格式正例矩阵 / 确定性负例（空、短、垃圾、伪装）/ describe 输出格式。
 * 这是 VL 调用前的第一道闸（B 类即刻终态），误判方向=错杀好图，判定规则必须钉死。
 */
class MagicBytesTest {

    private static final byte[] PNG_OK = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 1, 2, 3};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 1, 2, 3, 4, 5, 6, 7};
    private static final byte[] GIF87 = "GIF87a".getBytes();
    private static final byte[] GIF89 = "GIF89a".getBytes();
    private static final byte[] BMP = {'B', 'M', 0, 1, 2, 3, 4, 5, 6, 7, 8, 9};

    @ParameterizedTest
    @ValueSource(strings = {"PNG_OK", "JPEG", "GIF87", "GIF89", "BMP"})
    @DisplayName("常见内嵌图格式正例")
    void formats_positive(String which) {
        byte[] b = switch (which) {
            case "PNG_OK" -> PNG_OK;
            case "JPEG" -> JPEG;
            case "GIF87" -> pad(GIF87);
            case "GIF89" -> pad(GIF89);
            case "BMP" -> BMP;
            default -> throw new IllegalStateException(which);
        };
        assertThat(MagicBytes.isImage(b)).isTrue();
    }

    private static byte[] pad(byte[] head) {
        byte[] b = new byte[16];
        System.arraycopy(head, 0, b, 0, head.length);
        return b;
    }

    @Test
    @DisplayName("WEBP：RIFF 头 + 偏移 8 的 WEBP 标记")
    void webp_positive() {
        byte[] b = new byte[12];
        System.arraycopy("RIFF".getBytes(), 0, b, 0, 4);
        System.arraycopy("WEBP".getBytes(), 0, b, 8, 4);
        assertThat(MagicBytes.isImage(b)).isTrue();
    }

    @Test
    @DisplayName("RIFF 但非 WEBP（AVI/WAV 伪装）拒绝")
    void riff_notWebp_rejected() {
        byte[] b = new byte[12];
        System.arraycopy("RIFF".getBytes(), 0, b, 0, 4);
        System.arraycopy("ACON".getBytes(), 0, b, 8, 4);
        assertThat(MagicBytes.isImage(b)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"II", "MM"})
    @DisplayName("TIFF 小端/大端正例")
    void tiff_bothEndians(String which) {
        byte[] b = which.equals("II")
                ? new byte[]{'I', 'I', 0x2A, 0x00, 0, 0, 0, 0, 0, 0, 0, 0}
                : new byte[]{'M', 'M', 0x00, 0x2A, 0, 0, 0, 0, 0, 0, 0, 0};
        assertThat(MagicBytes.isImage(b)).isTrue();
    }

    @Test
    @DisplayName("确定性负例：null/空数组/短于 12 字节/纯文本")
    void negative_cases() {
        assertThat(MagicBytes.isImage(null)).isFalse();
        assertThat(MagicBytes.isImage(new byte[0])).isFalse();
        assertThat(MagicBytes.isImage("short".getBytes())).isFalse();
        assertThat(MagicBytes.isImage("this is a text payload!!".getBytes())).isFalse();
    }

    @Test
    @DisplayName("边界：恰好 12 字节的垃圾拒绝、11 字节的 PNG magic 也拒绝（长度硬门槛）")
    void length_boundaries() {
        assertThat(MagicBytes.isImage(new byte[12])).isFalse(); // 恰好 12 全零
        assertThat(MagicBytes.isImage(
                java.util.Arrays.copyOf(PNG_OK, 11))).isFalse(); // 11 字节 PNG 头
        assertThat(MagicBytes.isImage(PNG_OK)).isTrue();       // 12 字节放行
    }

    @Test
    @DisplayName("describe：空输出 (empty)，字节序列小写 hex 空格分隔")
    void describe_format() {
        assertThat(MagicBytes.describe(null)).isEqualTo("(empty)");
        assertThat(MagicBytes.describe(new byte[0])).isEqualTo("(empty)");
        assertThat(MagicBytes.describe(new byte[]{0x00, (byte) 0xFF, 0x1A}))
                .isEqualTo("00 ff 1a");
    }

    @Test
    @DisplayName("describe 超长截取：只看前 12 字节")
    void describe_max12Bytes() {
        byte[] b = new byte[20];
        java.util.Arrays.fill(b, (byte) 0xAB);
        assertThat(MagicBytes.describe(b)).hasSize(12 * 3 - 1); // 12 字节 × "xx " - 末尾空格
    }
}
