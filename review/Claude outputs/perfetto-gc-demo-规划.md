# perfetto-gc-demo 规划 —— 用一个可控的 demo 看懂「内存 → GC → 卡顿帧」

> 本文是喂给 Claude Code 的实现规格，也是我自己的使用说明。目标读者：我本人（Android 工程师，复习 ART GC 与 Perfetto 分析）。
> 配套复习稿：`内存-GC-卡顿定位总纲.html`（基准 android-13）。本 demo 跑在 **Android 16 手机**上，收集器与总纲不同，见 §2.3。
>
> 证据等级约定：✅ 确定 ／ ⚠️ 按记忆写、需在设备上核实 ／ ❓ 不知道。

---

## 0. 怎么用这份文档

**给 Claude Code 的启动提示词**（在新建的空目录里执行 `claude`，然后贴）：

```
请按 /Volumes/MYSSD/androidsource/Claude outputs/perfetto-gc-demo-规划.md 实现一个 Android demo 工程。
严格按 §3 工程规格、§4 场景规格、§5 监控面板、§6 抓取配置实现，并按 §7 的大纲生成 README.md。
实施顺序按 §8。完成后逐条核对 §9 验收清单，把未满足项列出来而不是跳过。
不确定的 API 行为在代码注释里标 ⚠️，不要猜一个看起来精确的值。
```

**我自己的使用流程**：装 APK → 开始抓 trace（§6.2）→ 在 app 里点一个场景按钮 → 等它自动停 → 停止抓取、拉文件 → 拖进 ui.perfetto.dev → 按 README 对应场景的「看什么」逐条对照。

---

## 1. 目标与验收标准（一句话版）

| 场景 | 一句话目标 | 验收：Perfetto 里必须能指出 |
|---|---|---|
| S0 对照 | 纯动画，没有任何内存动作 | Actual Timeline 全绿；HeapTaskDaemon 几乎没 GC；Heap size 平的 |
| S1 抖动 | 每帧分配大量短命小对象 | HeapTaskDaemon 上密集 `Background young ... GC`；Heap size 锯齿；主线程偶发 Sleeping 且 woken by HeapTaskDaemon |
| S2 Java 大对象 | 主线程一次性分配大数组撞堆上限 | **主线程 doFrame 里嵌着 `Alloc ... GC` slice**；该帧 Actual ≫ Expected，jank type = App Deadline Missed |
| S3 Bitmap 大对象 | 主线程创建 64MB 位图 | GC 原因是 `NativeAlloc`；**Java Heap size 几乎不动、进程 RSS 跳涨**；帧长主要来自位图创建本身而不是 GC |
| S4 泄漏 | 静态 list 持有，永不释放 | Heap size 台阶式只升不降；后期 GC `freed` 很少；最终 OOM（被 catch） |
| S5 显式 GC | `System.gc()` | 调用线程上 `Explicit ... GC` slice，名字里**没有 `young`**（这就是「ART 里的 Full GC」） |

另加两条横向验收：

- 应用内监控面板的数字（GC 次数、阻塞 GC 次数、掉帧数）与 trace 里数出来的量级一致；
- 每个场景在 trace 的 android log 轨道上能看到 `GcDemo` 的 START/STOP 日志，与 `Trace.beginAsyncSection` 的 slice 对齐。

---

## 2. Claude Code 需要知道的 ART / Perfetto 事实

### 2.1 GC 的两条轴（demo 的组织主线）

- **原因轴**（slice 名和 logcat 行的第一个词）：`Background` 分配累计过阈值、HeapTaskDaemon 并发收，主线程不停 ｜ `Alloc` 这次分配放不下了，**分配线程自己停下来收**，这是真正卡人的 ｜ `NativeAlloc` Bitmap 等注册的 native 内存过阈值 ｜ `Explicit` `System.gc()`。另有 `HeapTrim`、`CollectorTransition`（进后台时），demo 不主动制造，README 提一句。
- **范围轴**：名字里有 `young` = 只扫上次 GC 后新分配的（Android 10+ 分代）；没有 `young` = full。`Explicit` 永远是 full。
- **ART 没有「Full GC」这个词**。HotSpot 的 Full GC 在 ART 里最接近的是「原因 Explicit + 范围 full」。demo 的 S5 就是给这句话配实物。README 和 UI 文案里不要出现 "Full GC" 字样，只在陷阱说明里出现一次。

