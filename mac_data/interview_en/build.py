# -*- coding: utf-8 -*-
"""content.json -> index.html（音频在 audio/ 下，按固定文件名引用）
                 + 手机版-<分类>.html（每个分类一个文件，音频全部嵌入，传到手机上用；该分类音频齐全时才生成）。
用法：py build.py      改过 content.json 以后重跑；音频有变化（重跑过 gen_audio.py）也要重跑，单文件版才会更新。
"""
import base64, json, os, html, re, datetime

HERE = os.path.dirname(os.path.abspath(__file__))
doc = json.load(open(os.path.join(HERE, 'content.json'), encoding='utf-8'))


def en_html(t):
    """[[...]] -> 标黄。"""
    return re.sub(r'\[\[(.+?)\]\]', r'<mark>\1</mark>', html.escape(t, quote=False), flags=re.S)


def n_words(t):
    return len(re.findall(r"[A-Za-z0-9'/+_.-]+", t.replace('[[', '').replace(']]', '')))


def render(items):
    """返回 (卡片 HTML, 筛选栏 HTML)。"""
    cards = []
    count = {}
    for it in items:
        count[it['cat']] = count.get(it['cat'], 0) + 1
        total = sum(n_words(p['en']) for p in it['paras'])
        marks = sum(p['en'].count('[[') for p in it['paras'])
        paras = ''.join(
            "<div class='para'><button class='play' data-a='%s-p%d.mp3' aria-label='播放第 %d 段'>▶</button>"
            "<div class='body'><p class='en'>%s</p><p class='zh'>%s</p></div></div>"
            % (it['id'], n, n, en_html(p['en']), html.escape(p['zh']).replace('\n', '<br>'))
            for n, p in enumerate(it['paras'], 1))
        notes = ''.join('<li>%s</li>' % html.escape(x) for x in it['notes'])
        badges = "<span class='chip'>%s</span>" % html.escape(it['src'])
        badges += "<span class='chip ok'>有核实记录</span>" if it['verified'] else "<span class='chip warn'>未核实</span>"
        if marks:
            badges += "<span class='chip todo'>待确认 %d 处</span>" % marks
        badges += "<span class='chip'>%d 词 · 约 %d 秒</span>" % (total, round(total / 150 * 60 / 5) * 5)
        cards.append(
            "<article class='card' data-cat='%s' id='q%s'>"
            "<h2>%s</h2><div class='meta'><span class='chip cat'>%s</span>%s</div>"
            "<div class='para ask'><button class='play' data-a='%s-q.mp3' aria-label='播放提问，然后接着读回答' title='先读提问，停一下，再读完整回答'>▶</button>"
            "<div class='body'><p class='en q'>%s</p></div></div>%s"
            "%s</article>"
            % (html.escape(it['cat']), html.escape(it['id']), html.escape(it['title']), html.escape(it['cat']), badges,
               it['id'], html.escape(it['q']), paras,
               ("<details class='notes'><summary>待确认与提醒（%d 条）</summary><ul>%s</ul></details>" % (len(it['notes']), notes)) if notes else ''))

    fbar = "<button data-f='' class='on'>全部 <i>%d</i></button>" % len(items)
    for c in doc['cats']:
        k = count.get(c, 0)
        fbar += "<button data-f='%s'%s>%s <i>%d</i></button>" % (html.escape(c), '' if k else " class='empty' disabled", html.escape(c), k)
    return ''.join(cards), fbar


