package com.kb.web.service;

import com.kb.pipeline.Chunk;
import com.kb.pipeline.ChunkService;
import com.kb.pipeline.ParseService;
import com.kb.repo.DocStatus;
import com.kb.repo.ImageStatus;
import com.kb.repo.KbDocument;
import com.kb.repo.KbDocumentRepository;
import com.kb.repo.KbImage;
import com.kb.repo.KbImageRepository;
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

    public void ingest(MinioStorageService.DownloadedFile file) {
        var parsed = parseService.parse(file.stream(), file.filename());
        Map<String, String> imageText = loadDescFromDb(file.fileId());
        List<Chunk> chunks = chunkService.chunk(parsed.nodes(), imageText);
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

    /** 入库落定后置终态：有 failed_final（缺失图）→ degraded 降级入库，否则 ready。 */
    private void markIngested(String fileId) {
        LocalDateTime now = LocalDateTime.now();
        docRepo.findById(fileId).ifPresent(doc -> {
            boolean degraded = doc.getFailedImages() > 0;
            doc.setStatus(degraded ? DocStatus.DEGRADED : DocStatus.READY);
            doc.setUpdatedAt(now);
            docRepo.save(doc);
            if (degraded) {
                log.warn("文档降级入库（有缺失图）: file={} failed_images={}", fileId, doc.getFailedImages());
            }
        });
    }
}
