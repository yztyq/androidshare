# HIDL 1.5 方法矩阵：171 个方法里哪些要真写

HIDL 是接口继承，`IRadio` 1.5 **必须实现全部 171 个方法**。但「有实现体」≠「有功能」，下面按能力分档，标清每个方法的处理方式。

来源：`radio/1.5/IRadio.hal` 及 1.0～1.5 各版增量（实测方法名，见 `docs/05-opensource-inventory.md`）。

## 三档处理

| 档 | 处理 | 占比 |
|---|---|---|
| **真实现** | 转成自定义帧发走，等手机侧回包，按 `RadioResponseInfo` 回 | 约 35 个 |
| **照抄签名 + 壳** | 方法体只构造 `REQUEST_NOT_SUPPORTED` 返回 | 约 136 个 |
| **特殊** | `setResponseFunctions`、`responseAcknowledgement` 必须有真实逻辑 | 见下 |

## 一、必须先真写的（不分能力，基础设施）

| 方法 | 为什么 |
|---|---|
| `setResponseFunctions` | 框架启动时调用，不实现则所有回调都发不出去，等于整体哑火 |
| `responseAcknowledgement` | 框架的流控信号，不实现会导致响应队列堆积、偶发卡死 |
| `getIccCardStatus` | SIM 状态的唯一入口，返回 `PRESENT` 才会触发后续 IMSI/EF 读取 |
| `enableModem` / `getModemStackStatus`（1.3） | 部分机型框架开机时探测，返回错误会被判定为 modem 异常 |
| `getBasebandVersion` | `设置 → 关于手机` 会读，返回空串会在 UI 上显示空白（不影响功能） |

## 二、L1 短信能力（约 30 个）

### SIM 与鉴权
| 方法 | 版本 | 说明 |
|---|---|---|
| `supplyIccPinForApp` / `supplyIccPin2ForApp` | 1.0 | 卡有 PIN 时的解锁，转给手机侧 |
| `supplyIccPukForApp` / `supplyIccPuk2ForApp` | 1.0 | 同上，PUK 路径 |
| `changeIccPinForApp` / `changeIccPin2ForApp` | 1.0 | 改 PIN |
| `supplyNetworkDepersonalization` | 1.0 | 网络锁，一般直接返回不支持 |
| `getImsiForApp` | 1.0 | 手机侧 `getSubscriberId()` |
| `iccIOForApp` | 1.0 | EF 读写主入口，手机侧走 `iccTransmitApduLogicalChannel` |
| `iccOpenLogicalChannel` / `iccCloseLogicalChannel` / `iccTransmitApduLogicalChannel` | 1.0 | USIM 逻辑通道，短信的 EF_SMSC/EF_ADN 都走这里 |
| `iccTransmitApduBasicChannel` | 1.0 | 老式 APDU 通道，保留壳即可 |

### 短信收发
| 方法 | 版本 | 说明 |
|---|---|---|
| `sendSms` | 1.0 | 主发送路径，PDU 原样透传 |
| `sendSMSExpectMore` | 1.0 | 长短信分片的第一段，必须支持否则长短信发不出 |
| `acknowledgeLastIncomingGsmSms` | 1.0 | 收短信后的 ACK，不回会导致手机侧重发 |
| `acknowledgeIncomingGsmSmsWithPdu` | 1.0 | 同上，PDU 形态 |
| `writeSmsToSim` / `deleteSmsOnSim` | 1.0 | 存到卡（多数现代卡不支持，返回 `REQUEST_NOT_SUPPORTED` 也可） |
| `getSmscAddress` / `setSmscAddress` | 1.0 | 短信中心号，手机侧 `SmsManager` 对应字段 |
| `reportSmsMemoryStatus` | 1.0 | 上报卡容量，返回固定值即可 |

### 注册状态（短信送达的前提）
| 方法 | 版本 |
|---|---|
| `getVoiceRegistrationState` | 1.0 |
| `getVoiceRegistrationState_1_5` | 1.5（必须，覆盖父版本） |
| `getDataRegistrationState` | 1.0 |
| `getDataRegistrationState_1_5` | 1.5 |
| `getOperator` | 1.0 |
| `getSignalStrength` | 1.0 |
| `getSignalStrength_1_4` | 1.4 |
| `setRadioPower` | 1.0 |
| `setRadioPower_1_5` | 1.5 |
| `setIndicationFilter` / `setIndicationFilter_1_2` / `setIndicationFilter_1_5` | 1.0 / 1.2 / 1.5 |
| `setSignalStrengthReportingCriteria` / `_1_5` | 1.2 / 1.5 |
| `getCellInfoList` | 1.0 |
| `getModemActivityInfo` | 1.0 |
| `setSimCardPower` / `setSimCardPower_1_1` | 1.0 / 1.1 |
| `startNetworkScan` / `startNetworkScan_1_2` / `_1_4` / `_1_5`，`stopNetworkScan` | 1.1～1.5 |

## 三、L2 数据能力（约 8 个）