### 2.2 日志阈值（为什么日志里看不到 GC ≠ 没有 GC）

ART 的 `Heap::LogGC` 不是每次都打：前台进程大约在 total ≥ ~100ms、或任一 pause ≥ ~5ms、或 `Alloc` 类型且 total ≥ ~5ms、或 `Explicit` 时才输出 ⚠️（阈值数字按记忆，核实 `art/runtime/gc/heap.cc` 的 `long_gc_log_threshold_` / `long_pause_log_threshold_`）。所以 S1 抖动场景 logcat 里可能很安静，但 Perfetto 的 dalvik 类目把每一次 GC 都画成 slice。**这是 demo 要展示的第一个反直觉点。**

另一行要认识：`WaitForGcToComplete blocked Alloc on Background for 15.2ms` ⚠️措辞按记忆 —— 某线程想分配，发现后台 GC 正在跑，等了 15.2ms。出现在主线程 = 主线程卡了这么久。

### 2.3 Android 16 上的收集器是 CMC，不是总纲里的 CC ⚠️

Android 14 起，在支持 userfaultfd 的内核上，ART 默认收集器从 Concurrent Copying（CC）换成 **Concurrent Mark-Compact（CMC）**。Android 16 手机几乎一定是 CMC。影响：

- slice 名 / 日志里收集器名变成 `concurrent mark compact` 之类（具体字串 ⚠️ 以设备实测为准），不再是 `concurrent copying`；
- 两条轴不变：`Background young concurrent mark compact GC`、`Alloc concurrent mark compact GC`……开头仍是原因，`young` 仍表示范围；
- CMC 的 pause 结构不同（标记开始/结束各一次短 pause，压缩阶段靠 userfaultfd 并发），但「Alloc GC 卡分配线程」「并发阶段抢 CPU」「WaitForGcToComplete」三条通道仍成立。

README 里要写：**认开头的原因词，不认中间的收集器名。** 并让 Claude Code 在 README 留一个「实测 slice 名」表格由我填。

### 2.4 Bitmap 像素在 native 堆

Android 8.0+ Bitmap 像素内存在 native 堆，通过 `NativeAllocationRegistry` 向 ART 登记字节数；登记量过阈值触发 `NativeAlloc` GC。所以 S3 的现象是：Java `Heap size` 计数器几乎不动，`mem.rss` 跳涨，GC 原因是 `NativeAlloc`。这是 demo 要展示的第二个反直觉点（「大内存」不一定在 Java 堆上）。

### 2.5 FrameTimeline（Android 12+，手机上有）

Perfetto 数据源 `android.surfaceflinger.frametimeline` 在 app 进程下给出两条轨道：**Expected Timeline**（这一帧应该什么时候做完）和 **Actual Timeline**（实际）。点 Actual 上的一帧，详情里有 `Jank type`（`App Deadline Missed` / `Buffer Stuffing` / `SurfaceFlinger CPU Deadline Missed` …）、`Present type`、时长。**卡顿毫秒数 = Actual 时长 − Expected 时长**。Android 16 手机大概率是 120Hz，Expected 是 8.33ms 而不是 16.67ms——README 里要提醒先看刷新率。

### 2.6 要用的 Perfetto 轨道/表名（README 要用）

