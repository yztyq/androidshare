# 13 · 线路 2：Remote-SIM 远程通信（虚拟基带）

> 编号接 `12-pairing-ble.md`。
> 这份是**纸面方案**，不含已落地代码。落地进度看 `PROGRESS-*.md`。

## 0. 一句话

手机保留真实 SIM 与 modem，当"基带网关"；平板跑一个**虚拟 `IRadio`**，让系统认为本机有一张卡、有信号；通话经 **`ConnectionService` 接进 Telecom**，不走 HAL。

**不是把基带搬到平板。** 注册、鉴权、VoLTE、真实数据承载仍然全部发生在手机上。

## 1. 和 `08-commshare.md` 的关系

同一套传输，两个档位。**互斥运行**，不是二选一重做。

| | 档 1（`08-commshare.md`，已落地） | 档 2（本文，未落地） |
|---|---|---|
| 平板侧形态 | 本应用自己的界面 + 状态栏图标 | 系统认为有 SIM，原生拨号/短信/状态栏走标准流程 |
| 谁画信号格 | 我们的 overlay 图标 | SystemUI 的 `MobileSignalController` |
| 拨号从哪发起 | 本应用内 | 原生拨号盘通过 `Telecom` |
| 需要 root | 手机要（开热点） | 平板也要（HAL 身份 + sepolicy） |
| 系统升级影响 | 小 | 大（VINTF / framework 补丁 / sepolicy 都可能被冲掉） |

档 1 是现在的日常形态；档 2 是"体验对齐 ColorOS 通信共享"的那条线。

## 2. 三层分层

```
┌─ 手机（真实基带网关，priv-app 或系统签名）
│   ├─ TelephonyGateway      订阅 / 注册 / 信号 / APDU 读值 → IRadio 应答的原始数据
│   ├─ CallGateway           dial / answer / hangup / 通话状态
│   ├─ SmsGateway            收发与回执
│   ├─ AudioBridge           采 VOICE_DOWNLINK + VOICE_UPLINK，注入上行
│   └─ LinkServer   7303     CSHR 帧（复用现有协议）
└─
        ↕  CSHR 自定义帧（AES-GCM），Wi-Fi LAN 传数据、BLE 做配对与保活
┌─ 平板（无基带）
│   ├─ androidshare-radio-hal    虚拟 IRadio AIDL 实现（vendor 侧）
│   │    └─ 内部不碰 /dev/ccci*，所有请求转成 CSHR RIL_REQ 发给手机
│   ├─ SubscriptionBridge        让 UiccController/SubscriptionManager 接受这张"卡"
│   ├─ RemoteConnectionService   PhoneAccount + ConnectionService → Telecom
│   ├─ InCallService             系统通话界面
│   ├─ SmsProvider               写入本地短信库
│   └─ RemoteAudioRoute          AudioTrack/AudioRecord，MODE_IN_COMMUNICATION
└─
```

一句话分工：**HAL 负责"看起来有基带"，Telecom 负责"真把电话接起来"，音频单独打通。**

## 3. 虚拟 IRadio 必报字段清单

以 AIDL（Android 13+，`android.hardware.radio.*`）为准。HIDL 老机器要按 `android.hardware.radio@1.x` 重排，接口粒度不同。

**三态标注**：
- **真** = 必须与手机真实值一致（否则状态自相矛盾）
- **假** = 可以给合理常量（框架只校验格式，不校验真假）
- **缺** = 可以不实现（返回 `NOT_SUPPORTED`），但要确认框架不因此判死

### 3.1 `IRadioModem`

| 方法 | 关键字段 | 标注 | 说明 |
|---|---|---|---|
| `getModemActivityInfo` | — | 缺 | 可 `NOT_SUPPORTED` |
| `enableModem` / `setRadioPower` | `on` | 假 | 恒 `true`，框架据此认为 modem 上电 |
| `getBasebandVersion` | `version` | 假 | 给 `"remote-sim"` 之类，别给空串 |
| `getDeviceIdentity` | `imei`/`imeisv` | 假 | 给固定串；**不要给手机真实 IMEI**，避免双端同 IMEI 触发风控 |
| `getHardwareConfig` | — | 假 | 至少一条，`type=MODEM`、`radio=1` |
| `getModemStatus` / 设备状态回调 | — | 假 | |

