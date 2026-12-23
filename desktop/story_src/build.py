# 把 story_src 里的章节合并进 resources/wordlist_stories.json，并核对目标词。
# 用法：python3 -I desktop/story_src/build.py   （需先生成过 mac_data/wordlist/index.html）
#       BOOK=cet4 python3 -I desktop/story_src/build.py   构建四级故事（cet4_part*.py）；默认构建高考
import json, re, importlib.util, glob, os
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
OUT = os.path.join(ROOT, 'desktop/src/main/resources/wordlist_stories.json')
# 书名、词书下标、源文件前缀、可顺带标注的词书（它们的未斩词也可以标，但不计入本书进度）
BOOKS = {'gaokao': ('高考', 1, 'gaokao', {2: '四级', 3: '六级'}),
         'cet4': ('四级', 2, 'cet4', {3: '六级'})}
BOOK, BOOK_INDEX, PREFIX, EXTRA = BOOKS[os.environ.get('BOOK', 'gaokao')]
chapters = []
for f in sorted(glob.glob(os.path.join(os.path.dirname(os.path.abspath(__file__)), PREFIX + '_part*.py'))):
    spec = importlib.util.spec_from_file_location('m', f); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    chapters += [{'title': t, 'paras': [e for e, _ in ps], 'zh': [z for _, z in ps]} for t, ps in m.CHAPTERS]
old = json.load(open(OUT, encoding='utf-8'))
doc = [s for s in old if s['book'] != BOOK]
doc.append({'book': BOOK, 'state': 'unmastered', 'chapters': chapters})
order = ['中考', '高考', '四级', '六级', '雅思']
doc.sort(key=lambda s: order.index(s['book']) if s['book'] in order else 99)
json.dump(doc, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)

html = open(os.path.join(ROOT, 'mac_data/wordlist/index.html'), encoding='utf-8').read()
W = json.loads(re.search(r'const WORDS = (\[.*?\]);\n', html, re.S).group(1).replace('<\\/', '</'))
target = {w['w'].lower() for w in W if w['s'] == 'unmastered' and w['b'] == BOOK_INDEX}
text = '\n'.join(p for c in chapters for p in c['paras'])
used = [(m.group(2) or m.group(1)).lower() for m in re.finditer(r'\*\*([^*|]+)(?:\|([^*]+))?\*\*', text)]
plain = re.sub(r'\*\*([^*|]+)(?:\|[^*]+)?\*\*', r'\1', text)
print('章节', len(chapters), '英文词数', len(re.findall(r"[A-Za-z']+", plain)))
# 别的故事里已经标过的本书目标词：这里不强求再写，写了也算
MARKS = r'\*\*([^*|]+)(?:\|([^*]+))?\*\*'
elsewhere = {(m.group(2) or m.group(1)).lower() for s in doc if s['book'] != BOOK
             for c in s['chapters'] for p in c['paras'] for m in re.finditer(MARKS, p)} & target
need = target - elsewhere
print('目标词', len(target), '已用', len(set(used) & target), '剩余', len(target - set(used)))
if elsewhere: print('其中别的故事没写过的', len(need), '已用', len(set(used) & need), '剩余', len(need - set(used)))
extra = {i: {w['w'].lower() for w in W if w['s'] == 'unmastered' and w['b'] == i} for i in EXTRA}
for i, name in EXTRA.items(): print('顺带标注', name, len(set(used) & extra[i]), '/', len(extra[i]))
print('标注了但不是目标词:', sorted(set(used) - target - set().union(*extra.values())))
print('重复标注:', sorted({u for u in used if used.count(u) > 1}))
if os.environ.get('REMAINING'): print(', '.join(sorted(need - set(used))))
# 密度：每多少个英文词有一个标注；没有任何标注的段落占多少
MARK = r'\*\*([^*|]+)(?:\|[^*]+)?\*\*'
tot = sum(len(re.findall(r"[A-Za-z']+", re.sub(MARK, r'\1', p))) for c in chapters for p in c['paras'])
zero = sum(len(re.findall(r"[A-Za-z']+", p)) for c in chapters for p in c['paras'] if not re.search(MARK, p))
print('密度: 每 %.0f 词 1 个标注；无标注段落占 %.0f%% 的篇幅' % (tot / max(len(used), 1), 100 * zero / max(tot, 1)))
