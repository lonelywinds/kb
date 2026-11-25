package com.kb.web.service;

import com.kb.pipeline.Chunk;
import com.kb.pipeline.ChunkService;
import com.kb.pipeline.ImageTextLoader;
import com.kb.pipeline.ParseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 文档入库编排：parse 结构化 → 旁挂图片描述 → chunk 切块 → embedding + Milvus 入库。
 *
 * 每个切块转成一个 {@link Document}：id=稳定 chunk id，元数据携带 chunk_id/section_path/
 * doc_index/images/file_id，检索命中后可溯源、可按 file_id 过滤重建。
 * embedding 由 VectorStore 内部调 ollama bge-m3（见 application.yml spring.ai.*），
 * Milvus collection（kb_chunks_springai）由 initialize-schema 自动建表。
 *
 * 图片描述：OCR/VL 结果作为旁挂对象与主文档同 uuid 目录（{fileId目录}/ocr_results.jsonl /
 * vl_results.jsonl，上传时可选附带），缺失按无描述处理不挡入库；key 对齐 DocNode.imagePath
 * 由 {@link ImageTextLoader} 完成，稀疏过滤/VL 覆盖在 ChunkService.mergeImageText。
 * 任何一步失败直接抛出 → Kafka 非阻塞重试链接管。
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

    /** OCR/VL 旁挂对象固定名（与主文档同 uuid 目录）。 */
    public static final String OCR_SIDECAR = "ocr_results.jsonl";
    public static final String VL_SIDECAR = "vl_results.jsonl";

    private final ParseService parseService;
    private final ChunkService chunkService;
    private final VectorStore vectorStore;
    private final MinioStorageService storage;
    private final ImageTextLoader imageTextLoader;

    public void ingest(MinioStorageService.DownloadedFile file) {
        var parsed = parseService.parse(file.stream(), file.filename());
        Map<String, String> imageText = loadImageText(file.fileId());
        List<Chunk> chunks = chunkService.chunk(parsed.nodes(), imageText);
        List<Document> docs = chunks.stream()
                .map(c -> new Document(c.id(), c.text(), Map.of(
                        "chunk_id", c.id(),
                        "section_path", c.sectionPath(),
                        "doc_index", c.docIndex(),
                        "images", c.images(),
                        "file_id", file.fileId())))
                .toList();
        for (int i = 0; i < docs.size(); i += EMBED_BATCH) {
            vectorStore.add(List.copyOf(docs.subList(i, Math.min(i + EMBED_BATCH, docs.size()))));
            log.info("入库进度: {}/{} 块", Math.min(i + EMBED_BATCH, docs.size()), docs.size());
        }
        log.info("已入库: file={} chunks={} 描述图数={}", file.fileId(), chunks.size(), imageText.size());
    }

    /**
     * 从 MinIO 旁挂目录拉 OCR/VL 描述（{fileId目录}/ocr_results.jsonl / vl_results.jsonl），
     * 任一缺失按空处理。合并语义见 ChunkService.mergeImageText（OCR 稀疏过滤 + VL 覆盖）。
     */
    private Map<String, String> loadImageText(String fileId) {
        int slash = fileId.lastIndexOf('/');
        String dir = slash >= 0 ? fileId.substring(0, slash + 1) : "";
        var texts = imageTextLoader.parse(
                storage.getOptional(dir + OCR_SIDECAR).orElse(null),
                storage.getOptional(dir + VL_SIDECAR).orElse(null));
        Map<String, String> merged = chunkService.mergeImageText(texts.ocr(), texts.vl());
        if (!merged.isEmpty()) {
            log.info("旁挂描述: ocr={} vl={} 合并后={}", texts.ocr().size(), texts.vl().size(), merged.size());
        }
        return merged;
    }
}
