package com.kb.pipeline;

import java.util.Locale;

/**
 * 图片 magic number 校验：拆分时即拦截坏字节（B 类终态，0 次 VL 调用）。
 * 只认常见内嵌图格式（docx 来源 png/jpeg 为主）；校验不过=确定性坏图，
 * 没有重试价值（设计见 docs/图级摄取管道设计.md 第六章）。
 */
public final class MagicBytes {

    private MagicBytes() {
    }

    public static boolean isImage(byte[] b) {
        if (b == null || b.length < 12) return false;
        if (startsWith(b, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A})) return true; // PNG
        if (b[0] == (byte) 0xFF && b[1] == (byte) 0xD8 && b[2] == (byte) 0xFF) return true;             // JPEG
        if (startsWith(b, "GIF87a".getBytes()) || startsWith(b, "GIF89a".getBytes())) return true;      // GIF
        if (b[0] == 'B' && b[1] == 'M') return true;                                                    // BMP
        if (startsWith(b, "RIFF".getBytes()) && b[8] == 'W' && b[9] == 'E'
                && b[10] == 'B' && b[11] == 'P') return true;                                           // WEBP
        if (startsWith(b, "II".getBytes()) && b[2] == 0x2A && b[3] == 0) return true;                   // TIFF LE
        if (startsWith(b, "MM".getBytes()) && b[2] == 0 && b[3] == 0x2A) return true;                   // TIFF BE
        return false;
    }

    /** 前 12 字节 hex 摘要，进 failed_final.error 便于排查。 */
    public static String describe(byte[] b) {
        int n = Math.min(12, b == null ? 0 : b.length);
        StringBuilder sb = new StringBuilder(n * 3);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02X", b[i]));
        }
        return sb.isEmpty() ? "(empty)" : sb.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean startsWith(byte[] b, byte[] prefix) {
        if (b.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (b[i] != prefix[i]) return false;
        }
        return true;
    }
}
