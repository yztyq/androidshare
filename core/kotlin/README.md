# core/kotlin · 投屏通道 Kotlin 实现

平板侧解码闭环的 Android library 模块。与 `tools/display-check/` 的 Python 版是
同一套协议的两端实现，逻辑必须一致——一致性由 `src/test/resources/vectors.json`
自动对拍保证，见下文「向量对拍」。

## 结构

```
core/kotlin/
├── build.gradle.kts                          com.android.library，minSdk 29 / compileSdk 35
├── consumer-rules.pro                        （空占位）
└── src/
    ├── main/kotlin/com/androidshare/video/
    │   ├── CshrProto.kt       协议常量 + 载荷编解码 + NAL 类型判断 + CSD 提取
    │   ├── FrameAssembler.kt  分片重组（移植自 tools/display-check/assembler.py）
    │   ├── VideoDecoder.kt    MediaCodec 解码，直出 Surface
    │   └── DisplayShareView.kt SurfaceView + 触摸/按键回流
    └── test/
        ├── kotlin/com/androidshare/video/VectorTest.kt   与 Python 对拍
        └── resources/vectors.json                        生成物，勿手改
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

## 向量对拍

`vectors.json` 里的期望值不是手写的，是 `tools/display-check/make_vectors.py`
**把 Python 版真的跑一遍录下来的**——每一片的 `frameSeq` / `ptsUs` / `isEntry` /
`nalSha256`，以及累计统计和 flush 时的 IDR 请求序号。

所以 `VectorTest` 一旦通过，就说明两份实现在这几处逐字节一致：

- 分片重组、缺片判死、迟到片/重复片/非法分片的计数
- `frameSeq` 跳号 → 整帧丢失的判定（P 帧通常只有一片，丢了完全静默）
- IDR 请求的去重（`keyPending`）
- `VIDEO_CONFIG` / `INPUT` / `KEYFRAME_REQ` 的字节序
- CSD（SPS+PPS 段）的提取边界

覆盖 8 个用例：`clean`、`missing_frag_ordered`、`missing_frag_tolerant`、
`p_before_idr`、`lost_whole_frame`、`dup_frag`、`fragcount_changed`、
`oversize_frag`。

**改了协议字段或判死条件，必须重跑生成器，别手改 JSON：**

```bash
cd tools/display-check
python make_vectors.py      # 会重写 core/kotlin/src/test/resources/vectors.json
```

## 构建

需要 JDK 17、Android SDK（compileSdk 35）、Gradle 8.9+。
**本机（开发用的 Windows 机器）这三样都没有**，所以本模块至今未编译过。

=== 以下命令在装了 Android Studio 的机器上执行 ===

```bash
# 只跑单测（不需要真机、不需要模拟器）
./gradlew :core:kotlin:testDebugUnitTest

# 出 aar
./gradlew :core:kotlin:assembleDebug
```

用 Android Studio「Open」仓库根目录即可，它会认 `settings.gradle.kts`
并把 `core/kotlin` 当模块加载。

## 编译状态

**尚未编译验证**，已知需要在首次编译时留意：

- `MediaFormat.KEY_LOW_LATENCY` 需要 compileSdk ≥ 30，运行期用
  `Build.VERSION.SDK_INT >= R` 守卫（compileSdk 已是 35，编译没问题）
- `ByteArray.plus` 在 `FrameAssembler` 里拼整帧，1080p 的 IDR 会复制 3～4 次
  约 200 KB。首版可接受，优化时改成预分配 + `System.arraycopy`
- `parts.keys.maxOrNull()` 需要 Kotlin 1.4+（现用 2.0.21）
- `VectorTest` 用 `org.json`（Android 内置类在 JVM 单测里是 stub，会抛
  "Stub!"，所以 `testImplementation` 里单独引了 `org.json:json`）

## 下一步

1. 在装了 Android Studio 的机器上跑 `:core:kotlin:testDebugUnitTest`，
   把 `VectorTest` 一次跑过（向量已就绪，理论上应零修改通过）
2. 装 `app/display-demo` 上真机，看投屏自环出图（不需要手机、不需要网络，
   设备自己编码再自己解码）；黑屏排查表在该模块的 README 里
3. 真机出图后，把 `LoopbackSource` 换成真正的采集源（先 MediaProjection
   降级路径，再 SurfaceControl 主路径），投屏这条链就完整了