- 进程下：主线程（进程名同名线程）、`HeapTaskDaemon`、`RenderThread`、`Jit thread pool`；
- 计数器：`Heap size (KB)`（dalvik 类目带出 ✅记忆）、`mem.rss` / `mem.rss.anon`（`linux.process_stats`）；
- Frame Timeline：`Expected Timeline` / `Actual Timeline`；SQL 表 `expected_frame_timeline_slice` / `actual_frame_timeline_slice` ✅；
- 日志轨道：`Android logs`（`android.log` 数据源）；
- 主线程 thread_state 颜色：Running 绿 / Runnable 浅绿（有活没核）/ Sleeping 白（点开看 woken by）/ Uninterruptible 橙。

---

## 3. 工程规格

| 项 | 取值 | 说明 |
|---|---|---|
| 工程名 / 包名 | `PerfettoGcDemo` / `com.liuye.perfettogcdemo` | |
| 语言 / UI | Kotlin，**View 体系**（不用 Compose） | 避免重组噪音干扰帧归因；自定义 View 的 onDraw 是最干净的「每帧回调」 |
| SDK | minSdk 30，targetSdk/compileSdk 用本机 Android Studio 当前稳定版 | minSdk 30 是为了以后能装到 Android 11 车机做对照 |
| 构建 | Gradle KTS，AGP/Kotlin 用 Studio 自带稳定版，**不要钉老版本** | |
| 依赖 | 只用 `androidx.core`、`androidx.appcompat`；不引 JankStats、不引 Compose | 帧统计用 `Window.addOnFrameMetricsAvailableListener`（API 24+），打点用 `android.os.Trace` |
| Manifest | `android:debuggable` 由 debug 构建自带；另加 `<profileable android:shell="true"/>` | 后者让 release 包也能被 atrace 看到；**不要** `largeHeap`（会推高堆上限让 S2 更难触发；README 里作为对照实验提一句） |
| 屏幕 | 单 Activity `MainActivity`，竖屏锁定 | |
| 日志 tag | 统一 `GcDemo` | 让 android.log 轨道里一眼能过滤 |

### 3.1 界面布局（从上到下）

1. **AnimView**（自定义 View，高约屏幕 40%）：持续动画——20 个圆沿不同轨迹运动，`onDraw` 末尾 `postInvalidateOnAnimation()`，保证一直在出帧（**没有帧就没有 jank 可看**）。右上角画实时 FPS 和最近一帧耗时（ms）。所有场景的「每帧动作」都挂在它的 `onDraw` 里，这样制造出的 GC 一定落在 `Choreographer#doFrame → draw` 内。
2. **监控面板**（§5）：每秒刷新一次的文本。
3. **参数区**：一个「强度」三档单选（低/中/高），影响 S1/S2/S3 的分配量；一个「持续秒数」输入（默认 10s）。
4. **按钮区**：`S0 对照`、`S1 抖动`、`S2 Java大对象`、`S3 Bitmap大对象`、`S4 泄漏+8MB`、`S4 释放`、`S5 System.gc()`、`停止`。同一时刻只允许一个持续型场景（S1/S2/S3）在跑，按钮互斥；S4/S5 是一次性动作。

### 3.2 打点与日志规范（每个场景都要）

- 场景开始：`Log.i("GcDemo", "START S1 level=2 dur=10s")` + `Trace.beginAsyncSection("GcDemo:S1", 1)`；结束对应 `STOP` + `endAsyncSection`。
- 每帧的制造动作包在 `Trace.beginSection("GcDemo:S1:alloc")` / `endSection()` 里（try/finally，不能漏 end）。
- OOM 一律 `catch (e: OutOfMemoryError)`，Toast + `Log.e("GcDemo", "OOM in S4 after N MB")`，不崩溃。

---

## 4. 场景规格

每个场景五段：目的 → 实现要点 → 参数 → 预期 Perfetto 形态 → 预期 logcat。

### S0 对照组

- **目的**：给其他场景一个「正常长什么样」的基线。
- **实现**：什么都不做，只跑 AnimView。
- **预期**：Actual Timeline 全绿或极少黄；HeapTaskDaemon 轨道基本空；`Heap size` 平；主线程 doFrame 每帧 1~3ms。
- **logcat**：无 GC 行。

