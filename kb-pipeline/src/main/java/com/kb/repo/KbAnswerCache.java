package com.kb.repo;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 问答缓存行（kb_answer_cache 表）：question_hash 精确命中，双重失效
 * （doc_fp 文档集指纹 + expires_at TTL）。表结构由 schema.sql 全权管理。
 */
@Entity
@Table(name = "kb_answer_cache")
@Getter
@Setter
public class KbAnswerCache {

    /** sha256(normalize(question))，主键。 */
    @Id
    @Column(name = "question_hash", length = 64)
    private String questionHash;

    @Column(name = "question", length = 1024, nullable = false)
    private String question;

    @Column(name = "answer", columnDefinition = "TEXT", nullable = false)
    private String answer;

    /** SearchHit[] 的 JSON（与回答引用严格一致）。 */
    @Column(name = "sources_json", columnDefinition = "TEXT", nullable = false)
    private String sourcesJson;

    @Column(name = "refused", nullable = false)
    private boolean refused;

    /** 写入时的文档集指纹（kb_doc_version + kb_document 终态行聚合）。 */
    @Column(name = "doc_fp", length = 64, nullable = false)
    private String docFp;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    public static KbAnswerCache of(String questionHash, String question, String answer,
                                   String sourcesJson, boolean refused, String docFp,
                                   LocalDateTime createdAt, LocalDateTime expiresAt) {
        KbAnswerCache c = new KbAnswerCache();
        c.questionHash = questionHash;
        c.question = question;
        c.answer = answer;
        c.sourcesJson = sourcesJson;
        c.refused = refused;
        c.docFp = docFp;
        c.createdAt = createdAt;
        c.expiresAt = expiresAt;
        return c;
    }
}
