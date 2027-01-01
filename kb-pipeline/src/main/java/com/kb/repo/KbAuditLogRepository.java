package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

/** 功能日志仓储：只 INSERT + 按时间/操作者/动作查询（P3 管理面接查询 API）。 */
public interface KbAuditLogRepository extends JpaRepository<KbAuditLog, Long> {
}