### 3.2 `IRadioSim`

这张表是**最容易"有卡但无服务"**的地方。

| 方法 | 关键字段 | 标注 | 说明 |
|---|---|---|---|
| `getCardStatus` | `cardState` | 真 | 必须 `PRESENT`；`appState` 必须 `APP_READY`，不能只给 `PRESENT` |
| 同上 | `apps[].appType` | 假 | `USIM` |
| 同上 | `applications[].aidPtr` | 假 | USIM 标准 AID 即可 |
| `getIccCardStatus` 同步变体 | — | 真 | |
| `getImsiForApp` | `imsi` | 真 | 用手机真实 IMSI（长度/前缀要和 MCCMNC 自洽） |
| `getIccId` | `iccid` | 真 | 真实 ICCID；可用后 4 位脱敏给 UI，但 HAL 层给全 |
| `getSimSlotCount` | — | 假 | 单卡机给 1 |
| `setSimCardPower` | — | 假 | |
| `transmitIccSimApdu` | `response` | **按需** | 多数注册流程需要 `GET RESPONSE` / `READ BINARY` 的最小应答；纯透传手机侧的 APDU 最稳，但会引入手机侧 UICC 访问权限问题 |
| `areUiccApplicationsEnabled` | | 假 | `true` |
| `getSimPhonebookRecords` | — | 缺 | |
| `supplyIccPinForApp` 等 PIN 类 | — | 缺 | 让框架认为无需 PIN |

### 3.3 `IRadioNetwork`

| 方法 | 关键字段 | 标注 | 说明 |
|---|---|---|---|
| `getNetworkSelectionMode` | `automatic` | 假 | |
| `setNetworkSelectionModeAutomatic` | — | 假 | |
| `getOperator` | `alphaLong`/`alphaShort`/`numeric` | 真 | numeric 必须与 IMSI 前缀自洽，否则 CarrierConfig 匹配不上 |
| `getVoiceRegistrationState` | `regState`/`cellIdentity`/`accessTechnology` | 真 | `regState` 用 `REG_HOME`；`accessTechnology` 要跟上手机（NR/LTE） |
| `getDataRegistrationState` | 同上 | 真 | |
| `getSignalStrength` | `level` + `nr`/`lte` 明细 | 真 | **三套都要给**：`level`（0-4 格）、`rsrp`/`rsrq`、`ss`。只给 `level` 时状态栏会跳 |
| `getAvailableBandModes` / `setBandMode` | — | 缺 | |
| `getNetworkScan` | — | 缺 | 平板不扫描；扫了也必须回空，避免 UI 卡在"搜索网络" |
| `startNetworkScan` / `stopNetworkScan` | — | 缺 | 同上 |
| `setPreferredNetworkType` | — | 假 | 回 `onSuccess` 即可 |

### 3.4 `IRadioVoice`

| 方法 | 标注 | 说明 |
|---|---|---|
| `dial` | 真 | 转 `RIL_REQ` 给手机，手机走真实拨号 |
| `acceptCall` / `rejectCall` / `hangup` | 真 | |
| `getCurrentCalls` | 真 | 与手机 `CALL_STATE` 映射一致 |
| `setMute` / `setSpeakerMode` | 假 | 本机音频自管 |
| `getCallForward` 等补充业务 | 缺 | 返回 `NOT_SUPPORTED` |
| `sendUssd` / `cancelUssd` | 缺 | 除非手机侧透传 |

> 注意：`IRadioVoice.dial` 走通 ≠ 原生拨号盘可用。原生入口还要 `PhoneAccount` + `ConnectionService`（见 §4）。**两条都要做**，`dial` 那条主要用于系统级语音通道与通话记录一致。

### 3.5 `IRadioData`

| 方法 | 标注 | 说明 |
|---|---|---|
| `setupDataCall` | 假 | 返回 `onSetupDataCallResponse` 失败或一个空 profile；真实上网走软 AP/NAT，不走这块 |
| `deactivateDataCall` | 假 | |
| `getDataCallList` | 假 | 回空列表即可 |
| `setInitialAttachApn` / `setDataProfile` | 假 | 存进内存，回调成功 |

