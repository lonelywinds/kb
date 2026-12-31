# -*- coding: utf-8 -*-
"""VL 在线化对拍实验（2026-12-31，ECS 迁移前置·L1 验证门第二环）。

同图同提示词双发：本地 ollama qwen2.5vl:7b（现役基线）vs 智谱 glm-4.6v-flash
（免费档）。提示词与 VlService.PROMPT 逐字一致（对拍有效性前提）。
观测：描述质量（人工并排评审为主体）、延迟、截断/空响应/429 行为。

样本：2026-12-10/a8e01ece（source.docx 主库）里散布取 12 张。
跑法：repo 根目录 python tools/vl_online_probe.py
依赖：ollama 在线（qwen2.5vl:7b 已 pull）、secrets/glm-token.txt、MinIO 9002。
"""
import base64
import io
import json
import sys
import time
import urllib.error
import urllib.request

from minio import Minio

sys.stdout.reconfigure(encoding="utf-8")

PROMPT = ("用中文描述这张图片：图片类型（流程图/表格/截图/照片等）、图中文字内容、"
          "关键数据或要点。简洁准确，200字以内，不要开场白。")
PREFIX = "2026-12-10/a8e01ece/images/"
SAMPLE_IDX = [0, 1, 2, 236, 452, 601, 771, 801, 1200, 1400, 1600, 1690]
OUT = "tools/vl-online-compare.json"

OLLAMA = "http://localhost:11434/api/chat"
ZHIPU = "https://open.bigmodel.cn/api/paas/v4/chat/completions"
ZHIPU_KEY = open("secrets/glm-token.txt", encoding="utf-8").read().strip()


def fetch_samples():
    mc = Minio("127.0.0.1:9002", access_key="kbminio", secret_key="kb-minio-2026", secure=False)
    objs = sorted(o.object_name for o in mc.list_objects("kb-uploads", prefix=PREFIX, recursive=True))
    out = []
    for i in SAMPLE_IDX:
        if i < len(objs):
            r = mc.get_object("kb-uploads", objs[i])
            data = r.read()
            r.close()
            r.release_conn()
            out.append({"key": objs[i], "b64": base64.b64encode(data).decode(),
                        "mime": "image/jpeg" if objs[i].endswith((".jpeg", ".jpg")) else "image/png"})
    return out


def local_vl(img):
    body = json.dumps({"model": "qwen2.5vl:7b",
                       "messages": [{"role": "user", "content": PROMPT, "images": [img["b64"]]}],
                       "stream": False,
                       "options": {"temperature": 0.2, "num_predict": 300}}).encode()
    req = urllib.request.Request(OLLAMA, data=body, headers={"Content-Type": "application/json"})
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=300) as r:
        d = json.load(r)
    return d["message"]["content"].strip(), time.time() - t0


def online_vl(img, retries=2):
    body = json.dumps({"model": "glm-4.6v-flash", "max_tokens": 800, "temperature": 0.2,
                       "messages": [{"role": "user", "content": [
                           {"type": "text", "text": PROMPT},
                           {"type": "image_url",
                            "image_url": {"url": "data:%s;base64,%s" % (img["mime"], img["b64"])}}]}]}
                      ).encode()
    for attempt in range(retries + 1):
        req = urllib.request.Request(ZHIPU, data=body, headers={
            "Authorization": "Bearer " + ZHIPU_KEY, "Content-Type": "application/json"})
        t0 = time.time()
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                d = json.load(r)
            msg = d["choices"][0]["message"]
            return msg.get("content", "").strip(), time.time() - t0, msg.get("reasoning_content") is not None
        except urllib.error.HTTPError as e:
            if e.code == 429 and attempt < retries:
                print("    429，等 15s 重试", flush=True)
                time.sleep(15)
                continue
            raise


def main():
    imgs = fetch_samples()
    print(f"样本 {len(imgs)} 张（{PREFIX}*)\n")
    rows = []
    for i, img in enumerate(imgs):
        row = {"key": img["key"]}
        try:
            loc, ldt = local_vl(img)
            row["local"] = loc
            row["local_s"] = round(ldt, 1)
        except Exception as e:
            row["local"] = None
            row["local_err"] = f"{type(e).__name__}: {str(e)[:80]}"
        try:
            on, odt, thinking = online_vl(img)
            row["online"] = on
            row["online_s"] = round(odt, 1)
            row["online_thinking"] = thinking
        except Exception as e:
            row["online"] = None
            row["online_err"] = f"{type(e).__name__}: {str(e)[:80]}"
        rows.append(row)
        ln = len(row.get("local") or "")
        on_ = len(row.get("online") or "")
        print("[%d] %s" % (i, img["key"].split("/")[-1]))
        print("    本地 %5.1fs %3d字 | 在线 %5.1fs %3d字%s"
              % (row.get("local_s", 0), ln, row.get("online_s", 0), on_,
                 "（思考开）" if row.get("online_thinking") else ""))
        if row.get("local_err") or row.get("online_err"):
            print("    ERR:", row.get("local_err"), "|", row.get("online_err"))

    json.dump({"ts": time.strftime("%Y-%m-%d %H:%M:%S"), "prompt": PROMPT, "rows": rows},
              open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)

    ok = [r for r in rows if r.get("local") and r.get("online")]
    if ok:
        print("\n=== 汇总（%d/%d 双通） ===" % (len(ok), len(rows)))
        print("延迟: 本地 mean=%.1fs max=%.1fs | 在线 mean=%.1fs max=%.1fs"
              % (sum(r["local_s"] for r in ok) / len(ok), max(r["local_s"] for r in ok),
                 sum(r["online_s"] for r in ok) / len(ok), max(r["online_s"] for r in ok)))
        print("字数: 本地 mean=%.0f | 在线 mean=%.0f"
              % (sum(len(r["local"]) for r in ok) / len(ok),
                 sum(len(r["online"]) for r in ok) / len(ok)))
        n300 = sum(1 for r in ok if len(r["online"]) >= 290)
        print("在线疑似截断(≥290字): %d" % n300)
    print("\n并排全文已存: %s（人工评审为主体）" % OUT)


if __name__ == "__main__":
    main()
