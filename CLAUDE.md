# TestApplication — 百词斩单词本（项目概述）

从百词斩 App 的本地数据库读取单词数据的单词学习 App。
- **Android 版**（`app/`）：单词列表、闪卡、语境猜词三种模式。
- **Mac 桌面版**（`desktop/`，Compose Multiplatform）：语境猜词 + 贴底悬浮条，见文末「Mac 桌面版」。
- **共享模块**（`core/`）：`Word`、`WordBook`、`ZpakParser`、`ZpkMeta` 等纯 JVM 代码，两端共用。

---

## 技术栈

- **语言**：Kotlin
- **UI**：Jetpack Compose（Material 3）
- **持久化**：MMKV（替代 SharedPreferences）、SQLite（只读，来自百词斩）
- **异步**：Kotlin Coroutines + StateFlow
- **包名**：`com.example.testapplication`

---

## 项目结构

```
app/src/main/
├── java/com/example/testapplication/
│   ├── App.kt                        # Application 类，初始化 MMKV
│   ├── MainActivity.kt               # 启动后直接跳转 WordListActivity 并 finish
│   └── vocab/
│       ├── Word.kt                   # 数据类
│       ├── WordBook.kt               # 词书枚举（5本）
│       ├── WordRepository.kt         # 单例，所有数据操作
│       ├── WordListActivity.kt       # 单词列表页（Compose）
│       ├── ContextGuessActivity.kt   # 语境猜词页（先看单词+例句猜意思，翻面看释义）
│       ├── FlashCardActivity.kt      # 闪卡学习页（Compose）
│       ├── SettingsActivity.kt       # 设置页（同步/重载/刷新/使用说明）
│       ├── SyncActivity.kt           # 同步进度（导入/导出）
│       ├── ZpakParser.kt             # ZPAK0300 格式解析
│       ├── ZpkMeta.kt                # zpk 内 meta.json 解析 + 音频路径选取
│       ├── WordPlaybackService.kt    # 后台播放服务（闪卡例句音频）
│       ├── StoryActivity.kt          # 故事阅读页（目标词高亮、点词看释义、译文、段落朗读）
│       └── StoryPlaybackService.kt   # 故事朗读服务（Media3 MediaSessionService，灭屏连播）
└── assets/baicizhan/
    ├── lookup.db                     # 单词详情（word/meanCn/sentence 等）
    ├── baicizhantopicproblem.db      # 各词书掌握状态（topic_obn < 1 = 已斩）
    ├── roadmap/                      # 词书路线图（JSON，定义 topicId 顺序）
    │   ├── road_map_409.baicizhan    # 高考
    │   ├── road_map_410.baicizhan    # 中考
    │   ├── road_map_565.baicizhan    # 六级
    │   ├── road_map_575.baicizhan    # 四级
    │   └── road_map_621.baicizhan    # 雅思
    └── zpack/                        # 每个单词的 zpk 包（含音频/图片）
        └── {bookId}/{subDir}/zp_{topicId}_{bookId}_*.zpk
```

---

## WordBook 枚举（词书定义）

```kotlin
enum class WordBook(val id: Int, val displayName: String) {
    ZHONGKAO(410, "中考"),  // 优先级最高
    GAOKAO(409, "高考"),
    CET4(575, "四级"),
    CET6(565, "六级"),
    YASI(621, "雅思");      // 优先级最低

    val roadmapFileName get() = "road_map_$id.baicizhan"
    val statusTableName  get() = "ts_learn_offline_dotopic_sync_ids_$id"
}
```

**枚举顺序即优先级**，用于跨词书去重/过滤。

---

## 核心数据模型

```kotlin
data class Word(
    val topicId: Int,
    val word: String,
    val accent: String,       // 音标
    val meanCn: String,       // 中文释义
    val sentence: String,     // 例句
    val sentenceTrans: String,
    val masteredInDb: Boolean // true = 已斩（topic_obn < 1.0）
)
```

---

## WordRepository（单例）

**关键 StateFlow：**

