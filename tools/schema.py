# -*- coding: utf-8 -*-
import os
import sys
sys.stdout.reconfigure(encoding="utf-8")
from pymilvus import MilvusClient

COL = os.environ.get("MILVUS_COLLECTION", "kb_chunks_bgem3_sf_v1")
_kw = {"uri": os.environ.get("MILVUS_URI", "http://127.0.0.1:19530")}
if os.environ.get("MILVUS_TOKEN"):
    _kw["token"] = os.environ["MILVUS_TOKEN"]
c = MilvusClient(**_kw)
desc = c.describe_collection(COL)
for f in desc["fields"]:
    print(f["name"], f["type"])
