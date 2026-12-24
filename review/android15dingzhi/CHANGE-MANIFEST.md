# 催收手机 AOSP 定制 — Change Manifest

> 基线:android-15.0.0_r14  ·  工作区:`/Volumes/MYSSD/androidsource/android15dingzhi`
> 目标:受控设备上隐藏借款人号码、限制外呼/短信次数、短信内容校验,防催收人员拿到借款人联系方式。
>
> 📎 本文件是**《实现参考》**:讲"**已落地的子集**"(逐文件/速查/合回)。
> 配套的**《设计蓝图》** `催收手机-AOSP定制方案.html` 讲"**目标架构**"(含端到端闭环、组件交互契约)。
> 两者差异见下面 §1.5。

## 0. 工作区与合回约定

- 真实源码树 `android15/` **只读、未改动**。本目录按**相同路径**存放改后文件。
- 合回方式:**整文件覆盖**真实树同路径文件(不是 overlay;拷贝副本本身不参与构建)。
- 所有对既有文件的改动都用成对标记包裹,便于审阅与解冲突:
  ```
  // cuishoudingzhi-begin: <说明>
  ... 改动 ...
  // cuishoudingzhi-end
  ```
- 后台(公司催收服务端)调用统一用 `cuishouhoutaiXxx` 前缀的 stub 占位,集中在 `CuishouHoutaiStub`,后期整体替换为真实网络实现。
- ⚠️ **本清单所有代码均未经真机编译验证**,仅逐符号对真实源码核对 + 人工推演。合回后必须 `m` 实编。

## 1. 架构

```
                 ┌───────────────── system_server ──────────────────┐
  Telecom(外呼) │  CollectionPolicyService  (Binder: cuishou_collection_policy)│
  也在本进程内 ──┼─► ICollectionPolicyService ──► NumberVault(真号↔token/票据) │
  Telephony(短信)│                              └► CuishouHoutaiStub(后台 stub)  │
  radio 域(跨进程)└─────────────────────────────────────────────────┘
```

> ⚠️ Telecom 外呼代码 `process="system"` → **就运行在 system_server 进程内**(同域),对服务是"进程内 find";
> 只有短信侧 `com.android.phone` 是 **radio 域、真跨进程**。详见 §8.6。

- 单一受控开关:系统属性 `persist.sys.cuishou.managed`(默认 `false`)。
  - 服务端 `isManagedDevice` 读它;两个 client 也本地读它做 fail-closed 判定。

## 1.5 设计↔实现差异(相对《设计蓝图》)

| 维度 | 设计蓝图 | 已落地(本目录) |
|---|---|---|
| 包 / 类名 | `android.collection` / `CollectionManager` / `ICollectionPolicy` | `android.cuishou` / `ICollectionPolicyService`(改动带 `// cuishoudingzhi`) |
| Telecom↔策略 IPC | `LocalServices` 进程内(免 Binder) | `ServiceManager` Binder 查找(技术债,择机改) |
| 受控开关 | MDM / Device Owner + 服务端签发 | 系统属性 `persist.sys.cuishou.managed`(默认 false) |
| 后台决策 | 服务端实时下发 | `CuishouHoutaiStub` 占位(配额 -1、校验恒通过) |
| 真号解析 | agent 即时换取(方案 a) | **未做**;当前 `checkOutgoingCall(rawNumber)` 从拨号路径直接拿号 |
| 覆盖范围 | 外呼+来电拒接+录音+内容引擎+MDM+Agent | 外呼准入/脱敏/配额 + 短信发送准入/内容/配额 + **来电一律拒接** + **来信一律拦截上报** |

**设计里有、本实现尚未落地(闭环缺口)**:

- 输入侧 token-only(催收 App 只持 token + `callByToken` + 真号解析)—— 隐私闭环最关键的缺口
- 通话录音 + 加密上传(`CollectionAgent` priv-app)
- 内容规则引擎(`ContentRuleEngine`,当前仅桩)
- 加固(user build / Device Owner / Lock Task / 应用裁剪)
- 后台服务端、真机编译验证
- inbound 上报接特权应用观察者(当前仅转 `CuishouHoutaiStub`,未通知 `CollectionAgent`)

**已落地(本次新增 · inbound 两条)**:

- 来电一律拒接:`CallsManager.onSuccessfulIncomingCall` 紧急豁免块后短路,`allow=false/reject=true/addToCallLog=false/showNotification=false`;紧急号码走原生豁免不受影响。决策只看本地 `persist.sys.cuishou.managed`(不依赖策略服务)。
- 来信一律拦截:`InboundSmsHandler.processMessagePart` 在 `filterSms` 前拦截文本短信(`destPort==-1`),不入库/不广播,重组正文上报后台,永久删除 raw 分段。决策同样本地判定。

## 2. 文件清单(20 = 11 新增 + 9 改动)

