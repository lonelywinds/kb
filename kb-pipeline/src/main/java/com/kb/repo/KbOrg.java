package com.kb.repo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 组织树节点（kb_org 表）：parent_id 父子结构，NULL=树根；跨树 = 多租户隔离。
 * 表结构由 schema.sql 全权管理（ddl-auto=none）。
 */
@Entity
@Table(name = "kb_org")
@Getter
@Setter
public class KbOrg {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 64, nullable = false)
    private String name;

    /** 父组织；NULL=树根。 */
    @Column(name = "parent_id")
    private Long parentId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
