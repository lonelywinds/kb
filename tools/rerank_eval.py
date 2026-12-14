# -*- coding: utf-8 -*-
"""TEI 精排对比评估器：同一批 top20 候选，RRF 序（/api/search 返回序）vs TEI cross-encoder
重排序的分层指标对拍。D4 判据的先行验证——Java 精排环接入前，用数据回答"值不值得接"。

跑法（TEI 容器 8081 已就绪 + kb-pipeline app 8080 已跑）：
  python tools/rerank_eval.py                        # 对拍并打印
  python tools/rerank_eval.py --rrf tools/retrieval-baseline-rrf.json   # 与存档基线三方对齐

链路语义：search API topK=20 返回的即 RRF 融合后的前 20 条（rerank(query, recall, 20)），
本脚本把这 20 条原文送 TEI /rerank 打分重排，两层指标都从同一响应计算，唯一变量=排序。
"""
import argparse
import json
import sys
import time
import urllib.parse
import urllib.request

sys.stdout.reconfigure(encoding="utf-8")

SEARCH = "http://localhost:8080/api/search"
TEI = "http://localhost:8081/rerank"
Q_V1 = "kb-pipeline/src/test/resources/retrieval/eval-questions.json"
Q_V2 = "kb-pipeline/src/test/resources/retrieval/eval-questions-v2.json"


def search(q, top_k=20):
    url = SEARCH + "?q=" + urllib.parse.quote(q) + "&topK=" + str(top_k)
    with urllib.request.urlopen(url, timeout=60) as r:
        return json.load(r)


def tei_rerank(query, texts):
    body = json.dumps({"query": query, "texts": texts, "raw_scores": False}).encode()
    req = urllib.request.Request(TEI, data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        d = json.load(r)
    ordered = [0.0] * len(texts)
    for it in d:
        ordered[it["index"]] = it["score"]
    return ordered


def hit_guard(hits, kws):
    for h in hits:
        text = (h.get("content", "") + " " + h.get("sectionPath", ""))
        if any(k in text for k in kws):
            return True
    return False


def sec_match(expect, got):
    e, g = expect.split(" > ")[0].strip(), got.split(" > ")[0].strip()
    return e == g and expect.strip() in got or got.startswith(expect)


def ranks_in(hits, expects):
    out = []
    for exp in expects:
        for i, h in enumerate(hits, 1):
            if sec_match(exp, h.get("sectionPath", "")):
                out.append(i)
                break
    return out


def metrics(hits, expects):
    """r5/r20/rr：单层题目 expects=[sec]，cross 双节任一命中记召回、最优名次记 RR。"""
    rs = ranks_in(hits, expects)
    if not rs:
        return False, False, 0.0
    best = min(rs)
    return best <= 5, best <= 20, 1.0 / best


def evaluate():
    v1 = json.load(open(Q_V1, encoding="utf-8"))
    v2 = json.load(open(Q_V2, encoding="utf-8"))
    rows = []
    tei_fail = 0

    for item in v1["questions"]:
        hits = search(item["q"])
        kws = item["expect_any"]
        ok5, ok20 = hit_guard(hits[:5], kws), hit_guard(hits, kws)
        rr = (ok5, ok20, 1.0 if ok5 else (0.5 if ok20 else 0.0))
        try:
            scores = tei_rerank(item["q"], [h["content"] for h in hits])
            re_hits = [h for _, h in sorted(zip(scores, hits), key=lambda p: -p[0])]
        except Exception:
            tei_fail += 1
            re_hits = hits
        te5, te20 = hit_guard(re_hits[:5], kws), hit_guard(re_hits, kws)
        te = (te5, te20, 1.0 if te5 else (0.5 if te20 else 0.0))
        rows.append(("guard", rr, te))
        print("  [guard] %-26s rrf=%s tei=%s" % (item["q"][:24], rr[0], te[0]))

    for layer in ("direct", "rewrite", "hard", "cross"):
        for item in v2["layers"].get(layer, []):
            hits = search(item["q"])
            expects = item.get("expect_sections") or [item.get("expect_section", "")]
            m_rrf = metrics(hits, expects)
            try:
                scores = tei_rerank(item["q"], [h["content"] for h in hits])
                re_hits = [h for _, h in sorted(zip(scores, hits), key=lambda p: -p[0])]
            except Exception:
                tei_fail += 1
                re_hits = hits
            m_tei = metrics(re_hits, expects)
            rows.append((layer, m_rrf, m_tei))
            print("  [%s] %-26s rrf@5=%s tei@5=%s" % (layer, item["q"][:24], m_rrf[0], m_tei[0]))

    if tei_fail:
        print("!! TEI 调用失败 %d 次（该题降级用 RRF 序，对比可信度受损）" % tei_fail)

    agg = {}
    for layer, m_rrf, m_tei in rows:
        a = agg.setdefault(layer, {"n": 0, "rrf5": 0.0, "tei5": 0.0, "rrf20": 0.0,
                                   "tei20": 0.0, "rrf_mrr": 0.0, "tei_mrr": 0.0})
        a["n"] += 1
        for k, v in (("rrf5", m_rrf[0]), ("tei5", m_tei[0]), ("rrf20", m_rrf[1]),
                     ("tei20", m_tei[1]), ("rrf_mrr", m_rrf[2]), ("tei_mrr", m_tei[2])):
            a[k] += v
    summary = {layer: {"n": a["n"],
                       "rrf_r5": round(a["rrf5"] / a["n"], 3), "tei_r5": round(a["tei5"] / a["n"], 3),
                       "rrf_r20": round(a["rrf20"] / a["n"], 3), "tei_r20": round(a["tei20"] / a["n"], 3),
                       "rrf_mrr": round(a["rrf_mrr"] / a["n"], 3), "tei_mrr": round(a["tei_mrr"] / a["n"], 3)}
               for layer, a in agg.items()}
    return {"summary": summary, "tei_fail": tei_fail, "ts": time.strftime("%Y-%m-%d %H:%M:%S")}


def show(summary):
    print("\n=== RRF vs TEI cross-encoder（同批 top20 候选，仅排序不同）===")
    print("%-8s %4s | %12s %12s | %12s %12s | %10s %10s" %
          ("layer", "n", "RRF R@5", "TEI R@5", "RRF R@20", "TEI R@20", "RRF MRR", "TEI MRR"))
    for layer, s in summary.items():
        print("%-8s %4d | %12.3f %12.3f | %12.3f %12.3f | %10.3f %10.3f" % (
            layer, s["n"], s["rrf_r5"], s["tei_r5"], s["rrf_r20"], s["tei_r20"],
            s["rrf_mrr"], s["tei_mrr"]))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--save", help="存对拍结果 json")
    args = ap.parse_args()

    result = evaluate()
    show(result["summary"])
    if args.save:
        json.dump(result, open(args.save, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print("已存:", args.save)


if __name__ == "__main__":
    main()
