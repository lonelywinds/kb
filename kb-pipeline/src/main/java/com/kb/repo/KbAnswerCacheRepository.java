package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 问答缓存访问：按 question_hash 精确命中（get），同 key put 覆盖（upsert 语义靠 save）。
 */
public interface KbAnswerCacheRepository extends JpaRepository<KbAnswerCache, String> {
}
