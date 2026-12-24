# Demo VHAL（AIDL V3，Android 15）

一个可编译进 AOSP 15 的最小 Vehicle HAL，用来看清三件事：**VHAL 怎么跑起来、出问题怎么查、和 CarService 联调要配什么**。

> 基准：`android15/hardware/interfaces/automotive/vehicle/aidl`（`frozen: true`，版本 1/2/3，本 demo 链接 `android.hardware.automotive.vehicle-V3-ndk` + `...property-V4-ndk`，与 AOSP 默认实现一致）。
> 本机状态：**没有编译、没有上设备**。已做的验证见文末「验证状态」。

---

## 1. 心智模型：Android 15 里"写一个 VHAL"= 实现 `IVehicleHardware`

```
 CarService (Java, AidlVehicleStub)
      │  binder: android.hardware.automotive.vehicle.IVehicle/default
      ▼
 ┌────────────────────────────────────────────┐
 │ DefaultVehicleHal   ← AOSP 提供，静态链接，不改 │  订阅管理、权限/区域/采样率校验、
 │  (BnVehicle 的完整实现)                       │  30s 请求超时、客户端死亡清理、
 └────────────────────────────────────────────┘  大包走共享内存、3s 心跳
      │  IVehicleHardware (C++ 接口)
      ▼
 ┌────────────────────────────────────────────┐
 │ DemoVehicleHardware ← 本 demo 实现的部分       │  真实产品这里接 CAN / SOME-IP / MCU
 │  内存属性表 + worker 线程(模拟车辆)             │
 └────────────────────────────────────────────┘
```

好处：binder 回调列表、死亡通知、超时、订阅聚合这些容易写错的东西全部复用 AOSP，厂商只写"怎么跟车交互"。
`device/generic/car/emulator/vhal_aidl` 也是这个结构（只是它的硬件层是 `FakeVehicleHardware` + 模拟器通信）。

`IVehicleHardware` 的硬契约（`IVehicleHardware.h` 注释）：

1. `getValues/setValues` **必须异步**：入队立即返回，结果走 callback，callback 可在别的线程调用。不能在 binder 线程里等总线。
2. 属性变化通过 `registerOnPropertyChangeEvent` 注册的 callback 上报。
3. CONTINUOUS 属性要按 `subscribe()` 告知的频率上报；ON_CHANGE 属性值变才上报。
4. `checkHealth()` 返回 OK，`DefaultVehicleHal` 才会每 3 秒产生一次 `VHAL_HEARTBEAT`。

---

## 2. 文件清单

| 文件 | 作用 |
|---|---|
| `Android.bp` | `cc_binary`：`android.hardware.automotive.vehicle@V3-demo-service`，vendor 分区，`/vendor/bin/hw/`。依赖 AOSP 的 `DefaultVehicleHal`、`VehicleHalUtils`、`IVehicleHardware` 头。继承 `VehicleHalDefaults`（**`-Werror` 开着**）。 |
| `src/VehicleService.cpp` | 进程入口：起 binder 线程池 → `new DemoVehicleHardware` → 塞进 `DefaultVehicleHal` → `AServiceManager_addService("…IVehicle/default")` → `joinThreadPool`。与 AOSP 默认入口只差一行。 |
| `src/DemoProperties.h/.cpp` | 属性声明：7 个属性的 `VehiclePropConfig`（access / changeMode / areaConfigs / 采样率 / 取值范围）和初始值。属性 ID 位域说明在头文件注释里。 |
| `src/DemoVehicleHardware.h/.cpp` | 核心：`IVehicleHardware` 实现。校验 + 属性表 + 异步队列 + 连续订阅调度 + 车速模拟 + `dumpsys` 调试命令。 |
| `init/vhal-demo-service.rc` | init 服务定义：`class early_hal`，`user vehicle_network`。 |
| `vintf/vhal-demo-service.xml` | VINTF 声明 `android.hardware.automotive.vehicle` / version 3 / `IVehicle/default`。 |
| `sepolicy/file_contexts` | 给二进制打 `hal_vehicle_default_exec` 标签，使进程进入 `hal_vehicle_default` 域。 |
| `product/vhal_demo.mk` | 把 demo 加进 `PRODUCT_PACKAGES` 并挂 sepolicy 目录。 |
| `scripts/vhal_demo_check.sh` | adb 分层冒烟脚本：进程 → 注册 → HAL 自身 → CarService 读写贯通。 |

