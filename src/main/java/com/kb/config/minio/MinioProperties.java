package com.kb.config.minio;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * minio 连接配置（application.yml 的 kb.minio.* 段）。
 * record 构造绑定：字段名即属性名（kebab-case 自动映射驼峰）。
 */
@ConfigurationProperties(prefix = "kb.minio")
public record MinioProperties(
        String endpoint,
        String accessKey,
        String secretKey,
        String bucket) {
}
