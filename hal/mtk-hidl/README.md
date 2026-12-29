# hal/mtk-hidl —— 首台目标设备适配（TB375FC）

`template-hidl/` 讲通用做法，本目录只写这台设备上「跟模板不一样」的部分。

## 设备已知事实

| 项 | 值 | 来源 |
|---|---|---|
| 型号 | TB375FC（联想小新 Pad） | 设备 `ro.product.model` |
| 伪装 | OPPO Pad 6 / OPD2601，国行 ColorOS 17.0.1.201，SDK 37 | 移植 ROM 现状 |
| SoC | MT6897 | 移植包 |
| 基带 | **无**（无 modem 分区、无 `md1img`） | 移植包完整性 |
| radio HAL 形态 | **HIDL 1.5** | 与同芯片国行 OPD2405 一致 |
| 网络 | WiFi / 蓝牙，无蜂窝 | — |

## 待自查（决定这条路能不能走）

```bash
# 1 原厂 radio 相关进程与服务是否在跑
adb shell ps -A | grep -E "rild|mtk|radio|emd"
adb shell getprop | grep -iE "radio|modem|sim"

# 2 当前 IRadio 实例（有输出说明已被占用，要先让位）
adb shell dumpsys android.hardware.radio.IRadio/slot1
adb shell lshal | grep -i radio

# 3 vendor 分区可写性（决定 manifest 能不能改）
adb shell mount | grep vendor
adb shell ls -l /vendor/etc/vintf/manifest.xml

# 4 恢复路径（必须确认存在，否则不要动 vendor）
adb devices            # fastboot 下能识别？
adb shell ls /dev/block/by-name/ | grep -E "vendor|super"
```

这四条决定 `06-port-plan.md` 的 P0-1 是「改 manifest」还是「改 init 不加载」。

## 与模板的差异

| 项 | 差异 |
|---|---|
| 是否需要抢 slot | 本机无基带、无真实 modem，理论上 `IRadio/slot1` 是空的，可能不需要让位；但 ColorOS 的 mtkradioex 仍可能注册占位，需实测 |
| AIDL 模块 | 本机是 HIDL，不做 AIDL 那套 `IRadioSim/IRadioMessaging` 拆分 |
| 数据面 | 本机本来就只能走 WiFi，`tun0` 方案天然契合，不存在「切蜂窝/WiFi」的复杂度 |
| sepolicy | 自写 HAL 是新的 domain，需要 `devices/tb375fc/` 下补 `.te` 与 `file_contexts` |

## 风险声明

改 `/vendor` 的 manifest 属于会破坏开机的操作。做之前必须：

1. 备份 `vendor` 分区镜像与 `/vendor/etc/vintf/manifest.xml` 原文
2. 确认 TWRP / fastboot 可用（本机已有 TWRP，见 `devices/tb375fc/`）
3. 改完第一次开机若卡动画，走 `adb shell` 或 TWRP 回滚，不要反复刷整包

前置条件不满足就不要开始——P0-1 做不了，后面 P0-2 到 P4 全是白干。
