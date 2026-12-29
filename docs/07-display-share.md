# 07 · 投屏（屏幕共享）

本文只解决一件事：**把手机屏幕画面送进平板，并且能在平板上操作手机。**

不解决：投到电视（那是 Miracast sink，见文末「不做的事」）、媒体投放（Google Cast，协议私有且需 Google 注册 app ID）。

## 1. 两条采集路径

同一套协议、同一套平板侧解码，只在手机侧采集端分叉：

| | A · MediaProjection | B · SurfaceControl（shell） |
|---|---|---|
| 抓屏入口 | 公开 API | hidden API `SurfaceControl.createDisplay` + `DisplayManager` |
| 运行身份 | 普通 App / priv-app | **shell uid**（`app_process` 启动） |
| 用户授权 | **每次投屏都要点「允许」** | 无弹窗 |
| 前提 | 无 | root / Magisk |
| 适配风险 | 低 | 高，hidden API 随版本变动 |
| 音频 | `AudioPlaybackCapture` 可采 | 同样可采 |

**主路径已定为 B，A 保留为无 root 用户的降级路径。** 理由在第 4 节。

## 2. MediaProjection 路径

### 2.1 时序（Android 14+ 必读）

```
起前台服务（type = mediaProjection）
    ↓  必须先起服务，否则 getMediaProjection 抛异常
createScreenCaptureIntent() → 用户点「允许」
    ↓
getMediaProjection(resultCode, data)
    ↓
MediaCodec 配置好 → createInputSurface()
    ↓
createVirtualDisplay(..., inputSurface, ...)
    ↓  SurfaceFlinger 合成结果直接写进编码器输入缓冲，零拷贝
drain 编码输出 → CSHR VIDEO_FRAME
```

Manifest 必须声明：

```xml
<service
    android:name=".CaptureService"
    android:foregroundServiceType="mediaProjection"
    android:exported="false"/>
```

并申请 `FOREGROUND_SERVICE_MEDIA_PROJECTION`。

### 2.2 三条硬约束

1. **授权 token 一次性。** `onStop` 之后必须重新申请，没有「记住选择」的选项。这就是每次都要弹窗的根本原因。
2. **`CAPTURE_VIDEO_OUTPUT` 拿不到。** 它是纯 `signature` 级，`signature|privileged` 是另一回事，priv-app 白名单对它无效。所以 Magisk 装了 priv-app 也免不了弹窗。
3. **不能自动续期。** 用户点掉对话框、切后台被杀、屏幕旋转导致 display 重建，都要重新走一遍授权。

结论：**只要有用户交互门槛，就不适合做默认路径。**

### 2.3 典型实现片段

```java
MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gopSec);
fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
// API 30+，部分编码器支持，能明显降延迟
fmt.setInteger(MediaFormat.KEY_LATENCY, 0);

MediaCodec enc = MediaCodec.createEncoderByType("video/avc");
enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
Surface input = enc.createInputSurface();
enc.start();

mp.createVirtualDisplay("as", w, h, dpi,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        input, null, handler);
```

## 3. SurfaceControl 路径（默认）

scrcpy 的做法可以整体借用，关键只有三点：

1. 以 shell 身份 `app_process` 起进程（Magisk 的 `service.sh` 里拉起）
2. 用 `SurfaceControl` + `DisplayManager` 建虚拟 display，绕过 `MediaProjectionManagerService` 的授权流程
3. 编码输出写 socket

我们的改动：**把它的 `localabstract` socket 换成 CSHR 的 `VIDEO_FRAME`**。其余（编码参数、帧头、关键帧请求）逻辑基本可以照搬。

代价：hidden API 在 Android 16 上有变动，需要按版本适配。建议先在一台机器上跑通，再谈兼容。

## 4. 主路径定为 B

| 维度 | A | B |
|---|---|---|
| 首次使用成本 | 点一次「允许」 | 装 Magisk 模块 |
| 每次使用成本 | **每次都要点** | 零 |
| 稳定性 | 高 | 中（hidden API 变动） |
| 受众 | 所有人 | 只有 root 用户 |

我们的两端都在自己控制下（TB375FC 和手机都已有 Magisk 固化经验），所以 B 的成本对当前用户为零。而 A 的「每次都点」在真实使用里会让人放弃这个功能。

**结论（2026-12-28 拍板）：B 为主路径，A 作为降级路径保留，两条共用同一套 `VIDEO_FRAME` 与 `INPUT`。**

## 5. 编码参数

