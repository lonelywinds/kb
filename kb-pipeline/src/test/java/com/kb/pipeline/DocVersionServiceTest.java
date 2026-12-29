package com.kb.pipeline;

import com.kb.repo.KbDocVersion;
import com.kb.repo.KbDocVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 版本台账推进单测：三态决策（INIT/SKIP/ADVANCE）+ doc_key 归一 + 指纹 null 语义。
 */
class DocVersionServiceTest {

    private KbDocVersionRepository repo;
    private DocVersionService service;

    @BeforeEach
    void setUp() {
        repo = mock(KbDocVersionRepository.class);
        service = new DocVersionService(repo);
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
}
