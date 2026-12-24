# Android Binder 机制深度解析

> 这不是源码的堆砌，而是试图把每一个"为什么"讲清楚。

---

## 阅读建议

Binder 的知识结构是网状的，每个节点都和其他好几个节点有依赖关系。但文档只能线性地从上往下写。如果你从头读到尾感觉"走神了"、"不知所云"，这不是你的问题，是这个知识本身的结构造成的。

**推荐的学法：不要从底层往上学，而是从一个你能运行的具体场景出发，遇到什么疑问就往下挖一层。**

```
第一轮：先"能用"
  自己写一个 AIDL demo，Client APP + Server APP
  bindService 调通，跑起来

第二轮：搞定"AIDL 生成了什么"
  打开 build 目录，逐行读生成的 Stub 和 Proxy 代码

第三轮：搞定"数据怎么过去的"
  带着问题追 transact() 之后经过了哪些站点

第四轮：搞定驱动的路由和 mmap
  带着具体问题看驱动的 binder_transaction() 那几十行

第五轮：搞定全局图景
  ServiceManager 怎么启动、系统服务怎么注册、四大组件怎么用 Binder
```

每一步你都有一个具体的问题在驱动你，大脑有目标就不会走神。永远带着问题找答案，不要从第一行读到最后一行。

---

## 目录

