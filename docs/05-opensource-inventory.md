# 05 · 开源组件清点（实测版）

本文只写**实际拉下来看过**的东西，每条都带路径和行数，方便复核。
拉取源与版本记录在文末。

## 结论速览

| 组件 | 我们拿它当什么 | 状态 |
|---|---|---|
| cuttlefish `modem_simulator` | modem 的**业务大脑**（SIM/短信/通话/网络） | 已引入，原样可用 |
| AOSP `hardware/interfaces/radio` | HIDL 接口定义的**唯一权威**（1.0～1.6） | 只读参考 |
| AOSP `libril/ril_service.cpp` | 171 个 HIDL 方法的**方法体模板** | 只读参考 |
| AOSP `reference-ril` | AT 通道读写（分帧、URC、超时） | 按需移植 |
| Android radio AIDL | 新机型（Android 12+）的接口体系 | 二期 |
| 3GPP TS 27.007 / 27.005 | AT 命令与短信 PDU 的规范依据 | 查表用 |
| 高通 QRTR / uqmi | 手机侧「直连基带」才需要 | 非必需 |
| ofono（Linux） | 跨系统架构参考 | 参考 |

**核心判断**：这套东西缺的从来不是「怎么模拟一台 modem」——那块开源已经做完了；缺的是**把 modem 的行为搬到另一台设备上**的传输与配对层，这部分没有现成件，得自己写。

---

## 1. cuttlefish `modem_simulator` —— 业务大脑

- 仓库 `google/android-cuttlefish`，commit `2d1688b`
- 路径 `base/cvd/cuttlefish/host/commands/modem_simulator/`
- **37 个文件 9067 行**，Apache-2.0
- 已原样拷入 `third_party/cuttlefish-modem-simulator/`

它是一台**完整软件 modem**：AT 字符串进，AT 响应出。实测覆盖：

| 能力 | 证据 |
|---|---|
| SMS PDU 编解码 | `pdu_parser.cpp` 340 行，支持 GSM7 / GSM_UCS2（`data_code_scheme_ == "08"`） |
| SMS 收发与存储 | `sms_service.cpp` 8 条命令：`+CMGS` `+CMGW` `+CMGD` `+CNMA` `+CSCB` `+CSCA=` `+REMOTESMS` |
| SIM 文件系统 | `sim_service.cpp` 1843 行，**54 个 EF 定义**（`EF_ADN 0x6F3A`、`EF_FDN 0x6F3B`、`EF_MWIS 0x6FCA`、`EF_SPN 0x6F46` …），含 `HandleSIM_IO` / `HandleCSIM_IO` / `HandleOpenLogicalChannel` |
| 通话状态机 | `call_service.cpp` 721 行，`D` `+CHLD=` `+VTS=` `+CUSD=` `+CMUT` `+WSOS=0` |
| 网络注册 / 信号 | `network_service.cpp` 1317 行，19 条命令 |
| 数据连接 | `data_service.cpp` 336 行，10 条命令 |
| 补充业务 | `sup_service.cpp` 334 行，6 条命令 |
| STK | `stk_service.cpp` 303 行，3 条命令 |
| 错误码体系 | `modem_service.h` 里的 `kCmeError*` / `kCmsError*` 常量 |
| AT 解析 | `command_parser.cpp` 133 行，支持全匹配与部分匹配（`FULL_MATCH` / `PARTIAL_MATCH`） |

合计 **86 条 AT 命令**。

**要扔掉的两块**：`channel_monitor.cpp`（vsock 通道）、`main.cpp`（host 进程入口）——它们是「host ↔ guest」的胶水，我们要换成自己的传输。

---

## 2. AOSP radio HIDL 接口定义 —— 接口权威

- 仓库 `LineageOS/android_hardware_interfaces`（AOSP `platform/hardware/interfaces` 的可用镜像），commit `a0221f1`
- 路径 `radio/1.0` … `radio/1.6`、`radio/config/*`

实测方法数（每版 `IRadio.hal` 的 `oneway` 增量）：

| 版本 | 新增 | 累计 |
|---|---|---|
| 1.0 | 129 | 129 |
| 1.1 | 6 | 135 |
| 1.2 | 6 | 141 |
| 1.3 | 3 | 144 |
| 1.4 | 10 | 154 |
| **1.5** | **17** | **171** |
| 1.6 | 29 | 200 |

**关键工程事实**：HIDL 是接口继承，`IRadio` 1.5 **要求 171 个方法全部有实现体**——不用的也必须写，标准做法是统一返回 `RadioError::REQUEST_NOT_SUPPORTED`。这决定了平板侧的工作量基线：不是「写 20 个方法」，而是「先铺 171 个壳，再填 20 个」。

`radio/1.5/IRadio.hal` 的 17 个新增方法（原文顺序）：
`setSignalStrengthReportingCriteria_1_5` `setLinkCapacityReportingCriteria_1_5` `enableUiccApplications` `areUiccApplicationsEnabled` `setSystemSelectionChannels_1_5` `startNetworkScan_1_5` `setupDataCall_1_5` `setInitialAttachApn_1_5` `setDataProfile_1_5` `setRadioPower_1_5` `setIndicationFilter_1_5` `getBarringInfo` `getVoiceRegistrationState_1_5` `getDataRegistrationState_1_5` `setNetworkSelectionModeManual_1_5` `sendCdmaSmsExpectMore` `supplySimDepersonalization`

---

## 3. AOSP `libril/ril_service.cpp` —— 方法体模板

- 仓库 `aosp-mirror/platform_hardware_ril`，commit `474332d`（2025-02-27）
- `libril/ril_service.cpp` **8478 行**

