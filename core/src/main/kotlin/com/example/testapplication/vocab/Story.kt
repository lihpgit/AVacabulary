package com.example.testapplication.vocab

import org.json.JSONArray
import java.security.MessageDigest

/**
 * 配套故事（wordlist_stories.json）。正文里目标词写成 `**word**` 或 `**变形|原形**`。
 * 三端共用：桌面导出器（HtmlExporter）、Android 故事页、生成音频的 story_src/tts.py（Python 侧须保持同样规则）。
 */
data class StoryChapter(val title: String, val paras: List<String>, val zh: List<String>)

data class Story(val book: String, val state: String, val chapters: List<StoryChapter>) {
    /** 展平后的全部段落（跨章连续编号），播放列表按这个顺序。 */
    val flatParas: List<String> get() = chapters.flatMap { it.paras }
}

/** 段落里的一个片段：[key] 非空表示这是一个可查的英文单词（小写原形或候选形），[target] 为标注的目标词。 */
data class StoryToken(val text: String, val key: String?, val target: Boolean)

private val MARK = Regex("""\*\*([^*|]+)(?:\|([^*]+))?\*\*""")
private val TOKEN = Regex("""\*\*([^*|]+)(?:\|([^*]+))?\*\*|[A-Za-z]+(?:'[A-Za-z]+)?""")

fun parseStories(json: String): List<Story> {
    val arr = JSONArray(json)
    return (0 until arr.length()).map { i ->
        val s = arr.getJSONObject(i)
        val cs = s.getJSONArray("chapters")
        Story(
            book = s.getString("book"),
            state = s.optString("state", "unmastered"),
            chapters = (0 until cs.length()).map { j ->
                val c = cs.getJSONObject(j)
                val ps = c.getJSONArray("paras")
                val zh = c.optJSONArray("zh")
                StoryChapter(
                    title = c.getString("title"),
                    paras = (0 until ps.length()).map { ps.getString(it) },
                    zh = (0 until ps.length()).map { zh?.optString(it, "") ?: "" },
                )
            },
        )
    }
}

/** 去掉目标词标注后的纯文本（就是朗读的文本）。 */
fun storyPlain(para: String): String = MARK.replace(para) { it.groupValues[1] }

/** 段落音频文件名：纯文本 UTF-8 的 SHA-1 前 16 位 + .mp3。须与 story_src/tts.py 的 name_of 一致。 */
fun storyAudioName(para: String): String {
    val sha = MessageDigest.getInstance("SHA-1").digest(storyPlain(para).toByteArray(Charsets.UTF_8))
    return sha.joinToString("") { "%02x".format(it) }.take(16) + ".mp3"
}

/** 把段落切成片段：目标词、普通英文单词、其余标点空白。普通单词的 key 是它的小写原样，查词时再用 [lemmaCandidates]。 */
fun storyTokens(para: String): List<StoryToken> {
    val out = ArrayList<StoryToken>()
    var last = 0
    for (m in TOKEN.findAll(para)) {
        if (m.range.first > last) out += StoryToken(para.substring(last, m.range.first), null, false)
        last = m.range.last + 1
        val shown = m.groups[1]?.value
        if (shown != null) {
            val lemma = m.groups[2]?.value ?: shown
            out += StoryToken(shown, lemma.lowercase(), true)
        } else {
            out += StoryToken(m.value, m.value.lowercase(), false)
        }
    }
    if (last < para.length) out += StoryToken(para.substring(last), null, false)
    return out
}

/** 一个词形可能对应的原形，按可能性排序（规则变化，够查词库用）。 */
fun lemmaCandidates(word: String): List<String> {
    val w = word.lowercase().substringBefore('\'')
    val out = LinkedHashSet<String>()
    out += w
    fun strip(suffix: String, vararg add: String) {
        if (w.length > suffix.length + 2 && w.endsWith(suffix)) {
            val stem = w.dropLast(suffix.length)
            for (a in add) out += stem + a
            // 双写辅音：stopped → stop
            if (stem.length > 2 && stem[stem.length - 1] == stem[stem.length - 2]) out += stem.dropLast(1)
        }
    }
    strip("ies", "y")
    strip("ied", "y")
    strip("es", "", "e")
    strip("s", "")
    strip("ed", "", "e")
    strip("ing", "", "e")
    strip("ly", "")
    strip("er", "", "e")
    strip("est", "", "e")
    return out.toList()
}
