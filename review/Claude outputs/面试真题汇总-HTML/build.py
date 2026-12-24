#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""面试真题汇总 HTML 生成器。
用法：python3 build.py        （需要 pip3 install markdown）
输入：同目录 data.json（题目归类 + 每次出处的答题评级） + ../../录音/面试复盘-*口述.md
输出：同目录 index.html + pages/<场次>.html（每道题带锚点 #qN，汇总页点出处直接滚到那道题）
复盘原文件只读不改。新增一场：在 data.json 里给对应条目的 occ 加一行，再重跑本脚本。
评级 g：b=没答好 m=有明显缺口 g=答住了 null=未评（只在时间线/章节里的题）。
"""
import json, re, os, glob, html, datetime
import markdown

HERE = os.path.dirname(os.path.abspath(__file__))
REC = os.path.normpath(os.path.join(HERE, '..', '..', '录音'))
QRE = re.compile(r'^\*\*(\d+)(?:[–-](\d+))?[\.、]')

def skey(s):
    return (s[:4], s[5:] or '0000')

def find_sessions():
    d = {}
    for f in glob.glob(os.path.join(REC, '面试复盘-*口述.md')):
        m = re.match(r'面试复盘-(\d{4})(\d{4})(?:-(\d{4}))?-(\d+)问口述\.md$', os.path.basename(f))
        if m:
            sid = m.group(2) + ('-' + m.group(3) if m.group(3) else '')
            d[sid] = {'path': f, 'year': m.group(1), 'n': m.group(4)}
    return dict(sorted(d.items(), key=lambda kv: skey(kv[0])))

def sname(sid, year='2026'):
    t = f"{year}-{sid[:2]}-{sid[2:4]}"
    if len(sid) > 4: t += f" {sid[5:7]}:{sid[7:9]} 场"
    return t

CSS = """
:root{--bg:#fbfaf7;--fg:#1f2328;--mut:#6b7280;--line:#e5e2da;--card:#fff;--b:#c62828;--bbg:#fdecea;--m:#b26a00;--mbg:#fff4dc;--g:#1b6e3c;--gbg:#e6f4ea;--n:#555;--nbg:#eee;--acc:#1d4ed8;--hit:#fff3b0}
html[data-theme=dark]{--bg:#16181c;--fg:#e6e6e6;--mut:#9aa0a6;--line:#2c3036;--card:#1d2025;--b:#ff8a80;--bbg:#4a1f1c;--m:#ffcc80;--mbg:#4a3a14;--g:#81c995;--gbg:#1c3a27;--n:#bbb;--nbg:#30343a;--acc:#8ab4f8;--hit:#5a4a00}
.tg{margin-left:auto;cursor:pointer;border:1px solid var(--line);background:var(--card);color:var(--fg);border-radius:14px;padding:1px 12px;font-size:14px}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:18px/1.75 -apple-system,"PingFang SC","Microsoft YaHei",sans-serif}
main{max-width:none;margin:0;padding:16px 36px 90px}
h1{font-size:27px;margin:12px 0}h2{font-size:22px;margin:34px 0 10px;padding-top:10px;border-top:2px solid var(--line)}h3{font-size:18px;margin:22px 0 6px;color:var(--mut)}
a{color:var(--acc);text-decoration:none}a:hover{text-decoration:underline}
.top{position:sticky;top:0;background:var(--bg);border-bottom:1px solid var(--line);padding:10px 36px;z-index:5;font-size:16px;display:flex;gap:14px;flex-wrap:wrap}
.note{color:var(--mut);font-size:15px}.note p{margin:4px 0}
.it{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:11px 16px;margin:8px 0}
.it .t{font-weight:600}.it .sub{color:var(--mut);font-size:15.5px;margin-top:2px}
.cnt{display:inline-block;min-width:26px;text-align:center;border-radius:12px;padding:0 7px;margin-right:8px;font-size:14px;font-weight:700;background:var(--nbg);color:var(--n)}
.cat{font-size:14px;color:var(--mut);margin-left:8px;font-weight:400}
.chips{margin-top:5px;display:flex;flex-wrap:wrap;gap:5px}
.chip{font-size:15px;padding:2px 10px;border-radius:10px;border:1px solid transparent;white-space:nowrap}
.chip.b{background:var(--bbg);color:var(--b);border-color:var(--b)}.chip.m{background:var(--mbg);color:var(--m)}.chip.g{background:var(--gbg);color:var(--g)}.chip.n{background:var(--nbg);color:var(--n)}
.sum{font-size:14px;color:var(--mut);margin-left:6px}
table{border-collapse:collapse;margin:10px 0;font-size:16px;display:block;overflow-x:auto}th,td{border:1px solid var(--line);padding:4px 8px;vertical-align:top}th{background:var(--nbg)}
blockquote{margin:8px 0;padding:6px 14px;border-left:3px solid var(--acc);background:var(--card)}
code{background:var(--nbg);padding:1px 4px;border-radius:3px;font-size:16px}
p.q{margin-top:26px;padding:6px 10px;border-left:4px solid var(--acc);background:var(--card);scroll-margin-top:60px}
p.q.hit{background:var(--hit)}
.fbar{position:sticky;top:44px;z-index:4;background:var(--bg);padding:8px 0;display:flex;flex-wrap:wrap;gap:6px;align-items:center;border-bottom:1px solid var(--line)}
.fbar button{cursor:pointer;border:1px solid var(--line);background:var(--card);color:var(--fg);border-radius:14px;padding:2px 12px;font-size:15px}
.fbar button.on{background:var(--acc);color:#fff;border-color:var(--acc)}
.it.hide,h3.hide{display:none}
.it{scroll-margin-top:60px}.it.hit{outline:2px solid var(--acc);background:var(--hit)}
.chip.last{outline:2px solid var(--acc);outline-offset:1px;font-weight:700}
a.fab{position:fixed;right:22px;bottom:22px;background:var(--acc);color:#fff;padding:9px 16px;border-radius:22px;font-size:14px;box-shadow:0 2px 8px rgba(0,0,0,.3);z-index:9}
"""
JS = """
function LS(k,v){try{if(v===undefined)return localStorage.getItem(k);localStorage.setItem(k,v);}catch(e){return null}}
function hit(){document.querySelectorAll('.hit').forEach(e=>e.classList.remove('hit'));
 var id=decodeURIComponent(location.hash.slice(1));if(!id)return;var a=document.getElementById(id);if(!a)return;
 var p=a.closest('p')||a;p.classList.add('hit');p.scrollIntoView({block:'start'});
 if(/^i/.test(id)){var y=LS('zt_y'),it=LS('zt_item');if(y!==null&&it===id)window.scrollTo(0,parseInt(y,10));}}
function markLast(){var h=LS('zt_chip');if(!h)return;document.querySelectorAll('a.chip').forEach(function(c){if(c.getAttribute('href')===h)c.classList.add('last');});}
function tg(){var d=document.documentElement,t=d.getAttribute('data-theme')==='dark'?'light':'dark';d.setAttribute('data-theme',t);LS('zt_theme',t);}
function applyF(f){var bar=document.getElementById('fbar');if(!bar)return;f=f||'';var n=0;
 document.querySelectorAll('.it').forEach(function(e){var ok=!f||(f.indexOf('cat:')===0&&e.dataset.cat===f.slice(4))||(f.indexOf('tag:')===0&&('|'+e.dataset.tags+'|').indexOf('|'+f.slice(4)+'|')>=0);e.classList.toggle('hide',!ok);if(ok)n++;});
 document.querySelectorAll('main h3').forEach(function(h){var x=h.nextElementSibling,any=false,has=false;while(x&&!/^H[23]$/.test(x.tagName)){if(x.classList.contains('it')){has=true;if(!x.classList.contains('hide'))any=true;}x=x.nextElementSibling;}h.classList.toggle('hide',has&&!any);});
 bar.querySelectorAll('button').forEach(function(b){b.classList.toggle('on',b.dataset.f===f);});
 document.getElementById('fcount').textContent=f?('  当前显示 '+n+' 条（同一题在优先级区和分类区各算一次）'):'';LS('zt_filter',f);}
document.addEventListener('click',function(e){var b=e.target.closest&&e.target.closest('#fbar button');if(b)applyF(b.dataset.f);});
window.addEventListener('load',function(){applyF(LS('zt_filter')||'');});
window.addEventListener('hashchange',hit);
window.addEventListener('load',function(){setTimeout(hit,30);markLast();
 var m=/[?&]from=(i[\\w-]+)/.exec(location.search);
 if(m){document.querySelectorAll('a.back').forEach(function(b){b.setAttribute('href','../index.html#'+m[1]);});}});
document.addEventListener('click',function(e){var c=e.target.closest&&e.target.closest('a.chip');if(!c)return;
 var it=c.closest('.it');LS('zt_y',String(Math.round(window.scrollY)));LS('zt_chip',c.getAttribute('href'));if(it)LS('zt_item',it.id);});
document.addEventListener('keydown',function(e){if(e.key==='Escape'){var b=document.querySelector('a.back');if(b)location.href=b.href;}});
"""

def page(title, body, top):
    return f"<!DOCTYPE html><html lang='zh'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>{html.escape(title)}</title><script>try{{document.documentElement.setAttribute('data-theme',localStorage.getItem('zt_theme')||'dark')}}catch(e){{document.documentElement.setAttribute('data-theme','dark')}}</script><style>{CSS}</style></head><body><div class='top'>{top}<button class='tg' onclick='tg()'>☀︎ / ☾</button></div><main>{body}</main><script>{JS}</script></body></html>"

def build_session(sid, info, order):
    lines = open(info['path'], encoding='utf-8').read().split('\n')
    starts = [i for i, l in enumerate(lines) if re.match(r'^\*\*1[\.、–-]', l)]
    s0 = starts[-1] if starts else 0
    ids = set()
    for i in range(s0, len(lines)):
        m = QRE.match(lines[i])
        if m:
            a, b = int(m.group(1)), int(m.group(2) or m.group(1))
            if b < a or b - a > 20: b = a
            anchors = ''.join(f'<a id="q{k}"></a>' for k in range(a, b + 1) if f'q{k}' not in ids)
            ids.update(f'q{k}' for k in range(a, b + 1))
            lines[i] = anchors + lines[i]
            if i > 0 and lines[i - 1].strip(): lines[i] = '\n' + lines[i]
    body = markdown.markdown('\n'.join(lines), extensions=['tables', 'fenced_code', 'nl2br', 'sane_lists'])
    body = re.sub(r'<p>(<a id="q\d+"></a>)', r'<p class="q">\1', body)
    k = order.index(sid)
    prev = f"<a href='{order[k-1]}.html'>← {order[k-1]}</a>" if k > 0 else ''
    nxt = f"<a href='{order[k+1]}.html'>{order[k+1]} →</a>" if k + 1 < len(order) else ''
    top = f"<a class='back' href='../index.html'>⬅ 回到刚才的位置</a>{prev}{nxt}<span class='note'>{os.path.basename(info['path'])}</span>"
    body += "<a class='back fab' href='../index.html'>⬅ 返回汇总</a>"
    open(os.path.join(HERE, 'pages', sid + '.html'), 'w', encoding='utf-8').write(page(sname(sid, info['year']) + ' 复盘', body, top))
    return ids

GL = {'b': '❌', 'm': '⚠️', 'g': '✅', None: '·'}
RANK = {'b': 0, 'm': 1, 'g': 2}

def analyse(it):
    per = {}
    for o in it['occ']:
        d = per.setdefault(o['s'], {'g': None, 'occ': []})
        d['occ'].append(o)
        if o['g'] and (d['g'] is None or RANK[o['g']] < RANK[d['g']]): d['g'] = o['g']
    ss = sorted(per, key=skey)
    it['_ss'] = ss; it['_per'] = per
    linked = len(ss)
    it['_cnt'] = max(linked, (it.get('base') or 0) + sum(1 for s in ss if s >= '1116')) if it.get('base') else linked
    graded = [per[s]['g'] for s in ss if per[s]['g']]
    it['_last'] = graded[-1] if graded else None
    it['_bad'] = sum(1 for g in graded if g in ('b', 'm'))
    it['_nb'] = sum(1 for g in graded if g == 'b')
    it['_lastS'] = ss[-1] if ss else ''
    it['_nontech'] = it['cat'].startswith('非技术')

def render_item(it, ids, showcat=True):
    chips = []
    for s in it['_ss']:
        for o in it['_per'][s]['occ']:
            cls = o['g'] or 'n'
            if o['q'] is not None and f"q{o['q']}" in ids.get(s, ()):
                href = f"pages/{s}.html?from=i{it['id']}#q{o['q']}"; lab = f"{s}#{o['label']}"
            else:
                href = f"pages/{s}.html?from=i{it['id']}"; lab = f"{s}{o['label'] if str(o['label']).startswith('@') else '#'+str(o['label'])}"
            chips.append(f"<a class='chip {cls}' href='{href}'>{GL[o['g']]} {html.escape(lab)}</a>")
    sub = ''.join(f"<div class='sub'>↳ {html.escape(re.sub(r'^追问：', '追问：', x))}</div>" for x in it['sub'])
    cat = f"<span class='cat'>{html.escape(it['cat'])}</span>" if showcat else ''
    summ = f"<span class='sum'>没答好/有缺口 {it['_bad']} 场 · 最近一次 {GL[it['_last']]}</span>" if it['_cnt'] > 1 else ''
    tags = '|'.join(it.get('tags') or [])
    return f"<div class='it' id='i{it['id']}' data-cat='{html.escape(it['cat'])}' data-tags='{html.escape(tags)}'><div class='t'><span class='cnt'>{it['_cnt']} 场</span>{html.escape(it['title'])}{cat}{summ}</div>{sub}<div class='chips'>{''.join(chips)}</div></div>"

def main():
    os.makedirs(os.path.join(HERE, 'pages'), exist_ok=True)
    sess = find_sessions(); order = list(sess)
    ids = {s: build_session(s, sess[s], order) for s in order}
    items = json.load(open(os.path.join(HERE, 'data.json'), encoding='utf-8'))['items']
    broken = []
    for it in items:
        analyse(it)
        for o in it['occ']:
            if o['s'] not in sess: broken.append((it['id'], o['s'], 'no session'))
            elif o['q'] is not None and f"q{o['q']}" not in ids[o['s']]: broken.append((it['id'], o['s'], o['q']))
    p0 = [i for i in items if i['_cnt'] >= 2 and i['_last'] in ('b', 'm')]
    p0.sort(key=lambda i: (-i['_bad'], -i['_cnt'], RANK[i['_last']], -i['_nb']))
    p1 = [i for i in items if i['_cnt'] >= 2 and i['_last'] not in ('b', 'm')]
    p1.sort(key=lambda i: -i['_cnt'])
    p2 = [i for i in items if i['_cnt'] == 1 and i['_last'] == 'b']
    p2.sort(key=lambda i: skey(i['_lastS']), reverse=True)
    def sec(lst, nontech): return ''.join(render_item(i, ids) for i in lst if i['_nontech'] == nontech) or "<p class='note'>（无）</p>"
    cats = []
    for i in items:
        if i['cat'] not in cats: cats.append(i['cat'])
    allsec = ''
    for c in cats:
        lst = sorted([i for i in items if i['cat'] == c], key=lambda i: -i['_cnt'])
        allsec += f"<h3 id='c{cats.index(c)}'>{html.escape(c)}（{len(lst)} 条）</h3>" + ''.join(render_item(i, ids, False) for i in lst)
    slist = ' · '.join(f"<a href='pages/{s}.html'>{s}</a>" for s in order)
    nq = sum(int(sess[s]['n']) for s in order)
    cnt = lambda lst, nt: sum(1 for i in lst if i['_nontech'] == nt)
    alltags = []
    for i in items:
        for t in i.get('tags') or []:
            if t not in alltags: alltags.append(t)
    fbar = "<div class='fbar' id='fbar'><span class='note'>筛选：</span><button data-f=''>全部</button>" + ''.join(f"<button data-f='tag:{html.escape(t)}'>★ {html.escape(t)}</button>" for t in alltags) + ''.join(f"<button data-f='cat:{html.escape(c)}'>{html.escape(c)}</button>" for c in cats) + "<span class='note' id='fcount'></span></div>"
    body = f"""<h1>面试真题汇总（{sname(order[0], sess[order[0]]['year'])[:10]} ～ {sname(order[-1], sess[order[-1]]['year'])[:10]}，{len(order)} 场）</h1>
<div class='note'><p>来源：<code>录音/</code> 下 {len(order)} 份复盘，原始题目合计 {nq} 条（文件名题数相加），合并为 {len(items)} 条。生成时间 {datetime.datetime.now():%Y-%m-%d %H:%M}。</p>
<p>每个小标签是一次出处，点击直接跳到那场复盘的那道题并高亮。<span class='chip b'>❌ 没答好</span> <span class='chip m'>⚠️ 有明显缺口</span> <span class='chip g'>✅ 答住了</span> <span class='chip n'>· 未评（只在时间线里，跳到文件）</span></p>
<p>评级是 Claude 按复盘里每题的点评和面试官反应判的，不是复盘原文的结论；标签从左到右按时间排，能看出同一题是在变好还是原地踏步。</p>
<p>排序规则：P0 = 问过 ≥2 场且最近一次仍是 ❌/⚠️，按「没答好的场数 → 总场数」排；P1 = 问过 ≥2 场且最近一次 ✅，按场数排；P2 = 只问过 1 场但 ❌，按时间从近到远。</p>
<p>各场复盘：{slist}</p></div>
{fbar}<h2 id='p0t'>P0 · 技术题：反复问、最近一次还没答好（{cnt(p0, False)} 条）</h2>{sec(p0, False)}
<h2 id='p0n'>P0 · 非技术题：反复问、最近一次还没答好（{cnt(p0, True)} 条）</h2>{sec(p0, True)}
<h2 id='p1'>P1 · 高频题，最近一次答住了（技术 {cnt(p1, False)} 条 / 非技术 {cnt(p1, True)} 条）</h2><h3>技术</h3>{sec(p1, False)}<h3>非技术</h3>{sec(p1, True)}
<h2 id='p2'>P2 · 只问过 1 场但没答好（技术 {cnt(p2, False)} 条 / 非技术 {cnt(p2, True)} 条）</h2><h3>技术</h3>{sec(p2, False)}<h3>非技术</h3>{sec(p2, True)}
<h2 id='all'>全部题目 · 按分类</h2>{allsec}"""
    top = "<b>面试真题汇总</b><a href='#p0t'>P0 技术</a><a href='#p0n'>P0 非技术</a><a href='#p1'>P1 高频</a><a href='#p2'>P2 单次没答好</a><a href='#all'>全部分类</a>"
    open(os.path.join(HERE, 'index.html'), 'w', encoding='utf-8').write(page('面试真题汇总', body, top))
    print(f"sessions={len(order)} questions={nq} items={len(items)} occ={sum(len(i['occ']) for i in items)}")
    print(f"P0 tech={cnt(p0, False)} nontech={cnt(p0, True)} | P1={len(p1)} | P2={len(p2)}")
    print('broken links:', broken)
    return p0, p1, p2

if __name__ == '__main__':
    main()