| Flow | 说明 |
|------|------|
| `loadState` | `Idle / Loading / Success(words) / Error` |
| `syncState` | `Idle / Syncing / Success / Error` |
| `overrides: Map<Int, Boolean>` | 用户手动切换的已斩状态，覆盖 DB 值，MMKV 持久化 |
| `notRecognized: Set<Int>` | 「不认识」集合（猜词翻面看过翻译的 topicId），是**独立第三类视图**，与未斩/已斩**互斥**，MMKV 持久化，跨词书全局唯一 |
| `readTopicIdsUnmastered/Mastered` | 当前轮次已浏览的 topicId，按未斩/已斩分桶 |
| `crossBookCounts: Map<Int, Int>` | 每个 topicId 出现在几本词书中（1–5） |
| `bookTopicIds: Map<WordBook, Set<Int>>` | 各词书的 topicId 集合，用于跨词书过滤 |
| `globalFilteredCounts: Pair<Int,Int>?` | 全词书去重后的（未斩数, 已斩数） |

**关键方法：**
- `loadWords(book, forceReload)` — 加载词书（有缓存）
- `effectiveMastered(topicId, dbState, overrides)` — 取实际掌握状态
- `matchesFilter(word, filterType, overrides, notRecognized)` — **3 种互斥视图统一过滤判定**，三个 Activity 共用（内部经 `normalizeFilter` 兼容旧值）
- `normalizeFilter(filterType)` — 把旧的「未斩不认识/已斩不认识」归一化为 `FILTER_UNKNOWN`
- `toggleMastered(topicId, currentEffective)` — 切换已斩/未斩并持久化，**同时把该词从「不认识」移出**
- `markNotRecognized(topicId)` — 翻面标记「不认识」（`unmarkNotRecognized` 仍保留但已不在浏览流程调用）
- `markRead(topicId, filterType)` / `clearReadMarks(filterType)` — 轮次已读标记（filterType 经 `baseFilter` 归并到未斩/已斩两桶，「不认识」归入未斩桶）
- `syncFromAssets()` — 强制从 assets 覆盖 DB 文件（重载词库）
- `readZpk(topicId)` — 返回 zpk 包的 `Map<String, ByteArray>`
- `exportProgress()` / `importProgress(json)` — 进度导入导出（含 `overrides` + `notRecognized`）

**3 种互斥过滤视图（`FILTER_*` 字符串常量）：**
`FILTER_UNMASTERED`(未斩) / `FILTER_MASTERED`(已斩) / `FILTER_UNKNOWN`(不认识)。
判定互斥：`未斩 = !mastered && !nr`／`已斩 = mastered && !nr`／`不认识 = nr`（nr 优先）。
旧常量 `FILTER_UNMASTERED_UNKNOWN`/`FILTER_MASTERED_UNKNOWN` 仅保留用于 `normalizeFilter` 兼容旧持久化值。
`baseFilter(filterType)` 把视图归并回未斩/已斩两类（用于已读分桶 / 跨词书颜色 / round key），「不认识」归入未斩类。

**MMKV 命名空间：**
- `word_overrides` — 已斩 override（JSON）
- `word_not_recognized` — 「不认识」集合（JSON 数组）
- `read_marks` — 已读标记，key = `read_topic_ids_{bookId}_{baseFilter}`
- `word_list_prefs` — 列表页偏好（选中词书 ID、过滤开关、`filter_type`）
- `context_guess_prefs` — 猜词偏好（朗读模式、进度 `progress_idx_{bookId}_{filterType}`）
- `flashcard_prefs` — 闪卡偏好（round 计数，key = `round_{bookId}_{filterType}`）

---

## 业务逻辑要点

### 跨词书过滤（去重）
```kotlin
// 排除所有优先级更高的词书的 topicId
val excludedTopicIds = WordBook.entries
    .takeWhile { it != selectedBook }
    .flatMap { bookTopicIds[it] ?: emptySet() }
    .toSet()
```
WordListActivity 和 FlashCardActivity 都用这同一个模式。

### 已斩状态优先级
`overrides` 覆盖 DB 值：`effectiveMastered = overrides[id] ?: masteredInDb`

### 「不认识」机制（独立第三类，与未斩/已斩互斥）
- **标记时机**：在**语境猜词**中查看翻译（翻面）→ `markNotRecognized(topicId)`，立即持久化。
- **移除时机**：**只有点「斩」**（`toggleMastered`）才把词从「不认识」移出并移到「已斩」。浏览（goNext/goPrev）**不再**自动增删 nr。反向取消斩不会重新加回。
- **会话快照**：猜词/闪卡进入后用 `nrSnapshot`（`remember(bookId, filterType)` 捕获一次）做词表过滤，**本次浏览中列表稳定不塌缩**，增删下次进入才生效。WordList 的计数则用 live `notRecognized`，返回后实时更新。
- **互斥性**：nr 优先——在 nr 中的词只出现在「不认识」，不出现在未斩/已斩。点斩 → 离开「不认识」进入「已斩」。

