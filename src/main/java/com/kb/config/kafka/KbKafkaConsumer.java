package com.kb.config.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka 消息消费：文档入库任务的流水线入口。
 *
 * 解析失败的消息记日志后跳过（坏消息重试永远不会变合法，也不该进重试链）；
 * 流水线执行失败应直接抛出 → 非阻塞重试链接管（见 KbKafkaConfig / application.yml）：
 * main → retry-0/1/2/3 指数退避 → dlt，主分区不停摆。
 * group-id / 反序列化器 / ack-mode 见 application.yml。
 *
 * TODO pipeline service 化后：在此接 parse → chunk → ingest（消费即触发全流程）。
 */
@Slf4j
@Component
public class KbKafkaConsumer {

    private final ObjectMapper objectMapper;

    public KbKafkaConsumer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = KbKafkaConfig.DOC_INGEST_TOPIC)
    public void onDocIngest(String message) {
        DocIngestTask task;
        try {
            task = objectMapper.readValue(message, DocIngestTask.class);
        } catch (JsonProcessingException e) {
            log.error("任务消息解析失败，跳过: {}", message, e);
            return;
        }
        log.info("收到入库任务: object={} filename={}", task.object(), task.filename());
        // TODO: pipeline service 化后在此触发 parse → chunk → ingest

    }
}