> 标记:**N**=新增文件,**M**=改动既有文件。按"共享底座 / 外呼 / 短信"三组划分;
> 共享文件内含外呼与短信两部分的,逐条注明归属。

### 2.A 共享底座(外呼 + 短信 共用)

| N/M | 文件 | 改动点 | 外呼部分 | 短信部分 |
|---|---|---|---|---|
| N | `android/cuishou/ICollectionPolicyService.aidl` | 策略服务 AIDL | `checkOutgoingCall`、`maskNumber`、`reportCallEvent` | `checkOutgoingSms` |
| N | `server/cuishou/CollectionPolicyService.java` | 服务实现 | 同上三方法 | `checkOutgoingSms` |
| N | `server/cuishou/NumberVault.java` | 真号↔token 映射 + 票据 | ✅(外呼 token/ticket) | —(短信不建 token) |
| N | `server/cuishou/CuishouHoutaiStub.java` | 后台 stub + 受控开关 | `cuishouhoutaiCheckCall*/Quota/ReportCallEvent` | `cuishouhoutaiCheckSms*/Quota` |
| M | `services/java/com/android/server/SystemServer.java` | `startOtherServices()` 注册服务 | 共用 | 共用 |
| M | `sepolicy/private/service_contexts` | 服务名→标签 | 共用 | 共用 |
| M | `sepolicy/private/cuishou_collection_policy.te` | 服务类型 + 属性 | `system_server` find(含 Telecom) | `radio` find |
| M | `sepolicy/private/property_contexts` | `persist.sys.cuishou.managed`→`cuishou_prop` | 共用(受控开关) | 共用 |

### 2.B 外呼链路(Telecom,system_server 域)

| N/M | 文件 | 改动点(方法/标记) | 作用 |
|---|---|---|---|
| N | `android/cuishou/CollectionCallDecision.aidl` + `.java` | — | 外呼决策 Parcelable |
| N | `telecom/cuishou/CollectionPolicyClient.java` | — | Telecom 侧 client(含 fail-closed) |
| M | `telecom/Call.java` | 字段区 + `getHandle()` 后 | `mCollectionToken`/`mCollectionTicket` 字段 + 读写 |
| M | `telecom/CallsManager.java` | `placeOutgoingCall()`;`setCallState()`;**`onSuccessfulIncomingCall()`(来电拒接)** | 外呼准入+配额+存 token/ticket;挂断结算+清理;**受控机非紧急来电一律拒接** |
| M | `telecom/ParcelableCallUtils.java` | `toParcelableCall()` | 发往 InCallService(UI/蓝牙/Auto)前真号→token |
| M | `telecom/CallLogManager.java` | `logCall()`(setNumber 前 / setCallerInfo 处) | 通话记录号码→token;脱敏时丢弃 CallerInfo |
| M | `telecom/PhoneStateBroadcaster.java` | `sendPhoneStateChangedBroadcast()` | 电话状态广播真号→token |

### 2.C 短信链路(Telephony,radio 域)

| N/M | 文件 | 改动点(方法/标记) | 作用 |
|---|---|---|---|
| N | `android/cuishou/CollectionSmsDecision.aidl` + `.java` | — | 短信决策 Parcelable |
| N | `telephony/cuishou/CollectionPolicyClient.java` | — | Telephony 侧 client(含 fail-closed) |
| M | `frameworks/opt/telephony/.../IccSmsInterfaceManager.java` | `sendTextInternal`、`sendMultipartTextWithOptions`、`sendStoredText`、`sendStoredMultipartText` | 4 处发送 funnel 准入+内容+配额+防绕过 |

### 2.D inbound(来电拒接 + 来信拦截,本次新增)

| N/M | 文件 | 改动点(方法/标记) | 作用 |
|---|---|---|---|
| M | `android/cuishou/ICollectionPolicyService.aidl` | `+reportBlockedIncomingCall`、`+reportInboundSms`(均 `oneway`) | inbound 事件上报接口 |
| M | `server/cuishou/CollectionPolicyService.java` | 实现上述两方法 | 受控校验后转后台;TODO 通知特权应用观察者 |
| M | `server/cuishou/CuishouHoutaiStub.java` | `+cuishouhoutaiReportBlockedIncomingCall`、`+cuishouhoutaiReportInboundSms` | 后台上报占位 |
| M | `telecom/cuishou/CollectionPolicyClient.java` | `+shouldRejectIncomingCall()`、`+reportBlockedIncomingCall()` | 来电拒接本地决策 + 上报 |
| M | `telephony/cuishou/CollectionPolicyClient.java` | `+shouldInterceptInboundSms()`、`+reportInboundSms()` | 来信拦截本地决策 + 上报 |
| M | `telecom/CallsManager.java` | `onSuccessfulIncomingCall()` | 见 2.B:非紧急来电一律拒接 |
| **N** | `frameworks/opt/telephony/.../InboundSmsHandler.java` | `processMessagePart()`(`filterSms` 前) | 受控机文本来信一律拦截上报、不投递 |

