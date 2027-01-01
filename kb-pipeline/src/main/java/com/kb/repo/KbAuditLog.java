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
 * 功能日志（kb_audit_log 表）：操作审计——「谁在何时对系统做了什么」。
 * 只 INSERT（应用层无改删 API，仅保留期清理任务可删）；异步落库不阻塞主请求。
 * 业务事件（问答/检索/入库过程）走 kb_event_log，P3 随管理面一起落。
 */
@Entity
@Table(name = "kb_audit_log")
@Getter
@Setter
public class KbAuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, columnDefinition = "DATETIME(3)")
    private LocalDateTime at;

    /** USER / RW_KEY / RO_KEY / ANONYMOUS。 */
    @Column(name = "actor_type", length = 16, nullable = false)
    private String actorType;

    /** user id / 钥匙名。 */
    @Column(name = "actor_id", length = 64)
    private String actorId;

    /** 冗余展示用（用户改名后审计行不变义）。 */
    @Column(length = 32)
    private String username;

    /** LOGIN / LOGIN_FAILED / LOGOUT / DENIED / UPLOAD / DELETE / PERM_CHANGE / USER_ADMIN。 */
    @Column(length = 32, nullable = false)
    private String action;

    /** DOCUMENT / USER / DEPT / ORG / SESSION。 */
    @Column(name = "resource_type", length = 16)
    private String resourceType;

    @Column(name = "resource_id", length = 128)
    private String resourceId;

    /** SUCCESS / DENIED / ERROR。 */
    @Column(length = 16, nullable = false)
    private String result;

    /** JSON：action 自定 schema。 */
    @Column(columnDefinition = "TEXT")
    private String detail;

    /** IPv6 长度。 */
    @Column(length = 45)
    private String ip;

    @Column(name = "user_agent", length = 256)
    private String userAgent;
}
