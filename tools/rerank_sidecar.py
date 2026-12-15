# -*- coding: utf-8 -*-
"""rerank sidecar（D3 兜底链第三环）：Windows 原生进程跑 bge-reranker-v2-m3，GPU fp16。

为什么有它：TEI 容器 GPU 路径在 Docker Desktop WSL2 上设备注入死锁（--gpus/--runtime=nvidia
均挂死，daemon 需重启恢复），CPU 模式 20 块实测 56-72s 不可用——Windows 原生 torch+CUDA
绕开容器 GPU 直通，与 ollama 同卡共存（显存账：4b 3.7G+bge-m3 0.8G+本服务 ~1.6G < 8G）。

协议与 TEI /rerank 完全兼容（RerankClient 零改动）：
  POST /rerank {"query": "...", "texts": [...], "raw_scores": false}
  → [{"index": 0, "score": 0.97}, ...]  # 按分数降序，score=sigmoid(logits)

空闲自动退出（2026-12-15 教训：常驻 CUDA context 让 GPU 静不下来、机器空闲也轰鸣）：
默认 30 分钟无 /rerank 调用即整进程退出、显存归零；RerankClient 的降级契约
（连接拒绝=回退 RRF 序）保证退出后检索照常。要精排时重新拉起本脚本即可。
/health 探活不算活跃——只有真正的精排调用续命。

跑法：python tools/rerank_sidecar.py            # 8081 端口
      python tools/rerank_sidecar.py --idle-exit-sec 0   # 禁用自动退出（评估跑批时）
依赖：torch(cu126) + transformers + fastapi + uvicorn
"""
import argparse
import os
import sys
import threading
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
last_request = time.time()  # 空闲计时的起点；load() 完成后 watch_idle 线程才开始扣减


def watch_idle(idle_sec: float) -> None:
    """每分钟查一次：无 /rerank 调用超过 idle_sec 就退出（显存归零）。"""
    while True:
        time.sleep(60)
        if idle_sec > 0 and time.time() - last_request > idle_sec:
            print("空闲 %.0f 分钟无精排调用，自动退出（显存归零；检索自动降级 RRF 序）"
                  % (idle_sec / 60), flush=True)
            os._exit(0)  # 直接退：uvicorn 优雅关停会等 torch 释放，慢且无必要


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
    global last_request
    last_request = time.time()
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
    ap.add_argument("--idle-exit-sec", type=float,
                    default=float(os.environ.get("RERANK_IDLE_EXIT_SEC", "1800")),
                    help="无调用多久自动退出（秒），0=禁用；默认 1800")
    args = ap.parse_args()
    load()
    threading.Thread(target=watch_idle, args=(args.idle_exit_sec,), daemon=True).start()
    uvicorn.run(app, host="0.0.0.0", port=args.port, log_level="warning")


if __name__ == "__main__":
    main()