CSS = """
:root{--bg:#fbfaf7;--fg:#1f2328;--mut:#6b7280;--line:#e5e2da;--card:#fff;--acc:#1d4ed8;--hit:#fff3b0;--hitfg:#1f2328;--w:#b26a00;--wbg:#fff4dc;--g:#1b6e3c;--gbg:#e6f4ea;--now:#eef4ff}
html[data-theme=dark]{--bg:#16181c;--fg:#e6e6e6;--mut:#9aa0a6;--line:#2c3036;--card:#1d2025;--acc:#8ab4f8;--hit:#5c4a00;--hitfg:#fff;--w:#ffc46b;--wbg:#4a3a14;--g:#81c995;--gbg:#1e3a29;--now:#1f2a3d}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.7 -apple-system,"Segoe UI","Microsoft YaHei",sans-serif}
header{position:fixed;top:0;left:0;right:0;z-index:5;background:var(--bg);border-bottom:1px solid var(--line);padding:10px 16px}
header.compact:not(.open) #fbar{display:none}
#bCat{display:none}
header.compact #bCat{display:inline-block}
.top{display:flex;gap:10px;align-items:center;flex-wrap:wrap;max-width:980px;margin:0 auto}
h1{font-size:18px;margin:0 auto 0 0;font-weight:600}
.tool{display:flex;gap:6px;align-items:center;flex-wrap:wrap}
.tool button,.tool select,#fbar button{font:inherit;font-size:13px;color:var(--fg);background:var(--card);border:1px solid var(--line);border-radius:6px;padding:4px 10px;cursor:pointer}
.tool button.on,#fbar button.on{border-color:var(--acc);color:var(--acc)}
#fbar{display:flex;gap:6px;flex-wrap:wrap;max-width:980px;margin:8px auto 0}
#fbar i{font-style:normal;color:var(--mut);font-size:12px}
#fbar button.empty{opacity:.4;cursor:default}
main{max-width:980px;margin:0 auto;padding:16px}
.card{background:var(--card);border:1px solid var(--line);border-radius:10px;padding:16px 18px;margin-bottom:16px}
.card h2{font-size:16px;margin:0 0 6px;line-height:1.5}
.meta{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:10px}
.chip{font-size:12px;color:var(--mut);border:1px solid var(--line);border-radius:999px;padding:0 8px;line-height:20px}
.chip.cat{color:var(--acc);border-color:var(--acc)}
.chip.warn,.chip.todo{color:var(--w);background:var(--wbg);border-color:transparent}
.chip.ok{color:var(--g);background:var(--gbg);border-color:transparent}
.para{display:flex;gap:10px;padding:8px 6px;border-radius:8px;align-items:flex-start}
.para.now{background:var(--now)}
.para .body{flex:1;min-width:0}
.play{flex:none;width:34px;height:34px;border-radius:50%;border:1px solid var(--line);background:var(--bg);color:var(--acc);font-size:13px;cursor:pointer;margin-top:2px}
.play.miss{color:var(--mut);cursor:not-allowed}
.en{margin:0;font-size:17px;line-height:1.75}
.en.q{font-weight:600}
.zh{margin:4px 0 0;color:var(--mut);font-size:14px;display:none}
body.show-zh .zh{display:block}
body.blind .en{color:transparent;text-shadow:0 0 9px var(--mut);user-select:none}
body.blind .en mark{background:none;color:transparent}
body.blind .para:hover .en,body.blind .para:hover .en mark{color:inherit;text-shadow:none}
mark{background:var(--hit);color:var(--hitfg);padding:1px 2px;border-radius:3px}
.notes{margin-top:8px;font-size:14px;color:var(--mut)}
.notes summary{cursor:pointer;color:var(--w)}
.notes ul{margin:6px 0 0;padding-left:20px}
#msg{font-size:13px;color:var(--w);max-width:980px;margin:6px auto 0;display:none}
footer{max-width:980px;margin:0 auto;padding:0 16px 40px;color:var(--mut);font-size:13px}
@media(max-width:600px){h1{font-size:15px;flex-basis:100%}header{padding:8px 10px}header.compact h1{display:none}#fbar{flex-wrap:nowrap;overflow-x:auto;padding-bottom:4px}#fbar button{flex:none;white-space:nowrap}.tool button,.tool select{padding:4px 8px}.en{font-size:16px}main{padding:10px}.card{padding:12px 10px}}
"""

