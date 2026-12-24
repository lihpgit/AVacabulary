# 把 Demo VHAL 加进某个 product。
#
# 用法：在你的 product makefile（如 device/<vendor>/<product>/device.mk）里
#   $(call inherit-product, <本目录路径>/product/vhal_demo.mk)
#
# 注意：这个文件只能"加入"demo，不能"移除"原有的 VHAL。
# 据我记忆，PRODUCT_PACKAGES 里被 inherit-product 继承来的条目，在子 makefile 里用
# filter-out 删不掉（继承值在最后统一展开）——这点来自记忆，本机未实测。
# 所以稳妥做法是直接改源 makefile，手动去掉原来的 VHAL 实现，否则两个进程抢同一个
# 服务名 android.hardware.automotive.vehicle.IVehicle/default，后启动的那个 addService 失败。
# 具体改哪一行见 README「集成到源码树」。

VHAL_DEMO_PATH := $(patsubst %/,%,$(dir $(lastword $(MAKEFILE_LIST))))/..

PRODUCT_PACKAGES += android.hardware.automotive.vehicle@V3-demo-service

# 给 ...@V3-demo-service 打 hal_vehicle_default_exec 标签（见 sepolicy/file_contexts）。
BOARD_VENDOR_SEPOLICY_DIRS += $(VHAL_DEMO_PATH)/sepolicy
