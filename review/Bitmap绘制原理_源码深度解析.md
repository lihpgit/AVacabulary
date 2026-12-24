# Android Bitmap 绘制原理 — 基于 Android 15 源码深度解析

> 本文基于 `android15` 源码，从 Java 层到 Native 层再到 GPU，逐行追踪 `canvas.drawBitmap()` 的完整执行链路。

---

## 一、Bitmap 的内存本质：Java 只是"遥控器"，Native 才是"电视"

### 1.1 Java 层：一个指针 + 一堆元数据

打开 `frameworks/base/graphics/java/android/graphics/Bitmap.java`，Bitmap 类的核心字段非常简洁：

```java
// Bitmap.java 第71行
private final long mNativePtr;       // 指向 Native Bitmap 的指针

// 第92~96行：纯粹的 Java 侧元数据
private int mWidth;
private int mHeight;
private boolean mRecycled;
private WeakReference<HardwareBuffer> mHardwareBuffer;
```

Java 层的 Bitmap 做的事情非常有限：它只持有一个 `mNativePtr`（Native 对象的地址），以及缓存了宽高、密度等元数据。**真正的像素数据在这个类里一个字节都没有。**

### 1.2 NativeAllocationRegistry：GC 如何管理 Native 内存

Java Bitmap 构造函数中最关键的一段代码在第 `164~172` 行：

```java
// Bitmap.java 构造函数
final int allocationByteCount = getAllocationByteCount();
NativeAllocationRegistry registry;
if (fromMalloc) {
    registry = NativeAllocationRegistry.createMalloced(
            Bitmap.class.getClassLoader(), nativeGetNativeFinalizer(), allocationByteCount);
} else {
    registry = NativeAllocationRegistry.createNonmalloced(
            Bitmap.class.getClassLoader(), nativeGetNativeFinalizer(), allocationByteCount);
}
registry.registerNativeAllocation(this, nativeBitmap);
```

这就是 Android 8.0+ 解决 Bitmap 内存管理的核心机制：**NativeAllocationRegistry 告诉 GC "虽然 Java 对象只有几十字节，但它背后还绑定了 N 字节的 Native 内存"**。当 Java 层 Bitmap 对象不可达时，GC 会触发 `nativeGetNativeFinalizer()` 返回的析构函数，释放 Native 内存。开发者不再需要手动 `recycle()`。

### 1.3 Native 层：四种像素存储方式

打开 `frameworks/base/libs/hwui/hwui/Bitmap.h`，第 `65` 行可以看到：

```cpp
class Bitmap : public SkPixelRef {
```

**Bitmap 继承自 Skia 的 SkPixelRef**——它本身就是 Skia 的像素引用。再看第 `209~228` 行的联合体（union），这揭示了像素数据的四种存储形态：

```cpp
union {
    struct {
        SkPixelRef* pixelRef;     // 包装已有的 PixelRef
    } wrapped;
    struct {
        void* address;            // mmap 映射地址
        int fd;                   // Ashmem 文件描述符
        size_t size;
    } ashmem;
    struct {
        void* address;            // calloc 分配的堆内存地址
        size_t size;
    } heap;
    struct {
        AHardwareBuffer* buffer;  // GPU 可直接访问的硬件缓冲区
        uint64_t size;
    } hardware;
} mPixelStorage;
```

每种存储类型对应一个构造函数（`Bitmap.cpp` 第 `261~304` 行）：

**Heap（堆分配）**—— 最常见的方式，通过 `calloc` 在 Native Heap 上分配一块连续内存：
```cpp
// Bitmap.cpp 第170~176行
sk_sp<Bitmap> Bitmap::allocateHeapBitmap(size_t size, const SkImageInfo& info, size_t rowBytes) {
    void* addr = calloc(size, 1);  // 直接 calloc 分配！
    if (!addr) { return nullptr; }
    return sk_sp<Bitmap>(new Bitmap(addr, size, info, rowBytes));
}
```