### S1 内存抖动（→ `Background` GC）

- **目的**：看「GC 很多但日志很安静」「并发 GC 如何通过 WaitForGcToComplete 和抢 CPU 两条通道碰到主线程」「Heap size 锯齿」。
- **实现要点**：在 `AnimView.onDraw` 里，每帧创建大量短命对象并立即丢弃：例如循环 N 次 `FloatArray(64)`（256B）+ 每 10 次一个 `"%d,%d".format(i, j)` 字符串 + 一个临时 `RectF()`；放进一个方法局部 `ArrayList`，方法返回即不可达。**不要**存到字段里（那是 S4）。
- **参数**（强度）：低 ≈ 0.5MB/帧，中 ≈ 2MB/帧，高 ≈ 8MB/帧。120Hz 下「高」≈ 1GB/s 分配速率，足以让 Background GC 每几帧来一次。
- **预期 Perfetto**：① HeapTaskDaemon 轨道上密集的 `Background young <collector> GC` slice，间隔随强度缩短；② `Heap size (KB)` 锯齿，谷底不抬高（区别于 S4）；③ 主线程偶尔出现一段 Sleeping，点开 details 里 woken by `HeapTaskDaemon`——这就是 `WaitForGcToComplete`；④ 主线程 Runnable（浅绿）比例比 S0 高，同时 HeapTaskDaemon 在 Running——抢 CPU 通道；⑤ 「高」档可能出现零星黄/红帧，「低/中」档在旗舰机上**可能完全不掉帧**——README 要明确写这一点，这不是 demo 失败，是 CC/CMC 并发收集的设计目标；掉帧与否取决于机器大小核与频率。
- **预期 logcat**：GC 行很少或没有（低于阈值）；偶发 `WaitForGcToComplete blocked Alloc on Background for Xms`；而面板里 `gc-count` 每秒涨几次到几十次。**这个反差就是重点。**

### S2 Java 大对象（→ `Alloc` GC，真正卡主线程的那种）

- **目的**：看「一次分配撞堆上限 → 分配线程自己跑 GC → 这一帧的时长里直接嵌着 GC」。
- **实现要点**：在 `onDraw` 里每帧分配一块 `IntArray(chunk)` 并**暂存到字段 list** 里，直到 list 总量达到 `Runtime.maxMemory()` 的约 70% 后整表清空，再从头来——这样每轮快到上限时一定会撞出 `Alloc` GC，而清空后又能继续跑。`chunk` 按强度：低 4MB、中 16MB、高 32MB。每次分配前后用 `Trace.beginSection("GcDemo:S2:alloc 16MB")` 包住。
- **预期 Perfetto**：① **主线程** `Choreographer#doFrame → … → GcDemo:S2:alloc` 里面嵌着一个 `Alloc <collector> GC` slice（可能带 `young` 也可能不带，取决于上一次 GC 后分代状态）；② 该帧在 Actual Timeline 上明显拉长，jank type = `App Deadline Missed`；③ 主线程此段 thread_state 为 Running（自己在跑 GC），**不是** Sleeping——和 S1 的等待形态区分开；④ `Heap size` 爬坡到接近上限后断崖式下落（list 清空），再爬。
- **预期 logcat**：`Alloc <collector> GC freed … total XXms`（Alloc 且 total ≥ ~5ms 必打）。README 里要教：卡的毫秒数 ≈ 这一行的 `total`，不是 `paused`。
- **安全**：`catch OutOfMemoryError` → 清空 list、Toast、继续。

### S3 Bitmap 大对象（→ `NativeAlloc` GC；「大内存」不在 Java 堆上）