> inbound 决策**不新增 `checkIncoming*` 往返**:拦截与否只看本地 `persist.sys.cuishou.managed`,
> 上报走新加 `oneway` 方法尽力而为(服务/特权应用不可用→丢弃,绝不漏给催收员)。sepolicy 不新增
> (system_server/radio 对该服务的 find 已授权,新方法只是同服务多两个调用)。

> 文件计(含 Parcelable 的 .aidl+.java 各记 2 个文件):共享 8 + 外呼 8 + 短信 4 + **inbound 新增 1(InboundSmsHandler)= 21**
> (AIDL/服务/stub/两 client/CallsManager 均为既有文件再改,不计新增文件)。
> 其中新增 11(共享 5:AIDL/服务/Vault/Stub/.te;外呼 3:CallDecision×2+client;短信 3:SmsDecision×2+client),
> 改动 9(共享 3:SystemServer/service_contexts/property_contexts;外呼 5:Call/CallsManager/ParcelableCallUtils/CallLogManager/PhoneStateBroadcaster;短信 1:IccSmsInterfaceManager)。

## 3. 功能与行为矩阵

| 设备状态(`persist.sys.cuishou.managed`) | 外呼 | 短信 |
|---|---|---|
| 非受控(默认 false) | 同原生 | 同原生 |
| 受控 + 策略服务在 | 准入/配额/四出口 token 脱敏/挂断结算 | 准入/内容校验/配额/四 funnel 拦截 |
| 受控 + 策略服务不可用 | fail-closed 拒绝(**紧急呼叫豁免**) | fail-closed 拒绝(⚠️紧急短信也拦,见 §6) |

出口脱敏覆盖:拨号器 UI、通话记录 DB、电话状态广播,以及**蓝牙车机 / Android Auto**(均为 InCallService 客户端,经 `ParcelableCall` 一并覆盖)。

inbound(来电接收 / 短信接收)—— 决策只看本地受控标记,**与策略服务是否在线无关**:

| 设备状态 | 来电接收 | 短信接收 |
|---|---|---|
| 非受控(默认 false) | 同原生 | 同原生 |
| 受控 | **非紧急一律拒接**;不留痕/不通知;被拒号上报后台(尽力而为) | **文本来信一律拦截**;不入库/不广播;发件号+正文上报后台(尽力而为) |

> 两者"拦/拒"永不依赖策略服务在线(本地判定),上报才依赖;上报失败只丢事件,**绝不回退成"漏接/投递给催收员"**。
> 紧急来电由 `onSuccessfulIncomingCall` 原生豁免块放行,不走拒接。端口短信 / WAP Push(MMS,`destPort!=-1`)不在拦截范围(见 §6)。

## 4. 按构建级别(对应 L1–L5)

| 级别 | 内容 | 产物(大致目标,以实际 Android.bp 模块名为准) |
|---|---|---|
| L2 Framework-Java | `android.cuishou.*` aidl/parcelable | `framework`(framework.jar) |
| L2 Framework-Java | `server/cuishou/*` + `SystemServer.java` | `services`(services.jar) |
| L2 Framework-Java | Telecom 6 文件 | `Telecom`(app) |
| L2 Framework-Java | Telephony 3 文件(含 `InboundSmsHandler.java`) | `telephony-common` + Phone 进程 |
| L4 SELinux | `service_contexts` + `property_contexts` + `cuishou_collection_policy.te`(服务类型 + `cuishou_prop` 属性类型/读写) | sepolicy(进镜像) |
| L5 配置 | 开机置 `persist.sys.cuishou.managed=true` + 锁定受控短信 App | 配置/provisioning |

## 5. 合回步骤

1. 解除真实树只读:对每个"改动文件"的目标路径 `chmod u+w`(或整体放开后恢复)。
2. 将本目录文件按相同路径覆盖到 `android15/`。
3. **构建接线(必做,否则编不出/不生效)**:
   - 确认 `android.cuishou` 的 aidl 被纳入 frameworks/base 的 aidl 源集。
   - 新 service type 与 `cuishou_prop` 属性类型已随 sepolicy 编译,且过 neverallow。
   - `property_contexts`/`cuishou_prop` 已随本变更提供;仅需确认写入域:当前授 `set_prop(system_server,...)`,**若由 init / 其他 provisioning 域设置属性,改用对应 `set_prop(<domain>, cuishou_prop)`**。
   - 若贵方约定 property 类型须集中在 `property.te`,把 `cuishou_collection_policy.te` 里的 `system_internal_prop(cuishou_prop)` 一行移过去即可。
4. 编译:先 `m`(services/framework/Telecom/telephony-common)做增量,最终整镜像 + 启动验证。
5. 启用:受控设备开机置 `persist.sys.cuishou.managed=true`(建议 Device Owner / init 下发),并锁定只允许受控短信 App。

