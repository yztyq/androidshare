# 08 · IRadio 方法清单

本文件从 HIDL 接口定义直接生成，是平板侧 radio HAL 的**唯一权威方法表**。

来源：`LineageOS/android_hardware_interfaces` commit `a0221f11248a924532444fc7de85d41998b9fe1e`，路径 `radio/<ver>/IRadio.hal`。
原始文件已入仓于 `third_party/platform_hardware_ril/radio-hal/`。

## 1. 版本累计

| 版本 | 本版新增 | 累计方法数 |
|---|---|---|
| 1.0 | 129 | 129 |
| 1.1 | 6 | 135 |
| 1.2 | 6 | 141 |
| 1.3 | 3 | 144 |
| 1.4 | 10 | 154 |
| 1.5 | 17 | 171 |
| 1.6 | 29 | 200 |

> 说明：`setResponseFunctions` 是绑定响应回调的辅助方法，不计入上表。

## 2. 各版本新增方法

### 1.0

- `getIccCardStatus(int32_t serial)`
- `supplyIccPinForApp(int32_t serial, string pin, string aid)`
- `supplyIccPukForApp(int32_t serial, string puk, string pin, string aid)`
- `supplyIccPin2ForApp(int32_t serial, string pin2, string aid)`
- `supplyIccPuk2ForApp(int32_t serial, string puk2, string pin2, string aid)`
- `changeIccPinForApp(int32_t serial, string oldPin, string newPin, string aid)`
- `changeIccPin2ForApp(int32_t serial, string oldPin2, string newPin2, string aid)`
- `supplyNetworkDepersonalization(int32_t serial, string netPin)`
- `getCurrentCalls(int32_t serial)`
- `dial(int32_t serial, Dial dialInfo)`
- `getImsiForApp(int32_t serial, string aid)`
- `hangup(int32_t serial, int32_t gsmIndex)`
- `hangupWaitingOrBackground(int32_t serial)`
- `hangupForegroundResumeBackground(int32_t serial)`
- `switchWaitingOrHoldingAndActive(int32_t serial)`
- `conference(int32_t serial)`
- `rejectCall(int32_t serial)`
- `getLastCallFailCause(int32_t serial)`
- `getSignalStrength(int32_t serial)`
- `getVoiceRegistrationState(int32_t serial)`
- `getDataRegistrationState(int32_t serial)`
- `getOperator(int32_t serial)`
- `setRadioPower(int32_t serial, bool on)`
- `sendDtmf(int32_t serial, string s)`
- `sendSms(int32_t serial, GsmSmsMessage message)`
- `sendSMSExpectMore(int32_t serial, GsmSmsMessage message)`
- `setupDataCall(int32_t serial, RadioTechnology radioTechnology, DataProfileInfo dataProfileInfo, bool modemCognitive, bool roamingAllowed, bool isRoaming)`
- `iccIOForApp(int32_t serial, IccIo iccIo)`
- `sendUssd(int32_t serial, string ussd)`
- `cancelPendingUssd(int32_t serial)`
- `getClir(int32_t serial)`
- `setClir(int32_t serial, int32_t status)`
- `getCallForwardStatus(int32_t serial, CallForwardInfo callInfo)`
- `setCallForward(int32_t serial, CallForwardInfo callInfo)`
- `getCallWaiting(int32_t serial, int32_t serviceClass)`
- `setCallWaiting(int32_t serial, bool enable, int32_t serviceClass)`
- `acknowledgeLastIncomingGsmSms(int32_t serial, bool success, SmsAcknowledgeFailCause cause)`
- `acceptCall(int32_t serial)`
- `deactivateDataCall(int32_t serial, int32_t cid, bool reasonRadioShutDown)`
- `getFacilityLockForApp(int32_t serial, string facility, string password, int32_t serviceClass, string appId)`
- `setFacilityLockForApp(int32_t serial, string facility, bool lockState, string password, int32_t serviceClass, string appId)`
- `setBarringPassword(int32_t serial, string facility, string oldPassword, string newPassword)`
- `getNetworkSelectionMode(int32_t serial)`
- `setNetworkSelectionModeAutomatic(int32_t serial)`
- `setNetworkSelectionModeManual(int32_t serial, string operatorNumeric)`
- `getAvailableNetworks(int32_t serial)`
- `startDtmf(int32_t serial, string s)`
- `stopDtmf(int32_t serial)`
- `getBasebandVersion(int32_t serial)`
- `separateConnection(int32_t serial, int32_t gsmIndex)`
- `setMute(int32_t serial, bool enable)`
- `getMute(int32_t serial)`
- `getClip(int32_t serial)`
- `getDataCallList(int32_t serial)`
- `setSuppServiceNotifications(int32_t serial, bool enable)`
- `writeSmsToSim(int32_t serial, SmsWriteArgs smsWriteArgs)`
- `deleteSmsOnSim(int32_t serial, int32_t index)`
- `setBandMode(int32_t serial, RadioBandMode mode)`
- `getAvailableBandModes(int32_t serial)`
- `sendEnvelope(int32_t serial, string command)`
- `sendTerminalResponseToSim(int32_t serial, string commandResponse)`
- `handleStkCallSetupRequestFromSim(int32_t serial, bool accept)`
- `explicitCallTransfer(int32_t serial)`
- `setPreferredNetworkType(int32_t serial, PreferredNetworkType nwType)`
- `getPreferredNetworkType(int32_t serial)`
- `getNeighboringCids(int32_t serial)`
- `setLocationUpdates(int32_t serial, bool enable)`
- `setCdmaSubscriptionSource(int32_t serial, CdmaSubscriptionSource cdmaSub)`
- `setCdmaRoamingPreference(int32_t serial, CdmaRoamingType type)`
- `getCdmaRoamingPreference(int32_t serial)`
- `setTTYMode(int32_t serial, TtyMode mode)`
- `getTTYMode(int32_t serial)`
- `setPreferredVoicePrivacy(int32_t serial, bool enable)`
- `getPreferredVoicePrivacy(int32_t serial)`
- `sendCDMAFeatureCode(int32_t serial, string featureCode)`
- `sendBurstDtmf(int32_t serial, string dtmf, int32_t on, int32_t off)`
- `sendCdmaSms(int32_t serial, CdmaSmsMessage sms)`
- `acknowledgeLastIncomingCdmaSms(int32_t serial, CdmaSmsAck smsAck)`
- `getGsmBroadcastConfig(int32_t serial)`
- `setGsmBroadcastConfig(int32_t serial, vec<GsmBroadcastSmsConfigInfo> configInfo)`
- `setGsmBroadcastActivation(int32_t serial, bool activate)`
- `getCdmaBroadcastConfig(int32_t serial)`
- `setCdmaBroadcastConfig(int32_t serial, vec<CdmaBroadcastSmsConfigInfo> configInfo)`
- `setCdmaBroadcastActivation(int32_t serial, bool activate)`
- `getCDMASubscription(int32_t serial)`
- `writeSmsToRuim(int32_t serial, CdmaSmsWriteArgs cdmaSms)`
- `deleteSmsOnRuim(int32_t serial, int32_t index)`
- `getDeviceIdentity(int32_t serial)`
- `exitEmergencyCallbackMode(int32_t serial)`
- `getSmscAddress(int32_t serial)`
- `setSmscAddress(int32_t serial, string smsc)`
- `reportSmsMemoryStatus(int32_t serial, bool available)`
- `reportStkServiceIsRunning(int32_t serial)`
- `getCdmaSubscriptionSource(int32_t serial)`
- `requestIsimAuthentication(int32_t serial, string challenge)`
- `acknowledgeIncomingGsmSmsWithPdu(int32_t serial, bool success, string ackPdu)`
- `sendEnvelopeWithStatus(int32_t serial, string contents)`
- `getVoiceRadioTechnology(int32_t serial)`
- `getCellInfoList(int32_t serial)`
- `setCellInfoListRate(int32_t serial, int32_t rate)`
- `setInitialAttachApn(int32_t serial, DataProfileInfo dataProfileInfo, bool modemCognitive, bool isRoaming)`
- `getImsRegistrationState(int32_t serial)`
- `sendImsSms(int32_t serial, ImsSmsMessage message)`
- `iccTransmitApduBasicChannel(int32_t serial, SimApdu message)`
- `iccOpenLogicalChannel(int32_t serial, string aid, int32_t p2)`
- `iccCloseLogicalChannel(int32_t serial, int32_t channelId)`
- `iccTransmitApduLogicalChannel(int32_t serial, SimApdu message)`
- `nvReadItem(int32_t serial, NvItem itemId)`
- `nvWriteItem(int32_t serial, NvWriteItem item)`
- `nvWriteCdmaPrl(int32_t serial, vec<uint8_t> prl)`
- `nvResetConfig(int32_t serial, ResetNvType resetType)`
- `setUiccSubscription(int32_t serial, SelectUiccSub uiccSub)`
- `setDataAllowed(int32_t serial, bool allow)`
- `getHardwareConfig(int32_t serial)`
- `requestIccSimAuthentication(int32_t serial, int32_t authContext, string authData, string aid)`
- `setDataProfile(int32_t serial, vec<DataProfileInfo> profiles, bool isRoaming)`
- `requestShutdown(int32_t serial)`
- `getRadioCapability(int32_t serial)`
- `setRadioCapability(int32_t serial, RadioCapability rc)`
- `startLceService(int32_t serial, int32_t reportInterval, bool pullMode)`
- `stopLceService(int32_t serial)`
- `pullLceData(int32_t serial)`
- `getModemActivityInfo(int32_t serial)`
- `setAllowedCarriers(int32_t serial, bool allAllowed, CarrierRestrictions carriers)`
- `getAllowedCarriers(int32_t serial)`
- `sendDeviceState(int32_t serial, DeviceStateType deviceStateType, bool state)`
- `setIndicationFilter(int32_t serial, bitfield<IndicationFilter> indicationFilter)`
- `setSimCardPower(int32_t serial, bool powerUp)`
- `responseAcknowledgement(void)`

