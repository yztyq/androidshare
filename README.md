# 安卓互联（AndroidShare）

**把手机的通信能力（短信 / 移动数据 / 可选通话）和屏幕共享到无基带的 Android 平板上。**

以 AOSP 公共接口为主，不依赖任何厂商私有协议。少数国产 ROM 上绕不开的地方（自带拨号器 / 短信的呼出拦截）用 LSPosed 注入补齐——那是通用框架能力，不是厂商私有协议。

---

## 目标

一句话：**让一台没有基带的 Android 设备，用上另一台手机的通信能力和屏幕；两端可以是任意品牌，不绑厂商、不绑 SoC、系统升级不废。**

拆成五件具体的事：

| # | 目标 | 验收标准 |
|---|---|---|
| 1 | **通信共享** | 平板上能收短信、发短信、拨电话、接电话，状态栏显示手机那张卡的运营商与信号 |
| 2 | **网络共享** | 平板不插卡、不连 Wi-Fi 也能上网，流量走手机的移动数据 |
| 3 | **屏幕共享** | 手机屏幕投到平板窗口里，画面跟手；在平板窗口上点按滑动能反向操作手机 |
| 4 | **文件互传** | 两端双向拖文件，不经过第三方 App、不经过外网 |
| 5 | **跨品牌** | 手机与平板可以是不同品牌、不同 SoC，任意组合 |

**明确不做的**：不写虚拟 SIM 插槽固件、不改 modem、不逆向厂商私有 daemon。这三样一旦沾上，就会像现有方案一样被一次系统升级锁死。

代价是接受"应用层实现"：平板侧不出现真正的 SIM 卡（系统里看不到"SIM 已插入"），所有通信能力由本应用自己的界面和 LSPosed 注入来承载。

---

## 现在到哪了（v0.1.2，2026-12-30）

**已经在两台真机上跑起来的**（手机提供 SIM 与热点，平板使用）：

| 能力 | 状态 | 真机表现 |
|---|---|---|
| 配对（BLE + 配对码，20 秒过期） | ✅ 可用 | 一次配对，两端派生同一把密钥，之后不再需要口令同步 |
| 建链（软 AP + TCP 7303） | ✅ 可用 | 手机开热点给平板，或平板开热点给手机，按角色自动分流 |
| 断开 | ✅ 可用 | 唯一判据是"平板是否仍关联本次对接的热点 SSID"，关掉投屏不会被误判为断开 |
| 通信共享：拨号 | ✅ 可用 | 平板发起拨号，手机侧自动拨出 |
| 通信共享：短信 | ✅ 可用 | 平板收发，走手机的真实短信通道 |
| 通信共享：SIM 状态 | ✅ 可用 | 平板显示手机的运营商、信号格数、号码后四位 |
| **通话音频** | ⚠️ 单向 | 平板能出声、手机静音（参照蓝牙耳机路由）；**上行（平板麦克风→对方）尚未实现** |
| 屏幕共享 | ✅ 可用 | 手机侧 `scrcpy-server 5.2`，H.264 / 1920 长边 / 30fps / 6Mbps，平板硬解上屏 |
| 反向操作 | ✅ 可用 | 平板窗口上的触摸与按键回流到手机 |
| 网络共享 | ✅ 可用 | 平板经手机热点上网，手机侧做 NAT |
| 文件互传 | ✅ 可用 | 双栏窗口，双向拖拽 |
| 自带拨号器 / 短信注入 | ✅ 可用 | LSPosed 模块 hook `placeCall` 与 `sendTextMessage`，改投本应用通道 |
| ALsim 状态栏图标 | ✅ 可用 | 跟随系统蓝牙图标定位，锁屏时隐藏 |

**已知问题（诚实记录）**

1. **间歇性"点哪儿都没反应"**。系统 ANR 记录已经指向本应用主线程：`Input dispatching timed out (HomeActivity is not responding. Waited 5000ms for MotionEvent(action=DOWN))`。已排除进程冻结、输入分发冻结、浮窗吃触摸、投屏链路卡死；目前怀疑与 root 串行锁和整机内存吃紧叠加有关。已在进程内挂主线程看门狗，卡住超过 1.6 秒自动落栈，等待下一次现场定案。
2. **通话音频单向**，见上表。
3. **投屏长跑未测**：连续投屏 30 分钟以上的稳定性还没有数据。
4. **平板侧没有真 SIM**：`dumpsys` 里看不到 SIM 记录，第三方 App 认不到卡。这是应用层方案的固有边界，不是 bug。

**和原设计的分歧（必须说清）**

本仓库早期规划是"自写 radio HAL 接管平板 radio"（见下文架构与路线图）。实际推进时改走了**应用层 + LSPosed 注入**：不动 vendor、不碰 modem、不需要刷 HAL，装一个 APK 加一个 Xposed 模块就能跑。

