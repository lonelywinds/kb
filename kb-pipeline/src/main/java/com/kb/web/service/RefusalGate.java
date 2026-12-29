package com.kb.web.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 拒答门（ask 前置，2026-12-29 标定：tools/refusal_gate_probe.py，topK=5 运行点）。
 *
 * 语义：rr 主判——精排分已知且 < rerankThreshold → 拒（向量分不救场）；
 * 精排未知（sidecar 挂/候选直通）→ 退单门 top1 向量分 < vecThreshold。
 *
 * 为什么 rr 主判（双弱门→rr 主判的教训，2026-12-29 活体验证）：
 * - rr 跨池跨轮稳定：库外 rr≤0.139、direct rr≥0.956（tools/refusal-gate-samples.json 两轮一致）
 *   ——cross-encoder 对「候选全垃圾」的判断不受 HNSW 池非确定性影响；
 * - vec 在 0.45 边界晃：同题 top1 换块后向量分可越门（量子纠缠实测 vec≥0.45∧rr=0.0029，
 *   双弱门漏放），标定窗口仅 (0.442, 0.480)；
 * - 已知代价：guard 层 3 个检索本就 MISS 的白话题（rr 0.045~0.112）会被拒——快而诚实的
 *   拒答优于慢而错误的硬答；查询改写上线后其 rr 回升自然过门。
 *
 * 边界：rr=R / vec=V 放行（含边界不算弱）。空检索（top1=null）不归门管——ask 既有占位
 * 路径处理。门只作用于 ask（产品语义：弱信号不喂 LLM）；search 保持裸检索供评估。
 */
@Component
public class RefusalGate {

    private final boolean enabled;
    private final double vecThreshold;
    private final double rerankThreshold;

    public RefusalGate(@Value("${kb.search.refusal.enabled:true}") boolean enabled,
                       @Value("${kb.search.refusal.vec-threshold:0.46}") double vecThreshold,
                       @Value("${kb.search.refusal.rerank-threshold:0.15}") double rerankThreshold) {
        this.enabled = enabled;
        this.vecThreshold = vecThreshold;
        this.rerankThreshold = rerankThreshold;
    }

    /**
     * 是否拒答。
     *
     * @param top1            检索最终第一名（空检索传 null，门放行）
     * @param top1RerankScore 第一名的精排分（降级/未精排为空 → vec 单门回退）
     * @return true=拒答（ask 应直接返回固定话术，不喂 LLM）
     */
    public boolean shouldRefuse(SearchHit top1, Optional<Double> top1RerankScore) {
        if (!enabled || top1 == null) {
            return false;
        }
        // rr 主判：已知即一票否决权（弱 rr 拒，强 rr 放，vec 不参与）
        if (top1RerankScore.isPresent()) {
            return top1RerankScore.get() < rerankThreshold;
        }
        // 降级单门：精排不可用才看向量
        return top1.score() < vecThreshold;
    }
}
