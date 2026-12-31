package com.example.testapplication.vocab

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.testapplication.ui.theme.TestApplicationTheme
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 故事阅读页：按章显示段落（目标词高亮、点词看释义、可显示译文），底部播放条控制段落朗读。
 * 播放在 [StoryPlaybackService] 里，本页只是它的遥控器，所以灭屏 / 离开页面后朗读不会停。
 *
 * 素材在 assets/story/（构建时由 app/build.gradle.kts 的 prepareStoryAssets 同步进来）：
 * wordlist_stories.json + audio/<storyAudioName>.mp3。
 */
class StoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { TestApplicationTheme { StoryScreen(onBack = { finish() }) } }
    }
}

private const val ASSET_JSON = "story/wordlist_stories.json"
private const val ASSET_AUDIO_DIR = "story/audio"
private const val PREFS = "story_prefs"
private val SPEEDS = floatArrayOf(0.8f, 0.9f, 1.0f, 1.1f)

/** 列表里的一行：章标题，或一个段落（flat = 该故事内跨章连续的段落序号）。 */
private sealed interface StoryRow {
    data class Header(val chapter: Int, val title: String) : StoryRow
    data class Para(val flat: Int, val chapter: Int, val indexInChapter: Int, val text: String, val zh: String) : StoryRow
}

private data class WordRange(val start: Int, val end: Int, val key: String, val target: Boolean)

private fun storyKey(s: Story) = "${s.book}|${s.state}"

