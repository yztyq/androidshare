# 安卓互联 androidshare · 开发者日志（DEVLOG）

> **使用约定（每次会话必须遵守）**
> 1. **动手之前先读本文件**：尤其读要改的那个功能的「存在Bug」。
> 2. **收工之前更新本文件**：新发现的 bug 记到「存在Bug」，修好的移到「已修复Bug」表格，并在文末「更新记录」加一条。
> 3. Bug 编号规则：`F<功能号>-B<序号>`，例如 `F7-B3`。修好后编号保留，状态改「已修」，不再复用。
> 4. 只写**实测得到的事实**；推测必须标「疑似」，未验证必须标「未验证」。
> 5. 本文档是唯一权威进度记录；`PROGRESS-2026-12-29.md` 是旧版存档，冲突时以本文件为准。

---

## 0. 环境速查

| 项 | 值 |
|---|---|
| 源码树 | `F:\YX\AI\androidshare`（2026-12-30 换机后唯一可编译树；旧机 `H:\ai\AI\androidshare` 已不存在） |
| 构建 | `Set-Location F:\YX\AI\androidshare; $env:JAVA_HOME='D:\AndroidTool\jdk\jdk-17.0.21.1+2'; $env:GRADLE_USER_HOME='D:\AndroidTool\gradle-home'; $env:ANDROID_HOME='D:\AndroidTool\sdk'; .\gradlew.bat :app:home:assembleDebug --console=plain --offline` |
| 产物 | `app\home\build\outputs\apk\debug\home-debug.apk` |
| adb | `F:\YX\AI\platform-tools\adb.exe`（PATH 里没有 adb） |
| JDK / SDK | `D:\AndroidTool\jdk\jdk-17.0.21.1+2` / `D:\AndroidTool\sdk`（platforms android-35，build-tools 34/35） |
| 平板 | `<平板序列号>`（TB375FC / Pad_6 / ColorOS / SDK37 / MT8792 / 2944×1840 rotation=1） |
| 手机 | `<手机序列号>`（NX809J / RedMagicOS 11.5.16 / Android16 / SM8850 / 1216×2688） |
| 手机 su | 绝对路径 `/debug_ramdisk/su`（PATH 里的 su 常不可用） |
| 日志 | 两端 `/data/data/com.androidshare/files/as.log`（FileLog，256KB 滚动）；平板可用 `su -c logcat` |
| 端口 | 通信共享 7303 / 投屏 7301 / 配对信令 7302 / 文件走 7303 复用 |
| 部署 | 两端 `/data/adb/modules/androidshare-{audio,pad}/system/priv-app/AndroidShare/` + 同名 `system/etc/permissions/privapp-permissions-com.androidshare.xml` |

**PowerShell 注意**：`adb shell` 里带 `|` 的管道命令必须整条塞进变量再传（`$cmd='su -c "..."'; & $adb shell $cmd`），否则 PowerShell 会把 `|` 当管道解析。

---

## 1. 功能总表

| # | 功能 | 实现方式 | 状态 |
|---|---|---|---|
| F1 | 角色分流（提供方/使用方） | 按"能不能拿到有效 telephony"判一次并缓存，PHONE 起 SoftApHost+LinkServer+PhoneTelephony，PAD 只起 LinkService | 已实现，待复验 |
| F2 | BLE 配对 | GATT server + 可连接广播（名字放 scan response）+ SAS 配对码双方显示一致后确认 | **已跑通**（2026-12-29 22:32） |
| F3 | 建连授权（二次确认） | BLE 写 `CONSENT_REQ`，对端弹「请求建立连接」验证码，同意才开热点 | 有 bug（点击无反馈 / AP 不重建） |
| F4 | 软 AP + 7303 链路 | 手机 `startSoftAp(AS-xxxx)`，平板 `addNetworkSuggestions` 连入，平板连 `<手机IP>:7303` | 有 bug（AP 被系统关掉后不复建） |
| F5 | 通信共享（通话/SIM/短信） | `ShareMsg` OP_SIM/OP_CALL/OP_DIAL/OP_SMS_SEND 经 7303 双向；`CshrConn` 心跳 2s、**30s 判死**（原 12s 会误杀）；平板侧持 Wi-Fi 高性能锁 | 通话/短信**均已端到端跑通**；链路抖动已放宽判死 |
| F6 | 平板自带拨号器/短信注入 | LSPosed 模块 `com.androidshare.nativedial` hook `TelecomManager.placeCall`、`SmsManager.send*`，改投广播到 `NativeDialReceiver` | 拨号会秒退且无声；短信 hook 未触发 |
| F7 | 投屏 | 手机采集→H264→TCP 7301→平板解码显示；信令 0x16/0x17/0x18 由**常驻 CastAgent** 处理（不再依赖首页在栈） | **平板拉取→手机自动弹录屏授权→平板出画面，已实测跑通**（2026-12-29 23:45） |
| F8 | 网络共享 | 软 AP + 手机侧自补 NAT；平板侧 VpnService/TCP 栈为备选 | 曾验证可用，Metered 标记有问题 |
| F9 | 文件互传 | `FileMsg` 复用 7303；双栏小窗（可拖动）+ **焦点栏放大 / 另一栏缩成一行摘要** + **命令条在两栏中间**；窗口 60%×62%、左对齐避开投屏窗 | **双向已端到端跑通**（平板→手机 PUT、手机→平板 GET 均实测成功）；受限目录未测 |
| F10 | 热点名/口令轮换 | `Pairing.apPassphrase(pairKey)` 派生，`AP_ROTATE_MS` 轮换，SSID 形如 `AS-xxxxxx` | 已实现，造成平板侧旧网络残留（见 F4-B2） |
| F11 | 系统集成（priv-app + 白名单） | Magisk 模块把 APK 装成 priv-app，白名单必须**列全**所有 sig\|priv 权限 | 已修，稳定 |
| F12 | 调试入口 | `--es as_rdial` `--es as_hangup` `--es as_sms` `--es as_link --ei as_port` `--ei as_listen` 等 | 可用 |

---

## 2. F1 角色分流

**怎么实现**：首页启动时判定一次角色并存缓存；每个前台服务 `onCreate` 自校验角色，不符就 `stopSelf()` 并写一行文件日志（"防误启"比"保证不误调"可靠）。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F1-B1 | 同一台机器上曾同时跑 SoftApHostService、LinkServerService、LinkService，`PhoneTelephony` 被创建多次导致崩溃、`AppState` 被双写导致界面忽好忽坏 | 端口/服务生命周期互踩，`AppState` 是进程级单例 | 已收成"一条路径"，待复验 |
| F1-B2 | 判定依据曾用 `DeviceInfo.isPad`（型号名） | 换一台没卡的手机/有卡的车机就判错 | 已改为按 telephony 能力判，待复验 |

**已修复Bug**：暂无（B1/B2 属"已改未验"）。

---

## 3. F2 BLE 配对

**怎么实现**：`core/.../ble/BlePair.kt`。Service UUID `7fab08bb-1ea0-4259-820b-db00fd100871`；特征 `CHAR_IP/CHAR_ID/CHAR_NAME`(READ)、`CHAR_REQ`(WRITE/NO_RSP)、`CHAR_RSP`(NOTIFY+CCCD)；`setConnectable(true)` + `MODE_LOW_LATENCY` + `TX_POWER_HIGH`，名字放 scan response。发起方 `connectGatt` → 服务发现 → 订阅 RSP → `writePeer` 分片写 20B/片；双方 `PairAgent` 用 SAS 算出 6 位码，两端显示一致后由**被请求方**点「确认」完成。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F2-B1 | 配对记录重复：平板右列同时有「手机·NX809J 配对 22:32」和「配对 14:11」两条同一台 | `PairStore` 用 `peerId` 去重，两次配对算出的 id 不同（或写记录时未按 MAC/名称归并） | 未修 |
| F2-B2 | 平板进首页即用 `openConsentHost` 起了 GATT server + 广播，但按钮显示「开启广播」（`beaconOn=false`），点它只打「复用现有 GATT server」 | UI 状态与真实广播状态不同源 | 未修（是否要常驻未定） |

**已修复Bug**：

| Bug效果 | Bug原因 | 修复部分 |
|---|---|---|
| 手机点扫描列表项后毫无反应，握手停在「扫描结束」 | 自动化点击落点算错（点了标题下方空白），不是代码问题；真实点击命中项中心即可 | 无代码改动。**取坐标必须用 `uiautomator dump` 的 `bounds` 中心**，不能按截图估算 |
| 红魔 logcat 对该进程一行不给，配对卡点无法定位 | 该 ROM 的 logcat 过滤异常 | `BlePair` 加 `logSink`/`note()` 十余处埋点，`HomeActivity` 注入 `FileLog.i("BlePair", …)` |

---

## 4. F3 建连授权（二次确认）

**怎么实现**：`HomeActivity.switchPeer()` → `ConsentRunner.request(peerId)`：先 `stopServing()`（待命 host 与配对广播共用同一个 GATT server，不收掉会被待命吃掉）→ 扫 5s → 逐个 `tryOne` 写 `CONSENT_REQ` → 对端 `showConsentAsk` 弹「请求建立连接 + 验证码」→ 同意后两端各自 `ensureChannel()`。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F3-B1 | 点「建立连接」后界面几乎无反馈（toast 一闪即过，随后 10 余秒静默），实际已进入连热点阶段 | toast 太轻 + 无进度态；`request()` 首行 `if (requesting) return` 是全局门闩，上一次请求卡住就永久静默（**疑似**，未取证） | 未修 |
| F3-B2 | 对端没弹「请求建立连接」，手机 UI 无任何变化（22:33 实测） | 可能 `NO_PEER`（扫不到）/`TIMEOUT`，但结果只靠 toast 传递，事后无痕 | 未修：需把 outcome 写进 as.log |
| F3-B3 | 「建立连接」按钮同时承担"配对"与"建链"两件事 | 未配对时点它走的是配对流程，进度提示仍是"已请求连接" | 未修（文案/流程需分叉） |

**已修复Bug**：暂无。

---

## 5. F4 软 AP + 7303 链路

**怎么实现**：手机 `SoftApHostService` 调 `WifiManager.startSoftAp`（SSID `AS-xxxxxx`，WPA2，口令由 `pairKey` 派生）；`LinkServerService` 监听 `0.0.0.0:7303`；平板 `SoftApClient` 用 `addNetworkSuggestions` 把历史口令三条候选项交给系统，连上后 `LinkService` 连 `<手机IP>:7303`。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F4-B1 | **核心**：手机 `AppState.apUp` 仍为 true，但系统早把 SoftAp 关了（`idleShutdownTimeout=600000`，`wlan2` 接口消失）→ `ensureChannel` 跳过启动 → 只有 7303 在听、没有热点 → 平板一直「等待对方连接」/`ENETUNREACH` | `apUp` 只在 App 内部置位，感知不到系统关 AP | 未修（改法已定，见下） |
| F4-B2 | 平板日志刷 `Cannot find network with configKey "AS-ea64d4"/"AS-6840c5"/"AS-f8076f"` | 热点口令每次轮换，旧 suggestion 永久留在系统里 | 未修 |
| F4-B3 | 平板 `WifiInfo` 显示 `Metered hint: true, score: 60` | `WifiNetworkSuggestion.setIsMetered(false)` 对已存在网络不生效 | 未修 |
| F4-B4 | 平板被系统切回原 Wi-Fi，链路断 | 平板有多条已保存网络，优先级高于 suggestion | 未修 |

**F4-B1 已定的改法**（下次直接做）：
1. `ensureChannel` 的 sender 分支**删掉 `if (!AppState.apUp)` 门闩**，无条件 `startForegroundService(SoftApHostService)`，服务自身幂等。
2. `SoftApHostService.onStartCommand` 校验 `wlan2` 接口/AP 真在，不在就重建；`AppState.apUp` 只在系统回调成功时置 true，`stopSoftAp` 回调要能置 false。
3. 平板 `SoftApClient` 同理：连不上就重新 `addNetworkSuggestions`，并把无效 suggestion 清掉（解 F4-B2）。

**已修复Bug**：暂无。

---

## 6. F5 通信共享（通话 / SIM / 短信）

**怎么实现**：`ShareMsg` 帧经 7303：`OP_SIM(0x01)` 上报 SIM、`OP_CALL(0x02)` 通话状态、`OP_SIGNAL(0x04)` 信号、`OP_DIAL(0x11)`/`OP_HANGUP(0x12)`/`OP_ANSWER(0x13)` 控制、`OP_SMS_SEND(0x14)` 发短信、`OP_RESULT(0x20)` 回执。`CshrConn` 心跳 2s、12s 判死。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F5-B1 | 平板收到的 SIM 信息可能为空（曾怀疑"安卓互联断了导致传空"） | 链路断时 `OP_SIM` 帧没重发，平板保留旧/空值 | **已实测：链路重建后 SIM 真的到了平板**（见下）；断链后是否重推仍待验 |
| F5-B2 | 通话只有半双工：平板麦克风上行未做 | 采集端未实现上行编码 | 未做（功能缺口，非 bug） |
| F5-B3 | 平板 `files/as.log` 在 22:58 之后**完全停止写入**（当前 23:2x，文件 mtime 仍停在 22:58），App 进程活着、界面正常 | 未定性；可能是 `FileLog` 滚动/写入在后台被冻结，或写失败被静默吞掉 | 未修（这一条会让所有平板侧排障变瞎，优先级高） |
| F5-B4 | 平板界面显示「通信共享 · 已连接」，但 7303 实际早断了（手机日志停在 22:53，之后只有 SoftAp 心跳） | 连接状态来自缓存/`AppState`，没有按真实 socket 存活刷新 | 未修 |