### 1.1

- `setCarrierInfoForImsiEncryption(int32_t serial, ImsiEncryptionInfo imsiEncryptionInfo)`
- `setSimCardPower_1_1(int32_t serial, CardPowerState powerUp)`
- `startNetworkScan(int32_t serial, NetworkScanRequest request)`
- `stopNetworkScan(int32_t serial)`
- `startKeepalive(int32_t serial, KeepaliveRequest keepalive)`
- `stopKeepalive(int32_t serial, int32_t sessionHandle)`

### 1.2

- `startNetworkScan_1_2(int32_t serial, NetworkScanRequest request)`
- `setIndicationFilter_1_2(int32_t serial, bitfield<IndicationFilter> indicationFilter)`
- `setSignalStrengthReportingCriteria(int32_t serial, int32_t hysteresisMs, int32_t hysteresisDb, vec<int32_t> thresholdsDbm, AccessNetwork accessNetwork)`
- `setLinkCapacityReportingCriteria(int32_t serial, int32_t hysteresisMs, int32_t hysteresisDlKbps, int32_t hysteresisUlKbps, vec<int32_t> thresholdsDownlinkKbps, vec<int32_t> thresholdsUplinkKbps, AccessNetwork accessNetwork)`
- `setupDataCall_1_2(int32_t serial, AccessNetwork accessNetwork, DataProfileInfo dataProfileInfo, bool modemCognitive, bool roamingAllowed, bool isRoaming, DataRequestReason reason, vec<string> addresses, vec<string> dnses)`
- `deactivateDataCall_1_2(int32_t serial, int32_t cid, DataRequestReason reason)`

