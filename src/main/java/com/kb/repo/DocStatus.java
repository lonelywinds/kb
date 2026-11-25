package com.kb.repo;

/**
 * kb_document 状态机（设计见 docs/图级摄取管道设计.md 第五章）。
 *
 * pending（已上传，待拆分）→ ingesting（图行已插，VL 推进中）
 *   → chunking （Scheduler 判定全终态已发 kb-doc-chunk，阶段B入库中——设计第五章
 *     未列此中间态，实施补上：否则阶段B入库期间判定每轮重判重发事件，
 *     大文档入库分钟级会堆积重复消息）
 *   → ready    （入库完成，无 failed_final）
 *   → degraded （入库完成，有 failed_final ≤ 30%，降级入库）
 *   → failed   （failed_final 占比 > 30%，不入库）
 */
public enum DocStatus {
    PENDING, INGESTING, CHUNKING, READY, DEGRADED, FAILED
}
