#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""kb embedding 在线化·全量重嵌：旧 collection --(在线 bge-m3)--> 新 collection。

用法（repo 根目录，需 SILICONFLOW_API_KEY 环境变量）:
    python tools/reembed_online.py [--dry-run] [--api-batch N]

前提:
  - 新 collection 已由应用启动时 initialize-schema 建好（与旧库同源 Spring AI schema）
  - 一致性探针已过（tools/embed_consistency_probe.py，两路余弦 > 0.99）

幂等: 按主键 upsert，中断重跑即续（已入库行重嵌只是同值覆盖）。
向量不 renormalize：API 返回即归一化，与应用查询侧（Spring AI 直透）写入口径一致。
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

MILVUS_URI = os.environ.get("MILVUS_URI", "http://localhost:19530")  # 2026-12-31 上云后走 env（Zilliz 需配 MILVUS_TOKEN）
SRC = "kb_chunks_springai"          # 旧库（本地 ollama bge-m3 口径）
DST = "kb_chunks_bgem3_sf_v1"       # 新库（硅基流动 bge-m3 口径，见 application.yml）
EMBED_URL = "https://api.siliconflow.cn/v1/embeddings"
MODEL = "BAAI/bge-m3"
API_BATCH = 16          # 每次 embeddings 请求条数（保守，避开免费档批量限制）
UPSERT_BATCH = 64       # 每批 upsert 行数
SLEEP = 0.3             # 请求间隔（RPM 节流）
RETRIES = 5             # 429/5xx 指数退避上限


def embed_online(texts, api_key):
    """在线 bge-m3 批量嵌入；429/5xx 指数退避，其余 4xx 直接失败。"""
    payload = json.dumps({"model": MODEL, "input": texts}).encode("utf-8")
    for attempt in range(RETRIES + 1):
        req = urllib.request.Request(
            EMBED_URL, data=payload, method="POST",
            headers={"Authorization": f"Bearer {api_key}",
                     "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                return [item["embedding"] for item in data["data"]]
        except urllib.error.HTTPError as e:
            if e.code in (429, 500, 502, 503, 504) and attempt < RETRIES:
                wait = 2 ** attempt
                print(f"  HTTP {e.code}, retry {attempt + 1}/{RETRIES} after {wait}s", flush=True)
                time.sleep(wait)
                continue
            raise RuntimeError(f"embed failed: HTTP {e.code} {e.read().decode('utf-8', 'replace')[:200]}")
    raise RuntimeError("unreachable")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true", help="只校验库/schema/行数，不嵌入")
    ap.add_argument("--api-batch", type=int, default=API_BATCH)
    args = ap.parse_args()

    api_key = os.environ.get("SILICONFLOW_API_KEY")
    if not api_key and not args.dry_run:
        sys.exit("SILICONFLOW_API_KEY not set")

    from pymilvus import MilvusClient, DataType
    _kw = {"uri": MILVUS_URI}
    if os.environ.get("MILVUS_TOKEN"):
        _kw["token"] = os.environ["MILVUS_TOKEN"]
    client = MilvusClient(**_kw)

    names = client.list_collections()
    for c in (SRC, DST):
        if c not in names:
            sys.exit(f"collection missing: {c} (present: {names}); "
                     f"新库需先由应用启动 initialize-schema 创建")
    client.load_collection(SRC)
    client.load_collection(DST)

    # 向量字段名与承载字段从 schema 动态取（Spring AI 版本演进字段可能变，不硬编码）
    def fields_of(coll):
        desc = client.describe_collection(coll)
        vec = [f["name"] for f in desc["fields"] if f["type"] == DataType.FLOAT_VECTOR]
        if len(vec) != 1:
            sys.exit(f"{coll}: expect exactly 1 vector field, got {vec}")
        carry = [f["name"] for f in desc["fields"] if f["type"] != DataType.FLOAT_VECTOR]
        return vec[0], carry

    src_vec, src_carry = fields_of(SRC)
    dst_vec, dst_carry = fields_of(DST)
    if set(src_carry) != set(dst_carry):
        sys.exit(f"schema carry fields mismatch: src={src_carry} dst={dst_carry}")
    print(f"vector field: {src_vec}; carry fields: {src_carry}")

    src_count = client.get_collection_stats(SRC)["row_count"]
    print(f"src rows: {src_count}")

    if args.dry_run:
        print("dry-run ok")
        return

    done = 0
    upsert_buf = []
    it = client.query_iterator(SRC, batch_size=512, output_fields=src_carry)
    t0 = time.time()
    try:
        while True:
            rows = it.next()
            if not rows:
                break
            for i in range(0, len(rows), args.api_batch):
                chunk = rows[i:i + args.api_batch]
                vecs = embed_online([r["content"] for r in chunk], api_key)
                for r, v in zip(chunk, vecs):
                    row = {k: r[k] for k in src_carry}
                    row[dst_vec] = v
                    upsert_buf.append(row)
                if len(upsert_buf) >= UPSERT_BATCH:
                    client.upsert(DST, data=upsert_buf)
                    upsert_buf = []
                done += len(chunk)
                if done % 320 < args.api_batch:
                    rate = done / max(time.time() - t0, 1e-6)
                    print(f"  {done}/{src_count} ({rate:.1f} rows/s)", flush=True)
                time.sleep(SLEEP)
    finally:
        it.close()
        if upsert_buf:
            client.upsert(DST, data=upsert_buf)

    client.flush(DST)
    dst_count = client.get_collection_stats(DST)["row_count"]
    print(f"done: src={src_count} dst={dst_count} elapsed={time.time() - t0:.0f}s")
    if dst_count != src_count:
        sys.exit(f"COUNT MISMATCH: src={src_count} dst={dst_count} — 重跑本脚本续传")


if __name__ == "__main__":
    main()
