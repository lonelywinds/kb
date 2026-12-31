package com.kb.pipeline.scheduler;

import com.kb.pipeline.DocIngestService;
import com.kb.pipeline.DocSplitService;
import com.kb.repo.DocStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.storage.MinioStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IngestCoordinator 单测（Kafka 退役后的事件面收编者）：repo/split/storage/ingest 全 mock。
 * 钉行为：窗口门控（闭=滞留不认领）、拆分段成功/失败记次/3 次终态 failed/冷却跳过、
 * 切块段成功推进/失败退避不终态、tick 两段互不拖累、跨午夜窗口矩阵。
 */
class IngestCoordinatorTest {

    private static final String FILE_ID = "2026-12-31/ab12cd34/x.docx";

    private KbDocumentRepository docRepo;
    private DocSplitService splitService;
    private MinioStorageService storage;
    private DocIngestService ingestService;
    private IngestCoordinator coord;

    @BeforeEach
    void setUp() {
        docRepo = mock(KbDocumentRepository.class);
        splitService = mock(DocSplitService.class);
        storage = mock(MinioStorageService.class);
        ingestService = mock(DocIngestService.class);
        coord = newCoordinator(false, "02:00", "06:00");
    }

    private IngestCoordinator newCoordinator(boolean windowEnabled, String start, String end) {
        return new IngestCoordinator(docRepo, splitService, storage, ingestService,
                windowEnabled, start, end, 3, Duration.ofMinutes(10), Duration.ofMinutes(5));
    }

    private KbDocument doc(DocStatus status) {
        KbDocument d = KbDocument.pending(FILE_ID, "x.docx", LocalDateTime.now());
        d.setStatus(status);
        return d;
    }

    private void minioHasFile() {
        when(storage.get(FILE_ID)).thenReturn(new MinioStorageService.DownloadedFile(
                FILE_ID, "x.docx", 1L, "application/octet-stream",
                new ByteArrayInputStream(new byte[0])));
    }

    @Test
    @DisplayName("窗口关闭：两段认领都不发生（pending/chunking 行滞留过夜，D1 语义）")
    void tick_windowClosed_nothingClaimed() {
        IngestCoordinator gated = newCoordinator(true, "02:00", "06:00");

        gated.tickAt(LocalTime.NOON);

        verify(docRepo, never()).findByStatus(any(DocStatus.class));
        verify(splitService, never()).split(anyString(), anyString());
    }

    @Test
    @DisplayName("窗口开启：pending 文档被认领拆分")
    void tick_windowOpen_splitClaimed() {
        when(docRepo.findByStatus(DocStatus.PENDING)).thenReturn(List.of(doc(DocStatus.PENDING)));

        coord.tickAt(LocalTime.NOON);

        verify(splitService).split(FILE_ID, "x.docx");
    }

    @Test
    @DisplayName("拆分失败第 1/2 次：不终态，记次退避（10min 冷却内下轮跳过）")
    void splitStage_failUnderMax_backsOff() {
        when(docRepo.findByStatus(DocStatus.PENDING)).thenReturn(List.of(doc(DocStatus.PENDING)));
        doThrow(new IllegalStateException("parse boom")).when(splitService).split(anyString(), anyString());

        coord.splitStage();
        coord.splitStage(); // 冷却内：第二次不再调 split（记次 1，未达终态）

        verify(splitService).split(FILE_ID, "x.docx"); // 只真调了一次
        verify(docRepo, never()).save(any(KbDocument.class));
    }

    @Test
    @DisplayName("拆分第 3 次失败（冷却已过期）：置 failed 终态并落库")
    void splitStage_thirdFailureAfterCooldown_docFailed() {
        KbDocument d = doc(DocStatus.PENDING);
        when(docRepo.findByStatus(DocStatus.PENDING)).thenReturn(List.of(d));
        doThrow(new IllegalStateException("parse boom")).when(splitService).split(anyString(), anyString());

        coord.splitStage();  // 第 1 次失败，记次 1（now）
        // 拨 lastTry 回 11min 前（冷却过期）模拟时间流逝，同法走第 2、3 次
        coord.attempts.put(FILE_ID, new IngestCoordinator.Attempt(1, LocalDateTime.now().minusMinutes(11)));
        coord.splitStage();  // 第 2 次
        coord.attempts.put(FILE_ID, new IngestCoordinator.Attempt(2, LocalDateTime.now().minusMinutes(11)));
        coord.splitStage();  // 第 3 次 → 终态

        verify(splitService, org.mockito.Mockito.times(3)).split(FILE_ID, "x.docx");
        assertThat(d.getStatus()).isEqualTo(DocStatus.FAILED);
        verify(docRepo).save(d);
    }

    @Test
    @DisplayName("chunking 文档：取文件 → 切块入库")
    void chunkStage_chunkingDoc_ingested() throws Exception {
        when(docRepo.findByStatus(DocStatus.CHUNKING)).thenReturn(List.of(doc(DocStatus.CHUNKING)));
        minioHasFile();

        coord.chunkStage();

        verify(storage).get(FILE_ID);
        verify(ingestService).ingest(any(MinioStorageService.DownloadedFile.class));
    }

    @Test
    @DisplayName("切块失败：不终态（基础设施态），冷却内下轮跳过")
    void chunkStage_failure_backsOffNotTerminal() throws Exception {
        when(docRepo.findByStatus(DocStatus.CHUNKING)).thenReturn(List.of(doc(DocStatus.CHUNKING)));
        minioHasFile();
        doThrow(new RuntimeException("milvus down")).when(ingestService).ingest(any());

        coord.chunkStage();
        coord.chunkStage(); // 冷却内：不重试

        verify(ingestService).ingest(any(MinioStorageService.DownloadedFile.class));
        verify(docRepo, never()).save(any(KbDocument.class));
    }

    @Test
    @DisplayName("tick 拆分段炸：切块段照常执行（两段互不拖累）")
    void tick_splitStageThrows_chunkStageStillRuns() {
        when(docRepo.findByStatus(DocStatus.PENDING)).thenThrow(new RuntimeException("db down"));
        when(docRepo.findByStatus(DocStatus.CHUNKING)).thenReturn(List.of());
        minioHasFile();

        coord.tickAt(LocalTime.NOON); // 不外抛

        verify(docRepo).findByStatus(DocStatus.CHUNKING);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "02:00,06:00,03:00,true",   // 常规窗口内
            "02:00,06:00,01:59,false",  // start 前（闭区间：start 时刻才算开）
            "02:00,06:00,06:00,false",  // end 时刻已关（end 开区间）
            "22:00,04:00,23:30,true",   // 跨午夜：午夜前段
            "22:00,04:00,02:00,true",   // 跨午夜：午夜后段
            "22:00,04:00,12:00,false",  // 跨午夜：白天关闭
            "00:00,23:59,12:00,true"    // 全天窗口
    })
    @DisplayName("inWindow 矩阵：start 闭、end 开、跨午夜形态")
    void inWindow_matrix(String start, String end, String t, boolean expected) {
        IngestCoordinator c = newCoordinator(true, start, end);
        assertThat(c.inWindow(LocalTime.parse(t))).isEqualTo(expected);
    }
}
