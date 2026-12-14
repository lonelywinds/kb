# -*- coding: utf-8 -*-
"""rerank sidecar（D3 兜底链第三环）：Windows 原生进程跑 bge-reranker-v2-m3，GPU fp16。

为什么有它：TEI 容器 GPU 路径在 Docker Desktop WSL2 上设备注入死锁（--gpus/--runtime=nvidia
均挂死，daemon 需重启恢复），CPU 模式 20 块实测 56-72s 不可用——Windows 原生 torch+CUDA
绕开容器 GPU 直通，与 ollama 同卡共存（显存账：4b 3.7G+bge-m3 0.8G+本服务 ~1.6G < 8G）。

协议与 TEI /rerank 完全兼容（RerankClient 零改动）：
  POST /rerank {"query": "...", "texts": [...], "raw_scores": false}
  → [{"index": 0, "score": 0.97}, ...]  # 按分数降序，score=sigmoid(logits)

跑法：python tools/rerank_sidecar.py            # 8081 端口
依赖：torch(cu126) + transformers + fastapi + uvicorn
"""
import argparse
import sys
import time

sys.stdout.reconfigure(encoding="utf-8")

import torch
import uvicorn
from fastapi import FastAPI
from pydantic import BaseModel
from transformers import AutoModelForSequenceClassification, AutoTokenizer

MODEL_DIR = r"D:\soft\model\bge-reranker-v2-m3"

app = FastAPI()
tokenizer = None
model = None


class RerankReq(BaseModel):
    query: str
    texts: list[str]
    raw_scores: bool = False


def load():
    """fp16 上 GPU；显存不足时自动降 fp32 CPU（保底可用，慢但检索链路有 2s 超时降级兜底）。"""
    global tokenizer, model
    tokenizer = AutoTokenizer.from_pretrained(MODEL_DIR)
    kwargs = {"torch_dtype": torch.float16}
    try:
        model = AutoModelForSequenceClassification.from_pretrained(MODEL_DIR, **kwargs)
        if torch.cuda.is_available():
            model = model.cuda().eval()
            where = "cuda fp16"
        else:
            model = model.float().eval()
            where = "cpu fp32（无 CUDA——检查 torch 安装变体）"
    except TypeError:  # transformers 5.x 起 torch_dtype 改名 dtype
        model = AutoModelForSequenceClassification.from_pretrained(
            MODEL_DIR, dtype=torch.float16)
        model = model.cuda().eval() if torch.cuda.is_available() else model.float().eval()
        where = "cuda fp16 (5.x dtype)"
    print("模型就绪:", where, "| torch", torch.__version__, flush=True)


@app.get("/health")
def health():
    return {"status": "ok"}


@app.post("/rerank")
def rerank(req: RerankReq):
    t0 = time.time()
    with torch.no_grad():
        pairs = [[req.query, t] for t in req.texts]
        inputs = tokenizer(pairs, padding=True, truncation=True, max_length=1024,
                           return_tensors="pt")
        if torch.cuda.is_available():
            inputs = {k: v.cuda() for k, v in inputs.items()}
        logits = model(**inputs).logits.view(-1).float()
        scores = logits if req.raw_scores else torch.sigmoid(logits)
    items = [{"index": i, "score": float(s)} for i, s in enumerate(scores)]
    items.sort(key=lambda x: -x["score"])
    print("rerank: n=%d %.0fms top=%.4f" % (len(req.texts), (time.time() - t0) * 1000,
                                            items[0]["score"] if items else -1), flush=True)
    return items


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8081)
    args = ap.parse_args()
    load()
    uvicorn.run(app, host="0.0.0.0", port=args.port, log_level="warning")


if __name__ == "__main__":
    main()
