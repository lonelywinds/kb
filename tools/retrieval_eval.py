# -*- coding: utf-8 -*-
"""检索评估器 v2：分层指标 Recall@k / MRR@20，支持基线保存与前后对比。

跑法：
  python tools/retrieval_eval.py                          # 评估并打印
  python tools/retrieval_eval.py --save baseline.json     # 评估并存基线
  python tools/retrieval_eval.py --compare baseline.json  # 对比基线（reranker 前后）

判据：
- guard 层（v1 手工题）：expect_any 关键词命中（content 或 sectionPath 包含任一）
- direct/rewrite/hard/cross 层：期望 section 命中（返回块 sectionPath 与 expect_section
  同前缀匹配——expect 存的是"一级 > 二级"，返回亦然；cross 层两 section 命中任一记召回、
  全中记满分）
- absent 层：期望无高分命中（top1 score < 0.3 或空），命中即误报
"""
import argparse
import json
import sys
import time
import urllib.parse
import urllib.request
from collections import defaultdict

sys.stdout.reconfigure(encoding="utf-8")

SEARCH = "http://localhost:8080/api/search"
Q_V1 = "kb-pipeline/src/test/resources/retrieval/eval-questions.json"
Q_V2 = "kb-pipeline/src/test/resources/retrieval/eval-questions-v2.json"
THRESHOLD = 0.3


def search(q, top_k=20):
    url = SEARCH + "?q=" + urllib.parse.quote(q) + "&topK=" + str(top_k)
    with urllib.request.urlopen(url, timeout=60) as r:
        return json.load(r)


def hit_guard(hits, kws):
    for h in hits:
        text = (h.get("content", "") + " " + h.get("sectionPath", ""))
        if any(k in text for k in kws):
            return True
    return False


def sec_match(expect, got):
    """expect 与 got 均为 '一级 > 二级' 形态；一级命中即算（相邻合并可能换块）。"""
    e, g = expect.split(" > ")[0].strip(), got.split(" > ")[0].strip()
    return e == g and expect.strip() in got or got.startswith(expect)


def rank_of(hits, expect_section):
    for i, h in enumerate(hits, 1):
        if sec_match(expect_section, h.get("sectionPath", "")):
            return i
    return None


def evaluate():
    v1 = json.load(open(Q_V1, encoding="utf-8"))
    v2 = json.load(open(Q_V2, encoding="utf-8"))

    rows = []  # 每题: layer,q,recall5,recall20,rr,absent_fp
    for item in v1["questions"]:
        hits = search(item["q"])
        ok5 = hit_guard(hits[:5], item["expect_any"])
        ok20 = hit_guard(hits, item["expect_any"])
        rows.append({"layer": "guard", "q": item["q"], "r5": ok5, "r20": ok20,
                     "rr": (1.0 if ok5 else (0.5 if ok20 else 0.0))})
        print("  [guard] %-30s %s" % (item["q"][:28], "OK" if ok5 else ("top20" if ok20 else "MISS")))

    for layer in ("direct", "rewrite", "hard", "cross"):
        for item in v2["layers"].get(layer, []):
            hits = search(item["q"])
            expects = item["expect_sections"] if "expect_sections" in item \
                else [item.get("expect_section", "")]
            ranks = [rank_of(hits, e) for e in expects]
            found = [r for r in ranks if r]
            r5 = any(r <= 5 for r in found)
            r20 = any(r <= 20 for r in found)
            rr = 1.0 / min(found) if found else 0.0
            rows.append({"layer": layer, "q": item["q"], "r5": r5, "r20": r20, "rr": rr})
            print("  [%s] %-30s rank=%s" % (layer, item["q"][:28], min(found) if found else "-"))

    for item in v2["layers"].get("absent", []):
        hits = search(item["q"])
        fp = bool(hits) and hits[0]["score"] >= THRESHOLD
        rows.append({"layer": "absent", "q": item["q"], "r5": not fp, "r20": not fp,
                     "rr": None, "fp": fp})
        print("  [absent] %-28s %s" % (item["q"][:26], "误报!" if fp else "正确拒绝"))

    # 汇总
    agg = {}
    for row in rows:
        a = agg.setdefault(row["layer"], {"n": 0, "r5": 0.0, "r20": 0.0, "mrr": 0.0, "mrr_n": 0})
        a["n"] += 1
        a["r5"] += row["r5"]
        a["r20"] += row["r20"]
        if row["rr"] is not None:
            a["mrr"] += row["rr"]
            a["mrr_n"] += 1
    summary = {}
    for layer, a in agg.items():
        summary[layer] = {"n": a["n"],
                          "recall@5": round(a["r5"] / a["n"], 3),
                          "recall@20": round(a["r20"] / a["n"], 3),
                          "mrr": round(a["mrr"] / a["mrr_n"], 3) if a["mrr_n"] else None}
    return {"rows": rows, "summary": summary, "ts": time.strftime("%Y-%m-%d %H:%M:%S")}


def show(summary):
    print("\n=== 分层指标 ===")
    print("%-8s %4s %10s %11s %7s" % ("layer", "n", "Recall@5", "Recall@20", "MRR"))
    for layer, s in summary.items():
        print("%-8s %4d %10.3f %11.3f %7s" % (
            layer, s["n"], s["recall@5"], s["recall@20"],
            "%.3f" % s["mrr"] if s["mrr"] is not None else "-"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--save")
    ap.add_argument("--compare")
    args = ap.parse_args()

    result = evaluate()
    show(result["summary"])

    if args.save:
        json.dump(result, open(args.save, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print("已存:", args.save)
    if args.compare:
        base = json.load(open(args.compare, encoding="utf-8"))
        print("\n=== 对比基线（%s）===" % base["ts"])
        print("%-8s %14s %14s %12s" % ("layer", "R@5 现→基", "R@20 现→基", "MRR 现→基"))
        for layer, s in result["summary"].items():
            b = base["summary"].get(layer, {})
            fmt = lambda k: "%s→%s" % (
                ("%.3f" % s[k]) if s.get(k) is not None else "-",
                ("%.3f" % b[k]) if b.get(k) is not None else "-")
            print("%-8s %14s %14s %12s" % (layer, fmt("recall@5"), fmt("recall@20"), fmt("mrr")))


if __name__ == "__main__":
    main()
