# core/kotlin · 投屏通道 Kotlin 实现

平板侧解码闭环的代码。与 `tools/display-check/` 的 Python 版是同一套协议的
两端实现，逻辑必须一致。

## 结构

```
core/kotlin/src/main/kotlin/com/androidshare/video/
├── CshrProto.kt       协议常量 + 载荷编解码 + NAL 类型判断
├── FrameAssembler.kt  分片重组（移植自 tools/display-check/assembler.py）
├── VideoDecoder.kt    MediaCodec 解码，直出 Surface
└── DisplayShareView.kt  SurfaceView + 触摸/按键回流
```

## 接入方式

```kotlin
val view = DisplayShareView(context)
view.config = VideoConfig(1920, 1080, 6_000_000, 30, 30)   // 来自 VIDEO_CONFIG 协商

view.onInput = { bytes -> transport.send(Cshr.MSG_INPUT, bytes) }
view.onKeyframeReq = { bytes -> transport.send(Cshr.MSG_KEYFRAME_REQ, bytes) }

// 收到 0x41 就喂给它，不用自己拆片
transport.onMessage(Cshr.MSG_VIDEO_FRAME) { payload -> view.pushFrame(payload) }
```

`pushFrame` 内部完成拆片归组、丢帧判死、请求 IDR、喂解码器。

## 三个必须守住的设计点

**1. 解码输出必须直出 Surface。**
`releaseOutputBuffer(idx, true)`，不要 `false` 再加 ByteBuffer 手工画——
多一次拷贝，1080p 下必然掉帧。见 `VideoDecoder.drain()` 的注释。

**2. Surface 没就绪就别解码。**
`DisplayShareView` 在 `surfaceChanged` 才建解码器，`surfaceDestroyed` 释放。
提前 feed 的帧会丢，靠 `cachedEntry` 保住 SPS/PPS，重建后还能起播。

**3. 时间戳必须单调。**
`ptsUs` 直接用协议里的采集时间戳。MediaCodec 不接受回退的时间戳，一旦
收到旧 pts 就整帧丢，不要试图修正。

## 编译状态

**尚未编译验证。** 本机没有 JDK / Android SDK，这几个文件是按 API 29～34
写的骨架，接入时需要注意：

- `MediaFormat.KEY_LOW_LATENCY` 需要 compileSdk ≥ 30（代码里用
  `Build.VERSION.SDK_INT >= R` 守卫运行期）
- `ByteArray.plus` 在 `FrameAssembler` 里拼整帧，1080p 的 IDR 会复制一次
  ~200 KB。首版可接受，优化时改成预分配 `ByteArray(fragCount 总和)`
- `maxOrNull()` 需要 Kotlin 1.4+

## 下一步

1. 建 Gradle 模块（`com.android.library`，minSdk 29）
2. 用 `tools/display-check/sample.cshr` 喂进 `pushFrame`，与 Python 的统计对账
3. 上真机验证 Surface 出图