**关键点**：不要让 HAL 声称数据已连接——那会和热点 NAT 打架，SystemUI 还会显示一个假的"移动数据"箭头。

### 3.6 `IRadioMessaging`

| 方法 | 标注 | 说明 |
|---|---|---|
| `sendSms` / `sendSmsExpectMore` | 真 | 转手机侧 `SmsManager` |
| `acknowledgeLastIncomingSms` | 真 | |
| `writeSmsToSim` / `deleteSmsOnSim` | 缺 | |

### 3.7 `IRadioConfig` 与 `IRadioConfigIndication`

| 方法 | 标注 | 说明 |
|---|---|---|
| `getHalDeviceCapabilities` | 假 | 至少声明 `MODEM_REDIRECTION` 之外的基础能力 |
| `getNumOfLiveModems` | 假 | 1 |
| 其余 | 缺 | 注意 `IRadioConfig` 是**单例**，两个实例会直接冲突（见 §6） |

### 3.8 落地判据（按顺序过）

1. `getprop | grep radio` 能看到自建实例
2. VINTF 检查通过：`dumpsys vintf` 里 `android.hardware.radio.IRadio/slot1` 状态 OK
3. `dumpsys telephony.registry` 出现 `mServiceState=IN_SERVICE`（或至少 `mSimState=READY`）
4. `dumpsys isub` 出现一条有效订阅，`subId >= 1`
5. SystemUI 出现信号格与运营商名
6. 原生设置 → 关于手机 → SIM 状态 能看到 ICCID/IMSI 片段

**第 3 步过不了，通常是 §3.2 的 `appState` 或 §3.3 的 `numeric` 不自洽，不要去改 §3.4。**

## 4. 订阅与 Telecom

虚拟 HAL 只解决"底层接口"，系统是否认成一张卡还取决于 `UiccController` → `SubscriptionController` → `TelephonyRegistry` → `CarrierConfig` → `SystemUI`。

两条可选：

| 路线 | 做法 | 代价 |
|---|---|---|
| **A. 完整适配** | HAL 上报稳定 SIM/注册状态，配合特权让 `SubscriptionManager` 建出有效订阅 | 要碰 framework，版本敏感 |
| **B. Remote SIM 机制** | 用 AOSP 的远程订阅能力，表示为"连到手机的远程 SIM" | AOSP 的 Remote SIM 主要面向蓝牙 SIM Access，未必能承载自研 Wi-Fi 链路 |

**推荐 B 起步、A 兜底。** B 走不通时不必推倒，A 只是同一份 HAL 数据换个入口。

**原生拨号盘要能用，必须做 `ConnectionService`：**

1. 注册 `PhoneAccount`（自建，`CAPABILITY_SIM_SUBSCRIPTION` 视情况）
2. 实现 `ConnectionService.onCreateOutgoingConnection` / `onCreateIncomingConnection`
3. `Connection` 内部把 `dial/hangup/answer` 转成 CSHR 发给手机
4. 提供 `InCallService`（否则没有系统通话界面）
5. 设为默认拨号应用或让用户在"通话账户"里选中

只显示 SIM 图标、不做这层，就是档 1 的效果。

## 5. 通话音频

**这是整条线最难的一环，比虚拟 HAL 难。**

| 环节 | 手机侧 | 平板侧 |
|---|---|---|
| 下行 | root 采 `VOICE_DOWNLINK`（现有 `CallAudioTap.kt` 已验证可采） | `AudioTrack` + `MODE_IN_COMMUNICATION`（现有 `CallAudioPlayer.kt`） |
| 上行 | 需要把平板 PCM 注入通话上行（`VOICE_UPLINK` 注入或 AudioPolicy 改动） | `AudioRecord` 采麦，编码后发手机 |
| 抖缓冲 | 自适应 jitter buffer | |
| 回声 | 平板走免提时有回声，需要 AEC | |
| 保活 | 两端前台服务 + Doze 白名单 | |

现有代码只做了下行（`PROGRESS-2026-12-30.md` 里标"⚠️ 单向"），上行从未实现。

先做单向再补上行：单向就已经能满足"平板听、手机不出声"，双端体验差距主要在对方能不能听见你。

