package com.kb.config.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.pipeline.ImageTextLoader;
import com.kb.pipeline.ParseService;
import com.kb.pipeline.VlService;
import com.kb.web.service.DocIngestService;
import com.kb.web.service.MinioStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 阶段A消费者：图片理解（文档消息 → 图描述旁挂 → 转投阶段B）。
 *
 * 流程：parse 抽图 → 图片二进制转存 MinIO {目录}/images/（检索后可回看原图）
 *   → 断点续算（读已有旁挂 vl_results.jsonl，已算的图跳过——重试即续跑）
 *   → 逐图调 VL（单图失败重试 1 次，仍败跳过计数不连坐）
 *   → 每 vl-batch 张全量覆盖写旁挂（MinIO 对象不可追加，批次=断点粒度）
 *   → 失败率超阈值抛异常走重试链（失败率高=模型挂了，重试有意义）
 *   → 完成发 kb-doc-chunk。
 *
 * enabled=false 直通转发（模型未就绪时链路照常走通，块内无图片描述）。
 * 消息体与阶段B相同（DocIngestTask），两段各自独立 retry×4→dlt 链。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ImageDescribeConsumer {

    private final ObjectMapper objectMapper;
    private final ParseService parseService;
    private final MinioStorageService storage;
    private final VlService vlService;
    private final ImageTextLoader imageTextLoader;
    private final KbKafkaProducer producer;

    @Value("${kb.pipeline.image-describe.enabled:true}")
    boolean enabled;
    @Value("${kb.pipeline.image-describe.vl-batch:50}")
    int vlBatch;
    @Value("${kb.pipeline.image-describe.fail-ratio:0.3}")
    double failRatio;

    @KafkaListener(topics = KbKafkaConfig.DOC_INGEST_TOPIC)
    public void onDocIngest(String message) {
        DocIngestTask task;
        try {
            task = objectMapper.readValue(message, DocIngestTask.class);
        } catch (JsonProcessingException e) {
            log.error("任务消息解析失败，跳过: {}", message, e);
            return;
        }
        if (!enabled) {
            producer.sendDocChunk(task);
            return;
        }
        describeAndForward(task);
    }

    private void describeAndForward(DocIngestTask task) {
        String dir = dirOf(task.object());
        try (var file = storage.get(task.object())) {
            var parsed = parseService.parse(file.stream(), file.filename());
            Map<String, byte[]> images = parsed.images();
            if (images.isEmpty()) {
                producer.sendDocChunk(task);
                return;
            }

            // 图片二进制转存 MinIO（key=DocNode.imagePath，如 images/img_00000_a.png）
            images.forEach((path, bytes) ->
                    storage.uploadAs(dir + path, bytes.length, new ByteArrayInputStream(bytes)));

            // 断点：已有描述的图跳过（重试链重发时天然续跑）
            Map<String, String> desc = new HashMap<>(existingDescriptions(dir));
            int skipped = images.size() - countMissing(images, desc);

            int total = 0, failed = 0;
            for (Map.Entry<String, byte[]> e : images.entrySet()) {
                if (desc.containsKey(e.getKey())) continue;
                total++;
                String d = describeWithRetry(e.getValue(), mimeOf(e.getKey()));
                if (d != null) {
                    desc.put(e.getKey(), d);
                } else {
                    failed++;
                }
                if (total % vlBatch == 0) writeSidecar(dir, desc);
            }
            if (total > 0 && failed > total * failRatio) {
                // 熔断：已写回的批次在旁挂里，重试从此续跑
                throw new IllegalStateException(
                        "图片描述失败率超阈值: %d/%d（模型是否就绪？）".formatted(failed, total));
            }
            if (total > 0) writeSidecar(dir, desc);

            log.info("图片理解完成: object={} 图总数={} 新算={} 断点跳过={} 失败={}",
                    task.object(), images.size(), total, skipped, failed);
            producer.sendDocChunk(task);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("文档流关闭失败: " + task.object(), e);
        }
    }

    /** 单图描述，失败重试 1 次；两次皆败返回 null（跳过不连坐）。 */
    private String describeWithRetry(byte[] image, String mime) {
        try {
            String d = vlService.describe(image, mime);
            if (d != null) return d;
            log.warn("VL 空响应，重试一次");
        } catch (RuntimeException e) {
            log.warn("VL 调用失败，重试一次: {}", e.getMessage());
        }
        try {
            return vlService.describe(image, mime);
        } catch (RuntimeException e) {
            log.warn("VL 重试仍失败，跳过该图: {}", e.getMessage());
            return null;
        }
    }

    /** 读旁挂断点（key 已由 loader 补 images/ 前缀，与 DocNode.imagePath 对齐）。 */
    private Map<String, String> existingDescriptions(String dir) {
        return storage.getOptional(dir + DocIngestService.VL_SIDECAR)
                .map(in -> imageTextLoader.parse(null, in).vl())
                .orElseGet(Map::of);
    }

    /** 全量覆盖写旁挂（每行去 images/ 前缀，保持 {"image":"img_xxx.png","desc":"..."} 文件格式）。 */
    private void writeSidecar(String dir, Map<String, String> desc) {
        StringBuilder sb = new StringBuilder();
        desc.forEach((key, text) -> {
            try {
                sb.append(objectMapper.writeValueAsString(Map.of(
                                "image", key.substring(ParseService.IMAGE_DIR.length()),
                                "desc", text))
                        ).append('\n');
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("描述行序列化失败", e);
            }
        });
        byte[] bytes = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        storage.uploadAs(dir + DocIngestService.VL_SIDECAR, bytes.length,
                new ByteArrayInputStream(bytes));
        log.info("旁挂描述已写回: {} ({} 条)", dir + DocIngestService.VL_SIDECAR, desc.size());
    }

    private static String dirOf(String object) {
        int slash = object.lastIndexOf('/');
        return slash >= 0 ? object.substring(0, slash + 1) : "";
    }

    private static int countMissing(Map<String, byte[]> images, Map<String, String> desc) {
        return (int) images.keySet().stream().filter(k -> !desc.containsKey(k)).count();
    }

    /** 后缀 → MIME（默认 png；抽图来源是 docx 内嵌图片，png/jpeg 为主）。 */
    static String mimeOf(String imagePath) {
        String lower = imagePath.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".bmp")) return "image/bmp";
        return "image/png";
    }
}
