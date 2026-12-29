package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.ImageStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImage;
import com.kb.repo.KbImageRepository;
import com.kb.storage.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DocIngestService 单测：parse/vectorStore/两个 repo 全 mock，chunkService 用真实实现（纯函数）。
 * 钉行为：编排链路 parse → DB 描述 → chunk → 先删后插 → 状态置位（ready/degraded）。
 */
class DocIngestServiceTest {

    private ParseService parseService;
    private VectorStore vectorStore;
    private KbImageRepository imageRepo;
    private KbDocumentRepository docRepo;
    private DocVersionService versionService;
    private DocIngestService service;

    @BeforeEach
    void setUp() {
        parseService = mock(ParseService.class);
        vectorStore = mock(VectorStore.class);
        imageRepo = mock(KbImageRepository.class);
        docRepo = mock(KbDocumentRepository.class);
        versionService = mock(DocVersionService.class);
        service = new DocIngestService(parseService,
                new ChunkService(ChunkService.DEFAULT_EMBED_HARD_LIMIT), vectorStore,
                imageRepo, docRepo, versionService);
        // Mockito 默认 findById 返回 null → Optional.empty()：markIngested 空转，不影响入库断言
        when(docRepo.findById(anyString())).thenReturn(Optional.empty());
    }

    private MinioStorageService.DownloadedFile file(String fileId) {
        return new MinioStorageService.DownloadedFile(fileId, "x.docx", 100L,
                "application/octet-stream", new ByteArrayInputStream(new byte[0]));
    }

    private KbImage descRow(String fileId, String key, String desc) {
        KbImage i = KbImage.pending(fileId, key, LocalDateTime.now());
        i.setStatus(ImageStatus.DONE);
        i.setVlDesc(desc);
        return i;
    }

