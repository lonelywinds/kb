package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.KbAutoIngestRepository;
import com.kb.repo.KbDocVersion;
import com.kb.repo.KbDocVersionRepository;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DocDeletionService 单测：级联下架的完整性（块/图行/状态/台账/账本）
 * 与手工删除的 404 语义、幂等（已 deleted 的代次不重复清）。
 */
class DocDeletionServiceTest {

    private VectorStore vectorStore;
    private KbImageRepository imageRepo;
    private KbDocumentRepository docRepo;
    private KbDocVersionRepository versionRepo;
    private KbAutoIngestRepository ledgerRepo;
    private DocDeletionService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        imageRepo = mock(KbImageRepository.class);
        docRepo = mock(KbDocumentRepository.class);
        versionRepo = mock(KbDocVersionRepository.class);
        ledgerRepo = mock(KbAutoIngestRepository.class);
        service = new DocDeletionService(vectorStore, imageRepo, docRepo, versionRepo, ledgerRepo);
    }

    private KbDocument doc(String fileId, String filename, DocStatus status) {
        KbDocument d = KbDocument.pending(fileId, filename, LocalDateTime.now());
        d.setStatus(status);
        return d;
    }

    @Test
    @DisplayName("按 docKey 级联：所有代次清块置 deleted + 台账行删 + 账本清")
    void deleteByDocKey_cascadesAllGenerations() {
        KbDocument v1 = doc("old/a.docx", "A.docx", DocStatus.READY);
        KbDocument v2 = doc("new/a.docx", "A.docx", DocStatus.DEGRADED);
        KbDocVersion ver = KbDocVersion.of("a.docx", 2, "new/a.docx", "sha", LocalDateTime.now());
        when(versionRepo.findById("a.docx")).thenReturn(Optional.of(ver));
        when(docRepo.findAllByNormalizedName("a.docx")).thenReturn(List.of(v1, v2));

        service.deleteByDocKey("a.docx");

        assertThat(v1.getStatus()).isEqualTo(DocStatus.DELETED);
        assertThat(v2.getStatus()).isEqualTo(DocStatus.DELETED);
        verify(vectorStore).delete("file_id == 'old/a.docx'");
        verify(vectorStore).delete("file_id == 'new/a.docx'");
        verify(imageRepo).deleteByFileId("old/a.docx");
        verify(imageRepo).deleteByFileId("new/a.docx");
        verify(versionRepo).delete(ver);
        verify(ledgerRepo).deleteByNormalizedName("a.docx");
    }

    @Test
    @DisplayName("幂等：已 deleted 的代次不重复清块")
    void deleteByDocKey_alreadyDeleted_skipped() {
        KbDocument gone = doc("old/a.docx", "a.docx", DocStatus.DELETED);
        when(versionRepo.findById("a.docx")).thenReturn(Optional.empty());
        when(docRepo.findAllByNormalizedName("a.docx")).thenReturn(List.of(gone));

        service.deleteByDocKey("a.docx");

        verify(vectorStore, never()).delete(anyString());
        assertThat(gone.getStatus()).isEqualTo(DocStatus.DELETED);
    }

    @Test
    @DisplayName("按 fileId 手工删：清块置 deleted + 台账指向它时连带删台账")
    void deleteByFileId_currentVersion_alsoRetiresLedger() {
        KbDocument d = doc("new/a.docx", "a.docx", DocStatus.READY);
        KbDocVersion ver = KbDocVersion.of("a.docx", 2, "new/a.docx", "sha", LocalDateTime.now());
        when(docRepo.findById("new/a.docx")).thenReturn(Optional.of(d));
        when(versionRepo.findById("a.docx")).thenReturn(Optional.of(ver));

        assertThat(service.deleteByFileId("new/a.docx")).isTrue();

        assertThat(d.getStatus()).isEqualTo(DocStatus.DELETED);
        verify(vectorStore).delete("file_id == 'new/a.docx'");
        verify(versionRepo).delete(ver);
    }

    @Test
    @DisplayName("按 fileId 手工删：删的是历史代次（台账已指向新版）→ 台账不动")
    void deleteByFileId_supersededGeneration_keepsLedger() {
        KbDocument d = doc("old/a.docx", "a.docx", DocStatus.SUPERSEDED);
        KbDocVersion ver = KbDocVersion.of("a.docx", 3, "new/a.docx", "sha", LocalDateTime.now());
        when(docRepo.findById("old/a.docx")).thenReturn(Optional.of(d));
        when(versionRepo.findById("a.docx")).thenReturn(Optional.of(ver));

        assertThat(service.deleteByFileId("old/a.docx")).isTrue();

        verify(versionRepo, never()).delete(any());
    }

    @Test
    @DisplayName("按 fileId 手工删：没上传过 → false（REST 转 404）")
    void deleteByFileId_unknown_returnsFalse() {
        when(docRepo.findById("nope")).thenReturn(Optional.empty());

        assertThat(service.deleteByFileId("nope")).isFalse();
        verify(vectorStore, never()).delete(anyString());
    }
}