## 6. 互斥切换状态机（与 OPPO 通信共享）

**核心约束：任何时候只能有一套东西向系统声称"本机有基带"。**

### 6.1 状态

| 状态 | 含义 | 允许进 |
|---|---|---|
| `S0 STOPPED` | 两套都停，无 `IRadio/default` 注册 | 初始 / 切换中转 |
| `S1 OURS` | 自建虚拟 HAL 独占 | 由 S0 |
| `S2 OPPO` | ColorOS 通信共享独占 | 由 S0 |
| `SX CONFLICT` | 检测到两套同时在报 | 只允许强制回 S0 |

**禁止 S1 ↔ S2 直接切**，必须 `S1 → S0 → S2`。

### 6.2 切出（离开 S1）的注销清单

按顺序，每步都要验证：

1. 停止向 HAL 推送状态（`IRadioIndication` 不再发 `currentSignalStrength`/`simStatusChange`）
2. HAL 侧把 `cardState` 推到 `ABSENT`，发一次 `simStatusChange`
3. 停 `androidshare-radio-hal` 服务，`stop` + `wait`，确认进程退出
4. 移除自建订阅（`SubscriptionManager` 相关），确认 `dumpsys isub` 只剩 OPPO 或空
5. 注销 `PhoneAccount`（`TelecomManager.unregisterPhoneAccount`）
6. 清掉写入的 APN / `CarrierConfig` override
7. 恢复默认语音/短信/数据卡设置到切换前快照
8. 断手机侧网关会话，但**保留** Wi-Fi/BLE 物理连接（OPPO 还要用）
9. `cmd phone restart` 或重启 `com.android.phone` + `SystemUI`

**第 9 步不能省。** 只关界面不注销，表现为信号图标残留、无服务、默认应用指向失效线路。

### 6.3 切入 S1 的前置检查

- OPPO 通信共享已关闭且 `dumpsys isub` / `dumpsys telecom` 里看不到它的远程订阅与 `PhoneAccount`
- `/vendor/etc/vintf/manifest.xml` 里只有一个 `IRadio/slot1`
- 原厂 `rild` / MTK RIL 已确认没有被我们的实例抢 `/dev/ccci*`（无基带平板本来就没有这些节点，反而省事）

### 6.4 冲突检测

启动时做一次自检，命中任一条即判 `SX`：

- `dumpsys isub` 里订阅数 > 1 且其中一个 `subId` 来源是 OPPO 的包
- `dumpsys telecom` 里 `PhoneAccount` 数 > 1 且含 OPPO 的
- `dumpsys vintf` 出现两个 `IRadio`

## 7. 固化边界（Magisk vs 系统）

| 资产 | 开发期 | 稳定期 | 落哪 |
|---|---|---|---|
| `androidshare-radio-hal` 二进制 | Magisk 模块 `/system_ext/bin` 或 `/vendor/bin` | 固化 | `/vendor/bin` |
| init `.rc` | `post-fs-data.sh` 里 `start` | 固化 | `/vendor/etc/init` |
| VINTF fragment | 模块 overlay | 固化 | `/vendor/etc/vintf/manifest.d/` |
| sepolicy（`hal_radio` 域） | `sepolicy.rule` | 固化 | 编进 `vendor_sepolicy` 或用 `magiskpolicy` 常驻 |
| framework / SystemUI 补丁 | 模块 overlay dex | 固化 | `/system_ext/framework` |
| 互联 UI、配对、配置 | 普通 APK | 保留 | priv-app 或普通 app |
| 手机端网关 | 特权 APK（模块注入 priv-app） | 固化 | `/system_ext/priv-app` |

**结论**：不是"必须固化"，而是"越靠近 HAL 身份越要固化"。UI 与配置永远不用固化，HAL 与 sepolicy 迟早要。

## 8. 与现有代码的落点

