# 09 · 构建与真机验证

`core/kotlin` 是 Android library 模块，编译它需要完整的 Android 工具链。
本仓库的开发机（Windows）上**没有装** JDK / Android SDK / Gradle，所以模块至今
没编译过——代码是按 API 29～35 写的，逻辑部分已由测试向量锁住，但「能不能编过」
要等第一次真编译才知道。

这篇写清楚：装什么、跑什么、以及真机验证卡在哪。

---

## 1. 环境（一次性）

需要三样：**JDK 17**、**Android SDK（platform 35 + build-tools 35）**、**Gradle 8.9+**。

### 路线 A：装 Android Studio（推荐，最省事）

```powershell
winget install --id Google.AndroidStudio -e
```

Android Studio 自带 JDK 与 SDK Manager，打开仓库根目录就能识别
`settings.gradle.kts` 并把 `core/kotlin` 当模块加载。首次打开会提示下载
SDK platform 35，跟着点就行。

### 路线 B：纯命令行（不想装 IDE）

```powershell
# JDK 17
winget install --id Microsoft.OpenJDK.17 -e

# Gradle
winget install --id Gradle.Gradle -e

# Android 命令行工具：下载 commandline-tools，解压到 C:\Android\sdk\cmdline-tools\latest
#   https://developer.android.com/studio#command-line-tools-only
$env:ANDROID_HOME = 'C:\Android\sdk'
sdkmanager --sdk_root=$env:ANDROID_HOME "platform-tools" "platforms;android-35" "build-tools;35.0.0"
$env:Path += ";$env:ANDROID_HOME\platform-tools"
```

`ANDROID_HOME` 要写进系统环境变量，否则 Gradle 找不到 SDK。

### 校验

```powershell
java -version                 # 要 17 或以上
gradle -v                     # 要 8.9 或以上
sdkmanager --list_installed   # 要有 platforms;android-35
adb version
```

---

## 2. 构建

仓库**没有提交 `gradle-wrapper.jar`**（生成它本身就需要 Gradle，是个先有鸡还是先有蛋
的问题）。所以：

- 走路线 A：用 Android Studio 打开后，它会提示生成 wrapper，点同意即可，之后可以用 `./gradlew`
- 走路线 B：直接用系统 `gradle` 命令

```bash
# 只跑单测，不需要真机、不需要模拟器
gradle :core:kotlin:testDebugUnitTest

# 出 aar
gradle :core:kotlin:assembleDebug
# 产物：core/kotlin/build/outputs/aar/kotlin-debug.aar
```

第一次编译大概率会遇到的问题，按顺序排查：

| 现象 | 原因 |
|---|---|
| `SDK location not found` | `ANDROID_HOME` 没设，或 `local.properties` 里没 `sdk.dir` |
| `Unsupported class file major version` | Gradle 跑的 JDK 版本太低，`gradle.properties` 里指 `org.gradle.java.home` |
| 找不到 `libs.plugins.android.library` | 没在仓库根目录执行，或 `gradle/libs.versions.toml` 丢了 |

---

## 3. 向量对拍

`core/kotlin/src/test/resources/vectors.json` 不是手写的，是
`tools/display-check/make_vectors.py` 把 **Python 参考实现真的跑一遍**录下来的：

- 每一片的返回帧（`frameSeq` / `ptsUs` / `isEntry` / `nalSha256`）
- 每一步的 IDR 请求序号
- 累计统计（10 个计数器）
- flush 时的请求
- `VIDEO_CONFIG` / `INPUT` / `KEYFRAME_REQ` 的字节序
- CSD 提取的边界与内容

所以 `VectorTest` 通过，等价于「Kotlin 版和 Python 版在这几处逐字节一致」。

**改协议字段、改判死条件之后必须重跑生成器**，别手改 JSON：

```bash
cd tools/display-check
python make_vectors.py
```

生成物 155 KiB，含 8 个用例：`clean` / `missing_frag_ordered` /
`missing_frag_tolerant` / `p_before_idr` / `lost_whole_frame` / `dup_frag` /
`fragcount_changed` / `oversize_frag`。

