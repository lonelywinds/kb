package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

/** 目录自动上传账本：存在性查询（去重判定）即可。 */
public interface KbAutoIngestRepository extends JpaRepository<KbAutoIngest, String> {
}
