package com.kb.repo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 图级状态行（kb_image 表）：一张图一条记录，VL 推进的真相源。
 * 表结构由 schema.sql 全权管理（ddl-auto=none），此处只做字段映射。
 */
@Entity
@Table(name = "kb_image")
@Getter
@Setter
public class KbImage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "file_id", length = 128, nullable = false)
    private String fileId;

    /** images/img_%05d_原始media名，= DocNode.imagePath，图-块对应的唯一键。 */
    @Column(name = "image_key", length = 256, nullable = false)
    private String imageKey;

    @Enumerated(EnumType.STRING)
    @Column(length = 16, nullable = false)
    private ImageStatus status;

    /** 达 max-fail-count(3) → failed_final 终态。 */
    @Column(name = "fail_count", nullable = false)
    private int failCount;

    /** VL 描述；null 亦为合法终态结论（空响应，内容无语义）。 */
    @Column(name = "vl_desc", columnDefinition = "TEXT")
    private String vlDesc;

    /** 终态失败原因：invalid image bytes / object not found / decode rejected / ... */
    @Column(length = 512)
    private String error;

    /** 原子认领标记：认领 UPDATE 写入，完成后清空；多实例按 token 取回本轮明细。 */
    @Column(name = "worker_token", length = 64)
    private String workerToken;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public static KbImage pending(String fileId, String imageKey, LocalDateTime now) {
        KbImage i = new KbImage();
        i.fileId = fileId;
        i.imageKey = imageKey;
        i.status = ImageStatus.PENDING;
        i.updatedAt = now;
        return i;
    }
}