**Ashmem（匿名共享内存）**—— 用于跨进程共享 Bitmap 像素（比如 Parcel 传输）：
```cpp
// Bitmap.cpp 第124~147行
sk_sp<Bitmap> Bitmap::allocateAshmemBitmap(size_t size, const SkImageInfo& info, size_t rowBytes) {
    int fd = ashmem_create_region("bitmap", size);  // 创建匿名共享内存
    void* addr = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    ashmem_set_prot_region(fd, PROT_READ);  // 设置为只读保护
    return sk_sp<Bitmap>(new Bitmap(addr, fd, size, info, rowBytes));
}
```

**Hardware（硬件缓冲区）**—— 像素直接存在 GPU 可访问的 `AHardwareBuffer` 中：
```cpp
// Bitmap.cpp 第290~304行
Bitmap::Bitmap(AHardwareBuffer* buffer, const SkImageInfo& info, size_t rowBytes, BitmapPalette palette)
        : SkPixelRef(info.width(), info.height(), nullptr, rowBytes)  // 注意：pixels 是 nullptr！
        , mPixelStorageType(PixelStorageType::Hardware) {
    mPixelStorage.hardware.buffer = buffer;
    AHardwareBuffer_acquire(buffer);
    setImmutable();  // Hardware Bitmap 永远不可变
    // 直接从 AHardwareBuffer 创建 SkImage，无需拷贝
    mImage = SkImages::DeferredFromAHardwareBuffer(buffer, mInfo.alphaType(), mInfo.refColorSpace());
}
```

注意构造函数中 `pixels` 参数传的是 **`nullptr`**——Hardware Bitmap 的 CPU 侧根本没有像素数据，所以 `getPixel()` 调用会抛异常。

析构函数（第 `307~333` 行）则根据类型做对应的清理：Heap 走 `free()`，Ashmem 走 `munmap()+close()`，Hardware 走 `AHardwareBuffer_release()`。

---

## 二、从 `canvas.drawBitmap()` 到 DisplayList 录制

### 2.1 Java 层入口

当你调用 `canvas.drawBitmap(bitmap, left, top, paint)` 时，实际进入的是 `BaseCanvas.java` 第 `120~126` 行：

```java
// BaseCanvas.java
public void drawBitmap(@NonNull Bitmap bitmap, float left, float top, @Nullable Paint paint) {
    throwIfCannotDraw(bitmap);
    nDrawBitmap(mNativeCanvasWrapper, bitmap.getNativeInstance(), left, top,
            paint != null ? paint.getNativeInstance() : 0, mDensity, mScreenDensity,
            bitmap.mDensity);
}
```

三个关键参数传给 JNI：
- `mNativeCanvasWrapper`：Native Canvas 的指针
- `bitmap.getNativeInstance()`：Native Bitmap 的指针
- 密度信息：用于自动缩放（稍后会看到）

### 2.2 JNI 层：密度适配逻辑

`android_graphics_Canvas.cpp` 第 `513~543` 行的 JNI 实现揭示了一个重要细节——**系统会自动根据 Bitmap 密度和 Canvas 密度做缩放**：

```cpp
static void drawBitmap(JNIEnv* env, jobject, jlong canvasHandle, jlong bitmapHandle,
                       jfloat left, jfloat top, jlong paintHandle, jint canvasDensity,
                       jint screenDensity, jint bitmapDensity) {
    Canvas* canvas = get_canvas(canvasHandle);
    Bitmap& bitmap = android::bitmap::toBitmap(bitmapHandle);

    if (canvasDensity == bitmapDensity || canvasDensity == 0 || bitmapDensity == 0) {
        // 密度一致，直接绘制
        canvas->drawBitmap(bitmap, left, top, paint);
    } else {
        // 密度不一致：先 save → 按比例 scale → 绘制 → restore
        canvas->save(SaveFlags::MatrixClip);
        SkScalar scale = canvasDensity / (float)bitmapDensity;
        canvas->translate(left, top);
        canvas->scale(scale, scale);
        filteredPaint.setFilterBitmap(true);  // 开启滤波抗锯齿
        canvas->drawBitmap(bitmap, 0, 0, &filteredPaint);
        canvas->restore();
    }
}
```