| 项 | 1080p | 720p |
|---|---|---|
| 分辨率 | 1920×1080 | 1280×720 |
| 码率 | 6 Mbps CBR | 3 Mbps CBR |
| 帧率 | 30 | 30 |
| I 帧间隔 | 1 s | 1 s |
| profile | baseline（兼容优先） | baseline |
| 色域 | Surface 输入，无需指定 | 同 |

取值原则：局域网带宽不缺，缺的是**延迟抖动**，所以用 CBR 而不是 VBR，GOP 短一些让丢帧恢复快。

## 6. 平板侧解码

```kotlin
val dec = MediaCodec.createDecoderByType("video/avc")
dec.configure(format, surfaceView.holder.surface, null, 0)
dec.start()
// 每收齐一整帧 → queueInputBuffer 一次
```

要点：

- **必须输出到 Surface**，不要用 ByteBuffer 输出再画 Canvas，那条路会多一次拷贝且掉帧
- 一帧必须收齐 `fragCount` 个分片才入队，`fragIndex` 跳号就整帧丢弃并发 `KEYFRAME_REQ`
- 解码器出错（`MEDIA_CODEC_ERROR`）后不能重配同一个实例，要 `release` 重建

## 7. 输入回流

平板 → `INPUT`（归一化坐标）→ 手机 `InputManager.injectInputEvent`。

权限 `INJECT_EVENTS` 是 `signature|privileged`，**priv-app + `privapp-permissions` 白名单可以拿到**——这点和投屏采集相反，采集免不了弹窗，注入反而能免。

坐标用归一化 0～65535：平板渲染尺寸与手机采集尺寸经常不等，归一化后手机侧只除一次，不会因为旋转、分辨率切换而错位。

## 8. 延迟预算（局域网 5GHz，1080p30）

| 环节 | 典型 | 上限 |
|---|---|---|
| 屏幕合成 → 编码器输入 | 8～16 ms | 33 ms |
| H.264 硬编 | 10～20 ms | 40 ms |
| 网络单程 | 3～10 ms | 30 ms |
| 解码 | 8～16 ms | 40 ms |
| 上屏 | 8～16 ms | 33 ms |
| **合计** | **37～78 ms** | ~180 ms |

超过 150 ms 时人开始能感觉到「拖影」，超过 250 ms 会觉得「点不准」。所以码率和 GOP 要服从延迟，不要一味追画质。

## 9. 验收项

1. 平板能看到手机桌面，画面无花屏、无绿边
2. 平板触摸能操作手机，点击位置与视觉位置偏差 < 4 px
3. 1080p30 连续 10 分钟，延迟不累积增长
4. 手机横竖屏切换后 3 秒内恢复画面
5. 拔网线重连后，3 秒内自动请求 IDR 并恢复
6. 手机锁屏 / 解锁后画面能继续（A 路径需要重新授权，要在 UI 上明确提示）

## 10. 工作量

| 任务 | 人日 | 依赖 |
|---|---|---|
| 平板侧解码 + 渲染闭环 | 4 | 无（可先做，能单测） |
| `VIDEO_CONFIG` / `VIDEO_FRAME` 分片收发 | 2 | 传输层 |
| 手机侧 A 路径（MediaProjection） | 3 | 无 |
| 手机侧 B 路径（SurfaceControl） | 3 | Magisk 模块 |
| 输入回流 | 2 | priv-app 白名单 |
| 合计 | **约 2 周** | — |

**先做平板侧解码闭环**：它不依赖任何权限、不依赖手机端，可以用一段录好的 H.264 喂进去验证。这一步通了，整条链就打通了一半。

闭环已经拆成四块落地：

| 块 | 位置 | 状态 |
|---|---|---|
| PC 侧协议验证（分片 + 重组） | `tools/display-check/` | **已跑通，17 个用例全过** |
| 协议实现双向对拍（Kotlin ↔ Python） | `core/kotlin/` + `vectors.json` | **已编译，9 个用例全过** |
| 手机侧采集发送 | `phone/app/` | **已上真机，与平板全链路贯通** |
| 平板侧接收解码上屏 | `app/display-recv/` + `core/kotlin/` | **已上真机，零丢帧** |

### 10.1 真机首测结果

ZTE A2022（Android 13 / arm64-v8a）→ 联想小新 TB375FC（Android 17 / arm64-v8a），
同一 WiFi 局域网（192.168.3.0/24），明文直连，端口 7301。

实测参数：864×1920（手机竖屏原分辨率）、6000 kbps、30 fps 配置、GOP 30、
H.264 Baseline、CSD 31 字节。两端日志对得上：

