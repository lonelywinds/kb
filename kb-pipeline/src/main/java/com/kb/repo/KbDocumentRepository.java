package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * kb_document 访问：上传登记、拆分推进、完成判定遍历。
 */
public interface KbDocumentRepository extends JpaRepository<KbDocument, String> {

    /** 完成判定遍历 ingesting 文档、停滞扫描 pending 文档。 */
    List<KbDocument> findByStatus(DocStatus status);

    /** pending 停滞超阈值的文档（拆分事件丢失兜底）。 */
    List<KbDocument> findByStatusAndUpdatedAtBefore(DocStatus status, LocalDateTime threshold);
}