这就是为什么把一张 `xxhdpi` 的图放到 `mdpi` 设备上会自动缩小——不是 BitmapFactory 做的，而是 **Canvas 在绘制时通过 Matrix 缩放实现的**。

### 2.3 核心：SkiaRecordingCanvas 的录制

在硬件加速路径下，`Canvas` 的实际类型是 `RecordingCanvas`（Java）/ `SkiaRecordingCanvas`（Native）。看 `SkiaRecordingCanvas.cpp` 第 `250~261` 行：

```cpp
void SkiaRecordingCanvas::drawBitmap(Bitmap& bitmap, float left, float top, const Paint* paint) {
    // 第1步：把 Bitmap 转成 SkImage + 提取 palette 信息
    auto payload = DrawImagePayload(bitmap);

    // 第2步：录制绘制命令到 mRecorder（DisplayListData）
    applyLooper(paint, [&](const Paint& p) {
        mRecorder.drawImage(DrawImagePayload(payload), left, top, p.sampling(), &p);
    }, FilterForImage);

    // 第3步：追踪可变图片引用，防止被提前释放
    handleMutableImages(bitmap, payload);
}
```

**这里并没有任何像素操作！** 它做的事情是：

1. **`DrawImagePayload(bitmap)`**——把 Bitmap 转换为 `SkImage`。看 `RecordingCanvas.h` 第 `72~96` 行：
```cpp
struct DrawImagePayload {
    explicit DrawImagePayload(Bitmap& bitmap)
            : image(bitmap.makeImage()),    // 关键！生成 SkImage
              palette(bitmap.palette()) {
        if (bitmap.hasGainmap()) {          // HDR Gainmap 支持
            auto gainmap = bitmap.gainmap();
            gainmapInfo = gainmap->info;
            gainmapImage = gainmap->bitmap->makeImage();
        }
    }
    sk_sp<SkImage> image;
    BitmapPalette palette;
    sk_sp<SkImage> gainmapImage;  // Android 15 的 HDR 增强
};
```

2. **`mRecorder.drawImage()`**——把绘制命令序列化到 `DisplayListData` 的字节缓冲区中。具体存储的结构是 `DrawImage`（`RecordingCanvas.cpp` 第 `342~376` 行）：
```cpp
struct DrawImage final : Op {
    static const auto kType = Type::DrawImage;
    sk_sp<const SkImage> image;   // SkImage 引用（不是像素拷贝！）
    SkScalar x, y;                // 目标位置
    SkSamplingOptions sampling;   // 采样选项
    SkPaint paint;                // 画笔
    BitmapPalette palette;        // 调色板
    sk_sp<const SkImage> gainmap; // HDR Gainmap

    void draw(SkCanvas* c, const SkMatrix&) const {
        // 回放时才真正调用 SkCanvas 的绘制
        c->drawImage(image.get(), x, y, sampling, &newPaint);
    }
};
```

**总结录制阶段：`drawBitmap` 最终变成了一个 `DrawImage` Op，被推入 `DisplayListData` 的字节流。这个 Op 持有 `SkImage` 的智能指针引用，但不做任何像素计算。**

### 2.4 `Bitmap::makeImage()` — Bitmap 到 SkImage 的转换

`hwui/Bitmap.cpp` 第 `405~423` 行：

```cpp
sk_sp<SkImage> Bitmap::makeImage() {
    sk_sp<SkImage> image = mImage;
    if (!image) {
        // 非 Hardware Bitmap 走这个路径
        SkBitmap skiaBitmap;
        skiaBitmap.setInfo(info(), rowBytes());
        skiaBitmap.setPixelRef(sk_ref_sp(this), 0, 0);
        // 创建一个"可固定"的光栅图像——GPU 需要时会自动上传为纹理
        image = SkImages::PinnableRasterFromBitmap(skiaBitmap);
    }
    return image;
}
```

对于 **普通 Bitmap**：每次调用都创建一个 `PinnableRasterImage`，它包装了像素数据的引用。当 GPU 需要时，Skia 内部会把它上传为纹理。