JS = r"""
function LS(k,v){try{if(v===undefined)return localStorage.getItem(k);localStorage.setItem(k,v)}catch(e){return null}}
var root=document.documentElement,body=document.body,hd=document.querySelector('header'),mainEl=document.querySelector('main');
function theme(t){root.setAttribute('data-theme',t);LS('ien_theme',t)}
theme(LS('ien_theme')||'dark');
document.getElementById('bTheme').onclick=function(){theme(root.getAttribute('data-theme')==='dark'?'light':'dark')};
function toggle(id,cls,key){var b=document.getElementById(id);function set(on){body.classList.toggle(cls,on);b.classList.toggle('on',on);LS(key,on?'1':'0')}
  set(LS(key)==='1');b.onclick=function(){set(!body.classList.contains(cls))}}
toggle('bZh','show-zh','ien_zh');toggle('bBlind','blind','ien_blind');
// 顶栏固定；正文按「展开状态」的顶栏高度留白，分类栏折叠时正文不跳动
function pad(){var c=hd.classList.contains('compact'),o=hd.classList.contains('open');hd.classList.remove('compact','open');
  mainEl.style.paddingTop=(hd.offsetHeight+16)+'px';hd.classList.toggle('compact',c);hd.classList.toggle('open',o)}
// 分类栏：往下看内容时折叠，回到顶部或点「分类」展开
var bCat=document.getElementById('bCat'),lastY=0;
function catLabel(f){bCat.textContent='分类：'+(f||'全部')+' ▾'}
bCat.onclick=function(){hd.classList.toggle('open')};
addEventListener('scroll',function(){var y=window.pageYOffset;
  if(y<10){hd.classList.remove('compact','open')}
  else if(y>lastY+4){hd.classList.add('compact');hd.classList.remove('open')}
  lastY=y},{passive:true});
// 分类筛选（记住上次选择）
function applyF(f){document.querySelectorAll('.card').forEach(function(c){c.style.display=(!f||c.dataset.cat===f)?'':'none'});
  document.querySelectorAll('#fbar button').forEach(function(b){b.classList.toggle('on',b.dataset.f===f)});catLabel(f);LS('ien_filter',f)}
document.getElementById('fbar').addEventListener('click',function(e){var b=e.target.closest('button');if(b&&!b.disabled){stop();applyF(b.dataset.f);hd.classList.remove('open');window.scrollTo(0,0)}});
var f0=LS('ien_filter')||'';if(f0&&!document.querySelector('.card[data-cat="'+f0.replace(/"/g,'')+'"]'))f0='';applyF(f0);
pad();addEventListener('resize',pad);
// 朗读。点某一段的 ▶：只读这一段，读完即停。点提问的 ▶：读提问，停一下，再把这道题的回答逐段读完，然后停。
var EMB=window.AUDIO||null,urls={},au=new Audio(),cur=null,queue=[],timer=0,sp=document.getElementById('speed');
var GAP_Q=1200,GAP_P=600;
sp.value=LS('ien_speed')||'1';sp.onchange=function(){au.playbackRate=+sp.value;LS('ien_speed',sp.value)};
function srcOf(name){if(!EMB)return 'audio/'+name;if(!EMB[name])return '';
  if(!urls[name]){var bin=atob(EMB[name]),n=bin.length,u=new Uint8Array(n);while(n--)u[n]=bin.charCodeAt(n);
    urls[name]=URL.createObjectURL(new Blob([u],{type:'audio/mpeg'}))}return urls[name]}
function mark(btn,playing){if(!btn)return;btn.textContent=playing?'❚❚':'▶';btn.closest('.para').classList.toggle('now',playing)}
function stop(){clearTimeout(timer);timer=0;queue=[];au.pause();mark(cur,false);cur=null}
function say(t){var m=document.getElementById('msg');m.textContent=t;m.style.display=t?'block':'none';pad()}
function start(b){mark(cur,false);cur=b;au.src=srcOf(b.dataset.a);au.playbackRate=+sp.value;mark(b,true);
  if(b.getBoundingClientRect().bottom>innerHeight||b.getBoundingClientRect().top<hd.offsetHeight)b.closest('.para').scrollIntoView({block:'center',behavior:'smooth'});
  var p=au.play();if(p&&p.catch)p.catch(function(){})}
au.addEventListener('ended',function(){var prev=cur;mark(cur,false);cur=null;
  if(!queue.length)return;var nx=queue.shift();
  nx.closest('.para').classList.add('now');
  timer=setTimeout(function(){timer=0;start(nx)},prev.closest('.para').classList.contains('ask')?GAP_Q:GAP_P)});
au.addEventListener('error',function(){if(!cur)return;cur.classList.add('miss');cur.title='这一段的音频还没有生成';var b=cur;stop();mark(b,false);
  say(EMB?'这一段没有嵌入音频，请在电脑上重新生成后再传一次。':'有段落还没有音频：在本页所在文件夹里双击 make_audio.bat 生成后刷新页面。')});
document.addEventListener('click',function(e){var b=e.target.closest('.play');if(!b)return;
  if(b===cur&&!timer){if(au.paused){au.play();mark(b,true)}else{au.pause();b.textContent='▶'}return}
  document.querySelectorAll('.para.now').forEach(function(x){x.classList.remove('now')});
  stop();if(document.getElementById('msg').style.display==='block')say('');
  if(b.closest('.para').classList.contains('ask'))queue=[].slice.call(b.closest('.card').querySelectorAll('.para:not(.ask) .play'));
  start(b)});
document.addEventListener('keydown',function(e){if(e.key==='Escape'){document.querySelectorAll('.para.now').forEach(function(x){x.classList.remove('now')});stop()}});
"""