HAL 那条路仍然有效、也没有被放弃，只是它要改 vendor 分区、风险和验证成本都高得多，所以先让应用层这条路把功能跑通。下文的设计文档保留原样，作为 HAL 路线的资产。

**产物**

| 包 | 版本 | 用途 |
|---|---|---|
| `androidshare-v0.1.2.apk` | v0.1.2 (2) | 主程序，手机与平板各装一份，按角色分流 |
| `androidshare-nativedial-v0.1.2.apk` | v0.1.2 (2) | LSPosed 模块，让自带拨号器 / 短信走本应用通道 |

详细进度见 [PROGRESS-2027-01-02.md](PROGRESS-2027-01-02.md)，逐轮改动与踩坑见 [DEVLOG.md](DEVLOG.md)。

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

早期设计的代价是"平板侧要自己写 radio HAL"。实际推进下来发现这条路不是必须的：当前版本完全不写 HAL，用应用层服务 + LSPosed 注入就把短信、拨号、上网、投屏全部跑通了（见「现在到哪了」）。两条路的收益一致：**不绑厂商、不绑 SoC、可长期维护**。

---

## 能力分级（原设计，按 radio HAL 路线划分）

这张表是**建库时按 HAL 路线定的验收分级**，原样保留，作为那条线继续推进时的对照。实际交付现状见前面的「现在到哪了」。

| 档 | 能力 | 原设计依赖 | HAL 路线状态 | 实际落地 |
|---|---|---|---|---|
| **L1** | 短信收发 | 信令通道 + 手机侧 SMS 宿主 + 平板侧假 SIM | 未完成 | **换方案**：应用层界面 + LSPosed 注入，真机已可用 |
| **L2** | 移动数据 | L1 + `tun0` 隧道 + NAT | 未完成 | **换方案**：软 AP + 手机侧 NAT，平板直连热点上网，真机已可用 |
| **L3** | 通话 | L2 + 音频通道 | 未完成 | **换方案**：应用层 `TelecomManager` + root 音轨，能拨出、下行有声，上行未做 |
| **L4** | 屏幕共享 + 反向操作 | 仅传输层，**不经过 HAL** | **已完成** | 按原设计完成：`scrcpy-server` 采集 + 硬解上屏 + 触摸回流 |

四档里只有 **L4** 是按原设计做完的——它本来就不碰 radio，只复用传输层。

L1–L3 在功能层面已经能用（见上一节的能力表），但走的不是这张表写的那条路：没有假 SIM、没有 `tun0`、没有自写 radio HAL。所以站在 HAL 路线看，它们**仍未完成**，只是被应用层方案提前顶上了。

L1 是 HAL 路线的唯一里程碑：打通 HAL / 传输 / 宿主三层，L2 只是换一个 bridge。这条线要真正验证，仍得过 P1（平板侧假 SIM 独立跑通）。

---

## 架构

### 一、实际交付的架构（应用层，v0.1.2）

两端装的是**同一个 APK**，运行时按角色分流：手机那台当提供方，平板那台当使用方。

```
┌─ 平板（使用方，无基带）
│  com.androidshare（app/home，同一份 APK）
│   ├─ HomeActivity             三张卡：通信共享 / 网络共享 / 投屏
│   ├─ SoftApClient             接热点看护；连上就是"已连接"的唯一判据
│   ├─ LinkService        7303  信令 + 短信 / 拨号 / SIM 状态
│   ├─ MirrorService      7301  收流 → MediaCodec 硬解 → 浮窗 TextureView
│   ├─ CallAudioPlayer          通话下行：MODE_IN_COMMUNICATION 出声
│   └─ ALsim 状态栏图标           跟随系统蓝牙图标定位，锁屏隐藏
│  com.androidshare.nativedial（LSPosed 模块）
│   └─ hook 自带拨号器 placeCall / 短信 sendTextMessage → 本通道
└─

        ↕  CSHR 自定义帧（AES-GCM）：7303 信令与数据 / 7301 投屏

┌─ 手机（提供方，插卡 + 开热点）
│  com.androidshare（同一份 APK）
│   ├─ SoftApHostService        软 AP（wlan2）
│   ├─ LinkServerService  7303  RIL 请求 → 真实 Telephony / SmsManager
│   ├─ ScreenCaptureService     scrcpy-server 5.2 → H.264 → 7301
│   └─ RootTap            7399  采 VOICE_DOWNLINK（通话下行音轨）
└─
```

投屏流向（与通信流并行）：

