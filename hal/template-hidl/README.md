# hal/template-hidl —— HIDL 版 radio HAL 骨架

本目录不是可编译代码，而是**施工图**：把「171 个方法要写什么」和「怎么注册上去」讲清楚，实际编译产物放 `hal/mtk-hidl/`（设备具体实现）。

## 文件

| 文件 | 内容 |
|---|---|
| `methods.md` | 171 个方法的处理分档：哪些真写、哪些只留壳、壳怎么批量生成 |
| `android.hardware.radio@1.5-service.xml` | VINTF manifest 片段，注册 `IRadio/slot1` |

## 使用顺序

1. 读 `methods.md` 的「三档处理」，知道工作量基线是「先铺 171 个壳」
2. 用 `libril/ril_service.cpp`（AOSP，8478 行）里同名方法的实现体当模板，抄签名、抄回调构造，只换中间的转发目标
3. 按 `06-port-plan.md` P0-1 让原厂 radio 退出
4. 把 manifest 片段合进 `vendor/etc/vintf/manifest.xml`，重打包 vendor
5. 验证：`adb shell dumpsys android.hardware.radio.IRadio/slot1`

## 为什么非得完全接管

平板上如果留着厂商的 radio HAL，会出现两个 `IRadio/slot1` 实现抢同一个 fqname；或者我们注册成功但框架仍绑到原厂实现上，`TelephonyManager` 读到的还是「无卡」。

没有「半接管」这个选项——要么全是我们的，要么全不管用。

AIDL 机型另说：AIDL 按实例注册，`IRadioSim`、`IRadioMessaging` 各自独立，可以只接管短信相关的那几个。这是 AIDL 相对 HIDL 的最大工程优势，也是二期只做 AIDL 时能省掉 136 个空壳的原因。
