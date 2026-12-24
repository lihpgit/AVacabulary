# 02 · 与 Vehicle HAL 的通信（AIDL 版，Android 15）

> 本段由 Fable 5.2 产出（2026-11-13）。路径相对 `/Volumes/MYSSD/androidsource/android15/`。
> 简写约定：
> - `Car/` = `packages/services/Car/`
> - `svc/` = `packages/services/Car/service/src/com/android/car/`
> - `lib/` = `packages/services/Car/car-lib/src/`
> - `vaidl/` = `hardware/interfaces/automotive/vehicle/aidl/android/hardware/automotive/vehicle/`
> - `vprop/` = `hardware/interfaces/automotive/vehicle/aidl_property/android/hardware/automotive/vehicle/`
> - `vimpl/` = `hardware/interfaces/automotive/vehicle/aidl/impl/`
>
> 验证方式：grep 定位 + sed 读区间；**未编译、未上机**。feature flag 在这棵树里的实际取值没查，凡是依赖 flag 的结论都单独标了。

---

## 0. 先纠正规格里的 5 个前提

| 规格原文 | 源码事实 | 依据 |
|---|---|---|
| `setIntProperty(HVAC_TEMPERATURE_SET, areaId, 24)` | **这个调用会抛 `IllegalArgumentException`**。HVAC_TEMPERATURE_SET 是 FLOAT，CarPropertyService 会校验 `valueToSet.getClass().equals(config.getPropertyType())`。应该用 `setFloatProperty(..., 24f)`。 | `vprop/VehicleProperty.aidl:984-985`；`svc/CarPropertyService.java:1236-1241` |
| 位域顺序 "group / type / area / unique id" | 从高位到低位是 **group(4bit) / area(4bit) / type(8bit) / id(16bit)** | 三个 MASK：`vprop/VehiclePropertyGroup.aidl:61`、`VehicleArea.aidl:58`、`VehiclePropertyType.aidl:62` |
| 回调注册表"是不是 RemoteCallbackList" | 不是。是 `ArrayMap<IBinder, CarPropertyServiceClient>`，每个 client 自己 `linkToDeath` | `svc/CarPropertyService.java:175`；`svc/property/CarPropertyServiceClient.java:57, 134` |
| "预期没有去重/滤波" | 不成立。V3 接口有 VUR（值不变不发）和 resolution（按精度取整），VHAL 和 CarService 两层都实现了。真正没有的是**防抖和信号滤波** | 见 §3.5 |
| 我在规格 v2 里写"VUR 是 Android 14 引入" | 错。VUR 和 resolution 是 VHAL AIDL **V3** 才加的字段，V2 没有 | `aidl_api/.../2` 和 `3` 的 diff，见 §4.1 |

---

## 1. 口述版

- **属性模型**：VHAL AIDL 的核心是"属性"。每个车辆信号是一个 32 位 propId，高位编码了 group、area、type；再配一个 areaId 表示分区。上层只有 get、set、subscribe 三个动作。
- **调用风格**：`IVehicle` 的 `getValues` / `setValues` 都是**异步风格**，请求带 requestId，结果通过 oneway 的 `IVehicleCallback` 回来。Java 侧的 `AidlVehicleStub` 用 `AndroidFuture` 等结果，默认最多等 10 秒，这样把异步变成了同步。
- **Java 分层**：一共五层，`CarPropertyService` 管鉴权、校验和多客户端；`PropertyHalService` 管 propId 映射和类型转换；`VehicleHal` 管路由和重试；`VehicleStub` 屏蔽 AIDL / HIDL 差异。一次 set 跨三个进程：应用、`com.android.car`、VHAL。
- **订阅合并**：同一个 (propId, areaId) 上多个客户端的订阅，按"最大 rate、最小 resolution、全员开 VUR 才开 VUR"合并成一份发给 VHAL。事件回来后，CarService 再按每个客户端自己的 rate 降采样。
- **车厂适配点**：参考实现里 `DefaultVehicleHal` 管 Binder、订阅、超时；车厂只需实现 `IVehicleHardware` 对接总线。原生还提供了 `GRPCVehicleHardware`，用于车辆数据在另一个 VM 的场景。

---

## 2. 心智模型

VHAL 要解决的问题是：把各家车厂千差万别的总线信号，收敛成一张**带类型、带分区、带读写属性和变化模式的属性表**。Android 侧不关心信号从 CAN 来还是从以太网来，只对属性表做 get / set / subscribe。

这样一来，"解析"（原始帧到语义值）被压在 VHAL 进程里，CarService 拿到的已经是带类型的值。这和你的方案相反：你的 native 层透传原始帧，解析在 Java 的 car service 里做。

```
 应用进程                  com.android.car (Java)                         VHAL 进程 (C++, vendor)
┌──────────────┐  Binder  ┌───────────────────────────────────────┐  Binder ┌──────────────────────────────┐
│CarProperty   │ ───────► │CarPropertyService   鉴权/校验/多客户端  │         │DefaultVehicleHal (BnVehicle)  │
│Manager       │ ICarProp │   │                                    │         │  订阅表/请求池/LargeParcelable│
│  │ 进程内合并 │          │PropertyHalService   propId 映射/类型转换│         │   │ IVehicleHardware (C++ 接口)│
│  ▼           │ ◄─oneway─│   │                                    │         │   ▼                           │
│Callback      │ ICarProp │VehicleHal           路由到 HalService   │ ──────► │FakeVehicleHardware / 车厂实现  │
│Controller    │ EventLsnr│   │                 TRY_AGAIN 重试      │ IVehicle│  或 GRPCVehicleHardware ──gRPC─► 另一个 VM
└──────────────┘          │VehicleStub → AidlVehicleStub           │ ◄oneway─│                               │
                          │                 Future 异步转同步       │ IVehicle│                               │
                          └───────────────────────────────────────┘ Callback└──────────────────────────────┘
```

---

## 3. 机制流程

### 3.1 下行 set（以 `setFloatProperty(HVAC_TEMPERATURE_SET, areaId, 24f)` 为例）

