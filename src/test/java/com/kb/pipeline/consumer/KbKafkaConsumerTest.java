package com.kb.pipeline.consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.pipeline.DocIngestService;
import com.kb.storage.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * KbKafkaConsumer（阶段B）单测：storage/ingest 全 mock。
 * 钉行为：坏消息解析失败跳过（不进重试链——重试不会变合法）、正常消息取文件入库、
 * storage/ingest 异常外抛（交非阻塞重试链，main→retry→dlt）。
 */
class KbKafkaConsumerTest {

    private static final String FILE_ID = "2026-11-24/ab12cd34/x.docx";
    private static final String MSG =
            "{\"object\":\"" + FILE_ID + "\",\"filename\":\"x.docx\"}";

    private MinioStorageService storage;
    private DocIngestService docIngestService;
    private KbKafkaConsumer consumer;

    @BeforeEach
    void setUp() {
        storage = mock(MinioStorageService.class);
        docIngestService = mock(DocIngestService.class);
        consumer = new KbKafkaConsumer(new ObjectMapper(), storage, docIngestService);
    }

    private MinioStorageService.DownloadedFile downloaded() {
        return new MinioStorageService.DownloadedFile(FILE_ID, "x.docx", 3L,
                "application/octet-stream", new ByteArrayInputStream(new byte[]{1, 2, 3}));
    }

    @Test
    @DisplayName("坏消息（非 JSON）：解析失败记日志跳过，不触碰 storage/ingest，不抛")
    void onDocIngest_badMessage_skipped() throws Exception {
        consumer.onDocIngest("{not valid json");

        verify(storage, never()).get(any());
        verify(docIngestService, never()).ingest(any());
    }

    @Test
    @DisplayName("正常消息：按 object 取回文件 → ingest 入库")
    void onDocIngest_validMessage_ingests() throws Exception {
        MinioStorageService.DownloadedFile file = downloaded();
        when(storage.get(FILE_ID)).thenReturn(file);

        consumer.onDocIngest(MSG);

        verify(docIngestService).ingest(file);
    }

    @Test
    @DisplayName("MinIO 取文件失败：异常外抛 → 非阻塞重试链接管（不吞）")
    void onDocIngest_storageFails_rethrows() {
        when(storage.get(FILE_ID)).thenThrow(new IllegalStateException("获取文件失败: boom"));

        assertThatThrownBy(() -> consumer.onDocIngest(MSG))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("获取文件失败");
        verify(docIngestService, never()).ingest(any());
    }

    @Test
    @DisplayName("入库执行失败：异常外抛 → 重试链（阶段B先删后插，重试幂等）")
    void onDocIngest_ingestFails_rethrows() throws Exception {
        when(storage.get(FILE_ID)).thenReturn(downloaded());
        org.mockito.Mockito.doThrow(new RuntimeException("milvus down"))
                .when(docIngestService).ingest(any());

        assertThatThrownBy(() -> consumer.onDocIngest(MSG))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("milvus down");
    }
}