### 已读分桶
未斩列表和已斩列表的已读标记独立存储，切换 tab 不会互相污染。

### 重载词库后自动刷新
- `SettingsActivity` 的 `SyncState.Success` 只弹 snackbar，不调 `resetSyncState()`
- `WordListActivity` 在 `LaunchedEffect(syncState)` 中监听到 Success 后，先 `loadWords(forceReload=true)` 再 `resetSyncState()`

---

## WordListActivity 功能

- **默认词书**：中考（ZHONGKAO）
- **列表选择**：单个 FilterChip + 3 选项弹窗（未斩 / 已斩 / 不认识，各带数量），选择存 `filter_type`（旧值进入时 `normalizeFilter` 归一化）
- **编辑模式**：点"编辑"按钮，每条目右侧出现"斩"按钮（未斩=红色 / 已斩=灰色中划线），点击切换掌握状态并朗读单词，切换 tab/词书自动退出编辑模式
- **多列格子**：`LazyColumn` 的 item 是「行」（`displayList.chunked(columns)`），`columns = ((screenWidthDp - 28) / 140).coerceIn(1, 4)`，手机一般 2 列。凡是拿单词下标去滚列表的地方都要 `/ columns`（首个未读词、`FloatingAlphabetSidebar(columns = ..)`）。格子是 `WordGridCell`：上面单词，释义点开后在下面（展开状态提在屏幕级 `revealed` 里）。
- **单击格子**：显示翻译并朗读（zpk 音频优先，TTS 兜底）；**长按**：进入闪卡，从对应索引位置开始
- **连续朗读**（规则与桌面版网页 `wordlist_template.html` 的 `seq*` 一致）：筛选行的「▶ 朗读 / ❚❚ 暂停 / ▶ 继续」。`seqStart` 起一个协程逐词 `playWordAwait`（读完才返回）+ `SEQ_GAP_MS`（300ms）停顿；`seqCurId` 是读到 / 停在的 topicId，那一格高亮，朗读时所在行用 `animateScrollToItem` 保持在列表正中。朗读中点词 = 暂停并展开；停在这个词上再点（已展开）= 收起并从它续读；点别的词只挪起点。位置存 `word_list_prefs` 的 `seq_id_{bookId}_{filter}` / `seq_idx_..`（词被斩掉后按下标兜底），读到末尾清掉。只做前台：`onStop`（`WordListActivity.stopTick`）暂停，朗读期间 `FLAG_KEEP_SCREEN_ON`；连读进行中点「斩」不插播。
- **已读标记**：绿色小方块，闪卡浏览后自动标记，轮次结束时清空
- **跨词书颜色**（出现在 N 本词书中）：
  - 5本 → `0xFFFF5252`（亮红）
  - 4本 → `0xFFE040FB`（亮紫）
  - 3本 → `0xFFFFD740`（琥珀黄）
  - 2本 → `0xFF69F0AE`（薄荷绿）
  - 1本 → 默认色
- **右侧悬浮字母索引**（A–Z + #）：拖拽快速跳转

---

## ContextGuessActivity 功能（语境猜词）

- 接收 `EXTRA_FILTER`（3 种 `FILTER_*`）、`EXTRA_START_INDEX`、`EXTRA_BOOK_ID`、`EXTRA_CROSS_BOOK_FILTER`
- 未翻面：单词 + 音标 + 例句（例句中目标词高亮）；翻面：+ 释义 + 例句翻译，单词作 50% 水印
- 点击卡片 / 滑动翻面，左右滑或上一个/下一个翻页
- 翻面 → 标「不认识」；浏览不再自动移出，只有点「斩」才离开「不认识」（见上「不认识」机制）
- 左下角可拖动「斩」按钮
- 平板（`min(w,h) >= 600.dp`）大字布局 + 鼠标滚轮翻页

---

## FlashCardActivity 功能

- 接收 `EXTRA_FILTER`（3 种 `FILTER_*`）、`EXTRA_START_INDEX`、`EXTRA_BOOK_ID`、`EXTRA_CROSS_BOOK_FILTER`
- 手势：左右滑动翻页，点击切换正/背面
- 正面：单词 + 音标；背面：中文释义 + 例句 + 例句翻译
- 长按例句 → 覆盖层大字显示，点击播放例句音频
- 平板模式（`maxWidth >= 600.dp`）：字号整体增大（译文 +15sp，覆盖层例句 95sp）
- 轮次计数持久化：key = `round_{bookId}_{filterType}`（MMKV `flashcard_prefs`）