## 6. 已知边界 / 未收口(合回前须评估)

- **属性写入域**:`property_contexts` 与 `cuishou_prop` 已随本变更提供;读授权覆盖 system_server(含 Telecom)/radio,写授权当前给 system_server。实际由谁设置 `persist.sys.cuishou.managed` 取决于 provisioning 方式(Device Owner app / init),据此调整 `set_prop` 的域(见 §5.3)。
- **紧急短信**:受控且策略服务不可用(fail-closed)时紧急短信会被拦;外呼紧急已在 hook 前豁免。需要则给 SMS 加紧急号码豁免。
- **并发配额**:外呼准入只"查"余量不"占",并发可能都通过;严格限次需在准入预占/原子递减。
- **后台 stub**:`cuishouhoutaiXxx` 均为占位(配额返回 -1 不限、校验恒通过);接真实后台前不产生实际限制。
- **短信号码展示隐藏**:已定为**受控短信 App(App 层)职责**,框架不做(不改 SmsProvider)。
- **telephony/Telecom 两个 client 同名类**分属不同模块,为各自独立实现(共用一个 system_server 服务)。
- **来信拦截仅覆盖文本短信**(`destPort==-1`):端口短信 / WAP Push(含 MMS 通知)仍走原生,借款人若用彩信回复不被拦。如需覆盖要另在 WAP/MMS 路径加挂点。
- **开机未解锁窗口**:`processMessagePartWithUserLocked` 对普通短信不投递、只存库 + 弹通用"新消息"通知(不含号码/正文),解锁后重走 `processMessagePart` 命中拦截被删。故无号码/正文泄露,仅解锁前有一条通用新消息提示;挂点只加在已解锁路径。
- **inbound 上报尽力而为**:策略服务 / 特权应用不可用时,被拒来电事件与被拦来信(含正文)直接丢弃,不持久化重试 —— 可能丢审计记录,但不会漏给催收员。接真实后台需评估本地暂存/重传。
- **inbound 未通知特权应用观察者**:`CollectionPolicyService` 的两个 report 方法当前仅转 `CuishouHoutaiStub`,尚未回调 `CollectionAgent`(priv-app)上传链路。
- **来电拒接依赖受控标记**:`persist.sys.cuishou.managed=true` 时**所有**非紧急来电都被拒(含运营商、验证码类语音来电),属"专用催收机"取向;自管理(self-managed,VoIP)来电由原生豁免块放行,不被拒。

## 7. 变更历史(分片)

- 外呼:准入+配额(切片1)→ 出口脱敏(切片2)→ token 缓存到 Call、消除每出口 binder(F2)→ 配额闭环+清理(切片2b)。
- 短信:发送准入+内容+配额(切片3)→ sendStored* 防绕过。
- inbound(本次):来电一律拒接(`CallsManager.onSuccessfulIncomingCall`)+ 来信一律拦截(`InboundSmsHandler.processMessagePart`)+ AIDL 两个 `oneway` 上报 + 两 client 本地决策/上报 + stub 占位。决策"全部拦/全部拒",不查 vault、不按号码分类。
- 加固:F1 误脱敏紧急/未登记号码、F3 号码归一化、F5 通话记录 CallerInfo 泄露、F6 vault 清理、F4 fail-closed、F7 受控开关默认 false。

---

# 8. 新人讲解:每个文件在干嘛、改了什么、为什么

> 本章是给第一次接触这套改动的人看的。先建立整体心智模型,再逐文件讲。
> 阅读顺序建议:§8.1 心智模型 → §8.2 一通电话的旅程 → §8.3 一条短信的旅程 → §8.4 逐文件。
> 注意:全部代码**未经真机编译**,"会怎样运行"属源码推演。

## 8.1 心智模型:我们到底在防什么

一句话:**让催收员拨得通电话、发得出短信,但在他手机上任何地方都看不到借款人的真实号码**;同时**限制外呼/短信次数、校验短信内容**。

关键洞察(整套设计的地基):

> **拨号用的"真号"和显示用的"号码"可以是两份数据。**

一通电话在 Android 里,真号要一路送到 radio/modem 才能真正拨出去 —— 这条路我们**不碰**,否则电话打不通。我们只在**真号"露脸"的那几个出口**,把它换成一个假的展示串(我们叫 `token`,形如 `CS-xxxxxxxxxx`)。出口有哪些?

- 拨号器界面(以及蓝牙车机、Android Auto —— 它们都是 InCallService 客户端)
- 通话记录数据库(CallLog)
- 系统电话状态广播(PHONE_STATE,别的 App 能收到)

这几个出口全换成 token,催收员就无从得知真号。而拨号链路拿到的仍是真号,电话照打。

两个容易混的概念:

