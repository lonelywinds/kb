package com.kb.repo;

import jakarta.transaction.Transactional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * kb_image 访问：原子认领、超时回炉、完成判定聚合、阶段B取描述。
 *
 * 认领/回炉是 native UPDATE：JPQL 不支持 UPDATE ... ORDER BY ... LIMIT（认领），
 * 且两语句都是单行语义的批量状态迁移，走 SQL 直述最清晰。
 */
public interface KbImageRepository extends JpaRepository<KbImage, Long> {

    /**
     * 原子认领一批待处理图（多实例互斥=同一条 UPDATE，两实例天然不重叠）。
     * pending 恒 fail_count=0（拆分插入/回炉产生），failed 分支才需要 maxFail 条件。
     *
     * @return 影响行数 = 本轮认领数
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE kb_image
            SET status = 'RUNNING', worker_token = :token, updated_at = NOW()
            WHERE status = 'PENDING'
               OR (status = 'FAILED' AND fail_count < :maxFail)
            ORDER BY file_id, image_key
            LIMIT :limit
            """, nativeQuery = true)
    int claimBatch(@Param("token") String token,
                   @Param("maxFail") int maxFail,
                   @Param("limit") int limit);

    /** 取回本轮认领明细（running + 本 token；上轮残留 token 行不会被误取）。 */
    List<KbImage> findByWorkerTokenAndStatus(String workerToken, ImageStatus status);

    /**
     * running 超时回炉 pending（消费者/VL 后崩溃残留兜底；worker_token 一并清掉）。
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE kb_image
            SET status = 'PENDING', worker_token = NULL, updated_at = NOW()
            WHERE status = 'RUNNING' AND updated_at < :threshold
            """, nativeQuery = true)
    int reviveStaleRunning(@Param("threshold") LocalDateTime threshold);

    /**
     * 完成判定：全表按 file_id+status 聚合，一条 SQL 喂完本轮全部 ingesting 文档（无 N+1）。
     * 走 idx_doc (file_id, status) 覆盖索引，纯索引扫描；调用方按 file_id 内存分组。
     */
    @Query(value = "SELECT file_id, status, COUNT(*) FROM kb_image GROUP BY file_id, status",
            nativeQuery = true)
    List<Object[]> countAllGroupedByDocAndStatus();

    /** 阶段B取全量（含 done/failed_final），调用方按需过滤出可注入描述。 */
    List<KbImage> findByFileId(String fileId);

    /** 幂等重拆前置：Kafka 重投时清掉本文档已拆行，再全量重插。 */
    @Modifying
    @Transactional
    void deleteByFileId(String fileId);
}
