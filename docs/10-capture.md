# 10 · 采集端实现与验证

投屏链路四段：**采集 → 编码 → 传输 → 解码上屏**。前两段在手机，后两段在平板。
平板侧早在 `core/kotlin` 里写好了，`app/display-demo` 也已经能自环出图；
这篇讲手机侧那两段，以及在没有平板的情况下怎么验证它。

---

## 1. 为什么先做 MediaProjection

`docs/07-display-share.md` §4 定的是 **B（SurfaceControl/shell 抓屏）为主路径、
A（MediaProjection）作降级**，理由没有变：`CAPTURE_VIDEO_OUTPUT` 是纯 signature
级权限，普通 priv-app 拿不到；而 MediaProjection 每次都要用户点一次允许。

但**验证链路**这件事和「选哪条路径」是分开的。现在要确认的是「编码参数对不对、
分片切得对不对、传输扛不扛得住」，这些和屏幕数据从哪来毫无关系。
MediaProjection 用普通 APK 就能跑，不需要刷机、不需要平台签名、不需要改
priv-app 白名单——用它先把后三环打通，是最快的路。

切到 B 路径时只需要换掉「谁往编码器的 surface 里画」这一处：

| | A（现在） | B（最终） |
|---|---|---|
| 画面来源 | `VirtualDisplay` | `SurfaceControl.captureDisplay` / shell |
| 权限 | 用户点允许 | `CAPTURE_VIDEO_OUTPUT`（签名）或 shell UID |
| 编码器输入 | 一样是 surface | 一样是 surface |
| 之后的分片/传输 | 完全不变 | 完全不变 |

所以这段代码不是一次性的。`ScreenEncoder` 和 `CshrLink` 在 B 路径下原样复用。

---

## 2. 链路结构

```
┌──────────────── 手机 ────────────────┐        ┌────── PC / 平板 ──────┐
│ MediaProjection                      │        │                       │
│   └─ VirtualDisplay ──► 编码器 surface│        │                       │
│                          │           │        │                       │
│                     H.264 输出        │        │                       │
│                          │           │        │                       │
│              Cshr.splitFrame（切片）  │        │                       │
│                          │           │        │                       │
│              CshrLink.send（入队）    │  TCP   │  recv.py /            │
│                          └───────────┼───────►│  DisplayShareView     │
│                                      │        │        │              │
│              KEYFRAME_REQ ◄──────────┼────────┤  重组器发现缺口        │
└──────────────────────────────────────┘        └───────────────────────┘
```

三个关键决定：

**1. 编码器开 surface 输入，不读帧转 YUV。**
1080p 一帧 3 MB，30 fps 就是 90 MB/s 的纯拷贝。`VirtualDisplay` 直接画进编码器
的 surface，这笔开销完全不存在。

**2. `send` 只入队，不写 socket。**
编码线程一帧只有 30～60 ms 预算。等 socket 写等于把网络抖动直接变成画面卡顿，
所以 `CshrLink` 内部有一个 64 深度的队列和独立的写线程。队列满就丢片并计数——
丢片会让对端重组失败并请求 IDR，比把整条流水线堵死要好。

**3. 断线不停采集。**
编码继续跑，帧直接丢。重连后对端必然在等 IDR，会发 KEYFRAME_REQ，插一帧就
恢复。停掉再重开反而要重建 MediaProjection（又要用户点一次授权）。

---

## 3. 先用 PC 当接收端

平板侧还没适配，但 `tools/display-check/recv.py` 已经能当接收端：

```bash
cd tools/display-check
python recv.py                      # 监听 0.0.0.0:7301
python recv.py --dump live.cshr     # 顺便存盘
python recv.py --seconds 30         # 跑 30 秒自动退出
```

它复用 `transport/cshr/frame.py` 的帧信封（按路径加载，因为 display-check 自己的
`cshr.py` 和 transport 的 `cshr` 包重名），把 VIDEO_FRAME 载荷喂给
`FrameAssembler`，于是能直接报出重组质量：

```
[  12.3s] RedMagic NX809J  帧 356 ( 29.4 fps)  5.82 Mbps  分片 402  ok=356 缺片=0 丢帧=0 丢弃=0  IDR请求=0
```

`缺片` 和 `丢帧` 这两个数就是判断传输好坏的依据。`IDR请求` 只应在断线重连或
画面剧变后出现，一直涨说明带宽不够。

`--dump` 存的是分片容器（`[4B 大端长度][载荷]`），可以直接回放：

```bash
python replay.py live.cshr
```

---

## 4. 已经验过的部分

`recv.py` 用模拟采集端（`fakecap`，走同一套 `cf.encode` + `cshr.split_frame`）
跑通过：

- HELLO 解析出设备名与能力位
- VIDEO_CONFIG 触发重组器重建
- 60 帧里故意挖掉第 45 帧 → 统计出 `丢帧=1`、`IDR请求=1`，剩余 59 帧重组正常

也就是说**接收端和「丢帧判死 + 请求 IDR」这条逻辑在真实 TCP 上验过了**。
手机端要验的是它能不能按时出帧、编码参数对不对。

---

## 5. 还没做的

| 项 | 说明 |
|---|---|
| 配对与加密 | `CshrLink` 现在只跑明文。`CshrFrame` 的 PAIR_REQ/RESP 与 HELLO 结构已按协议实现，ECDH + HKDF + AES-GCM 还没接 |
| SurfaceControl 主路径 | 见 §1 的切换表 |
| 音频通道 | 协议有 `AUDIO 0x21`，没有实现 |
| 输入回流落地 | 手机侧收到 `INPUT` 只打日志。真要注入事件需要 `INJECT_EVENTS`（signature\|privileged），最终形态在 priv-app 里做 |
| 多平板会话 | 协议 §9 待定项，现在一个接收端只服务一个发送端 |
