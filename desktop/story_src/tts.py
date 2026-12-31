# 给 resources/wordlist_stories.json 的每一段生成朗读音频（edge-tts），并可回听校验。
# 环境（一次）：python3 -m venv desktop/story_src/.venv && desktop/story_src/.venv/bin/pip install edge-tts faster-whisper
# 用法：desktop/story_src/.venv/bin/python desktop/story_src/tts.py [--verify] [--force] [--data=目录]
#   默认只生成缺失的段落（增量，音色或输出格式 FORMAT 变了的也会重做），并清理不再被引用的旧文件；--force 全部重来
#   --verify  用 faster-whisper 转写后与原文逐词比对，结果记入 manifest.json；另列出多音词位置供人工听
#   --align   用 faster-whisper 的逐词时间戳算出每句话在音频里的起点，写入 sentences.json（增量；--realign 全部重算）
#             页面用它实现「朗读时点一个词 → 跳回这句话的开头重读」；改了文字、重新生成音频后要再跑一次
# 产物：mac_data/story_audio/<sha1(段落纯文本) 前 16 位>.mp3 + manifest.json（不入库）
#   之后 ./gradlew :desktop:exportHtml 会按同样的 hash 把音频带进页面（HtmlExporter.kt 的 storyAudioName）
import asyncio, difflib, hashlib, json, os, re, subprocess, sys

VOICE = 'en-US-AvaNeural'
# 输出格式：edge-tts 库里写死 24kHz/48kbps，这里在请求发出前替换成 96kbps（免费接口的上限；48kHz 的格式会被拒绝）
FORMAT = 'audio-24khz-96kbitrate-mono-mp3'
LIB_FORMAT = 'audio-24khz-48kbitrate-mono-mp3'
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SRC = os.path.join(ROOT, 'desktop/src/main/resources/wordlist_stories.json')
opts = dict(a.lstrip('-').partition('=')[::2] for a in sys.argv[1:])
OUT = os.path.join(opts.get('data') or os.path.join(ROOT, 'mac_data'), 'story_audio')
MANIFEST = os.path.join(OUT, 'manifest.json')
SENTENCES = os.path.join(OUT, 'sentences.json')  # {音频文件名: [[句首在段落纯文本里的字符下标, 秒], ...]}

# 读起来两种发音都可能的词：转写比对分辨不了，只能人工听
HETERONYMS = set('''read lead live wind close tear bow row wound minute present record object content
desert refuse produce project contract conduct permit rebel subject use excuse house separate
perfect bass dove sow does polish lives contest increase decrease import export insult protest
progress conflict convert suspect transport update upset survey address combine graduate
estimate moderate elaborate alternate appropriate deliberate duplicate associate advocate'''.split())


def plain(p):  # 与 HtmlExporter.kt 的 storyPlain 保持一致
    return re.sub(r'\*\*([^*|]+)(?:\|[^*]+)?\*\*', r'\1', p)


def speak(text):  # 送去合成的文字：话被打断时写的「 -"」会被念成 dash，换成破折号（只影响读法，不影响文件名）
    return re.sub(r'\s-(?=["”’])', '—', text)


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


ABBR = {'mr', 'mrs', 'ms', 'dr', 'st', 'prof', 'vs', 'etc'}


def sentence_starts(text):
    """段落纯文本里每句话开头的字符下标。句末标点（可带右引号/括号）+ 空白 + 非小写开头才算断句。"""
    starts = [0]
    for m in re.finditer(r'[.!?…]+["”’\')\]]*\s+', text):
        nxt = text[m.end():m.end() + 1]
        if not nxt or nxt.islower(): continue                       # "Scary?" she asked. 这种不断
        before = re.search(r"([A-Za-z]+)$", text[:m.start()])
        if text[m.start()] == '.' and before and (before.group(1).lower() in ABBR or len(before.group(1)) == 1): continue
        starts.append(m.end())
    return starts


def pos_words(t):
    """同 words()，但带上每个词在原文里的字符下标。"""
    out = []
    for m in re.finditer(r"[A-Za-z'’‘]+|\d+", t):
        w = m.group(0).lower().replace('’', "'").replace('‘', "'").strip("'")
        if w: out += [(x, m.start()) for x in SAME.get(w, NUM.get(w, w)).split()]
    return out


def align(model, text, path):
    """返回 [[句首字符下标, 起始秒], ...]；第一句恒为 0 秒。"""
    starts = sentence_starts(text)
    if len(starts) == 1: return [[0, 0]]
    segs, _ = model.transcribe(path, language='en', beam_size=5, condition_on_previous_text=False, word_timestamps=True)
    b = []                                                           # (归一后的词, 起, 止)
    for s in segs:
        for w in s.words or []:
            b += [(x, w.start, w.end) for x in words(w.word)]
    a = pos_words(text)
    a2b = {}
    for blk in difflib.SequenceMatcher(None, [x for x, _ in a], [x for x, _, _ in b], autojunk=False).get_matching_blocks():
        for k in range(blk.size): a2b[blk.a + k] = blk.b + k
    out = [[0, 0]]
    for c in starts[1:]:
        ai = next((i for i, (_, pos) in enumerate(a) if pos >= c), None)
        if ai is None: continue
        if ai in a2b:                                                # 句首词对上了：起点往前留一点，但不越过上一个词的结尾
            bi = a2b[ai]
            t = max(b[bi - 1][2] + 0.02 if bi else 0, b[bi][1] - 0.3)
        else:                                                        # 没对上：用前面最近一个对上的词的结尾
            prev = max((i for i in a2b if i < ai), default=None)
            if prev is None: continue
            t = b[a2b[prev]][2]
        t = round(t, 2)
        if t > out[-1][1]: out.append([c, t])
    return out