| # | 跳 | 进程 / 线程 | 方式 | 源码 |
|---|---|---|---|---|
| 1 | `CarPropertyManager.setFloatProperty` → `setProperty(Float.class, ...)` | 应用 / 调用线程 | 进程内 | `lib/android/car/hardware/property/CarPropertyManager.java:2743-2760` |
| 2 | `runSyncOperation { mService.setProperty(CarPropertyValue, listener) }`。CarService 返回 `SYNC_OP_LIMIT_TRY_AGAIN` 时 sleep 10ms 重试，最多 10 次 | 应用 → com.android.car | **Binder 同步** `ICarProperty` | `:97-98, 2373-2395`；`lib/android/car/hardware/property/ICarProperty.aidl:44` |
| 3 | `CarPropertyService.setProperty` → `validateSetParameters`：config 存在、areaId 支持、可写、**写权限**、类型匹配、min/max 范围 | com.android.car / binder 线程 | 进程内 | `svc/CarPropertyService.java:847-851, 1206-1260` |
| 4 | `runSyncOperationCheckLimit`：并发同步 get/set 超过 **16** 个直接抛 TRY_AGAIN | 同上 | 进程内 | `:108, 750-779` |
| 5 | `PropertyHalService.setProperty`：`CarPropertyValue` → `HalPropValue`（mgrPropId → halPropId） | 同上 | 进程内 | `svc/hal/PropertyHalService.java:1220-1229` |
| 6 | `VehicleHal.set` → `setValueWithRetry` → `invokeRetriable`：VHAL 返回 `TRY_AGAIN` 或抛 `RemoteException` 时，每 **100ms** 重试，总时长上限 **2000ms** | 同上 | 进程内 | `svc/hal/VehicleHal.java:98, 100, 460-466, 1132-1135, 1693-1699` |
| 7 | `AidlVehicleStub.set` → `getOrSetSync`：分配 vhalRequestId，把 `AndroidFuture` 放进 pending 池 | 同上 | 进程内 | `svc/AidlVehicleStub.java:329-332, 975-985` |
| 8 | 请求先过 `LargeParcelable.toLargeParcelable`，再调 `IVehicle.setValues(callback, requests)`。调用本身很快返回，只表示"已受理" | com.android.car → VHAL | **Binder 同步**（NDK AIDL，C++） | `svc/AidlVehicleStub.java:857`；`vaidl/IVehicle.aidl:155` |
| 9 | `DefaultVehicleHal::setValues`：反序列化 → 查重 → 校验 → 加入超时池（30s）→ `mVehicleHardware->setValues(resultCallback, requests)` | VHAL / binder 线程 | 进程内 | `vimpl/vhal/src/DefaultVehicleHal.cpp:578-672`；`vimpl/vhal/include/DefaultVehicleHal.h:122` |
| 10 | `FakeVehicleHardware::setValues` 把请求排进 pending 队列 → `setValue` → `VehiclePropertyStore::writeValue(..., EventMode::ON_VALUE_CHANGE)`。**参考实现到此为止**：值只写进内存里的 property store，没有真实总线 | VHAL / 请求处理线程 | 进程内 | `vimpl/fake_impl/hardware/src/FakeVehicleHardware.cpp:1203-1214, 1220-1240` |
| 11 | 结果回调 → `IVehicleCallback.onSetValues(results)` | VHAL → com.android.car | **Binder oneway** | `vaidl/IVehicleCallback.aidl:61` |
| 12 | `GetSetValuesCallback.onSetValues` → `completePendingSyncRequestLocked` → `future.complete()`，第 7 步的线程醒来 | com.android.car / **另一个** binder 线程 | 进程内 | `svc/AidlVehicleStub.java:720-733, 760-775` |
| 13 | 第 7 步的 `resultFuture.get(mSyncOpTimeoutInMs)` 返回；超时（默认 **10s**）抛 `ServiceSpecificException(INTERNAL_ERROR)` | com.android.car | — | `svc/AidlVehicleStub.java:94, 115, 995-1007` |
| 14 | 逐层返回到应用；CarPropertyService 记下"这个 client set 过这个 (prop, area)"，用于之后回送 set error | → 应用 | Binder 返回 | `svc/CarPropertyService.java:858-876` |

**你要的 AAOS Q1 答案**：一次 HVAC set 跨 **3 个进程**（应用 → `com.android.car` → VHAL）。下行是 2 次同步 Binder 调用，结果回来是 1 次 oneway Binder（VHAL → CarService）。应用 → CarService 这一跳是真同步，Binder 线程一直挂着等。

**同步 set 成功的含义**：只表示 VHAL 受理了请求，不保证车上真的生效。真失败时走另一条路：VHAL 调 `onPropertySetError`（`vaidl/IVehicleCallback.aidl:98`），CarService 从 `mSetOpClientByAreaIdByPropId` 里取**最后一个** set 过这个 (prop, area) 的 client，只把 error 事件回给它（`svc/CarPropertyService.java:975-998`）。

### 3.2 同步 get

`CarPropertyManager.getProperty`（`CarPropertyManager.java:2610, 2631-2632`）之后的链路和 set 几乎一样，差别有两点：

- `PropertyHalService.getProperty` 对 **STATIC 的系统属性**有缓存，命中就不走 VHAL（`svc/hal/PropertyHalService.java:1136-1148, 1154-1158`）。
- `IVehicle.getValues(callback, requests)` 同样是"调用立即返回 + oneway `onGetValues` 回结果"（`vaidl/IVehicle.aidl:109`；`vaidl/IVehicleCallback.aidl:46`）。Java 侧同样靠 `AndroidFuture.get(10s)` 转同步。

### 3.3 Android 14+ 的 async API

