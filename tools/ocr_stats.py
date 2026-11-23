# -*- coding: utf-8 -*-
"""OCR 结果分流统计。"""
import json

recs = []
with open(r"D:\projects\kb\data\ocr_results.jsonl", encoding="utf-8") as f:
    for line in f:
        recs.append(json.loads(line))

errs = [r for r in recs if r.get("error")]
zero = [r for r in recs if not r.get("error") and r["chars"] == 0]
sparse = [r for r in recs if not r.get("error") and 0 < r["chars"] < 50]
rich = [r for r in recs if r["chars"] >= 50]

print(f"总数: {len(recs)}")
print(f"文字型(chars>=50): {len(rich)}  -> OCR文本直接用")
print(f"稀疏(1-49字):     {len(sparse)}  -> 视觉模型队列")
print(f"零文字:           {len(zero)}  -> 视觉模型队列")
print(f"报错:             {len(errs)}")
if errs[:5]:
    for e in errs[:5]:
        print("  err:", e["image"], e["error"][:60])
avg = sum(r["chars"] for r in recs) / max(len(recs), 1)
print(f"平均字数: {avg:.0f}")
# 抽样看一张 rich 的
if rich:
    s = rich[len(rich)//2]
    print("抽查 rich:", s["image"], "->", s["text"][:80].replace("\n", " / "))