- **目的**：看「位图像素在 native 堆」「Java Heap size 不动而 RSS 跳涨」「GC 原因是 NativeAlloc」「帧长的大头是位图创建本身而不是 GC」。
- **实现要点**：每隔 `interval` 帧（强度：低 60 帧、中 30 帧、高 10 帧），在 `onDraw` 里 `Bitmap.createBitmap(4096, 4096, ARGB_8888)`（64MB）并 `eraseColor` 一个随机颜色，暂存到最多 3 张的环形列表（超过就把最老的置 null，**不要**手动 `recycle()`，让 ART 通过 NativeAllocationRegistry 感知）。创建包在 `Trace.beginSection("GcDemo:S3:createBitmap 64MB")` 里。
- **预期 Perfetto**：① GC slice 开头是 `NativeAlloc`，通常落在 HeapTaskDaemon（并发）⚠️ 也可能阻塞在分配线程，以实测为准；② `Heap size (KB)` 几乎平直，而 `mem.rss` 每次创建跳 +64MB、老图被回收后回落；③ 主线程那一帧很长，但长的是 `GcDemo:S3:createBitmap` 这个 slice（memset 64MB），GC 只是跟在后面——README 要教「看帧里最长的子 slice，别看到 GC 就怪 GC」。
- **预期 logcat**：`NativeAlloc <collector> GC …`（若超阈值）。
- **对照提示**（README 里写）：这就是空调项目 pop_mask 那张 2560×1440 纯色 PNG 解码成 14.7MB 的同类问题；真实项目里它出现在 `serviceCreate` 里而不是 doFrame 里。

### S4 泄漏（→ 堆上限台阶式抬高 → `Alloc` GC 收不到东西 → OOM）

- **目的**：看「泄漏在时间轴上长什么样」：谷底抬高、GC 越来越频繁但 `freed` 越来越少。
- **实现要点**：`S4 泄漏+8MB` 每点一次往 **companion object 的 static list** 里加一个 `ByteArray(8MB)` 并填充随机字节（防止被优化掉）；`S4 释放` 清空 list 并 `System.gc()`。
- **预期 Perfetto**：① `Heap size` 每点一次升一个台阶，**谷底不回落**——与 S1 锯齿、S2 爬坡断崖都不同；② 接近上限时每一帧的分配都可能撞出 `Alloc` GC，且 slice 一个接一个；③ 最终 OOM（被 catch，面板显示「OOM at N MB」）。
- **预期 logcat**：`Alloc … GC freed 12(400B) … 99% used`——freed 极小。
- **进阶（README 可选节）**：Perfetto 的 `java_hprof` 数据源（Android 11+ ✅）可以在 trace 中途 dump 堆图，`heap graph` 轨道里能看到谁持有这些 `byte[]`。给出配置片段，标注「可选」。

### S5 显式 GC（→ `Explicit` GC，范围 full；兼答「ART 有没有 Full GC」）

- **目的**：给「Full GC」这个词配实物：ART 里最接近的是 `Explicit` + full。
- **实现要点**：按钮调用 `System.gc()`，前后打 `GcDemo:S5:System.gc` section，并记录 `SystemClock.uptimeMillis()` 差值显示在面板。建议在 S1 跑了几秒后再点，堆里有东西才有看头。
- **预期 Perfetto**：调用线程（主线程）上一个 `Explicit <collector> GC` slice，**名字里没有 `young`**；该帧必然掉。
- **预期 logcat**：`Explicit <collector> GC freed … total XXms`（Explicit 必打）。
- **陷阱说明（README 唯一允许出现 "Full GC" 的地方）**：面试里别说「老年代满了触发 Full GC 停几百毫秒」；ART 两条轴答法见总纲 §2。

### 可选观察（不做按钮，README 提一句）

把 app 切到后台再切回来，HeapTaskDaemon 上可能出现 `HeapTrim` 或 `CollectorTransition` 原因的 GC ⚠️——这是进程状态切换触发的，和业务分配无关。

---

## 5. 应用内监控面板（「监控」与「定位」在一个 demo 里闭环）

每 1s 采样一次，显示并 `Log.i("GcDemo", "STAT …")` 一行（这样 trace 的日志轨道上每秒有一条锚点）：

