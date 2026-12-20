package com.example.testapplication.desktop

import com.example.testapplication.vocab.Word
import com.example.testapplication.vocab.WordBook
import com.example.testapplication.vocab.storyAudioName
import com.example.testapplication.vocab.wordAudioBytesFromZpk
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 导出「单词速览」离线 HTML。运行：./gradlew :desktop:exportHtml [-Pcolumns=5] [-PchangesDir=~/Downloads]
 * 页面内可切换状态（未斩/已斩）与词书。产物写入 mac_data/wordlist/。
 * 生成前会把网页「导出改动」下载的 wordlist-changes*.json 合并进 prefs.json（只改点过斩的词）。
 */
fun main(args: Array<String>) {
    val opts = args.associate { a ->
        val s = a.removePrefix("--"); s.substringBefore('=') to s.substringAfter('=', "")
    }
    val columns = opts["columns"]?.toIntOrNull()?.coerceIn(1, 12) ?: 5

    val changesDir = File(opts["changesDir"]?.ifBlank { null } ?: "${System.getProperty("user.home")}/Downloads")

    val outDir = File(DesktopPaths.dataDir, "wordlist").apply { mkdirs() }

    val repo = DesktopRepository()
    // 词书按优先级顺序加载，按 topicId 去重：每个词归属最高优先级的那本（与 App 一致）
    val books = WordBook.entries.filter { DesktopPaths.roadmap(it).exists() }
    val merged = LinkedHashMap<Int, Pair<Word, Int>>()
    books.forEachIndexed { i, book ->
        for (w in repo.loadWords(book)) merged.putIfAbsent(w.topicId, w to i)
    }

    // 合并网页改动（可能改写 prefs.json），之后再读取最终状态
    val floor = syncChanges(changesDir, merged.values.map { it.first })
    val overrides = DesktopPrefs().loadOverrides()

    // 只分两类，按斩的状态（「不认识」不单列）
    fun stateOf(w: Word): String =
        if (overrides[w.topicId] ?: w.masteredInDb) "mastered" else "unmastered"
    val words = merged.values.sortedBy { it.first.word.lowercase() }

    val audioDir = File(outDir, "html_audio").apply { mkdirs() }

    var audioOk = 0
    var audioMissing = 0
    var audioWritten = 0
    val arr = JSONArray()
    val counts = HashMap<String, Int>()
    for ((w, book) in words) {
        val state = stateOf(w)
        counts.merge(state, 1, Int::plus)
        var rel: String? = null
        val bytes =
            runCatching { repo.readZpk(w.topicId)?.let { wordAudioBytesFromZpk(it) } }.getOrNull()
        if (bytes != null && bytes.isNotEmpty()) {
            val name = "${w.topicId}.${sniffExt(bytes)}"
            val f = File(audioDir, name)
            if (!(f.exists() && f.length() == bytes.size.toLong())) { f.writeBytes(bytes); audioWritten++ }
            rel = "html_audio/$name"
            audioOk++
        } else audioMissing++
        arr.put(JSONObject().apply {
            put("id", w.topicId); put("w", w.word); put("a", w.accent); put("m", w.meanCn)
            put("au", rel ?: JSONObject.NULL)
            put("s", state); put("b", book)
        })
    }

    val tpl = object {}.javaClass.getResourceAsStream("/wordlist_template.html")
        ?.readBytes()?.toString(Charsets.UTF_8) ?: error("缺少资源 wordlist_template.html")
    val json = arr.toString().replace("</", "<\\/")

    // 故事：正文里用 **word** 或 **变形|原形** 标注目标词；标注的词必须在词库里
    val storiesText = object {}.javaClass.getResourceAsStream("/wordlist_stories.json")
        ?.readBytes()?.toString(Charsets.UTF_8) ?: "[]"
    val stories = JSONArray(storiesText)
    // 段落朗读音频：desktop/story_src/tts.py 生成在 story_audio/，按段落纯文本的 hash 命名（core 的 storyAudioName）；没有的段落页面上不出按钮
    val storySrc = File(DesktopPaths.dataDir, "story_audio")
    val storyDst = File(outDir, "story_audio")
    val storyUsed = HashSet<String>()
    var storyParas = 0
    var storyHit = 0                           // 有音频的段落数（文本相同的段落共用一个文件，所以不能数文件）
    // 每句话在音频里的起点（tts.py --align 生成）：{文件名: [[句首字符下标, 秒], ...]}；页面用它做「点词跳回句首重读」
    val sentences = File(storySrc, "sentences.json").takeIf { it.isFile }
        ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() } ?: JSONObject()
    var storyAligned = 0
    for (i in 0 until stories.length()) {
        val chapters = stories.getJSONObject(i).getJSONArray("chapters")
        for (j in 0 until chapters.length()) {
            val c = chapters.getJSONObject(j)
            val paras = c.getJSONArray("paras")
            val au = JSONArray()
            val st = JSONArray()
            for (k in 0 until paras.length()) {
                storyParas++
                val name = storyAudioName(paras.getString(k))
                val src = File(storySrc, name)
                if (src.isFile) {
                    val dst = File(storyDst.apply { mkdirs() }, name)
                    if (!(dst.exists() && dst.length() == src.length())) src.copyTo(dst, overwrite = true)
                    storyUsed += name
                    storyHit++
                    au.put("story_audio/$name")
                    val s = sentences.optJSONArray(name)
                    if (s != null) storyAligned++
                    st.put(s ?: JSONObject.NULL)
                } else { au.put(JSONObject.NULL); st.put(JSONObject.NULL) }
            }
            c.put("au", au)
            c.put("st", st)
            val zh = c.optJSONArray("zh") ?: continue
            if (zh.length() != c.getJSONArray("paras").length()) println("提示: 「${c.getString("title")}」的译文段数与原文不一致")
        }
    }
    val known = words.mapTo(HashSet()) { it.first.word.lowercase() }
    val marked = Regex("""\*\*([^*|]+)(?:\|([^*]+))?\*\*""").findAll(storiesText)
        .map { it.groupValues[2].ifEmpty { it.groupValues[1] }.lowercase() }.toSet()
    val unknown = marked - known
    println("故事: ${stories.length()} 篇，标注目标词 ${marked.size} 个" +
        if (unknown.isEmpty()) "" else "；词库里找不到: $unknown")
    storyDst.listFiles()?.filter { it.name.endsWith(".mp3") && it.name !in storyUsed }?.forEach { it.delete() }
    println("故事音频: $storyHit / $storyParas 段" +
        if (storyHit < storyParas) "（缺的先跑 desktop/story_src/tts.py）" else "")
    println("故事句子时间: $storyAligned / $storyHit 段" +
        if (storyAligned < storyHit) "（缺的先跑 desktop/story_src/tts.py --align）" else "")
    val html = tpl
        .replace("/*__WORDS__*/[]", json)
        .replace("/*__BOOKS__*/[]", JSONArray(books.map { it.displayName }).toString())
        .replace("__COLUMNS__", columns.toString())
        .replace("/*__STORIES__*/[]", stories.toString().replace("</", "<\\/"))
        .replace("/*__FLOOR__*/{}", JSONObject(floor.mapKeys { it.key.toString() }).toString())
    val index = File(outDir, "index.html").apply { writeText(html) }

    println("单词数: ${words.size}  未斩 ${counts["unmastered"] ?: 0} / 已斩 ${counts["mastered"] ?: 0}")
    println("音频: 成功 $audioOk (本次新写 $audioWritten) / 缺失 $audioMissing")
    println("输出: ${index.absolutePath}")
}