### demo 的属性

| 属性 | ID | 类型 / 模式 / 权限 | 用来演示 |
|---|---|---|---|
| `INFO_MAKE` | `0x11100101` | STRING / STATIC / R | 静态属性、CarService 启动期读取 |
| `PERF_VEHICLE_SPEED` | `0x11600207` | FLOAT / CONTINUOUS / R，1–10 Hz | 订阅频率调度；受档位联动 |
| `GEAR_SELECTION` | `0x11400400` | INT32 / ON_CHANGE / R，枚举 {P,R,N,D} | 只读属性、`supportedEnumValues` 校验、`--inject` 模拟 ECU 上报 |
| `HVAC_POWER_ON` | `0x15200510` | BOOLEAN / ON_CHANGE / RW，座位区域 1、4 | 分区属性、布尔校验 |
| `HVAC_TEMPERATURE_SET` | `0x15600503` | FLOAT / ON_CHANGE / RW，区域 1、4，[16,28]℃ | 范围校验、`configArray` |
| `VHAL_HEARTBEAT` | `0x11500f33` | INT64 / ON_CHANGE / R | 只声明 config，事件由 `DefaultVehicleHal` 产生 |
| `VENDOR_DEMO_COUNTER` | `0x21400101` | INT32 / ON_CHANGE / RW，[0,1000] | 厂商自定义属性（VENDOR group） |

ID 位域：`group(28-31) | area(24-27) | type(16-23) | 序号(0-15)`。厂商属性必须用 `VENDOR` group（`0x2…`）。

---

## 3. 集成到源码树

只能在 AOSP 树内编译（依赖 `hardware/interfaces/automotive/vehicle` 的内部模块）。

1. **拷贝**：把整个 `vhal_demo/` 放进树里任意带 `Android.bp` 可被扫描到的位置，例如 `device/demo/vhal_demo/`。
2. **去掉原有 VHAL 实现**（必须，见 §5 第 1 条）。以 `sdk_car_x86_64` 为例，它的 VHAL 来自
   `device/generic/car/emulator/car_emulator_vendor.mk:51` 的
   `android.hardware.automotive.vehicle@V3-emulator-service \`，把这一行删掉（或换成 demo）。
   其它 car product 用的是 `device/generic/car/common/car.mk:19`，同理。
   代价：`emulator-service` 带模拟器 Extended Controls 面板通信，换掉后面板调不了车辆属性（来自对该 Android.bp 依赖项的阅读，未实测）。
3. **加入 demo**：在 product makefile 里
   ```make
   $(call inherit-product, device/demo/vhal_demo/product/vhal_demo.mk)
   ```
4. **编译运行**（lunch 名取自 `device/generic/car/AndroidProducts.mk`）：
   ```bash
   source build/envsetup.sh
   lunch sdk_car_x86_64-trunk_staging-userdebug
   m android.hardware.automotive.vehicle@V3-demo-service   # 只编 HAL，先过 -Werror
   m                                                       # 整包
   emulator
   ```
5. **验证**：`scripts/vhal_demo_check.sh`（见 §6）。

> `userdebug` 才有 `adb root` / 宽松的 dumpsys；`DefaultVehicleHal::dump` 只允许 root/system/shell 调用。

---

## 4. 它是怎么运行的

### 4.1 启动时序

```
init  ─ start vendor.vehicle-hal-demo (class early_hal, 域 hal_vehicle_default)
 └─ main(): 线程池(max 4) → DemoVehicleHardware()      worker 线程起来
            → DefaultVehicleHal(hardware)               ← 构造里向 hardware 注册 change/error 回调、起 3s 心跳定时器
            → AServiceManager_addService("android.hardware.automotive.vehicle.IVehicle/default")
 
CarService (system_server 之后) : ServiceManagerHelper.waitForDeclaredService(同名)   ← 靠 VINTF 声明才能"等"
 └─ getAllPropConfigs()  ← DefaultVehicleHal 懒加载：此刻才调 hardware.getAllPropertyConfigs()
 └─ 各 HalService 按需 subscribe(...)
