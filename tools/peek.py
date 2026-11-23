# -*- coding: utf-8 -*-
import sys
sys.stdout.reconfigure(encoding="utf-8")
from pymilvus import MilvusClient
from collections import Counter

c = MilvusClient(uri="http://127.0.0.1:19530")
print("collections:", c.list_collections())
stats = c.get_collection_stats("kb_chunks")
print("行数:", stats)

# 全量拉 section 字段做章节分布
res = c.query("kb_chunks", filter='section != ""', output_fields=["section", "chunk_id", "images"], limit=5000)
rows = res if isinstance(res, list) else res[0]
print("取回:", len(rows))

# 章分布：取 section 的第一级
chapters = Counter()
img_chunks = 0
for r in rows:
    sec = r.get("section", "")
    ch = sec.split(" > ")[0].strip() if sec else "(无章节)"
    chapters[ch] += 1
    if r.get("images"):
        img_chunks += 1

print("\n=== 章节分布（按一级章节，共 %d 章）===" % len(chapters))
for ch, n in chapters.most_common():
    print(f"{n:5d}  {ch[:50]}")
print("\n含图 chunk 数:", img_chunks)
