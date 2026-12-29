package com.androidshare.demo

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import com.androidshare.video.Cshr
import com.androidshare.video.DisplayShareView
import com.androidshare.video.VideoConfig
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 设备自环源：本机编码 → 自分片 → 本机解码 → 上屏。
 *
 * 为什么需要它：要把帧送进 MediaCodec 必须有**合法 H.264 码流**，而仓库里没有
 * 现成素材（`vectors.json` 里的负载是假字节，喂解码器会 ERROR_MALFORMED）。
 * 让设备自己编一段，就绕开了「必须先在 PC 上准备素材」这个死结，而且一次
 * 验证全链：编码配置 → 分片 → 重组 → Surface 直出。
 *
 * 画面上故意放了两样东西，用来肉眼判断链路是否真的在跑：
 *   - 竖条纹，每帧横向移动 6 像素
 *   - 一条亮线，每帧向下移动 8 行（它跑一圈就说明帧序连续、没有卡死）
 *
 * 队列满时**故意丢片**（不是丢帧）：分片丢了重组器会发现缺口、请求 IDR，
 * 我们再让编码器插一个关键帧——这条自愈路径也就顺带验过了。
 */
class LoopbackSource(
    private val view: DisplayShareView,
    private val config: VideoConfig,
    private val queueDepth: Int = 24,
) {

    private val running = AtomicBoolean(false)
    private val queue = ArrayBlockingQueue<ByteArray>(queueDepth)

    private var encoder: MediaCodec? = null
    private var encodeThread: Thread? = null
    private var decodeThread: Thread? = null

    /**
     * 帧号与时间轴不随 start/stop 重置。
     *
     * 切后台再回来会重建编码器，如果 seq 从 0 重来，平板侧的 FrameAssembler 会
     * 把新帧当成「迟到片」全部丢掉（它的 high 还停在上一轮的最大值）。时间戳
     * 回退同理，MediaCodec 会直接丢帧。
     */
    private var seqCounter = 0
    private val originNs = System.nanoTime()

    @Volatile private var droppedFrags = 0L
    @Volatile private var framesEncoded = 0L
    @Volatile private var framesPushed = 0L

    // ------------------------------------------------------------ 生命周期

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Log.i(TAG, "自环启动：${config.width}x${config.height} @${config.fps}fps ${config.bitrate / 1000}kbps")

        encodeThread = Thread({ runEncoder() }, "as-loop-enc").also { it.start() }
        decodeThread = Thread({ runDecoder() }, "as-loop-dec").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        encodeThread?.interrupt()
        decodeThread?.interrupt()
        encodeThread = null
        decodeThread = null
        queue.clear()
        Log.i(TAG, "自环停止：编码 $framesEncoded 帧，送解码 $framesPushed 帧，丢片 $droppedFrags")
    }

    /** 让编码器立刻插一个 IDR。平板侧请求 KEYFRAME_REQ 时调这个。 */
    fun requestSyncFrame() {
        val c = encoder ?: return
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            c.setParameters(b)
            Log.i(TAG, "已请求编码器插入 IDR")
        } catch (e: Exception) {
            Log.w(TAG, "请求 IDR 失败：$e")
        }
    }

    // ------------------------------------------------------------ 编码线程

    private fun runEncoder() {
        val cfg = config
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, cfg.width, cfg.height)
        fmt.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
        )
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)   // 每 2 秒一个 IDR

        val codec = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                it.start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "编码器启动失败：$e")
            running.set(false)
            return
        }
        encoder = codec

        val info = MediaCodec.BufferInfo()
        var csd: ByteArray? = null
        var phase = 0
        val intervalNs = 1_000_000_000L / cfg.fps.coerceAtLeast(1)
        var nextAt = System.nanoTime()

        try {
            while (running.get()) {
                val now = System.nanoTime()
                if (now < nextAt) {
                    val sleepMs = (nextAt - now) / 1_000_000L
                    try {
                        Thread.sleep(if (sleepMs > 0) sleepMs else 1)
                    } catch (e: InterruptedException) {
                        break
                    }
                    continue
                }
                nextAt += intervalNs

                feedOneFrame(codec, phase)
                phase = (phase + 1) % 128

                // 收编码器输出，直到拿不到为止
                while (true) {
                    val outIdx = try {
                        codec.dequeueOutputBuffer(info, 0)
                    } catch (e: Exception) {
                        Log.w(TAG, "dequeueOutputBuffer 异常：$e")
                        -1
                    }

                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                        outIdx >= 0 -> {
                            handleOutput(codec, info, outIdx, csd) { newCsd -> csd = newCsd }
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        else -> break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "编码线程退出：$e")
        } finally {
            encoder = null
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
        }
    }

    /** 往当前输入槽塞一帧图像。 */
    private fun feedOneFrame(codec: MediaCodec, phase: Int) {
        val inIdx = try {
            codec.dequeueInputBuffer(5_000)
        } catch (e: Exception) {
            -1
        }
        if (inIdx < 0) return

        val image = try {
            codec.getInputImage(inIdx)
        } catch (e: Exception) {
            null
        }
        if (image == null) {
            // 拿不到 Image（个别编码器只认旧接口），把槽还回去，别占着
            try {
                codec.queueInputBuffer(inIdx, 0, 0, ptsUs(), 0)
            } catch (_: Exception) {
            }
            return
        }

        val size = try {
            fillYuv(image, phase)
        } catch (e: Exception) {
            Log.e(TAG, "填 YUV 失败：$e")
            0
        }

        try {
            codec.queueInputBuffer(inIdx, 0, size, ptsUs(), 0)
            framesEncoded++
        } catch (e: Exception) {
            Log.w(TAG, "queueInputBuffer 失败：$e")
        }
    }

    private fun handleOutput(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        outIdx: Int,
        csd: ByteArray?,
        setCsd: (ByteArray) -> Unit,
    ) {
        if (info.size <= 0) return
        val buf = codec.getOutputBuffer(outIdx) ?: return
        val nal = ByteArray(info.size)
        buf.position(info.offset)
        buf.get(nal, 0, info.size)

        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            // SPS/PPS 单独给出来，存着，后续每个 IDR 前面补一份
            setCsd(nal)
            Log.i(TAG, "拿到 CSD ${nal.size} 字节")
            return
        }

        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

        // csd 是被闭包改写的 var，Kotlin 不允许对它 smart cast，先落成 val
        val baseCsd = csd
        val payload = if (isKey && baseCsd != null && Cshr.extractCsd(nal, Cshr.CODEC_H264).isEmpty()) {
            // 帧头没有参数集，补上，否则解码器起不来
            baseCsd + nal
        } else {
            nal
        }

        val seq = seqCounter
        seqCounter++

        val frags = try {
            Cshr.splitFrame(info.presentationTimeUs, seq, payload)
        } catch (e: Exception) {
            Log.w(TAG, "分片失败：$e")
            return
        }

        if (isKey) {
            Log.d(TAG, "IDR seq=$seq pts=${info.presentationTimeUs} ${payload.size}B ${frags.size}片")
        }

        for (f in frags) {
            if (!queue.offer(f)) {
                droppedFrags++
                if (droppedFrags % 50 == 1L) Log.w(TAG, "队列满，累计丢片 $droppedFrags")
            }
        }
    }

    private fun ptsUs(): Long = (System.nanoTime() - originNs) / 1000

    // ------------------------------------------------------------ 解码线程

    private fun runDecoder() {
        while (running.get()) {
            val frag: ByteArray? = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            }
            if (frag == null) continue

            try {
                view.pushFrame(frag)
                framesPushed++
            } catch (e: Exception) {
                Log.e(TAG, "送解码失败：$e")
            }
        }
    }

    // ------------------------------------------------------------ 画 YUV

    /**
     * 填一整帧 YUV420，返回写入的字节数。
     *
     * 内容只跟列坐标有关（竖条纹），所以 Y 平面只要算一行然后逐行复制——比逐
     * 像素快两个数量级，720p@15fps 在低端平板上也跑得动。
     */
    private fun fillYuv(image: Image, phase: Int): Int {
        val w = config.width
        val h = config.height
        val shift = phase * 6
        val barRow = (phase * 8) % h          // 亮线每帧下移 8 行

        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride

        // 相对写入要求 limit 到 capacity，有些设备给的 buffer 带着上次留下的 position
        yBuf.clear()

        if (yPixStride == 1) {
            val row = ByteArray(w)
            for (col in 0 until w) row[col] = stripe(col + shift).toByte()

            for (r in 0 until h) {
                yBuf.position(r * yRowStride)
                if (r == barRow) {
                    for (col in 0 until w) yBuf.put(235.toByte())
                } else {
                    yBuf.put(row, 0, w)
                }
            }
        } else {
            for (r in 0 until h) {
                val base = r * yRowStride
                for (col in 0 until w) {
                    val v = if (r == barRow) 235 else stripe(col + shift)
                    yBuf.put(base + col * yPixStride, v.toByte())
                }
            }
        }

        val uvW = w / 2
        val uvH = h / 2
        var uvBytes = 0

        if (image.planes.size >= 3) {
            // 常见情形：I420，U / V 各占一个平面
            for (pi in 1..2) {
                val p = image.planes[pi]
                val buf = p.buffer
                val rowStride = p.rowStride
                val pixStride = p.pixelStride
                for (r in 0 until uvH) {
                    val base = r * rowStride
                    for (col in 0 until uvW) {
                        val x = col * 2 + shift
                        val v = if (pi == 1) chromaU(x) else chromaV(x)
                        buf.put(base + col * pixStride, v.toByte())
                    }
                }
                uvBytes += rowStride * uvH
            }
        } else if (image.planes.size == 2) {
            // NV12 / NV21：U 和 V 交错在同一个平面里，pixelStride 一般是 2
            val p = image.planes[1]
            val buf = p.buffer
            val rowStride = p.rowStride
            val pixStride = p.pixelStride.coerceAtLeast(2)
            for (r in 0 until uvH) {
                val base = r * rowStride
                for (col in 0 until uvW) {
                    val x = col * 2 + shift
                    buf.put(base + col * pixStride, chromaU(x).toByte())
                    buf.put(base + col * pixStride + 1, chromaV(x).toByte())
                }
            }
            uvBytes += rowStride * uvH
        } else {
            // 只有一个平面：不该发生，但不要因此崩掉整条链
            Log.w(TAG, "输入图像只有 ${image.planes.size} 个平面，跳过色度填充")
        }

        // 帧大小必须是 YUV420 的语义大小（W×H×1.5），不能按 rowStride 累加。
        // 这台 MTK 设备给 U/V 平面报的 rowStride 与 Y 相同（1280），按 stride
        // 累加会得到 1843200 = 2×帧大小，queueInputBuffer 直接抛
        // "buffer offset and size goes beyond the capacity"（cap=1382400），
        // 一帧都进不去，表现就是全黑且没有任何异常冒到界面上。
        if (uvBytes == 0) {
            Log.w(TAG, "色度平面未填充，planes=${image.planes.size}")
        }
        return w * h * 3 / 2
    }

    /** 亮度条纹：16 级灰阶循环。 */
    private fun stripe(x: Int): Int {
        val t = (x / 16) % 16
        return 40 + t * 12
    }

    /** 色度：让条纹带颜色，肉眼能看出是「彩色斜纹在动」而不是黑白噪点。 */
    private fun chromaU(x: Int): Int = (128 + ((x / 16) % 16 - 8) * 6).coerceIn(16, 240)

    private fun chromaV(x: Int): Int = (128 - ((x / 32) % 16 - 8) * 6).coerceIn(16, 240)

    companion object {
        private const val TAG = "AndroidShareLoop"
    }
}
