package com.androidshare.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.nio.ByteBuffer

/**
 * 平板侧 H.264/H.265 解码器，直出 Surface。
 *
 * 只做三件事：把收齐的整帧喂进 MediaCodec、把输出丢到 Surface、出错时重建
 * 并请求 IDR。不碰 ByteBuffer 输出——那条路要多一次拷贝且必掉帧。
 *
 * 前置：必须等 Surface 可用（SurfaceHolder 回调）后再 [start]。
 */
class VideoDecoder(
    private val config: VideoConfig,
    private val surface: Surface,
    /** 解码器重建后需要一个新的 IDR 才能继续，由调用方发 KEYFRAME_REQ。 */
    private val onNeedKeyframe: () -> Unit,
) {

    private val mime: String =
        if (config.codec == Cshr.CODEC_H265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC

    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()

    /**
     * 一把锁管住解码器的生命周期。
     *
     * 喂帧在链路线程上跑，`start()/release()` 在界面线程上跑（窗口创建、配置变更、
     * 关窗）。两边不加锁时会出现"喂帧拿到 codec 的同时，界面线程把它 stop/release 了"，
     * 报 `IllegalStateException: Invalid to call during stop(); only valid in executing
     * state` 与 `codec is released already` —— 表现就是投屏第一秒黑屏/花屏，
     * 停一下再开第二次才正常。
     */
    private val lock = Any()

    /** 喂进去 / 被丢掉 / 渲染出去的帧数，用来区分「没收到」「收到但进不去」「进去了没渲染」。 */
    var fedFrames = 0L
        private set
    var droppedFrames = 0L
        private set
    var renderedFrames = 0L
        private set

    /** 整帧上限：1080p 的 IDR 约 100~200 KB，留 4 倍余量。 */
    private val maxInputSize = 1 shl 21

    fun start(entryFrame: ByteArray? = null) = synchronized(lock) {
        releaseLocked()

        val fmt = MediaFormat.createVideoFormat(mime, config.width, config.height)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)

        // 从 IDR 帧里取 SPS/PPS 作为 csd-0，解码器不必依赖流内首个参数集
        if (entryFrame != null) {
            val csd = Cshr.extractCsd(entryFrame, config.codec)
            if (csd.isNotEmpty()) {
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }

        val c = MediaCodec.createDecoderByType(mime)
        try {
            c.configure(fmt, surface, null, 0)
            c.start()
        } catch (t: Throwable) {
            // configure/start 失败要把半成品收掉，否则下一次 start 会拿到一个坏句柄
            runCatching { c.stop() }
            runCatching { c.release() }
            onNeedKeyframe()
            return
        }
        codec = c
    }

    /**
     * 喂一整帧（Annex-B，含起始码）。
     *
     * 返回 false 表示这一帧没进解码器（输入缓冲拿不到或超长），调用方应把它
     * 当作丢弃处理；不要重试同一帧，解码器会自己等下一个入口帧。
     */
    fun feed(nal: ByteArray, ptsUs: Long): Boolean = synchronized(lock) {
        val c = codec ?: return false

        if (nal.size > maxInputSize) return false

        val inIdx = try {
            c.dequeueInputBuffer(10_000)
        } catch (e: Exception) {
            restartLocked()
            return false
        }
        if (inIdx < 0) {
            droppedFrames++
            return false
        }

        try {
            val buf = c.getInputBuffer(inIdx)
            if (buf == null) {
                // 把拿到的输入槽还回去，不要吞掉
                c.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                droppedFrames++
                return false
            }
            buf.clear()
            buf.put(nal)
            c.queueInputBuffer(inIdx, 0, nal.size, ptsUs, 0)
        } catch (e: Exception) {
            restartLocked()
            droppedFrames++
            return false
        }

        fedFrames++
        drainLocked()
        return true
    }

    /** 把已解码的输出全部刷到 Surface。必须每帧调用，否则输出缓冲会耗尽。 */
    fun drain() = synchronized(lock) { drainLocked() }

    private fun drainLocked() {
        val c = codec ?: return
        while (true) {
            val outIdx = try {
                c.dequeueOutputBuffer(info, 0)
            } catch (e: Exception) {
                restartLocked()
                return
            }

            when {
                outIdx >= 0 -> {
                    // Surface 输出模式下 info.size 常为 0，但仍是要渲染的一帧，
                    // 一律 render=true，否则画面不动
                    c.releaseOutputBuffer(outIdx, true)
                    renderedFrames++
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // 编码端换了分辨率/色彩，Surface 会自动适配，这里只记录
                }
                else -> return
            }
        }
    }

    private fun restartLocked() {
        releaseLocked()
        codec = null
        onNeedKeyframe()
    }

    fun release() = synchronized(lock) { releaseLocked() }

    private fun releaseLocked() {
        // 只在 executing 状态才 stop（configure 之后没 start 的、已经 stop 过的都会抛）
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
    }

    companion object {
        /** 采集侧该用的档位（手机端配置时参考，见 docs/07-display-share.md §5）。 */
        fun suggestedConfig(width: Int, height: Int): VideoConfig {
            val longSide = maxOf(width, height)
            val scale = minOf(1.0f, 1920f / longSide)
            val w = (width * scale).toInt() / 2 * 2
            val h = (height * scale).toInt() / 2 * 2
            val bitrate = if (longSide >= 1920) 6_000_000 else 3_000_000
            return VideoConfig(
                width = w,
                height = h,
                bitrate = bitrate,
                fps = 30,
                gopFrames = 30,
                codec = Cshr.CODEC_H264,
                profile = Cshr.PROFILE_BASELINE,
            )
        }
    }
}
