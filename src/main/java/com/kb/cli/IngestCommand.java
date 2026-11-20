package com.kb.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kb.model.Chunk;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.milvus.MilvusEmbeddingStore;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * 阶段2步骤10/12：chunks.jsonl → bge-m3 embedding → Milvus。
 * 幂等：每次全量重灌（drop collection 重建）。
 */
@Command(name = "ingest", description = "chunks.jsonl → Milvus（幂等全量重灌）")
public class IngestCommand implements Callable<Integer> {

    @Parameters(paramLabel = "CHUNKS", description = "chunks.jsonl")
    File chunks;

    static final String OLLAMA = "http://localhost:11434";
    static final String MILVUS_HOST = System.getenv().getOrDefault("MILVUS_HOST", "127.0.0.1");  // wslrelay劫持127.0.0.1时可改IP
    static final int MILVUS_PORT = 19530;
    static final String COLLECTION = "kb_chunks";
    static final int DIM = 1024;         // bge-m3
    static final int BATCH = 16;

    @Override
    public Integer call() throws Exception {
        List<Chunk> all = new ArrayList<>();
        try (var br = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(chunks), "UTF-8"))) {
            String line;
            ObjectMapper m = new ObjectMapper();
            while ((line = br.readLine()) != null) {
                if (!line.isBlank()) all.add(m.readValue(line, Chunk.class));
            }
        }
        System.out.println("chunks: " + all.size());

        EmbeddingModel emb = OllamaEmbeddingModel.builder()
                .baseUrl(OLLAMA).modelName("bge-m3").build();

        // 幂等：先删旧 collection
        try {
            io.milvus.client.MilvusServiceClient admin = new io.milvus.client.MilvusServiceClient(
                    io.milvus.param.ConnectParam.newBuilder()
                            .withHost(MILVUS_HOST).withPort(MILVUS_PORT).build());
            admin.dropCollection(io.milvus.param.collection.DropCollectionParam.newBuilder()
                    .withCollectionName(COLLECTION).build());
            admin.close();
            System.out.println("旧 collection 已删除，全量重灌");
        } catch (Exception e) {
            System.out.println("drop collection: " + e.getMessage());
        }

        EmbeddingStore<TextSegment> store = MilvusEmbeddingStore.builder()
                .host(MILVUS_HOST).port(MILVUS_PORT)
                .collectionName(COLLECTION)
                .dimension(DIM)
                .build();

        // Ollama bge-m3 默认 ctx≈2048 token，中文超长块切到 1200 字子段（保留元数据关联）
        List<TextSegment> segs = new ArrayList<>();
        for (Chunk c : all) {
            String t = c.text();
            if (t.length() <= 1200) {
                segs.add(toSeg(c));
            } else {
                for (int s = 0; s < t.length(); s += 1100) {
                    String piece = t.substring(s, Math.min(s + 1200, t.length()));
                    segs.add(TextSegment.from(piece,
                            Metadata.from("section", c.sectionPath())
                                    .put("doc_index", c.docIndex())
                                    .put("images", c.images() == null ? "" : c.images())
                                    .put("chunk_id", c.id())));
                }
            }
        }
        System.out.println("segments(切分后): " + segs.size());

        long t0 = System.currentTimeMillis();
        for (int i = 0; i < segs.size(); i += BATCH) {
            List<TextSegment> part = segs.subList(i, Math.min(i + BATCH, segs.size()));
            List<Embedding> vectors = emb.embedAll(part).content();
            store.addAll(vectors, part);
            int done = Math.min(i + BATCH, segs.size());
            if (done % (BATCH * 40) == 0 || done == segs.size()) {
                double speed = done / ((System.currentTimeMillis() - t0) / 1000.0);
                System.out.printf("%d/%d  %.1f seg/s  eta %.0fmin%n",
                        done, segs.size(), speed, (segs.size() - done) / speed / 60);
            }
        }

        // 自检：取第一块文本做一次检索
        Embedding q = emb.embed(all.get(0).text().substring(0, 200)).content();
        List<EmbeddingMatch<TextSegment>> hits = store.search(
                EmbeddingSearchRequest.builder().queryEmbedding(q).maxResults(3).build()).matches();
        System.out.println("自检检索 top1 score=" + String.format("%.3f", hits.get(0).score())
                + " id=" + hits.get(0).embedded().metadata().getString("chunk_id"));
        System.out.println("INGEST DONE");
        return 0;
    }

    private TextSegment toSeg(Chunk c) {
        return TextSegment.from(c.text(),
                Metadata.from("section", c.sectionPath())
                        .put("doc_index", c.docIndex())
                        .put("images", c.images() == null ? "" : c.images())
                        .put("chunk_id", c.id()));
    }
}
