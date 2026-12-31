package com.kb.pipeline.scheduler;

import com.kb.pipeline.VlService;
import com.kb.repo.DocStatus;
import com.kb.repo.ImageStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImage;
import com.kb.repo.KbImageRepository;
import com.kb.storage.MinioStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 图级摄取引擎（v4 核心，设计见 docs/图级摄取管道设计.md 第三/五/六章）：
 * fixedDelay 轮询（默认 1min，不并发叠加），三步合一（2026-12-31 Kafka 退役，
 * 原步骤4「停滞重发事件」随事件面一起消亡——DB 行即事件，轮询者天然不丢）：
 *
 * 1. 回炉：running 超 stale-running(5min) → pending（消费者/VL 后崩溃残留兜底）
 * 2. 拉取：原子认领 pending∪failed(fail_count&lt;3) ORDER BY file_id,image_key LIMIT pull-limit，
 *    逐张：MinIO 取字节 → VL 描述 → done(+desc，空响应×2 亦终态 desc=null) / failed+1 / failed_final
 * 3. 完成判定：按 fileId 聚合 kb_image，ingesting 文档全终态时——
 *    failed_final 占比 > fail-ratio → 文档 failed（不入库）；否则文档 → chunking
 *    （IngestCoordinator 认领 chunking 行接手切块入库）
 *
 * 失败分类铁律（第六章）：默认 A（failed 可重派），仅确定性证据判 B（failed_final）：
 * magic 校验在拆分段已拦；此处 MinIO NoSuchKey → B、VL 4xx 拒绝解码 → B、其余（网络
 * 抖动/5xx/ollama 挂/未知）一律 A。跨系统调用（VL/MinIO）绝不进事务。
 */
@Slf4j
@Component
public class PipelineScheduler {

    private final KbDocumentRepository docRepo;
    private final KbImageRepository imageRepo;
    private final MinioStorageService storage;
    private final VlService vlService;

    private final int pullLimit;
    private final Duration staleRunning;
    private final double failRatio;
    private final int maxFailCount;

    public PipelineScheduler(KbDocumentRepository docRepo, KbImageRepository imageRepo,
                             MinioStorageService storage, VlService vlService,
                             @Value("${kb.pipeline.scheduler.pull-limit:200}") int pullLimit,
                             @Value("${kb.pipeline.scheduler.stale-running:PT5M}") Duration staleRunning,
                             @Value("${kb.pipeline.scheduler.fail-ratio:0.3}") double failRatio,
                             @Value("${kb.pipeline.scheduler.max-fail-count:3}") int maxFailCount) {
        this.docRepo = docRepo;
        this.imageRepo = imageRepo;
        this.storage = storage;
        this.vlService = vlService;
        this.pullLimit = pullLimit;
        this.staleRunning = staleRunning;
        this.failRatio = failRatio;
        this.maxFailCount = maxFailCount;
    }

    /** 三步各自兜异常：一步炸不拖累同轮后续步骤（@Scheduled 对异常只记日志，下轮照常）。 */
    @Scheduled(fixedDelayString = "${kb.pipeline.scheduler.interval:60000}")
    public void tick() {
        try {
            reviveStaleRunning();
        } catch (RuntimeException e) {
            log.error("回炉步骤失败", e);
        }
        try {
            pullAndProcess();
        } catch (RuntimeException e) {
            log.error("拉取/处理步骤失败", e);
        }
        try {
            finalizeDocuments();
        } catch (RuntimeException e) {
            log.error("完成判定步骤失败", e);
        }
    }

    /** 步骤1：running 超时回炉 pending。 */
    void reviveStaleRunning() {
        int revived = imageRepo.reviveStaleRunning(LocalDateTime.now().minus(staleRunning));
        if (revived > 0) {
            log.warn("running 超 {} 回炉 pending: {} 行（消费者崩溃残留）", staleRunning, revived);
        }
    }

    /** 步骤2：原子认领 → 逐张 VL。VL 单图 ~14s，GPU 串行是唯一瓶颈（设计第九章）。 */
    void pullAndProcess() {
        String token = UUID.randomUUID().toString();
        int claimed = imageRepo.claimBatch(token, maxFailCount, pullLimit);
        if (claimed == 0) return;
        List<KbImage> batch = imageRepo.findByWorkerTokenAndStatus(token, ImageStatus.RUNNING);
        log.info("认领 {} 张（上限 {}），开始逐张描述", batch.size(), pullLimit);
        int done = 0, failed = 0;
        for (KbImage img : batch) {
            try {
                if (processImage(img)) done++;
                else failed++;
            } catch (RuntimeException e) {
                // 单图兜底：任何未分类异常默认 A（宁可多试不可错杀，设计第六章）
                log.warn("单图处理异常，判 A 重派: {} {}", img.getFileId(), img.getImageKey(), e);
                markFailed(img, "unclassified: " + e.getMessage());
                failed++;
            }
        }
        log.info("本轮完成: done={} failed(含重派)={}", done, failed);
    }