它干了件事正好是我们要的一半：**把 171 个 HIDL 方法完整实现了一遍**，每个方法内部把 HIDL 参数结构体（`Dial`、`SmsMessage`、`IccIo` …）转换成 C 结构（`RIL_Dial`、`RIL_SMS_STRUCT` …），再转给 vendor RIL，最后通过 `IRadioResponse` 回调返回。

我们要复用的正是这层**样板**：
- 参数校验与 `RadioResponseInfo` 构造
- `serial` 管理（`RequestInfo` 链表）
- 回调触发方式（`mRadioResponse->dialResponse(info, ...)`）
- `REQUEST_NOT_SUPPORTED` 的正确返回姿势

差异只有一处：它把请求转给 C 接口 + socket，我们转给 `SimService`/`SmsService` 的 handler。

---

## 4. AOSP `reference-ril` —— AT 通道

- 同仓 `reference-ril/`
- `atchannel.c` 959 行、`reference-ril.c` 3816 行、`at_tok.c`

提供 AT 通道的完整实现：多行响应收集、`+CME ERROR` 解析、URC 与命令响应的分流、超时与重试。

**用在哪**：如果最终选择「平板 ↔ 手机之间走 AT 透传」（见 `06-port-plan.md` 的路线 B），这块直接移植；如果走结构化消息，则只借鉴它的分帧与超时策略。

---

## 5. Android radio AIDL —— 二期路线

AIDL 把大接口拆成了子模块，实测目录：
`radio/aidl/android/hardware/radio/{sim,messaging,network,data,voice,modem,ims,sap,config}/`

`IRadioConfig.aidl` 在树中有 1～5 的版本快照（`aidl_api/android.hardware.radio.config/{1..5}`）。

**相比 HIDL 的好处**：AIDL 按实例注册，`IRadioSim/slot1`、`IRadioMessaging/slot1` 各自独立。**不用的模块可以不注册服务**——这直接抹掉了 HIDL 那 171 个空壳的负担。

**代价**：厂商现网机型（如红魔 11 Pro+，实测 `IRadioConfig` v4 + `IRadioData/slot1,slot2`）走 AIDL，而目标平板（TB375FC，ColorOS 17）是 HIDL 1.5，两套体系不通用。所以第一阶段只做 HIDL，AIDL 作为独立移植目标。

---

## 6. 规范文档

| 规范 | 覆盖 |
|---|---|
| 3GPP TS 27.007 | AT 命令集（`+CMGS` `+CRSM` `+CLCK` …），`modem_simulator` 的命令语义依据 |
| 3GPP TS 27.005 | 短信 PDU 格式、`+CMT`/`+CMGS` 流程 |
| 3GPP TS 51.011 / 31.102 | SIM/USIM EF 文件结构与权限 |
| 3GPP TS 24.008 | 呼叫控制、注册状态机 |

这些是「为什么 `modem_simulator` 那样写」的答案，改行为时查表。

---

## 7. 高通 QRTR 路线（可选，非必需）

若手机侧不想走「应用层桥」，而是直接读基带（`/dev/qrtr*` + QMI），可用 `libqrtr-glib` + `uqmi`。

**注意**：`libqmi` 依赖 GLib，在 Android 上跑不起来；实际要用 `uqmi`（libqmi 的命令行子集）。

**这条路线不给本项目加分**：它要求手机有真基带、root、QMI 通道未被占用，且完全绕过 Android 权限模型，与「用户态桥接」的设计目标冲突。仅在「手机侧必须绝对低延迟」的场景才考虑，一期不做。

（红魔是否真有 QRTR 节点尚未实测，需 `ls /dev/qrtr*` 确认，见 `03-device-matrix.md` 自查项。）

---

## 8. Linux 侧参考

`droidian/ofono`（仓库存在，未深入阅读）。价值在于它的**架构分层**：`RIL 抽象层 → Binder/HIDL 插件 → ofono 核心`，与我们要做的「传输层 → HAL 门面 → 业务逻辑」是同构的。若后续要移植到 Linux 平板（而非 Android），这是主参考。

---

## 缺口清单（没有现成开源件的部分）

这四块必须自己写，也正是本项目的全部工作量所在：

1. **平板侧虚拟 SIM 插槽** —— 让一台没有基带的设备，在 `TelephonyManager` 眼里「插着一张卡」。开源界没有可用件（AOSP 的模拟器方案把 modem 放在 host 侧，不能用于真机）。
2. **配对与鉴权** —— 两端首次连接的身份确认（ECDH 已在 `02-protocol.md` 定义）。
3. **传输层** —— 信令走 BLE、数据走 TCP over Wi-Fi，带断线重连与切换。
4. **手机侧宿主** —— 把收到的请求翻译成 `TelephonyManager` / `SmsManager` / `TelecomManager` 调用，并受 Android 权限与厂商后台限制。

---

## 拉取记录

```
google/android-cuttlefish               2d1688b55669b3d982b9e2f8cdce4276d6c90d73
LineageOS/android_hardware_interfaces   a0221f11248a924532444fc7de85d41998b9fe1e
aosp-mirror/platform_hardware_ril       474332d44af303d4b84d8861ab79ac9c3bb09014
```

复现：
```bash
git clone --depth 1 --filter=blob:none --sparse https://github.com/google/android-cuttlefish.git
cd android-cuttlefish && git sparse-checkout set base/cvd/cuttlefish/host/commands/modem_simulator

git clone --depth 1 --filter=blob:none --sparse https://github.com/LineageOS/android_hardware_interfaces.git
cd android_hardware_interfaces && git sparse-checkout set radio

git clone --depth 1 https://github.com/aosp-mirror/platform_hardware_ril.git
```
