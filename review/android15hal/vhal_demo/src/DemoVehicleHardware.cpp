/*
 * Demo VHAL - "车辆硬件"层实现。设计说明见 DemoVehicleHardware.h 顶部。
 */
#define LOG_TAG "DemoVehicleHardware"

#include "DemoVehicleHardware.h"

#include <utils/Log.h>
#include <utils/SystemClock.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <sstream>

namespace vhal_demo {

namespace {

using aidlvhal::StatusCode;
using aidlvhal::VehiclePropertyAccess;
using aidlvhal::VehiclePropertyType;
using aidlvhal::VehiclePropValue;

// 模拟线程的节拍。连续属性上报频率的上限 = 1000ms / 50ms = 20Hz，
// 大于 config 里的 maxSampleRate(10Hz)，所以任何合法订阅都能被满足。
constexpr std::chrono::milliseconds kTickInterval(50);
// worker 超过这个时间没转过一圈，就认为 HAL 卡死，checkHealth 返回失败。
constexpr std::chrono::seconds kHealthTimeout(1);
// 模拟车速：每个 tick 向目标速度逼近的步长（0.2 m/s / 50ms = 4 m/s²）。
constexpr float kSpeedStepPerTick = 0.2f;
constexpr float kDriveSpeedMps = 10.0f;
constexpr float kReverseSpeedMps = -2.0f;

int64_t steadyNowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

bool isGlobalProp(int32_t propId) {
    return (propId & toInt32(aidlvhal::VehicleArea::MASK)) == toInt32(aidlvhal::VehicleArea::GLOBAL);
}

int32_t propType(int32_t propId) {
    return propId & toInt32(VehiclePropertyType::MASK);
}

bool hasAccess(VehiclePropertyAccess have, VehiclePropertyAccess need) {
    return (toInt32(have) & toInt32(need)) == toInt32(need);
}

// area 级 access 优先；未填(NONE)时回退到 prop 级。
VehiclePropertyAccess effectiveAccess(const aidlvhal::VehiclePropConfig& config,
                                      const aidlvhal::VehicleAreaConfig& area) {
    return area.access != VehiclePropertyAccess::NONE ? area.access : config.access;
}

// 比较"业务内容"，忽略 timestamp：用于判断 on-change 属性是否真的变了。
bool sameValue(const VehiclePropValue& a, const VehiclePropValue& b) {
    return a.status == b.status && a.value.int32Values == b.value.int32Values &&
           a.value.floatValues == b.value.floatValues &&
           a.value.int64Values == b.value.int64Values && a.value.byteValues == b.value.byteValues &&
           a.value.stringValue == b.value.stringValue;
}

std::string hex(int32_t v) {
    char buf[16];
    snprintf(buf, sizeof(buf), "0x%08x", static_cast<uint32_t>(v));
    return buf;
}

std::string propName(int32_t propId) {
    switch (propId) {
        case kPropInfoMake:
            return "INFO_MAKE";
        case kPropPerfVehicleSpeed:
            return "PERF_VEHICLE_SPEED";
        case kPropGearSelection:
            return "GEAR_SELECTION";
        case kPropHvacPowerOn:
            return "HVAC_POWER_ON";
        case kPropHvacTemperatureSet:
            return "HVAC_TEMPERATURE_SET";
        case kPropVhalHeartbeat:
            return "VHAL_HEARTBEAT";
        case kPropVendorCounter:
            return "VENDOR_DEMO_COUNTER";
        default:
            return "UNKNOWN";
    }
}

// base 传 0：同时支持十进制和 0x 前缀的十六进制（属性 ID 习惯写 hex）。
bool parseInt32(const std::string& s, int32_t* out) {
    if (s.empty()) return false;
    char* end = nullptr;
    errno = 0;
    long long v = strtoll(s.c_str(), &end, 0);
    if (errno != 0 || end == s.c_str() || *end != '\0') return false;
    // 属性 ID 的最高位在 VENDOR group 下可能是 0x2...，仍在 int32 内；
    // 其它 group 超 int32 的值按无符号 32 位解释。
    if (v < INT32_MIN || v > UINT32_MAX) return false;
    *out = static_cast<int32_t>(static_cast<uint32_t>(v));
    return true;
}

bool parseFloat(const std::string& s, float* out) {
    if (s.empty()) return false;
    char* end = nullptr;
    errno = 0;
    float v = strtof(s.c_str(), &end);
    if (errno != 0 || end == s.c_str() || *end != '\0' || !std::isfinite(v)) return false;
    *out = v;
    return true;
}

std::string formatValue(const VehiclePropValue& v) {
    std::ostringstream os;
    os << hex(v.prop) << " (" << propName(v.prop) << ") area=" << hex(v.areaId)
       << " status=" << toInt32(v.status) << " ts=" << v.timestamp;
    if (!v.value.int32Values.empty()) {
        os << " int32=[";
        for (size_t i = 0; i < v.value.int32Values.size(); i++) {
            os << (i ? "," : "") << v.value.int32Values[i];
        }
        os << "]";
    }
    if (!v.value.floatValues.empty()) {
        os << " float=[";
        for (size_t i = 0; i < v.value.floatValues.size(); i++) {
            os << (i ? "," : "") << v.value.floatValues[i];
        }
        os << "]";
    }
    if (!v.value.int64Values.empty()) {
        os << " int64=[";
        for (size_t i = 0; i < v.value.int64Values.size(); i++) {
            os << (i ? "," : "") << v.value.int64Values[i];
        }
        os << "]";
    }
    if (!v.value.byteValues.empty()) os << " bytes(" << v.value.byteValues.size() << ")";
    if (!v.value.stringValue.empty()) os << " str=\"" << v.value.stringValue << "\"";
    return os.str();
}

}  // namespace

// ============================================================================
// 构造 / 析构
// ============================================================================

DemoVehicleHardware::DemoVehicleHardware() : mLastLoopNs(steadyNowNs()) {
    for (auto& config : buildDemoPropConfigs()) {
        const int32_t propId = config.prop;
        mConfigsById.emplace(propId, std::move(config));
    }

    const int64_t now = ::android::elapsedRealtimeNano();
    for (auto& value : buildDemoInitialValues()) {
        value.timestamp = now;
        const Key key(value.prop, value.areaId);
        mValues.emplace(key, std::move(value));
    }

    // 所有成员都已就绪，最后再启动线程。
    mWorker = std::thread([this] { workerLoop(); });
    ALOGI("DemoVehicleHardware created: %zu property configs, %zu initial values",
          mConfigsById.size(), mValues.size());
}

DemoVehicleHardware::~DemoVehicleHardware() {
    {
        std::lock_guard<std::mutex> lock(mQueueMutex);
        mStop = true;
    }
    mQueueCv.notify_all();
    if (mWorker.joinable()) {
        mWorker.join();
    }
}

// ============================================================================
// 属性 config
// ============================================================================

std::vector<aidlvhal::VehiclePropConfig> DemoVehicleHardware::getAllPropertyConfigs() const {
    std::vector<aidlvhal::VehiclePropConfig> configs;
    configs.reserve(mConfigsById.size());
    for (const auto& [propId, config] : mConfigsById) {
        (void)propId;
        configs.push_back(config);
    }
    return configs;
}

// 早启动阶段（CarService/watchdog 起来之前），DefaultVehicleHal 可能只查单个属性，
// 不一定等 getAllPropertyConfigs。真实实现里如果 getAllPropertyConfigs 要走网络，
// 这里必须能不依赖网络就返回（见 IVehicleHardware.h 的注释）。
std::optional<aidlvhal::VehiclePropConfig> DemoVehicleHardware::getPropertyConfig(
        int32_t propId) const {
    const auto* config = findConfig(propId);
    if (config == nullptr) return std::nullopt;
    return *config;
}

const aidlvhal::VehiclePropConfig* DemoVehicleHardware::findConfig(int32_t propId) const {
    auto it = mConfigsById.find(propId);
    return it == mConfigsById.end() ? nullptr : &it->second;
}

const aidlvhal::VehicleAreaConfig* DemoVehicleHardware::findAreaConfig(
        const aidlvhal::VehiclePropConfig& config, int32_t areaId) {
    for (const auto& area : config.areaConfigs) {
        if (area.areaId == areaId) return &area;
    }
    return nullptr;
}

int32_t DemoVehicleHardware::normalizeAreaId(int32_t propId, int32_t areaId) {
    return isGlobalProp(propId) ? 0 : areaId;
}

// ============================================================================
// get / set：binder 线程只入队，worker 线程执行并回调
// ============================================================================

aidlvhal::StatusCode DemoVehicleHardware::getValues(
        std::shared_ptr<const GetValuesCallback> callback,
        const std::vector<aidlvhal::GetValueRequest>& requests) const {
    if (callback == nullptr) return StatusCode::INVALID_ARG;

    // requests 是引用，函数返回后失效，所以任务里必须按值拷贝。
    post([this, callback, requests] {
        std::vector<aidlvhal::GetValueResult> results;
        results.reserve(requests.size());
        for (const auto& request : requests) {
            aidlvhal::GetValueResult result;
            result.requestId = request.requestId;  // 必须原样带回，上层靠它配对请求
            VehiclePropValue value;
            result.status = readValue(request.prop, &value);
            if (result.status == StatusCode::OK) {
                result.prop = std::move(value);  // 仅 OK 时才能带 prop，否则契约要求为 null
            }
            results.push_back(std::move(result));
        }
        (*callback)(std::move(results));
    });
    return StatusCode::OK;
}

aidlvhal::StatusCode DemoVehicleHardware::setValues(
        std::shared_ptr<const SetValuesCallback> callback,
        const std::vector<aidlvhal::SetValueRequest>& requests) {
    if (callback == nullptr) return StatusCode::INVALID_ARG;

    post([this, callback, requests] {
        std::vector<aidlvhal::SetValueResult> results;
        results.reserve(requests.size());
        for (const auto& request : requests) {
            aidlvhal::SetValueResult result;
            result.requestId = request.requestId;
            result.status = writeValue(request.value, /*fromVehicleSide=*/false);
            if (result.status != StatusCode::OK) {
                ALOGW("setValue failed: prop=%s area=%s status=%d",
                      hex(request.value.prop).c_str(), hex(request.value.areaId).c_str(),
                      toInt32(result.status));
            }
            results.push_back(result);
        }
        (*callback)(std::move(results));
    });
    return StatusCode::OK;
}

aidlvhal::StatusCode DemoVehicleHardware::readValue(const VehiclePropValue& request,
                                                    VehiclePropValue* out) const {
    const auto* config = findConfig(request.prop);
    if (config == nullptr) return StatusCode::INVALID_ARG;

    const int32_t areaId = normalizeAreaId(request.prop, request.areaId);
    const auto* area = findAreaConfig(*config, areaId);
    if (area == nullptr) return StatusCode::INVALID_ARG;
    if (!hasAccess(effectiveAccess(*config, *area), VehiclePropertyAccess::READ)) {
        return StatusCode::ACCESS_DENIED;
    }

    std::lock_guard<std::mutex> lock(mStateMutex);
    auto it = mValues.find(Key(request.prop, areaId));
    if (it == mValues.end()) {
        // 配置里有、但总线还没给过值。真实 HAL 里这是最常见的 NOT_AVAILABLE 来源。
        return StatusCode::NOT_AVAILABLE;
    }
    *out = it->second;
    return StatusCode::OK;
}

aidlvhal::StatusCode DemoVehicleHardware::validateValue(const aidlvhal::VehiclePropConfig& config,
                                                        const aidlvhal::VehicleAreaConfig& area,
                                                        const VehiclePropValue& value) {
    (void)config;
    const int32_t type = propType(value.prop);

    if (type == toInt32(VehiclePropertyType::BOOLEAN)) {
        if (value.value.int32Values.size() != 1) return StatusCode::INVALID_ARG;
        const int32_t v = value.value.int32Values[0];
        if (v != 0 && v != 1) return StatusCode::INVALID_ARG;
    } else if (type == toInt32(VehiclePropertyType::INT32)) {
        if (value.value.int32Values.size() != 1) return StatusCode::INVALID_ARG;
        const int32_t v = value.value.int32Values[0];
        // min==max 视为"未声明范围"（AOSP 约定，默认值都是 0）。
        if (area.minInt32Value != area.maxInt32Value &&
            (v < area.minInt32Value || v > area.maxInt32Value)) {
            return StatusCode::INVALID_ARG;
        }
        if (area.supportedEnumValues.has_value() && !area.supportedEnumValues->empty()) {
            const auto& allowed = *area.supportedEnumValues;
            if (std::find(allowed.begin(), allowed.end(), static_cast<int64_t>(v)) ==
                allowed.end()) {
                return StatusCode::INVALID_ARG;
            }
        }
    } else if (type == toInt32(VehiclePropertyType::FLOAT)) {
        if (value.value.floatValues.size() != 1) return StatusCode::INVALID_ARG;
        const float v = value.value.floatValues[0];
        if (!std::isfinite(v)) return StatusCode::INVALID_ARG;
        if (area.minFloatValue != area.maxFloatValue &&
            (v < area.minFloatValue || v > area.maxFloatValue)) {
            return StatusCode::INVALID_ARG;
        }
    }
    // STRING / 向量 / MIXED：demo 不做额外校验。
    return StatusCode::OK;
}

aidlvhal::StatusCode DemoVehicleHardware::writeValue(const VehiclePropValue& value,
                                                     bool fromVehicleSide) {
    const auto* config = findConfig(value.prop);
    if (config == nullptr) return StatusCode::INVALID_ARG;

    const int32_t areaId = normalizeAreaId(value.prop, value.areaId);
    const auto* area = findAreaConfig(*config, areaId);
    if (area == nullptr) return StatusCode::INVALID_ARG;

    if (!fromVehicleSide &&
        !hasAccess(effectiveAccess(*config, *area), VehiclePropertyAccess::WRITE)) {
        // DefaultVehicleHal 已经查过一次；硬件层再查一次是纵深防御，
        // 因为将来 IVehicleHardware 可能被别的上层（如 grpc 代理）复用。
        return StatusCode::ACCESS_DENIED;
    }
    if (auto code = validateValue(*config, *area, value); code != StatusCode::OK) {
        return code;
    }

    VehiclePropValue stored = value;
    stored.areaId = areaId;
    stored.timestamp = ::android::elapsedRealtimeNano();  // 事件时间戳语义是 elapsedRealtimeNano
    stored.status = aidlvhal::VehiclePropertyStatus::AVAILABLE;

    bool changed = false;
    {
        std::lock_guard<std::mutex> lock(mStateMutex);
        const Key key(stored.prop, areaId);
        auto it = mValues.find(key);
        changed = (it == mValues.end()) || !sameValue(it->second, stored);
        mValues[key] = stored;
    }
    // 先解锁，再回调上层：上层回调里可能再进来调 subscribe/getValues。
    if (changed) {
        emitChange({stored});
    }
    return StatusCode::OK;
}

// ============================================================================
// 订阅：只有 CONTINUOUS 属性需要硬件层配合；ON_CHANGE 属性我们一直都上报，
// 不订阅的事件会被 DefaultVehicleHal 过滤掉。
// ============================================================================

aidlvhal::StatusCode DemoVehicleHardware::subscribe(aidlvhal::SubscribeOptions options) {
    const auto* config = findConfig(options.propId);
    if (config == nullptr) return StatusCode::INVALID_ARG;
    if (config->changeMode != aidlvhal::VehiclePropertyChangeMode::CONTINUOUS) {
        return StatusCode::OK;
    }
    // DefaultVehicleHal 已把频率钳进 [minSampleRate, maxSampleRate]，这里仍防御一下。
    if (!(options.sampleRate > 0.0f) || !std::isfinite(options.sampleRate)) {
        return StatusCode::INVALID_ARG;
    }

    const auto period = std::chrono::duration_cast<Clock::duration>(
            std::chrono::duration<double>(1.0 / static_cast<double>(options.sampleRate)));
    // lastEmit 设为"一个周期前"，使下一个 tick 立刻上报第一帧，订阅者不用等一整个周期。
    const auto lastEmit = Clock::now() - period;

    std::vector<int32_t> areaIds = options.areaIds;
    if (areaIds.empty()) areaIds.push_back(0);

    std::lock_guard<std::mutex> lock(mStateMutex);
    for (int32_t areaId : areaIds) {
        const int32_t normalized = normalizeAreaId(options.propId, areaId);
        if (findAreaConfig(*config, normalized) == nullptr) return StatusCode::INVALID_ARG;
        // 同一 (prop, area) 重复订阅 = 更新频率（DefaultVehicleHal 聚合多个客户端后只告诉我们最高频率）。
        mContinuousSubs[Key(options.propId, normalized)] = ContinuousSub{period, lastEmit};
        ALOGI("subscribe prop=%s area=%s rate=%.2fHz", hex(options.propId).c_str(),
              hex(normalized).c_str(), options.sampleRate);
    }
    return StatusCode::OK;
}

aidlvhal::StatusCode DemoVehicleHardware::unsubscribe(int32_t propId, int32_t areaId) {
    std::lock_guard<std::mutex> lock(mStateMutex);
    mContinuousSubs.erase(Key(propId, normalizeAreaId(propId, areaId)));
    ALOGI("unsubscribe prop=%s area=%s", hex(propId).c_str(), hex(areaId).c_str());
    return StatusCode::OK;
}

// ============================================================================
// 回调注册与事件上报
// ============================================================================

void DemoVehicleHardware::registerOnPropertyChangeEvent(
        std::unique_ptr<const PropertyChangeCallback> callback) {
    std::lock_guard<std::mutex> lock(mCallbackMutex);
    mChangeCallback = std::move(callback);  // unique_ptr -> shared_ptr
}

void DemoVehicleHardware::registerOnPropertySetErrorEvent(
        std::unique_ptr<const PropertySetErrorCallback> callback) {
    std::lock_guard<std::mutex> lock(mCallbackMutex);
    mErrorCallback = std::move(callback);
}

void DemoVehicleHardware::emitChange(std::vector<VehiclePropValue> values) const {
    std::shared_ptr<const PropertyChangeCallback> callback;
    {
        std::lock_guard<std::mutex> lock(mCallbackMutex);
        callback = mChangeCallback;
    }
    if (callback == nullptr) {
        ALOGW("property change dropped: no callback registered yet");
        return;
    }
    (*callback)(std::move(values));
}

// "异步 set 失败"通道：set 请求已经 OK 返回之后，总线才告诉我们失败了。
// 与 setValues 的 callback 不同，这里不关联 requestId，而是按 (prop, area) 广播给订阅者。
void DemoVehicleHardware::emitSetError(int32_t propId, int32_t areaId, StatusCode code) const {
    std::shared_ptr<const PropertySetErrorCallback> callback;
    {
        std::lock_guard<std::mutex> lock(mCallbackMutex);
        callback = mErrorCallback;
    }
    if (callback == nullptr) return;

    ::android::hardware::automotive::vehicle::SetValueErrorEvent event;
    event.errorCode = code;
    event.propId = propId;
    event.areaId = areaId;
    (*callback)(std::vector<::android::hardware::automotive::vehicle::SetValueErrorEvent>{event});
}

// ============================================================================
// worker 线程与车辆模拟
// ============================================================================

void DemoVehicleHardware::post(Task task) const {
    {
        std::lock_guard<std::mutex> lock(mQueueMutex);
        mQueue.push_back(std::move(task));
    }
    mQueueCv.notify_one();
}

void DemoVehicleHardware::workerLoop() {
    ALOGI("worker thread started");
    auto nextTick = Clock::now() + kTickInterval;
    while (true) {
        std::deque<Task> batch;
        {
            std::unique_lock<std::mutex> lock(mQueueMutex);
            mQueueCv.wait_until(lock, nextTick, [this] { return mStop || !mQueue.empty(); });
            if (mStop) break;
            batch.swap(mQueue);
        }
        // 任务在锁外执行：任务里会回调上层，上层回调可能再 post 新任务。
        for (auto& task : batch) {
            task();
        }

        const auto now = Clock::now();
        if (now >= nextTick) {
            tick(now);
            nextTick = now + kTickInterval;  // 不追帧，避免卡顿后连发一串事件
        }
        mLastLoopNs.store(steadyNowNs());
    }
    ALOGI("worker thread exiting");
}

// 模拟"车在动"：档位决定目标车速，当前车速匀加速逼近目标；
// 对订阅了的连续属性，按各自周期上报。
void DemoVehicleHardware::tick(Clock::time_point now) {
    float target = 0.0f;
    {
        std::lock_guard<std::mutex> lock(mStateMutex);
        auto it = mValues.find(Key(kPropGearSelection, 0));
        if (it != mValues.end() && !it->second.value.int32Values.empty()) {
            const int32_t gear = it->second.value.int32Values[0];
            if (gear == toInt32(aidlvhal::VehicleGear::GEAR_DRIVE)) {
                target = kDriveSpeedMps;
            } else if (gear == toInt32(aidlvhal::VehicleGear::GEAR_REVERSE)) {
                target = kReverseSpeedMps;
            }
        }
    }
    const float delta = target - mSpeedMps;
    mSpeedMps += std::max(-kSpeedStepPerTick, std::min(kSpeedStepPerTick, delta));

    std::vector<VehiclePropValue> events;
    {
        std::lock_guard<std::mutex> lock(mStateMutex);

        // 无论有没有人订阅，都刷新表里的车速：这样 getValues 永远读到"最新"值。
        VehiclePropValue speed;
        speed.prop = kPropPerfVehicleSpeed;
        speed.areaId = 0;
        speed.status = aidlvhal::VehiclePropertyStatus::AVAILABLE;
        speed.timestamp = ::android::elapsedRealtimeNano();
        speed.value.floatValues = {mSpeedMps};
        mValues[Key(kPropPerfVehicleSpeed, 0)] = speed;

        // 到期的连续订阅 -> 产生事件。
        for (auto& [key, sub] : mContinuousSubs) {
            if (now - sub.lastEmit < sub.period) continue;
            auto it = mValues.find(key);
            if (it == mValues.end()) continue;
            events.push_back(it->second);
            sub.lastEmit = now;
        }
    }
    if (!events.empty()) {
        emitChange(std::move(events));
    }
}

aidlvhal::StatusCode DemoVehicleHardware::checkHealth() {
    const int64_t sinceLoopNs = steadyNowNs() - mLastLoopNs.load();
    if (sinceLoopNs > std::chrono::duration_cast<std::chrono::nanoseconds>(kHealthTimeout).count()) {
        ALOGE("worker thread stalled for %lld ms", static_cast<long long>(sinceLoopNs / 1000000));
        return StatusCode::INTERNAL_ERROR;
    }
    return StatusCode::OK;
}

// ============================================================================
// dumpsys android.hardware.automotive.vehicle.IVehicle/default [options]
// ============================================================================

DemoVehicleHardware::DumpResult DemoVehicleHardware::dump(const std::vector<std::string>& options) {
    DumpResult result;
    // 无参数：先输出我们自己的属性表，再让 DefaultVehicleHal 追加它的状态
    //（版本号、客户端数量等）。有子命令：只输出子命令结果。
    result.callerShouldDumpState = options.empty();

    if (options.empty()) {
        result.buffer = dumpValues();
        return result;
    }
    const std::string& cmd = options[0];
    if (cmd == "--help" || cmd == "-h") {
        result.buffer = dumpHelp();
    } else if (cmd == "--list") {
        result.buffer = dumpConfigs();
    } else if (cmd == "--get") {
        result.buffer = dumpGet(options);
    } else if (cmd == "--inject") {
        result.buffer = dumpInject(options);
    } else if (cmd == "--inject-error") {
        result.buffer = dumpInjectError(options);
    } else {
        result.buffer = "Unknown option: " + cmd + "\n" + dumpHelp();
    }
    return result;
}

std::string DemoVehicleHardware::dumpHelp() const {
    return "Demo VHAL debug commands (dumpsys android.hardware.automotive.vehicle.IVehicle/default ...)\n"
           "  --help                          show this help\n"
           "  --list                          list property configs\n"
           "  --get <prop> [area]             read the value held by the demo 'vehicle'\n"
           "  --inject <prop> <area> <value>  act as the vehicle ECU reporting a new value\n"
           "                                  (bypasses READ-only check, fires change event)\n"
           "  --inject-error <prop> <area> <statusCode>\n"
           "                                  fire an async set-error event (StatusCode int)\n"
           "  (no option)                     dump all values + DefaultVehicleHal state\n"
           "prop/area accept decimal or 0x-hex.\n"
           "example: --inject 0x11400400 0 8   (GEAR_SELECTION = GEAR_DRIVE)";
}

std::string DemoVehicleHardware::dumpConfigs() const {
    std::ostringstream os;
    os << "Property configs (" << mConfigsById.size() << "):\n";
    for (const auto& [propId, config] : mConfigsById) {
        os << "  " << hex(propId) << " " << propName(propId) << " access=" << toInt32(config.access)
           << " changeMode=" << toInt32(config.changeMode);
        if (config.changeMode == aidlvhal::VehiclePropertyChangeMode::CONTINUOUS) {
            os << " rate=[" << config.minSampleRate << "," << config.maxSampleRate << "]Hz";
        }
        os << " areas=[";
        for (size_t i = 0; i < config.areaConfigs.size(); i++) {
            os << (i ? "," : "") << hex(config.areaConfigs[i].areaId);
        }
        os << "]\n";
    }
    return os.str();
}

std::string DemoVehicleHardware::dumpValues() const {
    std::ostringstream os;
    std::lock_guard<std::mutex> lock(mStateMutex);
    os << "Demo vehicle values (" << mValues.size() << "):\n";
    for (const auto& [key, value] : mValues) {
        (void)key;
        os << "  " << formatValue(value) << "\n";
    }
    os << "Continuous subscriptions (" << mContinuousSubs.size() << "):\n";
    for (const auto& [key, sub] : mContinuousSubs) {
        const auto periodMs = std::chrono::duration_cast<std::chrono::milliseconds>(sub.period);
        os << "  " << hex(key.first) << " area=" << hex(key.second)
           << " period=" << periodMs.count() << "ms\n";
    }
    return os.str();
}

std::string DemoVehicleHardware::dumpGet(const std::vector<std::string>& options) const {
    int32_t propId = 0;
    int32_t areaId = 0;
    if (options.size() < 2 || !parseInt32(options[1], &propId) ||
        (options.size() >= 3 && !parseInt32(options[2], &areaId))) {
        return "usage: --get <prop> [area]";
    }
    VehiclePropValue request;
    request.prop = propId;
    request.areaId = areaId;
    VehiclePropValue value;
    const StatusCode code = readValue(request, &value);
    if (code != StatusCode::OK) {
        return "get failed, StatusCode=" + std::to_string(toInt32(code));
    }
    return formatValue(value);
}

std::string DemoVehicleHardware::dumpInject(const std::vector<std::string>& options) {
    int32_t propId = 0;
    int32_t areaId = 0;
    if (options.size() != 4 || !parseInt32(options[1], &propId) ||
        !parseInt32(options[2], &areaId)) {
        return "usage: --inject <prop> <area> <value>";
    }

    VehiclePropValue value;
    value.prop = propId;
    value.areaId = areaId;
    const int32_t type = propType(propId);
    if (type == toInt32(VehiclePropertyType::BOOLEAN) ||
        type == toInt32(VehiclePropertyType::INT32)) {
        int32_t v = 0;
        if (!parseInt32(options[3], &v)) return "bad int value: " + options[3];
        value.value.int32Values = {v};
    } else if (type == toInt32(VehiclePropertyType::FLOAT)) {
        float v = 0;
        if (!parseFloat(options[3], &v)) return "bad float value: " + options[3];
        value.value.floatValues = {v};
    } else if (type == toInt32(VehiclePropertyType::STRING)) {
        value.value.stringValue = options[3];
    } else {
        return "unsupported property type 0x" + hex(type).substr(2) + " for --inject";
    }

    const StatusCode code = writeValue(value, /*fromVehicleSide=*/true);
    return code == StatusCode::OK ? "injected OK"
                                  : "inject failed, StatusCode=" + std::to_string(toInt32(code));
}

std::string DemoVehicleHardware::dumpInjectError(const std::vector<std::string>& options) {
    int32_t propId = 0;
    int32_t areaId = 0;
    int32_t code = 0;
    if (options.size() != 4 || !parseInt32(options[1], &propId) ||
        !parseInt32(options[2], &areaId) || !parseInt32(options[3], &code) || code < 1 ||
        code > toInt32(StatusCode::NOT_AVAILABLE_SAFETY)) {
        return "usage: --inject-error <prop> <area> <statusCode 1..10>";
    }
    emitSetError(propId, normalizeAreaId(propId, areaId), static_cast<StatusCode>(code));
    return "error event fired";
}

}  // namespace vhal_demo