对于 **Hardware Bitmap**：`mImage` 在构造时就已经设置好了（`SkImages::DeferredFromAHardwareBuffer`），直接返回缓存的 SkImage，像素本来就在 GPU 内存，不需要上传。

---

## 三、RenderThread 执行与 GPU 上屏

### 3.1 触发渲染：从 ViewRootImpl 开始

`ViewRootImpl.java` 的 `draw()` 方法（第 `5666~5726` 行）是整个渲染的触发点：

```java
// ViewRootImpl.java 第5668行
if (isHardwareEnabled()) {
    // 硬件加速路径
    // ...
    mAttachInfo.mThreadedRenderer.draw(mView, mAttachInfo, this);  // 第5726行
}
```

### 3.2 ThreadedRenderer.draw()：录制 + 提交

`ThreadedRenderer.java` 第 `795~827` 行揭示了"录制"和"执行"是分两步的：

```java
void draw(View view, AttachInfo attachInfo, DrawCallbacks callbacks) {
    // 第1步：在 UI 线程录制 DisplayList
    updateRootDisplayList(view, callbacks);

    // 第2步：提交给 RenderThread 执行
    int syncResult = syncAndDrawFrame(frameInfo);
}
```

`updateRootDisplayList` 方法（第 `698~754` 行）做的事情是：
```java
private void updateRootDisplayList(View view, DrawCallbacks callbacks) {
    updateViewTreeDisplayList(view);  // 触发整棵 View 树的 onDraw → DisplayList 录制

    if (mRootNodeNeedsUpdate || !mRootNode.hasDisplayList()) {
        RecordingCanvas canvas = mRootNode.beginRecording(mSurfaceWidth, mSurfaceHeight);
        try {
            canvas.enableZ();
            canvas.drawRenderNode(view.updateDisplayListIfDirty());  // 把 View 的 RenderNode 画进根节点
            canvas.disableZ();
        } finally {
            mRootNode.endRecording();  // 完成录制
        }
    }
}
```

### 3.3 跨线程投递：DrawFrameTask

`syncAndDrawFrame` 最终调用到 `RenderProxy::syncAndDrawFrame()`（`RenderProxy.cpp` 第 `181` 行），它只做了一件事：

```cpp
int RenderProxy::syncAndDrawFrame() {
    return mDrawFrameTask.drawFrame();
}
```

`DrawFrameTask::drawFrame()`（第 `72~87` 行）的精髓在于 **`postAndWait`**：

```cpp
int DrawFrameTask::drawFrame() {
    mSyncResult = SyncResult::OK;
    mSyncQueued = systemTime(SYSTEM_TIME_MONOTONIC);
    postAndWait();  // 投递到 RenderThread 并等待同步完成
    return mSyncResult;
}

void DrawFrameTask::postAndWait() {
    AutoMutex _lock(mLock);
    mRenderThread->queue().post([this]() { run(); });  // 投递 run() 到 RenderThread
    mSignal.wait(mLock);  // UI 线程在这里阻塞，等待同步完成
}
```

### 3.4 RenderThread 上的 DrawFrameTask::run()

第 `89~167` 行是整个渲染流程的核心调度：

```cpp
void DrawFrameTask::run() {
    // 第1步：同步帧状态（将 UI 线程的 DisplayList 同步到 RenderThread）
    canUnblockUiThread = syncFrameState(info);
    canDrawThisFrame = !info.out.skippedFrameReason.has_value();

    // 第2步：同步完成后释放 UI 线程（UI 线程可以继续处理下一帧）
    if (canUnblockUiThread) {
        unblockUiThread();
    }

    // 第3步：真正执行绘制
    if (CC_LIKELY(canDrawThisFrame)) {
        context->draw(solelyTextureViewUpdates);
    }
}
```

**这里有一个关键的设计**：UI 线程只需要等到 `syncFrameState` 完成就被释放了。真正耗时的 GPU 绘制（`context->draw`）是在 RenderThread 上异步进行的，UI 线程已经可以开始准备下一帧了。

