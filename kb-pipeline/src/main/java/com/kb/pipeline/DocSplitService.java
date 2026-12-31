package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.ImageStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImage;
import com.kb.repo.KbImageRepository;
import com.kb.storage.MinioStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 拆分（2026-12-31 Kafka 退役，自 DocSplitConsumer 提体）：文档 → 图级状态行。
 *
 * 流程：parse 抽图 → 二进制转存 MinIO {目录}/images/（检索后可回看原图）
 *   → magic 校验（坏图即 failed_final 落表，不进 VL 队列，0 次调用）
 *   → 事务内：DELETE 旧图行（重拆幂等）+ 批量 INSERT pending + 文档 → ingesting
 *
 * VL 推进不在本类（设计第三章）：图行进 kb_image 表后由 PipelineScheduler 轮询拉取。
 * vlEnabled=false 时不插图行（total_images=0）——文档直通推进，块内无 [图:] 描述。
 * 由 IngestCoordinator 认领 pending 文档驱动；异常上抛交协调器记次退避。
 */
@Slf4j
@Service
public class DocSplitService {

    private final ParseService parseService;
    private final MinioStorageService storage;
    private final KbDocumentRepository docRepo;
    private final KbImageRepository imageRepo;
    private final TransactionTemplate txTemplate;

    /** @Value 注入前的字段初值必须为 true（standalone new 不走注入，裸 boolean 默认 false 会静默直通）。 */
    @Value("${kb.pipeline.image-describe.enabled:true}")
    boolean vlEnabled = true;

    public DocSplitService(ParseService parseService, MinioStorageService storage,
                           KbDocumentRepository docRepo, KbImageRepository imageRepo,
                           PlatformTransactionManager txManager) {
        this.parseService = parseService;
        this.storage = storage;
        this.docRepo = docRepo;
        this.imageRepo = imageRepo;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    /** parse/转存（跨系统步骤，事务外）→ 幂等落表（唯一显式事务处，设计第八章）。 */
    public void split(String object, String filename) {
        String dir = dirOf(object);
        try (var file = storage.get(object)) {
            var parsed = parseService.parse(file.stream(), file.filename());
            Map<String, byte[]> images = vlEnabled ? parsed.images() : Map.of();

            // 图片转存 MinIO（key=DocNode.imagePath；覆盖写幂等，重拆不产生脏对象）
            images.forEach((path, bytes) ->
                    storage.uploadAs(dir + path, bytes.length, new ByteArrayInputStream(bytes)));

            LocalDateTime now = LocalDateTime.now();
            txTemplate.executeWithoutResult(tx -> {
                imageRepo.deleteByFileId(object);
                imageRepo.saveAll(images.entrySet().stream()
                        .map(e -> newImage(object, e.getKey(), e.getValue(), now))
                        .toList());
                KbDocument doc = docRepo.findById(object)
                        .orElseThrow(() -> new IllegalStateException(
                                "kb_document 缺行（上传接口应先登记）: " + object));
                doc.setStatus(DocStatus.INGESTING);
                doc.setTotalImages(images.size());
                doc.setDoneImages(0);
                doc.setFailedImages(0);
                doc.setUpdatedAt(now);
                docRepo.save(doc);
            });
            log.info("拆分完成: object={} 图总数={}", object, images.size());
        } catch (IOException e) {
            throw new IllegalStateException("文档流关闭失败: " + object, e);
        }
    }

    /** pending 行；magic 校验不过直接终态（B 类确定性坏图）。 */
    private KbImage newImage(String fileId, String path, byte[] bytes, LocalDateTime now) {
        KbImage img = KbImage.pending(fileId, path, now);
        if (!MagicBytes.isImage(bytes)) {
            img.setStatus(ImageStatus.FAILED_FINAL);
            img.setError("invalid image bytes: " + MagicBytes.describe(bytes));
        }
        return img;
    }

    private static String dirOf(String object) {
        int slash = object.lastIndexOf('/');
        return slash >= 0 ? object.substring(0, slash + 1) : "";
    }
}
