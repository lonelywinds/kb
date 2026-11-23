# -*- coding: utf-8 -*-
import sys
sys.stdout.reconfigure(encoding="utf-8")
from pymilvus import MilvusClient

c = MilvusClient(uri="http://127.0.0.1:19530")
desc = c.describe_collection("kb_chunks")
for f in desc["fields"]:
    print(f["name"], f["type"])
