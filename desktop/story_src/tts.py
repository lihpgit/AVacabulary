# 给 resources/wordlist_stories.json 的每一段生成朗读音频（edge-tts），并可回听校验。
# 环境（一次）：python3 -m venv desktop/story_src/.venv && desktop/story_src/.venv/bin/pip install edge-tts faster-whisper
# 用法：desktop/story_src/.venv/bin/python desktop/story_src/tts.py [--verify] [--force] [--data=目录]
#   默认只生成缺失的段落（增量），并清理不再被引用的旧文件；--force 全部重来（换音色时用）
#   --verify  用 faster-whisper 转写后与原文逐词比对，结果记入 manifest.json；另列出多音词位置供人工听
# 产物：mac_data/story_audio/<sha1(段落纯文本) 前 16 位>.mp3 + manifest.json（不入库）
#   之后 ./gradlew :desktop:exportHtml 会按同样的 hash 把音频带进页面（HtmlExporter.kt 的 storyAudioName）
import asyncio, difflib, hashlib, json, os, re, subprocess, sys

VOICE = 'en-US-AvaNeural'
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SRC = os.path.join(ROOT, 'desktop/src/main/resources/wordlist_stories.json')
opts = dict(a.lstrip('-').partition('=')[::2] for a in sys.argv[1:])
OUT = os.path.join(opts.get('data') or os.path.join(ROOT, 'mac_data'), 'story_audio')
MANIFEST = os.path.join(OUT, 'manifest.json')

# 读起来两种发音都可能的词：转写比对分辨不了，只能人工听
HETERONYMS = set('''read lead live wind close tear bow row wound minute present record object content
desert refuse produce project contract conduct permit rebel subject use excuse house separate
perfect bass dove sow does polish lives contest increase decrease import export insult protest
progress conflict convert suspect transport update upset survey address combine graduate
estimate moderate elaborate alternate appropriate deliberate duplicate associate advocate'''.split())


def plain(p):  # 与 HtmlExporter.kt 的 storyPlain 保持一致
    return re.sub(r'\*\*([^*|]+)(?:\|[^*]+)?\*\*', r'\1', p)


def name_of(text):  # 与 HtmlExporter.kt 的 storyAudioName 保持一致
    return hashlib.sha1(text.encode('utf-8')).hexdigest()[:16] + '.mp3'


# 转写会把英式拼写写成美式、把数字词写成阿拉伯数字：比对前归一，免得误报
SAME = {'colour': 'color', 'harbour': 'harbor', 'grey': 'gray', 'moustache': 'mustache', 'offence': 'offense',
        'travellers': 'travelers', 'traveller': 'traveler', 'centre': 'center', 'metre': 'meter', 'theatre': 'theater',
        'favourite': 'favorite', 'neighbour': 'neighbor', 'honour': 'honor', 'labour': 'labor', 'defence': 'defense',
        'seafloor': 'sea floor', 'pee': 'pe', 'p': 'pe'}
NUM = dict(zip(map(str, range(21)), '''zero one two three four five six seven eight nine ten eleven twelve thirteen
fourteen fifteen sixteen seventeen eighteen nineteen twenty'''.split()))


def words(t):
    t = t.lower().replace('’', "'").replace('‘', "'")
    out = []
    for w in re.findall(r"[a-z']+|\d+", t):
        w = w.strip("'")
        if w: out += SAME.get(w, NUM.get(w, w)).split()
    return out


def duration(f):
    r = subprocess.run(['ffprobe', '-v', 'error', '-show_entries', 'format=duration', '-of', 'csv=p=0', f],
                       capture_output=True, text=True)
    return round(float(r.stdout.strip() or 0), 2)


async def synth(text, path):
    import edge_tts
    for attempt in range(8):  # 接口偶尔连续重置连接，退避久一点
        try:
            tmp = path + '.part'
            # aiohttp 默认不读环境变量里的代理，直连容易被重置，这里显式带上
            proxy = os.environ.get('HTTPS_PROXY') or os.environ.get('https_proxy') or None
            await edge_tts.Communicate(text, VOICE, proxy=proxy).save(tmp)
            if os.path.getsize(tmp) < 1000: raise RuntimeError('音频过小')
            os.replace(tmp, path)
            return
        except Exception as e:  # noqa
            if attempt == 7: raise
            print('  重试', attempt + 1, repr(e)[:120])
            await asyncio.sleep(5 * (attempt + 1))


def main():
    os.makedirs(OUT, exist_ok=True)
    doc = json.load(open(SRC, encoding='utf-8'))
    paras = []  # (定位, 纯文本)
    for s in doc:
        for c in s['chapters']:
            for i, p in enumerate(c['paras']):
                paras.append(('%s/%s/第%d段' % (s['book'], c['title'], i + 1), plain(p)))
    manifest = json.load(open(MANIFEST, encoding='utf-8')) if os.path.exists(MANIFEST) else {}
    wanted = {name_of(t) for _, t in paras}

    made = 0
    for where, text in paras:
        n = name_of(text)
        f = os.path.join(OUT, n)
        if 'force' not in opts and os.path.exists(f) and manifest.get(n, {}).get('voice') == VOICE: continue
        asyncio.run(synth(text, f))
        manifest[n] = {'voice': VOICE, 'where': where, 'dur': duration(f), 'words': len(words(text))}
        made += 1
        print('生成', where, manifest[n]['dur'], 's')
        json.dump(manifest, open(MANIFEST, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    stale = [f for f in os.listdir(OUT) if f.endswith('.mp3') and f not in wanted]
    for f in stale: os.remove(os.path.join(OUT, f))
    manifest = {k: v for k, v in manifest.items() if k in wanted}

    if 'verify' in opts:
        from faster_whisper import WhisperModel
        model = WhisperModel(opts.get('model') or 'small.en', device='cpu', compute_type='int8')
        for where, text in paras:
            n = name_of(text)
            if manifest[n].get('verify') == 'ok' and 'reverify' not in opts: continue
            segs, _ = model.transcribe(os.path.join(OUT, n), language='en', beam_size=5,
                                       condition_on_previous_text=False, initial_prompt=None)
            a, b = words(text), words(' '.join(s.text for s in segs))
            diffs = ['%s: 原文[%s] 听到[%s]' % (tag, ' '.join(a[i1:i2]), ' '.join(b[j1:j2]))
                     for tag, i1, i2, j1, j2 in difflib.SequenceMatcher(None, a, b, autojunk=False).get_opcodes()
                     if tag != 'equal']
            manifest[n]['verify'] = diffs or 'ok'
            manifest[n]['where'] = where
            if diffs: print('疑似', where, n, *diffs, sep='\n   ')
        bad = sum(1 for v in manifest.values() if v.get('verify') not in (None, 'ok'))
        print('校验: 一致 %d / 疑似 %d' % (sum(1 for v in manifest.values() if v.get('verify') == 'ok'), bad))
        print('多音词（需人工听）:')
        for where, text in paras:
            hit = sorted({w for w in words(text) if w in HETERONYMS})
            if hit: print('  ', where, name_of(text), ', '.join(hit))

    json.dump(manifest, open(MANIFEST, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    total = sum(v.get('dur', 0) for v in manifest.values())
    size = sum(os.path.getsize(os.path.join(OUT, f)) for f in os.listdir(OUT) if f.endswith('.mp3'))
    print('段落 %d，本次生成 %d，清理 %d，总时长 %.1f 分钟，%.1f MB → %s' %
          (len(paras), made, len(stale), total / 60, size / 1e6, OUT))


main()
