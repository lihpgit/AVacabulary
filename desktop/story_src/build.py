# 把 story_src 里的章节合并进 resources/wordlist_stories.json，并核对目标词。
# 用法：python3 -I desktop/story_src/build.py   （需先生成过 mac_data/wordlist/index.html）
import json, re, importlib.util, glob, os
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
OUT = os.path.join(ROOT, 'desktop/src/main/resources/wordlist_stories.json')
BOOK, BOOK_INDEX = '高考', 1
chapters = []
for f in sorted(glob.glob(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'gaokao_part*.py'))):
    spec = importlib.util.spec_from_file_location('m', f); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    chapters += [{'title': t, 'paras': [e for e, _ in ps], 'zh': [z for _, z in ps]} for t, ps in m.CHAPTERS]
doc = [s for s in json.load(open(OUT, encoding='utf-8')) if s['book'] != BOOK]
doc.append({'book': BOOK, 'state': 'unmastered', 'chapters': chapters})
json.dump(doc, open(OUT, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)

html = open(os.path.join(ROOT, 'mac_data/wordlist/index.html'), encoding='utf-8').read()
W = json.loads(re.search(r'const WORDS = (\[.*?\]);\n', html, re.S).group(1).replace('<\\/', '</'))
target = {w['w'].lower() for w in W if w['s'] == 'unmastered' and w['b'] == BOOK_INDEX}
text = '\n'.join(p for c in chapters for p in c['paras'])
used = [(m.group(2) or m.group(1)).lower() for m in re.finditer(r'\*\*([^*|]+)(?:\|([^*]+))?\*\*', text)]
plain = re.sub(r'\*\*([^*|]+)(?:\|[^*]+)?\*\*', r'\1', text)
print('章节', len(chapters), '英文词数', len(re.findall(r"[A-Za-z']+", plain)))
print('目标词', len(target), '已用', len(set(used) & target), '剩余', len(target - set(used)))
print('标注了但不是目标词:', sorted(set(used) - target))
print('重复标注:', sorted({u for u in used if used.count(u) > 1}))
if os.environ.get('REMAINING'): print(', '.join(sorted(target - set(used))))
