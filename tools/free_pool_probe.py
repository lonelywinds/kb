#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""LLM 免费池周探活（2026-12-31，配套 kb.llm-pool L0 故障切换）。

池成员与 application.yml kb.llm-pool/spring.ai.openai 对拍维护：
  - 硅基流动 THUDM/GLM-4-9B-0414（主）：chat 实调（已从价目页除名，遗留免费档动靶，
    /models 在列检查意义有限，重点看实调通不通）
  - 硅基流动 THUDM/GLM-Z1-9B-0414（第一备胎）：/v1/models 在列 + chat 实调（价目页免费）
  - 智谱 glm-4.7-flash（末位备胎）：chat 实调（/models 不列免费档，跳过在列检查）；
    429 拥堵为已知常态，退避重试仍 429 记 DEGRADED 不记 DOWN

key 读取：env 优先，回落 secrets/ 文件（cron 环境无 env）：
  SILICONFLOW_API_KEY 或 secrets/siliconflow-key.txt
  ZHIPU_API_KEY        或 secrets/glm-token.txt

输出：终端表格 + tools/free_pool_status.json；退出码：主模型不可用=1（cron 据此上报）。
用法（repo 根目录）：python tools/free_pool_probe.py
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

sys.stdout.reconfigure(encoding="utf-8")

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
STATUS_OUT = os.path.join(ROOT, "tools", "free_pool_status.json")


def read_key(env_name, secret_file):
    v = os.environ.get(env_name, "").strip()
    if v:
        return v
    p = os.path.join(ROOT, "secrets", secret_file)
    if os.path.exists(p):
        return open(p, encoding="utf-8").read().strip()
    return None


def http_json(url, key, payload=None, timeout=60):
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode() if payload else None,
        headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"},
        method="POST" if payload else "GET")
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode()), time.time() - t0


def probe_chat(base, key, model, max_tokens):
    body, dt = http_json(base + "/chat/completions", key, {
        "model": model,
        "messages": [{"role": "user", "content": "回答两个字：1+1=?"}],
        "max_tokens": max_tokens,
        "temperature": 0.1,
    })
    text = (body.get("choices") or [{}])[0].get("message", {}).get("content") or ""
    return dt, text.strip()


def main():
    providers = [
        {"alias": "siliconflow-glm4-9b", "role": "primary",
         "base": "https://api.siliconflow.cn/v1", "model": "THUDM/GLM-4-9B-0414",
         "key": read_key("SILICONFLOW_API_KEY", "siliconflow-key.txt"),
         "max_tokens": 100, "check_models": False},  # 已除名，/models 在列无意义，实调为准
        {"alias": "sf-glm-z1-9b", "role": "fallback",
         "base": "https://api.siliconflow.cn/v1", "model": "THUDM/GLM-Z1-9B-0414",
         "key": read_key("SILICONFLOW_API_KEY", "siliconflow-key.txt"),
         "max_tokens": 2000, "check_models": True},
        {"alias": "zhipu-glm4-7-flash", "role": "fallback",
         "base": "https://open.bigmodel.cn/api/paas/v4", "model": "glm-4.7-flash",
         "key": read_key("ZHIPU_API_KEY", "glm-token.txt"),
         "max_tokens": 1500, "check_models": False},  # 免费档不入 /models 列表
    ]

    results, primary_down = [], False
    for p in providers:
        r = {"alias": p["alias"], "role": p["role"], "model": p["model"],
             "status": "OK", "latency_s": None, "note": ""}
        if not p["key"]:
            r.update(status="NO_KEY", note=f"key 缺失（env 或 secrets/）")
            if p["role"] == "primary":
                primary_down = True
            results.append(r)
            continue
        try:
            if p["check_models"]:
                models, _ = http_json(p["base"] + "/models", p["key"], timeout=30)
                ids = [m.get("id") for m in models.get("data", [])]
                if p["model"] not in ids:
                    r.update(status="MODEL_GONE",
                             note=f"不在 /models 列表——免费目录疑似轮换，核对 siliconflow.cn/pricing")
            if r["status"] == "OK":
                dt, text = probe_chat(p["base"], p["key"], p["model"], p["max_tokens"])
                r["latency_s"] = round(dt, 1)
                if not text:
                    r.update(status="EMPTY", note="响应正文为空")
        except urllib.error.HTTPError as e:
            msg = e.read().decode()[:120]
            if e.code == 429 and p["role"] == "fallback":
                time.sleep(20)
                try:
                    dt, text = probe_chat(p["base"], p["key"], p["model"], p["max_tokens"])
                    r.update(status="DEGRADED", latency_s=round(dt, 1),
                             note="首次 429 退避后通（免费档拥堵常态）")
                except urllib.error.HTTPError as e2:
                    if e2.code == 429:  # 两次 429：持续拥堵≠服务死透，仍只是降级
                        r.update(status="DEGRADED", note="两次 429（免费档白天拥堵常态，服务活着）")
                    else:
                        r.update(status="DOWN", note=f"HTTP {e2.code}: {e2.read().decode()[:120]}")
                except Exception:
                    r.update(status="DOWN", note=f"重试后仍失败: {type(e).__name__}")
            else:
                r.update(status="DOWN", note=f"HTTP {e.code}: {msg}")
                if p["role"] == "primary":
                    primary_down = True
        except Exception as e:
            r.update(status="DOWN", note=f"{type(e).__name__}: {str(e)[:120]}")
            if p["role"] == "primary":
                primary_down = True
        results.append(r)

    print(f"{'角色':<9}{'别名':<22}{'状态':<11}{'延迟':<6}说明")
    for r in results:
        lat = f"{r['latency_s']}s" if r["latency_s"] else "-"
        print(f"{r['role']:<9}{r['alias']:<22}{r['status']:<11}{lat:<6}{r['note']}")

    with open(STATUS_OUT, "w", encoding="utf-8") as f:
        json.dump({"probed_at": time.strftime("%Y-%m-%d %H:%M:%S"), "results": results},
                  f, ensure_ascii=False, indent=2)
    print(f"\n状态已写 {os.path.relpath(STATUS_OUT, ROOT)}")
    if primary_down:
        print("PRIMARY DOWN —— 生成链路已无免费主力，尽快换免费档模型")
        sys.exit(1)


if __name__ == "__main__":
    main()