| 概念 | 是什么 | 生命周期 | 作用 |
|---|---|---|---|
| `token`(展示串) | 真号的显示替身,`CS-` 开头 | 一通电话期间稳定,挂断后清理 | 给所有"露脸"出口看的假号 |
| `ticket`(票据) | 一次性句柄,`CSTK-` 开头 | 发起时签发,挂断时核销 | 挂断后凭它结算配额、清理映射,不把真号到处传 |

还有一个总开关:系统属性 **`persist.sys.cuishou.managed`**(默认 `false`)。

- `false`(普通手机 / 没刷成催收设备):**所有逻辑原样放行,行为和原生一模一样**。这保证误装到普通机器上不会把 911 这种号码也脱敏掉。
- `true`(刷成催收设备):才启用准入、配额、脱敏、内容校验。

## 8.2 一通电话的旅程(外呼链路)

```
催收员在拨号器输入真号
      │
      ▼
[Telecom 代码 · 运行在 system_server 进程/域]
 CallsManager.placeOutgoingCall()  ← 准入钩子在这里
      │  问 system_server:这个号能打吗?
      ▼
[system_server] CollectionPolicyService.checkOutgoingCall(真号)
      │  managed? → 查后台白名单 + 配额
      │  允许 → 建真号↔token 映射、签 ticket,返回 {allowed, token, ticket}
      │  拒绝 → 返回 {allowed=false, reason}
      ▼
回到 CallsManager:
   拒绝 → markCallAsDisconnected(CANCELED) 直接挂掉
   允许 → 把 token、ticket 存到这通 Call 对象上;真号继续往下送去拨号
      │
      ▼  电话接通,真号已到 modem,正常通话
      │
      ├─► 拨号器 UI / 蓝牙 / Auto:ParcelableCallUtils 把号码换成 token
      ├─► 通话记录 DB:CallLogManager 把号码换成 token(并丢弃 CallerInfo)
      └─► 状态广播:PhoneStateBroadcaster 把号码换成 token
      │
      ▼  挂断
 CallsManager.setCallState() 检测到 DISCONNECTED + 有 ticket
      │  上报 reportCallEvent(ticket, DISCONNECTED)
      ▼
[system_server] 结算配额 + 清理这个号的 token 映射(F6)
```

为什么把 token/ticket **存在 Call 对象上**,而不是每个出口各自再去问一次服务?
—— 这是 **F2** 的优化。一通电话有 3~4 个出口,如果每个出口都发一次 binder 调用去 system_server 要 token,一通电话就多出十几次跨进程调用,又慢又容易各出口拿到不一致的结果。改成**准入时一次拿到、挂在 Call 上、各出口直接读**,既快又一致。

## 8.3 一条短信的旅程(短信链路)

短信和电话是**两个不同进程**:短信发送在 `com.android.phone`(**radio 域**),而 Telecom 外呼代码其实运行在 **system_server 进程(system_server 域)**,和策略服务同进程。所以只有短信是真正的跨进程调用;详见 §8.6。

```
App 调 SmsManager.sendTextMessage()
      │
      ▼
[phone 进程 · radio 域]
 IccSmsInterfaceManager 的 4 个发送口之一
   (sendTextInternal / sendMultipartTextWithOptions /
    sendStoredText / sendStoredMultipartText)
      │  问 system_server:这条短信能发吗?
      ▼
[system_server] CollectionPolicyService.checkOutgoingSms(收件人, 正文)
      │  managed? → 收件人白名单 → 内容校验 → 配额
      │  允许 → 扣 1 条配额,返回 allowed=true
      │  拒绝 → 返回 allowed=false + reason
      ▼
回到 IccSmsInterfaceManager:
   拒绝 → returnUnspecifiedFailure(sentIntent) 让这次发送失败
   允许 → 原样继续发送
```

为什么要堵 **4 个口**?因为发短信在框架里有 4 条并列入口。只堵常用的 `sendText` 会被 `sendStoredText`(发草稿箱里存好的短信)绕过 —— 这是**"先堵绕过 sendStored"** 那一步在做的事。四个口全堵上,才没有旁路。

一个重要边界:**短信里的号码展示隐藏,我们定为"受控短信 App(App 层)的职责",框架不做**。因为短信的号码显示发生在短信 App 自己的界面里,框架层(SmsProvider 等)改动面大、收益小。所以短信链路框架只做**准入 / 内容 / 配额 / 防绕过**,不做号码脱敏。

## 8.4 逐文件讲解

### A. 共享底座(外呼和短信都用)

**`android/cuishou/ICollectionPolicyService.aidl`** — 跨进程接口定义
- 是什么:Telecom / phone 进程要调 system_server 里的服务,必须有个 AIDL 接口做"合同"。
- 定了哪些方法:`isManagedDevice`、`checkOutgoingCall`、`maskNumber`、`reportCallEvent`(外呼)、`checkOutgoingSms`(短信)。
- 为什么:AIDL 是 Android 跨进程调用(Binder)的标准声明方式,编译后生成 `Stub`(服务端)和 `Proxy`(客户端)。

