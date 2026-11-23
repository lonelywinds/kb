# -*- coding: utf-8 -*-
import json, sys
sys.stdout.reconfigure(encoding="utf-8")
recs = [json.loads(l) for l in open(r"D:\projects\kb\data\chunks.jsonl", encoding="utf-8")]
print("总数:", len(recs))
mid = recs[len(recs)//3]
print("=== 抽查 chunk", mid["id"], "===")
print("路径:", mid["section_path"])
print("关联图片:", mid["images"][:60] or "无")
print("正文前200字:", mid["text"][:200].replace("\n", " / "))
# 含图块的图片文本并入验证
withimg = [r for r in recs if r["images"]]
print("含图块数:", len(withimg))
s = withimg[len(withimg)//2]
print("=== 含图块样例 ===", s["section_path"])
print(s["text"][:200].replace("\n", " / "))