---

## StoryActivity 功能（故事阅读 + 朗读）

- 入口：单词列表页顶栏「故事」。素材与桌面版网页同源：`desktop/src/main/resources/wordlist_stories.json` + `mac_data/story_audio/*.mp3`（`desktop/story_src/tts.py` 生成，不入库）。
- **素材打包**：`app/build.gradle.kts` 的 `prepareStoryAssets`（`Sync`，挂在 `preBuild` 前）把两者同步到 `app/build/generated/storyAssets/story/`，作为额外 assets 目录进 APK → `assets/story/wordlist_stories.json`、`assets/story/audio/<hash>.mp3`。**续写故事后要重新打包安装才能看到新章节**；音频缺失不会让构建失败，只是那一段没有播放按钮。
- **解析与命名在 `core/Story.kt`**（`parseStories` / `storyTokens` / `storyAudioName` / `lemmaCandidates`），桌面 `HtmlExporter` 也用同一个 `storyAudioName`；Python 侧 `tts.py` 的 `plain`/`name_of` 须保持一致。
- **播放架构**：`StoryPlaybackService` 持有 ExoPlayer，整篇故事是一个播放列表（一段一个 `MediaItem`，`mediaId = "<book>|<state>|<flat 段落序号>"`，URI 为 `asset:///story/audio/..`），由播放器自己接续下一段，所以灭屏/退后台不依赖界面。`StoryActivity` 只通过 `MediaController` 发指令、听 `onMediaItemTransition`/`onIsPlayingChanged`。音频焦点、拔耳机暂停、唤醒锁都交给 ExoPlayer（`setAudioAttributes(.., true)` / `setHandleAudioBecomingNoisy` / `WAKE_MODE_LOCAL`）。
- 页面：顶栏切换故事（中考/高考）、「目录」跳章、「译文」开关；段落前 ▶ 从该段开始播，正在播的段落高亮并自动滚入屏幕；底部播放条：上一段 / 播放暂停 / 下一段 / 倍速（0.8/0.9/1.0/1.1）。点单词弹释义（`WordRepository.loadDictionary()`，全词书只读查词，不动 `loadState`）。
- MMKV `story_prefs`：`story_idx`、`show_zh`、`speed`、`pos_<book>|<state>`（上次播到的段落）。
- 清单：`FOREGROUND_SERVICE_MEDIA_PLAYBACK` + service `foregroundServiceType="mediaPlayback"`；`gradle.properties` 里 `android.jetifier.ignorelist=media3`（不让 Jetifier 改写 Media3）。

---

## SettingsActivity 功能

三个操作条目 + 使用说明：
1. **同步学习进度** → 启动 SyncActivity（导入/导出）
2. **重载词库** → 确认对话框 → `syncFromAssets()`，覆盖 assets 内容到 filesDir
3. **刷新当前词书** → `loadWords(forceReload=true)`
4. **使用说明** → 对话框，覆盖所有功能说明（颜色含义、操作方式等）

---

## zpk 资产说明

- **格式**：ZPAK0300，无加密无压缩（见 `ZPAK_FORMAT_SPEC.md`）
- **文件名**：`zp_{topicId}_{bookId}_{index}_{timestamp}.zpk`
- **内容**：`meta.json`（单词信息）+ 音频 MP3（`meta.word_audio` 或 `uk_*.mp3`）
- **图片已剥离**：运行过 `assets/baicizhan/zpk_strip_images.py`，IMAGE_EXTS = `{.jpg, .jpeg, .png, .gif, .webp, .bmp}`
- **APK 压缩**：`noCompress += "zpk"` 已移除，APK 工具正常压缩 zpk（~3.6GB），`assets.open()` 透明解压

---

## 注意事项

- **部分代码由 Cursor AI 生成**（已读分桶、WordCellScaledText、FloatingAlphabetSidebar 等），修改时不要覆盖
- `toggleMastered` 是普通函数（非 suspend），直接调用即可
- `effectiveMastered` 需要传入当前 `overrides` StateFlow 值（不能直接访问 repository 内部）
- 词书缓存：`wordCache: Map<WordBook, List<Word>>`，切换词书时命中缓存无需重读 DB
- 设备上的 DB 路径：`/data/data/com.example.testapplication/files/baicizhan/`（`filesDir` 下）
- 百词斩原始 DB 路径：`/sdcard/Android/data/com.jiongji.andriod.card/files/baicizhan/`

