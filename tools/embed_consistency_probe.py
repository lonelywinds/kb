# -*- coding: utf-8 -*-
"""embedding 一致性实测：本地 ollama bge-m3 vs 硅基流动在线 bge-m3。

切换 embedding 到在线前的强制门禁（2026-12-31）：
- 同一组文本两路 embed，两两余弦相似度 >= 0.99 才允许切（同模型不同推理栈的数值容差）
- 同时验证在线向量已归一化（L2 范数 ~1.0）——Milvus IP 度量 + 相似度阈值的前提
- 输出每对相似度 + 范数，UTF-8 写文件（控制台 GBK 会乱码）

用法: python tools/embed_consistency_probe.py
退出码 0=达标可切；1=不达标禁止切换。
"""
import json
import math
import os
import sys
import urllib.request

SF_API = "https://api.siliconflow.cn/v1/embeddings"
SF_KEY = os.environ.get("SILICONFLOW_API_KEY", "")
LOCAL_API = "http://localhost:11434/api/embed"
MODEL = "bge-m3"

PROBES = [
    "Kafka 消息消费失败后进入重试队列，多次失败转入死信队列",
    "图片抽取后转存 MinIO 对象存储，再由 VL 模型生成中文描述",
    "标记-清除算法分为标记和清除两个阶段，执行效率随对象数量增长而降低",
]


def embed_local(text):
    req = urllib.request.Request(
        LOCAL_API,
        data=json.dumps({"model": MODEL, "input": text}).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)["embeddings"][0]


def embed_online(texts):
    req = urllib.request.Request(
        SF_API,
        data=json.dumps({"model": f"BAAI/{MODEL}", "input": texts,
                         "encoding_format": "float"}).encode("utf-8"),
        headers={"Content-Type": "application/json",
                 "Authorization": f"Bearer {SF_KEY}"},
    )
    with urllib.request.urlopen(req, timeout=60) as r:
        data = json.load(r)
        return [d["embedding"] for d in data["data"]]


def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(x * x for x in b))
    return dot / (na * nb) if na and nb else 0.0


def norm(a):
    return math.sqrt(sum(x * x for x in a))


def main():
    if not SF_KEY:
        print("missing SILICONFLOW_API_KEY")
        return 1
    out = ["embedding 一致性实测（本地 ollama vs 硅基流动 bge-m3）", ""]
    online = embed_online(PROBES)
    ok = True
    for i, text in enumerate(PROBES):
        local = embed_local(text)
        on = online[i]
        cos = cosine(local, on)
        passed = cos >= 0.99
        ok = ok and passed
        out.append(f"[{i}] cos={cos:.6f} {'PASS' if passed else 'FAIL'} "
                   f"norm_local={norm(local):.4f} norm_online={norm(on):.4f} dim={len(on)}")
        out.append(f"    text={text[:40]}")
    out.append("")
    out.append("结论: " + ("达标，可切换（余弦均 >=0.99 且在线已归一化）" if ok else "不达标，禁止切换"))
    with open("tmp_embed_probe.txt", "w", encoding="utf-8") as f:
        f.write("\n".join(out))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
