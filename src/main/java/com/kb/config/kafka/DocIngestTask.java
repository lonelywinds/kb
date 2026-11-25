package com.kb.config.kafka;

/**
 * 文档入库任务消息：producer → consumer 的载荷契约。
 * object = minio 对象名（消费端凭它回源拉取文件），filename 仅用于日志可读。
 */
public record DocIngestTask(String object, String filename) {
}
