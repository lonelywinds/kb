package com.kb.repo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 目录自动上传账本（kb_auto_ingest 表）：sha256 内容级去重——同内容文件（含改名/重拷）
 * 只入一次库。表结构由 schema.sql 全权管理（ddl-auto=none），此处只做字段映射。
 */
@Entity
@Table(name = "kb_auto_ingest")
@Getter
@Setter
public class KbAutoIngest {

    /** 文件内容 SHA-256（十六进制 64 字符），同时是主键。 */
    @Id
    @Column(name = "sha256", length = 64)
    private String sha256;

    @Column(name = "file_name", length = 256, nullable = false)
    private String fileName;

    /** 上传后的 MinIO 对象名（kb_document.file_id 同值），排查链路用。 */
    @Column(name = "file_id", length = 128)
    private String fileId;

    @Column(name = "uploaded_at", nullable = false)
    private LocalDateTime uploadedAt;

    public static KbAutoIngest of(String sha256, String fileName, String fileId, LocalDateTime now) {
        KbAutoIngest l = new KbAutoIngest();
        l.sha256 = sha256;
        l.fileName = fileName;
        l.fileId = fileId;
        l.uploadedAt = now;
        return l;
    }
}