### 1.3

- `setSystemSelectionChannels(int32_t serial, bool specifyChannels, vec<RadioAccessSpecifier> specifiers)`
- `enableModem(int32_t serial, bool on)`
- `getModemStackStatus(int32_t serial)`

### 1.4

- `setupDataCall_1_4(int32_t serial, AccessNetwork accessNetwork, DataProfileInfo dataProfileInfo, bool roamingAllowed, DataRequestReason reason, vec<string> addresses, vec<string> dnses)`
- `setInitialAttachApn_1_4(int32_t serial, DataProfileInfo dataProfileInfo)`
- `setDataProfile_1_4(int32_t serial, vec<DataProfileInfo> profiles)`
- `emergencyDial(int32_t serial, Dial dialInfo, bitfield<EmergencyServiceCategory> categories, vec<string> urns, EmergencyCallRouting routing, bool hasKnownUserIntentEmergency, bool isTesting)`
- `startNetworkScan_1_4(int32_t serial, NetworkScanRequest request)`
- `getPreferredNetworkTypeBitmap(int32_t serial)`
- `setPreferredNetworkTypeBitmap(int32_t serial, bitfield<RadioAccessFamily> networkTypeBitmap)`
- `setAllowedCarriers_1_4(int32_t serial, CarrierRestrictionsWithPriority carriers, SimLockMultiSimPolicy multiSimPolicy)`
- `getAllowedCarriers_1_4(int32_t serial)`
- `getSignalStrength_1_4(int32_t serial)`

### 1.5

