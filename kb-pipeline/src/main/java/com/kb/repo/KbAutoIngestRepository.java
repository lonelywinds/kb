package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * 目录自动上传账本：V2 起去重口径切至版本台账（DocVersionService），本表降级为
 * 上传审计 + 删除同步遍历/清账。
 */
public interface KbAutoIngestRepository extends JpaRepository<KbAutoIngest, String> {

    /**
     * 删除同步：按规范化文件名清账本行（逻辑文档下架）。
     * @Transactional 必须有：@Modifying JPQL/native 的 update/delete 不像衍生
     * delete 自带事务，无事务上下文直接抛 TransactionRequiredException——2026-12-29
     * E2E 实锤：异常打断 watcher 的 missStreak 重置，删除同步每轮重试无限循环
     * （mock 单测测不到事务语义，此坑只有活环境能暴露）。
     */
    @Transactional
    @Modifying
    @Query(value = "DELETE FROM kb_auto_ingest WHERE LOWER(TRIM(file_name)) = LOWER(TRIM(:key))",
            nativeQuery = true)
    void deleteByNormalizedName(@Param("key") String key);
}
