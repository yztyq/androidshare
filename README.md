# ComShare

**把手机的通信能力（短信 / 移动数据 / 可选通话）投射到无基带的 Android 平板上。**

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

**ComShare 走的是另一条路**：只用 `IRadio` / `TelephonyManager` / `SmsManager` 这些 AOSP 标准接口，自己拼一套。

代价是平板侧要自己写 radio HAL，收益是**不绑厂商、不绑 SoC、可长期维护**。

---

## 能力分级

本项目分三档交付，按顺序推进，每档独立可用：

| 档 | 能力 | 依赖 | 状态 |
|---|---|---|---|
| **L1** | 短信收发 | 信令通道 + 手机侧 SMS 宿主 | 规划中 |
| **L2** | 移动数据 | L1 + `tun0` 隧道 + NAT | 规划中 |
| **L3** | 通话 | L2 + 音频通道 | 可选，最后做 |

L1 是唯一里程碑：它打通了 HAL / 传输 / 宿主三层，L2 只是换一个 bridge。

---

## 架构

```
┌──────────────────────────────────────────────────────┐
│ 平板侧（无基带 Android）                                │
│                                                      │
│  Telephony 框架                                        │
│    ↓                                                 │
│  comshare-hal    自写 radio HAL（HIDL / AIDL）          │
│    ├─ IRadio 接口实现                                 │
│    ├─ 假 UICC（APDU 响应器）                           │
│    └─ 后端 = 网络请求                                 │
│    ↓                                                 │
│  comshare-transport   发现 + 加密 + 收发               │
└──────────────────────────────────────────────────────┘
                    ↕  自定义帧（AES-GCM）
┌──────────────────────────────────────────────────────┐
│ 手机侧（有卡的 Android）                                │
│  comshare-transport                                  │
│    ↓                                                 │
│  ComHost         priv-app 前台服务                     │
│    ├─ IMSI / ICCID  → TelephonyManager               │
│    ├─ APDU          → 真实 UICC                       │
│    ├─ 短信           → SmsManager                     │
│    ├─ 数据           → tun0 + NAT                     │
│    └─ 通话           → TelecomManager（可选）          │
└──────────────────────────────────────────────────────┘
```

三个关键设计决策：

1. **平板侧完全接管 radio**，不「借」厂商的 modem —— 避免 `IRadioConfig` 单例冲突
2. **协议透传 Parcel 字节**，不重新设计 RIL 序列化 —— 省掉一整层 bug
3. **信令与数据通道分离** —— BLE 跑信令（省电、常连），TCP 跑数据（带宽）

详见 [docs/01-architecture.md](docs/01-architecture.md)。

---

## 目录

```
comshare/
├── docs/               设计文档（架构 / 协议 / 设备矩阵 / 路线图）
├── core/
│   ├── cpp/            共用：帧编解码、加密（HAL 和 transport 用）
│   └── kotlin/         共用：同上（手机侧 App 用）
├── hal/
│   ├── template-hidl/  radio HAL 骨架（HIDL 版，可直接移植）
│   └── mtk-hidl/       MTK 具体实现（第一台设备目标）
├── transport/          传输 daemon（两端共用一份）
├── phone/app/          手机侧宿主 App（priv-app）
├── devices/
│   └── tb375fc/        设备专属：sepolicy、init rc、屏蔽清单
└── tools/              构建与部署脚本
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

当前仓库处于骨架阶段，第一批可执行的东西是：

```bash
# 1 设备自查（判断目标设备属于哪一档）
bash tools/device-check.sh <serial>

# 2 通道连通性测试（P0 阶段产物）
./tools/probe --peer <ip>:51820
```

---

## 路线图

| 阶段 | 内容 | 验收 | 状态 |
|---|---|---|---|
| **P-1** | 屏蔽原厂 radio 栈的空壳试验 | 系统能正常进桌面 | 未开始 |
| **P0** | 两端 TCP 通道 | 1000 包零丢失，延迟 <30ms | 未开始 |
| **P1** | 平板侧假 SIM 独立跑通 | `dumpsys` 显示 SIM READY | 未开始 |
| **P2** | 假 SIM 接上手机真实信息 | 平板显示手机真实 IMSI | 未开始 |
| **P3** | 短信双向（L1） | 平板短信 App 能发能收 | 未开始 |
| **P4** | 数据共享（L2） | 平板能上网 | 未开始 |
| **P5** | 通话（L3，可选） | 能拨号接听 | 未开始 |

**P1 是生死线**：自写 HAL 在那个设备上跑不起来，后面全废，要及早验证。

详见 [docs/04-roadmap.md](docs/04-roadmap.md)。

---

## 不做什么

- ❌ 不逆向厂商私有协议
- ❌ 不依赖 LSPosed / Vector 钩子
- ❌ 不修改手机系统分区（只 Magisk overlay）
- ❌ 不追求「像原厂一样完美」—— 先做到可用，再谈体验

---

## 许可

内部项目，暂不对外发布。