- [第一章 从 Linux 说起——为什么需要跨进程通信](#第一章-从-linux-说起为什么需要跨进程通信)
- [第二章 Binder 的设计哲学](#第二章-binder-的设计哲学)
- [第三章 Binder 驱动——一切的基石](#第三章-binder-驱动一切的基石)
- [第四章 核心机制：mmap 与一次拷贝](#第四章-核心机制mmap-与一次拷贝)
- [第五章 Native 层——C++ 的 Binder 架构](#第五章-native-层c-的-binder-架构)
- [第六章 一次完整 Binder 调用的全过程（逐步标注进程与态）](#第六章-一次完整-binder-调用的全过程逐步标注进程与态)
- [第七章 Java 层——Framework 的 Binder 封装](#第七章-java-层framework-的-binder-封装)
- [第八章 Android 系统启动与 Binder 驱动的生命线](#第八章-android-系统启动与-binder-驱动的生命线)
- [第九章 服务的注册与获取](#第九章-服务的注册与获取)
- [第十章 AIDL 的原理——自动生成的 Binder 代码](#第十章-aidl-的原理自动生成的-binder-代码)
- [第十一章 Binder 与四大组件](#第十一章-binder-与四大组件)
- [第十二章 Binder 通信协议](#第十二章-binder-通信协议)
- [第十三章 Binder 的线程管理](#第十三章-binder-的线程管理)
- [第十四章 数据传输限制与缓冲区内存管理](#第十四章-数据传输限制与缓冲区内存管理)
- [第十五章 Binder 的死亡通知机制](#第十五章-binder-的死亡通知机制)
- [第十六章 Android 中共享内存的使用场景](#第十六章-android-中共享内存的使用场景)
- [第十七章 IPC 方式选型指南](#第十七章-ipc-方式选型指南)
- [附录A AMS 与 ActiveServices 的关系](#附录a-ams-与-activeservices-的关系)
- [附录B 如何阅读 AMS 等系统服务源码](#附录b-如何阅读-ams-等系统服务源码)
- [附录C 用 adb 观察 Binder 线程](#附录c-用-adb-观察-binder-线程)

---

## 第一章 从 Linux 说起——为什么需要跨进程通信

### 1.1 进程隔离：安全的代价

要理解 Binder，必须先理解一个根本问题：**为什么进程之间不能直接通信？**

Linux 为每个进程分配了独立的**虚拟地址空间**。进程 A 看到的内存地址 `0x12345678`，和进程 B 看到的 `0x12345678`，虽然数字一样，但它们映射到的物理内存完全不同。这就像两栋楼里都有"301室"，但住的是不同的人。

操作系统通过 **MMU（内存管理单元）** 维护每个进程的页表，完成虚拟地址到物理地址的映射。一个进程根本无法构造出一个地址去访问另一个进程的内存——MMU 不允许。

这种机制叫做**进程隔离**，它保证了系统的安全性和稳定性：一个 APP 崩溃了，不会把别的 APP 一起带走。但代价是：两个进程之间要交换数据，必须借助操作系统提供的特殊通道。

### 1.2 用户空间与内核空间——地址空间的划分

Linux 把进程的虚拟地址空间分成两部分：

```
高地址 ┌──────────────────────┐
       │     内核空间          │  所有进程共享同一份内核映射
       │   (Kernel Space)      │  只有内核态代码才能访问
       ├──────────────────────┤  ← 分界线（32位系统一般在3GB处）
       │     用户空间          │  每个进程独立
       │   (User Space)        │  应用程序的代码和数据在这里
低地址 └──────────────────────┘
```

**关键认知：内核空间不是一个独立的"存储"概念，而是"地址空间"概念。** 它和用户空间一样，都是虚拟地址范围，最终都通过页表映射到物理内存（RAM）。它们不是不同的存储硬件，只是同一块 RAM 上的不同映射区域。

每个进程的页表都包含内核空间的映射，而且所有进程页表中内核空间部分**指向同一片物理内存**。这就是为什么内核空间可以作为进程间通信的"中转站"——虽然进程 A 和进程 B 的用户空间指向不同的物理页，但它们的内核空间指向的是同一片物理页。

### 1.3 用户态与内核态——CPU 的权限级别

**"用户空间/内核空间"和"用户态/内核态"是完全不同维度的概念，这是很多人搞混的地方。**

- **"用户空间/内核空间"** 回答的是 **"地址在哪个范围"**，是虚拟内存的划分
- **"用户态/内核态"** 回答的是 **"CPU 当前处于什么权限级别"**，是 CPU 运行状态的区分

CPU 有不同的运行模式（x86 上叫 Ring，ARM 上叫 Exception Level）：

```
Ring 0（内核态 / Kernel Mode）
  - CPU 可以执行所有指令，包括特权指令
  - 可以访问所有内存地址（用户空间 + 内核空间）
  - 可以操作硬件、修改页表、控制中断

Ring 3（用户态 / User Mode）
  - CPU 只能执行非特权指令
  - 只能访问用户空间的地址
  - 试图访问内核空间地址 → CPU 硬件触发异常（段错误）
```

两者的关系是：**CPU 处于用户态时，MMU 硬件禁止访问内核空间地址；切换到内核态后，同一张页表、同一个映射，现在就能访问了。** 不是"给了钥匙才能看到门"，而是"门一直在那里，只是门锁认你的权限等级"。

更准确地说，每个页表条目（PTE）除了记录"虚拟页 → 物理页"的映射关系外，还有一组**权限位**（如 ARM 上的 AP 位）。内核空间的页表条目标记为"仅内核态可访问"，CPU 在用户态执行时，MMU 遇到这种条目会直接拒绝访问。

### 1.4 进入内核态时仍然是"你自己的进程"

这是一个极其重要、但极容易搞混的点：**进入内核态不是切换到了某个"内核进程"，而是同一个进程的 CPU 权限级别提升了。**

当你的进程调用 `open("/dev/binder")` 时：

```
你的进程（PID=1234）

  用户态代码：fd = open("/dev/binder", O_RDWR);
     ↓
  触发 syscall 指令
     ↓
  ┌─────────────────────────────────────────────┐
  │  CPU 从用户态切换到内核态                      │
  │  但当前进程仍然是 PID=1234！                   │
  │  只是 CPU 的权限提升了，可以访问内核空间了       │
  └─────────────────────────────────────────────┘
     ↓
  内核态代码：sys_open() → binder_open()
     内核代码运行在 PID=1234 的进程上下文中
     current->pid 仍然是 1234
     ↓
  ┌─────────────────────────────────────────────┐
  │  内核代码执行完毕，CPU 从内核态切回用户态       │
  │  进程仍然是 PID=1234                          │
  └─────────────────────────────────────────────┘
     ↓
  用户态代码继续执行，拿到 fd
```

这就好比你在公司里，平时只能进普通办公区（用户态），但当你需要去档案室拿文件时（系统调用），保安给你刷了一张临时门禁卡（切换到内核态），你进去拿完文件后门禁卡收回（切回用户态）。从头到尾都是你这个人在操作，只是权限临时变了。

### 1.5 内核态没有进程隔离——理解 Binder 的关键

**这一节是理解 Binder 跨进程通信的根本前提。**

用户态下 A 和 B 是完全隔离的，互相看不见。但**一旦进入内核态，整个内核就是一个共享的大空间**，所有进程的数据结构内核都能直接访问：

```
┌─────────────────────────────────────────────────┐
│                   内核空间                        │
│                                                  │
│     所有进程的 task_struct、binder_proc、         │
│     等待队列 …… 都在这里，内核代码随意访问         │
│                                                  │
│   binder_proc_A    binder_proc_B    binder_proc_C│
│   task_struct_A    task_struct_B    task_struct_C │
│                                                  │
│   不管当前是谁的线程在执行，                       │
│   只要在内核态，都能操作上面所有结构体              │
│                                                  │
├──────────────────┬──────────────────┬────────────┤
│    进程 A 用户空间 │   进程 B 用户空间  │  进程 C …  │
│    只能看到自己    │   只能看到自己     │            │
│    的内存         │   的内存          │            │
└──────────────────┴──────────────────┴────────────┘
```

**进程隔离是内核给用户态制造的"幻觉"。一旦进入内核态，一切隔离都不存在了。** 这不是 Binder 特有的，所有 Linux IPC（pipe、socket、signal）都是同一个原理——靠内核态代码跨进程操作数据结构。

这就好比一个大型公司（内核），里面有很多部门（进程）。各部门有门禁（用户态隔离），A 的员工进不了 B 的办公区。但公司的行政人员（内核态代码）有万能卡，所有办公区都能进。Binder 驱动中 A 的线程进入内核态后，就像行政人员一样，可以直接操作 B 的数据结构、向 B 的队列写数据、修改 B 的线程状态使其唤醒。

### 1.6 用户态/内核态切换的三种触发场景

从 CPU 角度，用户态 → 内核态的切换**有且只有三种触发方式**：

```
触发方式          谁触发的            典型例子
────────────────────────────────────────────────────
① 系统调用       用户程序主动触发      open / mmap / ioctl / read / write
  (syscall)      "我需要内核帮我做事"  fork / clone / exit / kill

② 硬件中断       外部硬件设备触发      网卡收到数据包
  (interrupt)    "有事件需要内核处理"  键盘按下按键
                                      磁盘读写完成
                                      定时器到期（时钟中断）

③ 异常           CPU 自身触发          访问未映射的地址 → Page Fault
  (exception)    "执行指令时出问题"    除以零
                                      执行非法指令
                                      缺页异常（可能是正常的按需分配）
```

注意缺页异常（Page Fault）并不总是"错误"。Linux 的按需分配机制就是故意不提前分配物理页，等程序真正访问时触发 Page Fault，内核再分配——这是正常流程。后面讲 mmap 时会再次用到这个知识。

### 1.7 代码调用链中的切换节点

以 Binder 的初始化为例，从 Java 到最终进入内核态，**到底是在哪一条指令上发生切换的**：

```
Java 层
│  （某处触发 ProcessState 初始化）
│                                    全部在用户态
JNI 层                               ↓↓↓↓↓↓↓↓↓↓
│  android_os_BinderInternal_xxx()
│                                    仍然在用户态
Native C++ 层                        ↓↓↓↓↓↓↓↓↓↓
│  ProcessState::ProcessState() {
│      mDriverFD = open("/dev/binder", O_RDWR);
│                    │
│                    ↓
│              libc 的 open() 函数内部：
│              ┌─────────────────────────────┐
│              │  mov  x8, #56   // 系统调用号 │  ← 还是用户态
│              │  svc  #0        // ★就这条！  │  ← ARM 的 svc 指令
│              └──────────┬──────────────────┘     x86 上是 syscall
│                         │
│  ══════════ 用户态 / 内核态 分界线 ══════════
│                         ↓
│  Kernel：sys_open() → binder_open()
│  ══════════ 内核态 / 用户态 分界线 ══════════
│                         ↓
│              libc open() 拿到返回值 fd
│
│      mVMStart = mmap(...);  // 同样的过程：libc → svc → 内核
│  }
```

**结论：Java → JNI → Native C++ → libc 函数调用，全程都是用户态，只是普通的函数调用。真正的用户态/内核态切换只发生在 libc 函数内部的那一条 `svc`（ARM）或 `syscall`（x86）指令上。**

### 1.8 传统 IPC 的两次拷贝

基于上述原理，传统的 IPC（如管道、消息队列、Socket）的数据流是这样的：

```
进程A（发送方）                内核空间                 进程B（接收方）

   用户态 buffer    ─────>   内核态 buffer    ─────>    用户态 buffer
                copy_from_user()          copy_to_user()
                    第1次拷贝                 第2次拷贝
```

每次通信要拷贝两次数据。对于频繁的、小数据量的通信（比如 Android 里 APP 和系统服务之间每秒可能几十上百次的交互），这个开销是可观的。

---

## 第二章 Binder 的设计哲学

### 2.1 五个维度的考量

Android 基于 Linux 内核，Linux 本身提供了管道、共享内存、信号、消息队列、Socket 等多种 IPC。为什么还要"另起炉灶"搞一个 Binder？

| 维度 | Binder 的优势 |
|------|--------------|
| **性能** | 数据拷贝只需 **1次**（管道/消息队列/Socket 需 2 次，共享内存 0 次但复杂度高） |
| **稳定性** | 基于 C/S 架构，Client 和 Server 相对独立；共享内存虽快但多进程同步非常复杂 |
| **安全性** | 传统 IPC 无法可靠获取对方 UID/PID；Binder 为每个 APP 分配 UID，驱动层可做权限校验 |
| **语言亲和** | 将跨进程通信转化为"对远程对象调用方法"，天然契合 Java 面向对象思想 |
| **开源协议** | Linux 内核 GPL 有传染性；Binder 基于 OpenBinder，采用 Apache-2.0，规避 GPL |

### 2.2 核心设计思想

**思想一：像调用本地方法一样调用远程方法**

Binder 引入了**代理模式（Proxy Pattern）**：Server 端有真实对象，Client 端有代理对象，两者实现相同接口。Client 调用代理的方法，代理内部自动完成 IPC，调用到 Server 的真实方法。

**思想二：用 C/S 架构组织一切**

Android 中的系统服务全部以 Server 形式存在，APP 作为 Client 来使用。Server 可以校验 Client 的 UID/PID，实现权限控制。

**思想三：一个注册中心管理所有服务**

ServiceManager 充当"电话簿"，Server 注册自己，Client 通过名字查找。

### 2.3 整体架构

Binder 采用 **分层架构** 和 **C/S 模型**，从上到下分为四层：

```
┌─────────────────────────────────────────────────┐
│            应用层（Application）                 │
│   Activity / Service / ContentProvider / AIDL    │
├─────────────────────────────────────────────────┤
│         Framework 层（Java）                     │
│  BinderProxy / Binder / ServiceManager(Java)     │
│  ActivityManager / WindowManager / PackageManager│
├─────────────────────────────────────────────────┤
│           Native 层（C++）                       │
│  BpBinder(客户端) / BBinder(服务端)              │
│  ProcessState / IPCThreadState                   │
│  ServiceManager(Native)                          │
├─────────────────────────────────────────────────┤
│         内核层（Kernel）                         │
│  /dev/binder  Binder Driver                      │
│  binder_proc / binder_node / binder_ref          │
│  binder_thread / binder_transaction              │
└─────────────────────────────────────────────────┘
```

四个核心角色：

1. **Client 进程**：服务的使用方，持有 Server 的代理对象（BinderProxy / BpBinder）
2. **Server 进程**：服务的提供方，持有 Binder 实体对象（Binder / BBinder）
3. **ServiceManager 进程**：服务的"电话簿"，负责注册和查询；handle 固定为 0
4. **Binder 驱动**：运行在内核空间的虚拟设备（`/dev/binder`），负责跨进程数据中转

关键认知：Client、Server、ServiceManager 三者之间**不直接交互**，所有通信都必须经过 Binder 驱动。三者都在用户空间，Binder 驱动在内核空间，跨越用户空间和内核空间需要通过 `open()`、`mmap()`、`ioctl()` 系统调用。

---

## 第三章 Binder 驱动——一切的基石

Binder 驱动是整个机制最核心的部分。它是一个运行在 Linux 内核空间的**虚拟字符设备**——不操作任何真实硬件，所有工作都是内存操作。

**整个 Android 系统只有一个 Binder 驱动**，它是内核模块，开机时加载，所有进程共用。每个进程做的是 open 同一个驱动文件，拿到各自的 fd：

```
进程A:  fd_a = open("/dev/binder")   ──┐
                                       │
进程B:  fd_b = open("/dev/binder")   ──┼──▶  内核中同一个 binder 驱动
                                       │
进程C:  fd_c = open("/dev/binder")   ──┘
```

类比：就像多个人同时打开同一个数据库，每人拿到自己的连接（fd），但数据库只有一个。

### 3.1 驱动的注册：binder_init

系统启动时，内核加载 Binder 驱动模块，执行 `binder_init()`：

```
源码位置：drivers/android/binder.c

binder_init()
    ├── 创建内核工作队列 binder_deferred_workqueue
    ├── 创建 debugfs 调试目录 /sys/kernel/debug/binder/
    ├── init_binder_device("binder")      → 创建 /dev/binder
    ├── init_binder_device("hwbinder")    → 创建 /dev/hwbinder   (HIDL 用)
    └── init_binder_device("vndbinder")   → 创建 /dev/vndbinder  (vendor 进程用)
          每次调用都会：
          ├── kzalloc(binder_device)  含内嵌的 binder_context
          ├── 设置文件操作函数表 binder_fops:
          │     .open    = binder_open
          │     .mmap    = binder_mmap
          │     .ioctl   = binder_ioctl
          │     .release = binder_release
          │     .poll    = binder_poll
          └── misc_register() → 注册为 misc 设备
```

#### binder_device 与 binder_context——驱动的全局数据结构

每个 binder 设备节点背后是一个 `binder_device` 结构体，其中**内嵌了** `binder_context`。`binder_context` 是整个 Binder 域的全局共享状态，最核心的作用是记录"谁是这个域的 ServiceManager"：

```c
// drivers/android/binder_internal.h

struct binder_context {
    struct binder_node *binder_context_mgr_node;  // context manager 的 binder_node
    struct mutex context_mgr_node_lock;            // 保护上面这个字段的锁
    kuid_t binder_context_mgr_uid;                 // context manager 的 UID（权限校验用）
};

struct binder_device {
    struct hlist_node hlist;
    struct miscdevice miscdev;      // misc 设备描述
    struct binder_context context;  // ★ 直接内嵌，不是指针！
                                    // binder_device 分配时 context 自动跟着分配
};
```

**关键认知：`binder_context` 不是单独分配的，它是 `binder_device` 的一个内嵌成员。一个 `binder_device` 对应一个 `binder_context`，所有打开同一设备的进程共享同一个 `binder_context`。** 这是后面理解"任何进程如何通过 handle=0 找到 ServiceManager"的前提（详见第 8.5 节）。

#### 关键源码

```c
// drivers/android/binder.c

static int __init binder_init(void)
{
    int ret;
    // 创建内核工作队列，用于处理延迟工作
    binder_deferred_workqueue = create_singlethread_workqueue("binder");

    // ★ 为每个 binder 域创建独立的设备（简化展示——真实代码用
    //   strsep 解析模块参数 "binder,hwbinder,vndbinder" 循环调用）
    init_binder_device("binder");      // → /dev/binder     + 自己的 binder_context
    init_binder_device("hwbinder");    // → /dev/hwbinder   + 自己的 binder_context
    init_binder_device("vndbinder");   // → /dev/vndbinder  + 自己的 binder_context

    return 0;
}

static int __init init_binder_device(const char *name)
{
    struct binder_device *binder_device;

    // 分配 binder_device（context 作为成员一起分配）
    binder_device = kzalloc(sizeof(*binder_device), GFP_KERNEL);
    // kzalloc 清零，所以 context.binder_context_mgr_node = NULL

    binder_device->miscdev.name = name;
    binder_device->miscdev.fops = &binder_fops;

    misc_register(&binder_device->miscdev);  // 注册设备节点

    return 0;
}

// 标记为 device_initcall，内核启动时自动调用
device_initcall(binder_init);
```

此时三个设备已就绪，每个设备拥有独立的 `binder_context`（`binder_context_mgr_node` 均为 NULL），但**没有任何进程连接**。驱动只是在内核中注册了自己，等着被 open。

### 3.2 打开驱动：binder_open —— fd 的诞生

每个使用 Binder 的进程调用 `open("/dev/binder")` 后，驱动创建 `binder_proc` 结构体——这是驱动为当前进程分配的"身份证"。

```c
// drivers/android/binder.c
static int binder_open(struct inode *nodp, struct file *filp)
{
    struct binder_proc *proc;

    // ★★★ 关键：从文件节点中取出 binder_device ★★★
    // filp->private_data 此时指向 miscdev（misc_register 设置的）
    // container_of 通过成员指针反推出包含它的 binder_device
    struct binder_device *dev = container_of(filp->private_data,
                                              struct binder_device, miscdev);

    // 1. 为这个进程分配 binder_proc 结构体
    proc = kzalloc(sizeof(*proc), GFP_KERNEL);

    // 2. 记录进程信息
    get_task_struct(current->group_leader);
    proc->tsk = current->group_leader;
    proc->pid = current->group_leader->pid;

    // ★★★ 关键：把设备级的 context 赋给进程级的 proc ★★★
    // 所有打开同一个 /dev/binder 的进程，拿到的 context 指向同一个地址
    // 这是后续所有进程能通过 handle=0 找到 ServiceManager 的根本原因
    proc->context = &dev->context;

    // 3. 初始化各种数据结构
    INIT_LIST_HEAD(&proc->todo);           // 待处理队列
    init_waitqueue_head(&proc->wait);       // 等待队列（线程在这里睡眠）
    proc->threads = RB_ROOT;               // 线程红黑树
    proc->nodes = RB_ROOT;                 // 实体红黑树
    proc->refs_by_desc = RB_ROOT;          // 引用红黑树（按 handle）
    proc->refs_by_node = RB_ROOT;          // 引用红黑树（按 node）

    // ★★★ 覆盖 private_data：从 miscdev 变为 binder_proc ★★★
    // 之后每次 ioctl/mmap，驱动通过 filp->private_data 直接拿到 proc
    filp->private_data = proc;

    // 4. 加入全局进程链表（驱动管理所有打开它的进程）
    mutex_lock(&binder_procs_lock);
    hlist_add_head(&proc->proc_node, &binder_procs);
    mutex_unlock(&binder_procs_lock);

    return 0;
}
```

`binder_proc` 完整结构：

```
binder_proc (内核为每个打开驱动的进程创建一个)
├── pid                  // 进程 PID
├── tsk                  // 指向进程的 task_struct（进程控制块）
├── threads              // 红黑树：该进程的所有 binder 线程
├── nodes                // 红黑树：该进程持有的所有 Binder 实体
├── refs_by_desc         // 红黑树：Binder 引用（按 handle 排序）
├── refs_by_node         // 红黑树：Binder 引用（按 node 排序）
├── todo                 // 待处理的工作队列
├── wait                 // 等待队列（binder 线程在这里睡眠等待唤醒）
├── alloc                // 内存分配器（管理 mmap 的缓冲区）
│   ├── buffer           // 内核缓冲区起始地址
│   ├── buffer_size      // 缓冲区大小
│   └── buffers          // 已分配的缓冲区链表（像 malloc 管理堆一样）
├── max_threads          // 最大线程数
├── requested_threads    // 已请求待创建的线程数
├── ready_threads        // 空闲等待中的线程数
├── context              // ★ 指向 binder_context（设备级全局共享）
│                        // 所有打开同一 /dev/binder 的进程指向同一个
│                        // 通过它找到 ServiceManager 的 binder_node
├── inner_lock           // 自旋锁：保护线程列表、todo 队列等
├── outer_lock           // 自旋锁：保护节点、引用等
└── proc_node            // 全局进程链表节点
```

### 3.3 fd 到底是什么？——从数字到内核对象的三级链路

`open` 返回的 fd（file descriptor）本身就是一个 **int 数字**（比如 7）。但它不是随便的数字，而是当前进程的**文件描述符表的数组下标**。

#### 每个进程有一张独立的文件描述符表

```
进程 A 的 task_struct（进程控制块）
    │
    └── files_struct（文件描述符表）
          │
          └── fd_array[]   ← 一个数组，fd 就是下标
              ┌─────┬───────────────────────────┐
              │ [0] │ → struct file (stdin)      │
              │ [1] │ → struct file (stdout)     │
              │ [2] │ → struct file (stderr)     │
              │ [3] │ → struct file (某个日志文件) │
              │ ... │                             │
              │ [7] │ → struct file (/dev/binder) │ ← fd=7 指向这里
              └─────┴───────────────────────────┘
```

所以 `fd = 7` 的意思是："去当前进程的文件描述符表里，找第 7 号槽位对应的 `struct file`"。

#### 三级链式结构：fd → struct file → binder_proc

```
fd (int 7)
 │
 │  通过当前进程的 fd_array[7]
 ▼
struct file                          ← 第一层：文件对象
 │
 ├── f_op = &binder_fops             指向驱动的操作函数表
 │     ├── .open    = binder_open
 │     ├── .release = binder_release
 │     ├── .mmap    = binder_mmap
 │     ├── .unlocked_ioctl = binder_ioctl
 │     └── .poll    = binder_poll
 │
 └── private_data = binder_proc*     ← ★ 关键！binder_open 时写入的
       │
       ▼
struct binder_proc                   ← 第二层：进程在驱动中的身份
       │
       ├── pid = 18388               进程 PID
       ├── tsk = task_struct*        指向进程的 task_struct
       ├── threads (红黑树)           该进程的所有 binder 线程
       ├── nodes (红黑树)             该进程的所有 binder 实体
       ├── refs_by_desc (红黑树)      该进程持有的所有远端引用
       ├── todo (链表)               待处理的事务队列
       │     │
       │     ▼
       └── binder_transaction        ← 第三层：具体的事务
             ├── from (发起方线程)
             ├── to_proc (目标进程)
             ├── to_thread (目标线程)
             ├── buffer (数据缓冲区)
             └── code (调用方法编号)
```

之后每次 `ioctl` 调用，驱动就能通过 `private_data` 立刻找到是谁：

```c
static long binder_ioctl(struct file *filp, unsigned int cmd, unsigned long arg)
{
    // 通过 private_data 直接拿到调用者的 binder_proc
    struct binder_proc *proc = filp->private_data;

    // 现在就知道：这个 ioctl 是哪个进程发的
    // proc->pid, proc->threads, proc->nodes ... 全都有了

    switch (cmd) {
        case BINDER_WRITE_READ:
            binder_ioctl_write_read(filp, cmd, arg, proc);
            break;
        // ...
    }
}
```

一句话串起来：**fd → struct file → file.private_data → binder_proc → 找到进程的一切 binder 状态**。

#### fd 为什么不能跨进程使用？

因为 **fd 不是全局编号，而是每个进程各自的数组下标**。每个进程有自己独立的 fd_array：

```
进程 A 的 fd_array              进程 B 的 fd_array
[5] → struct file (/dev/binder)  [5] → struct file (某个 pipe)
      → binder_proc_A                  → 和 binder 毫无关系
```

你把数字 `5` 传给进程 B，B 拿着 `5` 去自己的表里查，查到的是一个 pipe，根本不是 binder。就像你住在小区A的7号楼，把"7"告诉住在小区B的朋友，他去找7号楼，找到的是他们小区的7号楼。

内核每次 ioctl 调用时，取 fd 的方式是：

```c
long sys_ioctl(unsigned int fd, unsigned int cmd, unsigned long arg)
{
    // current 是内核全局变量，永远指向"当前正在执行的进程"
    struct file *f = current->files->fd_array[fd];
    //                ^^^^^^^^
    //                当前进程自己的表！
    f->f_op->unlocked_ioctl(f, cmd, arg);
}
```

`current` 永远指向调用者自己的进程，所以不存在"拿别人的 fd 查到别人的数据"。

#### 那有没有办法真正跨进程传递 fd？

有，但不能靠传数字，需要通过**特殊机制**让内核帮你复制：

```
进程A 有 fd=5 指向一块共享内存
    │
    ▼
通过 Binder 发送这个 fd（flat_binder_object, type=BINDER_TYPE_FD）
    │
    ▼
内核 Binder 驱动介入:
    ├── 从 A 的 fd_array[5] 取出 struct file
    ├── 在 B 的 fd_array 中找一个空位（比如 [9]）
    ├── 把同一个 struct file 指针放进去
    └── 告诉 B: "你的 fd=9 就是 A 传给你的那个"

进程B 拿到 fd=9
B.fd_array[9] → 和 A.fd_array[5] 指向同一个 struct file
注意：数字变了（A 是 5，B 是 9），因为各自表里空位不同
```

这是内核在内核态完成的操作，不是用户态传个数字就能做到的。

### 3.4 内核空间共享内存的并发安全

多个进程都能通过系统调用进入内核态访问内核空间，这会不会有并发安全问题？

**第一层防线：应用代码不会在内核态直接执行。** 应用通过系统调用"请求"内核做事，真正操作内核数据的是内核代码。应用无法绕过系统调用去直接读写任意内核地址——就像你去银行办业务，虽然进了银行的门（内核态），但不能自己走进金库，只能在柜台（系统调用接口）填单子，柜员（内核代码）替你操作。

**第二层防线：内核代码通过锁机制保证并发安全。** Binder 驱动中精心设计了多层锁：

```
// 全局锁：保护 binder_procs 全局链表
static DEFINE_MUTEX(binder_procs_lock);

// 进程级锁：每个 binder_proc 有两把自旋锁
struct binder_proc {
    spinlock_t inner_lock;   // 保护线程列表、todo 队列等
    spinlock_t outer_lock;   // 保护节点、引用等
    struct mutex files_lock; // 保护文件结构
};
```

内核同步机制从轻量到重量包括：原子操作（atomic_t）、自旋锁（spinlock，忙等待，适合持锁时间极短）、互斥锁（mutex，拿不到锁时休眠让出 CPU）、读写锁（rwlock，读多写少场景）、等待队列（wait_queue，线程等待条件成立时休眠）。

### 3.5 内存映射：binder_mmap

这是 Binder 高效的**秘密武器**，下一章详细展开。

### 3.6 数据传输：binder_ioctl

所有 Binder IPC 数据通过 `ioctl(fd, BINDER_WRITE_READ, &bwr)` 传输。`binder_write_read` 结构体包含读写两个 buffer，一次 ioctl 可同时完成写入和读取。

### 3.7 驱动中的路由

Client 发请求，驱动通过 **handle → binder_ref → binder_node → binder_proc** 链路找到目标：

```
BpBinder(handle=1)
  → 在 Client 的 binder_proc 中按 handle 找 binder_ref
    → binder_ref.node → binder_node（Server 的实体）
      → binder_node.proc → Server 的 binder_proc
        → 插入 todo 队列，唤醒 Server 线程
```

驱动会尽量把事务插入目标进程中某个具体线程的 todo 队列（效率更高），找不到合适线程才插入进程级 todo 队列。

---

## 第四章 核心机制：mmap 与一次拷贝

### 4.1 每个进程有自己独立的 mmap 缓冲区

这是一个常见误解需要先澄清：**A 和 B 各自有独立的 mmap 缓冲区，不是共享同一块。**

```
进程 A 启动时:
    open("/dev/binder")  → fd_a
    mmap(fd_a, 1MB)      → 内核分配一块物理页 PA，映射给 A

进程 B 启动时:
    open("/dev/binder")  → fd_b
    mmap(fd_b, 1MB)      → 内核分配另一块物理页 PB，映射给 B

PA 和 PB 是完全不同的物理内存！
```

每个进程的 mmap 缓冲区**只用于"接收"**：

```
PA（A 的 mmap 缓冲区）：用来接收别人发给 A 的数据
PB（B 的 mmap 缓冲区）：用来接收别人发给 B 的数据

A 发数据给 B：A 的 mOut → copy_from_user → PB（B 的缓冲区）
B 发数据给 A：B 的 mOut → copy_from_user → PA（A 的缓冲区）
```

### 4.2 Binder 如何做到一次拷贝

Binder 利用 `mmap` 将**接收方的用户空间**和**内核空间**映射到**同一块物理内存**：

```
               用户空间                          内核空间
        ┌────────────────────┐           ┌────────────────────┐
服务端   │  mVMStart           │           │                    │
进程B   │  ┌──────────────┐  │           │  ┌──────────────┐  │
        │  │              │  │           │  │              │  │
        │  │  只读映射区   │◀─┼─ mmap ──▶│  │  内核缓冲区   │  │
        │  │  (~1MB)      │  │  同一块    │  │              │  │
        │  │              │  │  物理页    │  │              │  │
        │  └──────────────┘  │           │  └──────▲───────┘  │
        └────────────────────┘           └─────────┼──────────┘
                                                   │
                                          copy_from_user
                                          (仅此一次拷贝)
                                                   │
        ┌────────────────────┐                     │
客户端   │                    │                     │
进程A   │   ioctl 发送数据   ├─────────────────────┘
        │                    │
        └────────────────────┘
```

用比喻来理解：想象有一间真实的房间（物理内存页）。给这间房间装了两扇门：一扇门从用户空间的走廊可以进入（用户虚拟地址），另一扇门从内核空间的走廊可以进入（内核虚拟地址）。房间是同一间，只是入口不同。

```
进程B的用户虚拟地址空间                    内核虚拟地址空间
┌────────────────────┐            ┌────────────────────┐
│  vma (vm_area)     │            │  area (vm_struct)  │
│  0xA000 ─ 0xB000  │            │  0xC000 ─ 0xD000  │
│       │            │            │       │            │
└───────┼────────────┘            └───────┼────────────┘
        │                                │
        │    ┌─────────────────────┐     │
        └───>│  物理内存页          │<────┘
             │  (同一块！)          │
             └─────────────────────┘
```

传统 IPC 需要两次拷贝（用户空间A → 内核 → 用户空间B），Binder 只需一次（用户空间A → 内核，而内核 = B 的 mmap 区，所以 B 直接读 mmap 区就行，不需要第二次拷贝）。

### 4.3 mmap 的延迟分配

mmap 调用本身做的事情可能比你想的要"轻"：

```
mmap() 执行时（内核态）：
  ├── 在进程虚拟地址空间中"登记"一段区域
  ├── 设置页表权限等元数据
  └── 返回虚拟地址
  注意：此时大多数情况下并没有分配物理内存！

后来程序真正读写这块地址时（用户态）：
  ├── CPU 通过页表发现没有对应物理页
  ├── 触发 Page Fault（异常） → 进入内核态
  ├── 内核分配物理页，更新页表
  └── 返回用户态，程序继续执行
```

所以 mmap 涉及**至少两次**进入内核态：调用 mmap 系统调用时一次，后续首次访问触发缺页异常时一次。

### 4.4 为什么是接收方做 mmap

发送方的数据在用户空间的任意位置，无法预先映射。而接收方的缓冲区是 Binder 驱动统一管理的，可以在打开驱动时就预先映射好。

### 4.5 为什么不用共享内存（0 次拷贝）

共享内存虽然效率最高（0 次拷贝），但多进程并发读写的同步问题非常复杂。Binder 选择 1 次拷贝，是在性能和复杂度之间的最优平衡。

### 4.6 缓冲区的分配与释放——像 malloc/free 一样管理

mmap 的 ~1MB 缓冲区**不是**"用完一次性清空"的，而是被驱动像内存池一样动态管理：

```
B 的 mmap 缓冲区 (~1MB)
┌──────────────────────────────────────────────┐
│ [事务1: 256B] [空闲] [事务3: 512B] [空闲] ... │
│  ↑已分配      ↑已释放  ↑已分配                 │
└──────────────────────────────────────────────┘
```

#### 分配和释放的时机

```
一次完整的 Binder 调用中，缓冲区的生命周期：

A 发请求给 B：
    ① 内核从 B 的缓冲区中分配一块  → binder_alloc_new_buf()
       （类似 malloc 的 best-fit 算法，在空闲链表中找够大的块）
    ② 把数据 copy_from_user 拷贝进去
    ③ 唤醒 B

B 处理完毕：
    ④ B 读取数据，执行业务逻辑
    ⑤ B 发送 BC_FREE_BUFFER 命令  → 告诉驱动"这块我用完了"
    ⑥ 内核释放这块缓冲区           → binder_free_buf()
       （标记为空闲，合并相邻空闲块，类似 free）
       这块空间立刻可以被下一个事务复用
```

### 4.7 Parcel 的零拷贝读取——客户端什么时候释放缓冲区？

**重要细节：客户端收到 reply 后，Parcel 不会把数据从 mmap 缓冲区拷贝出来，而是直接指向缓冲区中的数据。**

```cpp
// IPCThreadState.cpp - 收到 BR_REPLY 后
status_t IPCThreadState::waitForResponse(Parcel *reply)
{
    case BR_REPLY:
        binder_transaction_data tr;
        mIn.read(&tr, sizeof(tr));

        if (reply) {
            // ★ 关键：不是拷贝，而是让 Parcel 直接指向 mmap 中的数据
            reply->ipcSetDataReference(
                reinterpret_cast<const uint8_t*>(tr.data.ptr.buffer),
                tr.data_size,
                reinterpret_cast<const binder_size_t*>(tr.data.ptr.offsets),
                tr.offsets_size / sizeof(binder_size_t),
                freeBuffer,   // ★ 释放回调：Parcel 销毁时才调用
                this
            );
        }
}

// 这个释放回调做了什么
static void freeBuffer(const uint8_t* data, ...)
{
    // 发送 BC_FREE_BUFFER 告诉内核释放这块缓冲区
    IPCThreadState::self()->freeBuffer(nullptr, data, ...);
}
```

这意味着：

```
时间线                    A 的 mmap 缓冲区某块区域的状态

B 回复数据（写入PA）  →   ████ 已分配，有数据
A 线程被唤醒              ████
Parcel 指向缓冲区         ████ ← Parcel.mData 直接指向这块内存（不拷贝！）
reply.readInt()           ████ ← 直接读 mmap 缓冲区
reply.readString()        ████ ← 直接读 mmap 缓冲区
...处理业务逻辑...         ████ ← 仍然占着！
Parcel.recycle()     →    ░░░░ 发送 BC_FREE_BUFFER，释放！可被复用
```

**在客户端读取和使用数据期间，缓冲区一直被占用。只有当 Parcel 被 recycle 或 GC 回收时，才会释放。这也是为什么要及时回收 Parcel。**

Java 层的保护机制：

```java
// Binder.java - execTransact 中
public boolean execTransact(int code, long dataObj, long replyObj, int flags) {
    Parcel data = Parcel.obtain(dataObj);
    Parcel reply = Parcel.obtain(replyObj);
    try {
        res = onTransact(code, data, reply, flags);
    } finally {
        reply.recycle();  // ★ finally 中确保回收 → 触发 BC_FREE_BUFFER
        data.recycle();
    }
}
```

### 4.8 一次拷贝的完整过程串联

把前面学过的知识串起来理解：

```
进程 A (Client)                        进程 B (Server)

用户态：                               用户态：
  调用 ioctl()                           (mmap 过，用户空间地址
    ↓ 系统调用（svc指令）                   和内核空间地址指向
    ↓ CPU 切到内核态                        同一块物理内存)
    ↓ 但仍然是进程 A                          ↑
                                             │
内核态（进程A的上下文中执行）：                  │
  copy_from_user()                           │
    从进程A用户空间 → 拷贝到内核buffer         │
                          │                  │
                          └─ 这块内核buffer就是进程B
                             mmap映射的那块物理内存
                             所以进程B用户态可以直接读到
```

这里的 `copy_from_user` 是在**进程 A 的内核态**下执行的。它能访问进程 A 的用户空间（因为页表还是进程 A 的），也能访问内核空间（因为 CPU 处于内核态）。而内核空间的这块 buffer 和 B 的用户空间映射了同一块物理页。

---

## 第五章 Native 层——C++ 的 Binder 架构

### 5.1 ProcessState——进程级别的 Binder 管家

**每个进程有且只有一个**（典型的单例模式）。

```
源码位置：frameworks/native/libs/binder/ProcessState.cpp
```

```cpp
sp<ProcessState> ProcessState::self() {
    // 加锁，保证全局唯一
    if (gProcess != nullptr) return gProcess;
    gProcess = new ProcessState(kDefaultDriver); // "/dev/binder"
    return gProcess;
}
```

#### 构造函数关键流程

```cpp
ProcessState::ProcessState(const char* driver)
{
    // ============ 第一步：open ============
    mDriverFD = open_driver(driver);
    // 返回值: 文件描述符 (int), 比如 fd = 7

    if (mDriverFD >= 0) {
        // ============ 第二步：mmap ============
        mVMStart = mmap(
            nullptr,                      // 内核自动分配地址
            BINDER_VM_SIZE,              // (1MB - 8KB) = 1040384 字节
            PROT_READ,                   // 用户空间只读！
            MAP_PRIVATE | MAP_NORESERVE, // 私有映射
            mDriverFD,                   // 用刚才的 fd
            0                            // offset
        );
    }
}

static int open_driver(const char* driver) {
    // 1. 打开设备
    int fd = open(driver, O_RDWR | O_CLOEXEC);

    // 2. 校验版本
    int vers = 0;
    ioctl(fd, BINDER_VERSION, &vers);

    // 3. 设置最大线程数
    size_t maxThreads = DEFAULT_MAX_BINDER_THREADS; // 15
    ioctl(fd, BINDER_SET_MAX_THREADS, &maxThreads);

    // 4. 启用扩展特性
    ioctl(fd, BINDER_ENABLE_ONEWAY_SPAM_DETECTION, &enable);

    return fd;
}
```

#### 完整数据结构

```
ProcessState (进程唯一)
│
├── mDriverFD          // int: open("/dev/binder") 的文件描述符
│                      // 整个进程只打开一次 binder 驱动
│
├── mVMStart           // void*: mmap 映射的起始地址
│                      // 默认映射 (1MB - 8KB) 的内核缓冲区
│                      // 这块内存用于接收 binder 事务数据（一次拷贝的关键）
│
├── mDriverName        // String: 驱动路径，通常是 "/dev/binder"
│                      // vndbinder 进程用 "/dev/vndbinder"
│                      // hwbinder 进程用 "/dev/hwbinder"
│
├── mHandleToObject    // Vector<handle_entry>:
│   │                  // 以 binder handle 为索引的查找表
│   │                  // handle 是远端 binder 实体在本进程中的引用编号
│   └── handle_entry {
│         IBinder* binder;   // BpBinder 代理对象
│         RefBase::weakref_type* refs;
│       }
│
├── mLock              // Mutex: 保护上述数据的互斥锁
│
├── mMaxThreads        // int: binder 线程池最大线程数，默认 15
│                      // 通过 BINDER_SET_MAX_THREADS ioctl 设置
│
├── mStarvationStartTimeMs // 线程池饥饿检测时间戳
│
├── mThreadCountLock   // 线程计数锁
├── mExecutingThreadsCount // 当前正在执行 binder 事务的线程数
│
└── mCallRestriction   // 调用限制策略（主线程是否允许同步 binder 调用等）
```

#### 重要方法

```cpp
// 获取某个 binder handle 对应的代理对象
sp<IBinder> getStrongProxyForHandle(int32_t handle);

// 启动 binder 线程池
void startThreadPool();

// 通过 ServiceManager 获取 context object (handle=0)
sp<IBinder> getContextObject(const sp<IBinder>& caller);

// 让当前线程变成 binder 线程
void spawnPooledThread(bool isMain);
```

### 5.2 IPCThreadState——线程级别的 Binder 执行者

**每个参与 Binder 通信的线程有一个**（Thread Local Storage）。

```
源码位置：frameworks/native/libs/binder/IPCThreadState.cpp
```

```cpp
IPCThreadState* IPCThreadState::self() {
    // 使用 pthread_getspecific / TLS
    // 每个线程首次调用时创建，线程退出时销毁
    if (gTLS == 0) goto restart;
    IPCThreadState* st = (IPCThreadState*)pthread_getspecific(gTLS);
    if (st) return st;
    return new IPCThreadState; // 绑定到当前线程的 TLS
}
```

#### 完整数据结构

```
IPCThreadState (每线程一个, TLS)
│
├── mProcess           // sp<ProcessState>: 指向进程唯一的 ProcessState
│                      // 通过它拿到 mDriverFD 来做 ioctl
│
├── mIn                // Parcel: 从 binder 驱动读取的数据缓冲区
│                      // 包含驱动返回的 BR_xxx 命令和事务数据
│
├── mOut               // Parcel: 准备写入 binder 驱动的数据缓冲区
│                      // 包含要发送的 BC_xxx 命令和事务数据
│
├── mCallingPid        // pid_t: 当前正在处理的远端调用者 PID
├── mCallingUid        // uid_t: 当前正在处理的远端调用者 UID
│                      // 这就是 Binder.getCallingPid/Uid 的数据来源！
│
├── mLastError         // status_t: 最近一次事务的错误码
│
├── mStrictModePolicy  // int32_t: StrictMode 策略标志
│
└── mPostWriteActions  // Vector<function>: 写入完成后的回调
```

### 5.3 一个 App 有几个实例？

| 组件 | 数量 | 存储方式 |
|------|------|----------|
| **ProcessState** | **1 个** | 全局静态变量 `gProcess` |
| **IPCThreadState** | **N 个**（等于参与 Binder 的线程数） | TLS（`pthread_getspecific`） |

一个典型 App 的 Binder 线程构成：1 个主线程（可能参与 Binder） + 默认最多 15 个 Binder 线程池线程，实际按需创建，通常 2~5 个活跃。所以一个 App 一般有 **1 个 ProcessState** + **3~6 个 IPCThreadState**。

### 5.4 Java 层能否获取这些数据？

| 数据 | Java 层访问方式 | 说明 |
|------|-----------------|------|
| `mCallingPid` | `Binder.getCallingPid()` | ✅ 直接可用 |
| `mCallingUid` | `Binder.getCallingUid()` | ✅ 直接可用 |
| `mDriverFD` | ❌ 无公开 API | 封装在 native 层 |
| `mVMStart` | ❌ 无公开 API | 纯 native 内部 |
| `mHandleToObject` | ❌ 无公开 API | 但 Java 层通过 `ServiceManager.getService()` 间接使用 |
| `mMaxThreads` | `ProcessState.setThreadPoolMaxThreadCount()` | 通过 `@hide` API 可间接访问 |
| `mIn / mOut` | ❌ 无公开 API | 但 Java 层的 `Parcel` 类是对应的上层封装 |

Java 层与 Native 层的对应关系：

```
Java 层                           Native 层
──────                           ──────
android.os.Binder           ──▶  BBinder (服务端实体)
android.os.BinderProxy      ──▶  BpBinder (客户端代理)
android.os.Parcel            ──▶  Parcel
android.os.ServiceManager    ──▶  defaultServiceManager()
Binder.getCallingPid()       ──▶  IPCThreadState::self()->getCallingPid()
Binder.getCallingUid()       ──▶  IPCThreadState::self()->getCallingUid()
Binder.clearCallingIdentity()──▶  IPCThreadState::self()->clearCallingIdentity()
                                  // 将 pid/uid 打包成 int64 返回，并重置为自己的 pid/uid
```

### 5.5 两者的关系图

```
┌─────────────────── 进程 ───────────────────────┐
│                                                 │
│   ProcessState (单例)                           │
│   ┌──────────────────────────────┐              │
│   │ mDriverFD = open(/dev/binder)│              │
│   │ mVMStart  = mmap(...)        │              │
│   │ mHandleToObject = [...]      │              │
│   │ mMaxThreads = 15             │              │
│   └──────────┬───────────────────┘              │
│              │ 被引用                            │
│   ┌──────────┴───────────────────────┐          │
│   │                                  │          │
│   ▼                                  ▼          │
│ IPCThreadState       IPCThreadState             │
│ (主线程 TLS)          (Binder线程1 TLS)          │
│ ┌────────────┐      ┌────────────┐              │
│ │ mProcess ──┤──▶   │ mProcess ──┤──▶ 同一个     │
│ │ mIn  (Parcel)│    │ mIn        │   ProcessState│
│ │ mOut (Parcel)│    │ mOut       │              │
│ │ mCallingPid │     │ mCallingPid│              │
│ │ mCallingUid │     │ mCallingUid│              │
│ └────────────┘      └────────────┘              │
│                                                 │
│   ... 还有 Binder线程2, 3, ... 最多 mMaxThreads │
└─────────────────────────────────────────────────┘
```

### 5.6 客户端和服务端的对称架构

```
              IBinder
             /       \
        BpBinder    BBinder
       (客户端)     (服务端)
          │            │
     持有 handle     持有真实实现
          │            │
    通过 transact()  通过 onTransact()
    发送请求         接收并处理请求
```

---

## 第六章 一次完整 Binder 调用的全过程（逐步标注进程与态）

这是整个 Binder 机制最关键的一章。假设客户端进程为 A，服务端进程为 B。

### 6.1 逐步标注版本

```
步骤    进程    态            操作
────    ────    ──            ────

 1      A      用户态         BpBinder::transact(code, data, reply, flags)
                              客户端通过代理发起远程调用

 2      A      用户态         IPCThreadState::transact()
                              → writeTransactionData(BC_TRANSACTION, ...)
                              把调用数据写入 mOut (Parcel)

 3      A      用户态→内核态   调用 ioctl(fd_a, BINDER_WRITE_READ, &bwr)
               ─────────      触发软中断 syscall，CPU 从 Ring3 切到 Ring0
                              此刻仍然是 A 的线程在执行，只是进入了内核态

 4      A      内核态         binder_ioctl() → binder_ioctl_write_read()
                              → binder_thread_write() 处理 mOut 中的 BC_TRANSACTION

───────────── 以下仍然是 A 的线程在内核态执行（★重点★）─────────────

 5      A      内核态         binder_transaction(): 
                              驱动根据 handle 在全局 binder_proc 链表中
                              找到进程 B 的 binder_proc
                              （内核态没有进程隔离，A 可以直接访问 B 的数据结构）

 6      A      内核态         ★ 第一件事：拷贝数据 ★
                              从 B 的缓冲区分配器中分配一块
                              → binder_alloc_new_buf(&target_proc->alloc)
                              copy_from_user: A 的用户空间 → B 的 mmap 内核缓冲区
                              （全程唯一的一次数据拷贝就在这里）

 7      A      内核态         ★ 第二件事：挂事务描述 ★
                              创建 binder_transaction 事务描述节点
                              （含缓冲区偏移、数据长度、方法编号、调用者 PID/UID）
                              list_add_tail() 挂到 B 的 todo 队列

 8      A      内核态         ★ 第三件事：唤醒 B 的线程 ★
                              wake_up_interruptible(&target_proc->wait)
                              修改 B 的一个睡眠 binder 线程状态:
                              TASK_INTERRUPTIBLE → TASK_RUNNING
                              放入 CPU 可运行队列
                              （此时 B 的线程并没有立刻执行，只是变成"可调度"状态）

 9      A      内核态         A 的线程执行完转发后，进入 wait_event() 阻塞睡眠
                              等待 B 的回复。此时 A 的线程不占 CPU，让出调度。

───────────── CPU 调度到 B 的 binder 线程 ─────────────

10      B      内核态         B 的 binder 线程被唤醒
                              从之前阻塞的 wait_event() 返回
                              binder_thread_read() 从 todo 队列取出事务描述
                              把 BR_TRANSACTION 命令写入 bwr.read_buffer

11      B      内核态→用户态   ioctl 返回，CPU 从 Ring0 切回 Ring3
               ─────────      回到 B 用户空间的 IPCThreadState::talkWithDriver()

12      B      用户态         IPCThreadState 从 mIn 中解析出 BR_TRANSACTION
                              executeCommand(BR_TRANSACTION)

13      B      用户态         调用链:
                              IPCThreadState::executeCommand()
                              → BBinder::transact()
                              → BBinder::onTransact()     // native 层虚方法
                              → JavaBBinder::onTransact()  // JNI 桥接
                              → Binder.execTransact()      // Java 层
                              → Stub.onTransact()          // AIDL 生成的分发
                              → 你写的 Service 方法        // ★ 真正的业务逻辑

14      B      用户态         业务逻辑执行完毕，结果写入 reply Parcel

15      B      用户态→内核态   调用 ioctl(fd_b, BINDER_WRITE_READ, &bwr)
               ─────────      mOut 中携带 BC_REPLY + reply 数据
                              再次进入内核态

───────────── B 的线程在内核态执行回传（与步骤 6-8 完全对称）─────────────

16      B      内核态         ★ 第一件事：拷贝数据 ★
                              copy_from_user: B 的用户空间 → A 的 mmap 内核缓冲区

17      B      内核态         ★ 第二件事：挂事务描述 ★
                              把 reply 事务挂到 A 的线程的 todo 队列

18      B      内核态         ★ 第三件事：唤醒 A 的线程 ★
                              wake_up_interruptible()
                              修改 A 的线程状态，使其从 wait_event 返回

         B      内核态         B 的线程回到 binder_thread_read()
                              继续 wait_event() 阻塞等待下一个事务
                              （或 ioctl 返回用户态进入 joinThreadPool 循环再次 ioctl）

───────────── CPU 调度回 A 的线程 ─────────────

19      A      内核态         A 的线程从 wait_event() 被唤醒
                              binder_thread_read() 把 BR_REPLY 写入 bwr.read_buffer

20      A      内核态→用户态   ioctl 返回，切回用户态

21      A      用户态         IPCThreadState::waitForResponse() 解析 BR_REPLY
                              Parcel 通过 ipcSetDataReference 直接指向
                              mmap 缓冲区中的 reply 数据（零拷贝读取）
                              返回给 BpBinder.transact() 的调用者
```

### 6.2 态切换一图总结

```
        A 进程                                  B 进程

用户态  ██ 1,2                                         
        ┃ syscall ↓                                    
内核态  ██ 3~9 ─── 三步操作+唤醒B ──▶ ██ 10           
        ▒▒ sleep                        ┃ sysret ↓     
        ▒▒ (阻塞中,                用户态 ██ 11~14      
        ▒▒  不占CPU)                    ┃ syscall ↓    
        ▒▒                      内核态  ██ 15~18       
内核态  ██ 19 ◀── 三步操作+唤醒A ──      ▒▒ sleep       
        ┃ sysret ↓                                     
用户态  ██ 20,21 拿到结果                                

█ = 正在执行    ▒ = 阻塞睡眠
```

### 6.3 核心要点总结

**内核态三步操作（★必记★）：**

> A 的线程在内核态对 B 做三件事（回复时 B 对 A 同理）：
>
> ① **拷贝数据** → copy_from_user 写入对方的 mmap 缓冲区
> ② **挂事务描述** → 往对方的 todo 队列塞一个节点（含偏移、长度、方法编号、调用者身份）
> ③ **唤醒线程** → wake_up 修改对方线程状态，使其从 wait_event 返回
>
> 三步缺一不可：没有 ① 没数据，没有 ② 不知道数据在哪，没有 ③ 对方醒不来。

**关于"唤醒"的准确理解：**

`wake_up_interruptible()` 不是"跳到 B 去执行"，它只是修改了一个状态标记（TASK_INTERRUPTIBLE → TASK_RUNNING），把 B 的线程放入 CPU 可运行队列。A 的线程做完这件事后才去睡眠。B 的线程要等 CPU 调度器轮到它才真正执行。

**关于 B 的线程的理解：**

B 的 binder 线程不是在"轮询"，而是**阻塞等待**。线程卡在 `wait_event` 这一行代码上不动了，CPU 开销为零。A 通过内核修改了 B 线程的状态，使得 `wait_event` 这行代码返回，B 的线程从断点处继续往下执行，去 todo 队列取出事务处理。

```cpp
// B 的 binder 线程生命周期
IPCThreadState::joinThreadPool() {
    do {
        ioctl(fd, BINDER_WRITE_READ, &bwr);
        //   进入内核 → binder_thread_read() {
        //       if (todo 队列为空) {
        //           wait_event_interruptible(proc->wait, ...);
        //           // ★ 卡在这行睡眠
        //           // ★ 被 wake_up 后，这行返回，继续往下
        //       }
        //       读取 todo 队列中的事务
        //       把 BR_TRANSACTION 写入 bwr.read_buffer
        //       return;
        //   }
        //   ioctl 返回用户态

        executeCommand(BR_TRANSACTION);  // 执行业务逻辑

    } while(继续);
}
```

**态切换一共 4 次**：A 用户→内核（步骤3）、B 内核→用户（步骤11）、B 用户→内核（步骤15）、A 内核→用户（步骤20）。每次切换约几微秒。

**数据拷贝一共 2 次（单方向各 1 次）**：请求方向（步骤6）、回复方向（步骤16）。通常说 Binder "一次拷贝"是指单方向只需一次。

**步骤 5-8 是 A 的线程在执行：** 很多人以为数据到了内核就由"内核线程"转发，其实不是——是 A 的线程进入内核态后，"顺便"帮 B 把数据放好、帮 B 唤醒线程，然后自己才去睡眠。这样省掉了一次额外的内核线程调度。

---

## 第七章 Java 层——Framework 的 Binder 封装

### 7.1 Java 层与 Native 层的对应关系

```
Java 层                          Native 层
─────────────────────────────────────────────
Binder (java)           ←JNI→   JavaBBinder (extends BBinder)
BinderProxy (java)      ←JNI→   BpBinder
Parcel (java)           ←JNI→   Parcel (C++)
```

当驱动路由请求到 `JavaBBinder` 的 `onTransact` 时，它通过 JNI 回调 Java 层 `Binder` 对象的 `onTransact` 方法。反过来，`BinderProxy.transact()` 通过 JNI 调用 `BpBinder::transact()`。

### 7.2 完整的 JNI 桥接调用链

很多人看源码时在 JNI 层断了线，这里把完整的调用链从 Java → JNI → Native → 内核全部串起来：

#### 客户端发起调用（Java → 内核）

```
// ═══ Java 层 ═══
// 你的代码
IRemoteService.Proxy.addPhone("apple")

// AIDL 生成的 Proxy 类
Proxy.addPhone(String name) {
    Parcel _data = Parcel.obtain();
    Parcel _reply = Parcel.obtain();
    _data.writeInterfaceToken(DESCRIPTOR);
    _data.writeString(name);
    mRemote.transact(TRANSACTION_addPhone, _data, _reply, 0);
    //  ↑ mRemote 是 BinderProxy 对象
}

// ═══ Java → JNI 边界 ═══
// BinderProxy.java
public boolean transact(int code, Parcel data, Parcel reply, int flags) {
    return transactNative(code, data, reply, flags);
    //     ↑ native 方法
}

// ═══ JNI 层 ═══
// frameworks/base/core/jni/android_util_Binder.cpp
static jboolean android_os_BinderProxy_transact(
        JNIEnv* env, jobject obj,
        jint code, jobject dataObj, jobject replyObj, jint flags)
{
    // 1. 从 Java Parcel 对象取出 native Parcel 指针
    Parcel* data = parcelForJavaObject(env, dataObj);
    Parcel* reply = parcelForJavaObject(env, replyObj);

    // 2. 从 BinderProxy 对象取出 native BpBinder 指针
    //    （BinderProxy 内部有一个 mNativeData 字段指向 native 层的 BpBinder）
    IBinder* target = getBPNativeData(env, obj)->mObject.get();

    // 3. 调用 native 层的 transact
    status_t err = target->transact(code, *data, reply, flags);
    //              ↑ 这里调用的是 BpBinder::transact()

    return err == NO_ERROR;
}

// ═══ Native C++ 层 ═══
// frameworks/native/libs/binder/BpBinder.cpp
status_t BpBinder::transact(uint32_t code, const Parcel& data,
                            Parcel* reply, uint32_t flags)
{
    if (mAlive) {
        // 委托给 IPCThreadState
        status_t status = IPCThreadState::self()->transact(
            mHandle, code, data, reply, flags);
        //  ↑ mHandle 就是这个远端 Binder 在本进程中的引用编号
        return status;
    }
    return DEAD_OBJECT;
}

// frameworks/native/libs/binder/IPCThreadState.cpp
status_t IPCThreadState::transact(int32_t handle, uint32_t code,
                                  const Parcel& data, Parcel* reply,
                                  uint32_t flags)
{
    // 1. 将调用数据组装成 BC_TRANSACTION 命令写入 mOut
    err = writeTransactionData(BC_TRANSACTION, flags, handle, code, data, nullptr);

    // 2. 等待回复
    if (reply) {
        err = waitForResponse(reply);
    } else {
        // oneway 调用，不等回复
        Parcel fakeReply;
        err = waitForResponse(&fakeReply);
    }
    return err;
}

status_t IPCThreadState::waitForResponse(Parcel *reply)
{
    while (1) {
        // 与驱动交互：把 mOut 的数据写给驱动，从驱动读数据到 mIn
        talkWithDriver();

        // 解析驱动返回的命令
        cmd = mIn.readInt32();
        switch (cmd) {
            case BR_TRANSACTION_COMPLETE:
                // 驱动确认收到事务，如果是 oneway 就可以返回了
                if (!reply && !acquireResult) goto finish;
                break;

            case BR_REPLY: {
                // 收到服务端回复
                binder_transaction_data tr;
                mIn.read(&tr, sizeof(tr));
                if (reply) {
                    // ★ 让 Parcel 直接指向 mmap 缓冲区（零拷贝）
                    reply->ipcSetDataReference(
                        (const uint8_t*)(tr.data.ptr.buffer),
                        tr.data_size, ...);
                }
                goto finish;
            }

            case BR_DEAD_REPLY:
                err = DEAD_OBJECT;
                goto finish;
        }
    }
finish:
    return err;
}

status_t IPCThreadState::talkWithDriver(bool doReceive)
{
    // 构造读写结构体
    binder_write_read bwr;
    bwr.write_buffer = (uintptr_t)mOut.data();
    bwr.write_size = mOut.dataSize();
    bwr.read_buffer = (uintptr_t)mIn.data();
    bwr.read_size = mIn.dataCapacity();

    // ★ 这里就是那个关键的系统调用
    // libc 内部会执行 svc 指令切换到内核态
    ioctl(mProcess->mDriverFD, BINDER_WRITE_READ, &bwr);
    // ═══════ 用户态/内核态分界线 ═══════
    // 内核中执行 binder_ioctl → binder_transaction → 路由到目标进程

    // ioctl 返回后（可能阻塞了很久等回复），处理读到的数据
    mIn.setDataSize(bwr.read_consumed);
    mOut.setDataSize(0); // 已写入的数据清空

    return NO_ERROR;
}
```

#### 服务端接收调用（内核 → Native → JNI → Java）

```
// ═══ Native C++ 层 ═══
// binder 线程从 ioctl 返回后
// frameworks/native/libs/binder/IPCThreadState.cpp

status_t IPCThreadState::executeCommand(int32_t cmd)
{
    switch (cmd) {
        case BR_TRANSACTION: {
            binder_transaction_data tr;
            mIn.read(&tr, sizeof(tr));

            // 记录调用者身份（这就是 getCallingPid/Uid 的数据来源）
            mCallingPid = tr.sender_pid;
            mCallingUid = tr.sender_euid;

            Parcel buffer;
            buffer.ipcSetDataReference(
                (const uint8_t*)tr.data.ptr.buffer,
                tr.data_size, ...);

            Parcel reply;

            // 找到目标 BBinder 对象并调用
            if (tr.target.ptr) {
                // tr.target.ptr 指向服务端的 BBinder（实际是 JavaBBinder）
                sp<BBinder> b((BBinder*)tr.cookie);
                b->transact(tr.code, buffer, &reply, tr.flags);
                //  ↑ 虚函数调用，实际调的是 JavaBBinder::onTransact
            }

            // 发送回复
            sendReply(reply, 0);
            break;
        }
    }
}

// frameworks/native/libs/binder/Binder.cpp
status_t BBinder::transact(uint32_t code, const Parcel& data,
                           Parcel* reply, uint32_t flags)
{
    // 调用虚函数 onTransact
    err = onTransact(code, data, reply, flags);
    return err;
}

// ═══ JNI 桥接层 ═══
// frameworks/base/core/jni/android_util_Binder.cpp
// JavaBBinder 是 BBinder 的子类，在 JNI 层实现

class JavaBBinder : public BBinder {
    // 持有 Java 层 Binder 对象的全局引用
    jobject mObject;

    status_t onTransact(uint32_t code, const Parcel& data,
                        Parcel* reply, uint32_t flags) override
    {
        JNIEnv* env = javavm_to_jnienv(mVM);

        // ★ 通过 JNI 回调 Java 层
        jboolean res = env->CallBooleanMethod(
            mObject,                    // Java 层的 Binder 对象
            gBinderOffsets.mExecTransact, // Binder.execTransact 方法 ID
            code,
            reinterpret_cast<jlong>(&data),
            reinterpret_cast<jlong>(reply),
            flags);

        return res ? NO_ERROR : UNKNOWN_TRANSACTION;
    }
};

// ═══ Java 层 ═══
// frameworks/base/core/java/android/os/Binder.java
private boolean execTransact(int code, long dataObj, long replyObj, int flags) {
    Parcel data = Parcel.obtain(dataObj);
    Parcel reply = Parcel.obtain(replyObj);
    boolean res;
    try {
        // 调用子类实现的 onTransact（即 AIDL 生成的 Stub.onTransact）
        res = onTransact(code, data, reply, flags);
    } catch (Exception e) {
        reply.writeException(e);
        res = true;
    } finally {
        reply.recycle();   // ★ 确保释放缓冲区
        data.recycle();
    }
    return res;
}

// ═══ AIDL 生成的 Stub ═══
// IRemoteService.Stub
@Override
public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
    switch (code) {
        case TRANSACTION_addPhone: {
            data.enforceInterface(DESCRIPTOR);
            String _arg0 = data.readString();
            // ★ 调用你写的真正的业务逻辑
            this.addPhone(_arg0);
            reply.writeNoException();
            return true;
        }
    }
    return super.onTransact(code, data, reply, flags);
}
```

### 7.3 关键类

- **IBinder**：定义远程操作对象的基本接口。核心方法：`transact()`、`queryLocalInterface()`、`linkToDeath()`
- **Binder**：实现 IBinder，是服务端基类。`onTransact()` 是接收请求的入口
- **BinderProxy**：Binder 的内部类，是客户端代理。`queryLocalInterface()` 返回 null
- **IInterface**：所有 AIDL 接口的父接口，唯一方法 `asBinder()`

### 7.4 关于两个"ServiceManager"

文章中经常出现两个"ServiceManager"，它们不是一回事：

```
ServiceManager（Native，C 语言进程）
  = servicemanager 进程本身
  = /system/bin/servicemanager 可执行文件
  = init 启动的独立进程
  = handle 永远是 0

ServiceManager（Java，Framework 工具类）
  = android.os.ServiceManager 类
  = 不是进程，只是一个工具类
  = 运行在调用它的进程里（如 system_server 或 APP 进程）
  = 内部通过 Binder IPC 和上面那个 Native 进程通信
  = 提供 addService() / getService() 静态方法
```

---

## 第八章 Android 系统启动与 Binder 驱动的生命线

### 8.1 Binder 驱动的启动时机

分两个阶段：**驱动注册**（内核启动时）和**进程打开**（每个进程启动时）。

### 8.2 完整启动时间线

```
电源键按下
  │
  ↓
① Bootloader 加载 Linux Kernel
  │
  ↓
② Kernel 启动
  │
  ├── do_initcalls()
  │     └── device_initcall(binder_init)    ← ★ 注册 binder 驱动
  │           ├── 创建 /dev/binder
  │           ├── 创建 /dev/hwbinder
  │           └── 创建 /dev/vndbinder
  │           此时驱动已就绪，但没有任何进程连接
  │
  ↓
③ Kernel 创建 init 进程（PID = 1）
  │
  ↓
④ init 解析 .rc 文件，按顺序启动服务
  │
  ├──→ 启动 servicemanager              ★ 非常早
  │      ├── binder_open("/dev/binder", 128*1024)
  │      │     → open() 进入内核 → 创建 binder_proc → 存入 fd 的 private_data
  │      │     → mmap() → 映射 128KB 缓冲区
  │      ├── binder_become_context_manager()  注册为管家（handle=0）
  │      │     → ioctl(BINDER_SET_CONTEXT_MGR)
  │      └── binder_loop()  进入循环
  │            → ioctl(BINDER_WRITE_READ) 阻塞等待（不是轮询！）
  │
  ├──→ 启动 surfaceflinger、healthd、lmkd 等 Native 服务
  │
  ├──→ 启动 Zygote 进程                ★ Java 世界的起点
  │      ├── 启动 ART 虚拟机
  │      ├── 预加载常用类和资源
  │      │
  │      └──→ fork 出 system_server     ★ 最核心的系统进程
  │             │
  │             ├── nativeZygoteInit()  ← ★ 这里打开 binder 驱动
  │             │     (见下方详细调用链)
  │             │
  │             ├── 启动所有系统服务：AMS / PMS / WMS / ...
  │             │     每个服务启动后都做同一件事：
  │             │     ServiceManager.addService("activity", ams)
  │             │         │  Binder IPC
  │             │         ↓
  │             │     servicemanager 收到请求，记录 (名字→handle)
  │             │
  │             └── AMS 通知系统就绪
  │
  ↓
⑤ Launcher 启动，你看到桌面
```

### 8.3 每个 App 进程打开驱动的完整调用链

每个 App 进程都是从 Zygote fork 出来的，fork 后执行初始化。**以下是完整的代码级调用链：**

```
═══ Java 层 ═══

// frameworks/base/core/java/com/android/internal/os/ZygoteInit.java
public static Runnable zygoteInit(int targetSdkVersion,
                                   long[] disabledCompatChanges,
                                   String[] argv,
                                   ClassLoader classLoader) {
    RuntimeInit.commonInit();
    ZygoteInit.nativeZygoteInit();   // ← ★ JNI 调用，打开 binder 驱动
    return RuntimeInit.applicationInit(targetSdkVersion, argv, classLoader);
}

═══ JNI 层 ═══

// frameworks/base/core/jni/AndroidRuntime.cpp
static void com_android_internal_os_ZygoteInit_nativeZygoteInit(
        JNIEnv* env, jobject clazz) {
    gCurRuntime->onZygoteInit();
}

═══ Native 层 ═══

// frameworks/base/cmds/app_process/app_main.cpp
class AppRuntime : public AndroidRuntime {
    virtual void onZygoteInit() {
        sp<ProcessState> proc = ProcessState::self();
        //                       ↑ 单例首次创建
        //                       → open("/dev/binder") 拿到 fd
        //                       → mmap 映射 ~1MB 缓冲区
        //                       → ioctl(BINDER_SET_MAX_THREADS, 15)

        proc->startThreadPool();
        //    ↑ 创建主 binder 线程
        //    → spawnPooledThread(true)
        //    → 新线程执行 joinThreadPool()
        //    → ioctl(BINDER_WRITE_READ) 阻塞等待
    }
};
```

### 8.4 system_server 与 servicemanager 是两个完全不同的进程

```
servicemanager                    system_server
───────────────────────────────   ──────────────────────────────
纯 Native 进程（C 语言）          Java + Native 混合进程
代码几百行，功能单一               代码巨大，Android 最核心的进程
只做服务注册和查询                 运行 AMS/WMS/PMS 等 100+ 个系统服务
内存映射 128KB                    内存映射 1MB-8KB
由 init 直接启动                  由 Zygote fork 出来
启动极早                          启动较晚
```

### 8.5 ServiceManager 先有鸡还是先有蛋

ServiceManager 本身也是 Binder 服务。要使用 Binder 通信得先通过 ServiceManager 查询，但 ServiceManager 自己也是 Binder 服务，谁来查询它？

解决方案：**ServiceManager 的 handle 被硬编码为 0。** 任何进程构造一个 `handle=0` 的 BpBinder 就能直接和 ServiceManager 通信，不需要查询。就像 DNS 服务器的 IP 地址需要预先配置——你不能用 DNS 来查 DNS 自己的地址。

但这只解释了客户端一侧。还有一个问题：**驱动怎么知道 handle=0 应该路由给谁？** 答案是 ServiceManager 启动时通过一个特权 ioctl 把自己注册到驱动的全局 `binder_context` 中。

#### BINDER_SET_CONTEXT_MGR 的驱动侧实现

ServiceManager 启动后调用 `ioctl(fd, BINDER_SET_CONTEXT_MGR, 0)`，驱动执行：

```c
// drivers/android/binder.c

static int binder_ioctl_set_ctx_mgr(struct file *filp,
                                     struct flat_binder_object *fbo)
{
    struct binder_proc *proc = filp->private_data;  // SM 的 binder_proc
    struct binder_context *context = proc->context;  // 设备级全局 context
    // 注意：context 就是 3.1 节讲的 binder_device 里内嵌的那个 binder_context
    // 所有打开 /dev/binder 的进程的 proc->context 都指向同一个

    // （此处省略 SELinux 权限校验和 UID 一致性检查——
    //  真实驱动会先调 security_binder_set_context_mgr，
    //  并验证调用者 UID 与已记录的 binder_context_mgr_uid 一致）

    // 检查：只允许注册一次！
    if (context->binder_context_mgr_node) {
        pr_err("BINDER_SET_CONTEXT_MGR already set\n");
        return -EBUSY;
    }

    // 记录 ServiceManager 的 uid（后续权限校验用）
    context->binder_context_mgr_uid = current->cred->euid;

    // ★★★ 核心：为 ServiceManager 创建 binder_node，存到全局 context ★★★
    context->binder_context_mgr_node = binder_new_node(proc, NULL);
    // 这个 node 和普通服务的 node 本质相同：
    //   node->proc = SM 的 binder_proc
    // 但它的特殊之处是被存在了 context->binder_context_mgr_node 中

    return 0;
}
```

**之后任何进程发起 `handle=0` 的事务时，驱动会走特殊路径：**

```c
// binder_transaction() 中
if (tr->target.handle == 0) {
    // 不走红黑树查找，直接从全局 context 取
    target_node = proc->context->binder_context_mgr_node;
    // proc->context 和 SM 的 proc->context 是同一个（3.2 节讲过的共享）
    // 所以这里拿到的就是 SM 注册时创建的那个 binder_node
}
target_proc = target_node->proc;  // SM 的 binder_proc
```

#### 完整闭环图示

```
binder_init()
  → binder_device.context.binder_context_mgr_node = NULL

SM 启动 → open → proc_SM->context = &dev->context
       → ioctl(BINDER_SET_CONTEXT_MGR)
         → context->binder_context_mgr_node = binder_new_node(proc_SM)  ★写入

客户端启动 → open → proc_client->context = &dev->context（同一个！）

客户端 transact(handle=0)
  → 驱动: proc_client->context->binder_context_mgr_node               ★读取
  → 拿到 SM 的 binder_node → SM 的 binder_proc → 路由完成
```

### 8.6 ServiceManager 的核心职责

```
servicemanager = 114 查号台
    很早就开张，等着接电话
    自己不提供任何具体业务

system_server = 写字楼，里面几十个政府部门
    开张比查号台晚
    每个部门开业后去查号台登记电话号码

APP = 普通市民
    先打 114（servicemanager）查到部门电话
    然后直接打那个部门的电话办事（直接和 system_server 通信）
    之后不再需要打 114
```

### 8.7 三个 Binder 域——Treble 架构分离

Android 8.0（Project Treble）起，系统从一个 `/dev/binder` 扩展为三个独立设备，目的是将 Framework 和硬件厂商 HAL 解耦，使系统升级不依赖厂商适配：

```
/dev/binder       ← servicemanager 管理
  APP ↔ system_server（AMS、WMS、PMS…）
  纯 Framework 层通信

/dev/hwbinder     ← hwservicemanager 管理
  system_server ↔ HAL 进程（camera HAL、audio HAL…）
  Framework 与硬件之间的通信（HIDL）

/dev/vndbinder    ← vndservicemanager 管理
  vendor 进程 ↔ vendor 进程
  厂商自己的进程之间通信
```

**三个设备在驱动层的实现极其简单**——`binder_init()` 调用三次 `init_binder_device()`（见 3.1 节），每次创建一个独立的 `binder_device`，内嵌各自的 `binder_context`。三个 context manager 各自调用 `BINDER_SET_CONTEXT_MGR` 注册到各自设备的 `binder_context` 中，互不干扰。驱动代码一行没改，只是多创建了两个设备实例。

---

## 第九章 服务的注册与获取

### 9.1 注册服务（addService）

以 AMS 注册为例（发生在 system_server 启动时）：

```
ServiceManager.addService("activity", ams)
  → ServiceManagerProxy.addService()
    → mRemote.transact(ADD_SERVICE_TRANSACTION, data, reply, 0)
      → BinderProxy.transact() → JNI → BpBinder(0)::transact()
        → IPCThreadState::transact() → ioctl → 内核驱动

驱动：根据 handle=0 找到 servicemanager（见 8.5 节）
  → 为 AMS 的 Binder 创建 binder_node
  → 转发请求给 servicemanager

servicemanager：
  svcmgr_handler() → do_add_service()
  → 将 ("activity" → handle) 存入服务列表
  → BC_REPLY 返回
```

### 9.2 驱动在 addService 传输中做的翻译（关键！）

system_server 发送 AMS 的 Binder 实体给 ServiceManager 时，数据中的 `flat_binder_object` 会被驱动**在传输途中改写**。这是理解整个注册机制的关键：

```
system_server 发出的数据：
  flat_binder_object {
    type = BINDER_TYPE_BINDER     // "我发的是实体"
    binder = AMS 的本地指针       // 本进程内有效的地址
  }

      ↓ 进入驱动 binder_transaction()

驱动做了三件事（system_server 的线程在内核态执行）：

  ① 在 system_server 的 proc->nodes 中创建 binder_node（AMS 的实体描述）
     node->proc = system_server 的 binder_proc

  ② 在 SM 的 proc->refs_by_desc 中创建 binder_ref，分配 handle
     ref->node 直接指向 ① 中创建的 binder_node（同一个内核堆地址）
     ref->data.desc = 1（SM 视角的 handle 编号）

  ③ 改写 flat_binder_object：
     type: BINDER_TYPE_BINDER → BINDER_TYPE_HANDLE
     handle: 1

      ↓ 数据到达 SM 用户空间

SM 收到的数据：
  flat_binder_object {
    type = BINDER_TYPE_HANDLE     // 已被驱动改写为"引用"
    handle = 1                    // SM 视角的编号
  }
```

**SM 的应用代码拿到的只是一个 int 值（handle=1），但驱动已经偷偷在 SM 的 binder_proc 的红黑树里建好了完整的引用链：handle=1 → binder_ref → binder_node(AMS)。SM 不知道这条链的存在，后续回传 handle 时驱动会用到它。**

### 9.3 ServiceManager 的内部存储——两层数据结构

SM 有两套数据结构，分属不同空间，由不同角色维护：

```
SM 的用户空间（SM 自己的应用代码管理）:
┌──────────────────────────────────┐
│  svcinfo 链表（旧版 C 实现）      │
│    "activity" → handle=1         │  ← 只有名字和 int 数字
│    "package"  → handle=2         │     SM 的应用代码只操作这个
│    "window"   → handle=3         │
└──────────────────────────────────┘

SM 的内核空间（驱动自动维护，SM 不知道它的存在）:
┌───────────────────────────────────────────────────┐
│  SM 的 binder_proc->refs_by_desc 红黑树            │
│    [1] → binder_ref → binder_node(AMS的)           │  ← 9.2 节第②步建的
│    [2] → binder_ref → binder_node(PMS的)           │
│    [3] → binder_ref → binder_node(WMS的)           │
└───────────────────────────────────────────────────┘
```

### 9.4 获取服务（getService）

```
ServiceManager.getService("activity")
  → ServiceManagerProxy.getService("activity")
    → mRemote.transact(GET_SERVICE_TRANSACTION, ...)
      → ... → 内核驱动 → servicemanager

servicemanager 查 svcinfo 链表，找到 "activity" → handle=1
把 handle=1 写入回复数据，通过 BC_REPLY 返回
```

### 9.5 驱动在 getService 回传中的二次翻译（关键！）

SM 回传 handle=1 时，数据再次经过驱动，**驱动又做了一次翻译**：

```
SM 发出的回复数据：
  flat_binder_object { type=BINDER_TYPE_HANDLE, handle=1 }

      ↓ 进入驱动 binder_transaction()（处理 BC_REPLY）

驱动做了三件事：

  ① 在 SM 的 refs_by_desc 中查 handle=1
     → binder_ref → binder_node(AMS)
     现在驱动拿到了 AMS 的 binder_node

  ② 在客户端的 refs_by_desc 中为这个 node 创建新的 binder_ref
     （驱动会先在客户端的 refs_by_node 中查找：
        - 如果客户端已经持有指向这个 node 的 ref（之前 getService 过），直接复用
        - 否则才新建 binder_ref 并分配新的 desc）
     分配客户端视角的 handle（比如 3）
     ref->node 同样指向 AMS 的 binder_node（和 SM 的 ref 指向同一个！）

  ③ 改写数据：handle=1 → handle=3

      ↓ 数据到达客户端

客户端收到的数据：
  flat_binder_object { type=BINDER_TYPE_HANDLE, handle=3 }

  → getStrongProxyForHandle(3) → 创建 BpBinder(3)
    → JNI 包装为 BinderProxy
      → asInterface() 包装为 IActivityManager.Proxy
```

**客户端永远不会收到 SM 的 handle 值。** 驱动像翻译官一样，每次数据经过它时，用发送方的 handle 找到真正的 binder_node，然后在接收方的 proc 里创建新的 binder_ref 并分配新的 handle。每个进程的 handle 编号是私有的，但最终都指向同一个 binder_node。

### 9.6 全局视图：一个 Binder 实体，多个进程各自的引用

```
                    驱动内核空间
                    ┌─────────────────────────────────────┐
                    │  binder_node (AMS 的实体，只有一个)    │
                    │    proc → system_server 的 binder_proc│
                    │       ↑           ↑           ↑      │
                    │  binder_ref    binder_ref   binder_ref│
                    │  (SM 的)       (App A 的)   (App B 的)│
                    │  desc=1        desc=3       desc=1   │
                    └───────┼───────────┼───────────┼──────┘
                            │           │           │
              SM 用户空间   │  App A 用户空间  App B 用户空间
              svcinfo[1]   │  BpBinder(3)   BpBinder(1)
                           │  BinderProxy   BinderProxy
```

handle 的数字在不同进程中可能碰巧相同（如 App B 的 desc=1 和 SM 的 desc=1），但它们是各自进程红黑树中的独立条目，互不影响。

获取到的是**代理对象**，不是 Server 的实体。查找结果可以缓存，不需要每次都向 ServiceManager 查询。完整的 addService / getService 源码级调用链详见文档三《ServiceManager 调用链源码级详解》。

---

## 第十章 AIDL 的原理——自动生成的 Binder 代码

### 10.1 AIDL 的本质

AIDL 只是一个**代码生成器**。你定义接口，它生成 Binder 通信的模板代码。你完全可以手写这些代码，AIDL 只是帮你省去样板代码。

### 10.2 生成的类结构

```
IRemoteService (接口，extends IInterface)
│
├── 抽象方法：addPhone(), getPhone(), getPid()
│
├── Stub (抽象类，extends Binder，implements IRemoteService)
│   ├── 构造函数：attachInterface(this, DESCRIPTOR)
│   ├── asInterface(IBinder) ← 核心方法
│   ├── asBinder() → return this
│   ├── onTransact() → 根据 code 分发到具体方法
│   │
│   └── Proxy (内部类，implements IRemoteService)
│         ├── mRemote: IBinder  // 持有 BinderProxy
│         ├── addPhone() → 序列化参数 → mRemote.transact() → 反序列化
│         └── getPhone() → 同上
│
└── 常量：TRANSACTION_addPhone, TRANSACTION_getPhone, ...
```

### 10.3 asInterface 的精妙设计

```java
public static IRemoteService asInterface(IBinder obj) {
    if (obj == null) return null;

    // 查本地：如果是同一进程，直接返回 Stub 本身（不走 IPC！）
    IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
    if (iin != null && iin instanceof IRemoteService) {
        return (IRemoteService) iin;
    }

    // 不同进程：返回 Proxy（走 IPC）
    return new Stub.Proxy(obj);
}
```

关键在于 `queryLocalInterface`：Binder 类（服务端实体）返回 `attachInterface` 时设置的对象；BinderProxy 类（客户端代理）返回 null。所以同一进程调用不走 IPC，跨进程调用透明地走 Binder，调用方完全无感。

### 10.4 一次完整的 AIDL 调用流程

```
Client                                              Server
  │                                                    │
  │  proxy.addPhone("apple")                           │
  │    ├── Parcel _data = Parcel.obtain()              │
  │    ├── _data.writeInterfaceToken(DESCRIPTOR)       │
  │    ├── _data.writeString("apple")                  │
  │    └── mRemote.transact(TRANSACTION_addPhone, ...) │
  │         │                                          │
  │    ┌────┘ 线程阻塞                                  │
  ╠════╪════════ Binder Driver ════════════════════════╣
  │    │    Stub.onTransact() 被回调                    │
  │    │      ├── data.enforceInterface(DESCRIPTOR)    │
  │    │      ├── String _arg0 = data.readString()     │
  │    │      ├── this.addPhone(_arg0) ← 真正逻辑      │
  │    │      └── reply.writeNoException()             │
  ╠════╪════════ Binder Driver ════════════════════════╣
  │    └──── _reply 返回，线程恢复                      │
```

---

## 第十一章 Binder 与四大组件

Android 四大组件的**全部跨进程能力**都建立在 Binder 之上。

### 11.1 Activity 的启动

```
APP 进程                                    system_server (AMS)

startActivity(intent)
  → ActivityManager.getService()  // 获取 AMS 代理
  → IActivityManager.Proxy.startActivity()
      ─── Binder IPC ────────────────────→  AMS.startActivity()
                                             解析 Intent、检查权限
                                             管理 Activity 栈
      ←── Binder IPC ────────────────────  通过 ApplicationThread 回调
  ActivityThread.handleLaunchActivity()
    → Activity.onCreate()
```

`ApplicationThread` 是 APP 进程中的 Binder 服务端对象（Stub），AMS 持有它的代理来回调 APP 进程。

### 11.2 bindService 的完整流程

这是理解 Binder 最经典的场景，涉及三个进程、多次 IPC：

```
═══ 第一阶段：Client 请求 AMS 绑定 ═══
Client: bindService(intent, connection, flags)
  → 创建 InnerConnection（Client 端 Binder Stub，用于 AMS 回调）
  → ActivityManager.getService().bindService(...)
      ─── Binder IPC ──→ AMS

═══ 第二阶段：AMS 安排启动 Service ═══
AMS（委托给 ActiveServices）:
  → 如果 Server 进程未启动 → 请求 Zygote fork
  → 通过 ApplicationThread Binder IPC 通知 Server:
      scheduleCreateService() → Service.onCreate()
      scheduleBindService()  → Service.onBind()

═══ 第三阶段：Server 返回 IBinder ═══
Server: onBind() 返回 IBinder（Stub 实例）
  → publishService(token, intent, binder)
      ─── Binder IPC ──→ AMS

═══ 第四阶段：AMS 将 IBinder 传给 Client ═══
AMS: 通过 InnerConnection 回调 Client
  → ServiceConnection.onServiceConnected(name, binder)
    → IRemoteService.Stub.asInterface(binder) → 得到 Proxy

═══ 第五阶段：Client 与 Server 直连 ═══
Client: mService.addPhone("apple")
  → Proxy.addPhone() → mRemote.transact()
      ─── Binder IPC 直接到 Server ──→ Stub.onTransact()
      （不再经过 AMS！）
```

绑定完成后，Client 和 Server 建立**直接的 Binder 连接**，后续调用不再经过 AMS。

### 11.3 BroadcastReceiver

广播的发送和接收都经过 AMS（Binder 通信），所以效率不如直接 Binder 调用。

### 11.4 ContentProvider

首次访问时通过 Binder 请求 AMS 获取 Provider 引用，后续直接通过 Binder 与 Provider 进程通信。CRUD 方法运行在 Binder 线程池中（默认最大 16 线程），天然支持并发。

### 11.5 总结

| 组件 | 与 Binder 的关系 |
|------|-----------------|
| Activity | 启动/暂停/销毁等生命周期管理全部通过 Binder 与 AMS 通信 |
| Service | startService/bindService 均通过 Binder；bindService 后获取的接口本身就是 Binder 代理 |
| BroadcastReceiver | 广播的发送和分发由 AMS 通过 Binder 调度 |
| ContentProvider | 底层基于 Binder，CRUD 运行在 Binder 线程池 |

---

## 第十二章 Binder 通信协议

### 12.1 BC 与 BR 命令

- **BC（Binder Command）**：应用进程 → 驱动
- **BR（Binder Return）**：驱动 → 应用进程

主要 BC 命令：

| 命令 | 含义 |
|------|------|
| BC_TRANSACTION | Client 发起调用 |
| BC_REPLY | Server 回复结果 |
| BC_ENTER_LOOPER | 线程进入消息循环 |
| BC_REGISTER_LOOPER | 注册为 Binder 线程 |
| BC_FREE_BUFFER | 释放 mmap 缓冲区 |

主要 BR 命令：

| 命令 | 含义 |
|------|------|
| BR_TRANSACTION | Server 收到调用请求 |
| BR_REPLY | Client 收到回复 |
| BR_TRANSACTION_COMPLETE | 驱动确认收到事务 |
| BR_DEAD_REPLY | 目标进程已死亡 |
| BR_SPAWN_LOOPER | 驱动请求创建新线程 |

### 12.2 一次非 oneway 调用的协议交互

```
Client                   Binder Driver                Server

BC_TRANSACTION ────────→
                           ──────────→ BR_TRANSACTION
←────── BR_TRANSACTION_COMPLETE
                                        (Server 处理)
                           ←────────── BC_REPLY
←────── BR_REPLY
                           ──────────→ BR_TRANSACTION_COMPLETE
```

Client 收到 `BR_TRANSACTION_COMPLETE` 后继续等，直到收到 `BR_REPLY` 才退出。

### 12.3 oneway 模式

如果方法声明为 `oneway`，Client 收到 `BR_TRANSACTION_COMPLETE` 就**立即返回**，不等 Server 处理完。这是异步调用。系统中大量回调接口（如 ApplicationThread 的很多方法）都是 oneway 的。

---

## 第十三章 Binder 的线程管理

### 13.1 Binder 线程池

每个使用 Binder 的进程都有一个 Binder 线程池：

1. 进程启动时创建主 Binder 线程，发送 `BC_ENTER_LOOPER`
2. 线程进入循环，通过 `ioctl` **阻塞等待**（不是轮询！线程在内核中睡眠，CPU 开销为零）
3. 驱动发现所有线程都在忙时，发送 `BR_SPAWN_LOOPER` 请求创建新线程
4. 默认最大 **15** 个线程（ProcessState 默认值），超过的请求排队阻塞
5. 线程处理完事务后**不销毁**，回到阻塞等待状态继续复用

### 13.2 为什么不会轻易超限？

线程池不是"每次调用创建一个新线程"，而是复用的。线程数取决于**并发峰值**，而不是总调用次数。

```
事务1 分配 → 处理 → 释放 ──┐
事务2 分配 → 处理 → 释放    │ 交替使用，线程快速释放
事务3 分配 → 处理 → 释放 ──┘

一个普通 Binder 调用耗时通常在微秒~毫秒级，线程很快就释放了。
```

一个普通 App 的 Binder 并发场景通常是：界面绘制 1~2 个、系统服务调用 1~2 个、ContentProvider 1 个，同一瞬间的峰值通常 3~5 个，远不会触及 15 的上限。

### 13.3 如果达到上限会怎样？

不会崩溃，但会**阻塞**。新的 binder 请求排队等待，直到有线程空闲。如果等待过久，可能导致 ANR（主线程发起的调用等不到回复）。真正的风险不是"线程不够"，而是某个 Binder 调用耗时过长，占住线程不释放。

### 13.4 不同进程的线程池配置

| 进程 | max_threads | 原因 |
|------|:---:|------|
| 普通 App | 15 | 默认值，足够用 |
| system_server | 31 | 要同时服务大量 App |
| surfaceflinger | 4 | 不需要太多 |
| mediaserver | 16 | 音视频并发较高 |

### 13.5 同步调用时 Client 线程的状态

Client 发起非 oneway 调用后，线程在内核中 `wait_event` 休眠，直到收到 `BR_REPLY` 才恢复。所以不能在主线程做耗时 Binder 调用，否则会 ANR。

### 13.6 进程与线程的内核映射

```
用户空间                              内核空间

ProcessState（每进程唯一）    ←→     binder_proc（每进程唯一）
IPCThreadState（每线程唯一）  ←→     binder_thread（挂在 threads 红黑树）
```

---

## 第十四章 数据传输限制与缓冲区内存管理

### 14.1 各层的大小限制

| 场景 | 限制 | 来源 |
|------|------|------|
| 驱动层 mmap 硬限制 | 4 MB | `binder_mmap()` 硬编码 |
| 普通 APP（ProcessState） | 1 MB - 8 KB ≈ 1016 KB | `BINDER_VM_SIZE` 宏 |
| ServiceManager | 128 KB | main 函数指定 |
| oneway 异步调用 | 上述的一半 ≈ 512 KB | `free_async_space = buffer_size / 2` |

普通 APP 是 Zygote fork 出来的，Zygote 通过 ProcessState 设定了 1MB-8KB 的上限。驱动只允许每个进程 mmap 一次，第二次直接返回错误。

### 14.2 缓冲区满了会怎样？

不是崩溃，而是分配失败：

```c
// 内核中的检查
static struct binder_buffer *binder_alloc_new_buf(...)
{
    if (没有足够的空闲空间) {
        pr_err("%d: binder_alloc_buf size %zd failed, "
               "no address space\n", proc->pid, size);
        return NULL;
    }
}
```

调用方会收到：

```java
android.os.TransactionTooLargeException
// 或者
android.os.DeadObjectException
```

### 14.3 系统的防御措施

```
① 单次事务大小限制
   同步事务：最大约 1MB（实际可用更小）
   所以一个大 Bitmap 直接放 Parcel 会报错

② oneway 异步调用只能用一半缓冲区
   #define BINDER_ASYNC_BUF_RATIO  2
   async_free_space = total / 2 ≈ 512KB
   防止异步洪水把缓冲区全占了，导致连同步调用也做不了

③ 及时释放
   同步调用：处理完 reply 后 Parcel.recycle() 触发 BC_FREE_BUFFER
   异步调用：执行完 onTransact 后自动释放

④ 内核按需分配物理页
   缓冲区物理页不是一上来就占 1MB 物理页
   用到哪页分配哪页
```

### 14.4 日常开发中真正会踩坑的场景

```java
// ❌ 踩坑：Intent 传大图
intent.putExtra("image", hugeBitmap);
// Bitmap 序列化后可能好几 MB → TransactionTooLargeException

// ✅ 正确做法：用 ContentProvider / 文件 / 共享内存
Uri uri = saveToFile(bitmap);
intent.putExtra("image_uri", uri);


// ❌ 踩坑：oneway 高频调用
for (int i = 0; i < 10000; i++) {
    service.onewayMethod(data);  // 异步，不等回复，疯狂发
}
// 512KB 异步缓冲区瞬间打满

// ✅ 正确做法：批量合并或加流控
service.batchMethod(dataList);
```

### 14.5 传输大数据的替代方案

- **匿名共享内存（Ashmem）**：Binder 只传文件描述符，实际数据在共享内存中
- **ContentProvider.openFile()**：返回 ParcelFileDescriptor，读写大文件
- **Socket**：持续的大数据流传输

### 14.6 Android 的内存管理体系

Android 给每个应用的内存限制主要是 **Java Heap** 的上限（`dalvik.vm.heapsize`，通常 128~512MB）。一个 APP 的完整内存构成：

```
用户空间
├── Java Heap       ← 受 heapsize 硬限制，超了就 OOM
├── Native Heap     ← malloc 分配，没有 per-process 硬上限
├── mmap 映射区域    ← so 库、文件映射、Binder mmap 等
├── 共享内存(Ashmem) ← 可跨进程共享的内存区域
├── 栈              ← 线程栈
└── 代码段/数据段

内核空间
├── 该进程的 binder_proc、binder_buffer 等
├── 文件描述符对应的内核对象
└── 其他内核资源
```

本质：Java Heap 是硬限制，Native Heap 和共享内存是软限制。不会在某个固定数字上挡住你，而是通过 LMK（Low Memory Killer）等系统内存压力机制间接约束。

---

## 第十五章 Binder 的死亡通知机制

Client 可以通过 `linkToDeath` 注册死亡回调：

```java
IBinder.DeathRecipient deathRecipient = () -> {
    // Server 死了，做清理和重连
};
service.linkToDeath(deathRecipient, 0);
```

底层原理：驱动在 Server 的 binder_node 上记录死亡通知注册。当 Server 进程退出时，驱动遍历其所有 binder_node，向注册了死亡通知的 Client 发送 `BR_DEAD_BINDER`。

---

## 第十六章 Android 中共享内存的使用场景

### 16.1 概述

Android 中共享内存（主要是 Ashmem / Anonymous Shared Memory 和较新的 SharedMemory API）被广泛使用，但严格来说大多数场景并非"0 次拷贝"。

### 16.2 主要使用场景

**① 图形系统（SurfaceFlinger / Gralloc）——最核心的场景**

App 渲染界面时，通过 GraphicBuffer（底层是 Gralloc 分配的共享内存 / DMA-buf）绘制帧。绘制完成后，通过 BufferQueue 把 buffer 的文件描述符传给 SurfaceFlinger。SurfaceFlinger 映射同一块内存进行合成，**像素数据本身没有被拷贝**。

**② 音频系统（AudioFlinger）**

App 与 AudioFlinger 之间通过共享内存传递音频 PCM 数据。AudioTrack / AudioRecord 使用环形缓冲区（shared memory ring buffer），生产者写入、消费者读取，避免了音频数据的跨进程拷贝。

**③ ContentProvider 查询结果（CursorWindow）**

`CursorWindow` 底层就是一块 Ashmem，服务端把数据库查询结果写入共享内存，客户端直接映射读取。

**④ Camera 预览 / 拍照**

Camera HAL 产出的帧数据通过 Gralloc buffer（DMA-buf / ION）在 Camera 服务、App、GPU 之间共享，不需要拷贝像素数据。

**⑤ Binder IPC 传输大数据时**

当 Bundle 超过 Binder 限制时，系统会回退到共享内存方式（Binder 只传 fd，实际数据在共享内存中）。

### 16.3 是 0 次拷贝吗？

| 层面 | 说明 |
|------|------|
| **有效载荷（像素/音频/数据库行）** | ✅ 基本是 0 次拷贝。数据始终在同一块物理内存上，多个进程通过 mmap 映射到各自虚拟地址空间。 |
| **控制信息（fd / 事务描述）** | ❌ 不是 0 拷贝。fd 需要通过 Binder 传递，Binder 本身会做一次 copy_from_user，但这只是几十字节。 |

更准确的说法是：**数据载荷（payload）是 0 次拷贝，控制路径上有少量拷贝。**

---

## 第十七章 IPC 方式选型指南

| 场景 | 推荐 | 原因 |
|------|------|------|
| 远程方法调用 + 多线程并发 | AIDL | Binder 线程池天然支持并发 |
| 远程方法调用 + 不需要并发 | Messenger | 底层是 AIDL，用 Handler 串行化消息 |
| 跨进程数据共享（CRUD） | ContentProvider | 系统级支持，基于 Binder |
| 一对多实时通信 | Socket | Binder 的 C/S 模型不适合多对多 |
| 传输大数据 | Ashmem / ContentProvider.openFile | Binder 有 1MB 限制 |
| 简单单向数据传递 | Intent / Bundle | 最简单，数据类型有限 |

---

## 附录A AMS 与 ActiveServices 的关系

AMS（ActivityManagerService）管的事情太多，所以把不同职责拆分委托给专门的类：

```
ActivityManagerService（老板，统管一切）
│
├── ActiveServices          专门管 Service 组件
│     startService / bindService / stopService
│
├── ActivityTaskManagerService (Android 10+)
│     专门管 Activity 组件
│
├── BroadcastQueue           专门管广播分发
│
├── ContentProviderHelper    专门管 ContentProvider
│
├── ProcessList              专门管进程
│
└── OomAdjuster              专门算进程优先级
```

以 bindService 为例，AMS 只是个转发器：

```java
// ActivityManagerService.java
final ActiveServices mServices;  // 持有 ActiveServices 实例

public int bindService(...) {
    // 直接转交给 ActiveServices
    return mServices.bindServiceLocked(...);
}
```

所以文章中看到 `ActiveServices.bindServiceLocked()` 时，知道它就是 AMS 内部负责 Service 管理的类，调用链是 **APP → AMS → ActiveServices**。

---

## 附录B 如何阅读 AMS 等系统服务源码

### 为什么在 Android Studio 中找不到 AMS

Android Studio 里只有 **SDK 的公开 API 存根**，不包含系统服务实现代码。`com.android.server.am.ActivityManagerService` 在 `frameworks/base/services/` 下，不属于 SDK。

### 查看方法

```
① 在线看（最方便）
   https://cs.android.com  （Google 官方，搜 ActivityManagerService）
   http://androidxref.com

② 下载 AOSP 源码（最完整）
   路径：frameworks/base/services/core/java/com/android/server/am/

③ 反编译设备上的 jar
   adb pull /system/framework/services.jar
   jadx services.jar -d output/
```

### 阅读建议

AMS 单文件上万行，不要通读。带着具体问题搜索入口：

- startActivity 流程 → 搜 `startActivityAsUser`
- bindService 流程 → 搜 `bindServiceLocked`
- 进程启动 → 搜 `startProcessLocked`

---

## 附录C 用 adb 观察 Binder 线程

### 方法一：查看线程名（最常用，无需 root）

Binder 线程池中的线程命名规则是 `Binder:PID_序号`：

```bash
# 先拿到目标应用的 PID
adb shell pidof com.example.myapp
# 假设输出 18388

# 列出所有线程名，过滤 Binder
adb shell cat /proc/18388/task/*/comm | grep -i binder
```

典型输出：

```
Binder:18388_1
Binder:18388_2
Binder:18388_3
Binder:18388_4
HwBinder:18388_1     ← HIDL 用的 hwbinder 线程，不占 binder 线程池配额
```

### 方法二：用 ps 命令看线程

```bash
adb shell ps -T -p 18388 | grep -i binder
```

输出包含线程状态（`S` = Sleep 睡眠中，`R` = Running 运行中）：

```
u0_a579  18388 14309 ... S binder:18388_1
u0_a579  18388 14310 ... S binder:18388_2
u0_a579  18388 14336 ... S binder:18388_3
```

**所有线程都是 S（Sleep）状态**，说明此刻并发 Binder 调用数是 0。这些线程只是曾经被创建过、现在空闲复用中。

### 方法三：统计数量（一键脚本）

```bash
adb shell "PID=\$(pidof com.example.myapp); \
grep -r '^Binder:' /proc/\$PID/task/*/comm 2>/dev/null | wc -l"
```

### 方法四：查看驱动级详细状态（需 root）

```bash
adb shell su -c "cat /sys/kernel/debug/binder/proc/18388"
```

输出中能看到 `requested threads`、`ready threads`、`max threads` 等驱动级的线程池状态信息。

---

## 结语

Binder 的核心脉络：

```
Linux 进程隔离
  → 需要 IPC
    → Binder 驱动提供内核级通信基础设施
      → mmap 实现一次拷贝
        → ServiceManager 管理服务注册查询
          → Native 层封装 C/S 架构（BpBinder/BBinder/ProcessState/IPCThreadState）
            → Java 层通过 JNI 桥接（Binder/BinderProxy/JavaBBinder）
              → AIDL 自动生成 Stub/Proxy 模板代码
                → 四大组件全部通过 Binder 与系统服务通信
```

一次跨进程调用的本质：**A 的线程进入内核态 → 向 B 的缓冲区拷贝数据 + 挂事务描述到 B 的队列 + 唤醒 B 的线程 → A 睡眠等回复。B 处理完后做对称的三步操作唤醒 A。** 理解了这个，再去看源码细节就不会迷失方向。