**本轮实测（2026-12-29 23:0x，关键正向结果）**：手机软 AP `ASf8076f` = `10.94.52.155`，平板 `10.94.52.202` 已连上；手机 `netstat` 见 `[::]:7303 LISTEN` + `ESTABLISHED …10.94.52.2:…`，日志 `平板接入：10.94.52.202:xxxxx，推送 SIM/信号`。平板侧 **SIM 确实到位**：自带拨号盘顶部显示「中国移动的通话详情」，短信编辑页也标「中国移动」，号码与正文正常带入。

**已修复Bug**：

| Bug效果 | Bug原因 | 修复部分 |
|---|---|---|
| 平板省电时连丢几个心跳就判死，界面反复"未连接" | 心跳 1.5s / 3s 判死太紧 | `CshrConn` 改 `HEARTBEAT_MS=2000`、`DEAD_MS=12000` |

---

## 7. F6 平板自带拨号器 / 短信注入

**怎么实现**：LSPosed 模块 `com.androidshare.nativedial`（作用域 `com.android.contacts` + `com.android.mms`），hook `TelecomManager.placeCall` 与 `SmsManager.sendTextMessage/sendMultipartTextMessage`，改投广播 `com.androidshare.action.NATIVE_DIAL` / `NATIVE_SMS` 给主 APK 的 `NativeDialReceiver` → `OP_DIAL`/`OP_SMS_SEND`。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F6-B1 | 平板端**没有声音** | 音频上行未做（F5-B2），下行是否有声未实测 | 未修（界面部分已修，见下表） |
| F6-B2 | 平板自带短信界面发送不触发 hook：点了「发送信息」后，手机短信库最新记录仍是旧的（21:01:21 那条收到的），**没有新发送条目** | 两条可疑：① 模块作用域没生效（见 F6-B4）；② `com.android.mms` 走的不是被 hook 的 `SmsManager.sendTextMessage` 重载 | 未修 |
| F6-B3 | 平板自带拨号界面里选不到「安卓互联手机 SIM」 | ColorOS 把 `placeCall` 改投真实 SIM，注册 PhoneAccount 无用（`dumpsys telecom` 有证据） | 已定性：只能 hook，不能靠选卡项 |
| F6-B4 | LSPosed 管理器里 `com.androidshare.nativedial` 的**作用域一个都没勾**（`com.android.contacts` / `com.android.mms` 均 `checked=false`），等于模块对谁都不注入 | 只改了 `/data/adb/lspd/config/modules_config.db` 的 `scope` 表，而管理器/LSPosed 服务读的是自己那份状态，改文件不等于生效 | **已修**：在 LSPosed 管理器→模块→该模块的作用域页里勾上 `com.android.contacts` 与 `com.android.mms`（勾选框在**最右侧** x≈2856，不是行左侧），核验两项均 `checked=true`；「启用模块」开关本来就是开着的 |
| F6-B5 | 用 `/proc/<pid>/maps` 里 grep 模块包名判断"是否注入"不成立：勾选后 `com.android.mms`、`com.android.contacts` 仍是 0 | 现代 Android 用 InMemoryDexClassLoader，模块 dex 不以文件 mmap 形式出现在 maps | 已定性：**别再拿 maps 判断注入**，改用端到端行为或模块自身日志 |

**已修复Bug**：

| Bug效果 | Bug原因 | 修复部分 |
|---|---|---|
| 用自建 PhoneAccount 调 `TelecomManager.placeCall` 永远走真机 SIM | ColorOS 服务端改投 `com.android.phone/TelephonyConnectionService` | 放弃该路线，改 hook `placeCall` 本体 |
| **平板自带拨号器拨出后界面秒退**（F6-B1 前半个症状） | 之前那次失败是**通信共享没开 + 7303 已断**，`OP_DIAL` 发不出去也没有会话可展示；不是 UI 层丢会话 | **实测已不复现**（2026-12-29 23:1x）：自带拨号盘输入 10086 → 点「拨号」→ 平板停在自家 `InCallActivity`「通话中 / 10086 / 00:17」，静音/免提/挂断齐全；同一时刻手机 `mCallState=2`，点平板「挂断」后手机回到 `mCallState=0`。即**自带拨号器打电话这条路已经端到端通了** |

---

## 8. F7 投屏

**怎么实现**：手机 `ScreenCaptureService`（MediaProjection / SurfaceControl 采集）→ H264 编码 → TCP 7301 → 平板 `MirrorService` + `VideoDecoder` 渲染。双向信令：`OP_CAST_REQ(0x16)` 平板请求开始、`OP_CAST_OFFER(0x17)` 手机让平板先监听、`OP_CAST_STOP(0x18)` 停止。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F7-B1 | 投屏中途出现「正在等待手机接入」，反复重连 | 自动重连与手动启动竞态：旧 socket 未彻底关闭，新连接被旧监听吃掉（**疑似**） | 未修 |
| F7-B2 | 手机发起投屏，平板不会自动拉起接收 | 平板侧未响应 `OP_CAST_OFFER`，或 App 在后台起不来 Activity | 未修 |
| F7-B3 | 平板拉取投屏，手机不开始采集 | `OP_CAST_REQ` 到达但 `requestCapture()` 被判"已在投屏"跳过（`AppState` 残留） | 未修 |

**已修复Bug**：

| Bug效果 | Bug原因 | 修复部分 |
|---|---|---|
| 停投屏后整条链路被清，通信共享一起"未连接" | `MirrorService.stopAll()` / `ScreenCaptureService.stopAll()` 调了 `AppState.clearLink()` | 只清自己那层（`receiving/mirroring`、`casting` + `refHeld` detach） |
| 平板拉投屏无反应、手机发起平板不接 | 只有单向信令 | 新增 0x16/0x17/0x18；`onCastClick` 按角色先 OFFER 再 REQ；判"停止接收"只看 `AppState.mirroring` |

---

## 9. F8 网络共享

**怎么实现**：软 AP（手机当 AP）+ 手机侧自补 NAT（`iptables` MASQUERADE），平板默认路由走 AP 网段。VpnService/TCP 栈为备选方案（Wi-Fi Direct 在 shell 层不可行，已证伪）。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F8-B1 | 平板连上后上网偶发不通 | NAT 规则随 AP 重建丢失 | 未修（与 F4-B1 同源） |
| F8-B2 | 平板 `Metered hint: true` 导致系统限制后台流量 | 同 F4-B3 | 未修 |

**已修复Bug**：暂无。

---

## 10. F9 文件互传

**怎么实现**：`FileMsg` 复用 7303：`OP_FILE_LIST(0x31)` / `LIST_R(0x32)` / `GET(0x33)` / `PUT(0x34)` / `CHUNK(0x35)` / `END(0x36)` / `MKDIR(0x37)` / `DEL(0x38)` / `RENAME(0x39)` / `ROOTS(0x3A)` / `ROOTS_R(0x3B)`，`CHUNK_SIZE=64KB`。UI：`FileManagerActivity` 双栏（左=本机/平板，右=对端/手机），仿 x-plore，浮动窗尺寸对齐投屏窗（`Theme.AndroidShare.Window` + `bg_window.xml`）。

**UI 形态（照用户 22.jpg / 12.jpg 大样图，2026-12-30 定稿）**：小窗、可拖动（拖标题行 `fm_header`，改 `window.attributes.x/y`）；**焦点栏放大 `weight=1.70`、另一栏收到 `0.34` 并只留一行 `▸ 手机：/storage/…` 摘要**；`上级 / 刷新 / 新建 / 重命名 / 复制→ / 移动→ / 删除` **全部集中在两栏中间的那一条**（`mid_ops`），作用对象是当前放大的那栏；`复制→ / ←复制` 的箭头随焦点自动换向。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F9-B1 | 真机验证 | —— | **已跑通**（见已修复Bug F9-B1） |
| F9-B2 | 手机侧写 `Android/data` 等受限目录可能被拒 | MANAGE_EXTERNAL_STORAGE 覆盖范围 | 未验证（本轮只测了 `/storage/emulated/0` 根与 `Download`、`.DataStorage`） |
| F9-B3 | 目标栏停在「位置」层时点复制只弹「另一栏还没进入具体目录」 | `destDir` 直接取 `to.dir`，为 null 就拒绝 | **已修**：`to.dir ?: to.items.firstOrNull()?.path`，自动落到对面第一个卷 |

**已修复Bug**：

| 编号 | 现象 | 原因 | 修复 |
|---|---|---|---|
| F9-B1 | 平板进「内部存储」后面包屑变成 `/ storage emulated 0`、列表全空、`等待回执超时 5000ms` | `FileMsg.encodeList` 的 `var size = 6` 漏算 path 字段 → 任何非空路径都 `BufferOverflowException` → 手机不回包 | `size = 7 + path 字节数`；`encodeRename` 同病（`alloc(5+…)` → `7+…`）。修后手机日志 `回根`/`远端列表 … 267 条` 正常 |
| F9-B3 | 同上表 | 见上表 | 见上表 |
| F9-B4 | 外部新拷进来的文件永远刷不出来（点当前层面包屑无反应） | 面包屑「当前层」按设计不可点，等于没有刷新入口 | 当前层也绑定 `open()`（=重载），另加中缝「刷新」按钮 |
| F9-B5 | 收窄的那栏只有一行「位置」，完全看不出它在哪；且收起来后没有可点的条目 → 焦点切得过去切不回来 | `summary` 只写 `p.note`；`list` GONE 后整栏无点击目标 | 摘要改 `▸ 手机：/storage/emulated/0/Download`（根层报「卷名（路径）」）；`container / summary / title` 都挂 `setActive(p)` |
| F9-B6 | 手机上看到两条 `ROOTS` 请求 | `onCreate` 发一次，`onResume` 见 `right.items` 仍空又发一次 | 加 `rootsLoading` 标记，`onResume` 只在非在飞时重取 |
| F9-B7 | 重命名后名字变 `新名+旧名` | 输入框光标停在末尾，用户输入是追加 | `setSelection(0, len)` 全选原名，输入即替换 |

---

## 11. F11 系统集成（本轮最大事故）

**怎么实现**：Magisk 模块把 APK 放进 `/system/priv-app/AndroidShare/` 并配 `system/etc/permissions/privapp-permissions-com.androidshare.xml`。

**存在Bug**：

| 编号 | 现象 | 疑似原因 | 状态 |
|---|---|---|---|
| F11-B1 | 手机重启后卡开机动画，adb 能连但 `sys.boot_completed` 空、`zygote=restarting` | — | **已修**，见下表 |
| F11-B2 | 白名单两份内容不一致（手机缺 `MODIFY_PHONE_STATE`/`REGISTER_SIM_SUBSCRIPTION`，平板缺 `CAPTURE_AUDIO_OUTPUT`） | 手工维护 | 已补齐，**以后新增权限必须两份都补** |

**已修复Bug**：

| Bug效果 | Bug原因 | 修复部分 |
|---|---|---|
| 红魔重启卡开机动画（system_server 连崩 4 次，`AppIdPermissionPolicy.onSystemReady` 抛 `Signature\|privileged permissions not in privileged permission allowlist`） | APK 请求的 sig\|priv 权限没在 allowlist 列全 | 补全手机白名单（`MODIFY_PHONE_STATE`、`REGISTER_SIM_SUBSCRIPTION`）+ 平板补 `CAPTURE_AUDIO_OUTPUT`/`CAPTURE_VOICE_COMMUNICATION_OUTPUT`/`MODIFY_AUDIO_ROUTING` 等 |
| 卡动画后 App「整个没装」（`pm list packages` 里没有） | Magisk 检测 bootloop 进 Safe mode，给 `/data/adb/modules/*/disable` 每个模块打标记，priv-app 不挂载 | `rm -f /data/adb/modules/*/disable` 解除 → `rm -rf /data/system/package_cache/* /data/resource-cache/*` → reboot，无需 TWRP |
| 红魔首页闪退 `InflateException … Failed to resolve attribute at index 4` | 包缓存/资源缓存陈旧 | 清两处缓存 + `<TextView>` 显式 `textAppearance`、`forceDarkAllowed=false` 兜底 |

**教训**：priv-app 白名单不是"够用就行"，是"请求了就必须列"。以后改 `AndroidManifest` 加权限，先想这一步。