```

### 4.2 一次 `set` 的数据流（以 `set-property-value HVAC_TEMPERATURE_SET 1 24.5` 为例）

1. CarService → `IVehicle.setValues(callback, requests)`。
2. `DefaultVehicleHal`：查 config 存在、区域合法、有 WRITE 权限，登记 pending（30s 超时），调 `hardware.setValues`。
3. `DemoVehicleHardware::setValues`：**只入队**，返回 `OK`（binder 线程到此结束）。
4. worker 线程取任务 → `writeValue`：权限 → 区域 → 取值校验 → 写表 → 值变了就 `emitChange`。
5. worker 调 `SetValuesCallback` 回 `requestId`+`status` → `DefaultVehicleHal` 配对 pending → 回给 CarService 的 callback。
6. 同时 `emitChange` → `DefaultVehicleHal` 按订阅者过滤 → `IVehicleCallback.onPropertyEvent`。

`getValues` 同构。**`requestId` 必须原样带回**，上层靠它配对；`GetValueResult.prop` 只有 `status==OK` 才能带。

### 4.3 连续属性（车速）

`DefaultVehicleHal` 聚合所有客户端订阅，把每个 `(prop, area)` 的最高频率（已钳进 `[minSampleRate,maxSampleRate]`）通过 `hardware.subscribe` 告诉硬件层。
demo 的 worker 每 50ms tick 一次：刷新车速（档位 D→目标 10 m/s，R→-2 m/s，其它→0；每 tick 变化 0.2 m/s），并对到期的订阅上报。
所以 `getValues` 永远读到最新车速，而订阅事件按订阅频率出。

### 4.4 心跳与健康检查

`DefaultVehicleHal` 每 3s 调 `hardware.checkHealth()`；OK 才产生 `VHAL_HEARTBEAT`（值是 `uptimeMillis`）。
demo 里 worker 每圈刷新时间戳，超过 1s 没转圈就返回 `INTERNAL_ERROR`——模拟"总线线程卡死 → 心跳停 → watchdog 发现"。
`VHAL_HEARTBEAT` 的消费者在 `packages/services/Car/cpp/watchdog/server/src/WatchdogProcessService.cpp`。

### 4.5 调试入口（`dumpsys android.hardware.automotive.vehicle.IVehicle/default …`）

```
--help | --list | --get <prop> [area] | --inject <prop> <area> <value> | --inject-error <prop> <area> <code>
(无参数)  全部属性值 + 订阅 + DefaultVehicleHal 状态
```
`--inject` = "假装自己是车上的 ECU 上报了新值"：**绕过只读检查**并触发 change 事件，用来模拟车端变化，例如
`--inject 0x11400400 0 8`（挂 D 档，车速开始爬升）。

---

## 5. 常见配置陷阱（按"踩到的概率"排）

1. **服务名被原生 VHAL 占了**。`IVehicle/default` 只能有一个注册者。原生实现没从镜像移除 → 后启动的 `addService` 失败返回 1 → init 反复重启（`init.svc.… = restarting`）。日志：`failed to register …`。
2. **VINTF 没声明或版本不符**。CarService 用 `waitForDeclaredService`（`AidlVehicleStub.java:585`，名字常量在 `:92`），没声明就一直等。`<version>3</version>` 要与链接的 `-V3-ndk` 一致。
3. **sepolicy 标签缺失**。二进制名不匹配 AOSP 的 `…@V[1-3]-(default|emulator)-service` 规则，需要 `sepolicy/file_contexts`（或把二进制改名成 `…@V3-default-service` 但要先删原生模块）。
4. **config 声明了，CarService 却看不到**。`DefaultVehicleHal::isConfigSupportedForCurrentVhalVersion`（`DefaultVehicleHal.cpp:343`）：**system group 的属性**若不在 `VersionForVehicleProperty` 表里，或要求的 VHAL 版本 > 当前接口版本（V3），会被**丢弃，仅打一行 `ALOGE`**。vendor group 不受此限。
5. **CONTINUOUS 属性没填 `min/maxSampleRate`**：订阅时采样率校验失败（`checkSubscribeOptions`）。
6. **access 声明与实现不一致**：config 写 `READ` 但期望能 set → `DefaultVehicleHal` 在 `checkWritePermission` 就返回 `ACCESS_DENIED`，根本到不了硬件层。
7. **`-Werror`**：`VehicleHalDefaults` 带 `-Wall -Wextra -Werror -Wthread-safety`，编译不过先看警告。

---

## 6. 出问题怎么排查：自底向上分层

`scripts/vhal_demo_check.sh` 按这个顺序跑，**某层失败就别看下层**。

| 层 | 检查 | 命令 | 失败时 |
|---|---|---|---|
| L1 进程 | init 拉起了吗 | `adb shell getprop init.svc.vendor.vehicle-hal-demo` | 空 → rc 没装进镜像（`ls /vendor/etc/init/ \| grep vhal-demo`，查 PRODUCT_PACKAGES）；`restarting` → 看 L1.5；`stopped` → 进程正常退出了，看日志 |
| L1.5 崩溃 | 为什么重启 | `adb logcat -b all -s DemoVehicleService DefaultVehicleHal libc DEBUG` ；`adb shell ls /data/tombstones` | `failed to register` → §5.1 或 sepolicy `avc: denied { add }`；`Failed to get property configs from hardware`（`CHECK` 失败，config 转大包失败）→ 属性配置异常 |
| L1.6 sepolicy | 域对不对 | `adb shell ps -AZ \| grep vehicle`；`adb logcat -b all \| grep avc` | 域不是 `hal_vehicle_default` → `file_contexts` 没生效；有 `avc: denied` → 对应补规则 |
| L2 注册 | servicemanager 里有吗 | `adb shell service list \| grep automotive.vehicle`；`adb shell dumpsys -l \| grep vehicle` | 没有 → 进程起了但 addService 失败/没跑到；有进程没服务 → 看 `DemoVehicleService` 日志 |
| L2.5 VINTF | 声明了吗 | `adb shell cat /vendor/etc/vintf/manifest.xml /vendor/etc/vintf/manifest/*.xml \| grep -B2 -A4 automotive.vehicle` | 没有 → `vintf_fragments` 没生效 |
| L3 HAL 自身 | 属性表对吗 | `adb shell dumpsys android.hardware.automotive.vehicle.IVehicle/default --list` | 少属性 → §5.4（看 `DefaultVehicleHal` 的 `ALOGE … ignore`） |
| L3b 模拟 | 车动得起来吗 | `--inject 0x11400400 0 8`，3s 后 `--get 0x11600207` | 车速不涨 → worker 卡了/没起（日志 `worker thread started`；`checkHealth` 报 stalled） |
| L4 CarService | 看到属性了吗 | `adb shell cmd car_service get-carpropertyconfig INFO_MAKE` | 没有 → CarService 过滤了（见 §7.3）；先看 `dumpsys car_service` 里 VehicleHal 段 |
| L4b 贯通 | 读写通吗 | `cmd car_service set-property-value HVAC_TEMPERATURE_SET 1 24.5` 再 `get-property-value …` | 超时 → HAL 没回 callback / worker 卡；`INVALID_ARG` → 取值/区域不合法；`ACCESS_DENIED` → 权限/只读 |
| L5 事件 | 订阅有事件吗 | `adb shell dumpsys android.hardware.automotive.vehicle.IVehicle/default`（看 Continuous subscriptions）；`cmd car_service inject-vhal-event` / `inject-continuous-events` 是 CarService 自己往内部 `handleOnPropertyEvent` 投递（`VehicleHal.java:1443-1452`、`:1464`），**不经过 HAL，别拿它验证 HAL** | 订阅表为空 → CarService 没真订阅 |

日志 tag：`DemoVehicleService`（入口）、`DemoVehicleHardware`（硬件层）、`DefaultVehicleHal`（AOSP 层，config 被丢弃/订阅失败/心跳 health 失败都在这）。

---

## 7. 与 CarService 联调需要的配置

下面每一项我都在本机源码里对过出处；标"demo 未做"的是真实产品需要补的。

1. **服务名**：`android.hardware.automotive.vehicle.IVehicle/default`。CarService 在 `AidlVehicleStub.java:92` 写死这个名字，没有可配置项。
2. **VINTF**：`vintf/vhal-demo-service.xml`（`aidl` / `android.hardware.automotive.vehicle` / version `3` / `IVehicle/default`）。
3. **属性白名单**：CarService 只暴露它认识的属性（`PropertyHalService.isSupportedProperty` → `PropertyHalServiceConfigs.isSupportedProperty && CarPropertyHelper.isSupported`）。
   系统属性要在 CarService 的权限表里有条目；**vendor 属性放行**（`PropertyHalServiceConfigs.java:245` `isVendorOrBackportedProperty`），
   默认读写权限都是 `android.car.permission.CAR_VENDOR_EXTENSION`（`PERMISSION_VENDOR_EXTENSION`，同文件 `:266/:305`）。
   客户端 App 要持有该权限（privileged app + 在 privapp-permissions 里授予）才能读写 `VENDOR_DEMO_COUNTER`。
   想按属性细分权限：HAL 提供 `SUPPORT_CUSTOMIZE_VENDOR_PERMISSION` 属性，CarService 在 `PropertyHalService.java:1352` 读它的 `configArray`（**demo 未做**）。
4. **sepolicy**：
   - `system/sepolicy/private/service_contexts:26` 已把 `…IVehicle/default` 标为 `hal_vehicle_service`，无需新增；
   - `hal_vehicle.te:2-3` 已允许 `hal_vehicle_client` ↔ `hal_vehicle_server` 的 binder_call；
   - `packages/services/Car/car_product/sepolicy/private/hal_vehicle_server.te` 允许 HAL 写 CarService `dump` 传下来的 fifo；
   - 缺的只有可执行文件标签：`sepolicy/file_contexts`。
5. **电源属性（demo 未做）**：`PowerHalService.isPowerStateSupported()`（`PowerHalService.java:649`）要求 `AP_POWER_STATE_REQ` **和** `AP_POWER_STATE_REPORT` 都有 config。demo 没声明，所以 CarService 不会走 VHAL 做电源状态联动。真实产品必须补，并配套 MCU 侧状态机。
6. **看门狗**：`VHAL_HEARTBEAT` 的 config 已声明；消费者是 `cpp/watchdog` 的 `WatchdogProcessService`。心跳断了会触发 watchdog 对 VHAL 的处理，所以 `checkHealth` 的语义要真实。
7. **config 与实现一致**：`access`、`areaConfigs[].areaId`、`min/maxSampleRate`、`min/max*Value`、`supportedEnumValues` 是 `DefaultVehicleHal` 与 CarService 共同的依据，改了 config 要同步改硬件层校验。
8. **兼容性**：HAL 实现的 AIDL 版本（3）要 ≤ CarService 编译时依赖的 VHAL 接口版本；system 属性受 `VersionForVehicleProperty` 约束（§5.4）。
9. **从真实总线接入时**：`getAllPropertyConfigs` 若要等网络/总线发现，必须同时 override `getPropertyConfig(propId)` 让早启动属性（`VHAL_HEARTBEAT`、watchdog、电源策略相关属性）立即返回——见 `IVehicleHardware.h` 对 `getPropertyConfig` 的注释。demo 已 override。

---

## 8. 验证状态（如实）

**已验证**
- 对照 AOSP 15 源码核对接口：`IVehicle.aidl`、`IVehicleHardware.h`、`DefaultVehicleHal.{h,cpp}`、`SubscriptionManager.cpp`、`device/generic/car/emulator/vhal_aidl/*`、`CarShellCommand.java`、`AidlVehicleStub.java`、`PropertyHalServiceConfigs.java`、`PowerHalService.java`；属性 ID 用 `VehicleProperty.aidl` 逐个核过。
- 用 `clang++ -std=c++20 -Wall -Wextra -Werror` 编译 `DemoProperties.cpp`、`DemoVehicleHardware.cpp`：通过。其中 `IVehicleHardware.h` 用的是**树里真实的头文件**（所以 `override` 签名是真校验过的）；AIDL 生成类型用**我按 `.aidl` 手抄的 stub**。
- 在 stub 下写了测试 main，带 ThreadSanitizer 跑硬件层逻辑：get/set 的正常与错误路径（未知属性/非法区域/只读/越界/类型不符）、同值写不产生事件、10Hz 订阅 3.2s 收到 30 帧、档位 D → 车速 → 10 m/s、取消订阅后无事件、各 dump 子命令。全部通过，TSan 无报告。

**未验证（需要你在树里跑）**
- `Android.bp` 在真实 soong 下能否一次编过（`static_libs`/`header_libs` 组合参照 AOSP 默认实现与 emulator 实现写成，但没跑）。
- 真实 NDK AIDL 生成类型与我的 stub 是否在细节上有出入（例如 `supportedEnumValues` 按 `std::optional<std::vector<int64_t>>` 使用，依据是 `JsonConfigLoader.cpp` 的用法，未编译）。
- 设备上运行、sepolicy 实际行为、`cmd car_service` 各命令的输出格式。
- `inherit-product` 之后 `filter-out` 删不掉继承包——来自记忆，未实测，所以文档里让你直接改源 makefile。
