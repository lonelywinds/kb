package com.kb.pipeline.scheduler;

import com.kb.pipeline.DocIngestService;
import com.kb.pipeline.DocSplitService;
import com.kb.repo.DocStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.storage.MinioStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 摄取协调器（2026-12-31 Kafka 退役后的事件面收编者）：fixedDelay 轮询
 * kb_document 状态机，认领 pending → 拆分、chunking → 切块入库。
 *
 * 替代原两跳 Kafka 事件（上传→kb-doc-image、判定→kb-doc-chunk）——DB 行本身就是
 * 事件：上传接口只落 pending 行，本协调器下一轮（默认 10s）认领；Kafka 的
 * at-least-once 由「状态行持久 + 认领幂等（拆分 deleteByFileId 重拆、入库先删后插）」
 * 等价顶替，且行比 offset 可见可排障。停滞重发兜底（原 PipelineScheduler 步骤4）
 * 随之消亡——轮询者天然不丢事件。
 *
 * 窗口语义（D1 滞留，承接 IngestWindowScheduler）：窗口外只跳过本协调器的两段
 * 认领（重活滞留在 pending/chunking 行里过夜），VL 推进（PipelineScheduler）不受
 * 门控——上游断水下游自然停，与旧 pause/resume 容器语义一致。
 *
 * 失败退避（替代 retry topic + dlt）：内存记次 + 冷却跳过。拆分失败 3 次置 failed
 * 终态（坏 docx 是确定性的，重试不变合法）；切块入库失败永不终态、每 5min 无限重试
 * （parse 在拆分段已验证过，此段失败=嵌入/Milvus 基础设施态，重试迟早自愈；
 * 代价是 stuck 行靠日志暴露）。重启清零计数（保守方向：多试不错杀）。
 *
 * 单线程语义：与 PipelineScheduler 等共享 Boot 默认单线程调度器，fixedDelay 不
 * 叠加——整个摄取链全局串行，与旧单分区 Kafka 等价且更强。
 */
@Slf4j
@Component
public class IngestCoordinator {

    private final KbDocumentRepository docRepo;
    private final DocSplitService splitService;
    private final MinioStorageService storage;
    private final DocIngestService ingestService;

    private final boolean windowEnabled;
    private final LocalTime windowStart;
    private final LocalTime windowEnd;
    private final int splitMaxAttempts;
    private final Duration splitBackoff;
    private final Duration chunkBackoff;

    /** fileId → 失败记次（内存态，重启清零）。包可见：单测直接拨 lastTry 模拟冷却过期。 */
    final Map<String, Attempt> attempts = new HashMap<>();

    record Attempt(int count, LocalDateTime lastTry) {}

    public IngestCoordinator(KbDocumentRepository docRepo, DocSplitService splitService,
                             MinioStorageService storage, DocIngestService ingestService,
                             @Value("${kb.pipeline.ingest-window.enabled:false}") boolean windowEnabled,
                             @Value("${kb.pipeline.ingest-window.start:02:00}") String windowStart,
                             @Value("${kb.pipeline.ingest-window.end:06:00}") String windowEnd,
                             @Value("${kb.pipeline.coordinator.split-max-attempts:3}") int splitMaxAttempts,
                             @Value("${kb.pipeline.coordinator.split-backoff:PT10M}") Duration splitBackoff,
                             @Value("${kb.pipeline.coordinator.chunk-backoff:PT5M}") Duration chunkBackoff) {
        this.docRepo = docRepo;
        this.splitService = splitService;
        this.storage = storage;
        this.ingestService = ingestService;
        this.windowEnabled = windowEnabled;
        this.windowStart = LocalTime.parse(windowStart);
        this.windowEnd = LocalTime.parse(windowEnd);
        this.splitMaxAttempts = splitMaxAttempts;
        this.splitBackoff = splitBackoff;
        this.chunkBackoff = chunkBackoff;
    }

    @Scheduled(fixedDelayString = "${kb.pipeline.coordinator.interval-ms:10000}")
    public void tick() {
        tickAt(LocalTime.now());
    }

    /** 时间参数化供单测固定时钟；两段各自兜异常，一段炸不拖累另一段。 */
    void tickAt(LocalTime now) {
        if (windowEnabled && !inWindow(now)) {
            return; // 窗口外滞留：pending/chunking 行原地过夜，次日凌晨窗口内自动推进
        }
        try {
            splitStage();
        } catch (RuntimeException e) {
            log.error("拆分段失败", e);
        }
        try {
            chunkStage();
        } catch (RuntimeException e) {
            log.error("切块段失败", e);
        }
    }

    /** 认领 pending（上传序）→ 拆分。失败记次退避，3 次终态 failed。 */
    void splitStage() {
        List<KbDocument> docs = docRepo.findByStatus(DocStatus.PENDING);
        for (KbDocument doc : docs) {
            String id = doc.getFileId();
            Attempt a = attempts.get(id);
            if (a != null && a.lastTry().isAfter(LocalDateTime.now().minus(splitBackoff))) {
                continue; // 冷却中
            }
            try {
                splitService.split(id, doc.getFilename());
                attempts.remove(id);
            } catch (RuntimeException e) {
                onAttempt(id, a, e, splitBackoff, () -> {
                    doc.setStatus(DocStatus.FAILED);
                    doc.setUpdatedAt(LocalDateTime.now());
                    docRepo.save(doc);
                });
            }
        }
    }

    /** 认领 chunking → 切块入库。失败只退避不终态（基础设施态，无限重试）。 */
    void chunkStage() {
        List<KbDocument> docs = docRepo.findByStatus(DocStatus.CHUNKING);
        for (KbDocument doc : docs) {
            String id = doc.getFileId();
            Attempt a = attempts.get(id);
            if (a != null && a.lastTry().isAfter(LocalDateTime.now().minus(chunkBackoff))) {
                continue;
            }
            try (var file = storage.get(id)) {
                ingestService.ingest(file);
                attempts.remove(id);
                log.info("切块入库完成: object={} filename={}", id, doc.getFilename());
            } catch (IOException e) {
                onAttempt(id, a, e, chunkBackoff, null);
            } catch (RuntimeException e) {
                onAttempt(id, a, e, chunkBackoff, null);
            }
        }
    }

    /** 失败记次：冷却内跳过由认领侧检查；split 段达上限走终态化回调，chunk 段传 null=无限重试。 */
    private void onAttempt(String id, Attempt prev, Exception e, Duration backoff, Runnable finalize) {
        int count = (prev == null ? 0 : prev.count()) + 1;
        attempts.put(id, new Attempt(count, LocalDateTime.now()));
        if (finalize != null && count >= splitMaxAttempts) {
            log.error("拆分连续失败 {} 次置 failed 终态: {} cause={}", count, id, e.getMessage());
            finalize.run();
            attempts.remove(id);
            return;
        }
        log.warn("处理失败第 {} 次（{} 后重试）: {} cause={}", count, backoff, id, e.getMessage());
    }

    /** 窗口判断（含跨午夜形态，如 22:00-04:00）：start 闭、end 开。自 IngestWindowScheduler 平移。 */
    boolean inWindow(LocalTime t) {
        if (!windowStart.isAfter(windowEnd)) {
            return !t.isBefore(windowStart) && t.isBefore(windowEnd);
        }
        return !t.isBefore(windowStart) || t.isBefore(windowEnd);
    }
}