- `getPropertiesAsync` / `setPropertiesAsync`（`CarPropertyManager.java:3070, 3189`；`ICarProperty.aidl:55, 69`）：应用到 CarService 这一跳也变成异步，不再占用 CarService 的 binder 线程去等 VHAL。默认超时 `ASYNC_GET_DEFAULT_TIMEOUT_MS = 10_000`（`:106`）。
- **async set 的成功语义更强**。`SetPropertyRequest` 的 `mWaitForPropertyUpdate` 默认 true（`CarPropertyManager.java:372, 442`）。此时 PropertyHalService 会做三件事：先发一个 get 取初值，内部临时订阅该属性，等属性值真的变成目标值才回 success（`svc/hal/PropertyHalService.java:567-571, 712-740, 1528-1540`）。同步 set 没有这个语义。

### 3.4 上行订阅

**注册方向（下行）**

| # | 跳 | 进程 | 源码 |
|---|---|---|---|
| 1 | `registerCallback(cb, propId, rateHz)` 或 `subscribePropertyEvents(List<Subscription>, executor, cb)`。前者把 rate 钳到 0–100 后转成 `CarSubscription` | 应用 | `CarPropertyManager.java:1156, 1176-1195, 1463` |
| 2 | **应用进程内先合并一次**：同一个 `CarPropertyManager` 下多个 callback 的订阅，由进程内 `SubscriptionManager` 算 diff，有变化才调 `mService.registerListener(options, mCarPropertyEventToService)`。每个 Manager 对 CarService 只暴露一个 listener binder | 应用 → CarService，Binder 同步 | `:138, 1539-1541, 1646-1701` |
| 3 | `CarPropertyService.registerListener`：sanitize → `getOrCreateClientForBinderLocked` → `stageNewOptions` → `applyStagedChangesLocked` → `commit` | com.android.car | `svc/CarPropertyService.java:422-466` |
| 4 | sanitize 的规则：非 CONTINUOUS 属性 rate 强制为 0（ON_CHANGE）；CONTINUOUS 属性钳到 config 的 `[minSampleRate, maxSampleRate]`；resolution 必须是 10 的整数次幂 | 同上 | `lib/com/android/car/internal/property/InputSanitizationUtils.java:53-65, 72-93` |
| 5 | `applyStagedChangesLocked`：`diffBetweenCurrentAndStage` 过滤掉"已经以相同或更高 rate 订阅过"的项，剩下的才下发给 `PropertyHalService.subscribeProperty` | 同上 | `svc/CarPropertyService.java:525-548` |
| 6 | `PropertyHalService` 再合并一次：CarPropertyService 的订阅和 async set 的内部临时订阅合在一起 → `VehicleHal.subscribeProperty` | 同上 | `svc/hal/PropertyHalService.java:424, 1237-1258, 1455-1482` |
| 7 | `VehicleHal.subscribeProperty` 把 `HalSubscribeOptions` 转成 `SubscribeOptions[]`，调 `mSubscriptionClient.subscribe` → `IVehicle.subscribe(callback, options, maxSharedMemoryFileCount=2)` | com.android.car → VHAL，Binder 同步 | `svc/hal/VehicleHal.java:662-690`；`svc/AidlVehicleStub.java:642-645`；`vaidl/IVehicle.aidl:227` |
| 8 | `DefaultVehicleHal::subscribe` 把选项分成 ON_CHANGE 和 CONTINUOUS 两组，交给 C++ 的 `SubscriptionManager`。后者再合并一次所有 VHAL 客户端，然后调 `IVehicleHardware::subscribe / updateSampleRate` | VHAL | `vimpl/vhal/src/DefaultVehicleHal.cpp:898-948`；`vimpl/vhal/src/SubscriptionManager.cpp:155-172, 214-255` |

**事件方向（上行）**

| # | 跳 | 进程 / 线程 | 方式 | 源码 |
|---|---|---|---|---|
| 1 | 硬件层产生值变化 → `IVehicleHardware` 的 `PropertyChangeCallback` | VHAL | 进程内 | `vimpl/vhal/src/DefaultVehicleHal.cpp:138` |
| 2 | 可选的批处理窗口 `getPropertyOnChangeEventBatchingWindow()`，默认 0 即不批 | VHAL | 进程内 | `:123-133`；`vimpl/hardware/include/IVehicleHardware.h:136-138` |
| 3 | `SubscriptionManager::getSubscribedClients`：按 (propId, areaId) 找订阅的 callback，按各 client 的 resolution 取整，必要时做 VUR 过滤 | VHAL | 进程内 | `vimpl/vhal/src/SubscriptionManager.cpp:423-458` |
| 4 | `IVehicleCallback.onPropertyEvent(VehiclePropValues, sharedMemoryFileCount)` | VHAL → com.android.car | **Binder oneway** | `vaidl/IVehicleCallback.aidl:86` |
| 5 | `AidlSubscriptionClient.onPropertyEvent`：`LargeParcelable.reconstructStableAIDLParcelable` → 转 `HalPropValue` → `VehicleHal.onPropertyEvent` → **post 到 VehicleHal 的 Handler 线程** | com.android.car / binder 线程 → handler 线程 | 进程内 | `svc/AidlVehicleStub.java:617-627`；`svc/hal/VehicleHal.java:1210-1212` |
| 6 | `handleOnPropertyEvent`：查 `mPropertyHandlers`（propId → HalService）分桶，对每个 HalService 调一次 `onHalEvents(list)` | handler 线程 | 进程内 | `svc/hal/VehicleHal.java:357-383` |
| 7 | `PropertyHalService.onHalEvents`：`HalPropValue` → `CarPropertyValue` → `CarPropertyEvent`；顺带检查有没有 async set 在等这个值 | 同上 | 进程内 | `svc/hal/PropertyHalService.java:1498-1553` |
| 8 | `CarPropertyService.onPropertyChange`：按 (propId, areaId) 从 `mSubscriptionManager.getClients` 找 client，为每个 client 攒一个事件 list。**出锁之后**再调 `client.onEvent(list)` | 同上 | 进程内 | `svc/CarPropertyService.java:930-972` |
| 9 | `CarPropertyServiceClient.onEvent`：**按 client 过滤**（rate 降采样、VUR、resolution），有剩余才 `mListener.onEvent(events)` | com.android.car → 应用 | **Binder oneway** | `svc/property/CarPropertyServiceClient.java:165-200`；`lib/android/car/hardware/property/ICarPropertyEventListener.aidl:26` |
| 10 | 应用侧 `CarPropertyEventListenerToService.onEvent` → `handleEvents` → 按 propId 找 `CarPropertyEventCallbackController` 集合，每个 callback **再过滤一次**，然后投到 callback 的 executor | 应用 | 进程内 | `CarPropertyManager.java:1610-1622, 3267-3300` |

