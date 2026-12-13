package com.kb.pipeline.scheduler;

import com.kb.config.kafka.DocIngestTask;
import com.kb.config.kafka.KbKafkaProducer;
import com.kb.pipeline.VlService;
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
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PipelineScheduler 单测：repo/storage/VL/producer 全 mock。
 * 钉行为：认领后逐张处理的成功/失败分类（A 重派/B 终态/空响应终态）/毒丸 fail_count 递增/
 * 完成判定三叉（未全终态只刷计数/ratio 超标不入库/正常转 chunking）/pending 停滞重发。
 */
class PipelineSchedulerTest {

    private static final String FILE_ID = "2026-11-24/ab12cd34/x.docx";
    private static final String DIR = "2026-11-24/ab12cd34/";
    private static final String KEY = "images/img_00000_a.png";

    private KbDocumentRepository docRepo;
    private KbImageRepository imageRepo;
    private MinioStorageService storage;
    private VlService vlService;
    private KbKafkaProducer producer;
    private PipelineScheduler sched;

    @BeforeEach
    void setUp() {
        docRepo = mock(KbDocumentRepository.class);
        imageRepo = mock(KbImageRepository.class);
        storage = mock(MinioStorageService.class);
        vlService = mock(VlService.class);
        producer = mock(KbKafkaProducer.class);
        sched = new PipelineScheduler(docRepo, imageRepo, storage, vlService, producer,
                200, Duration.ofMinutes(5), Duration.ofMinutes(10), Duration.ofMinutes(30), 0.3, 3);
        // Mockito 默认 getOptional 返回 empty（NoSuchKey 语义）——用图的用例里显式 stub
    }

    /** 认领到的一张 running 图。 */
    private KbImage running(int failCount) {
        KbImage i = KbImage.pending(FILE_ID, KEY, LocalDateTime.now());
        i.setStatus(ImageStatus.RUNNING);
        i.setWorkerToken("tok");
        i.setFailCount(failCount);
        return i;
    }

    private void minioHasImage() {
        when(storage.getOptional(DIR + KEY)).thenReturn(Optional.of(
                new ByteArrayInputStream(new byte[]{1})));
    }

    @Test
    @DisplayName("回炉：reviveStaleRunning 以 now-5min 为阈值调用，回炉数>0 记日志")
    void reviveStaleRunning_usesThreshold() {
        LocalDateTime before = LocalDateTime.now();
        when(imageRepo.reviveStaleRunning(any())).thenReturn(2);

        sched.reviveStaleRunning();

        LocalDateTime after = LocalDateTime.now();
        verify(imageRepo).reviveStaleRunning(argThat(t ->
                !t.isBefore(before.minusMinutes(5).minusSeconds(1))
                        && !t.isAfter(after.minusMinutes(5).plusSeconds(1))));
    }

