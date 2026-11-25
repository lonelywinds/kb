package com.kb.config.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.springframework.kafka.support.SendResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * KbKafkaProducer 单测：KafkaTemplate mock（send 同步完成回调）。
 * 钉行为：topic 路由（image/chunk 不串线）、key=object 保分区、消息体序列化含业务字段、
 * 序列化失败快速抛出、发送失败回调只记日志不外抛（发送异常不能炸调用方事务外逻辑）。
 */
class KbKafkaProducerTest {

    private KafkaTemplate<String, String> kafkaTemplate;
    private ObjectMapper objectMapper;
    private KbKafkaProducer producer;

    @BeforeEach
    void setUp() {
        kafkaTemplate = mock(KafkaTemplate.class);
        objectMapper = new ObjectMapper();
        producer = new KbKafkaProducer(kafkaTemplate, objectMapper);
        // 先构造完 result（内部含对 RecordMetadata mock 的 stubbing），再 stub send——
        // 否则 thenReturn 参数求值中嵌套 when() 会触发 UnfinishedStubbing
        SendResult<String, String> ok = successfulSendResult();
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(ok));
    }

    /** mock 元数据：回调日志分支读 partition/offset。 */
    @SuppressWarnings("unchecked")
    private SendResult<String, String> successfulSendResult() {
        RecordMetadata meta = mock(RecordMetadata.class);
        when(meta.partition()).thenReturn(2);
        when(meta.offset()).thenReturn(7L);
        return new SendResult<>(null, meta);
    }

    @Test
    @DisplayName("sendDocImage：发 kb-doc-image，key=object（保单文档分区序），消息体含业务字段")
    void sendDocImage_routesToImageTopic_keyIsObject() {
        producer.sendDocImage(new DocIngestTask("2026-11-24/ab12cd34/a.docx", "a.docx"));

        ArgumentCaptor<String> topic = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(topic.capture(), key.capture(), json.capture());

        assertThat(topic.getValue()).isEqualTo(KbKafkaConfig.DOC_IMAGE_TOPIC);
        assertThat(key.getValue()).isEqualTo("2026-11-24/ab12cd34/a.docx");
        assertThat(json.getValue()).contains("\"object\":\"2026-11-24/ab12cd34/a.docx\"");
        assertThat(json.getValue()).contains("\"filename\":\"a.docx\"");
    }

    @Test
    @DisplayName("sendDocChunk：发 kb-doc-chunk，与拆分 topic 不串线")
    void sendDocChunk_routesToChunkTopic() {
        producer.sendDocChunk(new DocIngestTask("2026-11-24/ab12cd34/a.docx", "a.docx"));

        ArgumentCaptor<String> topic = ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(topic.capture(), anyString(), anyString());
        assertThat(topic.getValue()).isEqualTo(KbKafkaConfig.DOC_CHUNK_TOPIC);
    }

    @Test
    @DisplayName("sendDocImage(List)：逐条发布")
    void sendDocImage_list_sendsEach() {
        producer.sendDocImage(List.of(
                new DocIngestTask("obj-1", "1.docx"),
                new DocIngestTask("obj-2", "2.docx")));

        verify(kafkaTemplate, times(2)).send(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("序列化失败：立即抛 IllegalStateException（坏任务不该进 broker）")
    void send_serializationFails_throws() throws JsonProcessingException {
        ObjectMapper broken = mock(ObjectMapper.class);
        when(broken.writeValueAsString(any(Object.class)))
                .thenThrow(new JsonProcessingException("boom") {});
        KbKafkaProducer p = new KbKafkaProducer(kafkaTemplate, broken);

        assertThatThrownBy(() -> p.sendDocChunk(new DocIngestTask("obj", "x.docx")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("任务序列化失败");
        verify(kafkaTemplate, times(0)).send(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("发送失败回调：只记日志不外抛（Kafka 不可达不能炸调用方）")
    void send_brokerFailure_loggedNotThrown() {
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));

        producer.sendDocChunk(new DocIngestTask("obj", "x.docx")); // 不抛
    }
}