| 指标 | 来源 | 面试对应 |
|---|---|---|
| GC 次数 / 阻塞 GC 次数 | `Debug.getRuntimeStat("art.gc.gc-count")`、`"art.gc.blocking-gc-count"`，显示自场景开始以来的增量 | 线上监控 GC 频率的标准做法 |
| GC 总耗时 / 阻塞 GC 耗时 | `"art.gc.gc-time"`、`"art.gc.blocking-gc-time"`（ms） | |
| Java 堆：已用 / 当前上限 / maxMemory | `Runtime.totalMemory()-freeMemory()`、`totalMemory()`、`maxMemory()` | 对应 `Heap size` 计数器 |
| Native 堆已分配 | `Debug.getNativeHeapAllocatedSize()` | S3 看它涨、Java 堆不涨 |
| 掉帧数 / 最近一帧 ms / 最长一帧 ms | `Window.addOnFrameMetricsAvailableListener`，用 `FrameMetrics.TOTAL_DURATION`；阈值用 `Display.refreshRate` 换算的帧周期 × 1.5 ⚠️（粗略口径，README 注明与 FrameTimeline 的 deadline 口径不同） | 线上掉帧监控 |

面板的意义：先看数字知道「有问题」，再去 trace 看「哪一帧、为什么」。README 里专门写一节「面板数字 ↔ trace 轨道」对应表。

---

## 6. 抓取规格

### 6.1 配置文件 `tools/gcdemo.pbtxt`（Claude Code 原样生成，我只改包名）

```
buffers: { size_kb: 131072 fill_policy: RING_BUFFER }
buffers: { size_kb: 4096   fill_policy: RING_BUFFER }
duration_ms: 30000

data_sources: {
  config {
    name: "linux.ftrace"
    ftrace_config {
      ftrace_events: "sched/sched_switch"
      ftrace_events: "sched/sched_wakeup"
      ftrace_events: "sched/sched_wakeup_new"
      ftrace_events: "sched/sched_waking"
      ftrace_events: "sched/sched_process_exit"
      ftrace_events: "sched/sched_process_free"
      ftrace_events: "task/task_newtask"
      ftrace_events: "task/task_rename"
      ftrace_events: "power/cpu_frequency"
      ftrace_events: "power/cpu_idle"
      ftrace_events: "power/suspend_resume"
      ftrace_events: "ftrace/print"
      atrace_categories: "gfx"
      atrace_categories: "view"
      atrace_categories: "dalvik"        # 没它就没有 GC slice 和 Heap size 计数器
      atrace_categories: "am"
      atrace_categories: "wm"
      atrace_categories: "sched"
      atrace_categories: "freq"
      atrace_categories: "idle"
      atrace_categories: "binder_driver"
      atrace_apps: "com.liuye.perfettogcdemo"   # 应用自己的 Trace.beginSection
    }
  }
}

data_sources: {
  config {
    name: "linux.process_stats"
    target_buffer: 1
    process_stats_config {
      scan_all_processes_on_start: true
      proc_stats_poll_ms: 250            # mem.rss 曲线的采样间隔
    }
  }
}

data_sources: {
  config {
    name: "android.log"
    android_log_config {
      log_ids: LID_DEFAULT
      log_ids: LID_SYSTEM
      log_ids: LID_EVENTS
      min_prio: PRIO_INFO               # ART 的 GC 行是 INFO；不按 tag 过滤，GC 行的 tag 是进程名
    }
  }
}

data_sources: {
  config {
    name: "android.surfaceflinger.frametimeline"   # Expected / Actual Timeline（Android 12+）
  }
}
```

可选追加（README「进阶」节）：`java_hprof`（S4 看持有者）、`android.gpu.memory`（不在本轮范围）。

### 6.2 抓取命令（README 原样给出）