| 需要的东西 | 现状 | 动作 |
|---|---|---|
| CSHR 帧与连接 | 已有（`core/kotlin`、`CshrConn`） | 复用 |
| RIL 请求/应答帧 | 已有（`RIL_REQ/RESP/IND`，`08-commshare.md` §2） | 复用，补 `APDU` 与 `IRadio` 细分 op |
| 手机侧状态采集 | 已有（`PhoneTelephony.kt`） | 升级为特权实现以拿全字段 |
| 通话下行音频 | 已有（`CallAudioTap` / `CallAudioPlayer`） | 复用 |
| 通话上行 | 无 | 新增 |
| 虚拟 IRadio | 无 | 新增（本文主体） |
| ConnectionService | **已有**（`ShareConnectionService` 196 行；`PhoneAccounts` 能注册 `CAPABILITY_SIM_SUBSCRIPTION` 账号，拿不到特权时降级 self-managed） | 复用，只补与虚拟 SIM 身份的联动 |
| 系统通话界面 | **已有**（`ShareInCallService` 62 行 + 自绘 `InCallActivity` 291 行） | 复用 |
| 互斥切换 | 无 | 新增 |

### 8.1 2027-01-01 复核：真缺口只剩三个

按上面这张表逐项对代码核过一遍，档 1 已经把 Telecom 这条腿走完了——`PhoneAccount`（SIM 可选）、`ConnectionService`、`InCallService`、自带拨号器注入都在跑，"系统拨号器里选「安卓互联」就能拨出"已可用。

所以档 2 剩下的真缺口只有：

1. **通话上行**（对方听见平板说话）——与 HAL 无依赖，可独立先做
2. **虚拟 IRadio**（让系统认为有 SIM，本文主体）
3. **互斥切换**（只有做了 2 才需要，且成本是 9 步注销 + 3 条冲突检测）

**顺序上先把 1 做掉**：它是"能不能真的双向通话"的唯一缺口，失败风险也最高（MTK 上给 `VOICE_UPLINK` 注入 PCM 成功率未知），早失败早知道；而且它不需要碰 vendor，出问题只回退 APK。

**2 开工前先做 R1 探针**（只读 + Magisk 级 stub），不要直接进主体：`IRadioConfig` 是单例（§6.4），一旦起不来表现为整条 radio 栈异常，平板可能连电话都打不了。

## 9. 分阶段验收

| 阶段 | 目标 | 判据 | 不通过说明什么 |
|---|---|---|---|
| **R1 假注册** | HAL 起得来、VINTF 过 | `dumpsys vintf` OK、`dumpsys telephony.registry` 有 `mSimState=READY` | `appState`/`numeric` 不自洽 |
| **R2 状态同步** | 信号/运营商与手机一致 | 平板与手机并排，格数与运营商名一致 | 信号三套字段缺失 |
| **R3 短信** | 原生短信能发能收 | 系统短信应用收发成功 | `IRadioMessaging` 或 `SmsProvider` 未接 |
| **R4 通话接入** | 原生拨号盘能拨出 | 系统拨号界面出现、对方响铃 | `ConnectionService`/`PhoneAccount` 未就位 |
| **R5 音频** | 双端有声 | 平板能听见、对方能听见平板 | 上行未做 |
| **R6 互斥** | 与 OPPO 切换无残留 | 切换 3 次（含重启/不重启），无残留订阅与图标 | §6.2 有步骤没做完 |

**每一阶段独立可用，R1–R2 不通不要做 R4。**

## 10. 风险

1. **OPPO 私有服务可能校验真实 modem**：发现状态不一致会自己断开，表现为"通信共享连上又掉"。
2. **版本敏感**：Android 17/18 的 Radio AIDL 与 13 以前的 HIDL 差别大，接口名与粒度都要按实际编译版本核对，不能照搬旧代码。
3. **伪造字段的边界**：IMEI/基带版本只是字符串，不代表本机有 modem；但给成手机真实 IMEI 会和手机撞车。
4. **`IRadioConfig` 单例**：两个实例会直接冲突，切换时务必确认旧实例已摘。
5. **无基带平板物理上无法独立注册**：所有真实射频都在手机上，这条线永远是远程代理。

## 11. 待决

- APDU 走"最小假应答"还是"透传手机侧真实 UICC"（后者要手机端 UICC 访问权限）
- Remote SIM 机制（路线 B）在目标 ColorOS 移植版上是否可用
- 双卡：手机双卡时平板呈现为一张还是两张（`getSimSlotCount` 与 `SubscriptionManager` 都要相应改）