| 端 | 日志 |
|---|---|
| 手机 | `已连接 192.168.3.130:7301` → `VIDEO_CONFIG 864x1920 6000000 30fps 发送成功` → `编码器启动 864x1920 @30 6000kbps` → `拿到 CSD 31 字节` |
| 平板 | `监听 0.0.0.0:7301` → `客户端接入 192.168.3.131:47828` → `对端 HELLO：ZTE ZTE A2022 proto=0x00010000 nonce=16字节` → 解码器 `c2.mtk.avc.decoder` start → `first render dataSpace=258` |

平板状态栏峰值 `帧 894 (91 fps) 4.40 Mbps` / `解码 进 871 / 丢 0 / 出 859`，
静态时 `帧 1267 (0 fps) 0.00 Mbps` / `解码 进 1247 / 丢 0 / 出 1234`。
**全程零丢帧，画面文字清晰可读。**

### 10.2 首测抓到的四个真 bug

这四个都是「代码写得好看、一上真机就现形」的类型，记下来免得后人重犯：

| # | 现象 | 根因 | 修法 |
|---|---|---|---|
| 1 | 自环 demo 全黑，无任何异常冒到界面 | `LoopbackSource.fillYuv` 按 `rowStride` 累加算帧大小，而这台 MTK 给 U/V 平面报的 rowStride 与 Y 相同（1280），算出 1843200 = 2×帧大小，`queueInputBuffer` 直接抛 `buffer offset and size goes beyond the capacity`，一帧都进不去 | 返回 `w*h*3/2`（YUV420 语义大小），与 stride 无关 |
| 2 | 手机一连上平板，平板就崩 | `CshrServer` 的读线程直接改 TextView → `CalledFromWrongThreadException` | 全部状态更新 `post` 到 UI 线程 |
| 3 | 平板启动即崩 | `ServerSocket.bind` 在主线程 → `NetworkOnMainThreadException` | bind 挪到 `as-bind` 线程 |
| 4 | 帧数在涨、画面全黑 | `DisplayShareView` 只在 `surfaceChanged` 建解码器，而 `VIDEO_CONFIG` 来自网络必然晚到 | config 与 surface 谁后到谁触发 `rebuildDecoder()` |

### 10.3 帧率不设上限：已知限制

`KEY_FRAME_RATE` 只是提示，不限流。手机在静态界面上只出 **2 fps**（SurfaceFlinger
不产新帧，属正常省电行为，不是故障）；一旦画面滚动立刻冲到 **118 fps / 6.2 Mbps**。

加 `KEY_MAX_FPS_TO_ENCODER` 后实测仍 119 fps —— ZTE A2022 的 `c2.mtk.avc.encoder`
**忽略这个键**。真正限帧做不到，因为 A 路径下 VirtualDisplay 直接把画面送进编码器
的 input surface，中间没有能插手的环节。

结论：**限帧属于 B 路线的附带收益**。B 路线走 ImageReader / GL 中转 + buffer input，
帧要自己按节奏往编码器送，限帧是顺带的。现阶段 118 fps 在局域网下平板零丢帧、
画面流畅，代价只是手机发热与耗电偏高；静止时自动掉回 0–2 fps，长时间挂机不费电。


`tools/display-check/` 的存在意义是先证伪：分片边界、丢片判死这些纯逻辑问题
不该等到平板上才暴露。它已经抓到一个真实缺陷——P 帧通常只有一片，丢一片
等于丢整帧，而按「收不齐才判死」的写法根本发现不了，画面会一路花到下个
GOP 边界。修法是靠 `frameSeq` 跳号判断整帧缺失。

平板侧接入时又抓到第二个：`DisplayShareView` 原来只在 `surfaceChanged` 里建解码器，
而接真机时 `VIDEO_CONFIG` 来自网络、必然晚于 surface 创建，那次回调早就过去了，
解码器永远建不起来——表现是「帧数在涨、画面全黑」。改成 config 与 surface 谁后到
谁触发一次 `rebuildDecoder()`。

## 11. 不做的事

| 项 | 原因 |
|---|---|
| Miracast sink | 手机是 source 端现成的，但平板要自己做 sink（AOSP 源码停在 4.2.2 并被删）；且 Wi-Fi Direct 会独占无线通道，与我们的 TCP 通路互斥 |
| Google Cast | 协议实现虽有开源（Chromium `libcast`），但手机侧入口依赖 GMS（国行没有），且屏幕镜像的 Remote Display 已被 Google 废弃 |
| 音频回传（首版） | `AudioPlaybackCapture` 只能采「允许被捕获」的音频，系统级音频要 `CAPTURE_AUDIO_OUTPUT`（纯 signature）。首版只做画面 |
