package com.kb.pipeline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * OCR/VL 图片描述 jsonl 的解析器（纯函数，无 IO——数据源由调用方从 MinIO 旁挂对象取流）。
 *
 * 输入格式（老流水线 tools/ocr_batch.py 的产出，每行一个 JSON）：
 *   OCR: {"image":"img_00000_a.png","chars":60,"text":"识别文本"}
 *   VL : {"image":"img_00002_c.png","desc":"语义描述"}
 *
 * key 规范化：jsonl 的 image 字段不带目录前缀，此处统一补 {@link ParseService#IMAGE_DIR}
 * 对齐 DocNode.imagePath（mergeImageText → flush 拼装按此 key 取描述）。
 *
 * 防线：坏行跳过记日志不炸（2026-11-25 DLT 回灌混垃圾行教训的落点）；流读取失败显式抛出。
 * OCR 稀疏过滤（&lt;50 字丢弃）与 VL 覆盖语义在 ChunkService.mergeImageText，不在本类。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class ImageTextLoader {

    private final ObjectMapper objectMapper;

    /** 解析产物：ocr/vl 两张表，key 已补 images/ 前缀。 */
    public record ImageTexts(Map<String, String> ocr, Map<String, String> vl) {
        public static final ImageTexts EMPTY = new ImageTexts(Map.of(), Map.of());
    }

    /** 两侧任一流可为 null（无旁挂文件），按空记录处理。 */
    public ImageTexts parse(InputStream ocrIn, InputStream vlIn) {
        return new ImageTexts(
                ocrIn == null ? Map.of() : readJsonl(ocrIn, "text"),
                vlIn == null ? Map.of() : readJsonl(vlIn, "desc"));
    }

    /** 逐行解析 jsonl：取 image + 文本字段，key 补目录前缀；坏行/缺字段/空行跳过。 */
    private Map<String, String> readJsonl(InputStream in, String textField) {
        Map<String, String> out = new HashMap<>();
        String content;
        try {
            content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("图片描述流读取失败: " + e.getMessage(), e);
        }
        for (String line : content.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                String image = node.path("image").asText(null);
                String text = node.path(textField).asText(null);
                if (image != null && !image.isBlank() && text != null && !text.isBlank()) {
                    out.put(ParseService.IMAGE_DIR + image, text.strip());
                }
            } catch (JsonProcessingException e) {
                log.warn("图片描述行解析失败，跳过: {} | 行前 80 字符: {}",
                        e.getMessage(), trimmed.substring(0, Math.min(80, trimmed.length())));
            }
        }
        return Map.copyOf(out);
    }
}
