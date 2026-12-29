# 08 通信共享（SIM / 信号 / 通话 / 短信）

## 1. 定位与取舍

通信共享在**应用层**实现，不碰 HIDL，不依赖 root：

- **手机侧**（provider）：用公开 API 采集 SIM 状态、信号强度、当前通话、最近短信，并接受拨号 / 挂断 / 接听 / 发短信指令。
- **平板侧**（consumer）：把收到的状态渲染在状态栏，把用户操作转成指令发回手机。
- **传输**：复用投屏那条 CSHR 连接（默认 7301），用 `RIL_REQ` / `RIL_RESP` / `RIL_IND` 三类帧承载。

**为什么不做 HIDL 虚拟 SIM。** TB375FC 是 WiFi-only 平板，没有 modem、没有 `md1img`，`vircommslot` 那套要手机厂商的 HIDL 1.5 实现配合，还要 root 固化系统分区。应用层方案只依赖 AOSP 公开接口，装个 APK 就能跑，也不改动任何分区。

**代价要说清楚**：接打电话必须在本应用界面内完成，接管不了系统电话。要做到"平板拨号直接走手机原生拨号器"，只能上 HIDL，那就要 root + 改分区，超出本项目边界。

## 2. 协议载荷

全部走**小端二进制**，不用 JSON —— `org.json` 只有 Android 上有，纯 JVM 单测跑不起来，而这层最该在编译期测住。

字符串 = UTF-8 + 2 字节小端长度，单串上限 65535。所有 encode 出口统一按 `position` 截断（`ByteBuffer.done()`），容量给多了也不会把尾部零字节发出去。

| op | 方向 | 载荷布局 |
|---|---|---|
| SIM `0x01` | 手机→平板 | `[op][slot][simState][signalLevel][str carrier][str number]` |
| CALL `0x02` | 手机→平板 | `[op][state][slot][保留1B][int32 秒][str number][str name]` |
| SMS `0x03` | 手机→平板 | `[op][uint32 id][int64 ts][slot][str addr][str body]` |
| SIGNAL `0x04` | 手机→平板 | `[op][slot][level][int8 dBm]` |
| DIAL `0x11` | 平板→手机 | `[op][uint16 reqId][slot][保留][str number]` |
| HANGUP `0x12` | 平板→手机 | `[op][uint16 reqId]` |
| ANSWER `0x13` | 平板→手机 | `[op][uint16 reqId]` |
| SMS_SEND `0x14` | 平板→手机 | `[op][uint16 reqId][slot][保留][str number][str body]` |
| SYNC `0x15` | 平板→手机 | `[op][uint16 reqId]` |
| RESULT `0x20` | 手机→平板 | `[op][uint16 reqId][reqOp][ok 1B][str err]` |

通话状态：`CALL_IDLE=0` / `CALL_RINGING=1` / `CALL_OFFHOOK=2`。时长按秒传。

连接建立后平板立刻发一次 `SYNC`，要 SIM / 信号 / 当前通话 / 最近短信的全量快照 —— 否则要等下一次状态变化才有内容。

## 3. 手机侧采集

`phone/app/.../capture/PhoneTelephony.kt`，全部公开 API：

- **API 29–30**：`PhoneStateListener()` 无参构造（带 Executor 的构造要 31+，compileSdk 35 下用不了）。
- **API 31+**：`TelephonyCallback`。31+ 拿不到来电号码，从 `CallLog` 捞最近 60 秒的一条补上。
- **权限**：8 个运行时权限（`READ_PHONE_STATE` / `READ_SMS` / `RECEIVE_SMS` / `SEND_SMS` / `READ_CALL_LOG` / `CALL_PHONE` / `ANSWER_PHONE_CALLS` / `READ_PHONE_NUMBERS`）。只问一次（`permAsked` 静态标志），被拒只降级不拦死。调试时可以用 `pm grant` 预授权。

## 4. 平板侧展示

`app/display-recv/.../ReceiverActivity.kt`：

- `RIL_IND` 只落 `@Volatile` 变量，**不碰 View** —— 它跑在连接的读线程上，碰 View 就是 `CalledFromWrongThreadException`。
- 1 秒一次的 `statusTick` 把变量拼进状态栏。
- `handleIndication` 用 `runCatching` 吞掉解析失败：一条坏包不能带走受理循环。

## 5. 能力位语义

`HELLO` 里的 `caps` 表示"**我这端能用这些能力**"，不是"我这端能提供 SIM"。

这一条踩过坑：平板侧 `CshrServer` 的 caps 默认值是 0，结果手机明明连着，四宫格却一直显示"对方未声明语音能力"。两端都得声明 `CAP_SMS | CAP_VOICE`。

四宫格的可用性判定按**本机角色**分流：

- **发送端**（provider）：看本机有没有 `FEATURE_TELEPHONY` —— 是我拿自己的 SIM 出去。
- **接收端**（consumer）：看对端 HELLO 的能力位 —— 是我借对方的 SIM。

一律只看对端，会让插着卡的手机反过来显示"对方未声明语音能力"。

## 6. 真机验收（2026-12-28）

ZTE A2022 / Android 13（发送）→ TB375FC / Android 17（接收），同一 WiFi，明文 7301。

- 连接建立、`SYNC` 应答、状态栏刷新全部正常。
- 平板状态栏显示：`SIM 无卡（无运营商） 信号0/4`，另加 `已连接 192.168.3.131:47936` / `端口 7301` / `解码 进 25 / 丢 0 / 出 1`。
- 手机侧四宫格：通话共享 已连接、短信共享 已连接、投屏 正在发送。

**这台 ZTE A2022 没插 SIM 卡**：`gsm.sim.state=[ABSENT,ABSENT]`、`defaultSubId=-1`、`mServiceState=OUT_OF_SERVICE`、`content query content://sms/inbox` 返回 `No result found`。所以 `SIM state=1`（无卡）是真实状态，代码没错。

## 7. 未验项

- 真实 SIM 下的通话 / 短信 / 信号（要插卡）。
- 双卡槽遍历：代码写了 `slot` 字段，但单卡机实测恒为 0。
- 平板发 `DIAL` / `SMS_SEND` / `HANGUP` / `ANSWER` 的完整往返：目前真机只验过 `SYNC` 应答，其余只在 `tools/share-check/fake_phone.py` 模拟链路里验过。
- 无卡机型上"通话共享 已连接"偏乐观：现在按 `FEATURE_TELEPHONY` 判，没卡也会亮。要更诚实得改成按 `TelephonyManager.simState` 判，无卡时显示"未插卡"。
