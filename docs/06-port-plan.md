# 06 · 移植与改造方案（文件级）

本文回答一个问题：**拿到上游那 9067 行之后，具体改哪些文件、改成什么样。**

## 先定路线

两条，互斥，选一条：

| | 路线 A：结构化消息 | 路线 B：AT 透传 |
|---|---|---|
| 两端之间传什么 | 自定义帧（`02-protocol.md` 的 11 种消息） | 裸 AT 字符串 |
| 平板侧怎么接 | HIDL 门面直接调 `SimService`/`SmsService` 的 handler | HIDL 门面 → `reference-ril` 的 `atchannel` → 传输 |
| 手机侧怎么接 | 解析自定义帧 → 调 `TelephonyManager`/`SmsManager` | 解析 AT → 调同样的 API |
| 改动量 | 中（要写映射层） | 小（复用 `atchannel`，几乎只换 fd） |
| 效率 | 高（无字符串解析） | 低（每条指令一次往返 + 文本解析） |
| 调试难度 | 中 | 低（`adb logcat` 能直接看到 AT 流） |

**建议：A 为主，B 作为调试开关。** 即内部接口按 A 设计，但在平板侧留一个「AT 镜像日志」开关，把每条操作渲染成等价的 AT 命令写进日志——调试体验跟 B 一样，线上走 A 的效率。

---

## 目录落位

上游代码原样留在 `third_party/`，我们自己的东西全部新写：

```
third_party/cuttlefish-modem-simulator/   # 原样，不改
hal/hidl-facade/                          # 平板侧 HIDL 门面（新建）
  RadioImpl_1_5.h/.cpp                    # 171 个方法的壳
  RadioImpl_core.cpp                      # 真正干活的 20 来个方法
  service.cpp                             # HIDL 服务注册入口
  android.hardware.radio@1.5-service.xml  # manifest 片段
core/cpp/                                 # 业务适配层（新建）
  sim_bridge.cpp                          # HIDL 请求 → SimService 调用 → 帧
  sms_bridge.cpp
  net_bridge.cpp
  call_bridge.cpp
transport/                                # 传输（新建）
  frame.cpp                               # 帧编解码（CSHR）
  tcp_link.cpp                            # 数据/信令主通道
  ble_link.cpp                            # 发现与唤醒
  pairing.cpp                             # ECDH 配对
phone/app/                                # 手机侧（新建）
  RadioBridgeService.java                 # 前台服务，持有连接
  SmsProxy.java                           # SmsManager + SMS_RECEIVED
  DataProxy.java                          # TUN 出口
  TelephonyProxy.java                     # 注册状态/信号/运营商
```

---

## 改造任务表

### P0-1 平板侧：让原厂 radio 让位

**问题**：HIDL 的 `IRadio/slot1` 一个 fqname 只能有一个实现。平板上如果 MTK 的 `android.hardware.radio@1.x` 已经在跑，我们注册不上，或者抢到之后框架混乱。

**做法**（按机型二选一）：
- 改 manifest：在 `vendor/etc/vintf/manifest.xml` 里把原厂 radio 的 `<hal>` 段注释/删除，重打包 `vendor`；
- 或改 init：`stop vendor.ril-daemon` / 不加载对应 `.rc`。

**验收**：`adb shell dumpsys android.hardware.radio.IRadio/slot1` 只列出我们的实现。

**风险**：动 vendor 分区属于用户明确同意的高风险操作，必须有 TWRP/fastboot 恢复路径（见 `03-device-matrix.md` 门槛项）。

### P0-2 平板侧：铺 171 个方法壳

**做法**：`RadioImpl_1_5.cpp` 用宏批量生成。

```cpp
#define STUB_171(_name, ...) \
  Return<void> RadioImpl_1_5::_name(__VA_ARGS__) { \
    RadioResponseInfo info{}; info.type = RadioResponseType::SOLICITED; \
    info.serial = /* 由各方法自取 */; info.error = RadioError::REQUEST_NOT_SUPPORTED; \
    mResponse->/* 对应回调 */(info); return Void(); }
```

实际实现体写法不必从零想：直接抄 `third_party/platform_hardware_ril/libril/ril_service.cpp`（已入仓，8478 行）里的同名方法，把中间「转给 C 接口」的那两行换成调 `*_bridge.cpp`。**该文件覆盖 1.0 的全部 129 个方法**，1.1～1.6 的增量要另写。

方法是否照抄、是否真实现，以 `08-ril-methods.md` 的全量表为准（200 个方法，标注首版与 cpp 覆盖）。

### P0-3 平板侧：SIM 卡"插上"

`getIccCardStatus` 是整套能力的开关。返回 `CardState::PRESENT` + `PinState::PUK_REQUIRED`/`READY` 之后，`TelephonyManager` 才会去读 IMSI、开始注册。

**做法**：`sim_bridge.cpp` 里把请求转成 `CSHR_SIM_STATUS_REQ` 帧；手机侧返回真实 SIM 的 ICCID/IMSI/运营商名/卡状态（`TelephonyManager.getSimState()`、`getSubscriberId()`、`getSimOperatorName()`）。EF 读取走 `CSHR_SIM_IO`，手机侧用 `TelephonyManager.iccOpenLogicalChannel` / `iccTransmitApduLogicalChannel`（需要 `MODIFY_PHONE_STATE`，Magisk 特权白名单解决）。

