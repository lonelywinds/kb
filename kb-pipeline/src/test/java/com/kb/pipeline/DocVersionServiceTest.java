package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.KbDocVersion;
import com.kb.repo.KbDocVersionRepository;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 版本台账推进单测：三态决策（INIT/SKIP/ADVANCE）+ doc_key 归一 + 指纹 null 语义
 * + listDocuments 页面视图（台账当前版 + 遗留终态合并）。
 */
class DocVersionServiceTest {

    private KbDocVersionRepository repo;
    private KbDocumentRepository docRepo;
    private DocVersionService service;

    @BeforeEach
    void setUp() {
        repo = mock(KbDocVersionRepository.class);
        docRepo = mock(KbDocumentRepository.class);
        service = new DocVersionService(repo, docRepo);
    }

    private KbDocVersion row(String docKey, int version, String fileId, String sha) {
        return KbDocVersion.of(docKey, version, fileId, sha, LocalDateTime.now());
    }

    @Test
    @DisplayName("INIT：无台账行 → v1 落账，fileId=本次上传")
    void init_newDocKey_registersV1() {
        when(repo.findById("a.docx")).thenReturn(Optional.empty());

        DocVersionService.Decision d = service.advanceOrInit("A.docx", "2026/aa/a.docx", "sha1");

        assertThat(d.type()).isEqualTo(DocVersionService.Decision.Type.INIT);
        assertThat(d.docKey()).isEqualTo("a.docx");
        assertThat(d.version()).isEqualTo(1);
        assertThat(d.supersededFileId()).isNull();
        verify(repo).save(any(KbDocVersion.class)); // 落了台账行
    }

    @Test
    @DisplayName("SKIP：sha 与当前版相同 → 台账不动（重复上传幂等跳过）")
    void skip_sameSha_leavesLedgerUntouched() {
        when(repo.findById("a.docx")).thenReturn(Optional.of(row("a.docx", 3, "old-file", "sha1")));

        DocVersionService.Decision d = service.advanceOrInit("a.docx", "new-file", "sha1");

        assertThat(d.type()).isEqualTo(DocVersionService.Decision.Type.SKIP);
        assertThat(d.version()).isEqualTo(3);
        assertThat(d.supersededFileId()).isNull();
        verify(repo, never()).save(any()); // 不推进不覆盖
    }

    @Test
    @DisplayName("ADVANCE：sha 不同 → version+1 换 file_id，返回被取代旧版")
    void advance_differentSha_bumpsVersionAndReturnsSuperseded() {
        when(repo.findById("a.docx")).thenReturn(Optional.of(row("a.docx", 3, "old-file", "sha1")));

        DocVersionService.Decision d = service.advanceOrInit("a.docx", "new-file", "sha2");

        assertThat(d.type()).isEqualTo(DocVersionService.Decision.Type.ADVANCE);
        assertThat(d.version()).isEqualTo(4);
        assertThat(d.supersededFileId()).isEqualTo("old-file");
        verify(repo).save(any(KbDocVersion.class));
    }

    @Test
    @DisplayName("指纹 null 语义：新 sha=null 视为不同（必然推进）——手工未算指纹每次换血")
    void advance_nullNewSha_alwaysAdvances() {
        when(repo.findById("a.docx")).thenReturn(Optional.of(row("a.docx", 1, "old-file", null)));

        DocVersionService.Decision d = service.advanceOrInit("a.docx", "new-file", null);

        assertThat(d.type()).isEqualTo(DocVersionService.Decision.Type.ADVANCE);
        assertThat(d.supersededFileId()).isEqualTo("old-file");
    }

    @Test
    @DisplayName("doc_key 归一：trim + lowercase（Windows 文件名大小写不敏感）")
    void normalize_trimsAndLowercases() {
        assertThat(DocVersionService.normalize("  A.DOCX ")).isEqualTo("a.docx");
        assertThat(DocVersionService.normalize(null)).isEmpty();
    }

    @Test
    @DisplayName("current：按归一化 doc_key 查当前版")
    void current_looksUpByNormalizedKey() {
        KbDocVersion v = row("a.docx", 2, "f", "sha");
        when(repo.findById("a.docx")).thenReturn(Optional.of(v));

        assertThat(service.current(" A.DOCX ")).contains(v);
    }

    // ---- listDocuments 页面视图 ----

    private static KbDocument doc(String fileId, String filename, DocStatus status, LocalDateTime t) {
        KbDocument d = new KbDocument();
        d.setFileId(fileId);
        d.setFilename(filename);
        d.setStatus(status);
        d.setUpdatedAt(t);
        return d;
    }

    @Test
    @DisplayName("listDocuments：台账当前版一行——名称/状态取 kb_document 行，版本取台账")
    void listDocuments_ledgerCurrent_viewRow() {
        when(repo.findAll()).thenReturn(List.of(row("版本测试.docx", 2, "f2", "sha2")));
        when(docRepo.findById("f2")).thenReturn(Optional.of(
                doc("f2", "版本测试.docx", DocStatus.READY, LocalDateTime.now())));

        var out = service.listDocuments();

        assertThat(out).hasSize(1);
        assertThat(out.get(0).name()).isEqualTo("版本测试.docx");
        assertThat(out.get(0).version()).isEqualTo(2);
        assertThat(out.get(0).status()).isEqualTo("READY");
        assertThat(out.get(0).fileId()).isEqualTo("f2");
    }

    @Test
    @DisplayName("listDocuments：台账为空 → 终态遗留文档（老文档）合并为 v1，doc_key 归一")
    void listDocuments_legacyTerminalDocs_mergedAsV1() {
        when(repo.findAll()).thenReturn(List.of());
        when(docRepo.findByStatusIn(List.of(DocStatus.READY, DocStatus.DEGRADED))).thenReturn(List.of(
                doc("f1", "Mini_Images.docx", DocStatus.READY, LocalDateTime.now())));
        // 注：DELETED/SUPERSEDED 行不进视图由 findByStatusIn 的状态参数在 SQL 层保证，
        // mock 测不到——勿在 mock 里喂越界状态制造假绿。

        var out = service.listDocuments();

        assertThat(out).hasSize(1);
        assertThat(out.get(0).docKey()).isEqualTo("mini_images.docx");
        assertThat(out.get(0).version()).isEqualTo(1);
    }

    @Test
    @DisplayName("listDocuments：台账与遗留同 key 去重（台账优先）+ 按更新时间倒序")
    void listDocuments_dedupLedgerFirst_sortedByUpdatedAtDesc() {
        LocalDateTime older = LocalDateTime.of(2026, 12, 1, 0, 0);
        LocalDateTime newer = LocalDateTime.of(2026, 12, 29, 0, 0);
        when(repo.findAll()).thenReturn(List.of(row("a.docx", 1, "fa", "s")));
        when(docRepo.findById("fa")).thenReturn(Optional.of(doc("fa", "a.docx", DocStatus.READY, older)));
        when(docRepo.findByStatusIn(List.of(DocStatus.READY, DocStatus.DEGRADED))).thenReturn(List.of(
                doc("fa", "a.docx", DocStatus.READY, older),        // 同 key 台账已有 → 去重
                doc("fb", "b.docx", DocStatus.DEGRADED, newer)));   // 遗留 → v1

        var out = service.listDocuments();

        assertThat(out).hasSize(2);
        assertThat(out.get(0).fileId()).isEqualTo("fb"); // 新的在前
        assertThat(out.get(1).fileId()).isEqualTo("fa");
    }
}
