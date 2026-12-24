/*
 * Demo VHAL - "车辆硬件"层
 *
 * 心智模型
 * --------
 * Android 15 的 AIDL VHAL 分两层：
 *
 *   CarService ──binder──▶ DefaultVehicleHal (AOSP 提供，复用，不改)
 *                              │  订阅管理 / 权限与区域校验 / 请求超时(30s) /
 *                              │  客户端死亡清理 / 共享内存大包 / 心跳
 *                              ▼
 *                         IVehicleHardware  ◀── 本文件实现它（厂商只需写这一层）
 *                              │
 *                              ▼
 *                      真实车上：CAN / SOME-IP / 串口 / MCU 代理 ...
 *                      本 demo：内存里的一张属性表 + 一个模拟线程
 *
 * 所以"写一个 VHAL"在 Android 15 里 = 实现 IVehicleHardware。
 * 不需要自己继承 BnVehicle，也不需要处理 binder 回调列表。
 *
 * IVehicleHardware 的几条硬契约（见 IVehicleHardware.h 注释）：
 *   1. getValues/setValues 必须"异步"：只入队后立刻返回，结果通过 callback 回传，
 *      callback 允许在别的线程调用。绝不能在 binder 线程里阻塞等总线。
 *   2. 属性变化通过 registerOnPropertyChangeEvent 注册的 callback 上报。
 *   3. 连续属性要按订阅频率上报（subscribe 告知频率）。on-change 属性值变才上报。
 *   4. checkHealth() 返回 OK，DefaultVehicleHal 才会每 3s 发 VHAL_HEARTBEAT。
 *
 * 线程模型（本 demo）：
 *   - binder 线程：getValues/setValues/subscribe/dump 被调用，只做"校验 + 入队/改表"。
 *   - worker 线程：取队列任务执行并回调；同时每 50ms 做一次"车辆模拟 tick"。
 */
#ifndef VHAL_DEMO_SRC_DEMO_VEHICLE_HARDWARE_H_
#define VHAL_DEMO_SRC_DEMO_VEHICLE_HARDWARE_H_

#include <IVehicleHardware.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "DemoProperties.h"

namespace vhal_demo {

class DemoVehicleHardware final : public ::android::hardware::automotive::vehicle::IVehicleHardware {
  public:
    // SetValuesCallback / GetValuesCallback / PropertyChangeCallback /
    // PropertySetErrorCallback 这几个类型别名继承自 IVehicleHardware。
    using DumpResult = ::android::hardware::automotive::vehicle::DumpResult;

    DemoVehicleHardware();
    ~DemoVehicleHardware() override;

    // ---- IVehicleHardware ----
    std::vector<aidlvhal::VehiclePropConfig> getAllPropertyConfigs() const override;
    std::optional<aidlvhal::VehiclePropConfig> getPropertyConfig(int32_t propId) const override;

    aidlvhal::StatusCode setValues(std::shared_ptr<const SetValuesCallback> callback,
                                   const std::vector<aidlvhal::SetValueRequest>& requests) override;
    aidlvhal::StatusCode getValues(
            std::shared_ptr<const GetValuesCallback> callback,
            const std::vector<aidlvhal::GetValueRequest>& requests) const override;

    DumpResult dump(const std::vector<std::string>& options) override;
    aidlvhal::StatusCode checkHealth() override;

    void registerOnPropertyChangeEvent(
            std::unique_ptr<const PropertyChangeCallback> callback) override;
    void registerOnPropertySetErrorEvent(
            std::unique_ptr<const PropertySetErrorCallback> callback) override;

    aidlvhal::StatusCode subscribe(aidlvhal::SubscribeOptions options) override;
    aidlvhal::StatusCode unsubscribe(int32_t propId, int32_t areaId) override;

  private:
    using Task = std::function<void()>;
    using Clock = std::chrono::steady_clock;
    // (propId, areaId)。全局属性的 areaId 统一规整为 0。
    using Key = std::pair<int32_t, int32_t>;

    struct ContinuousSub {
        Clock::duration period;  // 1 / sampleRate
        Clock::time_point lastEmit;
    };

    // ---- worker 线程 ----
    void post(Task task) const;
    void workerLoop();
    void tick(Clock::time_point now);

    // ---- 属性读写（内部用，已在 worker 线程或 dump 里调用）----
    const aidlvhal::VehiclePropConfig* findConfig(int32_t propId) const;
    static const aidlvhal::VehicleAreaConfig* findAreaConfig(
            const aidlvhal::VehiclePropConfig& config, int32_t areaId);
    static int32_t normalizeAreaId(int32_t propId, int32_t areaId);

    aidlvhal::StatusCode readValue(const aidlvhal::VehiclePropValue& request,
                                   aidlvhal::VehiclePropValue* out) const;
    // fromVehicleSide=false: 来自 CarService 的 set，需要检查 WRITE 权限。
    // fromVehicleSide=true : 模拟"车上 ECU 主动上报"（dump --inject），允许改只读属性。
    aidlvhal::StatusCode writeValue(const aidlvhal::VehiclePropValue& value, bool fromVehicleSide);
    static aidlvhal::StatusCode validateValue(const aidlvhal::VehiclePropConfig& config,
                                              const aidlvhal::VehicleAreaConfig& area,
                                              const aidlvhal::VehiclePropValue& value);

    // ---- 事件上报（不能持有 mStateMutex 调用，避免与上层回调形成锁序问题）----
    void emitChange(std::vector<aidlvhal::VehiclePropValue> values) const;
    void emitSetError(int32_t propId, int32_t areaId, aidlvhal::StatusCode code) const;

    // ---- dump 子命令 ----
    std::string dumpHelp() const;
    std::string dumpConfigs() const;
    std::string dumpValues() const;
    std::string dumpGet(const std::vector<std::string>& options) const;
    std::string dumpInject(const std::vector<std::string>& options);
    std::string dumpInjectError(const std::vector<std::string>& options);

    // 构造后不再修改，无需加锁。
    std::map<int32_t, aidlvhal::VehiclePropConfig> mConfigsById;

    // 属性当前值 + 连续属性订阅表。由 mStateMutex 保护。
    mutable std::mutex mStateMutex;
    std::map<Key, aidlvhal::VehiclePropValue> mValues;
    std::map<Key, ContinuousSub> mContinuousSubs;
    float mSpeedMps = 0.0f;  // 模拟车速，仅 worker 线程读写

    // 上层注册的回调。由 mCallbackMutex 保护；调用时先拷贝 shared_ptr 再解锁调用。
    mutable std::mutex mCallbackMutex;
    std::shared_ptr<const PropertyChangeCallback> mChangeCallback;
    std::shared_ptr<const PropertySetErrorCallback> mErrorCallback;

    // worker 任务队列。由 mQueueMutex 保护。
    mutable std::mutex mQueueMutex;
    mutable std::condition_variable mQueueCv;
    mutable std::deque<Task> mQueue;
    bool mStop = false;
    std::thread mWorker;

    // worker 每轮循环刷新，用于 checkHealth 判断 worker 是否卡死。
    std::atomic<int64_t> mLastLoopNs;
};

}  // namespace vhal_demo

#endif  // VHAL_DEMO_SRC_DEMO_VEHICLE_HARDWARE_H_
