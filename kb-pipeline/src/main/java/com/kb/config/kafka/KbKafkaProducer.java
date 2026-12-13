package com.kb.config.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Kafka 消息发布：包装 Boot 自动装配的 KafkaTemplate，向上层屏蔽 topic 常量与序列化。
 *
 * 手写 JSON（StringSerializer）而非 JsonSerializer：消息体 console-consumer 可直读，便于排查；
 * key = minio 对象名 → 同一文档始终落同一分区，保单文档内顺序。
 */
@Slf4j
@Component
public class KbKafkaProducer {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    public KbKafkaProducer(KafkaTemplate<String, String> kafkaTemplate, ObjectMapper objectMapper) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
    }

    /** 发布文档拆分事件（上传接口调用；消费端见 DocSplitConsumer）。 */
    public void sendDocImage(DocIngestTask task) {
        send(KbKafkaConfig.DOC_IMAGE_TOPIC, task);
    }

    /** 发布切块入库任务（图片理解完成后调用）。 */
    public void sendDocChunk(DocIngestTask task) {
        send(KbKafkaConfig.DOC_CHUNK_TOPIC, task);
    }

    private void send(String topic, DocIngestTask task) {
        String json;
        try {
            json = objectMapper.writeValueAsString(task);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("任务序列化失败: " + task, e);
        }
        kafkaTemplate.send(topic, task.object(), json)
                .whenComplete((result, ex) -> {
                    if (ex != null) {
                        log.error("发送失败: {}", json, ex);
                    } else {
                        var meta = result.getRecordMetadata();
                        log.info("已发送 {} → {} partition-{} offset-{}", json, topic, meta.partition(), meta.offset());
                    }
                });
    }

    public void sendDocImage(List<DocIngestTask> tasks) {
        for(DocIngestTask task:tasks){
            sendDocImage(task);
        }
    }
}