---

## Mac 桌面版（`desktop/`）

Compose Multiplatform 桌面版，只做**语境猜词**（无列表/闪卡）。详细使用说明见 `desktop/README.md`。

**启动**：`./gradlew :desktop:run`（须在仓库根目录，读 `app/src/main/assets/baicizhan/`）。打包：`./gradlew :desktop:packageDmg`。

**模块文件：**

| 文件 | 说明 |
|------|------|
| `Main.kt` | 两个 `Window`：普通窗口（无边框+真透明，鼠标离开淡为 15% 透明度）/ 贴底悬浮条；`docked` 切换，**启动默认贴底**（`docked=true`）；贴底窗口**不置顶**（可被覆盖），固定高 `barH=120` |
| `App.kt` | 普通窗口 UI（`GuessTopBar` + 猜词卡片 + 拖动斩按钮）；AWT 拖拽 + 关闭按钮（无系统标题栏） |
| `DockedBar.kt` | 贴底悬浮条（摸鱼形态）：半透明黑底 0.4 + 白字 0.6、高度随内容、可 AWT 拖动；鼠标移入显示并抢焦点、移开隐藏；仅留「斩」键 + `❐` 恢复窗口，Esc 也恢复；兜底轮询鼠标坐标防 `Exit` 漏报卡显示；键盘 ← →/空格/P/↓ |
| `GuessState.kt` | **全部状态+逻辑**，普通/贴底窗口共享同一实例；`start(scope)` 用 snapshotFlow 驱动副作用 |
| `DesktopRepository.kt` | JDBC 读库 + zpk LRU 缓存（`prefetchZpk`/`prewarmIndex`） |
| `DesktopAudio.kt` | `afplay` 播放 + `afconvert` 解码；每段前拼 250ms 静音防「吞头」 |
| `DesktopPrefs.kt` | 单 JSON 文件 `mac_data/prefs.json` 持久化 |
| `SyncJson.kt` | 与 Android `exportProgress/importProgress` 对齐（`overrides` + `notRecognized` 互通） |
| `HtmlExporter.kt` | `./gradlew :desktop:exportHtml`：导出单词速览离线 HTML + 音频到 `mac_data/wordlist/`；模板 `src/main/resources/wordlist_template.html`；页面内切换未斩/已斩与词书、点击连续朗读（朗读/暂停，点词暂停、再点续读）、斩、A–Z；音频在 `html_audio/`；生成前合并 `~/Downloads/wordlist-changes*.json` 进 `prefs.json`（按词记录在 `mac_data/html_sync.json`）；故事正文在 `resources/wordlist_stories.json`（`**word**` / `**变形|原形**` 标注目标词）；段落朗读音频由 `desktop/story_src/tts.py`（edge-tts，`--verify` 回听校验）生成到 `mac_data/story_audio/<sha1 前16位>.mp3`，导出时拷到 `wordlist/story_audio/` 并给每章注入 `au` 数组，`storyAudioName` 的 hash 规则须与 `tts.py` 的 `plain`/`name_of` 一致；参数 `-Pcolumns`/`-PchangesDir` |

**与 Android 的对应：**
- 过滤视图用 `Int filterMode`（`FILTER_UNMASTERED`/`FILTER_MASTERED`/`FILTER_UNKNOWN` = 0/1/2），顶栏 3 选项下拉；旧 `filter_mode=3` 经 `normalizeFilterMode` 归一化为 2。
- `matches()`（三类互斥）/ `notRecognized` / `nrSnapshot` / `leaveCurrentWord`（不再自动移除 nr）/ `toggleReveal`（翻面标记）/ `toggleMastered`（点斩移出 nr）逻辑与 Android 语义一致。
- **性能关键**（勿回退）：响应式副作用全跑后台 `Dispatchers.Default`（不占 EDT）；`excludedState`/`wordsState` 用 `derivedStateOf` 记忆化（否则 filter 内每词重算 `excluded`，3000× 卡顿）。

**注意事项：**
- `window.opacity` 只在 `undecorated=true` 窗口可用；普通窗口用 `undecorated+transparent` 实现真透明（非蒙层）。
- 进度 key：`progress_{bookId}_{filterMode}`；过滤选择存 `filter_mode`。