    /** @return true=成功终态（done）；false=失败路径（failed/failed_final） */
    boolean processImage(KbImage img) {
        String dir = dirOf(img.getFileId());
        byte[] bytes;
        try (var in = storage.getOptional(dir + img.getImageKey()).orElse(null)) {
            if (in == null) {
                finalFail(img, "object not found in minio");        // B：确定性缺失
                return false;
            }
            bytes = in.readAllBytes();
        } catch (java.io.IOException e) {
            markFailed(img, "minio get io: " + e.getMessage());     // 读流中断 → A
            return false;
        } catch (IllegalStateException e) {
            markFailed(img, "minio get: " + e.getMessage());        // 网络/服务异常 → A
            return false;
        }

        String desc;
        try {
            desc = describeWithRetry(bytes, mimeOf(img.getImageKey()));
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is4xxClientError()) {
                finalFail(img, "vl decode rejected: " + e.getMessage());  // B：VL 拒收
            } else {
                markFailed(img, "vl http " + e.getStatusCode().value());  // 5xx → A
            }
            return false;
        } catch (RuntimeException e) {
            markFailed(img, "vl " + e.getClass().getSimpleName() + ": " + e.getMessage());  // 默认 A
            return false;
        }
        markDone(img, desc);  // desc 可为 null：空响应×2 也是合法终态结论
        return true;
    }

    /** 单图描述，失败重试 1 次；两次皆空返回 null（→ done + desc=null）。异常透传给分类层。 */
    private String describeWithRetry(byte[] image, String mime) {
        try {
            String d = vlService.describe(image, mime);
            if (d != null) return d;
            log.warn("VL 空响应，重试一次");
        } catch (RuntimeException e) {
            log.warn("VL 调用失败，重试一次: {}", e.getMessage());
        }
        String d = vlService.describe(image, mime);
        if (d == null) {
            log.info("VL 空响应×2，终态 done+desc=null（内容无语义）");
        }
        return d;
    }

    private void markDone(KbImage img, String desc) {
        img.setStatus(ImageStatus.DONE);
        img.setVlDesc(desc);
        img.setWorkerToken(null);
        img.setError(null);
        img.setUpdatedAt(LocalDateTime.now());
        imageRepo.save(img);
    }

    /** A 类：fail_count+1，达 max-fail-count 终态化（毒丸兜底，永不再拉）。 */
    private void markFailed(KbImage img, String reason) {
        img.setFailCount(img.getFailCount() + 1);
        boolean finalFail = img.getFailCount() >= maxFailCount;
        img.setStatus(finalFail ? ImageStatus.FAILED_FINAL : ImageStatus.FAILED);
        img.setError(truncate(reason));
        img.setWorkerToken(null);
        img.setUpdatedAt(LocalDateTime.now());
        imageRepo.save(img);
        log.warn("图处理失败({}): {} {} fail_count={}", finalFail ? "终态" : "重派",
                img.getFileId(), img.getImageKey(), img.getFailCount());
    }

    /** B 类：直接终态，不再消耗 VL 调用。 */
    private void finalFail(KbImage img, String reason) {
        img.setStatus(ImageStatus.FAILED_FINAL);
        img.setError(truncate(reason));
        img.setWorkerToken(null);
        img.setUpdatedAt(LocalDateTime.now());
        imageRepo.save(img);
        log.warn("图终态失败(B): {} {} reason={}", img.getFileId(), img.getImageKey(), reason);
    }

    /**
     * 步骤3：ingesting 文档按 fileId 聚合判定（全终态才推进；顺带刷新计数供观测）。
     * 一条 GROUP BY 全量聚合 + 内存分组：查询次数与并发文档数无关（去 N+1）。
     */
    void finalizeDocuments() {
        List<KbDocument> docs = docRepo.findByStatus(DocStatus.INGESTING);
        if (docs.isEmpty()) return;
        Map<String, Map<ImageStatus, Long>> statByDoc = new HashMap<>();
        for (Object[] row : imageRepo.countAllGroupedByDocAndStatus()) {
            statByDoc.computeIfAbsent((String) row[0], k -> new HashMap<>())
                    .put(ImageStatus.valueOf((String) row[1]), (Long) row[2]);
        }
        for (KbDocument doc : docs) {
            Map<ImageStatus, Long> stat = statByDoc.getOrDefault(doc.getFileId(), Map.of());
            long unsettled = stat.getOrDefault(ImageStatus.PENDING, 0L)
                    + stat.getOrDefault(ImageStatus.RUNNING, 0L)
                    + stat.getOrDefault(ImageStatus.FAILED, 0L);
            long doneN = stat.getOrDefault(ImageStatus.DONE, 0L);
            long finalFailN = stat.getOrDefault(ImageStatus.FAILED_FINAL, 0L);
            doc.setDoneImages((int) doneN);
            doc.setFailedImages((int) finalFailN);
            doc.setUpdatedAt(LocalDateTime.now());

            if (unsettled > 0) {          // 未全终态：只刷计数，下轮再看
                docRepo.save(doc);
                continue;
            }
            int total = doc.getTotalImages();
            if (total > 0 && finalFailN > total * failRatio) {
                doc.setStatus(DocStatus.FAILED);   // 判系统级故障，不入库
                docRepo.save(doc);
                log.warn("文档失败不入库（failed_final 占比超标）: {} {}/{} > {}",
                        doc.getFileId(), finalFailN, total, failRatio);
                continue;
            }
            doc.setStatus(DocStatus.CHUNKING);     // 已判定待入库；degraded 由切块段完成时标注
            docRepo.save(doc);
            log.info("文档全终态，转切块入库（IngestCoordinator 认领）: {} total={} done={} failed_final={}{}",
                    doc.getFileId(), total, doneN, finalFailN,
                    finalFailN > 0 ? "（降级）" : "");
        }
    }

    private static String truncate(String s) {
        return s == null ? null : s.substring(0, Math.min(s.length(), 512));
    }

    private static String dirOf(String object) {
        int slash = object.lastIndexOf('/');
        return slash >= 0 ? object.substring(0, slash + 1) : "";
    }

    /** 后缀 → MIME（抽图来源是 docx 内嵌图片，png/jpeg 为主）。 */
    static String mimeOf(String imagePath) {
        String lower = imagePath.toLowerCase();
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".bmp")) return "image/bmp";
        return "image/png";
    }
}
