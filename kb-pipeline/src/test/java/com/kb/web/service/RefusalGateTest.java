package com.kb.web.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RefusalGate（拒答门，rr 主判）单测。
 * 钉行为：rr 已知且 < R → 拒（vec 不救场）；rr ≥ R → 放；rr 未知（降级）→ vec<V 单门；
 * 边界值（=R/=V）放行；门关/空检索永不拒；
 * 标定样本回放（2026-12-29 tools/refusal-gate-samples.json，topK=5 运行点，实测值硬编码钉死）。
 */
class RefusalGateTest {

    private final RefusalGate gate = new RefusalGate(true, 0.46, 0.15);

    private static SearchHit top1(double vec) {
        return SearchHit.of("c00001_ab", "f/1.docx", "第一节", "内容", vec);
    }

    @Test
    @DisplayName("rr 主判-拒：rr<R 一票否决，vec 再强也不救场（量子纠缠漏放教训）")
    void rrWeak_refusesRegardlessOfVec() {
        assertThat(gate.shouldRefuse(top1(0.46), Optional.of(0.0029))).isTrue(); // 当晚漏放实例
        assertThat(gate.shouldRefuse(top1(0.80), Optional.of(0.001))).isTrue();
        assertThat(gate.shouldRefuse(top1(0.30), Optional.of(0.149))).isTrue();
    }

    @Test
    @DisplayName("rr 主判-放：rr≥R 直接放（vec 再弱也不拒，单弱不算弱）")
    void rrStrong_passesRegardlessOfVec() {
        assertThat(gate.shouldRefuse(top1(0.30), Optional.of(0.15))).isFalse(); // 边界=R 放
        assertThat(gate.shouldRefuse(top1(0.35), Optional.of(0.90))).isFalse();
    }

    @Test
    @DisplayName("降级单门：rr 未知 → vec<V 拒、vec≥V 放")
    void degraded_vecOnlyFallback() {
        assertThat(gate.shouldRefuse(top1(0.44), Optional.empty())).isTrue();
        assertThat(gate.shouldRefuse(top1(0.46), Optional.empty())).isFalse(); // 边界=V 放
    }

    @Test
    @DisplayName("门关：全弱条件也不拒")
    void disabled_neverRefuses() {
        RefusalGate off = new RefusalGate(false, 0.46, 0.15);
        assertThat(off.shouldRefuse(top1(0.30), Optional.of(0.01))).isFalse();
        assertThat(off.shouldRefuse(top1(0.30), Optional.empty())).isFalse();
    }

    @Test
    @DisplayName("空检索（top1 null）：不拒（占位逻辑归 ask 既有路径）")
    void emptyHits_neverRefuses() {
        assertThat(gate.shouldRefuse(null, Optional.empty())).isFalse();
        assertThat(gate.shouldRefuse(null, Optional.of(0.99))).isFalse();
    }

    @Test
    @DisplayName("标定样本回放：库外 8 题 rr≤0.1399 全拒（含 vec 越界的量子纠缠系样本）")
    void calibration_absentAllRefused() {
        // 2026-12-29 实测（topK=5）8 题的 (vec, rr) 全集
        double[][] absent = {
                {0.442, 0.1399}, {0.329, 0.0118}, {0.412, 0.1399}, {0.411, 0.0259},
                {0.363, 0.0033}, {0.401, 0.0125}, {0.414, 0.0016}, {0.392, 0.0216}};
        for (double[] s : absent) {
            assertThat(gate.shouldRefuse(top1(s[0]), Optional.of(s[1])))
                    .as("absent vec=%.3f rr=%.4f 应拒", s[0], s[1]).isTrue();
        }
        // 越界样本：vec 高于 V 但 rr 极弱 → 仍拒（rr 主判语义钉死）
        assertThat(gate.shouldRefuse(top1(0.52), Optional.of(0.0029))).isTrue();
    }

    @Test
    @DisplayName("标定样本回放：direct 10 题（rr≥0.956）全放；guard 5 题过检（rr≥0.3005）全放")
    void calibration_inCorpusPass() {
        assertThat(gate.shouldRefuse(top1(0.581), Optional.of(0.9560))).isFalse(); // direct 双低
        assertThat(gate.shouldRefuse(top1(0.807), Optional.of(0.9997))).isFalse();
        assertThat(gate.shouldRefuse(top1(0.579), Optional.of(0.3005))).isFalse(); // guard 最低过检 rr
    }

    @Test
    @DisplayName("已知代价钉死：guard 3 个检索本就 MISS 的白话题（rr 0.045~0.112）被拒——产品取舍非缺陷")
    void calibration_guardMissAcceptedRefusals() {
        assertThat(gate.shouldRefuse(top1(0.531), Optional.of(0.1124))).isTrue(); // 这个文档讲什么
        assertThat(gate.shouldRefuse(top1(0.540), Optional.of(0.0608))).isTrue(); // 图片抽取处理
        assertThat(gate.shouldRefuse(top1(0.480), Optional.of(0.0450))).isTrue(); // 第三节图类型
    }
}