### 3.5 CanvasContext::draw()：从 DisplayList 到 GPU 指令

`CanvasContext.cpp` 第 `572~644` 行：

```cpp
void CanvasContext::draw(bool solelyTextureViewUpdates) {
    // 计算脏区域
    mDamageAccumulator.finish(&dirty);

    // 获取当前帧的绘制目标
    Frame frame = getFrame();
    SkRect windowDirty = computeDirtyRect(frame, &dirty);

    // 交给渲染管线执行
    drawResult = mRenderPipeline->draw(
            frame, windowDirty, dirty, mLightGeometry, &mLayerUpdateQueue,
            mContentDrawBounds, mOpaque, mLightInfo, mRenderNodes, ...);
}
```

### 3.6 SkiaOpenGLPipeline::draw()：GPU 绑定与渲染

`SkiaOpenGLPipeline.cpp` 第 `116~192` 行是 OpenGL ES 后端的具体实现：

```cpp
IRenderPipeline::DrawResult SkiaOpenGLPipeline::draw(...) {
    // 第1步：配置 FrameBuffer — 确定绘制目标格式
    GrGLFramebufferInfo fboInfo;
    fboInfo.fFBOID = 0;  // FBO 0 就是默认的 Surface 缓冲区
    fboInfo.fFormat = GL_RGBA8;  // 对应 ARGB_8888

    // 第2步：用 GrBackendRenderTarget 包装 FBO，创建 SkSurface
    auto backendRT = GrBackendRenderTargets::MakeGL(frame.width(), frame.height(), ...);
    surface = SkSurfaces::WrapBackendRenderTarget(
            mRenderThread.getGrContext(), backendRT, getSurfaceOrigin(), colorType, ...);

    // 第3步：回放 DisplayList 到 SkSurface（GPU 绘制真正发生在这里）
    renderFrame(*layerUpdateQueue, dirty, renderNodes, opaque, contentDrawBounds,
                surface, preTransform);

    // 第4步：提交 GPU 命令
    skgpu::ganesh::FlushAndSubmit(surface);
}
```

### 3.7 renderFrame → renderFrameImpl：DisplayList 回放

`SkiaPipeline.cpp` 第 `383~407` 行：

```cpp
void SkiaPipeline::renderFrameImpl(const SkRect& clip,
        const std::vector<sp<RenderNode>>& nodes, bool opaque,
        const Rect& contentDrawBounds, SkCanvas* canvas, const SkMatrix& preTransform) {
    // 设置裁剪区域（只重绘脏区域）
    canvas->androidFramework_setDeviceClipRestriction(clipRestriction);
    canvas->concat(preTransform);

    if (1 == nodes.size()) {
        if (!nodes[0]->nothingToDraw()) {
            RenderNodeDrawable root(nodes[0].get(), canvas);
            root.draw(canvas);  // 递归回放所有 RenderNode 的 DisplayList
        }
    }
}
```

`root.draw(canvas)` 会递归遍历整棵 RenderNode 树，对每个节点调用 `DisplayListData::draw()`（第 `979` 行），而 `DisplayListData::draw()` 会遍历字节缓冲区中的所有 Op，依次调用每个 Op 的 `draw` 方法。

对于我们的 `DrawImage` Op，回放时执行的就是：
```cpp
void draw(SkCanvas* c, const SkMatrix&) const {
    c->drawImage(image.get(), x, y, sampling, &newPaint);
}
```

此时的 `SkCanvas` 已经绑定到 GPU 后端（GrDirectContext），这一行 `c->drawImage()` 最终会：

1. 检查 SkImage 是否已有 GPU 纹理缓存
2. 如果没有，把像素数据上传为 GPU 纹理（`Texture Upload`）
3. 生成 OpenGL/Vulkan 绘制命令：创建两个三角形组成的矩形，将纹理贴上去
4. 通过顶点着色器处理坐标变换（Matrix）
5. 通过片段着色器进行纹理采样、颜色混合

---

## 四、Hardware Bitmap：跳过纹理上传的终极优化

### 4.1 为什么需要 Hardware Bitmap

