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
 * 用户（kb_user 表）：挂在某个 org 的某个 dept 上；角色三分
 * ORG_ADMIN / DEPT_ADMIN / MEMBER（判定语义见 docs/权限与审计设计.md §2.1）。
 */
@Entity
@Table(name = "kb_user")
@Getter
@Setter
public class KbUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "org_id", nullable = false)
    private Long orgId;

    /** NULL=未入部门（检索域只剩祖先链 ORG + 本人 PRIVATE）。 */
    @Column(name = "dept_id")
    private Long deptId;

    @Column(length = 32, nullable = false, unique = true)
    private String username;

    /** BCrypt（spring-security-crypto）。 */
    @Column(name = "password_hash", length = 80, nullable = false)
    private String passwordHash;

    @Column(name = "display_name", length = 64, nullable = false)
    private String displayName;

    /** ORG_ADMIN / DEPT_ADMIN / MEMBER。 */
    @Column(length = 16, nullable = false)
    private String role;

    /** ACTIVE / DISABLED。 */
    @Column(length = 16, nullable = false)
    private String status;

    /** 连续登录失败计数（成功清零）。 */
    @Column(name = "failed_attempts", nullable = false)
    private int failedAttempts;

    /** 连错达限后的解锁时刻；NULL=未锁。计数落库，重启不丢锁。 */
    @Column(name = "locked_until")
    private LocalDateTime lockedUntil;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
