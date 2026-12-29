package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.KbAutoIngestRepository;
import com.kb.repo.KbDocVersionRepository;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 删除同步（V2 版本机制）：按逻辑文档（docKey）或按 fileId 级联下架。
 *
 * 级联范围：Milvus 块（vectorStore.delete filter）+ kb_image 行 + kb_document 置
 * deleted + 版本台账行 + auto-ingest 账本行。MinIO 原件保留（防误删——个人知识库
 * 宁可保守；原件在手可随时手工重传找回）。
 *
 * 管道中（pending/ingesting/chunking）被删的文档：行置 deleted 后消费者照跑，
 * markIngested 落终态前自查状态——已是 deleted 则清掉刚插的块直接退场，
 * 不会复活成 ready（见 DocIngestService）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocDeletionService {

    private final VectorStore vectorStore;
    private final KbImageRepository imageRepo;
    private final KbDocumentRepository docRepo;
    private final KbDocVersionRepository versionRepo;
    private final KbAutoIngestRepository ledgerRepo;

    /** 目录删除同步入口：删整个逻辑文档（所有代次 + 台账 + 账本）。 */
    public void deleteByDocKey(String docKey) {
        versionRepo.findById(docKey).ifPresent(versionRepo::delete);
        int generations = 0;
        for (KbDocument doc : docRepo.findAllByNormalizedName(docKey)) {
            if (doc.getStatus() != DocStatus.DELETED) {
                retire(doc);
                generations++;
            }
        }
        ledgerRepo.deleteByNormalizedName(docKey);
        log.info("删除同步完成: doc={} 退场代次={}（MinIO 原件保留）", docKey, generations);
    }

    /** REST 手工删除入口：按上传对象名删单个文档；若它是台账当前版则连台账行一起删。 */
    public boolean deleteByFileId(String fileId) {
        return docRepo.findById(fileId)
                .map(doc -> {
                    retire(doc);
                    String key = DocVersionService.normalize(doc.getFilename());
                    versionRepo.findById(key)
                            .filter(v -> v.getFileId().equals(fileId))
                            .ifPresent(versionRepo::delete);
                    log.info("手工删除: file={} doc={}", fileId, key);
                    return true;
                })
                .orElse(false);
    }

    /** 单代次退场：清块清图行，行置 deleted（保留历史可溯，不物理删行）。 */
    private void retire(KbDocument doc) {
        vectorStore.delete("file_id == '" + doc.getFileId() + "'");
        imageRepo.deleteByFileId(doc.getFileId());
        doc.setStatus(DocStatus.DELETED);
        doc.setUpdatedAt(LocalDateTime.now());
        docRepo.save(doc);
    }
}
