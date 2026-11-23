# -*- coding: utf-8 -*-
"""生成知识库静态浏览器 browse.html（章节分组+搜索+图片查看），数据源 chunks.jsonl"""
import json, html, sys
sys.stdout.reconfigure(encoding="utf-8")

recs = []
with open(r"D:\projects\kb\data\chunks.jsonl", encoding="utf-8") as f:
    for line in f:
        recs.append(json.loads(line))

# 按一级章节分组
groups = {}
for r in recs:
    ch = (r.get("section_path") or "(无章节)").split(" > ")[0].strip()
    groups.setdefault(ch, []).append(r)

def esc(s):
    return html.escape(s or "")

cards_js = []
for ch, items in groups.items():
    arr = []
    for r in items:
        imgs = [i for i in (r.get("images") or "").split(";") if i]
        arr.append({"id": r.get("id"), "sec": r.get("section_path"), "text": r.get("text"), "imgs": imgs})
    cards_js.append({"ch": ch, "items": arr})

data = json.dumps(cards_js, ensure_ascii=False)

page = """<!DOCTYPE html>
<html lang="zh"><head><meta charset="utf-8">
<title>知识库浏览器</title>
<style>
body{font-family:system-ui,'Microsoft YaHei';margin:0;display:flex;height:100vh}
#nav{width:260px;overflow-y:auto;border-right:1px solid #ddd;background:#fafafa}
#nav div{padding:8px 12px;cursor:pointer;border-bottom:1px solid #eee;font-size:13px}
#nav div:hover{background:#e8f0fe}
#nav div.active{background:#1a73e8;color:#fff}
#main{flex:1;overflow-y:auto;padding:16px}
#bar{position:sticky;top:0;background:#fff;padding:8px 0;border-bottom:1px solid #eee;z-index:9}
#q{width:60%;padding:6px 10px;font-size:14px}
.card{border:1px solid #e0e0e0;border-radius:8px;padding:12px;margin:10px 0;background:#fff}
.card h3{margin:0 0 6px;font-size:14px;color:#1a73e8}
.card pre{white-space:pre-wrap;font-size:13px;line-height:1.6;margin:6px 0;font-family:inherit}
.card img{max-width:320px;max-height:220px;margin:4px;border:1px solid #ccc;cursor:pointer}
#meta{color:#888;font-size:12px}
#cnt{color:#888;font-size:12px;margin-left:12px}
img.big{position:fixed;inset:0;background:rgba(0,0,0,.85);display:flex;align-items:center;justify-content:center;z-index:99;cursor:zoom-out}
img.big img{max-width:92vw;max-height:92vh;border:none}
</style></head><body>
<div id="nav"><input id="q" placeholder="搜索全文..."><span id="cnt"></span><div id="list"></div></div>
<div id="main"></div>
<script>
const DATA = __DATA__;
const nav = document.getElementById('list'), main = document.getElementById('main'), q = document.getElementById('q');
let cur = null;
function render(ch){
  cur = ch; main.innerHTML = '';
  const g = DATA.find(x=>x.ch===ch); if(!g) return;
  document.getElementById('cnt').textContent = g.items.length + ' 块';
  for(const it of g.items){
    const d = document.createElement('div'); d.className='card';
    const imgs = it.imgs.map(p=>`<img src="../data/${p.replace(/\\\\/g,'/')}" loading="lazy" onclick="zoom(this.src)">`).join('');
    d.innerHTML = `<h3>${esc1(it.sec)}</h3><div id="meta">${it.id}</div><pre>${esc1(it.text)}</pre>${imgs}`;
    main.appendChild(d);
  }
}
function esc1(s){return (s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;')}
function renderNav(filter){
  nav.innerHTML=''; const f = filter||'';
  DATA.filter(g=>!f || g.items.some(it=>(it.text+it.sec).includes(f))).forEach(g=>{
    const d = document.createElement('div');
    d.textContent = `${g.ch} (${g.items.length})`;
    if(g.ch===cur) d.className='active';
    d.onclick=()=>{render(g.ch); document.querySelectorAll('#nav div').forEach(x=>x.classList.remove('active')); d.classList.add('active');};
    if(f) d.onclick=()=>{render(g.ch)};
    nav.appendChild(d);
  });
}
function zoom(src){const o=document.createElement('div');o.className='big';const i=document.createElement('img');i.src=src;o.appendChild(i);o.onclick=()=>o.remove();document.body.appendChild(o);}
let t; q.oninput=()=>{clearTimeout(t);t=setTimeout(()=>{renderNav(q.value.trim()); if(q.value.trim()&&nav.children.length){nav.children[0].click();}},300);};
renderNav(null); render(DATA[0].ch); nav.children[0].classList.add('active');
</script></body></html>"""

page = page.replace("__DATA__", data)
out = r"D:\projects\kb\data\browse.html"
with open(out, "w", encoding="utf-8") as f:
    f.write(page)
import os
print("OK", out, f"{os.path.getsize(out)/1e6:.1f} MB, {len(groups)} 章 {len(recs)} 块")