    @Test
    @DisplayName("编排链路：parse 节点真实切块，Document 元数据带 chunk_id/section_path/file_id，入库前先删旧块")
    void ingest_parsesChunksAndAddsDocuments() throws Exception {
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(
                                new DocNode(0, "heading", 3, "第1章", null),
                                new DocNode(1, "heading", 5, "题目A", null),
                                new DocNode(2, "text", null, "内容A", null)),
                        Map.of()));
        var file = file("2026-11-25/ab12cd34/x.docx");

        service.ingest(file);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        List<Document> docs = captor.getValue();

        // 真实切块：H3 孤儿块 + H5 内容块
        assertThat(docs).hasSize(2);
        Document content = docs.get(1);
        assertThat(content.getText()).contains("## 题目A").contains("内容A");
        assertThat(content.getMetadata()).containsEntry("chunk_id", content.getId())
                .containsEntry("section_path", "第1章")
                .containsEntry("file_id", "2026-11-25/ab12cd34/x.docx")
                .containsKey("doc_index")
                .containsKey("images");

        // 幂等重入：追加语义必须先按 file_id 删旧块
        verify(vectorStore).delete("file_id == '2026-11-25/ab12cd34/x.docx'");
        InOrder order = org.mockito.Mockito.inOrder(vectorStore);
        order.verify(vectorStore).delete(anyString());
        order.verify(vectorStore).add(any());
    }

    @Test
    @DisplayName("DB 描述注入：kb_image done 行的 vl_desc 按 image_key 对齐进 [图: ...]，failed_final 不注入")
    void ingest_dbDescriptionInjectedIntoChunk() throws Exception {
        String fileId = "2026-11-25/ab12cd34/x.docx";
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(
                                new DocNode(0, "heading", 3, "第1章", null),
                                new DocNode(1, "image", null, "", "images/img_00000_a.png"),
                                new DocNode(2, "text", null, "正文", null)),
                        Map.of()));
        when(imageRepo.findByFileId(fileId)).thenReturn(List.of(
                descRow(fileId, "images/img_00000_a.png", "流程图描述"),
                failedRow(fileId, "images/img_00001_b.png")));

        service.ingest(file(fileId));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        // H3 是首节点（桶空 flush 跳过）→ 单块：H3 标题 + [图:...] + 正文同块
        String text = captor.getValue().get(0).getText();
        assertThat(text).contains("## 第1章").contains("[图: 流程图描述]").contains("正文");
    }

    private KbImage failedRow(String fileId, String key) {
        KbImage i = KbImage.pending(fileId, key, LocalDateTime.now());
        i.setStatus(ImageStatus.FAILED_FINAL);
        i.setError("invalid image bytes");
        return i;
    }

    @Test
    @DisplayName("无图纯文本：无 [图:] 不挡入库，完成后置 ready（total_images=0 不算降级）")
    void ingest_pureText_marksReady() throws Exception {
        KbDocument doc = KbDocument.pending("d/x.docx", "x.docx", LocalDateTime.now());
        doc.setStatus(DocStatus.CHUNKING);
        when(docRepo.findById("d/x.docx")).thenReturn(Optional.of(doc));
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "纯文本", null)), Map.of()));

        service.ingest(file("d/x.docx"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        assertThat(captor.getValue().get(0).getText()).doesNotContain("[图:");
        assertThat(doc.getStatus()).isEqualTo(DocStatus.READY);
    }

    @Test
    @DisplayName("降级入库：文档有 failed_final → ready 不误标，置 degraded")
    void ingest_withFailedImages_marksDegraded() throws Exception {
        KbDocument doc = KbDocument.pending("g/x.docx", "x.docx", LocalDateTime.now());
        doc.setStatus(DocStatus.CHUNKING);
        doc.setTotalImages(3);
        doc.setFailedImages(1);
        when(docRepo.findById("g/x.docx")).thenReturn(Optional.of(doc));
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "正文", null)), Map.of()));

        service.ingest(file("g/x.docx"));

        assertThat(doc.getStatus()).isEqualTo(DocStatus.DEGRADED);
    }

    @Test
    @DisplayName("分批入库：块数超 EMBED_BATCH 时按 64 一批多次 add，失败放大半径受控")
    void ingest_batchesVectorStoreAdds() throws Exception {
        List<DocNode> nodes = new ArrayList<>();
        nodes.add(new DocNode(0, "heading", 3, "章", null));
        for (int i = 0; i < 65; i++) {
            nodes.add(new DocNode(2 * i + 1, "heading", 5, "题" + i, null));
            nodes.add(new DocNode(2 * i + 2, "text", null, "内容" + i, null));
        }
        when(parseService.parse(any(), any())).thenReturn(new ParseService.ParseResult(nodes, Map.of()));

        service.ingest(file("f/x.docx"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).add(captor.capture());
        List<List<Document>> batches = captor.getAllValues();
        // 66 块（H3 孤儿 + 65 内容块）→ 64 + 2 两批
        assertThat(batches).hasSize(2);
        assertThat(batches.get(0)).hasSize(64);
        assertThat(batches.get(1)).hasSize(2);
    }

    private KbDocument pipelineDoc(String fileId, String filename, DocStatus status) {
        KbDocument doc = KbDocument.pending(fileId, filename, LocalDateTime.now());
        doc.setStatus(status);
        return doc;
    }

    @Test
    @DisplayName("V1 过期旧版自清：入库完成时台账当前版已换人 → 置 superseded + 块图全清，不置 ready")
    void ingest_supersededByNewerVersion_marksSupersededAndCleans() throws Exception {
        KbDocument doc = pipelineDoc("old/x.docx", "x.docx", DocStatus.CHUNKING);
        when(docRepo.findById("old/x.docx")).thenReturn(Optional.of(doc));
        // 台账：x.docx 当前版已指向新 file（v3）
        when(versionService.current("x.docx")).thenReturn(Optional.of(
                com.kb.repo.KbDocVersion.of("x.docx", 3, "new/x.docx", "sha", LocalDateTime.now())));
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "正文", null)), Map.of()));

        service.ingest(file("old/x.docx"));

        assertThat(doc.getStatus()).isEqualTo(DocStatus.SUPERSEDED);
        // delete 调用 2 次：ingest 主流程幂等删 1 次 + 退场清块 1 次（同参）
        verify(vectorStore, times(2)).delete("file_id == 'old/x.docx'");
        verify(imageRepo).deleteByFileId("old/x.docx");
    }

    @Test
    @DisplayName("V1 当前版成功后清旧代次：同 filename 的 READY 旧行 → 删块置 superseded")
    void ingest_currentVersion_purgesOldSiblings() throws Exception {
        KbDocument current = pipelineDoc("new/x.docx", "x.docx", DocStatus.CHUNKING);
        KbDocument oldReady = pipelineDoc("old/x.docx", "x.docx", DocStatus.READY);
        KbDocument olderReady = pipelineDoc("older/x.docx", "x.docx", DocStatus.DEGRADED);
        when(docRepo.findById("new/x.docx")).thenReturn(Optional.of(current));
        when(versionService.current("x.docx")).thenReturn(Optional.of(
                com.kb.repo.KbDocVersion.of("x.docx", 3, "new/x.docx", "sha", LocalDateTime.now())));
        when(docRepo.findAllByNormalizedName("x.docx")).thenReturn(List.of(current, oldReady, olderReady));
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "正文", null)), Map.of()));

        service.ingest(file("new/x.docx"));

        assertThat(current.getStatus()).isEqualTo(DocStatus.READY); // 当前版正常
        assertThat(oldReady.getStatus()).isEqualTo(DocStatus.SUPERSEDED);
        assertThat(olderReady.getStatus()).isEqualTo(DocStatus.SUPERSEDED);
        verify(vectorStore).delete("file_id == 'old/x.docx'");
        verify(vectorStore).delete("file_id == 'older/x.docx'");
        verify(imageRepo).deleteByFileId("old/x.docx");
        verify(imageRepo).deleteByFileId("older/x.docx");
    }

    @Test
    @DisplayName("V1 管道中的旧代次不动：PENDING/CHUNKING 旧行等其完成时自查退场")
    void ingest_pipelinedSibling_leftAlone() throws Exception {
        KbDocument current = pipelineDoc("new/x.docx", "x.docx", DocStatus.CHUNKING);
        KbDocument oldPending = pipelineDoc("old/x.docx", "x.docx", DocStatus.PENDING);
        when(docRepo.findById("new/x.docx")).thenReturn(Optional.of(current));
        when(versionService.current("x.docx")).thenReturn(Optional.of(
                com.kb.repo.KbDocVersion.of("x.docx", 2, "new/x.docx", "sha", LocalDateTime.now())));
        when(docRepo.findAllByNormalizedName("x.docx")).thenReturn(List.of(current, oldPending));
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "正文", null)), Map.of()));

        service.ingest(file("new/x.docx"));

        assertThat(current.getStatus()).isEqualTo(DocStatus.READY);
        assertThat(oldPending.getStatus()).isEqualTo(DocStatus.PENDING); // 不动
        verify(vectorStore, never()).delete("file_id == 'old/x.docx'");
    }

    @Test
    @DisplayName("V2 管道中被删不复活：入库跑完时行已置 deleted → 清刚插的块，保持 deleted")
    void ingest_deletedWhileInPipeline_staysDeleted() throws Exception {
        KbDocument doc = pipelineDoc("d/x.docx", "x.docx", DocStatus.DELETED);
        when(docRepo.findById("d/x.docx")).thenReturn(Optional.of(doc));
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "正文", null)), Map.of()));

        service.ingest(file("d/x.docx"));

        assertThat(doc.getStatus()).isEqualTo(DocStatus.DELETED); // 不被覆盖成 ready
        // delete 2 次：ingest 主流程幂等删 1 次 + 已删退场清块 1 次
        verify(vectorStore, times(2)).delete("file_id == 'd/x.docx'");
        verify(imageRepo).deleteByFileId("d/x.docx");
    }
}
