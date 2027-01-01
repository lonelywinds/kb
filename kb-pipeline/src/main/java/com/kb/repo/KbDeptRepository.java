package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

/** 部门树仓储：全量读进内存（OrgTreeService 缓存），无需派生查询。 */
public interface KbDeptRepository extends JpaRepository<KbDept, Long> {
}