> 注：为了能用小体积向量覆盖「中间片丢失」这类分支，生成器用 256 字节切分，
> 而不是协议允许的 60 KiB。分片大小不影响逻辑正确性，只影响向量体积。

---

## 4. 真机验证卡在哪：没有可播的码流

这是当前最实际的一道坎，得说清楚。

`VectorTest` 只能证明**分片重组逻辑**对，证明不了**解码器能不能吃**。要把帧送进
`MediaCodec`，必须是合法 H.264 码流，而仓库里现在三样都没有：

| 缺什么 | 现状 |
|---|---|
| 真实 H.264 码流 | 没有。`vectors.json` 里的负载是 `(i*7)%256` 生成的假字节，喂给解码器会立刻 `ERROR_MALFORMED` |
| `sample.cshr` | 被 `.gitignore` 排除（`*.cshr`），且生成它需要一次真采集 |
| ffmpeg | 开发机上没装，所以也没法转一段现成视频 |

三条取素材的路：

### 路 1：设备自环（已实现，见 `app/display-demo/`）

在平板上**同一个进程里**用 `MediaCodec` 的编码器编一段测试画面（彩色竖条纹 +
滚动亮线），把输出的 H.264 按 CSHR 规则切成分片，再喂给 `DisplayShareView` 的解码器。

```bash
gradle :app:display-demo:installDebug
adb logcat -s AndroidShareLoop:D AndroidShare:I
```

好处：

- 不需要 PC 工具链，不需要 ffmpeg，不需要先有手机侧采集代码
- 一次验证全链：编码配置 → 分片 → 重组 → Surface 直出
- 队列满时故意丢片，顺带验了「丢片 → 请求 IDR → 恢复」这条自愈路径
- 还能量出「编码 + 解码 + 上屏」的本机耗时基线，以后有了真链路，
  多出来的部分就是网络与手机侧的开销

细节与黑屏排查见 [../app/display-demo/README.md](../app/display-demo/README.md)。

### 路 2：等手机侧采集端

先写 `phone/app/` 的 MediaProjection/SurfaceControl 采集 + 硬编，从真机抓。工作量最大，
但这是最终形态。

### 路 3：PC 上转一段

装 ffmpeg 后把任意视频转成裸 H.264 Annex-B，再用 `make_sample.py` 切成分片容器：

```bash
ffmpeg -i input.mp4 -c:v libx264 -profile:v baseline -level 3.1 \
       -bsf:v h264_mp4toannexb -f h264 out.h264
```

这条路能验证解码，但**验不到编码端**，而且素材是 8 位 420 的常规码流，
与实际采集参数（分辨率、码率、GOP）对不上。有了路 1 之后这条路的价值主要是
「拿真实世界的码流压一压解码器」。

---

## 5. 真机验证步骤

`app/display-demo` 已经把模块、Activity、`LoopbackSource`（编码器 + YUV 画面生成 +
分片 + 队列 + 解码消费线程）写好了，只剩编译和装：

```bash
gradle :app:display-demo:installDebug
adb shell am start -n com.androidshare.demo/.MainActivity
adb logcat -s AndroidShareLoop:D AndroidShare:I

# 出问题时加开编解码器日志
adb logcat -s AndroidCodec:D MediaCodec:D CCodec:D
```

判据：

| 项 | 目标 |
|---|---|
| 首帧出图 | 日志出现第一条 `IDR` 后 300 ms 内 |
| 连续 30 s | 无花屏、无 `ERROR_MALFORMED`、无解码器重建 |
| 触摸回流 | `onInput` 回调的坐标与屏幕触摸一致（归一化后误差 ≤ 1/65535） |
| 丢片自愈 | 人为把 `queueDepth` 调到 2，画面短暂花掉后应自行恢复（说明 KEYFRAME_REQ 走通了） |
| 本机耗时基线 | 编码 + 解码 + 上屏 记录实测值，作为以后真链路的对照 |

黑屏的现象-原因对照表在 [../app/display-demo/README.md](../app/display-demo/README.md)。

---

## 6. 之后

真机出图之后，投屏这条链就只剩「手机侧采集」一段没写。届时把 `LoopbackSource`
换成真正的采集源（先 MediaProjection 降级路径，再 SurfaceControl 主路径），
链路就完整了。
