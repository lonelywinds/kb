package com.kb.repo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 文档级状态行（kb_document 表）：上传登记 + 拆分后的图数聚合。
 * 表结构由 schema.sql 全权管理（ddl-auto=none），此处只做字段映射。
 */
@Entity
@Table(name = "kb_document")
@Getter
@Setter
public class KbDocument {

    /** MinIO 对象名（2026-11-24/uuid/xxx.docx），同时是主键与 Kafka 消息 key。 */
    @Id
    @Column(name = "file_id", length = 128)
    private String fileId;

    @Column(length = 256)
    private String filename;

    @Enumerated(EnumType.STRING)
    @Column(length = 16, nullable = false)
    private DocStatus status;

    /** 纯文本文档为 0——完成判定跳过 fail-ratio 直接推进。 */
    @Column(name = "total_images", nullable = false)
    private int totalImages;

    @Column(name = "done_images", nullable = false)
    private int doneImages;

    /** 含 failed_final；与 total_images 一起支撑 fail-ratio 判定。 */
    @Column(name = "failed_images", nullable = false)
    private int failedImages;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public static KbDocument pending(String fileId, String filename, LocalDateTime now) {
        KbDocument d = new KbDocument();
        d.fileId = fileId;
        d.filename = filename;
        d.status = DocStatus.PENDING;
        d.createdAt = now;
        d.updatedAt = now;
        return d;
    }
}
