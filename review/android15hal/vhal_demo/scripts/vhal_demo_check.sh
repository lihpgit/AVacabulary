#!/usr/bin/env bash
# Demo VHAL 冒烟/排查脚本：自底向上逐层验证 "进程 → binder 注册 → HAL 自身 → CarService"。
# 用法：  ./vhal_demo_check.sh            # 全跑
#         ADB="adb -s emulator-5554" ./vhal_demo_check.sh
# 某一层失败时，下面的层不用看了——先修这一层（README「出问题怎么排查」有对照表）。
set -u
ADB=${ADB:-adb}
SVC=android.hardware.automotive.vehicle.IVehicle/default
RC_NAME=vendor.vehicle-hal-demo

step() { printf '\n\033[1;34m== %s ==\033[0m\n' "$*"; }
a()    { printf '\033[0;90m$ %s\033[0m\n' "$*"; $ADB shell "$@" 2>&1; }

step "L1 进程: init 是否拉起了服务"
a getprop init.svc.$RC_NAME            # 期望 running；restarting = 反复崩溃；空 = rc 没装进镜像
a "ps -A | grep -i vehicle"

step "L2 注册: servicemanager 里是否有 $SVC"
a "service list | grep -i automotive.vehicle"   # AIDL 服务也会列在这里
a "dumpsys -l | grep -i vehicle"

step "L3 HAL 自身: 属性表 / 配置 / 订阅"
a dumpsys $SVC --list
a dumpsys $SVC                                   # 全部值 + DefaultVehicleHal 状态

step "L3b HAL 自身: 模拟车辆（注入档位 → 车速应逐步上升）"
a dumpsys $SVC --inject 0x11400400 0 8           # GEAR_SELECTION = GEAR_DRIVE(8)
sleep 3
a dumpsys $SVC --get 0x11600207 0                # PERF_VEHICLE_SPEED，约 3s 后应接近 10 m/s（每 50ms 加 0.2，需 2.5s）

step "L4 CarService: 是否看到了 HAL 的属性配置"
a "cmd car_service get-carpropertyconfig INFO_MAKE"
a "cmd car_service get-carpropertyconfig 0x21400101"   # 厂商属性

step "L4b CarService: 读写贯通（CarService → DefaultVehicleHal → DemoVehicleHardware）"
a "cmd car_service get-property-value INFO_MAKE"
a "cmd car_service set-property-value HVAC_TEMPERATURE_SET 1 24.5"
a "cmd car_service get-property-value HVAC_TEMPERATURE_SET 1"
a "cmd car_service set-property-value 0x21400101 0 42"
a "cmd car_service get-property-value 0x21400101 0"
echo "-- 越界写，应失败 (INVALID_ARG) --"
a "cmd car_service set-property-value 0x21400101 0 5000"

step "L5 近期相关日志"
$ADB logcat -d -s DemoVehicleService DemoVehicleHardware DefaultVehicleHal VehicleService 2>&1 | tail -n 40
