# -*- coding: utf-8 -*-
"""rerank 在线化对拍实验（2026-12-31，ECS 迁移前置·L1 验证门第一环）。

同一 (query, 候选文本) 双发：本地 sidecar GPU fp16（现役基线）vs 硅基流动
BAAI/bge-reranker-v2-m3 免费档（同模型异栈）。判据：
  1. 分数漂移：|Δ| 分布（sigmoid 分尺度，>0.05 需解释——栈间截断/精度差）
  2. 排序保真：Spearman 秩相关 + top1 是否换块（direct/guard 层换块=召回名次变动）
  3. 拒答门边界：absent 层 top1 max 与 direct 层 top1 min 是否仍夹住 0.15
     （本地基线 2026-12-29：库外 ≤0.1399 vs direct ≥0.956，R=0.15）
  4. 延迟：在线路网络 RTT vs 本地 GPU（超时预算 PT4S）

跑法：repo 根目录 python tools/rerank_online_probe.py
依赖：8080 应用在线、8081 sidecar 在线、secrets/siliconflow-key.txt
"""
import json
import sys
import time
import urllib.parse
import urllib.request

sys.stdout.reconfigure(encoding="utf-8")

SEARCH = "http://localhost:8080/api/search"
LOCAL = "http://localhost:8081/rerank"
SF = "https://api.siliconflow.cn/v1/rerank"
SF_KEY = open("secrets/siliconflow-key.txt", encoding="utf-8").read().strip()
SF_MODEL = "BAAI/bge-reranker-v2-m3"
TOP_K = 5
Q_V1 = "kb-pipeline/src/test/resources/retrieval/eval-questions.json"
Q_V2 = "kb-pipeline/src/test/resources/retrieval/eval-questions-v2.json"
OUT = "tools/rerank-online-compare.json"
ABSENT_EXTRA = ["怎么制作法式可丽饼", "世界杯每几年举办一次", "埃菲尔铁塔有多高"]


def search(q):
    url = SEARCH + "?q=" + urllib.parse.quote(q) + "&topK=" + str(TOP_K)
    with urllib.request.urlopen(url, timeout=90) as r:
        return json.load(r)


def post_json(url, body, headers=None, timeout=30):
    req = urllib.request.Request(url, data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json", **(headers or {})})
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r), time.time() - t0


def local_rerank(q, texts):
    ranked, dt = post_json(LOCAL, {"query": q, "texts": texts, "raw_scores": False})
    by_idx = {it["index"]: it["score"] for it in ranked}
    return [by_idx[i] for i in range(len(texts))], dt


def sf_rerank(q, texts):
    ranked, dt = post_json(SF, {"model": SF_MODEL, "query": q, "documents": texts,
                                "top_n": len(texts), "return_documents": False},
                           headers={"Authorization": "Bearer " + SF_KEY}, timeout=60)
    by_idx = {it["index"]: it["relevance_score"] for it in ranked["results"]}
    return [by_idx[i] for i in range(len(texts))], dt


def ranks(xs):
    """平均秩（并列取均值），Spearman 用。"""
    order = sorted(range(len(xs)), key=lambda i: xs[i])
    r = [0.0] * len(xs)
    i = 0
    while i < len(order):
        j = i
        while j + 1 < len(order) and xs[order[j + 1]] == xs[order[i]]:
            j += 1
        avg = (i + j) / 2 + 1
        for k in range(i, j + 1):
            r[order[k]] = avg
        i = j + 1
    return r


def spearman(a, b):
    ra, rb = ranks(a), ranks(b)
    n = len(a)
    ma = sum(ra) / n
    mb = sum(rb) / n
    cov = sum((x - ma) * (y - mb) for x, y in zip(ra, rb))
    va = sum((x - ma) ** 2 for x in ra) ** 0.5
    vb = sum((y - mb) ** 2 for y in rb) ** 0.5
    return cov / (va * vb) if va and vb else float("nan")


