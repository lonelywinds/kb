package com.kb.web.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.pipeline.ChunkService;
import com.kb.pipeline.DocNode;
import com.kb.pipeline.ImageTextLoader;
import com.kb.pipeline.ParseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DocIngestService 单测：parse/vectorStore/minio 全 mock，chunkService/imageTextLoader 用真实实现（纯函数）。
 * 钉行为：编排链路 parse → 旁挂描述 → chunk → 向量入库，Document 元数据携带溯源信息。
 */
class DocIngestServiceTest {

    private ParseService parseService;
    private VectorStore vectorStore;
    private MinioStorageService storage;
    private DocIngestService service;

    @BeforeEach
    void setUp() {
        parseService = mock(ParseService.class);
        vectorStore = mock(VectorStore.class);
        storage = mock(MinioStorageService.class);
        // Mockito 默认对 Optional 返回 empty：无旁挂场景零 stub 即覆盖
        service = new DocIngestService(parseService,
                new ChunkService(ChunkService.DEFAULT_EMBED_HARD_LIMIT), vectorStore,
                storage, new ImageTextLoader(new ObjectMapper()));
    }

    @Test
    @DisplayName("编排链路：parse 节点真实切块，Document 元数据带 chunk_id/section_path/file_id")
    void ingest_parsesChunksAndAddsDocuments() throws Exception {
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(
                                new DocNode(0, "heading", 3, "第1章", null),
                                new DocNode(1, "heading", 5, "题目A", null),
                                new DocNode(2, "text", null, "内容A", null)),
                        Map.of()));
        var file = new MinioStorageService.DownloadedFile("2026-11-25/ab12cd34/x.docx",
                "x.docx", 100L, "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                new ByteArrayInputStream(new byte[0]));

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
    }

    @Test
    @DisplayName("旁挂描述：MinIO 同目录 vl_results.jsonl 被拉取，[图: ...] 进块文本")
    void ingest_sidecarDescriptionInjectedIntoChunk() throws Exception {
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(
                                new DocNode(0, "heading", 3, "第1章", null),
                                new DocNode(1, "image", null, "", "images/img_00000_a.png"),
                                new DocNode(2, "text", null, "正文", null)),
                        Map.of()));
        String vlJsonl = "{\"image\":\"img_00000_a.png\",\"desc\":\"流程图描述\"}\n";
        when(storage.getOptional("2026-11-25/ab12cd34/" + DocIngestService.VL_SIDECAR))
                .thenReturn(Optional.of(new ByteArrayInputStream(vlJsonl.getBytes(StandardCharsets.UTF_8))));
        var file = new MinioStorageService.DownloadedFile("2026-11-25/ab12cd34/x.docx",
                "x.docx", 100L, "application/octet-stream",
                new ByteArrayInputStream(new byte[0]));

        service.ingest(file);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        // H3 是首节点（桶空 flush 跳过）→ 单块：H3 标题 + [图:...] + 正文同块
        String text = captor.getValue().get(0).getText();
        assertThat(text).contains("## 第1章").contains("[图: 流程图描述]").contains("正文");
    }

    @Test
    @DisplayName("无旁挂：getOptional 按约定名查询两目录文件，缺省不挡入库")
    void ingest_noSidecars_queriesConventionNames() throws Exception {
        when(parseService.parse(any(), any()))
                .thenReturn(new ParseService.ParseResult(
                        List.of(new DocNode(0, "text", null, "纯文本", null)), Map.of()));
        var file = new MinioStorageService.DownloadedFile("d/x.docx", "x.docx", 1L,
                "application/octet-stream", new ByteArrayInputStream(new byte[0]));

        service.ingest(file);

        verify(storage).getOptional(eq("d/" + DocIngestService.OCR_SIDECAR));
        verify(storage).getOptional(eq("d/" + DocIngestService.VL_SIDECAR));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore).add(captor.capture());
        assertThat(captor.getValue().get(0).getText()).doesNotContain("[图:");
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
        var file = new MinioStorageService.DownloadedFile("f/x.docx", "x.docx", 1L,
                "application/octet-stream", new ByteArrayInputStream(new byte[0]));

        service.ingest(file);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).add(captor.capture());
        List<List<Document>> batches = captor.getAllValues();
        // 66 块（H3 孤儿 + 65 内容块）→ 64 + 2 两批
        assertThat(batches).hasSize(2);
        assertThat(batches.get(0)).hasSize(64);
        assertThat(batches.get(1)).hasSize(2);
    }
}
