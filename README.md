# 安卓互联（AndroidShare）

**把手机的通信能力（短信 / 移动数据 / 可选通话）和屏幕共享到无基带的 Android 平板上。**

只依赖 AOSP 公共接口实现，不使用任何厂商私有协议。

---

## 为什么做这个

现有方案（ColorOS 通信共享、HyperOS 妙享、多屏协同等）都建立在各自私有的三件套上：

| 组件 | 性质 |
|---|---|
| 虚拟 SIM 插槽 | 厂商 modem 固件定制（如 MTK `mtkradioex` 的 `vircomm`） |
| virtual RIL | 厂商写的 userspace radio HAL |
| 手机侧宿主 daemon | 厂商私有（如 ColorOS `/odm/bin/commcenterd`） |

三者都是闭源，逆向一次就锁死在版本上，系统一升级就废。

**AndroidShare 走的是另一条路**：只用 `IRadio` / `TelephonyManager` / `SmsManager` 这些 AOSP 标准接口，自己拼一套。

代价是平板侧要自己写 radio HAL，收益是**不绑厂商、不绑 SoC、可长期维护**。

---

## 能力分级

本项目分三档交付，按顺序推进，每档独立可用：

| 档 | 能力 | 依赖 | 状态 |
|---|---|---|---|
| **L1** | 短信收发 | 信令通道 + 手机侧 SMS 宿主 | 规划中 |
| **L2** | 移动数据 | L1 + `tun0` 隧道 + NAT | 规划中 |
| **L3** | 通话 | L2 + 音频通道 | 可选，最后做 |
| **L4** | 屏幕共享 + 反向操作 | 仅传输层，**不经过 HAL** | 规划中 |

L1 是唯一里程碑：它打通了 HAL / 传输 / 宿主三层，L2 只是换一个 bridge。

L4 独立于 L1–L3，可以和它们并行推进——它不碰 radio，只复用同一条传输。

---

## 架构

```
┌─ 平板侧（无基带 Android）
│   Telephony 框架
│       ↓
│   androidshare-hal        自写 radio HAL（HIDL / AIDL）
│       ├─ IRadio 接口实现
│       ├─ 假 UICC（APDU 响应器）
│       └─ 后端 = 网络请求
│       ↓
│   androidshare-transport  发现 + 加密 + 收发
└─

          ↕  自定义帧（AES-GCM）

┌─ 手机侧（有卡的 Android）
│   androidshare-transport
│       ↓
│   AndroidShareHost     priv-app 前台服务
│       ├─ IMSI / ICCID  → TelephonyManager
│       ├─ APDU          → 真实 UICC
│       ├─ 短信           → SmsManager
│       ├─ 数据           → tun0 + NAT
│       └─ 通话           → TelecomManager（可选）
└─
```

三个关键设计决策：

1. **平板侧完全接管 radio**，不「借」厂商的 modem —— 避免 `IRadioConfig` 单例冲突
2. **协议透传 Parcel 字节**，不重新设计 RIL 序列化 —— 省掉一整层 bug
3. **信令与数据通道分离** —— BLE 跑信令（省电、常连），TCP 跑数据（带宽）
4. **投屏不经过 HAL** —— 它和 Telephony 没有交集，只在同一条传输上跑另几类消息

投屏流向（与上面的通信流完全并行）：

```
手机                                       平板
MediaProjection / SurfaceControl            MediaCodec 解码 → SurfaceView
        ↓ MediaCodec 硬编 H.264                      ↑
   CSHR VIDEO_FRAME 分片  ──────────────────────────┘
        ↑
   CSHR INPUT（归一化坐标）←── 触摸 / 按键
        ↓
InputManager.injectInputEvent
```

详见 [docs/01-architecture.md](docs/01-architecture.md) 与 [docs/07-display-share.md](docs/07-display-share.md)。

---

## 目录

```
androidshare/
├── settings.gradle.kts / build.gradle.kts / gradle/   Android 侧构建入口
├── docs/               设计文档（架构 / 协议 / 设备矩阵 / 路线图 / 开源清点 / 移植方案 / 投屏 / 构建）
├── third_party/
│   └── cuttlefish-modem-simulator/   上游 modem 模拟器源码（Apache-2.0，原样引入）
├── core/
│   ├── cpp/            共用：帧编解码、加密（HAL 和 transport 用）
│   └── kotlin/         共用：同上（手机侧 App 用）；含投屏解码与输入回流
│                       └── src/test/resources/vectors.json  与 Python 对拍的测试向量
├── app/
│   └── display-demo/   投屏自环演示：本机验证 编码→分片→重组→解码→上屏
├── hal/
│   ├── template-hidl/  radio HAL 骨架 + 方法矩阵（HIDL 版，可直接移植）
│   └── mtk-hidl/       MTK 具体实现（第一台设备目标）
├── transport/          传输 daemon（两端共用一份；Python 参考实现已达标）
├── phone/app/          手机侧采集端（MediaProjection → 硬编 → 分片 → 发送）；最终形态为 priv-app
├── devices/
│   └── tb375fc/        设备专属：sepolicy、init rc、屏蔽清单
└── tools/
    ├── device-check.sh 设备准入自查
    └── display-check/  投屏分片/重组验证（PC 侧，无依赖；含测试向量生成器）
```