```
手机                                        平板
scrcpy-server 5.2（SurfaceControl 采集）      MediaCodec 硬解 → TextureView 浮窗
        ↓ H.264 硬编                                  ↑
   VIDEO_FRAME / VIDEO_CONFIG 分片 ───────────────────┘
        ↑
   INPUT（归一化坐标）←── 触摸 / 按键
        ↓
   scrcpy 控制通道注入
```

没有假 SIM、没有 `tun0`、没有自写 radio HAL：平板上的"SIM 状态"是本应用自己的界面加状态栏图标，短信与拨号由 LSPosed 把系统自带应用的动作接过来。

### 二、早期设计的架构（radio HAL 路线，未开始）

这一版是建库时画的，保留作后续分支的资产，当前代码并未实现。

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

原设计针对 HAL 路线的四个决策：

1. **平板侧完全接管 radio**，不「借」厂商的 modem —— 避免 `IRadioConfig` 单例冲突
2. **协议透传 Parcel 字节**，不重新设计 RIL 序列化 —— 省掉一整层 bug
3. **信令与数据通道分离** —— BLE 跑信令（省电、常连），TCP 跑数据（带宽）
4. **投屏不经过 HAL** —— 它和 Telephony 没有交集，只在同一条传输上跑另几类消息

第 4 条正是现在唯一按原设计落地的部分。

详见 [docs/01-architecture.md](docs/01-architecture.md) 与 [docs/07-display-share.md](docs/07-display-share.md)。

---

## 目录

```
androidshare/
├── settings.gradle.kts / build.gradle.kts / gradle/   Android 侧构建入口
├── app/
│   ├── home/           正式应用壳：一个 APK 两副面孔（采集 + 接收 + 通信共享 + 投屏 + 互传 + ALsim）
│   ├── display-recv/   平板侧接收端（library，被 home 打包）：7301 收流 + 解码 + 输入回流
│   └── display-demo/   投屏自环演示：本机验证 编码→分片→重组→解码→上屏
├── phone/app/          手机侧采集端（library，被 home 打包）：scrcpy-server 采集 + H.264
├── core/
│   ├── kotlin/         共用协议与投屏（CSHR 帧、AES-GCM、VideoDecoder、TextureShareView）
│   │                   └── src/test/resources/vectors.json  与 Python 对拍的测试向量
│   └── cpp/            共用：帧编解码、加密（HAL 路线用）
├── lsp/
│   ├── nativedial/     独立 APK：hook 自带拨号器 / 短信，改投本通道
│   ├── vircomm/        OPPO vircomm 数据面桥（探索性，未启用）
│   └── xposed-api-stub/ Xposed API 编译期桩
├── magisk/             priv-app 形态的模块打包
├── devices/
│   └── tb375fc/        设备专属：sepolicy、init rc、屏蔽清单（HAL 路线）
├── design/             UI 大样图与素材
├── docs/               设计文档（架构 / 协议 / 设备矩阵 / 路线图 / 开源清点 / 移植 / 投屏 / 构建）
├── scripts/            辅助脚本
├── tools/
│   ├── device-check.sh 设备准入自查
│   └── display-check/  投屏分片/重组验证（PC 侧，无依赖；含测试向量生成器）
├── hal/                radio HAL 路线（未开始）：template-hidl 骨架 + mtk-hidl
├── transport/          传输 daemon（HAL 路线的 Python 参考实现）
└── third_party/
    └── cuttlefish-modem-simulator/   上游 modem 模拟器源码（Apache-2.0，原样引入）
```

**应用层路线换设备几乎零成本**：装同一个 APK 即可，不用写任何设备专属代码——手机那台只要有 root 和热点能力，平板那台只要能连 Wi-Fi。

**HAL 路线换设备才需要写 `devices/<机型>/` 这一层**，其余复用。

---

## 目标设备

**已跑通的组合**（应用层路线，v0.1.2 真机验证）：

| 角色 | 设备 | 状态 |
|---|---|---|
| 平板侧 | OPPO Pad 6（HA2245SK，无基带，已 root） | ✅ 已跑通，v0.1.2 日常在用 |
| 手机侧 | 红魔 11 Pro+（NX809J / 骁龙 8 Elite，已 root，提供 SIM 与热点） | ✅ 已跑通，v0.1.2 日常在用 |

**HAL 路线的目标设备**（未开始）：

| 角色 | 设备 | 状态 |
|---|---|---|
| 平板侧（首台） | 联想小新 Pad TB375FC（MT6897 / HIDL 1.5 / 无基带） | 未开始 |
| 手机侧（首台） | 红魔 11 Pro+（NX809J / AIDL v4） | 未开始 |

注意：两端 HAL 形态不同（HIDL vs AIDL）**不影响本项目** —— 两端不走 radio HAL 通信，走自定义协议。

---

## 设备准入

