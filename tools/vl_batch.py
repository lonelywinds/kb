# -*- coding: utf-8 -*-
"""qwen2.5vl 视觉描述批处理：OCR 稀疏图 + 不支持格式图 -> vl_results.jsonl（断点续跑）。"""
import base64, json, os, time, urllib.request

IMG_DIR = r"D:\projects\kb\data\images"
OCR = r"D:\projects\kb\data\ocr_results.jsonl"
OUT = r"D:\projects\kb\data\vl_results.jsonl"
API = "http://localhost:11434/api/generate"
MODEL = "qwen2.5vl:7b"
PROMPT = ("这是一张技术文档里的插图（可能是架构图、流程图、图表、代码截图或示意图）。"
          "请用中文简洁描述这张图的内容要点，100字以内。如果图里有可读文字请一并概括。")

# 1) 确定要处理的图片：OCR chars<50 或报错/缺失 或格式不支持
need = set()
ocr_map = {}
with open(OCR, encoding="utf-8") as f:
    for line in f:
        r = json.loads(line)
        ocr_map[r["image"]] = r
        if r["chars"] < 50:
            need.add(r["image"])
all_files = set(os.listdir(IMG_DIR))
for name in all_files - set(ocr_map):  # 未被OCR处理的（格式不支持）
    need.add(name)
need = sorted(need)
print(f"VL queue: {len(need)}", flush=True)

done = set()
if os.path.exists(OUT):
    with open(OUT, encoding="utf-8") as f:
        for line in f:
            try:
                done.add(json.loads(line)["image"])
            except Exception:
                pass
todo = [n for n in need if n not in done]
print(f"already done: {len(done)}, todo: {len(todo)}", flush=True)

t0 = time.time()
with open(OUT, "a", encoding="utf-8") as out:
    for i, name in enumerate(todo):
        path = os.path.join(IMG_DIR, name)
        try:
            with open(path, "rb") as f:
                b64 = base64.b64encode(f.read()).decode()
            body = json.dumps({
                "model": MODEL,
                "prompt": PROMPT,
                "images": [b64],
                "stream": False,
                "options": {"temperature": 0.2, "num_predict": 300},
            }).encode()
            req = urllib.request.Request(API, data=body, headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=300) as resp:
                text = json.loads(resp.read())["response"].strip()
            rec = {"image": name, "desc": text}
        except Exception as e:
            rec = {"image": name, "desc": "", "error": str(e)[:200]}
        out.write(json.dumps(rec, ensure_ascii=False) + "\n")
        out.flush()
        if (i + 1) % 20 == 0:
            speed = (i + 1) / (time.time() - t0)
            print(f"{i+1}/{len(todo)}  {speed:.2f} img/s  eta {((len(todo)-i-1)/max(speed,0.01))/60:.0f}min", flush=True)

print("ALL DONE", flush=True)
