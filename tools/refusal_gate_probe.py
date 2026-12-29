# -*- coding: utf-8 -*-
"""拒答门标定探针：在 ask 运行点（topK=5）采集 (top1 向量分, top1 精排分)，标定阈值。

背景（2026-12-29 基线）：absent 层 5/5 误报——纯向量 0.3 阈值挡不住库外问题。
终版门语义为 rr 主判（拒 = rr < R 一票否决；降级退单门 vec < V）：rr 跨池跨轮
稳定（库外≤0.1399 vs direct≥0.956 峡谷），vec 在 0.45 边界受 HNSW 池非确定性晃动
（量子纠缠实测 vec≥0.45 ∧ rr=0.0029，双弱门漏放后改主判）。本探针产出二者的
分布依据（analyze 输出 R/V 窗口与 guard 代价清单）。

跑法：python tools/refusal_gate_probe.py            # 采集+分析，存 refusal-gate-samples.json
依赖：8080 应用在线、8081 sidecar 在线。
"""
import json
import sys
import time
import urllib.parse
import urllib.request

sys.stdout.reconfigure(encoding="utf-8")

SEARCH = "http://localhost:8080/api/search"
RERANK = "http://localhost:8081/rerank"
Q_V1 = "kb-pipeline/src/test/resources/retrieval/eval-questions.json"
Q_V2 = "kb-pipeline/src/test/resources/retrieval/eval-questions-v2.json"
OUT = "tools/refusal-gate-samples.json"

# 标定运行点：ask 默认 top-k=5（门保护的是 ask 路径）。
# 2026-12-29 教训：topK=20 标定的 vec 分布不迁移——召回池 80 vs 20 候选，RRF 短名单不同，
# absent 题 top1 换块后向量分可越过 0.45（实测量子纠缠 top1 rr=0.0029 但 vec≥0.45，门漏放）。
TOP_K = 5

# absent 加练：明显库外题（calibration 集只有 5 题太薄）
ABSENT_EXTRA = [
    "怎么制作法式可丽饼",
    "世界杯每几年举办一次",
    "埃菲尔铁塔有多高",
]


def search(q, top_k=TOP_K):
    url = SEARCH + "?q=" + urllib.parse.quote(q) + "&topK=" + str(top_k)
    with urllib.request.urlopen(url, timeout=90) as r:
        return json.load(r)


def rerank_scores(q, texts):
    body = json.dumps({"query": q, "texts": texts, "raw_scores": False}).encode()
    req = urllib.request.Request(RERANK, data=body,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        ranked = json.load(r)
    by_index = {item["index"]: item["score"] for item in ranked}
    return [by_index.get(i) for i in range(len(texts))]


def collect():
    v1 = json.load(open(Q_V1, encoding="utf-8"))
    v2 = json.load(open(Q_V2, encoding="utf-8"))

    plan = []  # (layer, q)
    for item in v2["layers"]["absent"]:
        plan.append(("absent", item["q"]))
    for q in ABSENT_EXTRA:
        plan.append(("absent+", q))
    for item in v1["questions"]:
        plan.append(("guard", item["q"]))
    for item in v2["layers"]["direct"][:10]:
        plan.append(("direct", item["q"]))

    samples = []
    for layer, q in plan:
        hits = search(q)
        if not hits:
            samples.append({"layer": layer, "q": q, "note": "empty"})
            continue
        vs = [h["score"] for h in hits]
        rs = rerank_scores(q, [h["content"] for h in hits])
        samples.append({
            "layer": layer, "q": q,
            "top1_vec": vs[0], "top1_rr": rs[0],
            "top3_vec": vs[:3], "top3_rr": [x for x in rs[:3] if x is not None],
        })
        print("  [%-7s] %-26s vec=%.3f rr=%.4f" % (layer, q[:24], vs[0], rs[0] or -1))
    return samples


def analyze(samples):
    print("\n=== 双门分布（top1） ===")
    print("%-8s %-22s %-22s" % ("layer", "向量分 区间[全部]", "精排分 区间[全部]"))
    for layer in ("absent", "absent+", "guard", "direct"):
        rows = [s for s in samples if s["layer"] == layer and "top1_vec" in s]
        if not rows:
            continue
        vecs = sorted(s["top1_vec"] for s in rows)
        rrs = sorted(s["top1_rr"] for s in rows if s["top1_rr"] is not None)
        print("%-8s vec [%.3f ~ %.3f]  %s" % (
            layer, vecs[0], vecs[-1],
            ["%.3f" % v for v in vecs]))
        print("%-8s rr  [%s]" % (
            layer, " ".join("%.4f" % r for r in rrs)))

    # rr 主判分析（与 RefusalGate 语义一致）：拒 = rr < R；降级单门 = vec < V
    print("\n=== rr 主判分析（拒=rr<R；与 RefusalGate 一致） ===")
    in_hits = [s for s in samples if s["layer"] == "direct" and "top1_vec" in s]
    out_hits = [s for s in samples if s["layer"].startswith("absent") and "top1_vec" in s]
    guard_hits = [s for s in samples if s["layer"] == "guard" and "top1_vec" in s]

    out_rr_max = max((s["top1_rr"] or 0) for s in out_hits)
    in_rr_min = min((s["top1_rr"] or 1) for s in in_hits)
    print("库外 rr max=%.4f vs direct rr min=%.4f → R 取二者之间（现役 0.15）"
          % (out_rr_max, in_rr_min))
    guard_refused = [s["q"][:16] for s in guard_hits if (s["top1_rr"] or 1) < 0.15]
    print("guard 被拒 %d/%d（已知代价：检索本就 MISS 的白话题）：%s"
          % (len(guard_refused), len(guard_hits), "、".join(guard_refused) or "无"))

    out_vec_max = max(s["top1_vec"] for s in out_hits)
    keep_vec_min = min([s["top1_vec"] for s in guard_hits + in_hits])
    print("降级单门窗口：库外 vec max=%.3f < V < 库内+guard vec min=%.3f（现役 0.46）"
          % (out_vec_max, keep_vec_min))


def main():
    t0 = time.time()
    samples = collect()
    json.dump({"ts": time.strftime("%Y-%m-%d %H:%M:%S"), "samples": samples},
              open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    analyze(samples)
    print("\n已存: %s（%.0fs）" % (OUT, time.time() - t0))


if __name__ == "__main__":
    main()