---

## 12. 待验证清单（下次按顺序过）

1. F4-B1 软 AP 自愈改完 → 手机点「建立连接」→ 平板连上 → 两端 `AppState.connected=true`。
2. F9 文件互传：平板右栏列出手机根目录 → 拉一个小文件 → 推一个 APK 到手机。
3. F7 投屏双向（先手机发起，再平板拉取），观察是否还出现「正在等待手机接入」。
4. F6-B1 自带拨号器拨 10086（**不是 10000**），看界面是否不再秒退、是否有声音。
5. F6-B2 自带短信发送是否触发 hook。
6. F5-B1 连上后 SIM 信息是否非空（运营商 `CMCC`、信号 level）。
7. F2-B1 配对记录去重。

---

## 13. 更新记录

### 2026-12-29 23:30（本轮：重新实测 + 挖到两处硬阻断）

**结论先说**：**平板用自带拨号器打电话，已经端到端通了**；短信还不通；网络共享仍被 root 卡住。

**正向实测（可复现路径）**
1. 手机软 AP 在跑：`dumpsys wifi` 里 `mApInterfaceName: wlan2`、`ssid = "ASf8076f"`、`ip 10.94.52.155/24`；平板 `cmd wifi status` → `Wifi is connected to "ASf8076f"`、`IP 10.94.52.202`。
2. 7303 建链：手机 `netstat -ltn` 有 `[::]:7303 LISTEN` 且 `ESTABLISHED ::ffff:10.94.52.15:7303 ::ffff:10.94.52.2:xxxxx`；日志 `AndroidShareSrvSvc: 平板接入：10.94.52.202:xxxxx，推送 SIM/信号`。
3. 平板确认拿到手机 SIM：自带拨号盘顶部「中国移动的通话详情」，短信编辑页标「中国移动」。
4. **自带拨号器拨号**：`am start -a android.intent.action.DIAL -d tel:10086` → 点「拨号」→ 平板焦点变 `com.androidshare/.home.dialer.InCallActivity`，界面「通话中 / 10086 / 00:17」+ 静音/免提/挂断；同时手机 `mCallState=2`。点挂断后 `mCallState=0`。**界面不再秒退。**
5. ⚠️ 前置条件：**必须先点首页「通信共享」卡片把它打开**。不打开时卡片只显示「通道已就绪 · 点此开启」，此时拨号必然失败（`am start -a CALL` 连界面都不出，焦点还留在首页）。之前"拨号秒退"就是在这个前提下测的。

**两条硬阻断（本轮挖到底，均未解决）**
- **B1 · App 内 su 一律 `Permission denied`**（手机侧）。链路：`SoftApHostService.startAp` → `suOnce` → 无论走 `su` 还是 `/debug_ramdisk/su` 都返回 18 字节 `Permission denied`。查证顺序：包 uid 用 `cmd package list packages -U` 复核确为 **10553**（`dumpsys` 里那个 `uid=10553 … prot=signature` 是权限声明，别看错成包 uid）；`magisk --sqlite "select * from policies"` 里 `10553` 已是 `policy=1`(allow)；把策略改 `2`(prompt) 后触发，**Magisk 一步弹框都没有**；`dmesg` 里**没有任何 magisk 相关的 avc denied**（进程域是 `u:r:priv_app:s0`）。结论：`magisk --sqlite` 是 applet 直接开库，**改的不等于 magiskd 内存里那份策略**；而 magiskd 只认自己内存那份，重启它 = 重启设备（平台禁止）。→ 结果是 `iptables`/`ip_forward` 那套 NAT 与热点自愈全部落空（日志满屏 `AndroidShareRoot: root 命令无输出：iptables …`）。
  - 副证：`cmd wifi start-softap` 现在对 **uid 2000(shell)** 也抛 `SecurityException: Uid 2000 does not have access to start-softap`，所以也不能靠 adb 代开。
  - 现在那个热点其实是 **tethering 服务** 起的：`dumpsys wifi` 的 `CMD_SET_AP … WorkSource{1073 com.android.networkstack.tethering}`、`num SoftApManagers:1`。
- **B2 · 平板侧 `as.log` 22:58 后停写**（见 F5-B3）。App 活着、界面在跳，但日志一行不写，导致平板侧任何排障都没有证据，必须优先修。

**LSPosed 侧新事实（重要，别走回头路）**
- 管理器里本模块 `com.androidshare.nativedial` 原来**作用域一个都没勾**（`checked=false`），db 的 `scope` 表有记录但服务端不认。已在管理器勾上 `com.android.contacts`、`com.android.mms`（勾选框在**最右侧** x≈2856），核验 `checked=true`。
- **`/proc/<pid>/maps` grep 模块名不能用来判断注入**（现代 Android 用 InMemoryDexClassLoader，dex 不落 mmap）。曾据此误判"legacy 模块全废"，已撤销该结论。

**还没做**
- 短信（F6-B2）：勾完作用域后重试，手机短信库仍无新发送条目。
- 平板下行声音（F6-B1 后半）、投屏（F7-B1/B2/B3）、文件互传（F9）、热点随机化（F10）。

### 2026-12-29 22:40
- **新建本日志**。
- 关键进展：BLE 重新配对**跑通**。手机 `client connectGatt 已发起` → 服务发现 OK → 订阅 RSP；平板 `server 连接事件` → 收到 11 片写请求；两端显示同一配对码 `185 894`，平板点「确认」后两端均提示配对完成，右列出现「手机·NX809J / 平板·Pad 6 未连接」+「建立连接」。
- 定位到**配对失败的真正原因**：不是代码，是自动化点击落点错（点到了对话框标题下方空白）。取坐标一律用 `uiautomator dump` 的 `bounds` 中心。
- 新发现 bug：F3-B1/B2（建连点击无可见反馈、对端未弹框；平板随后狂刷 `addNetworkSuggestions 3 条` 与 `Cannot find network AS-*`）、F4-B1（手机 `num SoftApManagers:0`，软 AP 根本没起，`AppState.apUp` 与真实状态脱节）、F2-B1（配对记录两条重复）。

### 2026-12-29 23:55（本轮：投屏常驻响应 + 文件互传照 x-plore 重做 + 链路判死放宽）

**这一轮修掉的根因（每条都有真机证据）**

1. **F7-B1/B2 · 平板点投屏，手机完全没反应**（已修）
   - 根因：`OP_CAST_REQ / OP_CAST_OFFER / OP_CAST_STOP` 的处理挂在 `HomeActivity` 注册的 Listener 上。手机端只有 `LinkServerService` 在跑、首页不在栈里时**没有任何人处理这三帧**——日志只留下 `AndroidShareCall: 对端请求投屏` 一行，之后静默。
   - 修法：新增 `app/home/.../home/cast/CastAgent.kt`，在 `ShareApp.onCreate` 里 `CallBus.addListener` 常驻注册。手机侧收到请求 → 高优先级通知 + 拉首页（带 `EXTRA_CAST_REQ`）；平板侧收到 OFFER → 直接起 `SoftApClient` + `MirrorService`，不等界面。
   - 实测：平板点「投屏」→ 手机**自动弹录屏授权**（日志 `申请采集：host=10.94.52.138 权限完整=true` → `弹录屏授权框` → `录屏授权通过，起采集服务`）→ 手机连平板 7301（`已连接 10.94.52.138:7301`）→ 平板右侧浮窗**出画面**。

2. **F5-B3 · 平板"一会儿已连接、一会儿未连接"**（已修）
   - 根因一：`CshrConn` 12s 判死 = 只丢 6 个心跳就杀链路，平板 Wi-Fi 省电/信道忙时常态超限。
   - 根因二：平板侧没有压住 Wi-Fi 省电。
   - 修法：`DEAD_MS` 12s → **30s**；`LinkService.onCreate` 持 `WIFI_MODE_FULL_HIGH_PERF` 锁（manifest 补 `WAKE_LOCK`），`onDestroy` 释放。

3. **F3-B1 · 「建立连接」点下去对方没弹框**（定位手段已就位）
   - 挖到的真实现场：平板发出 `REQ 88B`，手机确实收到 5 片写请求（`20B×4+17B`），但 `PacketAssembler` 在最后一片才拼出 1 包，手机端 `ConsentRunner` 没走后续。
   - 已加的观测点（`BlePair.deliver` / `ConsentRunner.serveOnce`）：`投递 NB → 拼出 N 包（首4=41 53 50 41）`、`应答待命：开 GATT server 等 REQ`、`应答 GATT 已开`、`应答通道收到包 type=… NB`、`REQ 解析失败…`。全部改走 FileLog（原先这些只在 logcat，而这台机器 logcat 读不出来）。
   - 状态：**未修完**，下一轮按上面日志直接判「type 不对 / parseReq 失败 / readPacket 拿到的是别的包」。

4. **F9 · 文件互传界面照 x-plore 大样图重做**（已完成并真机验证）
   - 布局重写：标题行（← / 文件互传 / 平板 ⇄ 手机 / 关闭）+ 两栏各「栏名 + 面包屑 HorizontalScrollView + 列表 + 竖排操作条」+ 底部状态行。
   - 行视图 `[彩色竖线(3dp, MATCH_PARENT) | 图标 | 名称+大小·日期 | 选中勾]`；竖线目录用 accent、文件用次级色。
   - 面包屑按 `/` 分段生成可点胶囊，当前层不可点。
   - 窗口：`0.60 × 0.62`，`Gravity.START|CENTER_VERTICAL` + 12dp 左边距 —— **左对齐是为了避开贴右边缘的投屏浮窗**（居中时标题右边的「平板 ⇄ 手机 / 关闭」会被投屏窗压住）。
   - **新挖到的坑（已修）**：行视图里设了 `isClickable=true / isFocusable=true`，行自己吃掉触摸 → ListView 的 `OnItemClickListener` 永不触发，表现是「点条目毫无反应、也不报错」。去掉这两行即可。
   - 真机验证：`/storage/emulated/0/Download/Browser` 下三个 APK 正常列出（`3.6 MB · 12-27 14:26`），点第一个出现**蓝色勾** + 行底色 + 底部 `手机：/storage 已选: app-1.2.9.apk`。

5. **F6 · 平板自带拨号器改投**（复核）
   - 本轮误点触发过一次：平板日志 `AndroidShareNative: 自带拨号器改投：***8611` → 手机 `收到拨号请求 1008611` → `本地拨号结果 ok=true` → 平板 `InCallActivity` 显示「通话中 1008611」。改投路径本身没问题。

**本轮仍未解决（下一轮直接接手）**
- F3-B1 建连请求在应答端丢包（有日志了，见上）。
- F6-B1 平板下行通话声音：手机侧 `通话音频采集已挂上状态监听 / 采集源 3 可用 / 通话音频采集中` 都出现过，平板侧播放链路**未验证**。
- F8 网络共享仍被「App 内 su 拿不到 root」卡住（手机侧满屏 `root 命令无输出：iptables …`）。
- 投屏重连后是否会停在「正在等待手机接入」：本轮只验了首连，重连竞态未复测。

---

### 2026-12-30 00:45（本轮：文件互传「手机端拉不起来」彻底修好 + 小窗 UI 按 22/12 大样图定稿）

**一句话结论**：手机目录列不出来是两个字节级 bug（`encodeList` / `encodeRename` 的 `alloc` 少算 path 字段 → `BufferOverflowException` → 手机不回包 → 平板 5s 超时）。修掉之后 `远端列表 /storage/emulated/0 → 267 条`，双向搬运都实测通过。

**1. F9-B1 · 手机端目录拉不起来（已修，根因在协议编码）**
- 现场：平板面包屑变 `/ storage emulated 0`、列表空、`等待回执超时 5000ms`。
- 手机侧 `as.log` 直接给答案：`文件请求 op=0x31 24B` 紧接 `请求处理失败 | BufferOverflowException: null`。
- 根因：`FileMsg.encodeList` 里 `var size = 6`，实际字段是 `op(1)+reqId(2)+pathLen(2)+path+count(2)`，**漏了 path 本身的字节**。任何非空路径都溢出，而根「位置」请求 path 为空所以能过 → 表现出来就是「根出来了，一指就炸」。
- 修法：`size = 7 + path.toByteArray(UTF_8).size`。同一类错误的 `encodeRename`（`alloc(5+…)` 应为 `7+…`）一并改。
- 实测：`远端列表 /storage/emulated/0 → 规范 /storage/emulated/0，267 条`；`op=0x31` 不再报失败。

**2. 双向搬运真机验证（这是本轮唯一要的结论）**
- 平板 → 手机：Download 里 `as_pad_test.txt`（`hello-from-pad-5678`）→「复制 →」→ 手机 `收到文件 as_pad_test.txt 20/20 字节 ok=true`，手机端 `cat` 内容一致。
- 手机 → 平板：`.DataStorage/Screenshot_2026-12-27-…jpg`（119286 字节）→「← 复制」→ 手机 `文件请求 op=0x33 108B` / `已发送 … 119286 字节` → 平板 `Download` 下落地同名文件 119286 字节。
- 重命名：本地改名成功（文件真的换了名字），验证命令条不是摆设。

