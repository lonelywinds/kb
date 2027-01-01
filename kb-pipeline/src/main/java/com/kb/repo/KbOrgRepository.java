package com.kb.repo;

import org.springframework.data.jpa.repository.JpaRepository;

/** 组织树仓储：全量读进内存（OrgTreeService 缓存），无需派生查询。 */
public interface KbOrgRepository extends JpaRepository<KbOrg, Long> {
}
