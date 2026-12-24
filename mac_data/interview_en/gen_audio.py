# -*- coding: utf-8 -*-
"""给 content.json 里的每个问题和每段答案生成朗读音频（edge-tts），可选回听校验。

用法（在本目录下）：
    py gen_audio.py              只生成缺失或文稿改过的音频（增量）
    py gen_audio.py --force      全部重新生成（换音色时用）
    py gen_audio.py --dry        不联网，只打印每段送去合成的文字（检查缩写读法）
    py gen_audio.py --verify     用 faster-whisper 把音频转写回文字，与原文逐词比对，
                                 结果写进 verify_report.txt
环境：py -m pip install edge-tts        （校验另需：py -m pip install faster-whisper）
产物：audio/<题号>-q.mp3、audio/<题号>-p<段号>.mp3、audio/manifest.json
文件名是固定的，index.html 直接按这个名字引用；文稿改了以后 manifest 里的指纹对不上，会自动重做那一段。
"""
import asyncio, difflib, hashlib, json, os, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, 'content.json')
OUT = os.path.join(HERE, 'audio')
MANIFEST = os.path.join(OUT, 'manifest.json')
FALLBACK_QUESTION_VOICE = 'en-US-GuyNeural'

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

# 显示的文字 -> 送去合成的文字。只影响读法，不影响页面上显示的内容。
# 顺序有意义：长的、带所有格的写在前面。要改某个词的读法，改右边就行，然后重跑本脚本。
SAY = [
    ('SOME/IP', 'some I P'),
    ("QNX's", "Q N X's"),
    ('QNX', 'Q N X'),
    ('VHAL', 'V hal'),
    ('AAOS', 'A A O S'),
    ('AIDL', 'A I D L'),
    ('HIDL', 'H I D L'),
    ('MCU', 'M C U'),
    ('SDK', 'S D K'),
    ('DBC', 'D B C'),
    ('SOA', 'S O A'),
    ('OTA', 'O T A'),
    ('AMS', 'A M S'),
    ('JNI', 'J N I'),
    ('HUD', 'H U D'),
    ('TCP', 'T C P'),
    ('C++', 'C plus plus'),
    ('ServiceManager.addService', 'Service Manager dot add service'),
    ('system_server', 'system server'),
    ('SystemUI', 'System U I'),
    ('bindService', 'bind service'),
    ('linkToDeath', 'link to death'),
    ('displayId', 'display I D'),
    ('DisplayManager', 'Display Manager'),
    ('SurfaceView', 'Surface View'),
    ('ServiceLoader', 'Service Loader'),
    ('VehicleService', 'Vehicle Service'),
    ('CarService', 'Car Service'),
    ('oneway', 'one-way'),
    ('AOSP', 'A O S P'),
    ('GNSS', 'G N S S'),
    ('BSP', 'B S P'),
    ('HMI', 'H M I'),
    ('SOP', 'S O P'),
    ('TPM', 'T P M'),
    ('FAW', 'F A W'),
    ('GM', 'G M'),
    ('UID', 'U I D'),
    ('IO', 'I O'),
    ('Hvac', 'H vac'),
    ('8155-class', '81 55 class'),
    ('dumpsys', 'dump sys'),
    ('packages/services/Car', 'packages services Car'),
    ('OkHttp', 'O K H T T P'),
    ('setsockopt', 'set sock opt'),
    ('netd', 'net D'),
    ('fwmark', 'F W mark'),
    ('ip rule', 'I P rule'),
    ('PDN', 'P D N'),
    ('DNS', 'D N S'),
    ('VoIP', 'voice over I P'),
    ('B2B', 'B to B'),
    ('25K', '25 K'),
    ('logcat', 'log cat'),
]
# 没有改写、但值得你亲耳确认一遍读法的词
LISTEN = ['CAN', 'HAL', 'Binder', 'Perfetto', 'Presentation', 'jar', 'init', 'IP', 'ID']


def plain(text):
    """去掉页面用的标黄记号 [[...]]。"""
    return text.replace('[[', '').replace(']]', '')


def spoken(text):
    t = plain(text)
    for a, b in SAY:
        t = re.sub(r'(?<![A-Za-z0-9])' + re.escape(a) + r'(?![A-Za-z0-9])', b, t)
    # 其余的驼峰类名（CarAudioService、SurfaceFlinger……）拆成单词再读
    t = re.sub(r'\b[A-Z][a-z]+(?:[A-Z][a-z]+)+\b', lambda m: re.sub(r'(?<=[a-z])(?=[A-Z])', ' ', m.group(0)), t)
    return t


def units(doc):
    """(文件名, 音色, 显示文字) 列表：每题一个问题 + 若干段答案。"""
    out = []
    for it in doc['items']:
        out.append(('%s-q.mp3' % it['id'], doc['voice_question'], it['q']))
        for n, p in enumerate(it['paras'], 1):
            out.append(('%s-p%d.mp3' % (it['id'], n), doc['voice_answer'], p['en']))
    return out