def duration(f):
    try:
        r = subprocess.run(['ffprobe', '-v', 'error', '-show_entries', 'format=duration', '-of', 'csv=p=0', f],
                           capture_output=True, text=True)
        return round(float(r.stdout.strip() or 0), 2)
    except FileNotFoundError:                 # 没装 ffmpeg（Windows 上常见）：用 faster-whisper 自带的 PyAV 读时长
        import av
        with av.open(f) as c:
            return round(float(c.duration or 0) / av.time_base, 2)


def whisper_model():
    """faster-whisper 的解码还在传 PyAV 新版已删掉的 metadata_errors 参数：包一层丢掉它，新旧 PyAV 都能跑。"""
    import av
    from faster_whisper import WhisperModel
    if not getattr(av.open, '_story_compat', False):
        orig = av.open

        def av_open(*a, metadata_errors=None, **k):
            try:
                return orig(*a, metadata_errors=metadata_errors, **k) if metadata_errors else orig(*a, **k)
            except TypeError:
                return orig(*a, **k)
        av_open._story_compat = True
        av.open = av_open
    return WhisperModel(opts.get('model') or 'small.en', device='cpu', compute_type='int8')


def use_format():
    import aiohttp
    if FORMAT == LIB_FORMAT or getattr(aiohttp.ClientWebSocketResponse, '_story_fmt', False): return
    send = aiohttp.ClientWebSocketResponse.send_str

    async def send_str(self, data, *a, **k):
        return await send(self, data.replace(LIB_FORMAT, FORMAT), *a, **k)
    aiohttp.ClientWebSocketResponse.send_str = send_str
    aiohttp.ClientWebSocketResponse._story_fmt = True


async def synth(text, path):
    import edge_tts
    use_format()
    for attempt in range(8):  # 接口偶尔连续重置连接，退避久一点
        try:
            tmp = path + '.part'
            # aiohttp 默认不读环境变量里的代理，直连容易被重置，这里显式带上
            proxy = os.environ.get('HTTPS_PROXY') or os.environ.get('https_proxy') or None
            await edge_tts.Communicate(speak(text), VOICE, proxy=proxy).save(tmp)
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
        old = manifest.get(n, {})                                    # 没记 fmt 的是旧的 48kbps 文件
        if 'force' not in opts and os.path.exists(f) and old.get('voice') == VOICE and old.get('fmt', LIB_FORMAT) == FORMAT: continue
        asyncio.run(synth(text, f))
        manifest[n] = {'voice': VOICE, 'fmt': FORMAT, 'where': where, 'dur': duration(f), 'words': len(words(text))}
        made += 1
        print('生成', where, manifest[n]['dur'], 's')
        json.dump(manifest, open(MANIFEST, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    stale = [f for f in os.listdir(OUT) if f.endswith('.mp3') and f not in wanted]
    for f in stale: os.remove(os.path.join(OUT, f))
    manifest = {k: v for k, v in manifest.items() if k in wanted}

    if 'verify' in opts:
        model = whisper_model()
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

    if 'align' in opts or 'realign' in opts:
        model = whisper_model()
        sent = json.load(open(SENTENCES, encoding='utf-8')) if os.path.exists(SENTENCES) and 'realign' not in opts else {}
        sent = {k: v for k, v in sent.items() if k in wanted}
        todo = [(w, t) for w, t in paras if name_of(t) not in sent and os.path.exists(os.path.join(OUT, name_of(t)))]
        if opts.get('limit'): todo = todo[:int(opts['limit'])]
        for k, (where, text) in enumerate(todo):
            n = name_of(text)
            if n in sent: continue                                   # 文本相同的段落共用
            sent[n] = align(model, text, os.path.join(OUT, n))
            want = len(sentence_starts(text))
            if len(sent[n]) < want: print('句子没对全', where, n, '%d / %d' % (len(sent[n]), want))
            if 'show' in opts:
                for c, t in sent[n]: print('   %6.2f  %s' % (t, text[c:c + 60]))
            if k % 20 == 19:
                print('对齐 %d / %d' % (k + 1, len(todo)), flush=True)
                json.dump(sent, open(SENTENCES, 'w', encoding='utf-8'))
        json.dump(sent, open(SENTENCES, 'w', encoding='utf-8'))
        print('句子对齐: %d 段，共 %d 句' % (len(sent), sum(len(v) for v in sent.values())))

    json.dump(manifest, open(MANIFEST, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    total = sum(v.get('dur', 0) for v in manifest.values())
    size = sum(os.path.getsize(os.path.join(OUT, f)) for f in os.listdir(OUT) if f.endswith('.mp3'))
    print('段落 %d，本次生成 %d，清理 %d，总时长 %.1f 分钟，%.1f MB → %s' %
          (len(paras), made, len(stale), total / 60, size / 1e6, OUT))


main()