**多客户端合并规则（四层都是同一套思路）**

```java
// lib/com/android/car/internal/property/SubscriptionManager.java:167-173
// We use the max update rate, min required resolution, and only enable VUR if all clients enable.
RateInfo getCombinedRateInfo() {
    return new RateInfo(getMaxUpdateRateHz(), isVariableUpdateRateEnabledForAllClients(),
            getMinRequiredResolution());
}
```

- 数据结构：`PairSparseArray<RateInfoForClients>`，即 (propId, areaId) → {client → RateInfo}，内部用 `TreeSet<Float>` 维护 rate 和 resolution 的极值（`SubscriptionManager.java:117-127, 260-262`）。
- 有 current 和 staged 两份状态。流程是 `stageNewOptions` → `diffBetweenCurrentAndStage` → 下发，成功就 `commit`，失败就 `dropCommit`（`:41` 的类注释；`svc/CarPropertyService.java:453-466`）。这是一个小型的两阶段提交，保证本地订阅状态和 VHAL 一致。
- 这同一个类被三处复用：应用进程内（`CarPropertyManager.java:138`）、CarPropertyService（`svc/CarPropertyService.java:177`）、PropertyHalService（`svc/hal/PropertyHalService.java:424`）。VHAL 的 C++ `SubscriptionManager` / `ContSubConfigs` 是第四处，规则相同（`vimpl/vhal/src/SubscriptionManager.cpp:95-117, 214-222`）。

### 3.5 采样率、去重、滤波分别在哪层

| 机制 | VHAL 参考实现 | CarService | 应用进程（car-lib） |
|---|---|---|---|
| **CONTINUOUS 按 rate 定时发** | ✅ `FakeVehicleHardware::registerRefreshLocked`：interval = 1e9 / sampleRateHz，注册到 `RecurrentTimer`，定时刷新时间戳并触发事件。相同 interval 的属性共用一个 timer 回调（`FakeVehicleHardware.cpp:2340-2369, 2389-2419`） | 不产生事件，只过滤 | 不产生事件，只过滤 |
| **多客户端 rate 合并（取最大）** | ✅ `updateContSubConfigsLocked` → `updateSampleRate(prop, area, maxRate)`（`SubscriptionManager.cpp:214-255`） | ✅ 两层：CarPropertyService + PropertyHalService | ✅ 一层 |
| **慢客户端降采样** | ❌ 按合并后的最大 rate 发 | ✅ `ContCarPropertyEventTracker.hasUpdate`：事件时间戳小于 `mNextUpdateTimeNanos` 就丢；周期 = (1/rate) × **0.95**（`lib/com/android/car/internal/property/ContCarPropertyEventTracker.java:35, 57-58, 126-135`） | ✅ 同一个类，按 callback 再做一次 |
| **ON_CHANGE 值不变不发** | ✅ `VehiclePropertyStore::writeValue` 默认 `EventMode::ON_VALUE_CHANGE`，忽略时间戳后值相同就不触发回调。事件型属性（如 HW_KEY_INPUT）用 `ALWAYS`（`vimpl/utils/common/include/VehiclePropertyStore.h:49-73`；`FakeVehicleHardware.cpp:1237-1240`） | ❌ **不做值去重**，`OnChangeCarPropertyEventTracker` 只丢时间戳倒退的乱序事件（`lib/.../OnChangeCarPropertyEventTracker.java:49-60`） | 同左 |
| **VUR（CONTINUOUS 值不变不发）** | ✅ 硬件层支持且所有 client 都开时，用 `ON_VALUE_CHANGE` 模式刷新（`FakeVehicleHardware.cpp:2410-2414`）。只有部分 client 开时，由 `SubscriptionManager::isValueUpdatedLocked` 按 client 过滤（`SubscriptionManager.cpp:394-420, 440-452`） | ✅ `hasUpdate` 里：`mEnableVur` 且 status 和 value 都没变就丢（`ContCarPropertyEventTracker.java:140-148`） | ✅ 同一个类 |
| **resolution（精度取整）** | ✅ `sanitizeByResolution`（`SubscriptionManager.cpp:444`） | ✅ `round(value / resolution) * resolution`（`ContCarPropertyEventTracker.java:73-83`） | ✅ |
| **防抖、低通、信号有效性滤波** | ❌ 没有 | ❌ 没有 | ❌ 没有 |

结论：原生管"频率"和"重复值"，不管"信号质量"。防抖和滤波属于 `IVehicleHardware` 实现方（车厂 / Tier1）的职责。

VUR 的默认值要注意：
- 新 API `Subscription.Builder` 默认 `mVariableUpdateRateEnabled = true`（`lib/android/car/hardware/property/Subscription.java:155`）。
- 旧 API `registerCallback` 构造 `CarSubscription` 时没设这个字段，按 Java 字段默认值是 false（`CarPropertyManager.java:1188-1195`）。
- 另外还受 feature flag `variable_update_rate` 和 `subscription_with_resolution` 控制（`Car/aconfig/*.aconfig`；`InputSanitizationUtils.java:74, 105`）。这棵树里 flag 的实际取值我没查 ⚠️。

### 3.6 VHAL 死亡

01 段已确认：`CarServiceImpl` 对 VHAL `linkToDeath`，死亡回调直接 `Process.killProcess(myPid())`（`svc/CarServiceImpl.java:80, 124-140`）。**没有重连，也没有重订阅**，靠 CarService 进程重启后重新握手、重新订阅。

