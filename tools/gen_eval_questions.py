# -*- coding: utf-8 -*-
"""评估集出题器 v2：从 Milvus 块按覆盖矩阵抽种子块，qwen3.5:9b（离线批量）生成五层题目。

层次：guard(8, 手工保留) / direct(22) / rewrite(22, 同种子口语化变体) / hard(10) / cross(3) / absent(5)
判据主键=sectionPath（相邻合并后仍稳定），辅 expect_chunk。

跑法：
  python tools/gen_eval_questions.py --limit 3            # 小样本试跑
  python tools/gen_eval_questions.py                      # 全量（9b CPU 慢，约半小时，可后台）
产出：kb-pipeline/src/test/resources/retrieval/eval-questions-v2.json
"""
import argparse
import json
import random
import re
import sys
import time
import urllib.request
from collections import defaultdict

sys.stdout.reconfigure(encoding="utf-8")

MILVUS = os.environ.get("MILVUS_URI", "http://127.0.0.1:19530")
OLLAMA = "http://localhost:11434"
GEN_MODEL = "qwen3.5:9b-q4_K_M"   # 离线出题役：盘里闲置的 9b，慢无所谓
OUT = "kb-pipeline/src/test/resources/retrieval/eval-questions-v2.json"

SEED = 20261213
ABSENT = [  # 知识库外问题（库=2026 Java+AI 面试宝典）
    "量子纠缠的基本原理是什么",
    "2024年欧洲杯冠军是哪支球队",
    "光合作用的化学方程式是什么",
    "法国大革命爆发的年份和导火索",
    "恐龙灭绝的主流假说是什么",
]


def pull_chunks():
    from pymilvus import MilvusClient
    kw = {"uri": MILVUS}
    if os.environ.get("MILVUS_TOKEN"):
        kw["token"] = os.environ["MILVUS_TOKEN"]
    c = MilvusClient(**kw)
    res = c.query("kb_chunks_springai", filter="", output_fields=["doc_id", "content", "metadata"], limit=4000)
    rows = res if isinstance(res, list) else res[0]
    chunks = []
    for r in rows:
        md = r.get("metadata") or {}
        sp = md.get("section_path", "") if isinstance(md, dict) else ""
        fid = md.get("file_id", "") if isinstance(md, dict) else ""
        if not sp or "source.docx" not in fid:
            continue
        if len(r["content"]) < 250:   # 目录/章首块没有具体技术点，出不了好题
            continue
        chunks.append({"chunk": r["doc_id"], "section": sp,
                       "doc_index": md.get("doc_index", -1), "content": r["content"]})
    return chunks


def sample_seeds(chunks):
    rng = random.Random(SEED)
    by_chapter = defaultdict(list)   # 按一级章节分组（section_path 形如 "一级 > 二级"）
    for ch in chunks:
        by_chapter[ch["section"].split(" > ")[0].strip()].append(ch)

    top3 = ["🎉2026高频Java技术场景题专题", "♨️AI大模型面试专题", "📆2026高频Java业务场景专题"]
    topics = ["Kafka", "Redis", "JVM", "Mysql", "Java并发编程", "IO/网络IO", "Docker&容器化",
              "Spring", "RocketMQ", "Netty", "分布式", "设计模式", "Java集合容器", "Spring Boot"]

    seeds = []
    for sec in top3:
        pool = by_chapter.get(sec, [])
        seeds += rng.sample(pool, min(5, len(pool)))
    for sec in topics:
        pool = by_chapter.get(sec, [])
        if pool:
            seeds.append(rng.choice(pool))
    used_secs = {s["section"] for s in seeds} | set(top3) | set(topics)
    tail_secs = [s for s in by_chapter if s not in used_secs and len(by_chapter[s]) >= 3]
    for sec in rng.sample(tail_secs, min(5, len(tail_secs))):
        seeds.append(rng.choice(by_chapter[sec]))
    return seeds[:22]