/**
 * 合并网页导出的改动。mac_data/html_sync.json 为每个词记一个「时间下限」：
 * 不晚于下限的网页点击一律作废。下限在两种情况下推进：
 * - 该词的改动被合并过（旧导出文件不会重放，别的浏览器改的其他词不受影响）；
 * - 发现该词的状态在别处变了（Mac 版 / 手机导入），以别处为准。
 * 返回下限表，页面用它丢弃已作废的本地记录。
 */
private fun syncChanges(dir: File, words: List<Word>): Map<Int, Long> {
    val syncFile = File(DesktopPaths.dataDir, "html_sync.json")
    // 文件存在但读不出时直接报错：当成空记录会让旧改动全部重放
    val sync = if (syncFile.exists()) JSONObject(syncFile.readText()) else JSONObject()
    val floor = HashMap<Int, Long>()
    sync.optJSONObject("floor")?.let { o -> for (k in o.keys()) floor[k.toInt()] = o.getLong(k) }

    val prefs = DesktopPrefs()
    val overrides = prefs.loadOverrides()
    fun mastered(w: Word) = overrides[w.topicId] ?: w.masteredInDb

    // 与上次生成时的状态对比，找出在别处改过的词
    sync.optJSONArray("mastered")?.let { arr ->
        val last = (0 until arr.length()).mapTo(HashSet()) { arr.getInt(it) }
        val now = System.currentTimeMillis()
        for (w in words) if (mastered(w) != (w.topicId in last)) floor[w.topicId] = now
    }

    val latest = HashMap<Int, Pair<Boolean, Long>>()
    val files = dir.listFiles { f -> f.name.startsWith("wordlist-changes") && f.extension == "json" }
    if (files == null) println("提示: 无法读取 ${dir.absolutePath}，本次未合并网页改动")
    for (f in files.orEmpty()) {
        runCatching {
            val changes = JSONObject(f.readText()).getJSONObject("changes")
            for (key in changes.keys()) {
                val c = changes.getJSONObject(key)
                val id = key.toInt()
                val ts = c.getLong("t")
                if (ts > (floor[id] ?: 0L) && ts > (latest[id]?.second ?: 0L)) latest[id] = c.getBoolean("v") to ts
            }
        }.onFailure { println("提示: 跳过无法解析的 ${f.name}: ${it.message}") }
    }

    if (latest.isNotEmpty()) {
        val prefsFile = File(DesktopPaths.dataDir, "prefs.json")
        if (prefsFile.exists()) prefsFile.copyTo(File(DesktopPaths.dataDir, "prefs.json.bak"), overwrite = true)
        latest.forEach { (id, c) -> overrides[id] = c.first; floor[id] = c.second }
        prefs.saveOverrides(overrides)
        // 与 App 一致：点过斩的词同时移出「不认识」
        prefs.saveNotRecognized(prefs.loadNotRecognized() - latest.keys)
        check(DesktopPrefs().loadOverrides() == overrides) { "写入 prefs.json 失败" }
        println("已合并网页改动: ${latest.size} 个词（原进度备份在 prefs.json.bak）。Mac 版若开着，请先退出再生成，否则会被它覆盖")
    }

    val out = JSONObject()
    out.put("floor", JSONObject(floor.mapKeys { it.key.toString() }))
    out.put("mastered", JSONArray(words.filter(::mastered).map { it.topicId }))
    syncFile.writeText(out.toString())
    return floor
}

/** 按文件头嗅探音频扩展名 */
private fun sniffExt(b: ByteArray): String {
    fun u(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
    return when {
        u(0) == 0x49 && u(1) == 0x44 && u(2) == 0x33 -> "mp3"                 // ID3
        u(0) == 0xFF && (u(1) and 0xF0) == 0xF0 && (u(1) and 0x06) == 0 -> "aac" // ADTS
        u(0) == 0xFF && (u(1) and 0xE0) == 0xE0 -> "mp3"                      // MPEG frame sync
        u(4) == 0x66 && u(5) == 0x74 && u(6) == 0x79 && u(7) == 0x70 -> "m4a"  // ftyp
        u(0) == 0x4F && u(1) == 0x67 && u(2) == 0x67 && u(3) == 0x53 -> "ogg"
        u(0) == 0x52 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x46 -> "wav"
        else -> "mp3"
    }
}