另外两个相关机制：
- 单次请求级别的容错在 `VehicleHal.Retrier`：`TRY_AGAIN` 和 `RemoteException` 会在 2s 内重试（`svc/hal/VehicleHal.java:1693-1699`）。
- VHAL 每 **3s** 调一次 `IVehicleHardware::checkHealth()`，健康就发一个 `VHAL_HEARTBEAT` 属性事件（`vimpl/vhal/include/DefaultVehicleHal.h:124`；`vimpl/vhal/src/DefaultVehicleHal.cpp:1007-1016`）。〔04 段已核实，原先的记忆有误〕消费方是 **native carwatchdogd**（不是 Java CarWatchdogService）。它订阅这个属性，默认超过 3s 没更新就杀掉 VHAL 进程，进而触发 CarService 自杀重启（`Car/cpp/watchdog/server/src/WatchdogProcessService.cpp:1294-1331`），详见 04 段 3.3。

---

## 4. 源码细节

### 4.1 接口面与版本

`IVehicle`（`vaidl/IVehicle.aidl`）共 7 个方法：

| 方法 | 行 | 说明 |
|---|---|---|
| `VehiclePropConfigs getAllPropConfigs()` | :42 | 同步返回全部配置（可能走共享内存） |
| `VehiclePropConfigs getPropConfigs(in int[] props)` | :57 | |
| `void getValues(IVehicleCallback, in GetValueRequests)` | :109 | 结果走 `onGetValues` |
| `void setValues(IVehicleCallback, in SetValueRequests)` | :155 | 结果走 `onSetValues` |
| `void subscribe(in IVehicleCallback, in SubscribeOptions[], int maxSharedMemoryFileCount)` | :227 | |
| `void unsubscribe(in IVehicleCallback, in int[] propIds)` | :244 | |
| `void returnSharedMemory(in IVehicleCallback, long sharedMemoryId)` | :262 | |

`IVehicleCallback`（`vaidl/IVehicleCallback.aidl`）的 4 个方法**全是 oneway**：`onGetValues` :46、`onSetValues` :61、`onPropertyEvent` :86、`onPropertySetError` :98。

关键 parcelable：
- `VehiclePropValue`：`timestamp` :32、`areaId` :38、`prop` :41、`status` :44、`RawPropValues value` :46（int32Values / floatValues / int64Values / byteValues / stringValue）。
- `VehiclePropConfig`：`prop`、`access`、`changeMode` :83（STATIC / ON_CHANGE / CONTINUOUS）、`areaConfigs` :106、`configArray`、`configString`、`minSampleRate` :121、`maxSampleRate` :127。
- `SubscribeOptions`：`propId`、`areaIds` :32、`sampleRate` :42、`resolution` :52、`enableVariableUpdateRate` :67。
- `GetValueRequest { long requestId; VehiclePropValue prop; }`；批量容器 `GetValueRequests { payloads[]; @nullable ParcelFileDescriptor sharedMemoryFd; }`。

**版本差异**（对 `hardware/interfaces/automotive/vehicle/aidl/aidl_api/android.hardware.automotive.vehicle/{1,2,3}` 做 diff 得出）：

| 版本 | 新增 |
|---|---|
| V1 → V2 | `VehicleAreaConfig.supportedEnumValues`；`VehiclePropertyStatus` 增加 `NOT_AVAILABLE_DISABLED / SPEED_LOW / SPEED_HIGH / POOR_VISIBILITY / SAFETY`；各 parcelable 加 `@RustDerive` |
| V2 → V3 | `SubscribeOptions.resolution`、`SubscribeOptions.enableVariableUpdateRate`；`VehicleAreaConfig.access`（**area 级读写属性**）、`VehicleAreaConfig.supportVariableUpdateRate` |

Android 15 用的是 V3：`current` 与 `3` 目录除 `.hash` 外无差异；参考实现的 VINTF 声明 `<version>3</version>`，二进制名为 `android.hardware.automotive.vehicle@V3-default-service`（`vimpl/vhal/vhal-default-service.xml`、`.rc`）。

### 4.2 属性 ID 位域

```
 31    28 27    24 23         16 15                    0
┌────────┬────────┬─────────────┬───────────────────────┐
│ group  │  area  │    type     │       unique id       │
│ 0xF... │ 0x0F.. │  0x00FF....  │        0x....FFFF     │
└────────┴────────┴─────────────┴───────────────────────┘
group: SYSTEM=0x1 / VENDOR=0x2 / BACKPORTED=0x3              vprop/VehiclePropertyGroup.aidl:25,30,56
area : GLOBAL=0x1 / WINDOW=0x3 / MIRROR=0x4 / SEAT=0x5 / DOOR=0x6 / WHEEL=0x7 / VENDOR=0x8   vprop/VehicleArea.aidl:41-56
type : STRING=0x10 BOOLEAN=0x20 INT32=0x40 INT32_VEC=0x41 INT64=0x50 FLOAT=0x60 FLOAT_VEC=0x61 BYTES=0x70 MIXED=0xe0   vprop/VehiclePropertyType.aidl:27-60
```

| 属性 | 源码定义 | 十六进制 | group | area | type | id |
|---|---|---|---|---|---|---|
| `HVAC_TEMPERATURE_SET` | `0x0503 + 0x10000000 + 0x05000000 + 0x00600000`（`vprop/VehicleProperty.aidl:984-985`） | `0x15600503` | SYSTEM | SEAT | FLOAT | 0x0503 |
| `PERF_VEHICLE_SPEED` | `0x0207 + 0x10000000 + 0x01000000 + 0x00600000`（`:258-259`） | `0x11600207` | SYSTEM | GLOBAL | FLOAT | 0x0207 |
| `GEAR_SELECTION` | `0x0400 + 0x10000000 + 0x01000000 + 0x00400000`（`:621-622`） | `0x11400400` | SYSTEM | GLOBAL | INT32 | 0x0400 |

（十六进制值是我按源码里的加法式算的，没有跑代码验证。）