**`CollectionCallDecision` / `CollectionSmsDecision`(各 .aidl + .java)** — 决策结果的数据包
- 是什么:服务返回的结构体(Parcelable),装"允不允许、token、ticket、原因、剩余配额"。
- 为什么要 .aidl + .java 两个文件:Parcelable 对象要在 AIDL 里用,得先有一个 `.aidl` 做类型声明,再有 `.java` 做真正实现。所以文件计数里每个 Parcelable 记 2 个文件。

**`server/cuishou/CollectionPolicyService.java`** — 核心服务(跑在 system_server)
- 是什么:整套策略的大脑。`extends SystemService`,`onStart()` 里 `publishBinderService` 把自己注册成名为 `cuishou_collection_policy` 的 Binder 服务。
- 关键逻辑(读源码确认):
  - `checkOutgoingCall`:非受控→`allowed=true, displayToken=null`(**F7**:这里必须是 null,不能是真号,否则出口会把真号当 token 用);受控→查白名单+配额→建 token+ticket。
  - `reportCallEvent`:挂断时结算配额 + `mVault.releaseByTicket` 清映射(**F6**)。
  - `checkOutgoingSms`:非受控放行;受控→白名单→内容→配额,允许时当场扣 1 条。
- 为什么放 system_server:它要维护真号↔token 映射这种敏感状态,必须在一个受保护、单一的进程里,不能散在各 App。

**`server/cuishou/NumberVault.java`** — 真号↔token 保险箱
- 是什么:存"真号→token""token→真号""ticket→真号"三张映射表。
- 关键点(读源码确认):
  - `normalize()` 用 `PhoneNumberUtils.normalizeNumber` 归一化号码再做 key(**F3**:避免 `+86138...` 和 `138...` 被当成两个号)。
  - `mask()` 查不到映射时**返回原号(passthrough)**,不返回 `****`(**F1**:否则紧急号码、未登记号码会被误脱敏)。
  - `releaseByTicket()` 挂断时把 ticket + 真号↔token 一起删掉(**F6**:防止映射表无限增长 + 号码残留)。
- 为什么单独一个类:把"号码替换"这件事收口到一处,别的地方只调方法,不碰内部表。

**`server/cuishou/CuishouHoutaiStub.java`** — 后台占位桩
- 是什么:所有"该问公司催收服务端"的决策(白名单、配额、内容校验)暂时都走这里,方法名统一 `cuishouhoutaiXxx` 前缀。
- 现在的行为:全是安全默认 —— 配额返回 `-1`(不限)、校验恒通过。`cuishouhoutaiIsManagedDevice()` 读 `persist.sys.cuishou.managed`(**F7**)。
- 为什么:后台网络协议还没定,先用桩把接口形状固定下来,以后整类替换成真实网络实现,不动上层逻辑。

**`services/.../SystemServer.java`**(改动) — 开机注册服务
- 改了什么:在 `startOtherServices()` 里、`TelecomLoaderService` 之前,加 `mSystemServiceManager.startService(CollectionPolicyService.class)`。
- 为什么:SystemService 必须由 SystemServer 在开机时拉起来,否则服务不存在、谁也调不到。

**`sepolicy/private/service_contexts`**(改动) — 给服务名贴 SELinux 标签
- 改了什么:加一行 `cuishou_collection_policy u:object_r:cuishou_collection_policy_service:s0`,放在 `*` 通配前。
- 为什么:SELinux 下每个 Binder 服务名都要有类型标签,否则 servicemanager 拒绝注册。

**`sepolicy/private/cuishou_collection_policy.te`**(改动/新规则) — SELinux 放行规则
- 改了什么(读源码确认):声明 `cuishou_collection_policy_service` 类型;允许 `system_server` 注册(add find)—— Telecom 外呼代码同在 system_server,靠这条即可 find;允许 `radio`(phone,短信)查找(find);声明属性类型 `cuishou_prop` 并授权读写(system_server 读写、radio 读)。
- 为什么要跨域授权:短信代码在 radio 域、真跨进程,必须显式 `allow radio ... find`;外呼代码和服务同在 system_server,不需要额外跨域规则。
- 一个待定点(§6):属性到底由谁写,取决于你们用 Device Owner 还是 init 下发,得相应改 `set_prop` 的域。

**`sepolicy/private/property_contexts`**(改动) — 给属性贴标签
- 改了什么:加 `persist.sys.cuishou.managed u:object_r:cuishou_prop:s0`。
- 为什么:系统属性也要有 SELinux 类型,否则读写被拒。

### B. 外呼链路(Telecom,system_server 域)