```bash
# 推荐：配置从 stdin 喂，避免 /data/local/tmp 的 SELinux 读权限问题
cat tools/gcdemo.pbtxt | adb shell perfetto -c - --txt -o /data/misc/perfetto-traces/gcdemo.perfetto-trace
# 期间在手机上点场景按钮；30s 后自动结束，或 Ctrl+C
adb pull /data/misc/perfetto-traces/gcdemo.perfetto-trace ./traces/S1-$(date +%H%M%S).perfetto-trace
# 拖进 https://ui.perfetto.dev （本地解析，不上传）
```

替代：Android Studio Profiler → System Trace，或 Perfetto 仓库的 `tools/record_android_trace -c tools/gcdemo.pbtxt`。

**建议的抓取节奏**：一个场景一份 trace（S0 先抓一份做基线），每份 30s：开抓 → 等 3s → 点场景 → 场景自动停（默认 10s）→ 再等 3s → 停。最后抓一份「S1 跑 5s 后点 S5」的组合。

### 6.3 抓取前检查

- 手机开发者选项里确认刷新率（60/90/120Hz），记下来，Expected Timeline 的帧周期就是它；
- 关掉其他前台应用，插电；
- `adb shell dumpsys package com.liuye.perfettogcdemo | grep -i debuggable` 确认 debuggable（否则 atrace_apps 看不到自己的 section）。

---

## 7. README.md 大纲（Claude Code 据此生成）

1. **这是什么、不是什么**：是一个制造可控内存现象的工具；不是性能测试。
2. **快速开始**：构建安装 → 抓取（§6.2 命令）→ 打开 UI。
3. **界面说明**：按钮、强度、面板字段含义（§5 表）。
4. **先看懂 Perfetto 的六条轨道**：主线程 / HeapTaskDaemon / RenderThread / Expected & Actual Timeline / Heap size & mem.rss 计数器 / Android logs。每条一句话「它回答什么问题」。
5. **怎么算一帧卡了多少毫秒**（三种口径并列，注明哪种最权威）：
   - FrameTimeline：点 Actual 上的帧，`dur − Expected.dur`；jank type 直接告诉你归谁；
   - doFrame：主线程 `Choreographer#doFrame` 的 dur − 帧周期（Android 11 车机只能用这个）；
   - 日志：`Choreographer: Skipped N frames!` × 帧周期（粗，但线上能拿到）。
   - 再加一句：**GC 对这一帧的贡献 = 嵌在这一帧里的 GC slice 时长**（S2/S5），或这一帧里 Sleeping-woken-by-HeapTaskDaemon 的时长（S1）。
6. **逐场景「看什么」**（S0~S5，每个一张三列表：轨道 / 应该看到 / 没看到时的原因）。
7. **面板数字 ↔ trace 轨道对应表**（监控 vs 定位）。
8. **实测记录表**（留空给我填）：设备型号 / Android 版本 / 刷新率 / 收集器名实测字串 / 各场景是否掉帧 / 各场景 GC slice 实际名称。
9. **进阶**：`java_hprof` 看 S4 持有者；trace_processor 三条 SQL（数 GC、数 jank 帧、GC 与 jank 帧的时间重叠）——标注可选。
10. **陷阱与边界**：§2.2 日志阈值；§2.3 CMC；120Hz；`largeHeap` 对 S2 的影响；debuggable 包的 JIT 行为与 release 有差异（本 demo 只看 GC，不受影响）；旗舰机上 S1 可能不掉帧是正常的。
11. **每个场景的一句话口述**（给面试用，1~2 句，术语保留英文）：
    - S1：「抖动的形态是 HeapTaskDaemon 上密集的 Background GC 和 Heap size 锯齿，主线程不直接跑 GC，但会在 WaitForGcToComplete 上等它、或者和它抢核。」
    - S2：「撞堆上限的 Alloc GC 直接嵌在主线程 doFrame 里，主线程状态是 Running 不是 Sleeping，卡的毫秒数就是那条日志的 total。」
    - S3：「Bitmap 像素在 native 堆，Java Heap size 不动、RSS 跳，GC 原因是 NativeAlloc；那一帧长的大头是创建位图本身。」
    - S4：「泄漏在时间轴上是 Heap size 的谷底一级级抬高，后期 GC freed 几乎为零。」
    - S5：「ART 没有 Full GC，System.gc() 触发的是 Explicit 原因、full 范围的 GC，slice 名里没有 young。」

