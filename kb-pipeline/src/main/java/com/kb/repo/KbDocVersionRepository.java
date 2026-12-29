package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 文档版本台账访问：上传时变更检测（findById 读当前版）、删除同步时全量遍历。
 */
public interface KbDocVersionRepository extends JpaRepository<KbDocVersion, String> {
}