def sample_hard_pairs(chunks, n=10):
    """同章干扰对：同一一级章节下两个不同二级小节——主题相近，检索易混淆。
    答案只在 A 块，B 块是强干扰（hard 层的判据：能否在相近小节间定位到正确二级）。"""
    rng = random.Random(SEED + 1)
    by_sec = {}                      # 二级小节 -> 代表块（每小节取首块，避免同小节多块自干扰）
    for ch in chunks:
        if " > " in ch["section"]:
            by_sec.setdefault(ch["section"], ch)
    by_chapter = defaultdict(list)
    for sec, ch in by_sec.items():
        by_chapter[sec.split(" > ")[0].strip()].append(ch)
    chapters = [c for c, lst in by_chapter.items() if len(lst) >= 2]
    rng.shuffle(chapters)
    pairs = []
    for chap in chapters:            # 每章至多贡献一对，保证多样性
        a, b = rng.sample(by_chapter[chap], 2)
        pairs.append((a, b))
        if len(pairs) >= n:
            break
    return pairs


def sample_cross_pairs(chunks, n=3):
    """相邻块对：排序后序列相邻、同章跨小节交界——答案需两块衔接才完整。
    注意 doc_index 是原始段落索引（块=多段合并，值不连续），相邻=按 doc_index 排序后的
    序列邻位，不是数值 i+1。限定跨小节（非跨章）：跨章交界出不了合法题。"""
    rng = random.Random(SEED + 2)
    seq = sorted((c for c in chunks if c["doc_index"] >= 0), key=lambda c: c["doc_index"])
    cand = [j for j in range(len(seq) - 1)
            if seq[j]["section"] != seq[j + 1]["section"]
            and seq[j]["section"].split(" > ")[0] == seq[j + 1]["section"].split(" > ")[0]
            and len(seq[j]["content"]) >= 200 and len(seq[j + 1]["content"]) >= 200]
    rng.shuffle(cand)
    return [(seq[j], seq[j + 1]) for j in cand[:n]]


def gen_batch(seeds, limit=None):
    """每种子块生成 1 直给题；前 10 个种子加 1 改写题。"""
    items = seeds if limit is None else seeds[:limit]
    out_direct, out_rewrite = [], []
    for i, s in enumerate(items):
        qs = ask_model(s, want_rewrite=(i < 10))
        if not qs:
            print("  [skip] 生成失败:", s["chunk"])
            continue
        out_direct.append({"q": qs["direct"], "layer": "direct",
                           "expect_section": s["section"], "expect_chunk": s["chunk"],
                           "answer_key": qs.get("answer", "")[:120]})
        if "rewrite" in qs:
            out_rewrite.append({"q": qs["rewrite"], "layer": "rewrite",
                                "expect_section": s["section"], "expect_chunk": s["chunk"],
                                "answer_key": qs.get("answer", "")[:120]})
        print("  [%d/%d] %s | %s" % (i + 1, len(items), s["section"][:30], qs["direct"][:40]))
    return out_direct, out_rewrite


PROMPT = """你是评估集出题员。依据下面的资料块，生成检索评估题目。

资料块（章节：{section}）：
{content}

要求：
- 问题必须针对块内的**具体技术点**（概念定义/机制原理/方案对比/流程步骤/数值参数）
- 禁止目录式问题（"这个专题讲什么/涵盖哪些内容/有哪些方向"这类一律不要）
- 问句里不要出现章节名；答案必须能且只能由该块内容回答

只输出 JSON（不要多余文字）：
{{
 "direct": "一个具体提问",
 "rewrite": "把 direct 换一种口语化/同义的说法（不用原词）",
 "answer": "答案要点（30字内）"
}}"""


def ask_raw(prompt_text):
    """发一段 prompt 给 9b，解析 JSON 输出；失败返回 None。"""
    body = {"model": GEN_MODEL, "think": False, "stream": False,
            "messages": [{"role": "user", "content": prompt_text}],
            "options": {"temperature": 0.3, "num_predict": 300}}
    req = urllib.request.Request(OLLAMA + "/api/chat", data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=300) as r:
            d = json.load(r)
    except Exception as e:
        print("  [err] ollama:", e)
        return None
    m = re.search(r"\{.*}", d["message"]["content"], re.S)
    if not m:
        return None
    try:
        return json.loads(m.group(0))
    except json.JSONDecodeError:
        return None


def ask_model(seed, want_rewrite):
    text = PROMPT.format(section=seed["section"], content=seed["content"][:900])
    return ask_raw(text if not want_rewrite else text + '\n（rewrite 必填）')