**`telecom/cuishou/CollectionPolicyClient.java`** — Telecom 侧客户端
- 是什么:Telecom 调服务的包装类。`get()` 用 `ServiceManager.getService` + `Stub.asInterface` 拿到服务代理。
- 关键点:服务拿不到 / RemoteException 时走 `onServiceUnavailable()` —— **非受控设备 fail-open(返回 null,照常拨)**,**受控设备 fail-closed(返回拒绝决策)**(**F4**)。判定靠本地直接读 `persist.sys.cuishou.managed`。
- 为什么 fail-closed:催收设备上万一服务挂了,宁可打不出去,也不能漏号。

**`telecom/Call.java`**(改动) — 在通话对象上挂 token/ticket
- 改了什么:加 `mCollectionToken` / `mCollectionTicket` 两个字段 + get/set。
- 为什么:就是 F2 说的"准入时拿到、挂在 Call 上、各出口直接读"的载体。

**`telecom/CallsManager.java`**(改动) — 准入钩子 + 挂断结算
- 改了什么(两处):
  1. `placeOutgoingCall()`:SCHEME_TEL 且非紧急时调 `checkOutgoingCall`;拒绝→`markCallAsDisconnected(CANCELED)`+移除;允许→把 token/ticket 存到 Call。
  2. `setCallState()`:状态变成 DISCONNECTED/ABORTED 且有 ticket→`reportCallEvent(ticket, DISCONNECTED)`,然后清 ticket。
- 为什么选这两个点:`placeOutgoingCall` 是外呼的总入口(准入最该在这);`setCallState` 是所有挂断的必经点(结算最可靠)。紧急呼叫在钩子前就豁免,保证能报警。

**`telecom/ParcelableCallUtils.java`**(改动) — 发给 UI/蓝牙/Auto 前换号
- 改了什么:`toParcelableCall()` 里,若有 token 且 handle 是 tel,把 handle 换成 `tel:token`。
- 为什么:InCallService(拨号器 UI、蓝牙车机、Android Auto)都靠 `ParcelableCall` 拿号码,这一处换掉,三类客户端一起覆盖。

**`telecom/CallLogManager.java`**(改动) — 通话记录换号 + 防 CallerInfo 泄露
- 改了什么:`logNumber` 换成 token;并且**脱敏时跳过 `setCallerInfo`**(**F5**)。
- 为什么跳过 CallerInfo:读 CallLog 源码发现,CallerInfo 会把 `CACHED_NAME`(联系人名)写进记录,`updateNormalizedNumber` 甚至会拿号码反写回联系人 —— 不跳过就等于从另一条路泄露了真号/身份。

**`telecom/PhoneStateBroadcaster.java`**(改动) — 状态广播换号
- 改了什么:`sendPhoneStateChangedBroadcast()` 里把 handle 换成 token。
- 为什么:PHONE_STATE 广播别的 App 能收到,不换就等于把真号广播出去。

### C. 短信链路(Telephony,radio 域)

**`telephony/cuishou/CollectionPolicyClient.java`** — Telephony 侧客户端
- 是什么:和 Telecom 侧那个同名类,但**分属不同模块、各自独立实现**(共用一个 system_server 服务),这里用 `android.telephony.Rlog` 打日志。
- 关键点:同样 fail-open / fail-closed + 本地读属性。

**`frameworks/opt/telephony/.../IccSmsInterfaceManager.java`**(改动) — 4 个发送口拦截
- 改了什么:`sendTextInternal`、`sendMultipartTextWithOptions`、`sendStoredText`、`sendStoredMultipartText` 四处,发送前调 `checkOutgoingSms`,`!allowed` 就 `returnUnspecifiedFailure` 并 return。
- 为什么是这 4 个:它们是框架里 4 条并列的发短信入口,全堵上才没有旁路(尤其 `sendStored*` 是容易被忽略的绕过口)。

## 8.5 建议的看码路线(新人上手)

1. 先看 `ICollectionPolicyService.aidl` —— 一眼看懂"有哪些能力"。
2. 再看 `CollectionPolicyService.java` —— 大脑怎么决策。
3. 看 `NumberVault.java` —— 理解 token/ticket 怎么生怎么灭(配合 F1/F3/F6)。
4. 外呼:`CallsManager.java`(两个钩子)→ 三个出口文件(ParcelableCallUtils / CallLogManager / PhoneStateBroadcaster)。
5. 短信:`IccSmsInterfaceManager.java` 四个口。
6. 最后看两个 `CollectionPolicyClient.java` —— 理解 fail-open/closed 这个"兜底哲学"。

搜索技巧:全仓 `grep -rn "cuishoudingzhi"` 能定位所有对既有文件的插入点(都用 `// cuishoudingzhi-begin/end` 成对包裹)。

## 8.6 速查表:文件 → 编译模块 / 运行进程 / SELinux 域