普通 Bitmap 的像素存在 CPU 内存中。每次绘制时，如果 GPU 纹理缓存失效（比如内存压力导致纹理被驱逐），就需要重新执行"CPU 内存 → GPU 显存"的拷贝。这个过程叫做 **Texture Upload**，是绘制大图时最主要的性能瓶颈之一。

### 4.2 Hardware Bitmap 的创建过程

`HardwareBitmapUploader.cpp` 第 `442~475` 行：

```cpp
sk_sp<Bitmap> HardwareBitmapUploader::allocateHardwareBitmap(const SkBitmap& sourceBitmap) {
    // 第1步：确定格式
    FormatInfo format = determineFormat(sourceBitmap, usingGL);
    SkBitmap bitmap = makeHwCompatible(format, sourceBitmap);

    // 第2步：分配 AHardwareBuffer — 这是 Android 的 GPU 共享缓冲区
    AHardwareBuffer_Desc desc = {
        .width = static_cast<uint32_t>(bitmap.width()),
        .height = static_cast<uint32_t>(bitmap.height()),
        .layers = 1,
        .format = format.bufferFormat,
        .usage = AHARDWAREBUFFER_USAGE_CPU_READ_NEVER    // CPU 不可读
               | AHARDWAREBUFFER_USAGE_CPU_WRITE_NEVER   // CPU 不可写
               | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE, // GPU 可采样
    };
    UniqueAHardwareBuffer ahb = allocateAHardwareBuffer(desc);

    // 第3步：通过 EGL 或 Vulkan 将像素上传到 AHardwareBuffer
    sUploader->uploadHardwareBitmap(bitmap, format, ahb.get());

    // 第4步：创建 Bitmap 对象，像素存在 AHardwareBuffer 中
    return Bitmap::createFrom(ahb.get(), bitmap.colorType(), bitmap.refColorSpace(), ...);
}
```

### 4.3 Hardware Bitmap 的构造函数

看回 `Bitmap.cpp` 第 `290~304` 行，Hardware Bitmap 和普通 Bitmap 的本质区别在于：

```cpp
Bitmap::Bitmap(AHardwareBuffer* buffer, ...)
        : SkPixelRef(info.width(), info.height(), nullptr, rowBytes)  // CPU 侧无像素！
        , mPixelStorageType(PixelStorageType::Hardware) {
    mPixelStorage.hardware.buffer = buffer;
    AHardwareBuffer_acquire(buffer);           // 增加 AHardwareBuffer 引用计数
    setImmutable();                            // 永远不可变
    mImage = SkImages::DeferredFromAHardwareBuffer(buffer, ...);  // 直接创建 GPU SkImage
}
```

**三个关键点：**
1. `pixels = nullptr`：CPU 侧没有像素数据，所以 `getPixel()`/`setPixel()` 都会报错
2. `setImmutable()`：Hardware Bitmap 创建后永远不可修改
3. `DeferredFromAHardwareBuffer`：直接从 AHardwareBuffer 创建 SkImage，绘制时 GPU 无需再做纹理上传

### 4.4 对比两种 Bitmap 的绘制开销

| 环节 | 普通 Bitmap (Heap) | Hardware Bitmap |
|---|---|---|
| 像素存储 | CPU Native Heap (`calloc`) | GPU AHardwareBuffer |
| `makeImage()` | 每次创建 PinnableRasterImage | 返回构造时缓存的 SkImage |
| GPU 绘制 | 需要 Texture Upload（首次或缓存失效时） | **零拷贝**，像素已在 GPU 内存 |
| `getPixel()` | 可用 | 抛异常 |
| 可变性 | 可变 | 不可变 |

---

## 五、完整调用链路总结

下面是一次 `canvas.drawBitmap()` 从 Java 到屏幕的完整调用链，带具体源码位置：