**3. F9 UI 按 22.jpg / 12.jpg 定稿（已真机截图验收）**
- 焦点栏 `weight=1.70`、另一栏 `0.34`：截图里放大栏宽松，收窄栏正好放一行 `▸ 手机：内部存储（/storage/em…`。
- 命令条从「每栏各一条」搬到两栏中间（`mid_ops`），并加「刷新」：`上级 / 刷新 / 新建 / 重命名 / 复制→ / 移动→ / 删除`。
- 箭头随焦点换向（`复制 →` ⇄ `← 复制`），避免从手机往平板搬时箭头指反。
- 拖动把手 = 标题行 `fm_header`，拖的是 `window.attributes.x/y`（不是 translation，否则触摸区域不跟着走）。

**4. 本轮顺手修掉的交互漏洞**
- F9-B3 目标栏停在「位置」层 → 复制直接落空。改成自动落到对面第一个卷（`to.dir ?: to.items.firstOrNull()?.path`）。
- F9-B4 没有刷新入口（当前层面包屑不可点）→ 当前层也绑定重载 + 中缝加「刷新」。
- F9-B5 收窄栏只剩「位置」且点不到 → 摘要写真实路径；`container/summary/title` 都可点回焦点。
- F9-B6 两条 ROOTS → `rootsLoading` 去重。
- F9-B7 重命名变「新名+旧名」→ 输入框全选原名。

**5. 调试方法论（下一轮省时间）**
- 这个窗口是独立 `FileManagerActivity`，装包后 `uiautomator dump` 有时抓不到内容（返回 14424B = 首页）。**点击坐标一律按设备像素算（2944×1840），截图看着的坐标要 ×2.39**，否则会点进左边那栏的条目里，现象是「点右栏却进了左栏目录」。
- 给 `transfer` / `goUp` 各加了一行 `搬运 … 源=… → 目标栏=… dir=…` / `上级 active=… atRoots=… dir=…`，现在每条动作都有据可查。

**仍未解决**：F9-B2（`Android/data` 等受限目录写权限未测）、F3-B1（建连丢包老问题，本轮链路自动恢复所以未复现）、F6-B1（平板下行通话声音）、F8（网络共享 root）。

---

### 2026-12-30 01:10（本轮：窗口尺寸对齐投屏窗 + 建连链路四处硬伤）

**一句话结论**：这一轮真正解决的是"连接不稳定 / 点了没反应"的根因——四处都在链路上，不在 UI 上：BLE 广播空转、过期配对记录、应答通道无超时、目标地址是残留脏值。修完之后平板 → 手机建连一次成功，`会话认证通过` + `远端 SIM slot=0 state=5 运营商=CMCC 号=183****3503`；文件互传窗与投屏窗同尺寸（714×1709 vs 697×1718）。

**1. 文件互传窗 = 投屏窗尺寸（F9-B8，已修）**
- 实现：`applyWindowSize` 不再用 0.58 比例、也不再按 `H-2×(状态栏+8dp)` 夹高度；改成照投屏 `panelDims` 的口径：`bodyH = 可用高 - 标题 - 底栏 - 6dp`，`winW = bodyH × 0.4524（1216/2688） + pad×2`。
- 结果：`窗口尺寸 714×1709`，投屏窗实测 697×1718，两者并排同量级、互不重叠。

**2. F3-B1 · 建连"点了没反应"（真正的根因，已修）**

四处独立故障叠在一起：

| 现象 | 原因 | 修复 |
|---|---|---|
| 手机点「开启广播」后平板扫描 0 台 | `startBeacon` 只要 `server != null` 就 `return true`，广播其实早已停掉 | 复用 server 时检查 `advertising`，false 就重新 `startAdvertising`；`ALREADY_STARTED(3)` 按成功处理 |
| 手机收到 REQ 却「签名对不上」静默丢弃 | 平板 store 里留着同型号旧记录（peerId 不同、pairKey 已作废），用户点到它必然验签失败 | 新增 `PKT_STALE`：应答端验签失败回 STALE；发起端收到即删本机过期记录并提示重配；`PairStore.save` 顺带清掉「名字+版本+平台+内核」四项全同的旧记录 |
| 一次请求没人点，之后再也连不上 | 应答侧 `return@Thread` 后读线程退出、不重挂，后续 REQ 写进死链路（日志只剩「路由 type=33」，再无「应答通道收到包」） | 弹框后 `CountDownLatch.await(120s)`，超时就关链路 + `serveOnce` 重挂 |
| 平板连上热点仍显示「未连接」，日志死连 192.168.3.1 | `settings.host` 是上一张网络的残留；`LinkService` 只在 `link == null` 时用新地址，旧链路自带无限重连 | 地址一变就 `stopAll` + 重建；并新增 BLE 侧地址传递（见 3） |

**3. 软 AP 网络拿不到默认路由 → 平板不知道该连谁（已修）**
- 现场：平板 `ip route` 只有 `10.94.52.0/24 dev wlan0`，**没有默认路由**（热点无外网，Android 不给 default route），`NetRoute.defaultGateway` 返回空 → 平板永远不发起连接。
- 修法三条一起：
  1. `AppState.apIp`：热点就绪时记下软 AP 地址；
  2. 手机 `ipProvider` 只报 `apIp`（以前遍历 `wlan*` 会报上游 wlan0 的 192.168.3.x，对端根本到不了）；
  3. **ACCEPT 包里直接带热点地址**：`nonce(8) | len(1) | ip`，应答端等 `apIp` 就位（最多 12s）再回；发起端拿到就用它连 7303，网关只作兜底。
- 实测链：`ACCEPT 里带的地址：10.94.52.155` → `链路启动 → 10.94.52.155:7303` → `已连接` → `会话认证通过` → `远端 SIM slot=0 state=5 运营商=CMCC 号=183****3503` / `远端信号 level=4 -61dBm`。

**4. 投屏（复测通过）**
- 平板点投屏 → 手机 `申请采集 host=10.94.52.232` → `录屏授权通过，起采集服务 → 10.94.52.232:7301` → 平板右侧浮窗实时显示手机画面。首连正常；中途重连竞态仍未复测。

**5. 文件互传 UI 三条（用户本轮要求，逐条验证）**
- 窗口尺寸：714×1709，与投屏窗一致（见 1）。
- 收窄栏 90° 竖排：浏览手机时平板栏收窄，竖排显示 `内部共享存储空间 (/storage/emulated/0)`；切到平板时手机栏竖排 `内部存储 (/storage/emulated/0)`，命令条移到中缝且箭头换向（`复制 →`）。
- 最小化：标题行 `—` → 高度 110，只剩标题条，首页完整可点（`文件互传 最小化 高度=110`）；`▢` 展开回 1709。
- 窗外可操作：`FLAG_NOT_TOUCH_MODAL + FLAG_NOT_FOCUSABLE`（只加前者在 ColorOS 上无效）。

**调试要点（下一轮省时间）**
- 平板截图 1280 宽对 2944 设备像素，点击坐标要 ×2.3；按钮 bounds 每次重排都变，点前先 dump。
- 手机端 `am start` 把 task 带到前台时，若栈顶是别的 Activity，Home 的 `onResume` 不跑，`pendingAsk` 补弹不会发生 → 建连前先确认手机停在首页。
- 装包必断链；但 `settings.wantChannel` + 正确 `settings.host` 会让平板自动重连（本轮装包后自动 `会话认证通过` 恢复两次）。

**仍未解决**：F6-B1（平板下行通话声音）、F8（网络共享 root）、F3 中途重连竞态、F9-B2（受限目录写权限）。


---

# 2026-12-30 01:25 文件互传：Activity → Service + overlay，边框、最小化球、真机验收

## 1. 为什么要搬
- 原来 `FileManagerActivity` 一退到后台，窗口就跟着 Activity 一起消失。用户要的是和投屏一样：**在桌面、在别的 App 界面上都能看见并操作**。
- 结论：只要窗口的生命周期挂在 Activity 上就做不到，必须换成 `Service` + `WindowManager.addView`（`TYPE_APPLICATION_OVERLAY`）。

## 2. 怎么搬的（省 55000 字节重写的办法）
- 把 `FileManagerActivity` 的类体整体搬成 `FileManagerPanel(ctx: Context, host: Host)`，业务代码基本零改动。
- 在类里补一层 `Win` 薄包装，把原来满篇的 `window.attributes` / `window.setLayout` / `window.setGravity` / `window.addFlags` / `window.decorView` 映射到 `updateViewLayout` / `addView`。
- 再补回 Activity 的便利方法：`resources`、`getString()`、`findViewById<T>()`、`post {}`（Handler 主线程）。
- `dialog()` 改成匿名 `object : AlertDialog.Builder(ctx)`，重写 `show()` 给 `dlg.window` 设 `TYPE_APPLICATION_OVERLAY`——Service 里没有 Activity token，不设类型直接 `BadTokenException`。
- 焦点策略：平时窗口 `FLAG_NOT_FOCUSABLE`（窗外能点桌面、能点别的 App），只有弹输入框时才临时 `focusable(true)`，`onDismiss` 再摘掉。

## 3. 真机验收（本轮逐条截图确认）
| 用户要求 | 结果 | 证据 |
|---|---|---|
| 窗口能浮在桌面之上 | 通过 | 回桌面后 `dumpsys` 里窗口 `isVisible=true`、`shown=true`，截图可见 |
| 能浮在别的 App 之上 | 通过 | 计算器前台时窗口仍在最上层 |
| 窗外可操作 | 通过 | 点窗外桌面「计算器」→ `topResumedActivity=com.coloros.calculator`，计算器被打开 |
| 窗内可操作 | 通过 | 窗内点「内部存储」→ 手机端回列目录，右栏列出 `/storage/emulated/0` |
| 最小化成和投屏一样小的球 | 通过 | 球窗口 `(2808,1534)(102x102)`，48dp，蓝底 + 两文件夹 + 双向箭头（`ic_fm_transfer`） |
| 点球展开 | 通过 | `文件互传 从球展开 高度=1709`，窗口还原 |
| 边框与主界面区分 | 通过 | 见下 |

