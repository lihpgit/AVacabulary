/*
 * Demo VHAL - 属性 config 与初始值
 */
#include "DemoProperties.h"

#include <utility>

namespace vhal_demo {

namespace {

// 构造一个 area config。access 要和 VehiclePropConfig.access 保持一致：
// DefaultVehicleHal 的权限检查是"prop 级 access 或 area 级 access 任一满足即可"，
// 但下游（CarService）读 config 时，两处不一致容易造成困惑，所以统一填。
aidlvhal::VehicleAreaConfig makeArea(int32_t areaId, aidlvhal::VehiclePropertyAccess access) {
    aidlvhal::VehicleAreaConfig area;
    area.areaId = areaId;
    area.access = access;
    return area;
}

aidlvhal::VehiclePropValue makeValue(int32_t prop, int32_t areaId) {
    aidlvhal::VehiclePropValue v;
    v.prop = prop;
    v.areaId = areaId;
    v.status = aidlvhal::VehiclePropertyStatus::AVAILABLE;
    return v;
}

}  // namespace

std::vector<aidlvhal::VehiclePropConfig> buildDemoPropConfigs() {
    using Access = aidlvhal::VehiclePropertyAccess;
    using Mode = aidlvhal::VehiclePropertyChangeMode;

    std::vector<aidlvhal::VehiclePropConfig> configs;

    // 1) INFO_MAKE: STATIC + READ。
    //    全局属性约定带一个 areaId=0 的 area config（与 AOSP 默认 JSON 一致）。
    {
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropInfoMake;
        c.access = Access::READ;
        c.changeMode = Mode::STATIC;
        c.areaConfigs.push_back(makeArea(0, Access::READ));
        configs.push_back(std::move(c));
    }

    // 2) PERF_VEHICLE_SPEED: CONTINUOUS + READ。
    //    连续属性必须填 min/maxSampleRate，否则订阅时采样率校验会失败。
    //    DefaultVehicleHal 会把客户端请求的频率钳到 [min,max] 再传给 IVehicleHardware::subscribe。
    {
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropPerfVehicleSpeed;
        c.access = Access::READ;
        c.changeMode = Mode::CONTINUOUS;
        c.minSampleRate = 1.0f;
        c.maxSampleRate = 10.0f;
        c.areaConfigs.push_back(makeArea(0, Access::READ));
        configs.push_back(std::move(c));
    }

    // 3) GEAR_SELECTION: ON_CHANGE + READ。
    //    configArray 与 areaConfig.supportedEnumValues 都列出支持的档位。
    //    本 demo 的硬件层会据此拒绝不在列表里的值。
    {
        const std::vector<int32_t> gears = {
                toInt32(aidlvhal::VehicleGear::GEAR_PARK),
                toInt32(aidlvhal::VehicleGear::GEAR_REVERSE),
                toInt32(aidlvhal::VehicleGear::GEAR_NEUTRAL),
                toInt32(aidlvhal::VehicleGear::GEAR_DRIVE),
        };
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropGearSelection;
        c.access = Access::READ;
        c.changeMode = Mode::ON_CHANGE;
        c.configArray = gears;
        aidlvhal::VehicleAreaConfig area = makeArea(0, Access::READ);
        area.supportedEnumValues = std::vector<int64_t>(gears.begin(), gears.end());
        c.areaConfigs.push_back(std::move(area));
        configs.push_back(std::move(c));
    }

    // 4) HVAC_POWER_ON: ON_CHANGE + READ_WRITE，两个座位区域。
    {
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropHvacPowerOn;
        c.access = Access::READ_WRITE;
        c.changeMode = Mode::ON_CHANGE;
        c.areaConfigs.push_back(makeArea(kSeatRow1Left, Access::READ_WRITE));
        c.areaConfigs.push_back(makeArea(kSeatRow1Right, Access::READ_WRITE));
        configs.push_back(std::move(c));
    }

    // 5) HVAC_TEMPERATURE_SET: ON_CHANGE + READ_WRITE，每区 [16,28] 摄氏度。
    //    configArray 的含义见 VehicleProperty.aidl：
    //      [0]=最小摄氏度*10  [1]=最大摄氏度*10  [2]=摄氏度步进*10
    //      [3]=最小华氏度*10  [4]=最大华氏度*10  [5]=华氏度步进*10
    //    这里沿用 AOSP 默认配置 {160, 280, 5, 608, 824, 9}，
    //    并要求 area 的 min/maxFloatValue 与 configArray 一致。
    {
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropHvacTemperatureSet;
        c.access = Access::READ_WRITE;
        c.changeMode = Mode::ON_CHANGE;
        c.configArray = {160, 280, 5, 608, 824, 9};
        for (int32_t seat : {kSeatRow1Left, kSeatRow1Right}) {
            aidlvhal::VehicleAreaConfig area = makeArea(seat, Access::READ_WRITE);
            area.minFloatValue = 16.0f;
            area.maxFloatValue = 28.0f;
            c.areaConfigs.push_back(std::move(area));
        }
        configs.push_back(std::move(c));
    }

    // 6) VHAL_HEARTBEAT: ON_CHANGE + READ。
    //    只声明 config。事件由 DefaultVehicleHal::checkHealth 每 3s 产生，
    //    前提是 IVehicleHardware::checkHealth() 返回 OK。
    //    不声明的话，CarWatchdog 订阅它会收到 INVALID_ARG。
    {
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropVhalHeartbeat;
        c.access = Access::READ;
        c.changeMode = Mode::ON_CHANGE;
        c.areaConfigs.push_back(makeArea(0, Access::READ));
        configs.push_back(std::move(c));
    }

    // 7) 厂商属性：ON_CHANGE + READ_WRITE，范围 [0, 1000]。
    {
        aidlvhal::VehiclePropConfig c;
        c.prop = kPropVendorCounter;
        c.access = Access::READ_WRITE;
        c.changeMode = Mode::ON_CHANGE;
        aidlvhal::VehicleAreaConfig area = makeArea(0, Access::READ_WRITE);
        area.minInt32Value = 0;
        area.maxInt32Value = 1000;
        c.areaConfigs.push_back(std::move(area));
        configs.push_back(std::move(c));
    }

    return configs;
}

std::vector<aidlvhal::VehiclePropValue> buildDemoInitialValues() {
    std::vector<aidlvhal::VehiclePropValue> values;

    {
        aidlvhal::VehiclePropValue v = makeValue(kPropInfoMake, 0);
        v.value.stringValue = "DemoMotors";
        values.push_back(std::move(v));
    }
    {
        aidlvhal::VehiclePropValue v = makeValue(kPropPerfVehicleSpeed, 0);
        v.value.floatValues = {0.0f};
        values.push_back(std::move(v));
    }
    {
        aidlvhal::VehiclePropValue v = makeValue(kPropGearSelection, 0);
        v.value.int32Values = {toInt32(aidlvhal::VehicleGear::GEAR_PARK)};
        values.push_back(std::move(v));
    }
    for (int32_t seat : {kSeatRow1Left, kSeatRow1Right}) {
        aidlvhal::VehiclePropValue power = makeValue(kPropHvacPowerOn, seat);
        power.value.int32Values = {1};
        values.push_back(std::move(power));

        aidlvhal::VehiclePropValue temp = makeValue(kPropHvacTemperatureSet, seat);
        temp.value.floatValues = {22.0f};
        values.push_back(std::move(temp));
    }
    {
        aidlvhal::VehiclePropValue v = makeValue(kPropVendorCounter, 0);
        v.value.int32Values = {0};
        values.push_back(std::move(v));
    }
    return values;
}

}  // namespace vhal_demo
