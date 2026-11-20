package com.kb.cli;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaEmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.milvus.MilvusEmbeddingStore;
import dev.langchain4j.data.embedding.Embedding;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.util.List;
import java.util.concurrent.Callable;

/**
 * 阶段3步骤13：基础 RAG 问答。
 * 检索 top5 → qwen2.5:7b 生成，回答附出处章节。
 */
@Command(name = "ask", description = "RAG 问答")
public class AskCommand implements Callable<Integer> {

    @Parameters(paramLabel = "QUESTION", description = "问题")
    String question;

    static final String SYSTEM = """
            你是一个技术知识库问答助手。严格遵守：
            1. 只依据下面提供的资料回答，资料里没有的内容就直说"知识库中没有相关内容"；
            2. 回答末尾列出引用的资料出处（章节路径）；
            3. 不编造、不脑补。""";

    @Override
    public Integer call() {
        EmbeddingModel emb = OllamaEmbeddingModel.builder()
                .baseUrl(IngestCommand.OLLAMA).modelName("bge-m3").build();
        EmbeddingStore<TextSegment> store = MilvusEmbeddingStore.builder()
                .host(IngestCommand.MILVUS_HOST).port(IngestCommand.MILVUS_PORT)
                .collectionName(IngestCommand.COLLECTION)
                .dimension(IngestCommand.DIM)
                .build();

        Response<Embedding> q = emb.embed(question);
        List<EmbeddingMatch<TextSegment>> hits = store.search(EmbeddingSearchRequest.builder()
                .queryEmbedding(q.content()).maxResults(5).build()).matches();

        if (hits.isEmpty() || hits.get(0).score() < 0.3) {
            System.out.println("（检索无足够相关的资料，top score="
                    + (hits.isEmpty() ? "n/a" : String.format("%.3f", hits.get(0).score())) + "）");
            return 0;
        }

        StringBuilder ctx = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            EmbeddingMatch<TextSegment> h = hits.get(i);
            Metadata md = h.embedded().metadata();
            ctx.append("--- 资料").append(i + 1).append(" [").append(md.getString("section")).append("] ---\n")
                    .append(h.embedded().text()).append("\n\n");
        }

        var chat = OllamaChatModel.builder()
                .baseUrl(IngestCommand.OLLAMA).modelName("qwen2.5:7b")
                .temperature(0.1d).build();
        String answer = ((dev.langchain4j.model.chat.ChatModel) chat).chat(List.of(
                dev.langchain4j.data.message.SystemMessage.from(SYSTEM),
                dev.langchain4j.data.message.UserMessage.from(
                        "问题：" + question + "\n\n资料：\n" + ctx))).aiMessage().text();

        System.out.println("===== 回答 =====");
        System.out.println(answer);
        System.out.println("\n===== 检索命中 =====");
        hits.forEach(h -> System.out.printf("  %.3f  %s%n",
                h.score(), h.embedded().metadata().getString("section")));
        return 0;
    }
}