## 4. 边框：一次没修透，第二次才成
- 第一版：`@color/bg`(#F2F3F5) 纯灰底 → 和主界面一个色，用户原话「颜色跟软件主界面太一样，区分不了」。
- 第二版：卡片白 + **1.5dp 半透明主色** `#5C1B72F2` → 在紫色壁纸上还行，**压到白色/浅灰 App（系统设置页）上仍然糊成一片**。半透明蓝并不比白亮多少，1.5dp 又细。
- 定稿：卡片白 + **2dp 不透明主色 `#FF2E6BE6`**。真机在壁纸、设置页、计算器三个底上都有一条清晰蓝边。
- 经验：**非聚焦 overlay 窗口靠"底色差异"不够，必须有一条不透明的实色描边**，且 ≥2dp，否则在浅色前景 App 上等于没有。

## 5. 踩坑与修法
- `private inner class Win(rootView: View)` 里 `push()` / `decorView` 引用不到构造参数 → 改成 `private val rootView: View`。
- 一堆 `getString(...)` 未解析 → 补 `private fun getString(id: Int): String = ctx.getString(id)`。
- `rowView` 里 `val ctx = this`（Activity 时代 this 就是 Context，搬走后不是）→ `val ctx = this.ctx`，并全局 `getColor(` → `ctx.getColor(`（注意别替换成 `ctx.ctx.getColor`）。
- **多行机械替换在 LF 文件上会静默失败**：PowerShell 里用 `` `r`n `` 拼的多行 `Replace` 对 LF 文件全部没命中（`onCreate` / `onNewIntent` / `onResume` 三处），改用 Edit 逐处补。文件改动优先 Edit / Write。
- 装包必断链，重装后文件互传显示「未连接手机」，要等通道重新握手才有下端。

## 6. 布局比例（本轮加日志才看清）
- 疑虑：截图看两栏几乎等宽，怀疑 `0.34 : 1.70` 的 weight 没生效。
- 加一行 `栏宽 手机/平板 w=… weight=… root=…` 实测：`平板 w=86 weight=0.34`、`手机 w=431 weight=1.7`、`root=714` —— **权重是生效的**，之前是截图缩略看着像等宽，加上右栏没内容（未连接）显得空。
- 结论：以后判断 overlay 里的 `LinearLayout` 权重，只看日志里的实测宽度，别看缩略图。

## 7. 仍未解决（同上一轮）
F6-B1 平板下行通话没声音、F8 网络共享 root、F3 投屏中途重连竞态、F9-B2 受限目录写权限、热点口令还没随机化。

## 8. （追加）中缝两条隔离线 —— 实测确认
- 布局里已经加了 `mid_div_left` / `mid_div_right`（1.5dp、`#FF2E6BE6`、`match_parent` 高、两侧 5dp 外距），命令条 `mid_ops` 夹在中间。
- 之前几张缩略截图"看不见线"是假象：加日志实测 `中缝线 左 w=3 h=1555 vis=0`、`中缝线 右 w=3 h=1555 vis=0` —— 3 设备像素的实蓝线确实画出来了，只是整屏缩到 1280 后被压成 1.3px，JPEG 一压就糊。
- 结论：**判断"细线有没有画出来"必须看原分辨率裁剪图或实测宽高，不能看整屏缩略图**；本次原分辨率裁剪图上两条蓝线从标题栏一直贯穿到底，命令条正夹在中间，左右归属一眼可分。

---

# 2026-12-30 01:40 文件互传：复制/移动加进度（百分比 + 已完成）

## 1. 需求
用户："复制和移动过程加一个进度，10%，完成操作，就是 已完成。"

## 2. 做法
- 新增 `Tx(label, total)`：一次搬运的进度对象，`done` 是已传字节，`total` 是搬之前算出的总字节。
- 总量怎么算：
  - 单文件：直接用 `Item.size`（手机端 list 就带 size）；
  - **本地目录**：`localBytes()` 本地遍历求和，几乎无成本；
  - **手机目录**：`remoteBytes()` 递归 list，给 3 秒预算，超时或算不出来就 `total=0` —— 界面退化只显示"已传多少"，不显示百分比。宁可没有百分比，也不要卡在 0% 或先虚高到 100%。
- 刷新节流 `txTick()`：只按**整数百分比变化**写状态栏，同一百分比 100ms 内不重复写。64KB 一块的推送每秒回几百次回调，不节流会把主线程刷爆。
- 界面文案：`正在复制 文件名 37%（56.3 MB / 150.0 MB）` → 完成后 `已完成：文件名`（3 秒后回到常规左右路径显示）。
- 接入点：`copyFile` / `copyTree`（本地复制按块累加）、`FileClient.push` / `fetch` 的 progress 回调（每文件取 `base = tx.done`，回调里 `txTick(tx, base + d)`）、`pushTree` / `pullTree` 逐文件聚合。手机内部改名（move）不走字节，瞬间完成，不显示进度。

## 3. 真机实测（部分成立）
- 150MB 本地文件 → 手机，日志：`搬运 复制 源=/storage/emulated/0/astest/as_progress_test.bin → 目标栏=手机 dir=/storage/emulated/0`，随后 `搬运失败 as_progress_test.bin 已传=5242880 总=157286400`。
  - 说明 **进度累计与总量计算都是对的**（5MB / 150MB）；
  - 失败点不在进度：手机端 `FileHost` 日志里根本没有收到 `PUT`，链路上前几个块之后就被 `Connection reset`。属于既有的"大流量一传就断"问题，与本次进度改动无关。
- 顺带确认：手机 `/storage/emulated/0/Android/data` 在 FileHost 里返回 **0 条**（`LIST 拒绝：…/Android/data`），这是系统对 data 目录的限制，不是 bug；`MANAGE_EXTERNAL_STORAGE` 手机端已是 `allow`，所以公共目录写权限本身没问题。

## 4. 待修（本轮新增记录）
- **G1 大流量传输被 reset**：推送 150MB 时手机端还没收到 PUT，TCP 就被对端 reset。怀疑手机端读循环处理 chunk 时阻塞（写文件在同一条线程），导致接收窗口耗尽/超时。下一步：把 FileHost 的文件写入挪到独立线程 + 队列，读循环只入队。
- 进度 UI 只在状态栏一行文字，窗口很窄时会被 ellipsize；如果之后要做成"进度条"，得在标题栏下面加一条 `ProgressBar`。

---

# 2026-12-30 02:20 文件互传：进度条挪到窗口正中 + 传输中锁住页面（超时才放开）

## 1. 需求（用户两条原话）
- "修吧，没有完成就不能跳到其他页面，超时才跳。"
- "进度条放在文件互传窗口中间。"

## 2. 做法

### 2.1 进度条：窗口正中一张卡片
- `activity_file_manager.xml` 的根从 `LinearLayout` 改成两层：外层 `FrameLayout`（`tx_panel` 就挂在这一层）→ 里层 `LinearLayout`（`id=fm_card`，原来那一整块）。
- 新卡片 `tx_panel`：居中、左右 30dp、`bg_tx_panel`（白底 18dp 圆角 + 2dp 主色描边），里面三行：`tx_title`（"正在复制 X"）、`tx_bar`（`progressBarStyleHorizontal`，6dp 高，主色）、`tx_text`（"37%（56.3 MB / 150.0 MB）"）。
- `showTxPanel(label)` / `hideTxPanel(ok, reason)`：开始弹卡片、成功把进度拉满写"已完成"、失败写"失败：只到 X / Y，链路断开或超时"，卡片收起留 900ms（成功）/1600ms（失败）。
- `txTick()` 里同步刷 `status`、`txTitle`、`txText`、`txBar.progress` —— 状态栏那行仍保留（窗口窄时它是备份读数）。

### 2.2 锁页：`busy` 闸门 + 触摸围栏
- 闸门（`busy=true` 时一律拒绝并 toast"正在传输，先等这一趟完成（或超时）"）：
  - `btn_close` / `btn_back` → 新函数 `closeWindow()`；`btn_min` → 新函数 `minimizeNow()`；`back()` 也走 `closeWindow()`；
  - 列表单击 / 长按（`onItemClickListener` / `onItemLongClickListener` 开头）；
  - `open(pane, path)` 导航入口（上级、面包屑、目录进入全走它）→ 日志记 `搬运中忽略导航 → 路径`；
  - 中缝除"复制/移动"外的全部按钮（上级/刷新/新建/重命名/删除）；
  - 标题栏拖动（`setupDrag` 的 ACTION_DOWN）。
- 触摸围栏 `fence(on)`：传输时把窗口宽高临时改成 `MATCH_PARENT`、x/y 归 0，再把 `fm_card` 用新建的 `FrameLayout.LayoutParams(winW, winH)` 按原坐标摆回去 —— 于是"窗口之内、卡片之外"那一圈空白由这个窗口自己消费，事件到不了桌面和别的 App。结束时恢复 `winW×winH` 与原坐标。
- 竞态：`txToken` 代次号，`hideTxPanel` 的延迟任务只对"自己那一趟"生效，防止旧收尾把新一趟的卡片关掉/把刚上的围栏解掉。

## 3. 真机实测

### 3.1 成立
- 01:5x 平板 ← 手机 60MB（`/storage/emulated/0/0astest/0astest.bin`）复制到平板根：卡片出现在窗口正中，读数 `1%（13.8 MB / 1.35 GB）`（那次是大 APK）→ `4%（55.3 MB / 1.35 GB）` → `12%（7.6 MB / 60.0 MB）`，日志 `搬运完成 已传=62914560 总=62914560` → `进度卡片收回 ok=true` → `触摸围栏关：窗口 714x1709 回到 (21,97)`。
- 传输中点"关闭"：窗口不关、toast"正在传输，等这一趟完成（或超时）再关"，日志无 `已关闭`。

### 3.2 第一次失败并已修
- 01:56 实测：只摘掉 `FLAG_NOT_TOUCH_MODAL` **锁不住** —— 传输中点窗外桌面"设置"的位置，直接点开了首页"投屏"卡片（走神时以为是桌面，其实是 HomeActivity 的卡片）。overlay 是 `NOT_FOCUSABLE`，摘了这个 flag 窗外事件照样漏下去。→ 改成整窗铺满全屏的 `fence`。
- 围栏第一版：`layoutCard` 从旧 `layoutParams` 上改 width，结果卡片被拉成整屏（进度条变成贯穿全屏的长条）。→ 改成新建 `FrameLayout.LayoutParams(winW, winH)`，并写日志 `卡片重排 full=? WxH @(x,y)`。

### 3.3 顺带修的
- 中缝"刷新"原来只刷 `active` 栏，收窄那栏停在"未连接手机"就再也点不回来（01:52 实测点刷新毫无反应）。改成 `refreshActive()` 两栏都重载，日志 `刷新两栏`。

## 4. 本轮新发现（未修，下一轮）

### G2 重配对后热点名字对不上，平板长期 ENETUNREACH
- 现象：手机热点 `AS224851`（`dumpsys wifi` 确认），热口令在 prefs 里是 `ASca6668…`；平板 `cmd wifi connect-network` 依次试 `AS7edbef / AS002b3e / AS263bed`，全部失败，wifi 侧 `Wifi is not connected`，链路日志刷 `ENETUNREACH`。
- 两端时钟一致（epoch 完全相同、场次都是 999），`androidshare_pair.xml` 里的 `pairKey` 字符串也一致，用 Python 复算 `SHA256(key+"androidshare/ssid/v2/999")` 得 `AS08bb1c`，与手机实际 `AS224851` 不符 —— **说明手机起热点用的 key 不是 prefs 里那条 pairKey**（可能是配对前那份，或另一处存储）。
- 同时复现旧注释里那个坑：系统把热点判成"差网络"后自动切回家用路由器 `HUAWEI-XN7NWR_HiLink`（平板拿到 192.168.3.130），App 看护又把它抢回来，来回拉锯。
- 下一步：把"起热点用的 key/场次"和"平板候选用的 key/场次"打日志对齐，别只比 prefs；并让 ACCEPT 包直接带 `ssid + pass` 下发，平板不再自己派生（最稳）。

## 5. 未验证
- 围栏修复版（新建 `FrameLayout.LayoutParams`）只编译通过、已装平板，**没能在修好 G2 之前再截到一次传输中的图**；上一版已证"围栏开/关"逻辑与坐标正确，只差卡片宽度这一处。

---

# 2026-12-30 02:50 补记：修复"看护把 Wi-Fi 从别的网络抢走"

## 1. Bug
- 现象：平板明明连在家用路由器上、链路也能连手机，界面却"连一下断一下"。
- 原因：`SoftApClient.isConnected()` 原来是"当前 SSID 不在热点候选里就返回 false"，于是看护每 15 秒发一次 `cmd wifi connect-network ASxxxx`，把 Wi-Fi 从家用路由器上抢下来去找一个不存在（名字对不上）的热点；抢一次链路断一次，`ENETUNREACH` 就是这么刷出来的。
- 修复：`isConnected()` 开头加 `if (AppState.connected) return true` —— 链路已经通了就认"已连接"，不再动 Wi-Fi。

## 2. 调试中顺带查清的事
- 平板 `androidshare.xml` 里的 `host` 会被 App 自己改写：一旦链路用某个地址连过一次，`startLink()` 就把 `s.host = host` 落盘。这次调试里手工写进去的 `192.168.3.108` 被改成了 `192.168.3.1`（家用路由器的网关），于是重连一直打网关的 7303 —— 说明"host 落地"没有区分"热点网段的目标"和"随手抓到的地址"，G2 修的时候要一起收。
- 结论不变：G2（热点名/口令对不上）仍是"重装后连不上"的第一因，本轮没动。

## 3. 状态
- 已编译、已装平板。
- 因 G2 未修，围栏修复版仍差一次真机传输截图；其它三项（卡片居中、百分比递增、未完成不许关窗）在上一版已实测成立。

---

# 2026-12-30 03:00 补记：ALsim 四条 + 状态栏图标第三版（overlay 小窗）

## 1. 功能：ALsim（手机那张卡在平板上用）

| 子功能 | 怎么实现的 |
| --- | --- |
| 状态栏 AL-sim 信号 | `StatusIconWindow`：`TYPE_APPLICATION_OVERLAY` 的 64dp×状态栏高小窗，白胶囊 + 「AL-sim」+ 4 根柱，`Gravity.TOP or END`、右偏移 148dp，正好落在蓝牙图标左边；`FLAG_NOT_TOUCHABLE` 不挡状态栏点击；level<0（未连）直接 remove |
| 原生拨号器多一个 ALsim 键 | LSPosed 模块 `MainHook` 挂 `Activity.onResume`，按类名含 `contacts|dialer` 分流，锚点 `dial_btn_panel`（绿键）左侧 addView；按钮宽 84dp、文字只写「ALsim」、居中、13sp 粗体、主色圆角块 |
| 原生短信多一个 ALsim 发送 | 同一模块，类名含 `Conversation`，锚点 `send_btn_layout`，按钮宽 88dp；收件人靠反射 `mConversation.getRecipients()` |
| 通话手机端静音、平板端出声 | `CallAudioTap.muteLocal()`：先 `setStreamVolume(0)`，若系统把音量夹回 1 再 `adjustStreamVolume(STREAM_VOICE_CALL, ADJUST_MUTE, 0)`；恢复走 `ADJUST_UNMUTE` + 还原原音量 |
| 连上即显示「网络共享 · 已连接」 | `AppState.connected` 一置位就刷文案，不等业务通道 |

## 2. Bug：状态栏图标这一格，连翻三次

| Bug 效果 | Bug 原因 | 修复部分 |
| --- | --- | --- |
| 往状态栏加图标后，SystemUI 秒崩，LSPosed 连崩三次进安全模式，所有模块失效 | 把自绘 View `addView` 进 `StatusIconContainer`，ColorOS 的 StatusBar 根是 Compose 树，`AbstractComposeView.onMeasure → RootMeasurePolicy.measure` 阶段被外部子 View 打乱直接抛异常 | 这条注入路径整段关掉：`hookStatusBar` 开头判断 `/data/local/tmp/as_sysui_on` 存在才挂，默认不碰 SystemUI |
| 改用通知 smallIcon，状态栏里什么都没有（连 icon id 都确认是新资源了） | 两个原因叠加：① channel `IMPORTANCE_LOW` 的通知在 Android 15+ 不进状态栏；② 同 id 的 channel 删了再建，系统当"恢复原设置"，重要度还是 LOW | 换新 channel id `androidshare_link_v2` + `IMPORTANCE_DEFAULT`（`setSound(null)`、无振动，不响不弹）；`dumpsys notification` 已见 `importance=3` |
| 通知图标提上去了，ColorOS 的状态栏仍然不给这一格 | ColorOS 对前台服务/静默通知的状态栏图标有自己的策略，不受 `icon_blacklist` 控制；且 AOSP 的通知图标在左边，与"放蓝牙前面"的诉求天然冲突 | 彻底改道：`StatusIconWindow` 自己开 overlay 小窗贴在状态栏右侧，不进 SystemUI 进程，位置/颜色/格数全可控 |
| 小窗第一次挂不上：`Can't create handler inside thread ... Looper.prepare()` | 信号回调跑在链路线程 `as-conn-r`，`WindowManager.addView` 需要 Looper | `StatusIconWindow` 内部统一 `Handler(Looper.getMainLooper()).post { }`，update/hide 全部切主线程 |
| AL-sim 图标在未连接时还残留 | 断链只清了文件，没清窗口 | `stopAll()` 里 `StatusIconWindow.hide()`；`onDisconnected` 保留图标（重连那 1 秒不闪） |

## 3. 状态栏当前效果（已截图）
- `tmp_screens/y5.png`：桌面状态栏右侧，蓝牙左边一枚白胶囊「AL-sim ▮▮▮▮」，4 格全亮（手机报 level=4 / -61dBm）。
- 未连接时（`y8.png`）状态栏没有这枚图标 —— 符合"未连接不显示"。

## 4. 仍然没解决的（下一轮）
- G2 热点名/口令两端派生不一致，重装后要等自动重连或手工"建立连接"。
- 链路会 30 秒"心跳判死"（手机端日志 `30183ms 无入站帧`），断一次状态栏图标就闪一下；等 G2/心跳一起收。
- ALsim 短信端到端未验：收件人反射取不到会 toast，需要用真会话测一次。

## 5. 补：为什么状态栏图标老是空的（连上但没格）
- 现象：链路明明"会话认证通过"，状态栏那枚 AL-sim 还是不出现；`as.log` 里只有 `已连接`，没有 `ALsim 信号`。
- 原因：手机侧只在"新平板接入"时 `pushAll()` 一次，而平板是自己重连的一方，手机往往不把它当新接入；就算推了，推的时刻常早于会话可用，帧被丢掉。左右都不补，平板就一直没格数。
- 修复：
  1. 平板 `onAuthenticated` 里主动发 `OP_SYNC`（`CshrFrame.RIL_REQ` + `ShareMsg.encodeSync`），隔 1.5 秒重试 3 次，日志 `拉取状态 SYNC 第 N 次 → true/false`；手机侧 `OP_SYNC` 分支本来就会把 SIM/信号/通话状态整包回推。
  2. 手机 `PhoneTelephony` 加 20 秒 `signalTicker`：`start()` 后 3 秒起，每 20 秒 `pushSignal()`；`stop()` 里 `removeCallbacks`。这样最迟 20 秒一定能拿到格数，不怕一次性推送丢帧。
- 实测：03:00 之后 `as.log` 每 20 秒一条 `ALsim 信号 level=4 -61dBm`，状态栏胶囊稳定亮 4 格。

---

# 2026-12-30 03:10 补记：拨号盘 ALsim 键挪进「绿键那一排」

## 1. Bug
- 现象：拨号盘上 ALsim 键飘到绿键**右下方**，压住底部"通话 / 联系人"标签（用户 03:05 截图）。
- 原因：按钮是 `addView` 到 `DecorView`（FrameLayout），用 `anchor.getLocationInWindow()` 算的绝对坐标摆的；拨号盘布局一稳（窗口 inset 变化、键盘区高度重算），绝对坐标就对不上，Flutter/Compose 那层的行高变化直接把它挤到下一屏位置。

## 2. 修复
- `injectOnce()` 的拨号分支改成：先看锚点 `dial_btn_panel` 的父容器，如果是**横向 LinearLayout**，就用 `LinearLayout.LayoutParams(w, MATCH_PARENT)` + 8dp 左右外边距，`indexOfChild(anchor)` 插到绿键**前面**，和绿键同一排、同高。
- 父容器不是横向排（有的 ROM 用 FrameLayout/ConstraintLayout 叠）时才退回原来的绝对坐标兜底。
- 顺带把 `findByTag()` 改成**递归**查找：按钮已经不在 DecorView 直接子级里，只查一层会认不出，反复注入就会叠出好几个 ALsim。

## 3. 实测
- 03:08 截图：底部一排 = 「六点」菜单 · **ALsim**（主色块）· 绿键 · 退格，ALsim 紧贴绿键左侧、与绿键等高，不再压标签。
- 状态栏右上角 AL-sim 胶囊同时正常（4 格）。

---

## 2026-12-30 03:35 通知收敛（一条）+ 锁屏隐藏 + AL-sim 跟随蓝牙

### 通知：安卓互联只留一条
- 功能现状（改前）：通信共享、网络共享、热点、链路各发一条通知（7303 / 7401 / 7305 / 7306），正文塞「ALsim 信号 ▁▂▃」「已接入热点 10.94.52.55」「SSID」这些。
- 实现（改后）：新增 `NotifHub`：固定 id **7300**、channel `androidshare_status`、标题恒为「安卓互联」，正文只有四句——手机连上「已连接 · 平板已接入」、平板连上「已连接 · 手机在线」、手机等「等待平板接入」、平板等「正在连接手机」。`LinkService`、`LinkServerService`、`net/SoftApClient`、`net/SoftApHostService` 全部改走它；AL-sim 信号不再进通知，只留在状态栏胶囊上。
- 坑：同 id 的 channel 删掉重建，系统会当成「恢复原来的设置」，重要度改不动，必须换新 id。

### 锁屏
- `NotifHub` 的 channel 与每条通知都设 `lockscreenVisibility / visibility = SECRET`，锁屏上完全不出现（dumpsys 里 `vis=SECRET`）。

### AL-sim 图标跟随蓝牙（不再是死坐标）
- 旧问题：x 写死 `RIGHT_OFFSET_DP=148`，蓝牙一开、网速图标一冒出来就压上去，用户原话「太死板，不会跟着蓝牙的图标移动」。
- 实现：**SystemUI 侧只读坐标，绝不 addView**。`MainHook` 起两条入口——`PhoneStatusBarView.onAttachedToWindow` 后每 0.7s 轮询，以及 `StatusBarIconView.onLayout`（图标增减时立刻触发）；扫右侧 `statusIcons` 容器，优先取蓝牙那枚（contentDescription 含「蓝牙/bluetooth」），找不到就取整排最左一枚，算出「离屏幕右边多少 px」，变化超过 1dp 才发广播 `com.androidshare.action.ALSIM_ANCHOR`（`setPackage` 指定包名）。
- App 侧：`StatusIconWindow` 注册该广播，收到就 `updateViewLayout` 挪 overlay。实测蓝牙开→贴在蓝牙左侧，蓝牙关→自动补到定位图标左侧。

### 本轮已修复 Bug

| Bug 效果 | Bug 原因 | 修复部分 |
| --- | --- | --- |
| 状态栏出现「AL- AL- AL-sim」多重影，且越连越叠 | `apply()` 里写的是 `val b = badge ?: Badge(c).also{ addView }`，新建的 View 加进窗口后**从没写回 badge**，于是每次信号刷新都 addView 一枚新的 | `StatusIconWindow.apply()` 显式 `badge = v`；`hideNow()` 改成只 `visibility = GONE`、不再 `removeView`（ColorOS 上 remove 偶发失败，会再叠一枚） |
| 图标死板，蓝牙出现时重叠 / 消失时空一块 | 位置是常量 148dp | SystemUI 锚点广播 + `updateViewLayout`，双向跟随 |
| 通知栏「安卓互联」下面挂三四条，正文全是信号格/IP/SSID | 每个 Service 各建 channel、各发通知 | 统一 `NotifHub`，id 7300、一条、正文四句 |
| 锁屏上也显示这些通知 | 没设可见性 | `VISIBILITY_SECRET`（channel + 通知都设） |
| （历史）往状态栏布局 addView 把 SystemUI 崩进 LSPosed 安全模式 | 状态栏是 Compose 渲染，插入 View 会炸 measure | 已彻底删除 `attachStatusOld`（整个方法），只保留「读坐标 + 发广播」 |

### 验收（2026-12-30 03:3x）
- 平板与手机 `dumpsys notification` 均只剩 `id=7300`（另有一条 `id=0` 是系统的分组摘要，不是我们的），手机端 `vis=SECRET`。
- 平板截图：蓝牙开 → AL-sim 紧贴蓝牙左侧；蓝牙关 → 紧贴定位图标左侧；全程只有一枚。

### 补修：通知文案必须跟真实会话一致
- 症状：两端明明已连（日志「会话认证通过，通道可用」），通知栏却一直写「正在连接手机 / 等待平板接入」。
- 原因：`SoftApClient` 每 30 秒按「本服务有没有拿到热点 IP」重发一次状态文案，走家用 Wi-Fi 时它拿不到 IP，就把已经连上的状态刷回未连接；手机端 `LinkServerService` 只写一次开场白，平板接入后没人更新。
- 修复：状态文案只由真实会话驱动——`SoftApClient` 循环、`SoftApHostService` 热点就绪时都不再写通知；`LinkServerService.onClientConnected` 写「已连接 · 平板已接入」、`onClientDisconnected` 按 `AppState.connected` 回落；平板侧仍由 `LinkService.onAuthenticated / onDisconnected` 写。
- 验收：平板 `android.text=已连接 · 手机在线`，手机 `android.text=已连接 · 平板已接入`。

### 删掉 App 自带的拨号器与短信界面（2026-12-30 03:5x）
- 用户要求：ALsim 已经在系统自带拨号器/短信里有了入口，App 里那套自己画的拨号盘、会话列表就是多造的一层，删掉。
- 删除清单：
  - 代码：`home/dialer/DialerActivity.kt`、`home/sms/SmsActivity.kt`、`home/sms/SmsThreadActivity.kt`
  - Manifest：三个 `<activity>` + `.DialerEntry` / `.SmsEntry` 两个 alias，以及为申请「默认电话/默认短信角色」而写的 DIAL / SENDTO / RESPOND_VIA_MESSAGE intent-filter
  - HomeActivity：删 `openDialer()` / `openSms()`、`onActivityResult` 里的 REQ_DIALER / REQ_SMS 分支与两个 import
- 行为改为：首页点「通信共享」→ `Intent(ACTION_DIAL)` 直接进**系统拨号器**，ALsim 键就在那排（实测前台 `com.android.contacts/DialtactsActivityAlias`，底部「ALsim · 绿键 · 退格」齐全）。
- 保留：`InCallActivity`（来电/通话中界面仍要它）、`SmsReceiver/MmsReceiver/SmsStore`（短信仍收进本地库，暂时没有界面读）。
- 副作用：不再申请默认电话 / 默认短信角色，装完不会再把系统电话或短信抢过去。

### 2026-12-30 04:05 能拨号的地方都加 ALsim（详情页第三栏 / 通话记录一列对齐）+ 短信 ALsim 挪进输入框那一排、短号取号

| Bug 效果 | Bug 原因 | 修复部分 |
| --- | --- | --- |
| 联系人详情页、通话记录每一行都没有 ALsim，只有拨号盘有 | 注入只认单一锚点 `dial_btn_panel`，其它界面根本不命中 | `MainHook.injectExtras()`：详情页插进 `detail_header_bottom_layout` 第三栏（weight=1，拨号 / ALsim / 短信 三等分）；通话记录每一行插进 `primary_action_view` |
| ALsim 随「03:56」「昨天」的文本宽窄左右浮动，一行一个位置，看着不齐（用户原话：加了要对齐一点） | 用 `START_OF(call_time)` 贴着时间摆，时间宽度是内容决定的 | 改成按行右端预留宽度反算固定左边距（行右留白 + i 图标 + 时间 + 8dp + 58dp），实测四行 ALsim 全是 `[568..691]`，左边缘同一像素 |
| 过一会儿再切到「通话记录」tab 就不注入（要重开拨号器才回来） | onResume 后只轮询 30 秒 60 次，之后彻底停 | 新增 `watchLayout()`，给 DecorView 挂 `OnGlobalLayoutListener`，每次布局（切 tab、滚动、点开联系人）都补一次，已注入的按 tag 跳过 |
| 短信会话页的 ALsim 飘在输入框上方，和发送键不同排 | 旧逻辑要求锚点父容器是横向 LinearLayout 且权重相同，`send_btn_layout` 不满足，走 DecorView 绝对坐标兜底 | 新增 `injectSmsBtn()`：插进 `message_compose_view_container`，位置在 `send_pan_layout` 之前，高度取发送键实测高度（85px），宽 70dp |
| 短信点 ALsim 报「没取到会话号码，请用原生发送」 | 取号只认 11 位手机号正则；ColorOS 会话标题区第二行写的是「10086」这种 5 位短号，且 `mConversation` 反射拿不到（会话在 Fragment 里） | `numberFromUi` 第二轮改成「整段去掉空格/横线后全是数字、长度 5–20」，时间（03:59）、日期（2026/12/30）、电量（88%）都不会误命中 |

实测（平板 HA2245SK，2944×1840 / 2.125）：

- 通话记录行：`primary_action_view` 4 行，ALsim 全部 `[568,462][690,539]` 一列；`call_time` 右边缘统一 782，`secondary_action_icon` 782–859，互不重叠。
- 联系人详情：`layout_call [988..1584]` / ALsim `[1612..2208]` / `layout_sms [2236..2833]`，三者高度都是 119px（56dp），等宽。
- 短信会话：附件 `[801..903]` / 输入框 `[903..2641]` / ALsim `[2650..2799]` / 发送键 `[2825..2910]`，同一排、同高 85px。

待验收：短信端到端发送需要两端链路在线，当前平板在 `192.168.249.254` 网段、连不上手机 `10.85.9.109:7303`，日志里「第 12 次重连」，所以本轮只验到按钮与取号逻辑，没有真发出去。

### 2026-12-30 18:4x 投屏改走 scrcpy-server（换机后从平板包恢复 + 重新编译验收）

**背景**：投屏在旧机（`H:\ai\AI\androidshare`）已经换成 scrcpy-server 方案并装到平板验证过，
但那三个提交（`c9b544f` / `68fa3b8` / `9e4e463`）推送时 token 失效，远端从来没有。
换电脑后新机 `F:\YX\AI\androidshare` 只有远端 `eba6c8b`——**没有一行 scrcpy 代码**，
所以按平板已装的 `base.apk`（7,812,828 B / md5 `699567f0…` / 12-30 08:28 装的）反向恢复。

**怎么恢复的（可复现）**

1. `git fetch` 后 `git merge --ff-only origin/master` 快进到 `eba6c8b`（换机前的未提交改动已 `stash -u` 存着）。
2. 平板 `su -c cp` 出 `base.apk` → `adb pull`，`unzip` 拿 `assets/scrcpy-server.jar`
   （734,678 B / SHA256 `24C077CB…7E56`，与旧机记录一致，是官方 v5.2，可逐字节还原）。
3. 解出 13 个 dex，按类名/UTF-8 字符串确认平板包里是 `ScrcpyCapture`/`ScrcpyControl`/`ScrcpyInput`
   以及「控制通道」「RESET_VIDEO」「帧统计」「解码统计」「自动重启」——确认平板跑的就是 `9e4e463` 那版。
4. Kotlin 源码不可反编译复用，按已知协议与类职责重写，并把 jar 放回 `phone/app/src/main/assets/`、
   `.gitignore` 加 `!phone/app/src/main/assets/scrcpy-server.jar` 例外。

**改了什么**

| 位置 | 内容 |
| --- | --- |
| `phone/.../ScrcpyCapture.kt` | 释放 jar（大小一致跳过）→ 一次 su 里 `stat -c %s` 比对后 cp；abstract socket `scrcpy_<scid>` 方式A（App 监听、server 反连）不成改方式B（server 监听、App 连）；H.264 流解析（session/media、config/key、pts）；失败退避重启（≤6 次，800ms×n ≤3s）；每 2 秒打真实出帧率/码率 |
| `phone/.../ScrcpyControl.kt` | 大端控制消息：`INJECT_TOUCH_EVENT`(2) / `INJECT_KEYCODE`(0) / `RESET_VIDEO`(17) |
| `phone/.../ScrcpyInput.kt` | 平板回流事件 → scrcpy 触摸/按键（DOWN/MOVE/UP 实时发，不再"抬手后回放"） |
| `phone/.../ScreenCaptureService.kt` | 去掉 MediaProjection/VirtualDisplay/自研 MediaCodec 采集，改起 `ScrcpyCapture`；`KEYFRAME_REQ` → `requestKeyFrame()`（发 RESET_VIDEO，节流 800ms）；`INPUT` → 控制通道，没通退回 `InputInject` |
| `phone/AndroidManifest.xml` | `FOREGROUND_SERVICE_MEDIA_PROJECTION` → `FOREGROUND_SERVICE_SPECIAL_USE`；service `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE=screen_capture_scrcpy` |
| `app/home/HomeActivity.kt` | 点投屏不再弹录屏授权，直接起服务（删 `REQ_CAPTURE` 分支与 `MediaProjectionManager`） |
| `app/display-recv/MirrorService.kt` | 日志改走 `CshrLog` 落 as.log；出画面后每 2 秒打「解码统计（2s）：进/丢/出 → fps」 |
| `core/.../TextureShareView.kt` | 加 `decoderStats()`（进=完整帧到达，丢=没解码器，出=真喂进解码器） |
| `core/.../CshrLog.kt` | 加 `d()`（细节日志也落盘，真机 logcat 读不出来） |

**本轮实测**

- `gradlew :app:home:assembleDebug --offline` 成功（3m38s），产物 7,372,516 B（18:35:31）。
- 平板 `HA2245SK` `install -r` 成功，`base.apk` 时间 18:35:49、大小一致；起 `HomeActivity` 无 FATAL。
- 已提交并推送：`b00afa0`（`eba6c8b..b00afa0 master -> master`），远端 master 现在与平板运行版同级。

**未验证（要接手机才能验）**

- 手机端采集/控制整条链路本轮没上机（`<手机序列号>` 不在 adb 列表，USB 未接）。
  恢复出来的 scrcpy 代码是**按协议重写**的，不是原文件字节级还原：`ScrcpyCapture` 的建链/解析/重启
  逻辑比旧机版本更要"新写"，首次上机必须重点验：能不能出画面、拖动是否跟手、旋转后是否自动出新 IDR。
- 平板侧旧的 6,670,147 B 包（12-29 14:06，MediaProjection 版）已不在本机产物目录。

### 2026-12-30 19:0x 投屏窗尺寸：严格按手机比例 + 整窗不出平板屏幕（真机验收）

**用户报的现象**：投屏区大小会"大于手机屏幕尺寸"——实际是窗口高度按 `uh - 标题 - 按键 - 6dp` 算，但默认 y 还从 72dp 开始，
`y + winH` 直接压到导航栏/屏幕底（实测 1840 的屏、窗口 1675 高、y=153 → 底边 1828，超出可用区约 140px，底边按键被裁）。

**改法**

| 位置 | 改动 |
| --- | --- |
| `MirrorService.panelDims()` | 上限改成「屏幕可用高 − 上下各 8dp − 标题栏 − 按键条」；竖屏先按高度封顶、宽度等比，横屏先按宽度封顶、高度等比；越界再按严的一侧缩一次，**比例恒等于手机画面**；去掉会破坏比例的 `bodyW/bodyH` 最小值夹取 |
| `MirrorService.buildPanel()` | 窗口 y 默认垂直居中 `((uh - winH) / 2)`，不再从 72dp 起 |
| `MirrorService.dragBy()` / `fitToAspect()` | 拖动与重算都把 y 夹在 `[8dp, uh - 高 - 8dp]`，任何时候整窗都在屏幕里 |
| `core/TextureShareView` | 新增 `applyAspect()`：按 `config` 尺寸算中心缩放 kx/ky，比例一致时等价 identity（不动画面），不一致时等比缩到中间，绝不拉伸（**注意**：`setTransform` 是作用在"已铺满 View"之上的，不能用 `setScale(vw/bw, vh/bh)` 直接套，那样会把画面缩到六成） |

**真机验收（平板 HA2245SK 2944×1840 / 手机 NX809J 1216×2688，同一热点 10.57.86.x）**

- 手机竖屏：scrcpy 会话 868×1920 → `窗口按画面重算 704×1687`，画面区 696×1538（比例 0.4525 vs 手机 0.4521，取整误差 0.09%）；
  `dumpsys window` 实测 `mAttrs={(686,17)(704x1687)}`，686+704=1390 < 2944、17+1687=1704 < 1840 → **整窗完整在屏内**，底部三键可见。
- 手机横屏（`user_rotation 1`）：会话 1920×868 → `窗口按画面重算 1928×1016`，1:1 原像素不放大（1920 < 平板宽 2944），完整可见。
- 触摸：投屏窗内 `input tap` 命中手机桌面图标（打开豆包），说明 scrcpy 控制通道坐标映射正常；虚拟返回键日志 `虚拟按键 4 发送成功`。
- 解码统计每 2 秒一行，实测 12~26 fps（画面静止时 0，scrcpy 只在变化时出帧，属正常）。
- 旋转回竖屏后画面会停一会才恢复：静态画面下编码器不出帧、新解码器要等下一次画面变化才拿到 IDR（现有逻辑靠 KEYFRAME_REQ，但手机静止时无帧可出）。已记为待改进，非本轮 bug。

**装机**：平板 19:0x installed（7,488,764 B 那版 + 本轮 27s 编译版）；手机端未动（仍 13:06 那版，含 scrcpy）。

### 2026-12-30 19:2x 配对/重连流程梳理 + 蓝牙配对五处硬伤修复（部分真机验收）

**用户诉求**：重新梳理配对与再次连接的过程，找出为什么"配对慢、还可能不成功"。

**梳理结论（时序 + 已实测的耗时点）**

| 阶段 | 现状 | 实测/估算 |
| --- | --- | --- |
| 配对·发现 | 扫描方 `scan(6000)`，广播方开 beacon | 实测广播方 LOW_LATENCY，首秒就进列表 → 固定 6s 纯等 |
| 配对·GATT | `openClientChannel` → 连上 → 服务发现 → 订阅 CCCD | 实测 connectGatt→MTU 517→服务发现 **1.5s**（修复后） |
| 配对·握手 | HELLO/HELLO/CONFIRM/OK 四包 | 修复前按 20B/片 ≈ 11 片 × 每片等 400ms，一个包 >4s |
| 建连·请示 | `request` → `scanBlocking(5000)` → 每台 `tryOne` 等 60s | 固定 5s 扫描是纯等 |
| 建连·同意 | 应答方 `awaitApIp(12000)` 才开始回 ACCEPT | 用户点"同意"后最多 12s 无响应 |
| 建连·接热点 | 平板 `connect-network` 后盲等 6000ms | 连上也要白等满 6s |
| 重连 | `CshrLink` 退避 1/2/4/8/16/30s ±25% | 首连立即，正常 |

**本轮改掉的东西**

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `ble/BlePair.openConsentHost` | closer 里清的槽从 `hostLink` 改成 `consentLink` | **真 bug**：授权待命每收一次 REQ 就 close 一次通道 → 把配对通道摘掉 → 对端配对报文全部"配对通道没开，丢弃"，配对永久停在"正在交换密钥…"（此前真机日志已见） |
| `ble/BlePair.openHostChannel` | closer 不再 `stopBeacon()`；只摘自己那一槽 | 配对通道收尾时不再把共用广播撤掉（撤了授权待命和下一次建连都不可寻址） |
| `ble/BlePair.stopBeacon` | 同时清 `hostLink/consentLink/lastPeer` | 避免 route() 把包投进没人读的死队列 |
| `ble/BlePair` 客户端 | 连上即 `requestMtu(517)` + 1.2s 兜底服务发现；`onMtuChanged` 走 `ensureDiscover`（只放行一次） | 消除 20B 分片串行；**真机实测 `client MTU=517 status=0`** |
| `ble/BlePair` 服务端 | 新增 `onMtuChanged` 回写 `lastMtu` | 主机侧回包不再永远按 20B 切 |
| `ble/BlePair.writePeer` | 写成功后不再 sleep 400ms（只给 60ms 排队），失败才退避 120ms | 配对握手传输从数秒降到毫秒级 |
| `ble/BlePair.openClientChannel` | `onOpen` 改为 `AtomicBoolean openOnce`，10s 超时判据也改用 opened | **真 bug**：CCCD 回调与 800ms 兜底会各放行一次 → 第二次 `newAgent()` 返回 null 把刚建好的通道 close → 握手还没发就"10s 超时"（本轮真机复现，日志 `CCCD 写回调 status=0` 之后 10s 报超时） |
| `ble/BlePair` 订阅段落 | `setCharacteristicNotification`/取 CCCD/写 CCCD 分步 try + 全部落日志；CCCD 写回调用 status 判定；`fail()` 也落日志 | 上一版整段一个 try，抛异常只有静默 fail，现场只剩"10s 超时" |
| `home/ConsentRunner` | `awaitApIp(12000)`→`1500`；两处 `sleep(400)` 删除；重挂待命 500ms→100ms；`scanBlocking(5000)`→`3000` | 点"同意"后不再最多 12s 无响应；建连少等 2s |
| `home/net/SoftApClient` | `connect-network` 后盲等 6s → 300ms 轮询、8s 封顶 | 连上的那一刻就往下走 |
| `home/HomeActivity` | 点「配对扫描」时先确保自己在广播（`openHostChannel(quiet)`）；`onPairClick` 不再 `stopServing()`；`SCAN_MS 6000→3500` | 两端都点"配对扫描"不再"两边都在扫、谁都不广播、互不可见"（此前真机两端日志都是"发现 0 台"） |

**真机验收（平板 HA2245SK）**

- `client MTU=517 status=0`、`订阅：setNotification=true writeCccd=true`、`CCCD 写回调 status=0` —— 三项全部走通。
- 扫描+广播并存可用：实测平板"点配对扫描"自动开广播后，3500ms 内发现手机（`扫描结束，发现 1 台`）。
- **未完成**：整段四包握手没有在"对端正在广播"的窗口里跑完（手机屏幕休眠后广播被系统压制，连续几次扫描 0 台）；配对码确认本来也需要人点，因此本轮只验到"通道就绪"。
- 手机端仍是 13:06 那版（签名不一致，`install -r` 报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`），**主机侧 `onMtuChanged` 与 closer 修复要等手机重装后才生效**。


## 2026-12-30 夜：断开协议、建连确认框、接热点即连链路

**断开（用户口径：热点消失即断开）**

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `ble/LinkConsent` | 新增 `PKT_BYE 0x26`；`PKT_PUSH` 由 `0x24` 改为 `0x25`（原值撞了 `PKT_STALE`）；新增 `PKT_RCV 0x27` | 协议补两条信令 |
| `ble/BlePair.route` | 授权报文由"逐个枚举 REQ/ACCEPT/REJECT"改为区间 `p.first in PKT_REQ..0x3F` | **真 bug**：`PKT_BYE` 不在枚举里 → 被当成配对包投给 `hostLink(=null)` → 日志"配对通道没开，丢弃"，平板永远收不到断开通知 |
| `home/ConsentRunner` | 读循环识别 `PKT_BYE` → `onPeerBye`；新增 `tellPeerStop()` 扫附近 3 台写 BYE | 谁能开热点谁才能关热点，平板只能请手机去关 |
| `home/net/SoftApHostService` | `onDestroy` 清 `apSsidInUse/apPassInUse` + `AppState.apUp=false` | 不然下次建连会把作废凭据报给平板 |
| `home/net/SoftApClient` | **先扫再连**：`apInScan(ssid)` 判对端热点在不在，连续 2 次扫不到直接判对方已断开、停 7303、`stopSelf` | 原来先把三个候选挨个 `connect-network` 试完再判，断开后要拖 40 秒 |

**建连确认框**

| 改动 | 原因 |
| --- | --- |
| 去掉验证码显示，只留"请求建立连接 / 同意后自动接入对方热点" | 用户 2026-12-30 定：两台都是自己的设备，对数字只会多等二十秒 |
| 确认框改成自绘 `Dialog` + 普通 `Button`，且**整块内容区都可点=同意** | 真机：系统对话框的按钮怎么点都没反应，而 `adb input tap` 同坐标能进 → ColorOS 按钮面板没接住触摸 |
| `Ask` 带 `expired/answered`，到点 `onExpire()` 主动关框 | 僵尸框：过期后框还在，点了只往关掉的链路写，看着像"卡死" |
| `PKT_RCV` 回执 + `CONFIRM_WAIT_MS 90s` | 发起方先等 20 秒拿回执，拿到就把窗口放到 90 秒；人慢一点也不至于框先退掉 |
| `toast()` 无 Looper 时 post 回主线程 | **崩溃修复**：`ensureChannel()` 挪到工作线程后它内部 toast → `Can't toast on a thread that has not called Looper.prepare()` 整进程被杀 |
| 已连接时收到 REQ 直接回 ACCEPT，不再弹框 | 对端重复发起时平板会多弹一个"第二张票"，人点它必然无效 |

**接热点 ≠ 连接完成**

| 改动 | 原因 |
| --- | --- |
| `rememberPeerAp` 不再弹"连不连这个热点"的二次确认，直接 `applyPeerAp` | 二次确认把人卡死在弹窗上，凭据本身没有需要判断的东西 |
| `applyPeerAp` 里 `settings.wantChannel = true` + 立刻 `startForegroundService(LinkService)` | **根因**：之前只起 `SoftApClient`，Wi-Fi 通了（平板 wlan0=10.57.86.106）但 `wantChannel` 还是上次断开留下的 false，前台补连一眼跳过 → 两端都显示"未连接" |

**真机验收（NX809J 手机 + HA2245SK 平板）**

- 4-1 全链路：`PKT_PUSH → 直接接入热点 ASxxxx → wlan0 拿 10.57.86.x → LinkService → 7303 → ALsim 信号 level=2`。
- 断开：手机点断开 → `已发 BYE` → 平板 `对端请求断开：撤接入` → 链路停、`as_alsim.signal` 删除、状态栏 AL-sim 撤掉。
- 确认框手指可点（拒绝/同意都验过），过期会自动收框。


## 2026-12-30 夜 2：串行 root 锁冻住输入、投屏/通信共享状态串台

**"点不动、锁屏解锁就好"的根因**

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `home/net/RootShell` | 主线程调用不再同步执行：检测到 `Looper.myLooper()==mainLooper` 就把命令丢给 `as-root-io` 单线程，立即返回该命令上次结果 | **真 bug**：UI 线程同步等 root，而看护线程持着同一把锁跑 `connect-network`（每条最多 4 秒 × 3 候选），主线程一排就超 5 秒，InputDispatcher 冻结整条输入流 |
| `home/net/RootShell` | 只读命令（`cmd wifi status`/`ip neigh`/`ip route`/`dumpsys`/`getprop`/`settings get`）1.5 秒缓存 | 三处轮询抢同一个会话，砍掉重复 su |
| `home/HomeActivity.disconnectAll` | `cmd wifi disconnect` 移到后台线程 | 原来在 UI 线程同步等 |
| `home/LinkService.waitForHost` | 轮询 1 秒 → 3 秒（前 60 轮） | 不再和看护线程抢锁 |
| `home/net/SoftApClient` | 网络建议只在凭据指纹变化时提交 | `refresh` 每 8 秒补起服务 = 每 8 秒重建建议表 |

证据：`kill -3` 主线程栈 `state=S` 停在 `Looper.pollOnce`（不是死循环，是在等锁）；改后 `dumpsys input` 为 `DispatchFrozen=false`、`PendingEvent=<none>`、焦点窗口 `HomeActivity`。

**投屏链路串改通信共享状态**

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `display-recv/MirrorService` | `onAuthenticated`/`onClientDisconnected` 改走 `AppState.attachLink()/detachLink()`，删掉直写 `connected`；补 `refHeld` | **真 bug**：平板关投屏时 7301 一断，把 7303 活链路的"已连接"一起清掉，首页跳"未连接" |
| `home/HomeActivity` | 对端拒绝时不再 `AppState.connected=false` | 拒绝的是这一次请求，不该判死已存在的链路 |

**平板关投屏、手机还在"正在发送"**

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `display-recv/MirrorService.stopAll` | `OP_CAST_STOP` 挪到 `server?.stop()` **之前**发，并记 `已请求手机停止推流：$sent` | **真 bug**：原来先关 server 再发信令，`TunnelBus.sender` 里 server 已是 null，`send` 恒 false。日志实证：`停止投屏：点了关闭` 到 `连接关闭：服务停止` 只隔 24ms |
| `display-recv/MirrorService` | 收窗/关窗改 `removeViewImmediate`，失败不再静默 | 防 ColorOS 上窗口残留占着输入通道 |

**真机验收（NX809J + HA2245SK）**

- 关投屏后平板首页保持「通信共享 · 已连接 nubia NX809J」「网络共享 · 已连接」，不再掉"未连接"。
- 画面跟帧正常：手机按 Home → 手机编码 `0.3→20.2 fps`、平板解码 `0→28.9 fps`；手机静止时两端都是 0 fps 属正常（scrcpy 只在画面变化时编码），**不是卡死**。
- `dumpsys input`：`DispatchFrozen=false`、`PendingEvent=<none>`、`InboundQueue` 空、焦点 `HomeActivity`。
- **待验**：关投屏后手机端"正在发送"是否立刻落下（信令顺序修复需再点一次 × 确认）。

---

## 2026-12-30 夜 3 · "点不动"终于拿到系统侧铁证

用户第 N 次回报「平板又卡住了，只能看投屏窗口」，且反复「卡一下/又好了」。这一轮不再猜窗口，直接把 `/data/anr/` 翻出来。

**三次 ANR 全是本应用**

| 文件 | 时间 | Subject |
| --- | --- | --- |
| `anr_1217_2026-12-30-13-07-04-221` | 13:07:04 | `Input dispatching timed out (d7cb7c0 …HomeActivity is not responding. Waited 5000ms for FocusEvent(hasFocus=true))` |
| `anr_2223_2026-12-30-13-09-20-488` | 13:09:20 | `Input dispatching timed out (dc5efe8 …HomeActivity is not responding. Waited 5001ms for MotionEvent(… action=DOWN … pointers=[0: (686.9, 1506.9)]))` |
| `anr_28416_2026-12-30-15-20-28-825` | 15:20:28 | `Input dispatching timed out (Application does not have a focused window)` |

结论：**主线程真的超过 5 秒没跑消息队列**。13:09 那条是手指按下 5 秒没被取走 —— 这就是「点哪儿都没反应」本身。锁屏会重置输入状态，解锁后消息队列恢复，所以「锁屏解锁就好」。

**同时排除掉的**

- 进程没被冻：`/proc/<pid>/cgroup` 的 `5:freezer:/`（根组）、`dumpsys activity processes` 里 `isFrozen=false isPendingFreeze=false`、`State: S`、47 线程。
- 输入分发没冻结：`DispatchEnabled=true`、`DispatchFrozen=false`、`PendingEvent=<none>`、`InboundQueue=<empty>`、`FocusRequests … result='OK'`、`mCurrentFocus` 就是本应用 `HomeActivity`。
- 不是整机内存把我们拖死：本应用 PSS 166M，排在 launcher 780M / system_server 628M / systemui 502M / surfaceflinger 410M 之后。平板 `Mem 11.6G`、`free 242M`、`swap 2220M` 是长期状态。
- 最近 6 小时（15:20 之后）**没有新 ANR**，说明 20 点后那几次「卡」要么没到 5 秒，要么被用户自己用锁屏化掉了。

**为什么之前抓不到栈**：`kill -3` 拿到的 `trace_04`（21:06）主线程停在 `Looper.pollOnce`、`state=S`，是**空的**。用户报「卡了」到我们抓栈之间它已经自己恢复。人肉抓栈对间歇性卡顿无效。

**新增加固：主线程看门狗**

| 文件 | 改动 | 性质 |
| --- | --- | --- |
| `home/diag/MainWatchdog`（新增） | 后台 `as-watchdog` 线程每 800ms 往主线程 post 一个心跳，连续 2 轮（>1.6s）没被吃掉就判定卡住 | 把抓栈搬进进程，不依赖人和时机 |
| 同上 | 卡住瞬间写 `files/stalls.log`：主线程栈 + 全部 `as-*` 线程栈 + `as.log` 最后 40 行，单次最多 48 帧 | 主线程那一帧的 `at` 就是根因 |
| 同上 | 抓栈冷却 15 秒 | 一次卡顿会连续触发多轮，不加冷却文件会被刷爆 |
| `home/ShareApp` | `onCreate` 里 `MainWatchdog.start(filesDir)` | 任何入口进进程都会挂上 |

800ms × 2 的阈值是照「正常一帧 16ms、一次 IPC 也很少过百毫秒」定的，误报会写空栈，代价只是日志多几行；漏报才会让下一次排查重新变成猜。

**真机验收**

- 两端已装（21:27 包），`MainWatchdog` 启动日志 `主线程看门狗已启动，卡住 >1600ms 自动抓栈`。
- 平板另挂实时 `logcat -b all -f /data/local/tmp/live.txt` 供事后对照。
- **待验**：下次用户报「卡了」时，`/data/data/com.androidshare/files/stalls.log` 是否真的落了一段栈，以及主线程那一帧卡在哪（若是 `RootShell.execInner` 说明闸门还有漏口；若是 `Binder.transact` 说明是系统侧）。