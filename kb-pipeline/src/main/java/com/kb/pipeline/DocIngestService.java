package com.kb.pipeline;

import com.kb.repo.DocStatus;
import com.kb.repo.ImageStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImage;
import com.kb.repo.KbImageRepository;
import com.kb.storage.MinioStorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档入库编排（阶段B）：parse 结构化 → 查 DB 取图描述 → chunk 切块 → embedding + Milvus 入库
 * → 文档置 ready / degraded。
 *
 * 每个切块转成一个 {@link Document}：id=稳定 chunk id，元数据携带 chunk_id/section_path/
 * doc_index/images/file_id，检索命中后可溯源、可按 file_id 过滤重建。
 * embedding 由 VectorStore 内部调 ollama bge-m3（见 application.yml spring.ai.*）。
 *
 * 图片描述（v4）：唯一来源 = kb_image.vl_desc（Scheduler 已算完落库），按 image_key
 * （=DocNode.imagePath）一次取全注入 [图: ...]；failed_final 的图无描述、其 image 节点
 * 退化为普通占位，不挡入库。Milvus 先按 file_id 删后插（消息重投/判定重发幂等重入）。
 * 完成置状态在入库成功之后——失败抛出走 Kafka 重试链，文档停在 chunking 不误标 ready。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocIngestService {

    /**
     * 单批入库条数：spring-ai 的 vectorStore.add 会把整批文本打包成一次 /api/embed 请求，
     * 一把梭全量批在文档大时又慢又脆（超时/413 连坐整批，失败即全量重嵌）。分批控制单请求
     * 体量与失败放大半径，进度日志顺带可观测。
     */
    static final int EMBED_BATCH = 64;

    private final ParseService parseService;
    private final ChunkService chunkService;
    private final VectorStore vectorStore;
    private final KbImageRepository imageRepo;
    private final KbDocumentRepository docRepo;
    private final DocVersionService versionService;

    public void ingest(MinioStorageService.DownloadedFile file) {
        var parsed = parseService.parse(file.stream(), file.filename());
        Map<String, String> imageText = loadDescFromDb(file.fileId());
        List<Chunk> chunks = chunkService.chunk(file.fileId(), parsed.nodes(), imageText);
        List<Document> docs = chunks.stream()
                .map(c -> new Document(c.id(), c.text(), Map.of(
                        "chunk_id", c.id(),
                        "section_path", c.sectionPath(),
                        "doc_index", c.docIndex(),
                        "images", c.images(),
                        "file_id", file.fileId())))
                .toList();
        // Milvus insert 是追加语义：先按 file_id 清旧块再插，重投/重发不留重复（幂等重入）
        vectorStore.delete("file_id == '" + file.fileId() + "'");
        for (int i = 0; i < docs.size(); i += EMBED_BATCH) {
            vectorStore.add(List.copyOf(docs.subList(i, Math.min(i + EMBED_BATCH, docs.size()))));
            log.info("入库进度: {}/{} 块", Math.min(i + EMBED_BATCH, docs.size()), docs.size());
        }
        markIngested(file.fileId());
        log.info("已入库: file={} chunks={} 描述图数={}", file.fileId(), chunks.size(), imageText.size());
    }

    /** kb_image 的 done 且有描述行 → Map（key=DocNode.imagePath，阶段B注入 [图: ...]）。 */
    private Map<String, String> loadDescFromDb(String fileId) {
        Map<String, String> desc = new HashMap<>();
        for (KbImage img : imageRepo.findByFileId(fileId)) {
            if (img.getStatus() == ImageStatus.DONE && img.getVlDesc() != null) {
                desc.put(img.getImageKey(), img.getVlDesc());
            }
        }
        return Map.copyOf(desc);
    }

    /**
     * 入库落定后置终态：有 failed_final（缺失图）→ degraded 降级入库，否则 ready。
     *
     * 版本自查（V1）：落终态前对台账——同名逻辑文档的当前版已不是我（上传了更新版），
     * 则本次入库是过期旧版：置 superseded + 清块退场，不置 ready（块刚插过先删掉）。
     * 我若是当前版 → 正常置终态，并顺带清同名的旧版代次（先入后删：我已成，旧版可清）。
     */
    private void markIngested(String fileId) {
        LocalDateTime now = LocalDateTime.now();
        docRepo.findById(fileId).ifPresent(doc -> {
            // V2 删除防线：管道推进期间被删除/已退场（行状态已被置位）→ 清掉刚插的块
            // 直接离开，不置终态（挡住「删除后消费者迟到跑完又复活成 ready」）
            if (doc.getStatus() == DocStatus.DELETED || doc.getStatus() == DocStatus.SUPERSEDED) {
                vectorStore.delete("file_id == '" + fileId + "'");
                imageRepo.deleteByFileId(fileId);
                log.info("入库完成但文档已退场（{}），清块离开: file={}", doc.getStatus(), fileId);
                return;
            }
            var newer = versionService.current(doc.getFilename())
                    .filter(v -> !v.getFileId().equals(fileId));
            if (newer.isPresent()) {
                doc.setStatus(DocStatus.SUPERSEDED);
                doc.setUpdatedAt(now);
                docRepo.save(doc);
                vectorStore.delete("file_id == '" + fileId + "'");
                imageRepo.deleteByFileId(fileId);
                log.info("旧版退场（被 v{} 取代，块已清）: file={}", newer.get().getVersion(), fileId);
                return;
            }
            boolean degraded = doc.getFailedImages() > 0;
            doc.setStatus(degraded ? DocStatus.DEGRADED : DocStatus.READY);
            doc.setUpdatedAt(now);
            docRepo.save(doc);
            if (degraded) {
                log.warn("文档降级入库（有缺失图）: file={} failed_images={}", fileId, doc.getFailedImages());
            }
            purgeSupersededSiblings(fileId, doc.getFilename(), now);
        });
    }

    /** 清同逻辑文档的旧代次行：仍在管道中的跳过（其 markIngested 自查自清），终态的删块退场。 */
    private void purgeSupersededSiblings(String currentFileId, String filename, LocalDateTime now) {
        for (KbDocument old : docRepo.findAllByNormalizedName(filename)) {
            if (old.getFileId().equals(currentFileId) || old.getStatus() == DocStatus.SUPERSEDED) {
                continue;
            }
            if (old.getStatus() == DocStatus.PENDING || old.getStatus() == DocStatus.INGESTING
                    || old.getStatus() == DocStatus.CHUNKING) {
                continue; // 旧版竟还在管道里（极端竞态）：等它完成时自查退场
            }
            var wasStatus = old.getStatus();
            vectorStore.delete("file_id == '" + old.getFileId() + "'");
            imageRepo.deleteByFileId(old.getFileId());
            old.setStatus(DocStatus.SUPERSEDED);
            old.setUpdatedAt(now);
            docRepo.save(old);
            log.info("清理旧版（新版已成，旧版退场）: file={} 旧状态={}", old.getFileId(), wasStatus);
        }
    }
}