**areaId**：
- propId 里的 area 段只说明"这个属性按什么维度分区"，具体哪个分区由 areaId 给出。
- GLOBAL 属性的 areaId 固定为 0。
- SEAT 属性的 areaId 是 `VehicleAreaSeat` 的位掩码，例如 `ROW_1_LEFT = 0x0001`、`ROW_1_RIGHT = 0x0004`、`ROW_2_LEFT = 0x0010`（`vprop/VehicleAreaSeat.aidl:26-29`）。
- 一个 areaId 可以是多个座位位的或，表示这些座位共用一个温区。具体怎么分区由 VHAL 在 `VehiclePropConfig.areaConfigs[]` 里声明。
- 一个值由 **(propId, areaId)** 唯一确定，订阅表和缓存都以这对值作 key。

### 4.3 Java 侧五层职责

| 层 | 文件 | 一句话职责 |
|---|---|---|
| `CarPropertyManager` | `lib/android/car/hardware/property/CarPropertyManager.java` | 应用侧 API；进程内合并订阅、按 callback 过滤；同步调用的限流重试 |
| `CarPropertyService` | `svc/CarPropertyService.java` | `ICarProperty` 的 Binder 实现；**鉴权**、参数校验、client 管理、多客户端订阅合并和分发、同步操作并发上限 16 |
| `PropertyHalService` | `svc/hal/PropertyHalService.java` | `HalServiceBase` 子类；mgrPropId 和 halPropId 互转、`CarPropertyValue` 和 `HalPropValue` 互转；STATIC 属性缓存；async 请求的超时、重试、等值更新 |
| `VehicleHal` | `svc/hal/VehicleHal.java` | 持有全部 propConfig；propId → HalService 路由；TRY_AGAIN 重试；事件切到自己的 Handler 线程再分发 |
| `VehicleStub` → `AidlVehicleStub` / `HidlVehicleStub` | `svc/VehicleStub.java`、`svc/AidlVehicleStub.java` | 屏蔽 AIDL / HIDL 差异；requestId 与 Future 的配对（异步转同步）；LargeParcelable 编解码 |

### 4.4 异步转同步的核心

```java
// svc/AidlVehicleStub.java:982-997（节选）
long vhalRequestId = mRequestId.getAndIncrement();
AndroidFuture<VhalResultType> resultFuture = pendingSyncRequestPool.addRequest(vhalRequestId);
requestsHandler.allocateVhalRequestSize(1);
requestsHandler.addVhalRequest(vhalRequestId, requestedPropValue);
requestsHandler.sendRequestsToVhal(mAidlVehicle, mGetSetValuesCallback);
...
VhalResultType result = resultFuture.get(mSyncOpTimeoutInMs, TimeUnit.MILLISECONDS);
```

线程模型：
- 应用线程阻塞在 Binder 上。
- CarService 的 binder 线程 A 阻塞在 `Future.get`，最长 10s。
- VHAL 的结果从 CarService 的 binder 线程 B 进来，执行 `complete`。

所以每个进行中的同步 get/set 至少占 CarService 一个 binder 线程。这就是 `SYNC_GET_SET_PROPERTY_OP_LIMIT = 16` 的来由：CarService 的 binder 线程上限是 31（见 01 段），留一半给回调和其他服务。

超时有三层，由内到外：
- VHAL 内部 pending 请求池：30s（`DefaultVehicleHal.h:122`）。
- `AidlVehicleStub` 的 Future：10s（`AidlVehicleStub.java:94`）。
- `VehicleHal.Retrier` 的重试窗口：2s（`VehicleHal.java:98`）。

### 4.5 LargeParcelable 与 returnSharedMemory

- **解决的问题**：Binder 单次事务的缓冲区有限，`getAllPropConfigs` 返回几百个配置、批量 get/set、大 payload 事件都可能超限。
- **做法**：parcelable 序列化后超过 `MAX_DIRECT_PAYLOAD_SIZE = 4096` 字节时，把内容写进一块 `SharedMemory`（ashmem），Binder 里只传一个 `sharedMemoryFd` 和空 payload；对端发现 fd 非空就从共享内存反序列化（`lib/com/android/car/internal/LargeParcelableBase.java:52`；`lib/com/android/car/internal/LargeParcelable.java:173-230, 252-290`）。
- **用在哪**：`getAllPropConfigs` 的返回（`svc/AidlVehicleStub.java:269-270`）、get/set 的请求（`:811, 857`）和结果（`:666, 676`）、`onPropertyEvent`（`:620`）。
- **returnSharedMemory**：接口设计是 VHAL 给事件用的共享内存做池化，client 用完归还，每个 client 最多 3 个（`vaidl/IVehicle.aidl:31, 246-262`）。但**参考实现是空的**：`DefaultVehicleHal::returnSharedMemory` 直接返回 ok 并带一个 TODO；`subscribe` 的 `maxSharedMemoryFileCount` 参数标了 `[[maybe_unused]]`（`vimpl/vhal/src/DefaultVehicleHal.cpp:900-901, 959-962`）。

### 4.6 参考 VHAL 的结构（车厂的适配点在哪）

```
vimpl/vhal/src/VehicleService.cpp:31-51        main()：binder 线程池 4；new FakeVehicleHardware；
                                               new DefaultVehicleHal(hardware)；addService("...IVehicle/default")
vimpl/vhal/         DefaultVehicleHal          BnVehicle 实现：LargeParcelable、请求查重和超时、订阅管理、
                                               client 死亡清理、心跳。车厂一般不改
vimpl/hardware/include/IVehicleHardware.h:56   ★ 车厂适配接口（纯 C++，不涉及 Binder）
vimpl/fake_impl/    FakeVehicleHardware        内存 property store + JSON 默认配置的假实现
vimpl/default_config/                          默认属性配置（JSON）
vimpl/grpc/         GRPCVehicleHardware        IVehicleHardware 的另一种实现：把调用转成 gRPC 发给另一个 VM
                    GRPCVehicleProxyServer     对端 server：包住一个真正的 IVehicleHardware
```

`IVehicleHardware` 的方法（`IVehicleHardware.h`）：