**验收**：平板 `设置 → 关于手机 → SIM 卡状态` 显示手机那张卡的信息；`*#*#4636#*#*` 里 SIM 状态为 READY。

### P0-4 手机侧：宿主服务

前台服务 + `FOREGROUND_SERVICE_PHONE_CALL`，持有 `TelephonyManager`/`SmsManager`。Magisk 模块负责把它装成 priv-app 并授予：
`READ_PHONE_STATE` `SEND_SMS` `RECEIVE_SMS` `READ_SMS` `MODIFY_PHONE_STATE` `READ_PRECISE_PHONE_STATE`

`MODIFY_PHONE_STATE` 是 signature|privileged，必须 priv-app + 白名单，普通 APK 拿不到——这是手机侧非 root 不可的原因。

### P0-5 传输

`tcp_link.cpp` 走局域网/热点；`ble_link.cpp` 只做发现、唤醒、传配对参数，**不承载业务数据**（BLE 吞吐太低，一条长短信就能堵死）。

重连策略：TCP 断开后 5 秒内重试 3 次，失败降级到 BLE 广播重唤醒，30 秒一轮。状态机写进 `02-protocol.md` 的「待定项」并补图。

### P1-1 短信（第一个可交付能力）

链路：平板 `sendSms` → `sms_bridge` → `CSHR_SMS_SEND` → 手机 `SmsManager.sendTextMessage` → 回 `CSHR_SMS_SENT` 带 `resultCode` → 平板 `sendSmsResponse`。

上行：手机 `SMS_RECEIVED` 广播 → 原始 PDU → `CSHR_SMS_DELIVER` → 平板 `IRadioIndication.newSms`。

**注意**：`IRadioIndication` 的 `newSms` 要传原始 PDU（`std::vector<uint8_t>`），不要转成文本——转文本会丢编码信息，长短信（7bit 拼接）和彩信通知都会出错。

**验收**：平板能给任意号码发中文短信；手机收到的短信平板能弹通知；收件箱条目数一致。

### P1-2 数据（网络共享）

平板侧：`VpnService` 建 `tun0`，`addRoute("0.0.0.0", 0)`；用户态转发把 IP 包封进 `CSHR_DATA` 帧发给手机；手机侧 `DataProxy` 起一个 TUN 出口做 NAT。

**不要做的事**：把 `wlan0` 当虚拟接口名。接口身份冲突，且 `NetworkAgent already registered` 会让框架拒绝。

**验收**：平板上 `curl ifconfig.me` 返回手机的公网 IP；手机流量统计里能看到增量。

### P2 通话（默认不做）

技术障碍是硬的：`TelecomService` 独占通话控制，第三方应用无法在平板上「扮演」一通电话；`VOICE_CALL` 音频源在多数机型受 SELinux 限制取不到数据。结论与 `ColorOS通信共享移植可行性总结.md` 一致：**L3 不做**，能力矩阵里明确标注。

---

## 工作量估算

| 任务 | 人日 | 依赖 |
|---|---|---|
| P0-1 让位 | 1～3（按机型） | 设备可用 recovery |
| P0-2 铺壳 | 3 | `methods.md` |
| P0-3 SIM | 5 | P0-2 |
| P0-4 手机宿主 | 3 | — |
| P0-5 传输 | 4 | — |
| P1-1 短信 | 4 | P0-3/4/5 |
| P1-2 数据 | 6 | P1-1 |
| 合计（L1+L2） | **约 4 周** | 与 `04-roadmap.md` 一致 |

## 与上游的对应关系速查

| 我们要写的 | 照抄/参考哪 | 改什么 |
|---|---|---|
| `RadioImpl_1_5.cpp` 171 个方法签名 | `third_party/platform_hardware_ril/radio-hal/IRadio-1.5.hal` | 照抄签名；全量表见 `08-ril-methods.md` |
| 方法体样板 | `third_party/platform_hardware_ril/libril/ril_service.cpp`（已入仓，8478 行，覆盖 1.0 全部 129 个方法） | 把「转 C 接口」换成「调 bridge」 |
| `sim_bridge.cpp` | `sim_service.cpp` 的 handler 签名 | 把 `Client&` 换成帧回调 |
| `sms_bridge.cpp` | `sms_service.cpp` + `pdu_parser.cpp` | PDU 直接透传，不重新编码 |
| `net_bridge.cpp` | `network_service.cpp` | 状态查询类直接复用 |
| `call_bridge.cpp` | `call_service.cpp` | 仅保留状态机，不做音频 |
| `tcp_link.cpp` | `channel_monitor.cpp` 的读取循环 | fd 换成 socket，删 vsock 逻辑 |
| manifest 片段 | 任意厂商 `android.hardware.radio@1.5-service.xml` | 改 fqname 与实例名 |

> 注意：`ril_service.cpp` 只实现到 **1.0** 基类。1.1～1.6 的 71 个增量方法在该文件中**没有实现**，需要直接按 `.hal` 声明写。别指望整份抄。
