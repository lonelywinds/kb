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
 * 部门树节点（kb_dept 表）：parent_id 父子（NULL=一级部门），业务上限三级
 * （管理面校验深度，表结构天然支持 N 级）。部门整体挂靠一棵组织树（org_id）。
 */
@Entity
@Table(name = "kb_dept")
@Getter
@Setter
public class KbDept {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_id", nullable = false)
    private Long orgId;

    @Column(length = 64, nullable = false)
    private String name;

    /** 父部门；NULL=一级部门。 */
    @Column(name = "parent_id")
    private Long parentId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
