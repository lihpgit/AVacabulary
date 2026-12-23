# 把 gaokao_part*.py 里碰巧出现、还没标注的「高考 / 四级 / 六级未斩词」补标成 **word** 或 **变形|原形**（每个词只标第一次出现）。
# 只改标注，不改文字，所以朗读文本和音频文件名都不变。用法：python3 -I desktop/story_src/automark.py [--dry] [文件名片段]
import json, re, glob, os, sys
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
HERE = os.path.dirname(os.path.abspath(__file__))
html = open(os.path.join(ROOT, 'mac_data/wordlist/index.html'), encoding='utf-8').read()
W = json.loads(re.search(r'const WORDS = (\[.*?\]);\n', html, re.S).group(1).replace('<\\/', '</'))
# BOOK=cet4 时处理 cet4_part*.py，只补标四级 / 六级的未斩词
PREFIX, BOOKS_OK = {'gaokao': ('gaokao', (1, 2, 3)), 'cet4': ('cet4', (2, 3))}[os.environ.get('BOOK', 'gaokao')]
targets = {w['w'].lower() for w in W if w['s'] == 'unmastered' and w['b'] in BOOKS_OK}
# 太常见、或在文中多半不是词库里那个意思的，不自动标
SKIP = set('given lower even still mean like well too so just very much kind right left last long back down up over wed punch hop living crown'.split())
MARK = re.compile(r'\*\*([^*|]+)(?:\|([^*]+))?\*\*')
TOKEN = re.compile(r"\*\*[^*]+\*\*|[A-Za-z]+(?:'[A-Za-z]+)?")
dry = '--dry' in sys.argv
only = [a for a in sys.argv[1:] if not a.startswith('--')]
files = sorted(glob.glob(os.path.join(HERE, PREFIX + '_part*.py')))
used = set()
for f in files:
    for m in MARK.finditer(open(f, encoding='utf-8').read()): used.add((m.group(2) or m.group(1)).lower())

def lemma(w):
    c = [w]
    if w.endswith('ies') or w.endswith('ied'): c.append(w[:-3] + 'y')
    if w.endswith('es') or w.endswith('ed'): c += [w[:-2], w[:-1]]
    if w.endswith('s'): c.append(w[:-1])
    if w.endswith('ing'): c += [w[:-3], w[:-3] + 'e']
    for x in list(c):
        if len(x) > 3 and x[-1] == x[-2]: c.append(x[:-1])
    return next((x for x in c if x in targets and x not in SKIP and len(x) > 2), None)

n = 0
for f in files:
    if only and not any(o in f for o in only): continue
    src = open(f, encoding='utf-8').read()
    out = []
    for line in src.split('\n'):
        # 只处理英文段落所在的行：以 (" 开头
        if not line.lstrip().startswith('("') or line.lstrip().startswith('("Part '):
            out.append(line); continue
        # 一行里可能同时有英文和中文（短段落）：只动第一个字符串字面量
        m = re.match(r'(\s*\(")((?:[^"\\]|\\.)*)(".*)$', line)
        if not m: out.append(line); continue
        def fix(t, sent_start=[True]):
            s = t.group(0)
            if s.startswith('**'): return s
            k = lemma(s.lower())
            if not k or k in used: return s
            if s[0].isupper() and s.lower() != k and not s.istitle(): return s
            used.add(k)
            global n; n += 1
            print('  +', os.path.basename(f), k, '<-', s)
            return '**%s**' % s if s.lower() == k else '**%s|%s**' % (s, k)
        out.append(m.group(1) + TOKEN.sub(fix, m.group(2)) + m.group(3))
    if not dry: open(f, 'w', encoding='utf-8').write('\n'.join(out))
print('补标', n, '个' + ('（dry run，未写入）' if dry else ''))
