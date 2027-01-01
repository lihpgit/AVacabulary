package com.example.testapplication.vocab

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import android.view.WindowManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class WordListActivity : ComponentActivity() {
    /** 每次 onStop 加一：列表页据此暂停连续朗读（进闪卡 / 退后台 / 灭屏） */
    val stopTick = mutableIntStateOf(0)

    override fun onStop() {
        super.onStop()
        stopTick.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            com.example.testapplication.ui.theme.TestApplicationTheme {
                WordListScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WordListScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { WordRepository.getInstance(context) }

    // 列表 ♪：与闪卡相同——优先 zpk 单词 MP3（meta.word_audio / uk_*.mp3），缺省时用系统 TTS
    val listPlayer = remember { MediaPlayer() }
    val listPreviewCache = remember { File(context.cacheDir, "word_list_preview.mp3") }
    val listAudioAttrs = remember {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
    DisposableEffect(Unit) {
        onDispose {
            try { listPlayer.release() } catch (_: Exception) {}
        }
    }

    val ttsRef = remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(context) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                engine?.setLanguage(Locale.US)
            }
        }
        ttsRef.value = engine
        onDispose { engine?.shutdown() }
    }

    fun playWordPreview(word: Word) {
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                repository.readZpk(word.topicId)?.let { wordAudioBytesFromZpk(it) }
            }
            val prepared = if (bytes != null && bytes.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    try {
                        listPlayer.reset()
                        listPlayer.setAudioAttributes(listAudioAttrs)
                        listPreviewCache.writeBytes(bytes)
                        listPlayer.setDataSource(listPreviewCache.absolutePath)
                        listPlayer.prepare()
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
            } else {
                false
            }

            if (prepared) {
                withContext(Dispatchers.Main) {
                    try {
                        listPlayer.start()
                    } catch (_: Exception) {
                        ttsRef.value?.speak(word.word, TextToSpeech.QUEUE_FLUSH, null, null)
                    }
                }
            } else {
                ttsRef.value?.speak(word.word, TextToSpeech.QUEUE_FLUSH, null, null)
            }
        }
    }

    /** 连续朗读用：读一遍 [word]，读完（或失败改用 TTS 读完）才返回；协程被取消时停止出声。 */
    suspend fun playWordAwait(word: Word) {
        val bytes = withContext(Dispatchers.IO) {
            repository.readZpk(word.topicId)?.let { wordAudioBytesFromZpk(it) }
        }
        val prepared = bytes != null && bytes.isNotEmpty() && withContext(Dispatchers.IO) {
            try {
                listPlayer.reset()
                listPlayer.setAudioAttributes(listAudioAttrs)
                listPreviewCache.writeBytes(bytes)
                listPlayer.setDataSource(listPreviewCache.absolutePath)
                listPlayer.prepare()
                true
            } catch (_: Exception) {
                false
            }
        }
        if (prepared) {
            val ok = suspendCancellableCoroutine<Boolean> { cont ->
                listPlayer.setOnCompletionListener { if (cont.isActive) cont.resume(true) }
                listPlayer.setOnErrorListener { _, _, _ -> if (cont.isActive) cont.resume(false); true }
                cont.invokeOnCancellation {
                    try { if (listPlayer.isPlaying) listPlayer.pause() } catch (_: Exception) {}
                }
                try { listPlayer.start() } catch (_: Exception) { if (cont.isActive) cont.resume(false) }
            }
            if (ok) return
        }
        val tts = ttsRef.value ?: return
        tts.speak(word.word, TextToSpeech.QUEUE_FLUSH, null, "seq")
        delay(150)
        var waited = 0
        while (tts.isSpeaking && waited < 6000) { delay(100); waited += 100 }
    }

    val loadState       by repository.loadState.collectAsState()
    val syncState       by repository.syncState.collectAsState()
    val overrides       by repository.overrides.collectAsState()
    val notRecognized   by repository.notRecognized.collectAsState()
    val readUnmastered  by repository.readTopicIdsUnmastered.collectAsState()
    val readMastered    by repository.readTopicIdsMastered.collectAsState()
    val crossBookCounts    by repository.crossBookCounts.collectAsState()
    val bookTopicIds       by repository.bookTopicIds.collectAsState()
    val globalFilteredCounts by repository.globalFilteredCounts.collectAsState()

    val prefs = remember { MMKV.mmkvWithID("word_list_prefs") }
    var selectedBook   by remember {
        val savedId = prefs.decodeInt("selected_book_id", WordBook.ZHONGKAO.id)
        val book = WordBook.entries.firstOrNull { it.id == savedId } ?: WordBook.ZHONGKAO
        mutableStateOf(book)
    }
    LaunchedEffect(selectedBook) { prefs.encode("selected_book_id", selectedBook.id) }
    // 3 种过滤视图（互斥）：未斩 / 已斩 / 不认识。旧 filter_type 自动归一化
    var filterType by remember {
        mutableStateOf(WordRepository.normalizeFilter(
            prefs.decodeString("filter_type", WordRepository.FILTER_UNMASTERED)
                ?: WordRepository.FILTER_UNMASTERED))
    }
    LaunchedEffect(filterType) { prefs.encode("filter_type", filterType) }
    var showFilterDialog by remember { mutableStateOf(false) }
    var searchQuery    by remember { mutableStateOf("") }
    var showBookPickDialog by remember { mutableStateOf(false) }
    var editMode           by remember { mutableStateOf(false) }
    var filterEnabled      by remember { mutableStateOf(prefs.decodeBool("cross_book_filter", false)) }
    LaunchedEffect(filterEnabled) { prefs.encode("cross_book_filter", filterEnabled) }
    // 切换过滤视图或词书时退出编辑模式
    LaunchedEffect(filterType, selectedBook) { editMode = false }

    // 过滤开启时计算全词书去重总数（overrides 变化时也刷新）
    LaunchedEffect(filterEnabled, overrides) {
        if (filterEnabled) repository.refreshGlobalFilteredCounts()
    }

    // 加载词书（切换词书时重新加载）
    LaunchedEffect(selectedBook) {
        repository.loadWords(selectedBook)
    }

    // 当前词书需要排除的 topicId 集合：所有排在当前词书之前（更高优先级）的词书的并集
    // 优先级见 WordBook 枚举顺序：中考 > 高考 > 四级 > 六级 > 雅思
    val excludedTopicIds = remember(selectedBook, bookTopicIds, filterEnabled) {
        if (!filterEnabled) emptySet()
        else WordBook.entries
            .takeWhile { it != selectedBook }
            .flatMap { bookTopicIds[it] ?: emptySet() }
            .toSet()
    }

    val allWords = (loadState as? LoadState.Success)?.words ?: emptyList()
    // 跨词书过滤后的基础列表（去重）
    val visibleWords = remember(allWords, excludedTopicIds) {
        allWords.filter { it.topicId !in excludedTopicIds }
    }
    // 3 个互斥视图列表 + 数量：未斩 / 已斩 / 不认识
    val unmastered = remember(visibleWords, overrides, notRecognized) {
        visibleWords.filter { repository.matchesFilter(it, WordRepository.FILTER_UNMASTERED, overrides, notRecognized) }
    }
    val mastered = remember(visibleWords, overrides, notRecognized) {
        visibleWords.filter { repository.matchesFilter(it, WordRepository.FILTER_MASTERED, overrides, notRecognized) }
    }
    val unknown = remember(visibleWords, overrides, notRecognized) {
        visibleWords.filter { repository.matchesFilter(it, WordRepository.FILTER_UNKNOWN, overrides, notRecognized) }
    }
    val baseList = when (WordRepository.normalizeFilter(filterType)) {
        WordRepository.FILTER_MASTERED -> mastered
        WordRepository.FILTER_UNKNOWN  -> unknown
        else                           -> unmastered
    }
    // 当前视图是否“未斩系”（决定跨词书颜色 + 已读分桶）：未斩 + 不认识 都算
    val isUnmasteredView = WordRepository.normalizeFilter(filterType) != WordRepository.FILTER_MASTERED
    val displayList = remember(baseList, searchQuery) {
        if (searchQuery.isBlank()) baseList
        else baseList.filter {
            it.word.contains(searchQuery, ignoreCase = true) || it.meanCn.contains(searchQuery)
        }
    }

    // ── 多列：按屏宽算列数（每格至少约 140dp，右侧 28dp 留给字母索引），手机一般 2 列 ──
    val columns = ((LocalConfiguration.current.screenWidthDp - 28) / 140).coerceIn(1, 4)
    val listState = rememberLazyListState()
    LaunchedEffect(allWords) { listState.scrollToItem(0) }   // 换词书 / 重载：回到顶部
    // 展开了释义的词（提到这里，滚出屏幕再回来仍保留）
    val revealed = remember { mutableStateMapOf<Int, Boolean>() }

    // ── 连续朗读：读一遍、停一下、接下一个；规则与桌面版网页一致 ──
    // 朗读中点词 = 暂停并展开释义；暂停时再点这个词（收起释义）= 从它接着读；点别的词只是把起点挪过去
    var seqOn by remember { mutableStateOf(false) }
    var seqCurId by remember { mutableStateOf<Int?>(null) }   // 读到 / 停在哪个词（topicId），null = 没有位置
    val seqJob = remember { mutableStateOf<Job?>(null) }
    val latestList = rememberUpdatedState(displayList)
    val seqKey = "${selectedBook.id}_${WordRepository.normalizeFilter(filterType)}"

    fun seqMark(id: Int) {                       // 记下位置：topicId + 它在列表里的下标（词被斩掉后用下标兜底）
        seqCurId = id
        prefs.encode("seq_id_$seqKey", id)
        prefs.encode("seq_idx_$seqKey", latestList.value.indexOfFirst { it.topicId == id })
    }
    fun seqPause() {
        seqJob.value?.cancel()
        seqJob.value = null
        seqOn = false
        try { if (listPlayer.isPlaying) listPlayer.pause() } catch (_: Exception) {}
        ttsRef.value?.stop()
    }
    fun seqStart(fromId: Int) {
        seqJob.value?.cancel()
        seqOn = true
        seqJob.value = scope.launch {
            var id = fromId
            var idx = latestList.value.indexOfFirst { it.topicId == id }
            while (true) {
                val list = latestList.value
                val i = list.indexOfFirst { it.topicId == id }.let { if (it >= 0) it else idx }
                val w = list.getOrNull(i) ?: break
                idx = i
                seqMark(w.topicId)
                playWordAwait(w)
                delay(SEQ_GAP_MS)
                // 读的过程中这个词可能被斩掉移出列表：那它原来的位置上就是下一个词
                val after = latestList.value
                val j = after.indexOfFirst { it.topicId == w.topicId }
                val next = if (j >= 0) after.getOrNull(j + 1) else after.getOrNull(i)
                if (next == null) {              // 读到末尾：位置清掉，下次从屏幕里第一个词读起
                    seqCurId = null
                    prefs.encode("seq_id_$seqKey", -1)
                    break
                }
                id = next.topicId
                if (j >= 0) idx = j + 1
            }
            seqOn = false
            seqJob.value = null
        }
    }
    // 换词书 / 列表 / 重载：停止朗读，恢复这个列表上次读到的位置（显示为「继续」）
    LaunchedEffect(selectedBook, filterType, allWords) {
        seqPause()
        revealed.clear()
        val saved = prefs.decodeInt("seq_id_$seqKey", -1)
        seqCurId = when {
            saved < 0 || baseList.isEmpty() -> null
            baseList.any { it.topicId == saved } -> saved
            else -> baseList.getOrNull(prefs.decodeInt("seq_idx_$seqKey", -1))?.topicId
        }
    }
    // 离开页面（进闪卡 / 退后台 / 灭屏）时暂停
    val stopTick = (context as? WordListActivity)?.stopTick?.intValue ?: 0
    LaunchedEffect(stopTick) { if (stopTick > 0) seqPause() }
    // 朗读期间保持屏幕常亮
    DisposableEffect(seqOn) {
        val window = (context as? android.app.Activity)?.window
        if (seqOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    // 正在读的词所在的行始终滚到列表正中
    LaunchedEffect(seqCurId, seqOn, columns) {
        val id = seqCurId
        if (!seqOn || id == null) return@LaunchedEffect
        val i = latestList.value.indexOfFirst { it.topicId == id }
        if (i < 0) return@LaunchedEffect
        val row = i / columns
        val info = listState.layoutInfo
        val rowH = info.visibleItemsInfo.firstOrNull { it.index == row }?.size
            ?: info.visibleItemsInfo.firstOrNull()?.size ?: 0
        val viewport = info.viewportEndOffset - info.viewportStartOffset
        listState.animateScrollToItem(row, -((viewport - rowH) / 2).coerceAtLeast(0))
    }

    // ── 词书选择对话框 ──────────────────────────────────────────
    if (showBookPickDialog) {
        AlertDialog(
            onDismissRequest = { showBookPickDialog = false },
            title = { Text("选择词书") },
            text = {
                Column {
                    WordBook.entries.forEach { book ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (selectedBook != book) {
                                        selectedBook = book
                                        filterType   = WordRepository.FILTER_UNMASTERED
                                        searchQuery  = ""
                                    }
                                    showBookPickDialog = false
                                }
                                .padding(vertical = 10.dp)
                        ) {
                            RadioButton(
                                selected = selectedBook == book,
                                onClick = {
                                    if (selectedBook != book) {
                                        selectedBook = book
                                        filterType   = WordRepository.FILTER_UNMASTERED
                                        searchQuery  = ""
                                    }
                                    showBookPickDialog = false
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(book.displayName)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showBookPickDialog = false }) { Text("取消") }
            }
        )
    }

    // ── 过滤视图选择对话框（4 选项）──────────────────────────────
    if (showFilterDialog) {
        val options = listOf(
            WordRepository.FILTER_UNMASTERED to "未斩（${unmastered.size}）",
            WordRepository.FILTER_MASTERED   to "已斩（${mastered.size}）",
            WordRepository.FILTER_UNKNOWN    to "不认识（${unknown.size}）",
        )
        AlertDialog(
            onDismissRequest = { showFilterDialog = false },
            title = { Text("选择列表") },
            text = {
                Column {
                    options.forEach { (value, label) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (filterType != value) { filterType = value; searchQuery = "" }
                                    showFilterDialog = false
                                }
                                .padding(vertical = 10.dp)
                        ) {
                            RadioButton(
                                selected = filterType == value,
                                onClick = {
                                    if (filterType != value) { filterType = value; searchQuery = "" }
                                    showFilterDialog = false
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(label)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showFilterDialog = false }) { Text("取消") }
            }
        )
    }

    // 从设置页重载词库后自动刷新
    LaunchedEffect(syncState) {
        when (syncState) {
            is SyncState.Success -> {
                repository.loadWords(selectedBook, forceReload = true)
                repository.resetSyncState()
            }
            else -> {}
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("背单词") },
                navigationIcon = {
                    IconButton(onClick = { (context as? WordListActivity)?.finish() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    // 故事阅读入口（配套故事 + 段落朗读）
                    TextButton(onClick = {
                        context.startActivity(Intent(context, StoryActivity::class.java))
                    }) {
                        Text("故事", fontSize = 13.sp)
                    }
                    // 语境猜词入口
                    TextButton(onClick = {
                        context.startActivity(
                            Intent(context, ContextGuessActivity::class.java).apply {
                                putExtra(ContextGuessActivity.EXTRA_FILTER, filterType)
                                putExtra(ContextGuessActivity.EXTRA_START_INDEX, 0)
                                putExtra(ContextGuessActivity.EXTRA_BOOK_ID, selectedBook.id)
                                putExtra(ContextGuessActivity.EXTRA_CROSS_BOOK_FILTER, filterEnabled)
                            }
                        )
                    }) {
                        Text("猜词", fontSize = 13.sp)
                    }
                    IconButton(onClick = {
                        context.startActivity(Intent(context, SettingsActivity::class.java))
                    }) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {

            // ── 词书选择 + 过滤开关 ─────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = true,
                    onClick  = { showBookPickDialog = true },
                    label    = { Text(selectedBook.displayName) }
                )
                Spacer(Modifier.weight(1f))
                FilterChip(
                    selected = filterEnabled,
                    onClick  = { filterEnabled = !filterEnabled },
                    label = {
                        if (filterEnabled && globalFilteredCounts != null) {
                            val (u, m) = globalFilteredCounts!!
                            Text("已过滤 $u/$m")
                        } else {
                            Text(if (filterEnabled) "已过滤" else "过滤")
                        }
                    }
                )
            }

            // ── 搜索框 ──────────────────────────────────────────
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("搜索单词或释义…") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp)
            )

            // ── 列表选择（4 选项）+ 编辑按钮 ────────────────────
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val filterLabel = when (WordRepository.normalizeFilter(filterType)) {
                    WordRepository.FILTER_MASTERED -> "已斩（${mastered.size}）"
                    WordRepository.FILTER_UNKNOWN  -> "不认识（${unknown.size}）"
                    else                           -> "未斩（${unmastered.size}）"
                }
                FilterChip(
                    selected = true,
                    onClick  = { showFilterDialog = true },
                    label    = { Text(filterLabel) },
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    if (seqOn) seqPause()
                    else {
                        val from = seqCurId?.takeIf { id -> displayList.any { it.topicId == id } }
                            ?: displayList.getOrNull(listState.firstVisibleItemIndex * columns)?.topicId
                        if (from != null) seqStart(from)
                    }
                }) {
                    Text(if (seqOn) "❚❚ 暂停" else if (seqCurId != null) "▶ 继续" else "▶ 朗读")
                }
                TextButton(onClick = { editMode = !editMode }) {
                    Text(if (editMode) "完成" else "编辑")
                }
            }

            // ── 内容区 ──────────────────────────────────────────
            when (val state = loadState) {
                is LoadState.Idle, is LoadState.Loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(12.dp))
                            Text("正在读取 ${selectedBook.displayName} 词书…")
                        }
                    }
                }
                is LoadState.Error -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Text("加载失败", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(8.dp))
                            Text(state.message, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { scope.launch { repository.loadWords(selectedBook) } }) {
                                Text("重试")
                            }
                        }
                    }
                }
                is LoadState.Success -> {
                    // 当前视图对应的已读集合（按未斩/已斩分桶；不认识沿用对应桶）
                    val readTopicIds = if (isUnmasteredView) readUnmastered else readMastered
                    if (displayList.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(if (searchQuery.isBlank()) "暂无单词" else "未找到匹配单词")
                        }
                    } else {
                        val rows = remember(displayList, columns) { displayList.chunked(columns) }
                        // 有已读单词时，滚动到第一个未读单词
                        LaunchedEffect(displayList, readTopicIds) {
                            if (readTopicIds.isNotEmpty()) {
                                val firstUnreadIndex = displayList.indexOfFirst { it.topicId !in readTopicIds }
                                if (firstUnreadIndex > 0) {
                                    listState.scrollToItem(firstUnreadIndex / columns)
                                }
                            }
                        }
                        Box(Modifier.fillMaxSize()) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(end = 28.dp),
                                state = listState,
                            ) {
                                itemsIndexed(rows) { rowIdx, rowWords ->
                                    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                                        rowWords.forEachIndexed { col, word ->
                                            val idx = rowIdx * columns + col
                                            val isRead = readTopicIds.contains(word.topicId)
                                            val crossBookCount = if (isUnmasteredView)
                                                crossBookCounts[word.topicId] ?: 1 else 1
                                            WordGridCell(
                                                word = word, index = idx + 1, isRead = isRead,
                                                crossBookCount = crossBookCount,
                                                editMode = editMode,
                                                isUnmastered = isUnmasteredView,
                                                translationVisible = revealed[word.topicId] == true,
                                                reading = seqCurId == word.topicId,
                                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                                onToggleMastered = {
                                                    val currentEffective = repository.effectiveMastered(
                                                        word.topicId, word.masteredInDb, overrides)
                                                    scope.launch {
                                                        repository.toggleMastered(word.topicId, currentEffective)
                                                    }
                                                    if (!seqOn) playWordPreview(word)   // 连读进行中不插播
                                                },
                                                onClick = {
                                                    val id = word.topicId
                                                    when {
                                                        seqOn -> {                       // 朗读中：暂停并查看
                                                            seqPause(); revealed[id] = true; seqMark(id)
                                                        }
                                                        seqCurId == id && revealed[id] == true -> {   // 停在这个词上再点：收起并续读
                                                            revealed.remove(id); seqStart(id)
                                                        }
                                                        else -> {
                                                            revealed[id] = true
                                                            if (seqCurId != null) seqMark(id)   // 有朗读位置时把起点挪过来
                                                            playWordPreview(word)
                                                        }
                                                    }
                                                },
                                                onLongClick = {
                                                    val indexInBase = baseList.indexOf(word)
                                                    context.startActivity(
                                                        Intent(context, FlashCardActivity::class.java).apply {
                                                            putExtra(FlashCardActivity.EXTRA_FILTER, filterType)
                                                            putExtra(FlashCardActivity.EXTRA_START_INDEX,
                                                                indexInBase.coerceAtLeast(0))
                                                            putExtra(FlashCardActivity.EXTRA_BOOK_ID, selectedBook.id)
                                                            putExtra(FlashCardActivity.EXTRA_CROSS_BOOK_FILTER, filterEnabled)
                                                        }
                                                    )
                                                },
                                            )
                                        }
                                        repeat(columns - rowWords.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                    HorizontalDivider()
                                }
                            }
                            FloatingAlphabetSidebar(
                                displayList = displayList,
                                listState = listState,
                                scope = scope,
                                columns = columns,
                                modifier = Modifier.align(Alignment.CenterEnd),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 连续朗读时两个词之间的停顿（与网页 NEXT_GAP_MS 一致） */
private const val SEQ_GAP_MS = 300L

/** 右侧索引条：固定 A–Z + #；首字母按不区分大小写，非字母归入 # */
private val ALPHABET_INDEX_LETTERS: List<Char> = ('A'..'Z').toList() + '#'

private fun bucketForWord(word: String): Char {
    val first = word.trimStart().firstOrNull() ?: return '#'
    val u = first.uppercaseChar()
    return if (u in 'A'..'Z') u else '#'
}

private fun buildLetterToFirstIndex(words: List<Word>): Map<Char, Int> {
    val map = LinkedHashMap<Char, Int>()
    words.forEachIndexed { idx, w ->
        val b = bucketForWord(w.word)
        if (!map.containsKey(b)) map[b] = idx
    }
    return map
}

/** 悬浮半透明字母索引：拖拽连续跳转；高亮与列表首可见词首字母联动 */
@Composable
private fun FloatingAlphabetSidebar(
    displayList: List<Word>,
    listState: LazyListState,
    scope: kotlinx.coroutines.CoroutineScope,
    modifier: Modifier = Modifier,
    /** 列表一行放几个词：LazyColumn 的 item 是「行」，单词下标 = 行号 × columns */
    columns: Int = 1,
) {
    val letterToFirstIndex = remember(displayList) { buildLetterToFirstIndex(displayList) }
    val highlightedLetter by remember(displayList, listState, columns) {
        derivedStateOf {
            val idx = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.index
                ?: return@derivedStateOf null
            displayList.getOrNull(idx * columns)?.word?.let { bucketForWord(it) }
        }
    }

    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(28.dp)
            .padding(vertical = 2.dp),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .width(24.dp)
                .background(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.52f),
                    shape = RoundedCornerShape(12.dp),
                )
                .pointerInput(letterToFirstIndex, listState, scope, displayList, columns) {
                    fun scrollAt(py: Float) {
                        val h = size.height.toFloat()
                        if (h <= 0f) return
                        val seg = ALPHABET_INDEX_LETTERS.size
                        val letterIdx =
                            (py / h * seg).toInt().coerceIn(0, seg - 1)
                        val ch = ALPHABET_INDEX_LETTERS[letterIdx]
                        val wi = letterToFirstIndex[ch] ?: return
                        scope.launch { listState.scrollToItem(wi / columns) }
                    }
                    detectTapGestures(onTap = { off -> scrollAt(off.y) })
                }
                .pointerInput(letterToFirstIndex, listState, scope, displayList, columns) {
                    fun scrollAt(py: Float) {
                        val h = size.height.toFloat()
                        if (h <= 0f) return
                        val seg = ALPHABET_INDEX_LETTERS.size
                        val letterIdx =
                            (py / h * seg).toInt().coerceIn(0, seg - 1)
                        val ch = ALPHABET_INDEX_LETTERS[letterIdx]
                        val wi = letterToFirstIndex[ch] ?: return
                        scope.launch { listState.scrollToItem(wi / columns) }
                    }
                    detectVerticalDragGestures { change, _ ->
                        scrollAt(change.position.y)
                        change.consume()
                    }
                },
        ) {
            ALPHABET_INDEX_LETTERS.forEach { ch ->
                val hasWords = letterToFirstIndex.containsKey(ch)
                val hi = hasWords && highlightedLetter != null && ch == highlightedLetter
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = ch.toString(),
                        fontSize = when {
                            hi -> 12.sp
                            !hasWords -> 9.sp
                            else -> 10.sp
                        },
                        fontWeight = if (hi) FontWeight.Bold else FontWeight.Normal,
                        color = when {
                            !hasWords ->
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.20f)
                            hi -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** 列表左侧单词：基准字号约 [maxFontSp]，过长时在 [minFontSp..maxFontSp] 内缩小，单行完整显示、不省略。 */
@Composable
private fun WordCellScaledText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    maxFontSp: Int = 21,
    minFontSp: Int = 8,
) {
    BoxWithConstraints(modifier = modifier) {
        val maxW = constraints.maxWidth
        if (maxW <= 0 || maxW == Constraints.Infinity) {
            Text(
                text = text,
                fontSize = maxFontSp.sp,
                fontWeight = FontWeight.SemiBold,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Visible,
                softWrap = false,
            )
            return@BoxWithConstraints
        }

        val measurer = rememberTextMeasurer()
        val annotated = AnnotatedString(text)

        var low = minFontSp
        var high = maxFontSp
        var best = minFontSp
        while (low <= high) {
            val mid = (low + high) / 2
            val layoutResult = measurer.measure(
                text = annotated,
                style = TextStyle(
                    fontSize = mid.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                constraints = Constraints(maxWidth = maxW),
                maxLines = 1,
            )
            if (layoutResult.size.width <= maxW) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }

        Text(
            text = text,
            fontSize = best.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Visible,
            softWrap = false,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** 列表里的一格：上面单词，点开后释义在下面。单击 = 看释义 + 朗读（连读时是暂停 / 续读），长按 = 进闪卡。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WordGridCell(
    word: Word, index: Int, isRead: Boolean,
    crossBookCount: Int = 1,
    /** 编辑模式：右侧显示「斩」按钮 */
    editMode: Boolean = false,
    /** true = 当前条目在未斩列表；false = 已斩列表 */
    isUnmastered: Boolean = true,
    translationVisible: Boolean,
    /** 连续朗读读到 / 停在这个词：整格高亮 */
    reading: Boolean,
    modifier: Modifier = Modifier,
    /** 点击斩按钮：切换掌握状态 */
    onToggleMastered: () -> Unit = {},
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val wordColor = when (crossBookCount) {
        5    -> Color(0xFFFF5252) // 5 本词书都出现 → 亮红
        4    -> Color(0xFFE040FB) // 出现 4 次 → 亮紫
        3    -> Color(0xFFFFD740) // 出现 3 次 → 琥珀黄
        2    -> Color(0xFF69F0AE) // 出现 2 次 → 薄荷绿
        else -> Color.Unspecified // 仅当前词书 → 默认白色
    }
    Box(
        modifier = modifier
            .heightIn(min = 64.dp)
            .background(if (reading) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().align(Alignment.CenterStart)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isRead) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(
                                color = Color(0xFF69F0AE),
                                shape = RoundedCornerShape(2.dp)
                            )
                    )
                    Spacer(Modifier.width(6.dp))
                }
                WordCellScaledText(
                    text = word.word,
                    color = wordColor,
                    // 固定高度：行用了 height(IntrinsicSize.Min)，而 WordCellScaledText 是 BoxWithConstraints
                    // （SubcomposeLayout），不支持固有尺寸查询；给定高度后查询在这里直接返回，不再下探。
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 2.dp)
                        .height(with(LocalDensity.current) { 30.sp.toDp() })
                        .wrapContentHeight()
                )
                if (editMode) {
                    Box(
                        modifier = Modifier
                            .clickable(onClick = onToggleMastered)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "斩",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = (if (isUnmastered)
                                MaterialTheme.colorScheme.error
                            else
                                MaterialTheme.colorScheme.onSurfaceVariant).copy(alpha = 0.50f),
                            textDecoration = if (isUnmastered) null else TextDecoration.LineThrough,
                        )
                    }
                }
            }
            if (translationVisible) {
                Text(
                    text = word.meanCn,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = "$index",
            fontSize = 9.sp,
            lineHeight = 10.sp,
            fontWeight = FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.70f),
            modifier = Modifier.align(Alignment.BottomEnd)
        )
    }
}
