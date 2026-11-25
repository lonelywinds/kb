package com.kb.repo;

/**
 * kb_image 状态机（设计见 docs/图级摄取管道设计.md 第五章）。
 *
 * pending → running → done（终态，vl_desc 可为 null）/ failed（fail_count&lt;3 待重派）
 * running 超时 5min 回炉 pending；failed 达 fail_count=3 → failed_final（终态，永不再拉）。
 * 终态三个：done / failed_final；无中间态泄漏。
 */
public enum ImageStatus {
    PENDING, RUNNING, FAILED, DONE, FAILED_FINAL
}