| 方法 | 版本 | 说明 |
|---|---|---|
| `setupDataCall` | 1.0 | 建 PDP，**四个签名都要实现**（1.0/1.2/1.4/1.5 是重载，不是覆盖，框架按版本调） |
| `setupDataCall_1_2` / `_1_4` / `_1_5` | 1.2 / 1.4 / 1.5 | 同上 |
| `deactivateDataCall` | 1.0 | 断连 |
| `deactivateDataCall_1_2` | 1.2 | 同上 |
| `getDataCallList` | 1.0 | 当前连接列表，框架轮询 |
| `setDataProfile` / `_1_4` / `_1_5` | 1.0 / 1.4 / 1.5 | APN 配置 |
| `setInitialAttachApn` / `_1_4` / `_1_5` | 1.0 / 1.4 / 1.5 | 附着 APN |
| `setDataAllowed` | 1.0 | 数据开关 |
| `setLinkCapacityReportingCriteria` / `_1_5` | 1.2 / 1.5 | 带宽上报 |

## 四、L3 通话（默认不实现，但接口要占位）

`dial` `emergencyDial`(1.4) `acceptCall` `rejectCall` `hangup` `hangupWaitingOrBackground` `hangupForegroundResumeBackground` `switchWaitingOrHoldingAndActive` `conference` `separateConnection` `getCurrentCalls` `getLastCallFailCause` `setMute` `getMute` `sendDtmf` `startDtmf` `stopDtmf` `sendBurstDtmf` `sendUssd` `cancelPendingUssd` `setSuppServiceNotifications` `getCallForwardStatus` `setCallForward` `getCallWaiting` `setCallWaiting` `getClip` `getClir` `setClir`

理由见 `06-port-plan.md` 的 P2：`TelecomService` 独占，平板侧无法扮演一通真实电话。

## 五、CDMA 全族（直接壳）

`sendCdmaSms` `acknowledgeLastIncomingCdmaSms` `sendCdmaSmsExpectMore`(1.5) `sendCDMAFeatureCode` `getCDMASubscription` `writeSmsToRuim` `deleteSmsOnRuim` `setCdmaSubscriptionSource` `getCdmaSubscriptionSource` `setCdmaRoamingPreference` `getCdmaRoamingPreference` `getCdmaBroadcastConfig` `setCdmaBroadcastConfig` `setCdmaBroadcastActivation` `exitEmergencyCallbackMode`

国内存量设备基本无 CDMA，全部返回 `REQUEST_NOT_SUPPORTED`。

## 六、其余（壳）

`getAvailableNetworks` `setNetworkSelectionModeAutomatic` `setNetworkSelectionModeManual` / `_1_5` `getNetworkSelectionMode` `setBandMode` `getAvailableBandModes` `setPreferredNetworkType` `getPreferredNetworkType` `getPreferredNetworkTypeBitmap` `setPreferredNetworkTypeBitmap` `setAllowedCarriers` / `_1_4` `getAllowedCarriers` / `_1_4` `setSystemSelectionChannels` / `_1_5` `nvReadItem` `nvWriteItem` `nvWriteCdmaPrl` `nvResetConfig` `getHardwareConfig` `requestIccSimAuthentication` `requestIsimAuthentication` `setUiccSubscription` `enableUiccApplications` `areUiccApplicationsEnabled` `getRadioCapability` `setRadioCapability` `startLceService` `stopLceService` `pullLceData` `sendDeviceState` `getBarringInfo` `getNeighboringCids` `setLocationUpdates` `setTTYMode` `getTTYMode` `setPreferredVoicePrivacy` `getPreferredVoicePrivacy` `sendEnvelope` `sendEnvelopeWithStatus` `sendTerminalResponseToSim` `handleStkCallSetupRequestFromSim` `reportStkServiceIsRunning` `explicitCallTransfer` `getImsRegistrationState` `sendImsSms` `getVoiceRadioTechnology` `setCellInfoListRate` `getDeviceIdentity` `requestShutdown` `setMute` `getMute`

## 壳的实现方式

不要手写 136 个空函数。用宏 + 每个方法只写签名：

```cpp
// RadioImpl_stubs.h
#define AS_STUB(name, args, responseCall, serialExpr)              \
  Return<void> RadioImpl_1_5::name args {                          \
    RadioResponseInfo info{};                                      \
    info.type   = RadioResponseType::SOLICITED;                    \
    info.serial = serialExpr;                                      \
    info.error  = RadioError::REQUEST_NOT_SUPPORTED;               \
    mRadioResponse->responseCall(info);                            \
    return Void();                                                 \
  }
```

注意：**每个方法的 response 回调名不一样**（`getAvailableNetworksResponse`、`setBandModeResponse`…），所以宏只能省掉函数体，签名和回调名还得逐个对。这些映射表可以直接从 `libril/ril_service.cpp` 里 grep 出来，不用手抄。

## manifest 片段

`hal/template-hidl/android.hardware.radio@1.5-service.xml`（放到 `vendor/etc/vintf/manifest.xml` 或独立 fragment）：

```xml
<manifest version="1.0" type="device">
    <hal format="hidl">
        <name>android.hardware.radio</name>
        <transport>hwbinder</transport>
        <version>1.5</version>
        <interface>
            <name>IRadio</name>
            <instance>slot1</instance>
        </interface>
        <fqname>@1.5::IRadio/slot1</fqname>
    </hal>
</manifest>
```

**冲突提醒**：同一 `fqname` 只能有一个实现。平板上若已有 MTK 的 `IRadio/slot1`，必须先让它退出（见 `06-port-plan.md` P0-1），否则我们的服务注册会失败或框架行为不确定。
