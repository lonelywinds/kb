package com.kb.config.kafka;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Kafka 装配：主题声明。
 *
 * 主题由 KafkaAdmin 启动时幂等创建；单 broker 容器（见 kafka/docker-compose.yml）
 * → replicas 固定 1；单分区保全局顺序，练手规模无吞吐诉求。
 *
 * 报错处理走非阻塞重试（spring.kafka.retry.topic.enabled=true，Boot 产出无 topic 过滤的
 * RetryTopicConfiguration bean，对全部未标 @RetryableTopic 的 listener 生效）：
 * 消费失败的消息自动路由 main → retry-0/1/2/3（2s→16s 指数退避）→ dlt，主分区不停摆；
 * retry/dlt topic 由框架按主 topic 分区数自动创建，无需在此声明。
 * （曾配阻塞版 DefaultErrorHandler+DLT，切非阻塞后撤下：两套并存徒增心智负担，
 * 链外错误面如反序列化失败出现时再按需加回。）
 */
@Configuration
public class KbKafkaConfig {

    /** 阶段A：图片理解（ImageDescribeConsumer 消费，完成转投 DOC_CHUNK_TOPIC）。 */
    public static final String DOC_INGEST_TOPIC = "kb-doc-ingest";

    /** 阶段B：切块入库（KbKafkaConsumer 消费）。两段各自独立 retry×4→dlt 链。 */
    public static final String DOC_CHUNK_TOPIC = "kb-doc-chunk";

    @Bean
    public NewTopic docIngestTopic() {
        return TopicBuilder.name(DOC_INGEST_TOPIC).partitions(1).replicas(1).build();
    }

    @Bean
    public NewTopic docChunkTopic() {
        return TopicBuilder.name(DOC_CHUNK_TOPIC).partitions(1).replicas(1).build();
    }
}