| 方法 | 行 | 说明 |
|---|---|---|
| `getAllPropertyConfigs()` | :66 | |
| `setValues(callback, requests)` / `getValues(callback, requests)` | :94 / :101 | 异步，结果走 callback |
| `checkHealth()` | :110 | |
| `registerOnPropertyChangeEvent` / `registerOnPropertySetErrorEvent` | :114 / :119 | 上行事件入口 |
| `getPropertyOnChangeEventBatchingWindow()` | :136 | 可选，默认 0 |
| `subscribe(options)` / `unsubscribe(propId, areaId)` | :203 / :208 | 可选 |
| `updateSampleRate(propId, areaId, rate)` | :238 | 可选；注释说明如果实现方始终按 maxSampleRate 轮询，可以做成 no-op（`:225-237`） |

**GRPC VHAL**：
- 接口头注释原话："For virtualized VHAL, GrpcVehicleHardware would communicate with a VehicleHardware implementation in another VM through GRPC"（`IVehicleHardware.h:53-55`）。
- proto 服务 `VehicleServer` 定义了 `GetAllPropertyConfig`、`SetValues`、`GetValues`、`UpdateSampleRate`、`CheckHealth`、`Dump`、`Subscribe`、`Unsubscribe`，外加一个 **server-streaming 的 `StartPropertyValuesStream`** 负责上行事件（`vimpl/grpc/proto/VehicleServer.proto:31-48`）。
- 上行的实现：`mValuePollingThread` 跑 `ValuePollingLoop`，循环 `pollValue()` 读流；流断了回到循环顶端重新建流，注释写着 "try to reconnect"（`vimpl/grpc/GRPCVehicleHardware.cpp:352-357, 370-395`）。
- 通道用 `InsecureChannelCredentials`（`:37`）。
- 收到的事件会**重打 Android 侧时间戳**，因为对端时钟和 AAOS 不同源（`:378-386`，带 TODO）。

---

## 5. ⚠ 面试陷阱

1. **"AIDL VHAL 的 get 是同步的"：不准确。** `IVehicle.getValues` 是异步风格（requestId + oneway callback），同步语义是 CarService 用 Future 包出来的。要讲清"接口异步、上层 API 同步"。
2. **"同步 set 返回就是设置成功"：错。** 只代表 VHAL 受理。要"值真的变了才算成功"，得用 `setPropertiesAsync` 且保持默认的 `waitForPropertyUpdate = true`。
3. **"updateRateHz 只在 VHAL 生效"：不完整。** VHAL 按合并后的最大 rate 发，CarService 和应用进程各自再对慢客户端降采样。对 ON_CHANGE 属性，传什么 rate 都会被改成 0。
4. **"原生没有去重"：错。** ON_CHANGE 在 VHAL 的 property store 层去重，CONTINUOUS 在 V3 有 VUR。但 **CarService 对 ON_CHANGE 不做值去重**，VHAL 发了重复值它就原样转发。
5. **HIDL → AIDL 的本质变化**不只是换 IDL。HIDL 的 `get` 是真同步，`set` 同步返回 status；AIDL 把 get/set 全改成批量 + 异步，并加了 LargeParcelable。（HIDL 那半边这次没读源码，是按记忆说的 ⚠️。）
6. **propId 的 area 段不等于 areaId。** 前者是分区维度的类型，后者是具体分区的位掩码。
7. **`returnSharedMemory` 在参考实现里是空的。** 被问"共享内存池怎么回收"时，如实说接口有设计、默认实现没做。
8. **VUR 和 resolution 是 V3（Android 15）的东西**，不要说成 14。

## 6. 🔬 资深加分点

1. **四层订阅合并 + 两阶段提交**。应用进程、CarPropertyService、PropertyHalService、VHAL 四层用同一规则合并（最大 rate、最小 resolution、VUR 取"全员开启"）。每层都是 stage → diff → 下发 → commit 或 dropCommit，保证任一层失败都不会留下"本地以为订了、下层没订"的不一致。
2. **同步 API 的背压设计**。CarService 把并发同步 get/set 限在 16 个，超了立刻回 `SYNC_OP_LIMIT_TRY_AGAIN`；应用侧 car-lib 自动 sleep 10ms 重试 10 次。这样慢 VHAL 最多占住 CarService 一半 binder 线程，订阅回调和其他服务不会被饿死。async API 才是根治方案。
3. **VHAL 分层的可移植性**。`DefaultVehicleHal`（Binder 协议）和 `IVehicleHardware`（数据来源）解耦，于是同一份 VHAL 可以接 Fake、真总线，或经 gRPC 接另一个 VM。这和你的 QNX → TCP 是同一类问题，但原生把跨 OS 通道放在 **VHAL 之下**，Android framework 完全不感知；你的方案里它位于 native VehicleService 之下，且传的是未解析的帧。

## 7. 追问链自测

1. **Q：一次 setProperty 跨几个进程、几次 Binder？**
   A：3 个进程（应用、`com.android.car`、VHAL）。2 次同步 Binder 下行，加 1 次 oneway Binder 把 `onSetValues` 回给 CarService。
2. **Q：VHAL 卡住 20 秒，应用的 getProperty 会怎样？**
   A：CarService 的 Future 在 10s 超时，抛 `ServiceSpecificException(INTERNAL_ERROR)` 回给应用。期间这个请求占着 CarService 一个 binder 线程；同时卡住的超过 16 个时，新请求直接被 TRY_AGAIN 挡回。
3. **Q：A 应用订车速 10Hz，B 应用订 1Hz，VHAL 发多快？B 收到多快？**
   A：VHAL 按最大值 10Hz 发。CarService 里 B 的 `ContCarPropertyEventTracker` 按 1Hz 周期（乘 0.95 的容差）丢掉多余事件，B 大约每秒收 1 次。
4. **Q：车速一直是 0，订阅 10Hz，会一直收到回调吗？**
   A：看 VUR。用新 API（VUR 默认开）且 VHAL 的 areaConfig 声明 `supportVariableUpdateRate` 时，值不变不发。用旧的 `registerCallback` 时 VUR 关着，会每 100ms 收到一次相同的值。