**应用层路线（当前）**：手机要能 root（Magisk）——软 AP 与通话音轨都靠它；平板只要能连 Wi-Fi、能装 APK 就行，**不需要改 vendor 分区，也不需要刷任何镜像**。

**HAL 路线（未开始）**：平板要能改 vendor 分区、有 recovery，且能 root。不能 root 就不行。

完整条件与自查脚本见 [docs/03-device-matrix.md](docs/03-device-matrix.md)。

---

## 快速开始

### 一、只想用（装包即用，不用编译）

| 装什么 | 装在哪 |
|---|---|
| `androidshare-v0.1.2.apk` | 手机、平板各一份 |
| `androidshare-nativedial-v0.1.2.apk` | 只装平板（LSPosed 模块） |

前提：手机已 root（Magisk）且能开热点；平板装了 LSPosed（只为自带拨号器/短信那一步，不装也能用本应用自己的界面）。

流程：两端都打开「安卓互联」→ 手机首页发起配对（BLE，20 秒内平板确认）→ 平板接上手机热点 → 三张卡自动变「已连接」，通信共享、网络共享、投屏随即可用。

### 二、自己编译（JDK 17 + Android SDK 35 + Gradle 8.9+）

```bash
./gradlew :app:home:assembleDebug :lsp:nativedial:assembleDebug

# 产物
# app/home/build/outputs/apk/debug/home-debug.apk            主壳，两机各一份
# lsp/nativedial/build/outputs/apk/debug/nativedial-debug.apk  LSPosed 模块

# 协议对拍单测，不需要真机
./gradlew :core:kotlin:testDebugUnitTest
```

`core/kotlin/src/test/resources/vectors.json` 里的期望值是 Python 版实跑录下来的，所以这个单测通过 = 两份实现逐字节一致。详见 [docs/09-build.md](docs/09-build.md)。

### 三、HAL 路线（未开始，以下是那条线的准备资产）

**1. 上游可复用代码（已就位，9067 行）**

`third_party/cuttlefish-modem-simulator/` 里是 cuttlefish 的 modem 模拟器原样代码：SIM 卡文件系统（54 个 EF）、短信 PDU 编解码、通话状态机、网络注册、86 条 AT 命令。**modem 该有的行为它都有**，我们只换掉它的通道层。

清点与证据见 [docs/05-opensource-inventory.md](docs/05-opensource-inventory.md)，改造清单见 [docs/06-port-plan.md](docs/06-port-plan.md)。

**2. 那条线要写的代码**

| 要做 | 在哪 |
|---|---|
| 平板侧 171 个 HIDL 方法（35 个真写，136 个壳） | `hal/template-hidl/` + `hal/mtk-hidl/` |
| 两端传输与配对 | `transport/` |
| 手机侧宿主 | `phone/app/` |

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

**3. 手机侧采集 → PC 接收（平板还没适配时代的验证路径，已被 scrcpy 方案取代）**

```bash
# PC：先起接收器，它会报帧率、码率、重组质量
python tools/display-check/recv.py            # 监听 0.0.0.0:7301

# 手机：装上采集端，填 PC 的局域网 IP，点开始并同意投屏授权
gradle :phone:app:installDebug
```

现在投屏走 `scrcpy-server`，这条 MediaProjection 自采集的路留着做对照与回退。详见 [docs/10-capture.md](docs/10-capture.md) 与 [phone/app/README.md](phone/app/README.md)。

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

这张表是 **HAL 路线**的阶段推进表。P1–P5 在那条路线上均未开始；对应功能目前由应用层方案提供（见「现在到哪了」）。两个分支不冲突，可以并行，但别把"功能能用了"当成"P 阶段过了"。

**档 2（让系统认为本机有基带）的纸面方案已经写出来**：[docs/13-remote-sim.md](docs/13-remote-sim.md) —— 三层分层、虚拟 `IRadio` 必报字段清单（按"真/假/缺"三态标注）、`ConnectionService` 接入 Telecom、通话音频、与 OPPO 通信共享的互斥切换状态机、Magisk 与固化的边界。**仍是设计，未落地。** 2027-01-02 对其中"系统原生认卡"这一档做了实测裁决：卡点是厂商私有对端协议，不是配置问题，HAL 层不再投入，结论与证据见 [docs/14-virtualmodem-hal-gate.md](docs/14-virtualmodem-hal-gate.md)。

**P1 是生死线**：自写 HAL 在那个设备上跑不起来，后面全废，要及早验证。

详见 [docs/04-roadmap.md](docs/04-roadmap.md)。

---

## 许可

本项目自身许可**待定**（需在正式分发前补 `LICENSE`）。

`third_party/` 下的代码为 **Apache License 2.0**，来自 Google cuttlefish 项目，原始版权头逐文件保留，未作修改。分发时需一并保留其版权声明。
