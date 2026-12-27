package com.androidshare.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.androidshare.video.Cshr
import com.androidshare.video.VideoConfig

/**
 * 手机侧屏幕编码器：编码器开 surface 输入，`VirtualDisplay` 直接把屏幕合成结果
 * 画进这个 surface，编码器自己出 H.264。
 *
 * 这条路径比「读帧 → 转 YUV → 送 ByteBuffer」省掉两次整屏拷贝。1080p 一帧是
 * 3 MB，30 fps 就是 90 MB/s 的纯拷贝开销，走 surface 完全没有这笔账。
 *
 * 输出按 Annex-B；SPS/PPS 通过 `BUFFER_FLAG_CODEC_CONFIG` 单独给出，缓存后在
 * 每个 IDR 前面补一份——解码端起播和重建都靠它。
 */
class ScreenEncoder(
    private val config: VideoConfig,
    private val onSample: (ptsUs: Long, seq: Int, nal: ByteArray, isKey: Boolean) -> Unit,
) {

    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile private var running = false
    private var csd: ByteArray? = null
    private var seq = 0

    /** 必须在 [start] 之前调用，返回的 Surface 交给 VirtualDisplay。 */
    fun createInputSurface(): Surface {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, config.width, config.height)
        fmt.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
        )
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, config.bitrate)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)   // 每秒一个 IDR，丢帧后恢复快
        if (config.codec == Cshr.CODEC_H265) {
            Log.w(TAG, "当前只实现 H.264 采集，按 H.264 配置")
        }

        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec = c
        return c.createInputSurface()
    }

    fun start() {
        val c = codec ?: error("先调 createInputSurface()")
        c.start()
        running = true
        thread = Thread({ drainLoop(c) }, "as-cap-enc").also { it.start() }
        Log.i(TAG, "编码器启动 ${config.width}x${config.height} @${config.fps} ${config.bitrate / 1000}kbps")
    }

    /** 请求编码器插一个 IDR。对端发 KEYFRAME_REQ 时调这个。 */
    fun requestKeyFrame() {
        val c = codec ?: return
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            c.setParameters(b)
            Log.i(TAG, "已请求 IDR")
        } catch (e: Exception) {
            Log.w(TAG, "请求 IDR 失败：$e")
        }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        val c = codec
        codec = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
        Log.i(TAG, "编码器已停止")
    }

    // ------------------------------------------------------------ 输出循环

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var frames = 0

        while (running) {
            val outIdx = try {
                c.dequeueOutputBuffer(info, 10_000)
            } catch (e: Exception) {
                Log.e(TAG, "dequeueOutputBuffer 异常：$e")
                break
            }

            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    Log.i(TAG, "编码器输出格式就绪：${f.getString(MediaFormat.KEY_MIME)} ${f.getInteger(MediaFormat.KEY_WIDTH)}x${f.getInteger(MediaFormat.KEY_HEIGHT)}")
                }
                outIdx >= 0 -> {
                    handleOutput(c, info, outIdx)
                    c.releaseOutputBuffer(outIdx, false)
                    frames++
                    if (frames % 300 == 0) Log.d(TAG, "已编码 $frames 帧")
                }
            }
        }
    }

    private fun handleOutput(c: MediaCodec, info: MediaCodec.BufferInfo, outIdx: Int) {
        if (info.size <= 0) return
        val buf = c.getOutputBuffer(outIdx) ?: return
        val nal = ByteArray(info.size)
        buf.position(info.offset)
        buf.get(nal, 0, info.size)

        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
            csd = nal
            Log.i(TAG, "拿到 CSD ${nal.size} 字节")
            return
        }

        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        val baseCsd = csd
        val payload = if (isKey && baseCsd != null &&
            Cshr.extractCsd(nal, Cshr.CODEC_H264).isEmpty()
        ) {
            baseCsd + nal
        } else {
            nal
        }

        val s = seq
        seq++
        onSample(info.presentationTimeUs, s, payload, isKey)
    }

    companion object {
        private const val TAG = "AndroidShareCap"
    }
}