def fingerprint(voice, text):
    return hashlib.sha1((voice + '\n' + text).encode('utf-8')).hexdigest()[:16]


async def synth(text, voice, path):
    import edge_tts
    last = None
    for attempt in range(6):
        try:
            tmp = path + '.part'
            await edge_tts.Communicate(text, voice).save(tmp)
            if os.path.getsize(tmp) < 1000:
                raise RuntimeError('返回的音频是空的')
            os.replace(tmp, path)
            return
        except Exception as e:  # 接口偶尔重置连接，等一会儿再试
            last = e
            await asyncio.sleep(2 + attempt * 3)
    raise last


def words(t):
    t = t.lower().replace('\u2019', "'")
    return [w.strip("'") for w in re.findall(r"[a-z']+|\d+", t) if w.strip("'")]


def verify(todo, manifest):
    try:
        from faster_whisper import WhisperModel
    except ImportError:
        print('没有装 faster-whisper：py -m pip install faster-whisper')
        return
    print('加载转写模型（第一次会下载，约 150MB）……')
    model = WhisperModel('base.en', device='cpu', compute_type='int8')
    lines, bad = [], 0
    for name, voice, text in todo:
        path = os.path.join(OUT, name)
        if not os.path.exists(path):
            continue
        segs, _ = model.transcribe(path, beam_size=5)
        heard = words(' '.join(s.text for s in segs))
        want = words(spoken(text))
        sm = difflib.SequenceMatcher(None, want, heard, autojunk=False)
        ratio = sm.ratio()
        diffs = ['%s -> %s' % (' '.join(want[a:b]) or '(无)', ' '.join(heard[c:d]) or '(无)')
                 for op, a, b, c, d in sm.get_opcodes() if op != 'equal']
        manifest.setdefault(name, {})['match'] = round(ratio, 3)
        flag = '' if ratio >= 0.93 else '   <== 建议人工听'
        bad += ratio < 0.93
        lines.append('%s  相似度 %.3f%s' % (name, ratio, flag))
        lines += ['    原文 -> 听到：' + d for d in diffs]
        print(lines[-1 - len(diffs)])
    lines.append('')
    lines.append('说明：缩写和专有名词（Q N X、V hal、Perfetto 等）转写经常写法不同，出现在差异里不一定是读错；')
    lines.append('普通单词出现在差异里才需要重点听。另外请亲耳确认这些词的读法：' + ', '.join(LISTEN))
    with open(os.path.join(HERE, 'verify_report.txt'), 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines))
    print('校验完成：%d 段建议人工听，详情见 verify_report.txt' % bad)


def main():
    args = set(sys.argv[1:])
    doc = json.load(open(SRC, encoding='utf-8'))
    todo = units(doc)
    if '--dry' in args:
        for name, voice, text in todo:
            print('[%s | %s]\n%s\n' % (name, voice, spoken(text)))
        return
    os.makedirs(OUT, exist_ok=True)
    manifest = json.load(open(MANIFEST, encoding='utf-8')) if os.path.exists(MANIFEST) else {}
    made = kept = failed = 0
    for name, voice, text in todo:
        say = spoken(text)
        fp = fingerprint(voice, say)
        path = os.path.join(OUT, name)
        if ('--force' not in args and os.path.exists(path)
                and manifest.get(name, {}).get('fp') == fp):
            kept += 1
            continue
        try:
            try:
                asyncio.run(synth(say, voice, path))
            except Exception:
                if voice != doc['voice_question']:
                    raise
                asyncio.run(synth(say, FALLBACK_QUESTION_VOICE, path))  # 提问音色不可用时换一个
            manifest[name] = {'fp': fp, 'voice': voice, 'bytes': os.path.getsize(path)}
            made += 1
            print('生成 %s  (%d KB)' % (name, os.path.getsize(path) // 1024))
        except Exception as e:
            failed += 1
            print('失败 %s: %r' % (name, e))
        json.dump(manifest, open(MANIFEST, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    wanted = {n for n, _, _ in todo}
    for f in os.listdir(OUT):  # 清掉文稿里已经没有的旧音频
        if f.endswith('.mp3') and f not in wanted:
            try:
                os.remove(os.path.join(OUT, f))
            except OSError:
                pass
    print('完成：新生成 %d，沿用 %d，失败 %d，共 %d 段' % (made, kept, failed, len(todo)))
    if failed:
        print('有失败的段落，重新运行一次本脚本即可（只会补缺的）。')
    if '--verify' in args:
        verify(todo, manifest)
        json.dump(manifest, open(MANIFEST, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)


if __name__ == '__main__':
    main()
