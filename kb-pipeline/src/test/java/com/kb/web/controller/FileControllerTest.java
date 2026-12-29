package com.kb.web.controller;

import com.kb.config.kafka.DocIngestTask;
import com.kb.config.kafka.KbKafkaProducer;
import com.kb.pipeline.DocDeletionService;
import com.kb.pipeline.DocVersionService;
import com.kb.repo.DocStatus;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbDocVersion;
import com.kb.storage.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * FileController 单测：MockMvc standalone 模式，service 全 mock，不起 Spring 容器。
 * 钉行为：上传三件事（存文件/登记 kb_document/发拆分事件）、缺参 400、空文件跳过、
 * storage 异常转 500、列表序列化。
 */
class FileControllerTest {

    private MinioStorageService storage;
    private KbKafkaProducer producer;
    private KbDocumentRepository docRepo;
    private DocVersionService versionService;
    private DocDeletionService deletionService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        storage = mock(MinioStorageService.class);
        producer = mock(KbKafkaProducer.class);
        docRepo = mock(KbDocumentRepository.class);
        versionService = mock(DocVersionService.class);
        deletionService = mock(DocDeletionService.class);
        // 默认无台账行 + 推进返回 INIT：多数上传测试走「全新文档」路径
        when(versionService.advanceOrInit(anyString(), anyString(), any()))
                .thenReturn(new DocVersionService.Decision(
                        DocVersionService.Decision.Type.INIT, "k", 1, null));
        mvc = MockMvcBuilders.standaloneSetup(
                new FileController(storage, producer, docRepo, versionService, deletionService)).build();
    }

    private MockMultipartFile part(String filename, byte[] content) {
        return new MockMultipartFile("files", filename, MediaType.APPLICATION_OCTET_STREAM_VALUE, content);
    }

    private MockMultipartFile part(String field, String filename, byte[] content) {
        return new MockMultipartFile(field, filename, MediaType.APPLICATION_OCTET_STREAM_VALUE, content);
    }

    @Test
    @DisplayName("POST 多文件上传：200 + uploaded 计数，逐个交给 storage，任务清单一次性发布")
    void upload_multipleFiles_returnsCount() throws Exception {
        when(storage.upload(anyString(), anyLong(), any()))
                .thenReturn("2026-11-24/abcd1234/a.docx", "2026-11-24/abcd1234/b.pdf");

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes()))
                        .file(part("b.pdf", "BBB".getBytes())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(2));

        verify(storage, times(2)).upload(anyString(), anyLong(), any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DocIngestTask>> captor = ArgumentCaptor.forClass(List.class);
        verify(producer).sendDocImage(captor.capture());
        assertThat(captor.getValue()).hasSize(2);
        assertThat(captor.getValue().get(0).object()).isEqualTo("2026-11-24/abcd1234/a.docx");
        assertThat(captor.getValue().get(0).filename()).isEqualTo("a.docx");
        assertThat(captor.getValue().get(1).object()).isEqualTo("2026-11-24/abcd1234/b.pdf");
        assertThat(captor.getValue().get(1).filename()).isEqualTo("b.pdf");
    }

    @Test
    @DisplayName("POST 缺 files 参数：400，不触碰 storage、不发布任务")
    void upload_missingParam_returns400() throws Exception {
        mvc.perform(multipart("/api/files"))
                .andExpect(status().isBadRequest());

        verify(storage, never()).upload(anyString(), anyLong(), any());
        verify(producer, never()).sendDocImage(anyList());
    }

    @Test
    @DisplayName("POST 含空文件：空文件跳过，uploaded=0，不发布任务")
    void upload_emptyFile_skipped() throws Exception {
        mvc.perform(multipart("/api/files")
                        .file(part("empty.txt", new byte[0])))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(0));

        verify(storage, never()).upload(anyString(), anyLong(), any());
        verify(producer, never()).sendDocImage(anyList());
    }

    @Test
    @DisplayName("storage 抛 IllegalStateException：500 + error 信息，不发布任务")
    void upload_storageFails_returns500() throws Exception {
        when(storage.upload(anyString(), anyLong(), any()))
                .thenThrow(new IllegalStateException("上传失败: boom"));

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes())))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("上传失败: boom"));

        verify(producer, never()).sendDocImage(anyList());
    }

    @Test
    @DisplayName("上传接口不接收旁挂 part：即使请求里塞了旁挂字段也按普通上传处理（旁挂由阶段A现算）")
    void upload_rejectsNoSidecarFields_uploadAsNeverCalled() throws Exception {
        when(storage.upload(anyString(), anyLong(), any()))
                .thenReturn("2026-11-24/abcd1234/a.docx");

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes()))
                        .file(part("ocrResults", "ocr_results.jsonl",
                                "{\"image\":\"x.png\",\"text\":\"旧数据\"}".getBytes()))
                        .file(part("vlResults", "vl_results.jsonl",
                                "{\"image\":\"x.png\",\"desc\":\"旧数据\"}".getBytes())))
                .andExpect(status().isOk());

        // 手动灌旧旁挂会被断点续算误认为已算结果——接口层直接无视这两个 part
        verify(storage, never()).uploadAs(anyString(), anyLong(), any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DocIngestTask>> captor = ArgumentCaptor.forClass(List.class);
        verify(producer).sendDocImage(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
    }

    @Test
    @DisplayName("GET /api/files：FileItem 数组按 record 字段序列化")
    void list_returnsFileItems() throws Exception {
        when(storage.list()).thenReturn(List.of(
                new MinioStorageService.FileItem("2026-11-24/abcd1234/a.docx", "a.docx",
                        10L, "2026-11-24T10:00", "http://signed/a")));

        mvc.perform(get("/api/files"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].object").value("2026-11-24/abcd1234/a.docx"))
                .andExpect(jsonPath("$[0].name").value("a.docx"))
                .andExpect(jsonPath("$[0].size").value(10))
                .andExpect(jsonPath("$[0].lastModified").value("2026-11-24T10:00"))
                .andExpect(jsonPath("$[0].url").value("http://signed/a"));
    }

    @Test
    @DisplayName("v4 上传三件事：MinIO 存文件后登记 kb_document(pending)，fileId=对象名")
    void upload_registersPendingDocument() throws Exception {
        when(storage.upload(anyString(), anyLong(), any()))
                .thenReturn("2026-11-24/abcd1234/a.docx");

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes())))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<com.kb.repo.KbDocument> captor =
                org.mockito.ArgumentCaptor.forClass(com.kb.repo.KbDocument.class);
        verify(docRepo).save(captor.capture());
        assertThat(captor.getValue().getFileId()).isEqualTo("2026-11-24/abcd1234/a.docx");
        assertThat(captor.getValue().getStatus()).isEqualTo(DocStatus.PENDING);
    }

    private KbDocVersion currentRow(String sha) {
        return KbDocVersion.of("a.docx", 2, "2026-11-24/old0000/a.docx", sha, LocalDateTime.now());
    }

    @Test
    @DisplayName("V1 内容未变：sha 与台账当前版相同 → 整体跳过（不传 MinIO/不建档/不发事件）")
    void upload_sameContentAsCurrent_skipsEntirely() throws Exception {
        // 真实内容 "AAA" 的 sha 与台账一致——上传前快查命中
        when(versionService.current("a.docx"))
                .thenReturn(Optional.of(currentRow(shaOf("AAA"))));

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(0));

        verify(storage, never()).upload(anyString(), anyLong(), any());
        verify(docRepo, never()).save(any(com.kb.repo.KbDocument.class));
        verify(producer, never()).sendDocImage(anyList());
    }

    @Test
    @DisplayName("V1 版本变更：sha 与台账不同 → 照常建档发事件（version+1 的清理在 markIngested 侧）")
    void upload_versionAdvance_stillRegistersAndDispatches() throws Exception {
        when(versionService.current("a.docx"))
                .thenReturn(Optional.of(currentRow("different-sha")));
        when(storage.upload(anyString(), anyLong(), any()))
                .thenReturn("2026-12-29/abcd1234/a.docx");
        when(versionService.advanceOrInit(anyString(), anyString(), any()))
                .thenReturn(new DocVersionService.Decision(
                        DocVersionService.Decision.Type.ADVANCE, "a.docx", 3, "2026-11-24/old0000/a.docx"));

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(1));

        verify(docRepo).save(any(com.kb.repo.KbDocument.class));
        verify(producer).sendDocImage(anyList());
    }

    @Test
    @DisplayName("V1 并发窄窗：快查未命中但 advanceOrInit 判 SKIP → 不建档不发事件（对象成孤儿，日志说明）")
    void upload_concurrentSkipWindow_skipsAfterUpload() throws Exception {
        when(storage.upload(anyString(), anyLong(), any()))
                .thenReturn("2026-12-29/abcd1234/a.docx");
        when(versionService.advanceOrInit(anyString(), anyString(), any()))
                .thenReturn(new DocVersionService.Decision(
                        DocVersionService.Decision.Type.SKIP, "a.docx", 2, null));

        mvc.perform(multipart("/api/files")
                        .file(part("a.docx", "AAA".getBytes())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploaded").value(0));

        verify(storage).upload(anyString(), anyLong(), any()); // 白传了 MinIO（窄窗代价）
        verify(docRepo, never()).save(any(com.kb.repo.KbDocument.class));
        verify(producer, never()).sendDocImage(anyList());
    }

    /** 与 FileController.sha256 相同算法（流式 SHA-256），供测试构造同 sha 台账行。 */
    private static String shaOf(String content) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(content.getBytes()));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("V2 DELETE 手工删除：命中 → 204，级联交给 DocDeletionService")
    void delete_existing_returns204() throws Exception {
        when(deletionService.deleteByFileId("2026/aa/a.docx")).thenReturn(true);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/files/2026/aa/a.docx"))
                .andExpect(status().isNoContent());

        verify(deletionService).deleteByFileId("2026/aa/a.docx");
    }

    @Test
    @DisplayName("V2 DELETE 手工删除：未上传过 → 404")
    void delete_unknown_returns404() throws Exception {
        when(deletionService.deleteByFileId("nope")).thenReturn(false);

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/files/nope"))
                .andExpect(status().isNotFound());
    }
}
