# display-recv — 平板侧接收端

手机投屏到平板/电视的那一头。监听 TCP，把 `VIDEO_FRAME` 分片重组成完整帧，
喂给 `MediaCodec` 直出 `SurfaceView`。

```
手机 ScreenCaptureService
      │  VIDEO_CONFIG / VIDEO_FRAME（≤60 KiB 分片）
      ▼
  CshrServer  ──►  DisplayShareView ──► MediaCodec ──► Surface
      ▲                  │
      └── KEYFRAME_REQ ◄─┤ 重组器发现缺口时请求 IDR
      └── INPUT       ◄──┘ 触摸/按键回流
```

## 跑法

```bash
# 平板（或任何 Android 设备）
./gradlew :app:display-recv:installDebug

# 手机侧采集端装好后，把 PC 地址换成平板 IP
# 平板 IP 在 设置 → WLAN → 当前网络 里看，或 adb shell ip addr show wlan0
```

两端要在同一个局域网。默认端口 **7301**，与 `phone/app`、`tools/display-check/recv.py` 一致。

启动后左上角有一行状态：

| 状态文字 | 含义 |
|---|---|
| `监听 0.0.0.0:7301，等手机连进来…` | 服务起来了，还没人连 |
| `已连接 192.168.1.x:xxxxx，等 VIDEO_CONFIG…` | TCP 通了，等手机发编码参数 |
| `收到 1280x720 @15fps，解码中` | 参数已协商，开始出画面 |
| `断开：…，等重连…` | 手机那边断了，画面留最后一帧不动 |
| `监听 7301 失败：…` | 端口被占，换端口或杀掉占用的进程 |

右下角那行 `帧 N (M fps)  X.XX Mbps` 是实时统计，用来判断「连上了但没画面」到底卡在哪一层：
帧数在涨但画面黑 = 解码问题（看 logcat `AndroidShareView`/`AndroidShareDec`）；
帧数不涨 = 传输或采集问题。

## 明文直连，还没配对

当前是**明文模式**：两端各发一个 HELLO 交换设备名，之后直接走 `VIDEO_CONFIG`，
没有 ECDH 密钥协商、没有 `PAIR_REQ`/`PAIR_RESP`。所以：

- 任何能连上 7301 的人在局域网里都能把画面推给你；
- 反之也能看到你手机推出去的画面。

**只适合自己家/自己办公室的可信网络。** 协议文档 §4 定义的配对流程已实现于
`transport/cshr/crypto.py`（Python 侧），Kotlin 侧尚未接。这是有意跳过的一步，
不是遗漏——先确认「采集→传输→解码→上屏」这条链在真实设备上能通，再补加密。

## 已知约束

1. **一次只服务一台发送端。** 新连接进来会把旧连接关掉（手机重连通常意味着旧的已经半死）。
2. **平板是横屏锁定的。** 手机竖屏的画面会被拉伸填满——`DisplayShareView` 目前不做
   等比缩放。要么等下一步加 letterbox，要么先把手机采集端设成横屏。
3. **没有音频。** 协议里有 `AUDIO 0x21` 类型，载荷格式还没定（PCM 裸流 vs Opus，见协议 §9）。
4. **输入回流默认生效。** 平板上点的每一下都会作为 `INPUT` 发回手机，手机侧需要
   `INJECT_EVENTS` 才能真的生效；没这个权限就只是收着不动。不想被反向控制的话
   把 `view.onInput` 置空。
5. **没编译过。** 本机没有 JDK/SDK/Gradle，这个模块和 `core/kotlin` 一样处于
   「写完未验证」状态。首次编译大概率会出问题，见下。

## 首次编译要盯的地方

- `CshrServer` 的 `ServerSocket.bind` 在主线程调了。Android 上主线程做 bind 一般能过
  （不是网络 IO），但如果报 `NetworkOnMainThreadException`，把 `startServer()` 挪到线程里。
- `CshrConn` 里 `String(payload, 26, nlen, Charsets.UTF_8)` 的 `offset/length` 是
  `ByteArray` 的那套重载；如果报找不到，改用 `String(payload.copyOfRange(26, 26 + nlen), Charsets.UTF_8)`。
- `DisplayShareView.rebuildDecoder` 里用 `holder.surface` 拿 Surface，`surfaceCreated`
  之后 `isValid` 才为 true；如果日志里一直没建解码器，先看是不是 `surfaceReady` 没被置上。
- 解码器起不来最常见的原因是 CSD 取错（`Cshr.extractCsd` 拿不到 SPS/PPS）。
  打开 `VideoDecoder` 的日志看有没有 `csd=` 打印。

## 下一步

- [ ] 等比缩放 + letterbox（手机竖屏投到横屏平板不拉伸）
- [ ] 音频通道
- [ ] 配对与加密（Kotlin 侧对齐 `transport/cshr/crypto.py`）
- [ ] 断线自动恢复时不留黑屏（现在是留最后一帧）