**每新增一台设备，只需写 `devices/<机型>/` 这一层。** 其余全部复用。

---

## 目标设备

| 角色 | 设备 | 状态 |
|---|---|---|
| 平板侧（首台） | 联想小新 Pad TB375FC（MT6897 / HIDL 1.5 / 无基带） | 待适配 |
| 手机侧（首台） | 红魔 11 Pro+（NX809J / 骁龙 8 Elite / AIDL v4） | 待适配 |

注意：两端 HAL 形态不同（HIDL vs AIDL）**不影响本项目** —— 两端不走 radio HAL 通信，走自定义协议。

---

## 设备准入

一句话：**平板能改 vendor 分区、有 recovery，就能做；不能 root 就不行。**

完整条件与自查脚本见 [docs/03-device-matrix.md](docs/03-device-matrix.md)。

---

## 快速开始

当前仓库的实质内容分两块：

**1. 上游可复用代码（已就位，9067 行）**

`third_party/cuttlefish-modem-simulator/` 里是 cuttlefish 的 modem 模拟器原样代码：SIM 卡文件系统（54 个 EF）、短信 PDU 编解码、通话状态机、网络注册、86 条 AT 命令。**modem 该有的行为它都有**，我们只换掉它的通道层。

清点与证据见 [docs/05-opensource-inventory.md](docs/05-opensource-inventory.md)，改造清单见 [docs/06-port-plan.md](docs/06-port-plan.md)。

**2. 自己的活儿**

| 要做 | 在哪 |
|---|---|
| 平板侧 171 个 HIDL 方法（35 个真写，136 个壳） | `hal/template-hidl/` + `hal/mtk-hidl/` |
| 两端传输与配对 | `transport/` |
| 手机侧宿主 | `phone/app/` |
| 投屏采集 + 平板解码 + 输入回流 | `phone/app/` + `core/kotlin/` |

```bash
# 设备自查（判断目标设备属于哪一档）
bash tools/device-check.sh <serial>

# 投屏分片/重组验证（只需 Python 3.8+，不必等真机）
cd tools/display-check
python make_sample.py && python replay.py sample.cshr
python -m unittest test_assembler -v

# 重新生成 Kotlin 侧的对拍向量（改了协议或判死条件才需要）
python make_vectors.py
```

**3. Android 侧构建（需要 JDK 17 + Android SDK 35 + Gradle 8.9+）**

```bash
./gradlew :core:kotlin:testDebugUnitTest    # 跑与 Python 的对拍，不需要真机
./gradlew :core:kotlin:assembleDebug

./gradlew :app:display-demo:installDebug    # 装到平板上看投屏自环出图
```

`core/kotlin/src/test/resources/vectors.json` 里的期望值是 Python 版实跑录下来的，
所以这个单测通过 = 两份实现逐字节一致。`app/display-demo` 是投屏的自环演示——
不需要手机、不需要网络，设备自己编码再自己解码上屏。详见
[docs/09-build.md](docs/09-build.md) 与 [app/display-demo/README.md](app/display-demo/README.md)。

**4. 手机侧采集 → PC 接收（平板还没适配时的验证路径）**

```bash
# PC：先起接收器，它会报帧率、码率、重组质量
python tools/display-check/recv.py            # 监听 0.0.0.0:7301

# 手机：装上采集端，填 PC 的局域网 IP，点开始并同意投屏授权
gradle :phone:app:installDebug
```

手机侧走 MediaProjection（普通 APK 就能跑），编码器开 surface 输入，
分片后经 `CshrLink` 发送。详见 [docs/10-capture.md](docs/10-capture.md)
与 [phone/app/README.md](phone/app/README.md)。

---

## 路线图

| 阶段 | 内容 | 验收 | 状态 |
|---|---|---|---|
| **P-1** | 屏蔽原厂 radio 栈的空壳试验 | 系统能正常进桌面 | 未开始 |
| **P0** | 两端 TCP 通道 | 1000 包零丢失，延迟 <30ms | **参考实现达标**（含断网 3s 恢复），Android 侧待写 |
| **P1** | 平板侧假 SIM 独立跑通 | `dumpsys` 显示 SIM READY | 未开始 |
| **P2** | 假 SIM 接上手机真实信息 | 平板显示手机真实 IMSI | 未开始 |
| **P3** | 短信双向（L1） | 平板短信 App 能发能收 | 未开始 |
| **P4** | 数据共享（L2） | 平板能上网 | 未开始 |
| **P5** | 通话（L3，可选） | 能拨号接听 | 未开始 |

**P1 是生死线**：自写 HAL 在那个设备上跑不起来，后面全废，要及早验证。

详见 [docs/04-roadmap.md](docs/04-roadmap.md)。

---

## 许可

本项目自身许可**待定**（需在正式分发前补 `LICENSE`）。

`third_party/` 下的代码为 **Apache License 2.0**，来自 Google cuttlefish 项目，原始版权头逐文件保留，未作修改。分发时需一并保留其版权声明。