- `setSignalStrengthReportingCriteria_1_5(int32_t serial, SignalThresholdInfo signalThresholdInfo, AccessNetwork accessNetwork)`
- `setLinkCapacityReportingCriteria_1_5(int32_t serial, int32_t hysteresisMs, int32_t hysteresisDlKbps, int32_t hysteresisUlKbps, vec<int32_t> thresholdsDownlinkKbps, vec<int32_t> thresholdsUplinkKbps, AccessNetwork accessNetwork)`
- `enableUiccApplications(int32_t serial, bool enable)`
- `areUiccApplicationsEnabled(int32_t serial)`
- `setSystemSelectionChannels_1_5(int32_t serial, bool specifyChannels, vec<RadioAccessSpecifier> specifiers)`
- `startNetworkScan_1_5(int32_t serial, NetworkScanRequest request)`
- `setupDataCall_1_5(int32_t serial, AccessNetwork accessNetwork, DataProfileInfo dataProfileInfo, bool roamingAllowed, DataRequestReason reason, vec<LinkAddress> addresses, vec<string> dnses)`
- `setInitialAttachApn_1_5(int32_t serial, DataProfileInfo dataProfileInfo)`
- `setDataProfile_1_5(int32_t serial, vec<DataProfileInfo> profiles)`
- `setRadioPower_1_5(int32_t serial, bool powerOn, bool forEmergencyCall, bool preferredForEmergencyCall)`
- `setIndicationFilter_1_5(int32_t serial, bitfield<IndicationFilter> indicationFilter)`
- `getBarringInfo(int32_t serial)`
- `getVoiceRegistrationState_1_5(int32_t serial)`
- `getDataRegistrationState_1_5(int32_t serial)`
- `setNetworkSelectionModeManual_1_5(int32_t serial, string operatorNumeric, RadioAccessNetworks ran)`
- `sendCdmaSmsExpectMore(int32_t serial, CdmaSmsMessage sms)`
- `supplySimDepersonalization(int32_t serial, PersoSubstate persoType, string controlKey)`

### 1.6

- `setRadioPower_1_6(int32_t serial, bool powerOn, bool forEmergencyCall, bool preferredForEmergencyCall)`
- `getDataCallList_1_6(int32_t serial)`
- `setupDataCall_1_6(int32_t serial, AccessNetwork accessNetwork, DataProfileInfo dataProfileInfo, bool roamingAllowed, DataRequestReason reason, vec<LinkAddress> addresses, vec<string> dnses, int32_t pduSessionId, OptionalSliceInfo sliceInfo, OptionalTrafficDescriptor trafficDescriptor, bool matchAllRuleAllowed)`
- `sendSms_1_6(int32_t serial, GsmSmsMessage message)`
- `sendSmsExpectMore_1_6(int32_t serial, GsmSmsMessage message)`
- `sendCdmaSms_1_6(int32_t serial, CdmaSmsMessage sms)`
- `sendCdmaSmsExpectMore_1_6(int32_t serial, CdmaSmsMessage sms)`
- `setSimCardPower_1_6(int32_t serial, CardPowerState powerUp)`
- `setNrDualConnectivityState(int32_t serial, NrDualConnectivityState nrDualConnectivityState)`
- `isNrDualConnectivityEnabled(int32_t serial)`
- `allocatePduSessionId(int32_t serial)`
- `releasePduSessionId(int32_t serial, int32_t id)`
- `startHandover(int32_t serial, int32_t callId)`
- `cancelHandover(int32_t serial, int32_t callId)`
- `setAllowedNetworkTypesBitmap(uint32_t serial, bitfield<RadioAccessFamily> networkTypeBitmap)`
- `getAllowedNetworkTypesBitmap(int32_t serial)`
- `setDataThrottling(int32_t serial, DataThrottlingAction dataThrottlingAction, int64_t completionDurationMillis)`
- `emergencyDial_1_6(int32_t serial, Dial dialInfo, bitfield<EmergencyServiceCategory> categories, vec<string> urns, EmergencyCallRouting routing, bool hasKnownUserIntentEmergency, bool isTesting)`
- `getSystemSelectionChannels(int32_t serial)`
- `getCellInfoList_1_6(int32_t serial)`
- `getVoiceRegistrationState_1_6(int32_t serial)`
- `getSignalStrength_1_6(int32_t serial)`
- `getDataRegistrationState_1_6(int32_t serial)`
- `getCurrentCalls_1_6(int32_t serial)`
- `getSlicingConfig(int32_t serial)`
- `setCarrierInfoForImsiEncryption_1_6(int32_t serial, @1.6::ImsiEncryptionInfo imsiEncryptionInfo)`
- `getSimPhonebookRecords(int32_t serial)`
- `getSimPhonebookCapacity(int32_t serial)`
- `updateSimPhonebookRecords(int32_t serial, PhonebookRecordInfo recordInfo)`

## 3. 全量方法表

按首次出现顺序排列。`cpp` 列标注 AOSP `ril_service.cpp`（1.0 参考实现，8478 行）是否已有实现。