def collect():
    v1 = json.load(open(Q_V1, encoding="utf-8"))
    v2 = json.load(open(Q_V2, encoding="utf-8"))
    plan = ([("absent", it["q"]) for it in v2["layers"]["absent"]]
            + [("absent+", q) for q in ABSENT_EXTRA]
            + [("guard", it["q"]) for it in v1["questions"]]
            + [("direct", it["q"]) for it in v2["layers"]["direct"][:10]])

    rows = []
    for layer, q in plan:
        hits = search(q)
        if not hits:
            rows.append({"layer": layer, "q": q, "note": "empty"})
            continue
        texts = [h["content"] for h in hits]
        ls, ldt = local_rerank(q, texts)
        ss, sdt = sf_rerank(q, texts)
        deltas = [round(s - l, 4) for l, s in zip(ls, ss)]
        top1_same = max(range(len(ls)), key=lambda i: ls[i]) == max(range(len(ss)), key=lambda i: ss[i])
        row = {"layer": layer, "q": q, "local": [round(x, 4) for x in ls],
               "online": [round(x, 4) for x in ss], "delta": deltas,
               "max_abs_delta": round(max(abs(d) for d in deltas), 4),
               "spearman": round(spearman(ls, ss), 3), "top1_same": top1_same,
               "local_ms": round(ldt * 1000), "online_ms": round(sdt * 1000),
               "n_chars": [len(t) for t in texts]}
        rows.append(row)
        print("  [%-7s] %-22s Δmax=%+.4f ρ=%.2f top1%s L=%dms O=%dms"
              % (layer, q[:20], row["max_abs_delta"], row["spearman"],
                 "=" if top1_same else "!", row["local_ms"], row["online_ms"]))
    return rows


def analyze(rows):
    ok = [r for r in rows if "local" in r]
    print("\n=== 对拍汇总（%d 问） ===" % len(ok))
    ds = [r["max_abs_delta"] for r in ok]
    print("分数漂移 |Δ|max: mean=%.4f p90=%.4f max=%.4f"
          % (sum(ds) / len(ds), sorted(ds)[int(len(ds) * 0.9)], max(ds)))
    rhos = [r["spearman"] for r in ok]
    print("Spearman: min=%.2f mean=%.2f" % (min(rhos), sum(rhos) / len(rhos)))
    flips = [r for r in ok if not r["top1_same"]]
    print("top1 换块: %d/%d（%s）" % (len(flips), len(ok),
          "、".join("%s:%.2f" % (r["q"][:12], r["spearman"]) for r in flips) or "无"))
    lms = [r["local_ms"] for r in ok]
    oms = [r["online_ms"] for r in ok]
    print("延迟: 本地 mean=%dms max=%dms | 在线 mean=%dms max=%dms（预算 PT4S）"
          % (sum(lms) / len(lms), max(lms), sum(oms) / len(oms), max(oms)))

    print("\n=== 拒答门边界（R=0.15，本地基线 absent≤0.1399 / direct≥0.956） ===")
    for layer in ("absent", "absent+", "guard", "direct"):
        rr = [r for r in ok if r["layer"] == layer]
        if not rr:
            continue
        loc = sorted(r["local"][0] for r in rr)
        on = sorted(r["online"][0] for r in rr)
        print("%-8s top1 本地[%s]" % (layer, " ".join("%.4f" % v for v in loc)))
        print("%-8s top1 在线[%s]" % ("", " ".join("%.4f" % v for v in on)))

    out_max = max(max(r["online"][0] for r in ok if r["layer"].startswith("absent")), 0)
    in_min = min(r["online"][0] for r in ok if r["layer"] == "direct")
    margin_lo, margin_hi = out_max < 0.15, in_min > 0.15
    print("\n门判据: absent在线max=%.4f %s 0.15 | direct在线min=%.4f %s 0.15"
          % (out_max, "<✓" if margin_lo else "<✗", in_min, ">✓" if margin_hi else ">✗"))
    verdict = margin_lo and margin_hi and len(flips) == 0
    print("结论: %s" % ("可切（分数/排序/门三关全过，SOP 走评估集回归后切换）"
                       if verdict else "有疑点（见上），先解释再谈切换"))


def main():
    rows = collect()
    json.dump({"ts": time.strftime("%Y-%m-%d %H:%M:%S"), "rows": rows},
              open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    analyze(rows)
    print("\n已存: %s" % OUT)


if __name__ == "__main__":
    main()