/** mediaId = "<book>|<state>|<flat>"，用来把播放器当前项对应回页面上的段落。 */
private fun flatOf(item: MediaItem?, key: String): Int {
    val id = item?.mediaId ?: return -1
    return if (id.startsWith("$key|")) id.substringAfterLast('|').toIntOrNull() ?: -1 else -1
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { MMKV.mmkvWithID(PREFS) }
    val repository = remember { WordRepository.getInstance(context) }

    var stories by remember { mutableStateOf<List<Story>?>(null) }
    var audioFiles by remember { mutableStateOf<Set<String>>(emptySet()) }
    var dict by remember { mutableStateOf<Map<String, Word>>(emptyMap()) }
    var loadError by remember { mutableStateOf<String?>(null) }

    var storyIdx by remember { mutableIntStateOf(prefs.decodeInt("story_idx", 0)) }
    var showZh by remember { mutableStateOf(prefs.decodeBool("show_zh", false)) }
    // 档位改过：存的旧值（如 1.2）不在档位里时取最接近的一档
    var speed by remember {
        mutableFloatStateOf(prefs.decodeFloat("speed", 1.0f).let { s -> SPEEDS.minByOrNull { kotlin.math.abs(it - s) } ?: 1.0f })
    }

    var controller by remember { mutableStateOf<MediaController?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var playingItem by remember { mutableStateOf<MediaItem?>(null) }

    var popup by remember { mutableStateOf<Word?>(null) }
    var storyMenu by remember { mutableStateOf(false) }
    var chapterMenu by remember { mutableStateOf(false) }

    // ── 读素材（assets）和词典（查词用） ──
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            try {
                val json = context.assets.open(ASSET_JSON).use { it.readBytes().toString(Charsets.UTF_8) }
                val parsed = parseStories(json)
                val files = context.assets.list(ASSET_AUDIO_DIR)?.toSet() ?: emptySet()
                withContext(Dispatchers.Main) { audioFiles = files; stories = parsed }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { loadError = "没有找到故事素材（assets/$ASSET_JSON）：${e.message}" }
            }
        }
        dict = runCatching { repository.loadDictionary() }.getOrDefault(emptyMap())
    }

    // ── 连接播放服务 ──
    DisposableEffect(Unit) {
        val token = SessionToken(context, ComponentName(context, StoryPlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { playingItem = mediaItem }
        }
        future.addListener({
            runCatching { future.get() }.getOrNull()?.let { c ->
                c.addListener(listener)
                controller = c
                isPlaying = c.isPlaying
                playingItem = c.currentMediaItem
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            controller?.removeListener(listener)
            MediaController.releaseFuture(future)
            controller = null
        }
    }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    val list = stories
    val story = list?.getOrNull(storyIdx.coerceIn(0, (list.size - 1).coerceAtLeast(0)))
    val key = story?.let(::storyKey) ?: ""

    val rows: List<StoryRow> = remember(story) {
        val out = ArrayList<StoryRow>()
        var flat = 0
        story?.chapters?.forEachIndexed { ci, c ->
            out += StoryRow.Header(ci, c.title)
            c.paras.forEachIndexed { i, p -> out += StoryRow.Para(flat++, ci, i, p, c.zh.getOrElse(i) { "" }) }
        }
        out
    }
    // 有音频的段落才进播放列表：flat → 播放列表下标
    val playlistIndex: Map<Int, Int> = remember(rows, audioFiles) {
        var n = 0
        rows.filterIsInstance<StoryRow.Para>().filter { storyAudioName(it.text) in audioFiles }.associate { it.flat to n++ }
    }
    val rowOfFlat: Map<Int, Int> = remember(rows) {
        rows.withIndex().mapNotNull { (i, r) -> (r as? StoryRow.Para)?.let { it.flat to i } }.toMap()
    }

    val currentFlat = flatOf(playingItem, key)
    val listState = rememberLazyListState()

    // 进入 / 切换故事：回到上次的位置；正在播这个故事就跟到正在播的段落
    LaunchedEffect(story, controller) {
        if (story == null) return@LaunchedEffect
        val playing = flatOf(controller?.currentMediaItem, key)
        val target = if (playing >= 0) playing else prefs.decodeInt("pos_$key", 0)
        rowOfFlat[target]?.let { listState.scrollToItem((it - 1).coerceAtLeast(0)) }
    }
    // 播到下一段：记位置，并把它滚到屏幕里
    LaunchedEffect(currentFlat) {
        if (currentFlat < 0) return@LaunchedEffect
        prefs.encode("pos_$key", currentFlat)
        val row = rowOfFlat[currentFlat] ?: return@LaunchedEffect
        val visible = listState.layoutInfo.visibleItemsInfo
        val fullyVisible = visible.any {
            it.index == row && it.offset >= 0 && it.offset + it.size <= listState.layoutInfo.viewportEndOffset
        }
        if (!fullyVisible) listState.animateScrollToItem((row - 1).coerceAtLeast(0))
    }

    fun buildItems(s: Story): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        var flat = 0
        for (c in s.chapters) {
            c.paras.forEachIndexed { i, p ->
                val name = storyAudioName(p)
                if (name in audioFiles) {
                    val uri = Uri.parse("asset:///$ASSET_AUDIO_DIR/$name")
                    out += MediaItem.Builder()
                        .setMediaId("${storyKey(s)}|$flat")
                        .setUri(uri)
                        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(c.title)
                                .setArtist("${s.book}故事 · 第 ${i + 1}/${c.paras.size} 段")
                                .build()
                        )
                        .build()
                }
                flat++
            }
        }
        return out
    }

    fun playFrom(flat: Int) {
        val c = controller ?: return
        val s = story ?: return
        // 找这一段，或它后面第一段有音频的
        val start = playlistIndex.entries.filter { it.key >= flat }.minByOrNull { it.key }?.value ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)   // 没有也能播，只是看不到通知栏控制
        val loaded = c.mediaItemCount > 0 && flatOf(c.getMediaItemAt(0), key) >= 0
        if (loaded) c.seekTo(start, 0L) else c.setMediaItems(buildItems(s), start, 0L)
        c.setPlaybackSpeed(speed)
        c.prepare()
        c.play()
    }

    fun togglePlay() {
        val c = controller ?: return
        when {
            c.isPlaying -> c.pause()
            currentFlat >= 0 && c.playbackState != Player.STATE_ENDED -> c.play()   // 接着暂停的地方
            else -> playFrom(prefs.decodeInt("pos_$key", 0))
        }
    }

    fun lookup(range: WordRange): Word? {
        if (range.target) dict[range.key]?.let { return it }
        return lemmaCandidates(range.key).firstNotNullOfOrNull { dict[it] }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Box {
                        Text(
                            text = (story?.let { "${it.book} · 故事" } ?: "故事") + if ((list?.size ?: 0) > 1) " ▾" else "",
                            modifier = Modifier.clickable(enabled = (list?.size ?: 0) > 1) { storyMenu = true },
                        )
                        DropdownMenu(expanded = storyMenu, onDismissRequest = { storyMenu = false }) {
                            list?.forEachIndexed { i, s ->
                                DropdownMenuItem(
                                    text = { Text("${s.book} · ${s.chapters.size} 章") },
                                    onClick = { storyMenu = false; storyIdx = i; prefs.encode("story_idx", i) },
                                )
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
                actions = {
                    Box {
                        TextButton(onClick = { chapterMenu = true }, enabled = story != null) { Text("目录", fontSize = 13.sp) }
                        DropdownMenu(expanded = chapterMenu, onDismissRequest = { chapterMenu = false }) {
                            rows.forEachIndexed { i, r ->
                                if (r is StoryRow.Header) DropdownMenuItem(
                                    text = { Text(r.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    onClick = { chapterMenu = false; scope.launch { listState.scrollToItem(i) } },
                                )
                            }
                        }
                    }
                    TextButton(onClick = { showZh = !showZh; prefs.encode("show_zh", showZh) }) {
                        Text(if (showZh) "隐藏译文" else "译文", fontSize = 13.sp)
                    }
                },
            )
        },
        bottomBar = {
            if (story != null) PlayerBar(
                title = (rows.getOrNull(rowOfFlat[currentFlat] ?: -1) as? StoryRow.Para)?.let { p ->
                    val c = story.chapters[p.chapter]
                    "${c.title} · ${p.indexInChapter + 1}/${c.paras.size}"
                } ?: if (playlistIndex.isEmpty()) "这篇故事没有打包音频" else "点 ▶ 从上次的位置开始朗读",
                isPlaying = isPlaying,
                speed = speed,
                enabled = controller != null && playlistIndex.isNotEmpty(),
                onPrev = { if (currentFlat >= 0) controller?.seekToPreviousMediaItem() },
                onToggle = { togglePlay() },
                onNext = { if (currentFlat >= 0) controller?.seekToNextMediaItem() },
                onSpeed = {
                    speed = SPEEDS[(SPEEDS.indexOfFirst { it == speed } + 1).mod(SPEEDS.size)]
                    prefs.encode("speed", speed)
                    controller?.setPlaybackSpeed(speed)
                },
            )
        },
    ) { padding ->
        when {
            loadError != null -> Box(Modifier.padding(padding).fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(loadError!!, color = MaterialTheme.colorScheme.error)
            }
            story == null -> Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) { Text("加载中…") }
            else -> LazyColumn(
                state = listState,
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                itemsIndexed(rows, key = { _, r -> if (r is StoryRow.Para) "p${r.flat}" else "h${(r as StoryRow.Header).chapter}" }) { _, r ->
                    when (r) {
                        is StoryRow.Header -> Text(
                            r.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
                        )
                        is StoryRow.Para -> ParaItem(
                            row = r,
                            hasAudio = r.flat in playlistIndex,
                            playing = r.flat == currentFlat,
                            showZh = showZh,
                            dict = dict,
                            onPlay = { if (r.flat == currentFlat) togglePlay() else playFrom(r.flat) },
                            onWord = { range -> lookup(range)?.let { popup = it } },
                        )
                    }
                }
            }
        }
    }

    popup?.let { w ->
        AlertDialog(
            onDismissRequest = { popup = null },
            confirmButton = { TextButton(onClick = { popup = null }) { Text("关闭") } },
            title = {
                Column {
                    Text(w.word, fontWeight = FontWeight.Bold)
                    if (w.accent.isNotBlank()) Text(w.accent, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            text = { Text(w.meanCn, fontSize = 17.sp, lineHeight = 26.sp) },
        )
    }
}

@Composable
private fun ParaItem(
    row: StoryRow.Para,
    hasAudio: Boolean,
    playing: Boolean,
    showZh: Boolean,
    dict: Map<String, Word>,
    onPlay: () -> Unit,
    onWord: (WordRange) -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    // 目标词加粗着色；能在词库里查到的词（含目标词）记下范围，点击时弹释义
    val (text, ranges) = remember(row.text, dict.isEmpty(), accent) {
        val rs = ArrayList<WordRange>()
        val s: AnnotatedString = buildAnnotatedString {
            for (t in storyTokens(row.text)) {
                val start = length
                append(t.text)
                val k = t.key ?: continue
                if (t.target) addStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold), start, length)
                if (t.target || lemmaCandidates(k).any { it in dict }) rs += WordRange(start, length, k, t.target)
            }
        }
        s to rs
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (playing) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface)
            .padding(horizontal = 6.dp, vertical = 8.dp),
    ) {
        Box(
            modifier = Modifier
                .padding(top = 3.dp, end = 8.dp)
                .size(26.dp)
                .clip(CircleShape)
                .clickable(enabled = hasAudio, onClick = onPlay),
            contentAlignment = Alignment.Center,
        ) {
            if (hasAudio) Text(
                if (playing) "❚❚" else "▶",
                fontSize = if (playing) 9.sp else 12.sp,
                color = if (playing) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = text,
                fontSize = 19.sp,
                lineHeight = 31.sp,
                onTextLayout = { layout = it },
                modifier = Modifier.pointerInput(ranges) {
                    detectTapGestures { pos ->
                        val l = layout ?: return@detectTapGestures
                        val off = l.getOffsetForPosition(pos)
                        val hit = ranges.firstOrNull { off >= it.start && off < it.end } ?: return@detectTapGestures
                        // getOffsetForPosition 会吸附到最近的字符，点在行尾空白处不算点中
                        if (l.getBoundingBox(off).inflate(12f).contains(pos)) onWord(hit)
                    }
                },
            )
            if (showZh && row.zh.isNotBlank()) Text(
                row.zh,
                fontSize = 14.sp,
                lineHeight = 22.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun PlayerBar(
    title: String,
    isPlaying: Boolean,
    speed: Float,
    enabled: Boolean,
    onPrev: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit,
    onSpeed: () -> Unit,
) {
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            HorizontalDivider()
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onPrev, enabled = enabled) { Text("上一段") }
                TextButton(onClick = onToggle, enabled = enabled) {
                    Text(if (isPlaying) "暂停" else "播放", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = onNext, enabled = enabled) { Text("下一段") }
                TextButton(onClick = onSpeed, enabled = enabled) { Text("${speed}x") }
            }
        }
    }
}