    @Test
    @DisplayName("拉取：无待处理行（认领 0）→ 直接返回，不触碰 MinIO/VL")
    void pull_zeroClaimed_noop() {
        when(imageRepo.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(0);

        sched.pullAndProcess();

        verify(storage, never()).getOptional(anyString());
        verify(vlService, never()).describe(any(), anyString());
    }

    @Test
    @DisplayName("成功：VL 有描述 → done+desc 落库，worker_token 清空")
    void pull_success_doneWithDesc() {
        KbImage img = running(0);
        when(imageRepo.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(1);
        when(imageRepo.findByWorkerTokenAndStatus(anyString(), eq(ImageStatus.RUNNING)))
                .thenReturn(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), eq("image/png"))).thenReturn("流程图：部署拓扑");

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.DONE);
        assertThat(img.getVlDesc()).isEqualTo("流程图：部署拓扑");
        assertThat(img.getWorkerToken()).isNull();
        verify(imageRepo).save(img);
    }

    @Test
    @DisplayName("空响应×2 → done+desc=null（合法终态结论），不判失败")
    void pull_emptyTwice_doneWithNullDesc() {
        KbImage img = running(0);
        when(imageRepo.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(1);
        when(imageRepo.findByWorkerTokenAndStatus(anyString(), eq(ImageStatus.RUNNING)))
                .thenReturn(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString())).thenReturn(null);

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.DONE);
        assertThat(img.getVlDesc()).isNull();
        verify(vlService, org.mockito.Mockito.times(2)).describe(any(), anyString());
    }

    @Test
    @DisplayName("A 类：VL 连接异常 → failed+failCount1（重派），不终态")
    void pull_connectException_markedFailedForRetry() {
        KbImage img = running(0);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString()))
                .thenThrow(new ResourceAccessException("connect timed out"));

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED);
        assertThat(img.getFailCount()).isEqualTo(1);
        assertThat(img.getError()).contains("connect timed out");
    }

    @Test
    @DisplayName("A 类 5xx：VL 服务不可用 → failed 重派（等恢复）")
    void pull_5xx_markedFailedForRetry() {
        KbImage img = running(1);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString()))
                .thenThrow(HttpServerErrorException.create(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, null, null, null, null));

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED);
        assertThat(img.getFailCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("毒丸：fail_count 已 2，再失败 +1=3 → failed_final 终态永不再拉")
    void pull_failCountReaches3_finalFail() {
        KbImage img = running(2);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString()))
                .thenThrow(new ResourceAccessException("still down"));

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED_FINAL);
        assertThat(img.getFailCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("B 类 4xx：VL 拒绝解码 → 直接 failed_final（不消耗重试轮次）")
    void pull_4xx_decodeRejected_finalFail() {
        KbImage img = running(0);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString()))
                .thenThrow(HttpClientErrorException.create(
                        org.springframework.http.HttpStatus.BAD_REQUEST, null, null, null, null));

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED_FINAL);
        assertThat(img.getFailCount()).isZero(); // B 类不递增：与毒丸语义区分
        assertThat(img.getError()).contains("vl decode rejected");
    }

    @Test
    @DisplayName("B 类 NoSuchKey：MinIO 对象缺失 → failed_final（确定性缺失）")
    void pull_objectMissing_finalFail() {
        KbImage img = running(0);
        claimOf(List.of(img));
        // getOptional 默认 empty = NoSuchKey 语义

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED_FINAL);
        assertThat(img.getError()).contains("object not found");
        verify(vlService, never()).describe(any(), anyString());
    }

    @Test
    @DisplayName("未分类异常默认 A：单图兜底不拖垮同轮其他图")
    void pull_unclassified_defaultsToA() {
        KbImage img = running(0);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString())).thenThrow(new NullPointerException("surprise"));

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED);
        assertThat(img.getFailCount()).isEqualTo(1);
    }

    private void claimOf(List<KbImage> batch) {
        when(imageRepo.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(batch.size());
        when(imageRepo.findByWorkerTokenAndStatus(anyString(), eq(ImageStatus.RUNNING)))
                .thenReturn(batch);
    }

    /** 判定输入：stub ingesting 文档清单 + 一条 SQL 全量聚合结果（file_id, status, count 行）。 */
    private java.util.List<KbDocument> ingestingDocs = List.of();

    private void statRows(Object[]... rows) {
        when(docRepo.findByStatus(DocStatus.INGESTING)).thenReturn(ingestingDocs);
        when(imageRepo.countAllGroupedByDocAndStatus()).thenReturn(List.of(rows));
    }

    private Object[] row(String fileId, String status, long n) {
        return new Object[]{fileId, status, n};
    }

    private KbDocument ingestingDoc(int total) {
        KbDocument doc = KbDocument.pending(FILE_ID, "x.docx", LocalDateTime.now());
        doc.setStatus(DocStatus.INGESTING);
        doc.setTotalImages(total);
        return doc;
    }

    @Test
    @DisplayName("未全终态：只刷新计数，不发 chunk 事件、状态不变")
    void finalize_unsettled_onlyRefreshesCounters() {
        KbDocument doc = ingestingDoc(4);
        ingestingDocs = List.of(doc);
        statRows(row(FILE_ID, "PENDING", 2), row(FILE_ID, "RUNNING", 1), row(FILE_ID, "FAILED", 1));

        sched.finalizeDocuments();

        verify(docRepo).save(doc);
        assertThat(doc.getDoneImages()).isZero();
        assertThat(doc.getStatus()).isEqualTo(DocStatus.INGESTING);
        verify(producer, never()).sendDocChunk(any());
    }

    @Test
    @DisplayName("全终态但 failed_final 超 30% → 文档 failed 不入库，不发 chunk 事件")
    void finalize_ratioExceeded_docFailed() {
        KbDocument doc = ingestingDoc(3);
        ingestingDocs = List.of(doc);
        statRows(row(FILE_ID, "DONE", 1), row(FILE_ID, "FAILED_FINAL", 2)); // 2/3 > 0.3

        sched.finalizeDocuments();

        assertThat(doc.getStatus()).isEqualTo(DocStatus.FAILED);
        verify(producer, never()).sendDocChunk(any());
    }

    @Test
    @DisplayName("全终态有少量 failed_final（≤30%）→ chunking + 发 chunk 事件（阶段B后降级）")
    void finalize_allDone_lowRatio_chunkingAndForward() {
        KbDocument doc = ingestingDoc(10);
        ingestingDocs = List.of(doc);
        statRows(row(FILE_ID, "DONE", 9), row(FILE_ID, "FAILED_FINAL", 1)); // 1/10 ≤ 0.3

        sched.finalizeDocuments();

        assertThat(doc.getStatus()).isEqualTo(DocStatus.CHUNKING);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<DocIngestTask> captor = ArgumentCaptor.forClass(DocIngestTask.class);
        verify(producer).sendDocChunk(captor.capture());
        assertThat(captor.getValue().object()).isEqualTo(FILE_ID);
        assertThat(doc.getDoneImages()).isEqualTo(9);
        assertThat(doc.getFailedImages()).isEqualTo(1);
    }

    @Test
    @DisplayName("纯文本文档（total=0，无图行）→ chunking 直通发事件")
    void finalize_textOnly_chunkingDirect() {
        KbDocument doc = ingestingDoc(0);
        ingestingDocs = List.of(doc);
        statRows(); // 聚合空：无任何图行

        sched.finalizeDocuments();

        assertThat(doc.getStatus()).isEqualTo(DocStatus.CHUNKING);
        verify(producer).sendDocChunk(any(DocIngestTask.class));
    }

    @Test
    @DisplayName("多文档同轮判定：一条聚合查询喂全部，各走各的分叉互不干扰")
    void finalize_multipleDocs_oneQueryOwnPaths() {
        String otherId = "2026-11-24/zz99yy/y.docx";
        KbDocument busy = ingestingDoc(4);
        KbDocument done = KbDocument.pending(otherId, "y.docx", LocalDateTime.now());
        done.setStatus(DocStatus.INGESTING);
        done.setTotalImages(2);
        ingestingDocs = List.of(busy, done);
        statRows(
                row(FILE_ID, "PENDING", 2), row(FILE_ID, "RUNNING", 2),   // busy：未全终态
                row(otherId, "DONE", 2));                                  // done：推进

        sched.finalizeDocuments();

        assertThat(busy.getStatus()).isEqualTo(DocStatus.INGESTING);
        assertThat(done.getStatus()).isEqualTo(DocStatus.CHUNKING);
        verify(imageRepo, org.mockito.Mockito.times(1))
                .countAllGroupedByDocAndStatus(); // 查询次数与文档数无关
        verify(producer).sendDocChunk(any(DocIngestTask.class));
    }

    @Test
    @DisplayName("pending 停滞超 10min：重发拆分事件 + updated_at 刷新（防下轮立刻再发）")
    void redispatch_stalePending_resendsAndTouches() {
        KbDocument doc = KbDocument.pending(FILE_ID, "x.docx",
                LocalDateTime.now().minusMinutes(11));
        when(docRepo.findByStatusAndUpdatedAtBefore(eq(DocStatus.PENDING), any()))
                .thenReturn(List.of(doc));

        sched.redispatchStale();

        verify(producer).sendDocImage(any(DocIngestTask.class));
        assertThat(doc.getUpdatedAt()).isAfter(LocalDateTime.now().minusMinutes(1));
        verify(docRepo).save(doc);
    }

    @Test
    @DisplayName("chunking 停滞超 30min：重发 chunk 事件（发送丢失/阶段B dlt 的自愈兜底）")
    void redispatch_staleChunking_resendsChunkEvent() {
        KbDocument doc = KbDocument.pending(FILE_ID, "x.docx",
                LocalDateTime.now().minusMinutes(31));
        doc.setStatus(DocStatus.CHUNKING);
        when(docRepo.findByStatusAndUpdatedAtBefore(eq(DocStatus.CHUNKING), any()))
                .thenReturn(List.of(doc));

        sched.redispatchStale();

        verify(producer).sendDocChunk(any(DocIngestTask.class));
        verify(producer, never()).sendDocImage(any(DocIngestTask.class));
        assertThat(doc.getUpdatedAt()).isAfter(LocalDateTime.now().minusMinutes(1));
        verify(docRepo).save(doc);
    }

    @Test
    @DisplayName("chunking 未停滞（大文档入库中）：不重发，不误触发")
    void redispatch_freshChunking_notResent() {
        when(docRepo.findByStatusAndUpdatedAtBefore(eq(DocStatus.CHUNKING), any()))
                .thenReturn(List.of());

        sched.redispatchStale();

        verify(producer, never()).sendDocChunk(any(DocIngestTask.class));
    }

    // ---- 边界补测：重试短路 / ratio 等值点 / truncate / 裸 fileId / IO 中断 / tick 隔离 / mime 矩阵 ----

    @Test
    @DisplayName("describeWithRetry 第一次成功：VL 只调一次（重试逻辑短路）")
    void pull_firstCallSuccess_singleVlCall() {
        KbImage img = running(0);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString())).thenReturn("一次就成了");

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.DONE);
        assertThat(img.getVlDesc()).isEqualTo("一次就成了");
        verify(vlService, org.mockito.Mockito.times(1)).describe(any(), anyString());
    }

    @Test
    @DisplayName("describeWithRetry 第一次异常：内部消化重试，第二次成功 → done（异常不外泄）")
    void pull_firstThrows_secondSucceeds_done() {
        KbImage img = running(0);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString()))
                .thenThrow(new ResourceAccessException("transient blip"))
                .thenReturn("第二次成了");

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.DONE);
        assertThat(img.getVlDesc()).isEqualTo("第二次成了");
        assertThat(img.getError()).isNull();
        verify(vlService, org.mockito.Mockito.times(2)).describe(any(), anyString());
    }

    @Test
    @DisplayName("fail-ratio 等值边界：3/10 恰等于 0.3（判定是『大于』而非『大于等于』）→ chunking")
    void finalize_ratioExactlyEqual_chunking() {
        KbDocument doc = ingestingDoc(10);
        ingestingDocs = List.of(doc);
        statRows(row(FILE_ID, "DONE", 7), row(FILE_ID, "FAILED_FINAL", 3)); // 3 == 10*0.3

        sched.finalizeDocuments();

        assertThat(doc.getStatus()).isEqualTo(DocStatus.CHUNKING);
        verify(producer).sendDocChunk(any(DocIngestTask.class));
        assertThat(doc.getFailedImages()).isEqualTo(3);
    }

    @Test
    @DisplayName("A 类 error 超 512 字符：truncate 到 512（error 列 varchar(512) 上限）")
    void markFailed_truncatesLongError() {
        KbImage img = running(0);
        claimOf(List.of(img));
        minioHasImage();
        when(vlService.describe(any(), anyString())).thenThrow(new RuntimeException("x".repeat(600)));

        sched.pullAndProcess();

        assertThat(img.getError()).hasSize(512);
    }

    @Test
    @DisplayName("fileId 无斜杠（裸文件名）：取图 key 不加目录前缀")
    void pull_bareFileId_noDirPrefix() {
        KbImage img = KbImage.pending("x.docx", KEY, LocalDateTime.now());
        img.setStatus(ImageStatus.RUNNING);
        img.setWorkerToken("tok");
        claimOf(List.of(img));
        when(storage.getOptional(KEY)).thenReturn(
                Optional.of(new ByteArrayInputStream(new byte[]{1})));
        when(vlService.describe(any(), anyString())).thenReturn("d");

        sched.pullAndProcess();

        verify(storage).getOptional(KEY); // 而非 "/images/..."
        assertThat(img.getStatus()).isEqualTo(ImageStatus.DONE);
    }

    @Test
    @DisplayName("MinIO 读流中断 IOException：判 A 重派（读中断≠确定性缺失）")
    void pull_ioException_markedFailed() throws Exception {
        KbImage img = running(0);
        claimOf(List.of(img));
        InputStream bad = new java.io.InputStream() {
            @Override public int read() {
                return -1;
            }
            @Override public byte[] readAllBytes() throws java.io.IOException {
                throw new java.io.IOException("stream aborted");
            }
        };
        when(storage.getOptional(DIR + KEY)).thenReturn(Optional.of(bad));

        sched.pullAndProcess();

        assertThat(img.getStatus()).isEqualTo(ImageStatus.FAILED);
        assertThat(img.getError()).contains("minio get io");
    }

    @Test
    @DisplayName("tick 单步炸不拖垮同轮：回炉抛异常后拉取/判定/重发三步照常执行")
    void tick_stepThrows_othersStillRun() {
        when(imageRepo.reviveStaleRunning(any())).thenThrow(new RuntimeException("db down"));
        when(imageRepo.claimBatch(anyString(), anyInt(), anyInt())).thenReturn(0);

        sched.tick(); // 不外抛

        verify(imageRepo).claimBatch(anyString(), anyInt(), anyInt());            // 拉取照常
        verify(docRepo).findByStatus(DocStatus.INGESTING);                        // 判定照常
        verify(docRepo).findByStatusAndUpdatedAtBefore(eq(DocStatus.PENDING), any()); // 重发照常
    }

    @Test
    @DisplayName("tick 拉取步骤炸：判定与重发仍执行（步骤间互不拖累）")
    void tick_pullThrows_finalizeAndRedispatchStillRun() {
        when(imageRepo.claimBatch(anyString(), anyInt(), anyInt()))
                .thenThrow(new RuntimeException("claim db down"));

        sched.tick();

        verify(docRepo).findByStatus(DocStatus.INGESTING);
        verify(docRepo).findByStatusAndUpdatedAtBefore(eq(DocStatus.CHUNKING), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "img_00000_a.jpg,image/jpeg",
            "img_00000_a.jpeg,image/jpeg",
            "IMG_00000_A.JPG,image/jpeg",
            "img_00000_a.gif,image/gif",
            "img_00000_a.bmp,image/bmp",
            "img_00000_a.png,image/png",
            "img_00000_a.webp,image/png", // 非白名单后缀默认 png
            "img_00000,image/png"})
    @DisplayName("mimeOf 后缀矩阵：jpg/jpeg（含大写）/gif/bmp 有映射，其余默认 png")
    void mimeOf_matrix(String key, String expected) {
        assertThat(PipelineScheduler.mimeOf(key)).isEqualTo(expected);
    }
}
