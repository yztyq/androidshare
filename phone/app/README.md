# phone/app · 手机侧采集端

把手机屏幕编码成 H.264，切成 CSHR 分片，通过 TCP 发给接收端。

这是投屏链路上**最后一段没写的代码**，写完这条链就通了：

```
手机屏幕 → VirtualDisplay → 编码器 surface → H.264 → Cshr.splitFrame
                                                          ↓
                                              CshrLink（TCP + 心跳）
                                                          ↓
                                        平板 DisplayShareView / PC recv.py
```

## 现在验证到哪一步

平板侧还没适配，所以接收端先用 PC 上的 `tools/display-check/recv.py`——
它能统计帧率、码率、重组质量，还能把分片存盘供 `replay.py` 回放。

这样「手机采集 + 编码 + 分片 + 传输」可以先独立验完，平板那边出问题时不用
怀疑手机端。

## 跑起来

**1. PC 上起接收器**（先关掉防火墙对 7301 的拦截）

```bash
cd tools/display-check
python recv.py
# 监听 0.0.0.0:7301，等手机连进来…
```

**2. 手机装 APK**

```bash
gradle :phone:app:installDebug
```

**3. 手机上填 PC 的局域网 IP，点「开始投屏」**，系统会弹投屏授权，同意。

**4. 看两边日志**

```bash
# PC 侧每 2 秒一行
[  12.3s] RedMagic NX809J  帧 356 ( 29.4 fps)  5.82 Mbps  分片 402  ok=356 缺片=0 丢帧=0 丢弃=0  IDR请求=0

# 手机侧
adb logcat -s AndroidShareCap:D AndroidShareLink:D AndroidShareCap:I
```

## 判据

| 项 | 期望 |
|---|---|
| 帧率 | 与屏幕刷新率一致或接近（`suggestedConfig` 定的是 30fps） |
| 码率 | 1080p 档位约 6 Mbps，会随画面变化浮动 |
| `ok=` 与 `帧` | 两者应接近；差得远说明有整帧丢失 |
| `缺片=` / `丢帧=` | 有线或好 Wi-Fi 下应为 0。持续增长说明带宽不够或丢包严重 |
| `IDR请求=` | 只应在画面剧烈变化或断线重连后出现 |

## 已知限制（都是有意留的）

| 限制 | 原因 |
|---|---|
| **只跑明文** | 配对与加密（ECDH + HKDF + AES-GCM）还没接到 Kotlin 侧。协议支持明文模式，首通阶段够用 |
| **普通 APK，不是 priv-app** | MediaProjection 不需要系统权限，先用普通应用验证链路。最终形态要放进 priv-app + 平台签名，换成 SurfaceControl 抓屏（见 docs/07 §4） |
| **每次投屏都要授权** | Android 14 起系统不给「记住上次选择」，这是平台行为，改不了 |
| **只编 H.264** | H.265 在部分低端设备上解码兼容性差，首版固定 H.264 |

## 排查

| 现象 | 先查什么 |
|---|---|
| PC 侧一直「等手机连进来」 | 手机和 PC 是否同一网段；PC 防火墙是否放行 7301；手机侧日志有没有 `已连接` |
| 连上但 `帧 0` | 编码器没出帧。看手机日志有没有 `编码器输出格式就绪`；没有就是 VirtualDisplay 没画进 surface |
| `ok=` 远小于 `帧` | 分片在传输中丢了。看 `缺片` / `丢帧`；Wi-Fi 信号差时正常，可降分辨率 |
| 画面撕裂/花屏（平板上） | 不是这一端的问题，查平板侧重组与解码 |
| `请求 IDR 失败` | 编码器不支持 `PARAMETER_KEY_REQUEST_SYNC_FRAME`，退化成等下一个 GOP |
| 授权后立刻退出 | 前台服务类型没声明对，或没有 `FOREGROUND_SERVICE_MEDIA_PROJECTION` 权限 |
| Android 14 上崩溃 | `startForeground` 早于 `getMediaProjection` 的顺序被破坏；或服务类型不是 mediaProjection |

## 代码结构

```
phone/app/src/main/kotlin/com/androidshare/capture/
├── CaptureActivity.kt        填地址、请求投屏授权、起服务
├── ScreenCaptureService.kt   前台服务：链路 + 编码器 + VirtualDisplay 的编排
└── ScreenEncoder.kt          编码器开 surface 输入，drain 出 H.264
```

复用的公共代码在 `core/kotlin`：

- `com.androidshare.video.Cshr` —— 分片与载荷编解码
- `com.androidshare.transport.CshrFrame` —— 16 字节帧信封
- `com.androidshare.transport.CshrLink` —— TCP + 心跳 + 断线重连