HARD_PROMPT = """你是检索评估集出题员。同一章节下有主题相近的两个小节，检索时极易混淆。

块A（小节：{sec_a}）：
{content_a}

块B（小节：{sec_b}）：
{content_b}

要求：
- 出一个针对块A具体细节的问题，答案必须只存在于块A（块B无法回答）
- 问题不得出现小节名/章节名；用同义说法，不要照抄块A原词
- 问题主题词与块B有表面相似性——这正是难度所在，但答案只在A

只输出 JSON（不要多余文字）：
{{"q": "一个具体提问", "answer": "答案要点（30字内）"}}"""

CROSS_PROMPT = """你是检索评估集出题员。下面是文档中前后衔接的两个资料块。

块1（小节：{s1}）：
{c1}

块2（小节：{s2}）：
{c2}

要求：
- 出一个需要综合两块内容才能完整回答的问题（流程跨两段/概念前后展开）
- 问题不得出现小节名

只输出 JSON（不要多余文字）：
{{"q": "一个具体提问", "answer": "答案要点（40字内，须各含两块一点）"}}"""


def gen_hard_cross(chunks):
    """hard 层：同章干扰对；cross 层：相邻块衔接。产出直接并入 v2 题库。"""
    def sec2(s):                      # 二级名，无二级时退回全名（打印用，别让 IndexError 断批）
        p = s.split(" > ")
        return p[1] if len(p) > 1 else p[0]
    hard_items, cross_items = [], []
    for a, b in sample_hard_pairs(chunks):
        d = ask_raw(HARD_PROMPT.format(sec_a=a["section"], content_a=a["content"][:700],
                                       sec_b=b["section"], content_b=b["content"][:700]))
        if not d or "q" not in d:
            print("  [skip hard]", a["section"][:30])
            continue
        hard_items.append({"q": d["q"], "layer": "hard",
                           "expect_section": a["section"], "expect_chunk": a["chunk"],
                           "distractor_section": b["section"],
                           "answer_key": d.get("answer", "")[:120]})
        print("  [hard] %s ⟷ %s | %s" % (sec2(a["section"])[:16],
                                          sec2(b["section"])[:16], d["q"][:36]))
    for a, b in sample_cross_pairs(chunks):
        d = ask_raw(CROSS_PROMPT.format(s1=a["section"], c1=a["content"][:700],
                                        s2=b["section"], c2=b["content"][:700]))
        if not d or "q" not in d:
            print("  [skip cross]", a["section"][:30])
            continue
        cross_items.append({"q": d["q"], "layer": "cross",
                            "expect_sections": [a["section"], b["section"]],
                            "expect_chunks": [a["chunk"], b["chunk"]],
                            "answer_key": d.get("answer", "")[:120]})
        print("  [cross] %s + %s | %s" % (sec2(a["section"])[:14],
                                          sec2(b["section"])[:14], d["q"][:36]))
    return hard_items, cross_items


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=None)
    ap.add_argument("--append-hard-cross", action="store_true",
                    help="只补 hard/cross 层并并入已生成的题库（direct/rewrite/absent 不动）")
    args = ap.parse_args()

    if args.append_hard_cross:
        chunks = pull_chunks()
        hard, cross = gen_hard_cross(chunks)
        data = json.load(open(OUT, encoding="utf-8"))
        data["layers"]["hard"] = hard
        data["layers"]["cross"] = cross
        with open(OUT, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        print("已补: hard=%d cross=%d -> %s" % (len(hard), len(cross), OUT))
        return

    print("== 拉块 & 抽种子 ==")
    chunks = pull_chunks()
    seeds = sample_seeds(chunks)
    print("种子块:", len(seeds))

    print("== 9b 出题（离线批量）==")
    t0 = time.time()
    direct, rewrite = gen_batch(seeds, args.limit)
    print("出题耗时 %.0fs | direct=%d rewrite=%d" % (time.time() - t0, len(direct), len(rewrite)))

    data = {"version": 2, "generated": "2026-12-13", "seed": SEED,
            "layers": {"direct": direct, "rewrite": rewrite,
                       "hard": [], "cross": [], "absent": [{"q": q, "layer": "absent"} for q in ABSENT]}}
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    print("已写:", OUT, "（hard/cross 层待补：需相邻块与同章干扰块，下一批脚本）")


if __name__ == "__main__":
    main()
