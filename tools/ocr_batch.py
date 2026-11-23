# -*- coding: utf-8 -*-
"""OCR 批处理：1698 张图全量扫描，输出 ocr_results.jsonl（断点续跑）。"""
import json, os, sys, time, warnings
warnings.filterwarnings("ignore")
os.environ.setdefault("DISABLE_MODEL_SOURCE_CHECK", "True")

from paddleocr import PaddleOCR

IMG_DIR = r"D:\projects\kb\data\images"
OUT = r"D:\projects\kb\data\ocr_results.jsonl"

done = set()
if os.path.exists(OUT):
    with open(OUT, encoding="utf-8") as f:
        for line in f:
            try:
                done.add(json.loads(line)["image"])
            except Exception:
                pass
print(f"already done: {len(done)}", flush=True)

ocr = PaddleOCR(
    lang="ch",
    ocr_version="PP-OCRv5",
    text_detection_model_name="PP-OCRv5_mobile_det",
    text_recognition_model_name="PP-OCRv5_mobile_rec",
    use_doc_orientation_classify=False,
    use_doc_unwarping=False,
    use_textline_orientation=False,
)

files = sorted(f for f in os.listdir(IMG_DIR) if f.lower().endswith((".png", ".jpg", ".jpeg", ".bmp")))
todo = [f for f in files if f not in done]
print(f"total: {len(files)}, todo: {len(todo)}", flush=True)

t0 = time.time()
with open(OUT, "a", encoding="utf-8") as out:
    for i, name in enumerate(todo):
        path = os.path.join(IMG_DIR, name)
        try:
            result = ocr.predict(path)
            texts = []
            for page in result:
                texts.extend(page.get("rec_texts", []))
            text = "\n".join(t.strip() for t in texts if t and t.strip())
            rec = {"image": name, "chars": len(text), "text": text}
        except Exception as e:
            rec = {"image": name, "chars": 0, "text": "", "error": str(e)[:200]}
        out.write(json.dumps(rec, ensure_ascii=False) + "\n")
        out.flush()
        if (i + 1) % 50 == 0:
            speed = (i + 1) / (time.time() - t0)
            print(f"{i+1}/{len(todo)}  {speed:.1f} img/s  eta {((len(todo)-i-1)/max(speed,0.01))/60:.0f}min", flush=True)

print("ALL DONE", flush=True)
