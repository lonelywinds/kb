package com.kb.pipeline.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.config.kafka.DocIngestTask;
import com.kb.config.kafka.KbKafkaConfig;
import com.kb.pipeline.DocIngestService;
import com.kb.storage.MinioStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 阶段B消费者：切块入库（上游 PipelineScheduler 完成判定后转投 kb-doc-chunk，
 * 文档已置 chunking）。
 *
 * 解析失败的消息记日志后跳过（坏消息重试永远不会变合法，也不该进重试链）；
 * 流水线执行失败应直接抛出 → 非阻塞重试链接管（见 KbKafkaConfig / application.yml）：
 * main → retry-0/1/2/3 指数退避 → dlt，主分区不停摆。重试/重发均幂等
 * （Milvus 先删后插，见 DocIngestService）。
 * group-id / 反序列化器 / ack-mode 见 application.yml。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbKafkaConsumer {

    private final ObjectMapper objectMapper;
    private final MinioStorageService minioStorageService;
    private final DocIngestService docIngestService;

    @KafkaListener(id = "docChunkConsumer", topics = KbKafkaConfig.DOC_CHUNK_TOPIC)
    public void onDocIngest(String message) throws java.io.IOException {
        DocIngestTask task;
        try {
            task = objectMapper.readValue(message, DocIngestTask.class);
        } catch (JsonProcessingException e) {
            log.error("任务消息解析失败，跳过: {}", message, e);
            return;
        }
        log.info("收到入库任务: object={} filename={}", task.object(), task.filename());

        // 按 fileId 取回文件（fileId = 上传返回的对象名）；取不到/读取失败直接抛出 → 重试链
        try (var file = minioStorageService.get(task.object())) {
            log.info("已取回文件: filename={} size={}B type={}",
                    file.filename(), file.size(), file.contentType());
            docIngestService.ingest(file);
        }
    }
}
