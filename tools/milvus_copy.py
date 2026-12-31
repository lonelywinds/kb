#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Milvus 跨实例整库拷贝：本地 → Zilliz 云（2026-12-31 上云迁移）。

向量原样搬运不重嵌——口径没变（bge-m3@硅基流动），只是存储位置变了。
用法（repo 根目录）:
    MILVUS_TOKEN=$(cat secrets/zilliz-token.txt) python tools/milvus_copy.py [--dry-run]

环境:
  MILVUS_URI   目标（云）端点，缺省 Zilliz 杭州端点
  MILVUS_TOKEN 目标凭据（源=本地无认证）
幂等: 按主键 upsert，中断重跑即续。
"""
import argparse
import os
import sys
import time

SRC_URI = "http://localhost:19530"
SRC = "kb_chunks_bgem3_sf_v1"
DST = "kb_chunks_bgem3_sf_v1"
DST_URI_DEFAULT = "https://in03-250c33d7dcc8425.serverless.ali-cn-hangzhou.cloud.zilliz.com.cn"
UPSERT_BATCH = 200


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true", help="只校验两端连通/schema/行数，不搬")
    args = ap.parse_args()

    from pymilvus import MilvusClient

    dst_uri = os.environ.get("MILVUS_URI", DST_URI_DEFAULT)
    dst_token = os.environ.get("MILVUS_TOKEN", "").strip()
    if not dst_token and not args.dry_run:
        sys.exit("MILVUS_TOKEN not set (e.g. `MILVUS_TOKEN=$(cat secrets/zilliz-token.txt)`)")

    src = MilvusClient(uri=SRC_URI)
    dst = MilvusClient(uri=dst_uri, token=dst_token) if dst_token else MilvusClient(uri=dst_uri)

    s_names, d_names = src.list_collections(), dst.list_collections()
    if SRC not in s_names:
        sys.exit(f"src collection missing: {SRC} (present: {s_names})")
    if DST not in d_names:
        sys.exit(f"dst collection missing: {DST} (present: {d_names}); "
                 f"先启动应用让 initialize-schema 在云端建库")

    s_desc, d_desc = src.describe_collection(SRC), dst.describe_collection(DST)
    s_fields = {f["name"] for f in s_desc["fields"]}
    d_fields = {f["name"] for f in d_desc["fields"]}
    if s_fields != d_fields:
        sys.exit(f"schema mismatch: src={sorted(s_fields)} dst={sorted(d_fields)}")
    print(f"fields ok: {sorted(s_fields)}")

    src.load_collection(SRC)
    dst.load_collection(DST)
    src_count = src.get_collection_stats(SRC)["row_count"]
    dst_count = dst.get_collection_stats(DST)["row_count"]
    print(f"src rows: {src_count}, dst rows: {dst_count}")
    if args.dry_run:
        print("dry-run ok")
        return

    done = 0
    buf = []
    t0 = time.time()
    it = src.query_iterator(SRC, batch_size=512, output_fields=list(s_fields))
    try:
        while True:
            rows = it.next()
            if not rows:
                break
            buf.extend(rows)
            if len(buf) >= UPSERT_BATCH:
                dst.upsert(DST, data=buf)
                done += len(buf)
                print(f"  copied {done}/{src_count} ({done / max(time.time() - t0, 1e-6):.0f} rows/s)", flush=True)
                buf = []
    finally:
        it.close()
        if buf:
            dst.upsert(DST, data=buf)
            done += len(buf)

    dst.flush(DST)
    final = dst.get_collection_stats(DST)["row_count"]
    print(f"done: copied={done} src={src_count} dst_final={final} elapsed={time.time() - t0:.0f}s")
    if final != src_count:
        sys.exit(f"COUNT MISMATCH: src={src_count} dst={final} — 重跑本脚本续传")


if __name__ == "__main__":
    main()
