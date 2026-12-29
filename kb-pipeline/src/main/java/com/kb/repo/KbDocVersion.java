package com.kb.repo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 文档版本台账（kb_doc_version 表）：doc_key（规范化文件名）= 逻辑文档身份，
 * 一行 = 一个逻辑文档的当前生效版本。同名变更（sha256 不同）→ version+1 换 file_id。
 * 表结构由 schema.sql 全权管理（ddl-auto=none），此处只做字段映射。
 */
@Entity
@Table(name = "kb_doc_version")
@Getter
@Setter
public class KbDocVersion {

    /** 逻辑文档键 = normalize(filename)：trim + lowercase（Windows 文件名大小写不敏感）。 */
    @Id
    @Column(name = "doc_key", length = 256)
    private String docKey;

    /** 当前生效版本号（1 起）。 */
    @Column(name = "version", nullable = false)
    private int version;

    /** 当前版本的 kb_document.file_id（= MinIO 对象名）。 */
    @Column(name = "file_id", length = 128, nullable = false)
    private String fileId;

    /** 当前版本内容 SHA-256（手工上传未算则为 null——null 视为永远不同，必然推进版本）。 */
    @Column(name = "sha256", length = 64)
    private String sha256;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public static KbDocVersion of(String docKey, int version, String fileId, String sha256, LocalDateTime now) {
        KbDocVersion v = new KbDocVersion();
        v.docKey = docKey;
        v.version = version;
        v.fileId = fileId;
        v.sha256 = sha256;
        v.updatedAt = now;
        return v;
    }
}
