package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * kb_document 访问：上传登记、拆分推进、完成判定遍历。
 */
public interface KbDocumentRepository extends JpaRepository<KbDocument, String> {

    /** 完成判定遍历 ingesting 文档、停滞扫描 pending 文档。 */
    List<KbDocument> findByStatus(DocStatus status);

    /** 页面文档视图：终态行合并（版本机制上线前的遗留文档走此路径）。 */
    List<KbDocument> findByStatusIn(List<DocStatus> statuses);

    /** pending 停滞超阈值的文档（拆分事件丢失兜底）。 */
    List<KbDocument> findByStatusAndUpdatedAtBefore(DocStatus status, LocalDateTime threshold);

    /** 版本清理（V1）：同逻辑文档（规范化文件名）的所有代次行——含旧版与当前版。 */
    @Query(value = "SELECT * FROM kb_document WHERE LOWER(TRIM(filename)) = LOWER(TRIM(:name))",
            nativeQuery = true)
    List<KbDocument> findAllByNormalizedName(@Param("name") String name);
}