5. **Q：车厂要接真实 CAN，改哪里？**
   A：实现 `IVehicleHardware`，在 `setValues` / `getValues` 里读写总线，总线来数据时调注册进来的 `PropertyChangeCallback`。`DefaultVehicleHal` 和整个 CarService 都不用动。
6. **Q：getAllPropConfigs 返回几百个属性，超过 Binder 限制怎么办？**
   A：LargeParcelable。序列化后超过 4096 字节就写进 SharedMemory，Binder 只传 fd，对端从共享内存重建。

## 8. 口述自测串词（约 90 秒）

> VHAL 的抽象是属性表：每个信号一个 32 位 propId，高 4 位 group，接着 4 位 area 类型，8 位数据类型，低 16 位序号；具体分区用 areaId 位掩码表示，(propId, areaId) 唯一确定一个值。
> AIDL 版 `IVehicle` 只有七个方法，`getValues`、`setValues` 是带 requestId 的异步风格，结果通过 oneway 的 `IVehicleCallback` 回来。
> Java 侧五层：`CarPropertyManager` 在应用进程；`CarPropertyService` 做鉴权、校验和多客户端管理；`PropertyHalService` 做 ID 和类型转换；`VehicleHal` 做路由和 TRY_AGAIN 重试；`AidlVehicleStub` 用 `AndroidFuture` 等 oneway 回调，默认 10 秒超时，把异步变同步。
> 所以一次 set 跨三个进程、两次同步 Binder 加一次 oneway 回调，而且同步 set 只代表 VHAL 受理；要等值真正更新得用 `setPropertiesAsync`。
> 订阅方面，同一属性多个客户端按最大 rate、最小 resolution 合并后才下发，VUR 要所有客户端都开才开；事件回来后 CarService 按每个客户端的 rate 降采样。
> ON_CHANGE 的去重在 VHAL 的 property store，CONTINUOUS 的去重是 V3 新加的 VUR。原生不做防抖滤波，那是 `IVehicleHardware` 实现方的事。
> 车厂只实现 `IVehicleHardware` 这个 C++ 接口；数据在另一个 VM 时，原生有 `GRPCVehicleHardware`，用一条 server-streaming 的 gRPC 流做上行。

## 9. 置信度标注

| 结论 | 置信度 |
|---|---|
| IVehicle / IVehicleCallback 方法、parcelable 字段、V1/V2/V3 差异 | ✅ 源码确认（版本差异来自 aidl_api 目录 diff） |
| propId 位域、三个属性的拆解 | ✅ 定义来自源码；十六进制合成值是手算 |
| set / get 调用链、异步转同步、10s / 2s / 30s 三层超时、并发上限 16 | ✅ 源码确认 |
| `setIntProperty(HVAC_TEMPERATURE_SET)` 会因类型不匹配抛异常 | ✅ 校验代码已确认；没有实际运行触发 |
| 订阅四层合并规则、staged/commit、每 client 降采样、0.95 系数 | ✅ 源码确认 |
| ON_CHANGE 去重在 VehiclePropertyStore；CarService 不对 ON_CHANGE 做值去重 | ✅ 源码确认（`FakeVehicleHardware` 是参考实现，车厂实现可能不同） |
| VUR / resolution 的实现位置与默认值 | ✅ 代码确认；⚠️ feature flag `variable_update_rate`、`subscription_with_resolution` 在这棵树里的取值没查 |
| `registerCallback` 旧 API 的 VUR 为 false | ⚠️ 由"代码没给该字段赋值 + Java boolean 默认 false"推出，没跑验证 |
| LargeParcelable 阈值 4096、returnSharedMemory 是空实现 | ✅ 源码确认 |
| GRPC VHAL 的结构、流式上行、断流重建、重打时间戳 | ✅ 源码确认；`GRPCVehicleProxyServer` 只看了文件存在，没读实现 |
| async set 的"等值更新"语义 | ✅ 读了 `PropertyHalService` 相关分支；超时和重试的细节没逐行跟 |
| HIDL VHAL 的 get/set 是同步的 | ⚠️ 按记忆，没读 `HidlVehicleStub` 和 2.0 的 hal 文件。核实方法：读 `hardware/interfaces/automotive/vehicle/2.0/IVehicle.hal` |
| VHAL_HEARTBEAT 的消费方 | ✅ 04 段核实：native carwatchdogd，3s 无心跳就杀 VHAL（原先按记忆写的 CarWatchdogService 是错的） |
| 你们项目的 VHAL 是 AIDL 哪一版、是否开 VUR | ❓ 需你补 |

## 10. 复查记录

写完后回查了三处，实际改动如下：
- **行号修正 2 处**：`DefaultVehicleHal.cpp` 里注册硬件回调的位置，初稿写 `:136-148`，grep 核实是 `:138`（PropertyChange）和 `:150`（SetError）；批处理窗口初稿写 `:122-132`，核实起点是 `:123`。已改。
- **补了一条原先没核实的结论**：3.1 说"set error 回给当初 set 的 client"，初稿只看了记录 client 的那半边。补读 `svc/CarPropertyService.java:975-998` 确认：`onPropertySetError` 从 `mSetOpClientByAreaIdByPropId` 取**最后一个** set 过该 (prop, area) 的 client，只回给它一个。已在 3.1 写明。
- **发现一处源码注释与代码不一致**：`IVehicleHardware.h:229-232` 的注释说硬件层多发的事件 "DefaultVehicleHal would ignore the additional events"，但我读到的 `SubscriptionManager::getSubscribedClients`（`SubscriptionManager.cpp:423-458`）没有按 rate 丢事件的逻辑。3.5 表里 VHAL 一列的"慢客户端降采样 ❌"是按代码写的；是否别处另有丢弃逻辑我没全量排查 ⚠️。

另外本段纠正了我自己在规格 v2 修订记录第 6 条里的错误（"VUR 是 Android 14 引入"），规格文件已同步改。
- **04 段回改（2026-11-13）**：3.6 和置信度表里"VHAL_HEARTBEAT 由 CarWatchdogService 消费"是按记忆写的，04 段读 `WatchdogProcessService.cpp` 后确认消费方是 native carwatchdogd，已改正。
