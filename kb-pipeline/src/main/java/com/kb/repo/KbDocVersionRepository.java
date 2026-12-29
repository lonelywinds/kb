package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/**
 * 文档版本台账访问：上传时变更检测（findById 读当前版）、删除同步时全量遍历、
 * 文档集指纹聚合（缓存失效钥匙）。
 */
public interface KbDocVersionRepository extends JpaRepository<KbDocVersion, String> {

    /**
     * 文档集指纹原料（缓存失效钥匙）：台账聚合（条数/版本和/最近更新）拼接
     * kb_document 终态行聚合（存量文档兜底——版本机制上线前进库的行不在台账，
     * 其删除/状态变化由终态行 COUNT+MAX 捕捉）。任何入库/变更/删除都会变。
     */
    @Query(value = """
            SELECT CONCAT_WS('|',
              (SELECT CONCAT(COUNT(*), ':', IFNULL(SUM(version), 0), ':', IFNULL(MAX(updated_at), '')
                     ) FROM kb_doc_version),
              (SELECT CONCAT(COUNT(*), ':', IFNULL(MAX(updated_at), '')
                     ) FROM kb_document WHERE status IN ('READY', 'DEGRADED')))
            """, nativeQuery = true)
    String aggregateRaw();
}
