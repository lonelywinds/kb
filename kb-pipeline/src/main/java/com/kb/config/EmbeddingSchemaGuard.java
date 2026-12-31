package com.kb.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 向量口径守门（2026-12-31，embedding 在线化配套）：collection 名必须携带当前 embedding
 * 配置的标识 tag（kb.embedding-tag）。embedding 模型/推理栈的变更 = 向量口径变更，必须建
 * 新 collection 全量重嵌——同库混嵌（旧块旧口径、新块新口径）时查询只能对齐一种口径，
 * 另一部分块的相似度退化为噪声，topK 竞争被污染，检索静默劣化且无报错。
 *
 * 把这条纪律从"文档约定"变成机器护栏：配置漂移（改了 embedding 模型/供应商却没建新库）
 * 在启动瞬间被拒，而不是上线后靠评估集发现检索变差。一致性容差救不了混库——即便两路
 * 实测余弦 0.9999（2026-12-31 bge-m3 实测），那也只是"同模型不同栈"的特例，规范不允许
 * 依赖它。
 */
@Component
public class EmbeddingSchemaGuard {

    public EmbeddingSchemaGuard(
            @Value("${spring.ai.vectorstore.milvus.collection-name}") String collectionName,
            @Value("${kb.embedding-tag}") String embeddingTag) {
        if (!collectionName.contains(embeddingTag)) {
            throw new IllegalStateException(String.format(
                    "向量口径不匹配：collection [%s] 不含当前 embedding 标识 [%s]。"
                            + "换嵌入模型/供应商属于口径变更——建新 collection 全量重嵌并更新"
                            + "kb.embedding-tag，禁止在旧库上继续写入（同库混嵌=检索静默劣化）",
                    collectionName, embeddingTag));
        }
    }
}
