/*
 * Demo VHAL - 属性定义
 *
 * 这个文件回答一个问题："这个 demo 的 VHAL 对外声明了哪些属性？"
 *
 * 属性 ID 的 32 位构成（见 VehicleProperty.aidl / VehicleUtils.h）：
 *
 *   bit 28-31  VehiclePropertyGroup  SYSTEM=0x10000000 / VENDOR=0x20000000
 *   bit 24-27  VehicleArea           GLOBAL=0x01000000 / SEAT=0x05000000 ...
 *   bit 16-23  VehiclePropertyType   STRING=0x00100000 / BOOLEAN=0x00200000 /
 *                                    INT32=0x00400000 / FLOAT=0x00600000 ...
 *   bit  0-15  属性自己的序号
 *
 * 所以 PERF_VEHICLE_SPEED(0x11600207) = SYSTEM | GLOBAL | FLOAT | 0x0207。
 * 厂商自定义属性必须用 VENDOR group，否则 CarService 会把它当系统属性，
 * 在属性白名单 / 权限映射里找不到。
 */
#ifndef VHAL_DEMO_SRC_DEMO_PROPERTIES_H_
#define VHAL_DEMO_SRC_DEMO_PROPERTIES_H_

#include <VehicleHalTypes.h>

#include <cstdint>
#include <vector>

namespace vhal_demo {

namespace aidlvhal = ::aidl::android::hardware::automotive::vehicle;

// AIDL 枚举（enum class）转 int32，constexpr 以便用在常量表达式里。
template <typename E>
constexpr int32_t toInt32(E e) {
    return static_cast<int32_t>(e);
}

// ---- demo 实现的系统属性 --------------------------------------------------
// 静态属性：只读，值不变。CarService 启动期读取。
constexpr int32_t kPropInfoMake = toInt32(aidlvhal::VehicleProperty::INFO_MAKE);
// 连续属性：只读，HAL 需按订阅频率上报（单位 m/s）。
constexpr int32_t kPropPerfVehicleSpeed = toInt32(aidlvhal::VehicleProperty::PERF_VEHICLE_SPEED);
// on-change 属性：只读，值变化时上报。
constexpr int32_t kPropGearSelection = toInt32(aidlvhal::VehicleProperty::GEAR_SELECTION);
// 分区(SEAT)读写属性：areaId 是座位位掩码。
constexpr int32_t kPropHvacPowerOn = toInt32(aidlvhal::VehicleProperty::HVAC_POWER_ON);
constexpr int32_t kPropHvacTemperatureSet = toInt32(aidlvhal::VehicleProperty::HVAC_TEMPERATURE_SET);
// 心跳：DefaultVehicleHal 每 3 秒自己产生事件，HAL 实现只需要声明 config。
constexpr int32_t kPropVhalHeartbeat = toInt32(aidlvhal::VehicleProperty::VHAL_HEARTBEAT);

// ---- demo 的厂商自定义属性 -----------------------------------------------
// VENDOR | GLOBAL | INT32 | 0x0101 = 0x21400101，读写，范围 [0, 1000]。
constexpr int32_t kPropVendorCounter = toInt32(aidlvhal::VehiclePropertyGroup::VENDOR) |
                                       toInt32(aidlvhal::VehicleArea::GLOBAL) |
                                       toInt32(aidlvhal::VehiclePropertyType::INT32) | 0x0101;

// ---- 区域 ID ---------------------------------------------------------------
constexpr int32_t kSeatRow1Left = toInt32(aidlvhal::VehicleAreaSeat::ROW_1_LEFT);    // 0x1
constexpr int32_t kSeatRow1Right = toInt32(aidlvhal::VehicleAreaSeat::ROW_1_RIGHT);  // 0x4

// 构造所有属性的 VehiclePropConfig（DefaultVehicleHal 启动后通过
// IVehicleHardware::getAllPropertyConfigs 拿到它们，并据此做权限/区域/订阅校验）。
std::vector<aidlvhal::VehiclePropConfig> buildDemoPropConfigs();

// 每个属性的初始值（模拟"车上 ECU 当前的状态"）。VHAL_HEARTBEAT 不在其中，
// 由 DefaultVehicleHal 生成。
std::vector<aidlvhal::VehiclePropValue> buildDemoInitialValues();

}  // namespace vhal_demo

#endif  // VHAL_DEMO_SRC_DEMO_PROPERTIES_H_