| # | 方法 | 首版 | 参数 | 返回 | cpp |
|---|---|---|---|---|---|
| 1 | `getIccCardStatus` | 1.0 | 1 | `void` | ✔ |
| 2 | `supplyIccPinForApp` | 1.0 | 3 | `void` | ✔ |
| 3 | `supplyIccPukForApp` | 1.0 | 4 | `void` | ✔ |
| 4 | `supplyIccPin2ForApp` | 1.0 | 3 | `void` | ✔ |
| 5 | `supplyIccPuk2ForApp` | 1.0 | 4 | `void` | ✔ |
| 6 | `changeIccPinForApp` | 1.0 | 4 | `void` | ✔ |
| 7 | `changeIccPin2ForApp` | 1.0 | 4 | `void` | ✔ |
| 8 | `supplyNetworkDepersonalization` | 1.0 | 2 | `void` | ✔ |
| 9 | `getCurrentCalls` | 1.0 | 1 | `void` | ✔ |
| 10 | `dial` | 1.0 | 2 | `void` | ✔ |
| 11 | `getImsiForApp` | 1.0 | 2 | `void` | ✔ |
| 12 | `hangup` | 1.0 | 2 | `void` | ✔ |
| 13 | `hangupWaitingOrBackground` | 1.0 | 1 | `void` | ✔ |
| 14 | `hangupForegroundResumeBackground` | 1.0 | 1 | `void` | ✔ |
| 15 | `switchWaitingOrHoldingAndActive` | 1.0 | 1 | `void` | ✔ |
| 16 | `conference` | 1.0 | 1 | `void` | ✔ |
| 17 | `rejectCall` | 1.0 | 1 | `void` | ✔ |
| 18 | `getLastCallFailCause` | 1.0 | 1 | `void` | ✔ |
| 19 | `getSignalStrength` | 1.0 | 1 | `void` | ✔ |
| 20 | `getVoiceRegistrationState` | 1.0 | 1 | `void` | ✔ |
| 21 | `getDataRegistrationState` | 1.0 | 1 | `void` | ✔ |
| 22 | `getOperator` | 1.0 | 1 | `void` | ✔ |
| 23 | `setRadioPower` | 1.0 | 2 | `void` | ✔ |
| 24 | `sendDtmf` | 1.0 | 2 | `void` | ✔ |
| 25 | `sendSms` | 1.0 | 2 | `void` | ✔ |
| 26 | `sendSMSExpectMore` | 1.0 | 2 | `void` | ✔ |
| 27 | `setupDataCall` | 1.0 | 6 | `void` | ✔ |
| 28 | `iccIOForApp` | 1.0 | 2 | `void` | ✔ |
| 29 | `sendUssd` | 1.0 | 2 | `void` | ✔ |
| 30 | `cancelPendingUssd` | 1.0 | 1 | `void` | ✔ |
| 31 | `getClir` | 1.0 | 1 | `void` | ✔ |
| 32 | `setClir` | 1.0 | 2 | `void` | ✔ |
| 33 | `getCallForwardStatus` | 1.0 | 2 | `void` | ✔ |
| 34 | `setCallForward` | 1.0 | 2 | `void` | ✔ |
| 35 | `getCallWaiting` | 1.0 | 2 | `void` | ✔ |
| 36 | `setCallWaiting` | 1.0 | 3 | `void` | ✔ |
| 37 | `acknowledgeLastIncomingGsmSms` | 1.0 | 3 | `void` | ✔ |
| 38 | `acceptCall` | 1.0 | 1 | `void` | ✔ |
| 39 | `deactivateDataCall` | 1.0 | 3 | `void` | ✔ |
| 40 | `getFacilityLockForApp` | 1.0 | 5 | `void` | ✔ |
| 41 | `setFacilityLockForApp` | 1.0 | 6 | `void` | ✔ |
| 42 | `setBarringPassword` | 1.0 | 4 | `void` | ✔ |
| 43 | `getNetworkSelectionMode` | 1.0 | 1 | `void` | ✔ |
| 44 | `setNetworkSelectionModeAutomatic` | 1.0 | 1 | `void` | ✔ |
| 45 | `setNetworkSelectionModeManual` | 1.0 | 2 | `void` | ✔ |
| 46 | `getAvailableNetworks` | 1.0 | 1 | `void` | ✔ |
| 47 | `startDtmf` | 1.0 | 2 | `void` | ✔ |
| 48 | `stopDtmf` | 1.0 | 1 | `void` | ✔ |
| 49 | `getBasebandVersion` | 1.0 | 1 | `void` | ✔ |
| 50 | `separateConnection` | 1.0 | 2 | `void` | ✔ |
| 51 | `setMute` | 1.0 | 2 | `void` | ✔ |
| 52 | `getMute` | 1.0 | 1 | `void` | ✔ |
| 53 | `getClip` | 1.0 | 1 | `void` | ✔ |
| 54 | `getDataCallList` | 1.0 | 1 | `void` | ✔ |
| 55 | `setSuppServiceNotifications` | 1.0 | 2 | `void` | ✔ |
| 56 | `writeSmsToSim` | 1.0 | 2 | `void` | ✔ |
| 57 | `deleteSmsOnSim` | 1.0 | 2 | `void` | ✔ |
| 58 | `setBandMode` | 1.0 | 2 | `void` | ✔ |
| 59 | `getAvailableBandModes` | 1.0 | 1 | `void` | ✔ |
| 60 | `sendEnvelope` | 1.0 | 2 | `void` | ✔ |
| 61 | `sendTerminalResponseToSim` | 1.0 | 2 | `void` | ✔ |
| 62 | `handleStkCallSetupRequestFromSim` | 1.0 | 2 | `void` | ✔ |
| 63 | `explicitCallTransfer` | 1.0 | 1 | `void` | ✔ |
| 64 | `setPreferredNetworkType` | 1.0 | 2 | `void` | ✔ |
| 65 | `getPreferredNetworkType` | 1.0 | 1 | `void` | ✔ |
| 66 | `getNeighboringCids` | 1.0 | 1 | `void` | ✔ |
| 67 | `setLocationUpdates` | 1.0 | 2 | `void` | ✔ |
| 68 | `setCdmaSubscriptionSource` | 1.0 | 2 | `void` | ✔ |
| 69 | `setCdmaRoamingPreference` | 1.0 | 2 | `void` | ✔ |
| 70 | `getCdmaRoamingPreference` | 1.0 | 1 | `void` | ✔ |
| 71 | `setTTYMode` | 1.0 | 2 | `void` | ✔ |
| 72 | `getTTYMode` | 1.0 | 1 | `void` | ✔ |
| 73 | `setPreferredVoicePrivacy` | 1.0 | 2 | `void` | ✔ |
| 74 | `getPreferredVoicePrivacy` | 1.0 | 1 | `void` | ✔ |
| 75 | `sendCDMAFeatureCode` | 1.0 | 2 | `void` | ✔ |
| 76 | `sendBurstDtmf` | 1.0 | 4 | `void` | ✔ |
| 77 | `sendCdmaSms` | 1.0 | 2 | `void` | ✔ |
| 78 | `acknowledgeLastIncomingCdmaSms` | 1.0 | 2 | `void` | ✔ |
| 79 | `getGsmBroadcastConfig` | 1.0 | 1 | `void` | ✔ |
| 80 | `setGsmBroadcastConfig` | 1.0 | 2 | `void` | ✔ |
| 81 | `setGsmBroadcastActivation` | 1.0 | 2 | `void` | ✔ |
| 82 | `getCdmaBroadcastConfig` | 1.0 | 1 | `void` | ✔ |
| 83 | `setCdmaBroadcastConfig` | 1.0 | 2 | `void` | ✔ |
| 84 | `setCdmaBroadcastActivation` | 1.0 | 2 | `void` | ✔ |
| 85 | `getCDMASubscription` | 1.0 | 1 | `void` | ✔ |
| 86 | `writeSmsToRuim` | 1.0 | 2 | `void` | ✔ |
| 87 | `deleteSmsOnRuim` | 1.0 | 2 | `void` | ✔ |
| 88 | `getDeviceIdentity` | 1.0 | 1 | `void` | ✔ |
| 89 | `exitEmergencyCallbackMode` | 1.0 | 1 | `void` | ✔ |
| 90 | `getSmscAddress` | 1.0 | 1 | `void` | ✔ |
| 91 | `setSmscAddress` | 1.0 | 2 | `void` | ✔ |
| 92 | `reportSmsMemoryStatus` | 1.0 | 2 | `void` | ✔ |
| 93 | `reportStkServiceIsRunning` | 1.0 | 1 | `void` | ✔ |
| 94 | `getCdmaSubscriptionSource` | 1.0 | 1 | `void` | ✔ |
| 95 | `requestIsimAuthentication` | 1.0 | 2 | `void` | ✔ |
| 96 | `acknowledgeIncomingGsmSmsWithPdu` | 1.0 | 3 | `void` | ✔ |
| 97 | `sendEnvelopeWithStatus` | 1.0 | 2 | `void` | ✔ |
| 98 | `getVoiceRadioTechnology` | 1.0 | 1 | `void` | ✔ |
| 99 | `getCellInfoList` | 1.0 | 1 | `void` | ✔ |
| 100 | `setCellInfoListRate` | 1.0 | 2 | `void` | ✔ |
| 101 | `setInitialAttachApn` | 1.0 | 4 | `void` | ✔ |
| 102 | `getImsRegistrationState` | 1.0 | 1 | `void` | ✔ |
| 103 | `sendImsSms` | 1.0 | 2 | `void` | ✔ |
| 104 | `iccTransmitApduBasicChannel` | 1.0 | 2 | `void` | ✔ |
| 105 | `iccOpenLogicalChannel` | 1.0 | 3 | `void` | ✔ |
| 106 | `iccCloseLogicalChannel` | 1.0 | 2 | `void` | ✔ |
| 107 | `iccTransmitApduLogicalChannel` | 1.0 | 2 | `void` | ✔ |
| 108 | `nvReadItem` | 1.0 | 2 | `void` | ✔ |
| 109 | `nvWriteItem` | 1.0 | 2 | `void` | ✔ |
| 110 | `nvWriteCdmaPrl` | 1.0 | 2 | `void` | ✔ |
| 111 | `nvResetConfig` | 1.0 | 2 | `void` | ✔ |
| 112 | `setUiccSubscription` | 1.0 | 2 | `void` | ✔ |
| 113 | `setDataAllowed` | 1.0 | 2 | `void` | ✔ |
| 114 | `getHardwareConfig` | 1.0 | 1 | `void` | ✔ |
| 115 | `requestIccSimAuthentication` | 1.0 | 4 | `void` | ✔ |
| 116 | `setDataProfile` | 1.0 | 3 | `void` | ✔ |
| 117 | `requestShutdown` | 1.0 | 1 | `void` | ✔ |
| 118 | `getRadioCapability` | 1.0 | 1 | `void` | ✔ |
| 119 | `setRadioCapability` | 1.0 | 2 | `void` | ✔ |
| 120 | `startLceService` | 1.0 | 3 | `void` | ✔ |
| 121 | `stopLceService` | 1.0 | 1 | `void` | ✔ |
| 122 | `pullLceData` | 1.0 | 1 | `void` | ✔ |
| 123 | `getModemActivityInfo` | 1.0 | 1 | `void` | ✔ |
| 124 | `setAllowedCarriers` | 1.0 | 3 | `void` | ✔ |
| 125 | `getAllowedCarriers` | 1.0 | 1 | `void` | ✔ |
| 126 | `sendDeviceState` | 1.0 | 3 | `void` | ✔ |
| 127 | `setIndicationFilter` | 1.0 | 2 | `void` | ✔ |
| 128 | `setSimCardPower` | 1.0 | 2 | `void` | ✔ |
| 129 | `responseAcknowledgement` | 1.0 | 0 | `void` | ✔ |
| 130 | `setCarrierInfoForImsiEncryption` | 1.1 | 2 | `void` | ✔ |
| 131 | `setSimCardPower_1_1` | 1.1 | 2 | `void` | ✔ |
| 132 | `startNetworkScan` | 1.1 | 2 | `void` | ✔ |
| 133 | `stopNetworkScan` | 1.1 | 1 | `void` | ✔ |
| 134 | `startKeepalive` | 1.1 | 2 | `void` | ✔ |
| 135 | `stopKeepalive` | 1.1 | 2 | `void` | ✔ |
| 136 | `startNetworkScan_1_2` | 1.2 | 2 | `void` |  |
| 137 | `setIndicationFilter_1_2` | 1.2 | 2 | `void` |  |
| 138 | `setSignalStrengthReportingCriteria` | 1.2 | 5 | `void` |  |
| 139 | `setLinkCapacityReportingCriteria` | 1.2 | 7 | `void` |  |
| 140 | `setupDataCall_1_2` | 1.2 | 9 | `void` |  |
| 141 | `deactivateDataCall_1_2` | 1.2 | 3 | `void` |  |
| 142 | `setSystemSelectionChannels` | 1.3 | 3 | `void` |  |
| 143 | `enableModem` | 1.3 | 2 | `void` |  |
| 144 | `getModemStackStatus` | 1.3 | 1 | `void` |  |
| 145 | `setupDataCall_1_4` | 1.4 | 7 | `void` |  |
| 146 | `setInitialAttachApn_1_4` | 1.4 | 2 | `void` |  |
| 147 | `setDataProfile_1_4` | 1.4 | 2 | `void` |  |
| 148 | `emergencyDial` | 1.4 | 7 | `void` |  |
| 149 | `startNetworkScan_1_4` | 1.4 | 2 | `void` |  |
| 150 | `getPreferredNetworkTypeBitmap` | 1.4 | 1 | `void` |  |
| 151 | `setPreferredNetworkTypeBitmap` | 1.4 | 2 | `void` |  |
| 152 | `setAllowedCarriers_1_4` | 1.4 | 3 | `void` |  |
| 153 | `getAllowedCarriers_1_4` | 1.4 | 1 | `void` |  |
| 154 | `getSignalStrength_1_4` | 1.4 | 1 | `void` |  |
| 155 | `setSignalStrengthReportingCriteria_1_5` | 1.5 | 3 | `void` |  |
| 156 | `setLinkCapacityReportingCriteria_1_5` | 1.5 | 7 | `void` |  |
| 157 | `enableUiccApplications` | 1.5 | 2 | `void` |  |
| 158 | `areUiccApplicationsEnabled` | 1.5 | 1 | `void` |  |
| 159 | `setSystemSelectionChannels_1_5` | 1.5 | 3 | `void` |  |
| 160 | `startNetworkScan_1_5` | 1.5 | 2 | `void` |  |
| 161 | `setupDataCall_1_5` | 1.5 | 7 | `void` |  |
| 162 | `setInitialAttachApn_1_5` | 1.5 | 2 | `void` |  |
| 163 | `setDataProfile_1_5` | 1.5 | 2 | `void` |  |
| 164 | `setRadioPower_1_5` | 1.5 | 4 | `void` |  |
| 165 | `setIndicationFilter_1_5` | 1.5 | 2 | `void` |  |
| 166 | `getBarringInfo` | 1.5 | 1 | `void` |  |
| 167 | `getVoiceRegistrationState_1_5` | 1.5 | 1 | `void` |  |
| 168 | `getDataRegistrationState_1_5` | 1.5 | 1 | `void` |  |
| 169 | `setNetworkSelectionModeManual_1_5` | 1.5 | 3 | `void` |  |
| 170 | `sendCdmaSmsExpectMore` | 1.5 | 2 | `void` |  |
| 171 | `supplySimDepersonalization` | 1.5 | 3 | `void` |  |
| 172 | `setRadioPower_1_6` | 1.6 | 4 | `void` |  |
| 173 | `getDataCallList_1_6` | 1.6 | 1 | `void` |  |
| 174 | `setupDataCall_1_6` | 1.6 | 11 | `void` |  |
| 175 | `sendSms_1_6` | 1.6 | 2 | `void` |  |
| 176 | `sendSmsExpectMore_1_6` | 1.6 | 2 | `void` |  |
| 177 | `sendCdmaSms_1_6` | 1.6 | 2 | `void` |  |
| 178 | `sendCdmaSmsExpectMore_1_6` | 1.6 | 2 | `void` |  |
| 179 | `setSimCardPower_1_6` | 1.6 | 2 | `void` |  |
| 180 | `setNrDualConnectivityState` | 1.6 | 2 | `void` |  |
| 181 | `isNrDualConnectivityEnabled` | 1.6 | 1 | `void` |  |
| 182 | `allocatePduSessionId` | 1.6 | 1 | `void` |  |
| 183 | `releasePduSessionId` | 1.6 | 2 | `void` |  |
| 184 | `startHandover` | 1.6 | 2 | `void` |  |
| 185 | `cancelHandover` | 1.6 | 2 | `void` |  |
| 186 | `setAllowedNetworkTypesBitmap` | 1.6 | 2 | `void` |  |
| 187 | `getAllowedNetworkTypesBitmap` | 1.6 | 1 | `void` |  |
| 188 | `setDataThrottling` | 1.6 | 3 | `void` |  |
| 189 | `emergencyDial_1_6` | 1.6 | 7 | `void` |  |
| 190 | `getSystemSelectionChannels` | 1.6 | 1 | `void` |  |
| 191 | `getCellInfoList_1_6` | 1.6 | 1 | `void` |  |
| 192 | `getVoiceRegistrationState_1_6` | 1.6 | 1 | `void` |  |
| 193 | `getSignalStrength_1_6` | 1.6 | 1 | `void` |  |
| 194 | `getDataRegistrationState_1_6` | 1.6 | 1 | `void` |  |
| 195 | `getCurrentCalls_1_6` | 1.6 | 1 | `void` |  |
| 196 | `getSlicingConfig` | 1.6 | 1 | `void` |  |
| 197 | `setCarrierInfoForImsiEncryption_1_6` | 1.6 | 2 | `void` |  |
| 198 | `getSimPhonebookRecords` | 1.6 | 1 | `void` |  |
| 199 | `getSimPhonebookCapacity` | 1.6 | 1 | `void` |  |
| 200 | `updateSimPhonebookRecords` | 1.6 | 2 | `void` |  |

## 4. 参考实现覆盖情况

- 1.0 方法 129 个，il_service.cpp 中已实现 **129** 个
- 1.1～1.6 增量方法 71 个，该文件**未覆盖**（只有 1.0 基类）
- 因此 1.5 的 171 个方法中，可直接抄骨架的有 129 个，其余需按 .hal 声明自写

## 5. 平板侧实现策略

| 类别 | 数量（1.5） | 做法 |
|---|---|---|
| 必须真写 | 约 35 | 与 SIM / 短信 / 数据 / 通话直接相关：`getIccCardStatus`、`supplyIccPinForApp`、`iccIOForApp`、`sendSms`、`setupDataCall`、`dial` 等 |
| 返回空壳即可 | 约 136 | 未用到的能力，`Return<void>` 立即回 `RadioResponseInfo{OK}`，不做事 |
| 必须吞掉 | 少量 | `setResponseFunctions`、`linkCapacityReportingCriteria` 等，接住但不转发 |

完整逐字签名（含全限定类型）见同目录 `methods-full.txt`，抄写时以那份为准。