def page(items, embed_js):
    cards, fbar = render(items)
    return """<!DOCTYPE html>
<html lang="zh-CN" data-theme="dark"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>面试英文口述 · 听说练习</title><style>%s</style></head><body>
<header><div class="top"><h1>面试英文口述 · 听说练习</h1>
<div class="tool"><button id="bCat">分类 ▾</button><label for="speed" style="font-size:13px;color:var(--mut)">语速</label>
<select id="speed"><option value="0.75">0.75×</option><option value="0.85">0.85×</option><option value="1">1×</option><option value="1.15">1.15×</option></select>
<button id="bZh">显示中文</button><button id="bBlind">盲听</button><button id="bTheme">☀︎ / ☾</button></div></div>
<div id="fbar">%s</div><div id="msg"></div></header>
<main>%s</main>
<footer>共 %d 题。点某一段前面的 ▶ 只读这一段，读完即停。点提问前面的 ▶：先读提问，停一下，再把这道题的回答逐段读完。
再点一次暂停或继续，点别的段落会切换过去。黄色标出的是需要你本人确认事实的句子，确认之前先不要背。
盲听模式会把英文模糊掉，电脑上鼠标移到某一段可以临时看到。生成于 %s。</footer>
%s<script>%s</script></body></html>""" % (CSS, fbar, cards, len(items),
                                         datetime.date.today().isoformat(), embed_js, JS)


def unit_names(items):
    return ['%s-q.mp3' % i['id'] for i in items] + \
           ['%s-p%d.mp3' % (i['id'], n) for i in items for n in range(1, len(i['paras']) + 1)]


open(os.path.join(HERE, 'index.html'), 'w', encoding='utf-8').write(page(doc['items'], ''))
print('已生成 index.html：%d 题，%d 段可朗读' % (len(doc['items']), len(unit_names(doc['items']))))

# 手机版：每个分类一个单文件，音频用 base64 嵌进页面（全部放一个文件会大到手机打不开）
adir = os.path.join(HERE, 'audio')
old = os.path.join(HERE, 'index_single.html')  # 早期的「全部一个文件」版本，已被分类版取代
if os.path.exists(old):
    os.remove(old)
for c in doc['cats']:
    items = [i for i in doc['items'] if i['cat'] == c]
    if not items:
        continue
    short = re.sub(r'[^0-9A-Za-z\u4e00-\u9fff]+', '', c.split('/')[0]) or 'cat'
    out = os.path.join(HERE, '手机版-%s.html' % short)
    names = unit_names(items)
    missing = [n for n in names if not os.path.exists(os.path.join(adir, n))]
    if missing:
        print('没有生成 %s：还缺 %d 段音频（先运行 make_audio.bat）。' % (os.path.basename(out), len(missing)))
        continue
    emb = {n: base64.b64encode(open(os.path.join(adir, n), 'rb').read()).decode('ascii') for n in names}
    open(out, 'w', encoding='utf-8').write(page(items, '<script>window.AUDIO=%s</script>' % json.dumps(emb)))
    print('已生成 %s：%d 题，内嵌 %d 段音频，%.1f MB' % (os.path.basename(out), len(items), len(emb), os.path.getsize(out) / 1048576))