---

## 8. 实施顺序（Claude Code 按此分步，每步可编译运行）

1. 工程骨架 + `AnimView`（持续动画 + FPS 文字）+ 空面板 + 按钮占位 → 能装、能看到动画。
2. 监控面板（§5）+ 日志/打点基础设施（§3.2）→ S0 可抓一份基线 trace。
3. S1、S2（两个最核心的形态）。
4. S3、S4、S5。
5. `tools/gcdemo.pbtxt` + `README.md`（§7 大纲）。
6. 自检：§9 清单逐条过；未满足的列出来。

---

## 9. 验收清单

- [ ] Debug 构建安装到 Android 16 手机，S0 下动画流畅，面板每秒刷新。
- [ ] 每个场景 START/STOP 都有 `GcDemo` 日志 + `Trace.beginAsyncSection`，且 section 配对（用 `adb shell atrace --list_categories` 不报错、trace 里无未闭合 slice）。
- [ ] S1 高档：HeapTaskDaemon 可见密集 Background GC；Heap size 锯齿；面板 gc-count 每秒 > 5。
- [ ] S2：至少一帧的 doFrame 内嵌 `Alloc` GC slice；Actual Timeline 该帧 jank type 为 App Deadline Missed；logcat 有 `Alloc … GC` 行。
- [ ] S3：GC 原因为 `NativeAlloc`；`mem.rss` 跳涨 ≥ 60MB 而 `Heap size` 变化 < 5MB。
- [ ] S4：连点至 OOM 不崩溃，面板显示 OOM 时的 MB 数；Heap size 台阶。
- [ ] S5：`Explicit` GC slice 出现在主线程，名字不含 `young`。
- [ ] `tools/gcdemo.pbtxt` 能被 `perfetto --txt -c -` 接受（无语法错）。
- [ ] README 包含 §7 全部 11 节；§7.8 实测表为空待填；"Full GC" 字样只出现在陷阱节。
- [ ] 代码里所有 ⚠️ 不确定点有注释，没有被写成确定值。

---

## 10. 已知边界（写给我自己）

- 这个 demo 只覆盖 **Java 堆 + Bitmap native 像素**。native malloc 泄漏（需 NDK + heapprofd）和图形内存（SurfaceView / dmabuf / `dumpsys SurfaceFlinger`）是另一套看法，另起 demo。
- 总纲是 android-13 / CC 基准，demo 是 Android 16 / CMC 实测。两者差异只在收集器名和 pause 结构，分析方法一致；校验总纲时在 §2 加一行「Android 14+ CMC 实测 slice 名见 demo README §8」即可，不要重写总纲。
- 旗舰机上 S1 不掉帧是正常的；想看抖动真正掉帧，去 Android 11 车机（minSdk 30 就是为这个留的）或用 `adb shell cmd thermalservice override-status 3` ⚠️ 之类限频手段（需核实命令），不在本轮范围。

---

## 附：自检修正记录

- S3 原想用 `BitmapFactory.decodeResource` 一张 4096² PNG 模拟 pop_mask，改为 `createBitmap`：不依赖资源文件、现象相同；pop_mask 作为 README 对照提示保留。
- 监控面板掉帧阈值由固定 16.7ms 改为按 `Display.refreshRate` 换算 ×1.5，因目标机大概率 120Hz。
- 配置里 `android.log` 不按 tag 过滤：ART GC 行的 tag 是进程名而不是 "art"，按 tag 过滤会漏。
- 全文 "Full GC" 只在 §2.1、S5 陷阱说明、§7.10 出现，均为「ART 没有这个词」的语境。
- 收集器名全部写成 `<collector>` 占位 + ⚠️，由实测填；不把 `concurrent mark compact` 写成确定字串。
