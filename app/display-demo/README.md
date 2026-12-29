# app/display-demo · 投屏自环演示

**不需要手机、不需要网络、不需要传输层。** 本机把「编码 → 分片 → 重组 → 解码 →
上屏」整条链跑一遍，用来验证 `core/kotlin` 那套解码闭环真的能出画面。

## 为什么要有这个东西

投屏链路的接收端早就写好了，但一直没法验证：要验证就得有**合法 H.264 码流**，
而仓库里没有——`vectors.json` 里的负载是 `(i*7)%256` 生成的假字节，喂进
`MediaCodec` 会立刻 `ERROR_MALFORMED`。本机也没有 ffmpeg，转不出样本。

所以让设备自己编一段：`MediaCodec` 编码器画彩色条纹 → 切成 CSHR 分片 → 喂给
`DisplayShareView` 的解码器。这样素材问题不存在了，而且一次验完全链。

顺带还验了两件事：

- **丢片自愈**：队列满时故意丢片，重组器发现缺口 → 发 KEYFRAME_REQ → 我们让
  编码器插一个 IDR → 画面恢复。这条路径平时只有在网络抽风时才见得到。
- **触摸回流**：`onInput` 回调打得出来，坐标就是归一化后的值（自环没人消费，
  只记日志）。

## 跑起来

```bash
gradle :app:display-demo:installDebug
# 或者
adb install -r app/display-demo/build/outputs/apk/debug/display-demo-debug.apk
adb shell am start -n com.androidshare.demo/.MainActivity
```

看日志：

```bash
adb logcat -s AndroidShareLoop:D AndroidShare:I AndroidCodec:D MediaCodec:D
```

## 应该看到什么

- 满屏彩色竖条纹，每帧横向移动 6 像素
- 一条亮线每帧向下移动 8 行（它跑到底再回来，说明帧序连续没卡死）
- 日志里每 2 秒一条 `IDR seq=... pts=... ...B ...片`
- 起播正常时不会有 `队列满，累计丢片`

判据：

| 项 | 目标 |
|---|---|
| 首帧出图 | 日志出现第一条 IDR 后 300 ms 内 |
| 连续 30 s | 无花屏、无 `ERROR_MALFORMED`、无编码器/解码器重建 |
| 触摸 | 手指划一下，日志出现对应 `输入回流 20 字节 action=1/3/2` |
| 本机耗时 | 记下这段基线，以后真链路多出来的就是网络 + 手机侧开销 |

## 黑屏排查

按现象对号：

| 现象 | 先查什么 |
|---|---|
| 全黑，日志无 `拿到 CSD` | 编码器没起来，看 `编码器启动失败` 后面的异常 |
| 有 `拿到 CSD` 和 `IDR`，仍全黑 | 解码器没拿到 csd → 查 `DisplayShareView.pushFrame` 里 `cachedEntry` 是否被设上；Surface 是否已 `surfaceChanged` |
| 画面卡在第一帧 | `drain()` 没被调用，或 `releaseOutputBuffer(idx, false)` 被误写 |
| 花屏、绿块 | YUV 平面布局不对。多数设备是 I420（3 平面），个别是 NV12（2 平面）；`fillYuv` 两条路都写了，但 stride/pixelStride 的处理要去日志里核对 |
| `队列满，累计丢片` 一直涨 | 解码跟不上。降分辨率（1280→960）、降 fps 或加 `queueDepth` |
| `ERROR_MALFORMED` | 帧头没带 SPS/PPS。看 `IDR` 那条日志的字节数是否明显偏小 |
| 闪一下就退出 | 编码器不支持 `COLOR_FormatYUV420Flexible`；换成 720p 或去掉显式 `KEY_COLOR_FORMAT` 再试 |

## 已知不确定点

以下都是**第一次编译/第一次跑**才可能暴露的，写在这里省得重复排查：

1. `queueInputBuffer` 的 `size` 传的是「Y 行 stride × 高 + UV 行 stride × 高/2」。
   个别编码器要求传 `buffer.capacity()`，如果报 `buffer too small` / 直接花屏，
   把 `fillYuv` 的返回值改成 capacity 试。
2. `getInputImage` 在部分只支持老接口的编码器上返回 null。代码里已兜底（把输入槽
   还回去），但那台设备就出不了画面，得换成 `getInputBuffer` + 手填 YUV。
3. 亮线行号用 `(phase * 8) % h`，`phase` 每帧 +1 到 127 归零，所以亮线会「跳」
   一下。这是有意的，为了让人一眼看出帧号在递增。
4. `requestSyncFrame` 依赖编码器支持 `PARAMETER_KEY_REQUEST_SYNC_FRAME`，不支持
   时会抛异常（已 catch），表现为「请求了 IDR 但画面没恢复」。
