/*
 * Demo VHAL - 进程入口
 *
 * 整个 VHAL 进程只做四件事：
 *   1. 配 binder 线程池并启动；
 *   2. new 出"车辆硬件"层（DemoVehicleHardware）；
 *   3. 把它塞进 AOSP 提供的 DefaultVehicleHal（BnVehicle 的完整实现）；
 *   4. 以 "<接口描述符>/default" 为名注册到 servicemanager，然后 joinThreadPool 阻塞。
 *
 * 与 hardware/interfaces/automotive/vehicle/aidl/impl/vhal/src/VehicleService.cpp
 * 唯一的区别是第 2 步换成了自己的硬件层。
 */
#define LOG_TAG "DemoVehicleService"

#include <DefaultVehicleHal.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <utils/Log.h>

#include <memory>

#include "DemoVehicleHardware.h"

using ::android::hardware::automotive::vehicle::DefaultVehicleHal;
using ::vhal_demo::DemoVehicleHardware;

int main(int /* argc */, char* /* argv */[]) {
    // 线程池上限 4（与 AOSP 默认实现一致）：CarService 的 get/set/subscribe 并发进来，
    // 而 IVehicleHardware 的 get/set 本身是异步入队，所以 binder 线程不会被总线拖住。
    if (!ABinderProcess_setThreadPoolMaxThreadCount(4)) {
        ALOGE("failed to set thread pool max thread count");
        return 1;
    }
    ABinderProcess_startThreadPool();

    auto hardware = std::make_unique<DemoVehicleHardware>();
    // DefaultVehicleHal 构造时会向 hardware 注册 property-change / set-error 回调。
    std::shared_ptr<DefaultVehicleHal> vhal =
            ::ndk::SharedRefBase::make<DefaultVehicleHal>(std::move(hardware));

    // 实例名必须与 VINTF manifest 里的 <fqname>IVehicle/default</fqname> 以及
    // CarService (AidlVehicleStub.AIDL_VHAL_SERVICE) 完全一致，差一个字符都会
    // 变成 CarService 一直 waitForDeclaredService。
    static constexpr char kInstance[] = "android.hardware.automotive.vehicle.IVehicle/default";
    ALOGI("Registering as service %s ...", kInstance);
    binder_exception_t err = AServiceManager_addService(vhal->asBinder().get(), kInstance);
    if (err != EX_NONE) {
        // 最常见原因：系统里已经有另一个进程注册了同名实例（原生 default VHAL 没被移除）；
        // 其次是 sepolicy 不允许当前域 add 这个 service（avc: denied { add }）。
        ALOGE("failed to register %s, exception: %d", kInstance, err);
        return 1;
    }

    ALOGI("Demo Vehicle Service Ready");
    ABinderProcess_joinThreadPool();

    // joinThreadPool 正常不会返回；走到这里说明 binder 线程池被关闭，让 init 重启我们。
    ALOGE("Demo Vehicle Service Exiting unexpectedly");
    return 1;
}
