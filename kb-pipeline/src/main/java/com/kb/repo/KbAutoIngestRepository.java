package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 目录自动上传账本：V2 起去重口径切至版本台账（DocVersionService），本表降级为
 * 上传审计 + 删除同步遍历/清账。
 */
public interface KbAutoIngestRepository extends JpaRepository<KbAutoIngest, String> {

    /** 删除同步：按规范化文件名清账本行（逻辑文档下架）。 */
    @Modifying
    @Query(value = "DELETE FROM kb_auto_ingest WHERE LOWER(TRIM(file_name)) = LOWER(TRIM(:key))",
            nativeQuery = true)
    void deleteByNormalizedName(@Param("key") String key);
}