```
App 代码：canvas.drawBitmap(bitmap, x, y, paint)
    │
    ├─ [UI 线程] BaseCanvas.java:120
    │   └─ nDrawBitmap() → JNI
    │       └─ android_graphics_Canvas.cpp:513 — 密度适配
    │           └─ canvas->drawBitmap()
    │               └─ SkiaRecordingCanvas.cpp:250 — 创建 DrawImagePayload
    │                   ├─ Bitmap::makeImage() → Bitmap.cpp:405 — 生成 SkImage
    │                   └─ mRecorder.drawImage() → RecordingCanvas.cpp:880
    │                       └─ push<DrawImage>(...) — 序列化到 DisplayListData 字节流
    │
    ├─ [UI 线程] ThreadedRenderer.java:798
    │   └─ updateRootDisplayList() — 递归录制整棵 View 树的 DisplayList
    │       └─ mRootNode.beginRecording() / endRecording()
    │
    ├─ [UI→RenderThread] ThreadedRenderer.java:816
    │   └─ syncAndDrawFrame()
    │       └─ RenderProxy.cpp:181 → DrawFrameTask::drawFrame()
    │           └─ DrawFrameTask.cpp:82 — postAndWait()
    │               └─ mRenderThread->queue().post([this]() { run(); })
    │               └─ mSignal.wait() — UI 线程阻塞等待同步
    │
    ├─ [RenderThread] DrawFrameTask.cpp:89 — run()
    │   ├─ syncFrameState() — 同步 DisplayList 到 RenderThread
    │   ├─ unblockUiThread() — 释放 UI 线程
    │   └─ context->draw()
    │       └─ CanvasContext.cpp:572
    │           └─ mRenderPipeline->draw()
    │               └─ SkiaOpenGLPipeline.cpp:116
    │                   ├─ 创建 SkSurface（绑定到 FBO 0）
    │                   ├─ renderFrame() → SkiaPipeline.cpp:349
    │                   │   └─ renderFrameImpl() → :383
    │                   │       └─ RenderNodeDrawable::draw()
    │                   │           └─ DisplayListData::draw() → RecordingCanvas.cpp:979
    │                   │               └─ DrawImage::draw() — 回放
    │                   │                   └─ c->drawImage()
    │                   │                       └─ [Skia/GPU] 纹理上传 + 着色器执行
    │                   └─ FlushAndSubmit() — 提交 GPU 命令
    │
    └─ [SurfaceFlinger] 合成所有 Surface → 显示控制器 → 屏幕
```

---

## 六、几个值得注意的源码细节

### 6.1 DisplayListData 的字节流存储

`RecordingCanvas.h` 第 `181~183` 行：
```cpp
AutoTMalloc<uint8_t> fBytes;  // 字节缓冲区
size_t fUsed = 0;
size_t fReserved = 0;
```

所有绘制 Op（DrawImage、DrawRect、DrawPath 等）都被序列化到一个连续的 `uint8_t` 数组中，每个 Op 前面有一个 4 字节的 `DisplayListOp` 头（第 `65~68` 行），包含类型和跳转偏移。回放时通过 `map` 函数遍历这个字节流，根据类型分发到对应的 `draw` 函数。这种设计极大地减少了内存分配次数和缓存未命中。

### 6.2 Mutable Image 追踪

`SkiaRecordingCanvas.cpp` 第 `220~237` 行：
```cpp
void SkiaRecordingCanvas::handleMutableImages(Bitmap& bitmap, DrawImagePayload& payload) {
    if (!bitmap.isImmutable() && payload.image.get() && !payload.image->unique()) {
        mDisplayList->mMutableImages.push_back(payload.image.get());
    }
}
```

如果 Bitmap 是可变的，系统必须追踪它的 SkImage 引用。因为 DisplayList 可能在多帧之间被复用，如果 Bitmap 的像素被修改了，之前录制的 SkImage 必须失效重建。

### 6.3 Android 15 的 HDR Gainmap 支持

`DrawImagePayload` 中新增了 `gainmapImage` 和 `gainmapInfo` 字段。在 `DrawImage::draw()` 中（第 `365~376` 行），如果 Bitmap 带有 Gainmap，会调用 `DrawGainmapBitmap` 进行 HDR 增强渲染，这是 Android 14/15 新加的 Ultra HDR 特性。