> **读表前先看这条纠正(已实际查证)**:之前把 **Telecom 当成 `system_app` 域是错的**。
> Telecomm 的 `AndroidManifest.xml` 把 `android:process="system"` 加在 `<application>` 上,
> `"system"` 进程即 **system_server**,被绑定的 `TelecomService` 继承该进程。
> 所以 Telecom 的全部外呼改动**运行在 system_server 进程 / system_server 域**(只有 `:ui` 组件是独立进程)。
> 功能上不受影响(`allow system_server ... {add find}` 已覆盖),全文 "system_app 域" 措辞已改为 "system_server";
> `.te` 里原先多余的 `allow system_app ... find` 与 `get_prop(system_app, ...)` 两条**已删除**。短信侧(radio 域)无误。

概念先厘清:

- **编译模块** = 这份 `.java` 编进哪个 jar / app(编译期)。
- **运行进程** = 跑起来后这段代码在哪个进程里执行(运行期)。
- **SELinux 域** = 该进程的安全域,决定它能 find 哪些服务、读写哪些属性。
- 三者不一定对应:同一个 `framework.jar` 被加载进**所有**进程,所以里面的类"在哪个域"取决于谁在用它。

| 文件 | 编译模块 | 运行进程 | SELinux 域 | 备注 |
|---|---|---|---|---|
| `ICollectionPolicyService.aidl` | framework.jar | 加载进所有进程 | 随调用方 | 生成 Stub(服务端)/Proxy(客户端) |
| `CollectionCallDecision` (.aidl+.java) | framework.jar | 随使用方 | N/A(数据类) | 跨 Binder 传输的决策包 |
| `CollectionSmsDecision` (.aidl+.java) | framework.jar | 随使用方 | N/A(数据类) | 同上 |
| `CollectionPolicyService.java` | **services.jar** | **system_server** | system_server | 服务本体,`publishBinderService` |
| `NumberVault.java` | services.jar | system_server | system_server | 真号↔token 状态,只在服务进程内 |
| `CuishouHoutaiStub.java` | services.jar | system_server | system_server | 后台桩,读受控开关属性 |
| `SystemServer.java` | services.jar | system_server | system_server | 开机 `startService` 注册 |
| `Call.java` | **Telecom app** | **system_server**✳ | **system_server** | 存 token/ticket 的载体 |
| `CallsManager.java` | Telecom app | system_server✳ | system_server | 外呼准入钩子 + 挂断结算 + 来电拒接 |
| `ParcelableCallUtils.java` | Telecom app | system_server✳ | system_server | 发 InCallService 前换 token |
| `CallLogManager.java` | Telecom app | system_server✳ | system_server | 通话记录换 token + 丢 CallerInfo |
| `PhoneStateBroadcaster.java` | Telecom app | system_server✳ | system_server | 状态广播换 token |
| `telecom/cuishou/CollectionPolicyClient.java` | Telecom app | system_server✳ | system_server | Telecom 侧 client |
| `IccSmsInterfaceManager.java` | **telephony-common** | **com.android.phone** | **radio** | 发送 4 funnel 拦截 |
| `InboundSmsHandler.java` | **telephony-common** | **com.android.phone** | **radio** | 来信拦截(`processMessagePart`,`filterSms` 前) |
| `telephony/cuishou/CollectionPolicyClient.java` | telephony-common | com.android.phone | radio | 短信侧 client(与 Telecom 侧同名、各自独立) |
| `service_contexts` / `property_contexts` / `cuishou_collection_policy.te` | sepolicy(进镜像) | N/A(内核策略) | — | 不是进程;定义类型 + 授权 |

✳ **Telecom 全部核心组件跑在 system_server 进程**(application `process="system"`)。这是本次查证纠正的点。

一眼看懂的跨进程关系:

```
          system_server 进程 / system_server 域
   ┌──────────────────────────────────────────────┐
   │  CollectionPolicyService (services.jar)        │  ← 服务本体
   │  NumberVault / CuishouHoutaiStub               │
   │                                                │
   │  Telecom 外呼代码 (Telecom app, 同进程)         │  ← 同在 system_server!
   │   CallsManager / ParcelableCallUtils / ...     │     直接 find 本进程发布的服务
   └──────────────────────────────────────────────┘
                     ▲ Binder(find + 调用)
                     │ 跨进程
   ┌─────────────────┴────────────────┐
   │  com.android.phone 进程 / radio 域 │
   │   IccSmsInterfaceManager          │  ← 短信代码,真·跨进程调 system_server
   │   telephony 侧 CollectionPolicyClient
   └───────────────────────────────────┘
```

对 SELinux 的直接含义:

- 外呼:Telecom 和服务**同进程同域(system_server)**,`find` 走 `allow system_server ... {add find}`,属性读走 `get_prop(system_server, cuishou_prop)` —— 都已授。
- 短信:phone 进程是 **radio 域、真跨进程**,所以必须有 `allow radio ... find` + `get_prop(radio, cuishou_prop)` —— 已授,正确。
- 结论:原 `.te` 里 system_app 相关两行对本方案无用,**已删除**(合回后随 sepolicy 过一遍 neverallow/build 验证);删除不影响功能。
