# 01 · 架构

## 1. 三段解耦

AndroidShare 把「通信共享」拆成三段，任意一段可独立替换、独立验证：

```
[平板侧 HAL]  ──协议──  [传输层]  ──协议──  [手机侧宿主]
   RIL 接口               加密/发现             真实 API
```

| 段 | 位置 | 职责 | 可替换性 |
|---|---|---|---|
| HAL | 平板 | 把 RIL 请求变成本项目的消息 | 高（HIDL/AIDL 各一版） |
| Transport | 两端 | 发现、配对、加密、可靠传输 | 完全通用 |
| Host | 手机 | 把消息变成 Telephony/Sms/Telecom 调用 | 高（只改多卡处理） |

**为什么这样拆**：`IRadioConfig` 全局单例、`TelecomService` 独占、音频源机型相关——这些坑都关在某一段里，不互相污染。

## 2. 为什么平板侧要「完全接管」而不是「加一个 slot」

AOSP 里 `IRadioConfig.getSimSlotsStatus()` 决定创建几个 `Phone` 对象，而它是**全局唯一**的。

真 modem 的 `IRadioConfig` 已经在跑，要它多报一个 slot 只有两条路：

| 做法 | 问题 |
|---|---|
| 抢注同名 service | 后注册失败，真 modem 已占用 |
| 写代理转发并改写返回 | 工作量翻倍，且要接管所有方法 |

**所以本项目的选择是：把原厂 radio 栈整体 disable，用自己的 HAL 完全接管。**

前提是目标平板无物理基带（或基带可安全屏蔽），这样接管后没有「真卡」需要保留。

## 3. 平板侧 HAL

### 3.1 接口形态

| 设备 Android 版本 | HAL 形态 | 本项目支持 |
|---|---|---|
| ≤ 13 | HIDL `android.hardware.radio@1.x` | `hal/template-hidl` |
| ≥ 14 | AIDL `android.hardware.radio.*` v1+ | 后续补 `hal/template-aidl` |

首台 TB375FC 是 HIDL 1.5，走 `template-hidl`。

### 3.2 实现来源

骨架移植自 AOSP `hardware/google/modem_simulator`（Cuttlefish 虚拟 modem），它是同形态的 HIDL 实现，包含：

- `IRadio` 接口实现
- 假 SIM 状态机
- APDU 响应器
- DataCall 表

**改造点只有一处**：把「本地查表返回」换成「发协议请求给手机侧」。

### 3.3 最小方法集

不需要实现全部 100+ 个方法，只实现必需子集，其余返回 `RIL_E_REQUEST_NOT_SUPPORTED`：

| 分组 | 必需 |
|---|---|
| `IRadioConfig` | `getSimSlotsStatus`、`getNumOfLiveModems` |
| `IRadioSim` | `getIccCardStatus`、`getImsiForApp`、`getIccId`、`supplyIccIo`、`iccOpenLogicalChannel`、`iccCloseLogicalChannel`、`iccTransmitApduLogicalChannel` |
| `IRadioMessaging` | `sendSms`、`acknowledgeIncomingGsmSmsWithPdu` |
| `IRadioData` | `setupDataCall`、`deactivateDataCall` |
| `IRadioNetwork` | `getSignalStrength`、`getOperator` |
| `IRadioVoice` | `dial`、`acceptCall`、`hangup`（仅 L3） |

## 4. 传输层

### 4.1 双通道

| 通道 | 承载 | 用途 | 特性 |
|---|---|---|---|
| 信令 | BLE GATT | 配对、心跳、短消息（短信、状态） | 常连、省电、带宽低 |
| 数据 | TCP over Wi-Fi | 大包（数据面、音频） | 按需建立、带宽高 |

两者独立，信令挂了数据还能跑，反之亦然。

### 4.2 发现

`NsdManager`（mDNS）优先，失败回退 BLE 广播。

### 4.3 可靠性

- 帧级校验（CRC32）
- 序号 + 重传（窗口 64）
- 心跳 5s，3 次丢失判死

## 5. 手机侧宿主

用 Android 官方 API，不用 AT、不用 QMI：

| 能力 | API | 权限 |
|---|---|---|
| IMSI | `TelephonyManager.getSubscriberId(subId)` | `READ_PRIVILEGED_PHONE_STATE` |
| ICCID | `TelephonyManager.getSimSerialNumber(subId)` | 同上 |
| APDU | `TelephonyManager.iccOpenLogicalChannel` | `MODIFY_PHONE_STATE` |
| 发短信 | `SmsManager.sendTextMessage(subId, ...)` | `SEND_SMS` |
| 收短信 | `SMS_DELIVER_ACTION` 广播 | `RECEIVE_SMS` |
| 数据 | 自建 `tun0` + `iptables` NAT | root |
| 拨号 | `TelecomManager.placeCall` | `CALL_PHONE` |

前五项靠 priv-app + `privapp-permissions` 白名单拿特权权限，数据面靠 root。

**不引入 `libqmi` / `ofono`**：Android 上 `libqmi` 依赖 GLib 跑不起来，且本方案不需要绕开 framework。

## 6. 数据面

标准 `tun0` 隧道，两端各起一个 daemon：

```
平板 App → tun0(10.100.0.2) → UDP 封装 → wlan0 → 手机热点
                                                    ↓
                                              解封装 → tun0(10.100.0.1)
                                                    ↓
                                              MASQUERADE → rmnet_data0
```

**不用 `wlan0` 当 ifname** 的原因：接口身份冲突、状态栏归属错、路由互抢。

细节见 `docs/05-dataplane.md`（待写）。

## 7. 状态机

```
IDLE ──发现──→ FOUND ──配对──→ PAIRED ──握手──→ CONNECTED
                                                  │
                                    ┌─────────────┼─────────────┐
                                    ↓             ↓             ↓
                                 SYNCING      DEGRADED      RECONNECTING
```

任何异常最终都回落到 `IDLE` 并重试，**不得让 HAL 阻塞**（否则 `Phone` 初始化超时、拖慢开机）。

## 8. 第五条能力：投屏

投屏**不经过 HAL**——它和 Telephony 没有交集，只是在同一条传输上跑另几类消息。

| 段 | 手机侧 | 平板侧 |
|---|---|---|
| 采集 | `MediaProjection`（需授权）或 `SurfaceControl`（shell 身份，免授权） | — |
| 编码 | `MediaCodec` 硬编 H.264，Surface 输入零拷贝 | — |
| 传输 | `CSHR VIDEO_FRAME` 分片 | 同左 |
| 解码 | — | `MediaCodec` 解码直出 `SurfaceView` |
| 输入 | `InputManager.injectInputEvent`（需 `INJECT_EVENTS`） | 触摸/按键采集，`CSHR INPUT` 归一化坐标 |

两条采集路径共用同一套协议与解码端，只换采集实现。默认走 shell 路径（免弹窗），`MediaProjection` 作为无 root 用户的降级。

细节、时序、参数与验收项见 `07-display-share.md`；载荷格式见 `02-protocol.md` §6.2 / §6.3。
