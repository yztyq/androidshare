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

        // KEY_FRAME_RATE 只是给编码器的提示，不会真的限流：实测这台 ZTE 在画面
        // 滚动时出到 118 fps / 6.2 Mbps，比配的 30 fps 翻了近四倍。
        //
        // 下面这行是"尽力而为"：KEY_MAX_FPS_TO_ENCODER 在规格上能限制送进编码器
        // 的帧数，但 ZTE A2022 的 c2.mtk.avc.encoder 直接忽略它 —— 加上之后实测
        // 仍是 119 fps，一帧没少。留着的意义只是别的机型可能认这一个键。
        //
        // 真正的限帧做不到，原因在采集方式：VirtualDisplay 直接把画面送进编码器
        // 的 input surface，中间没有我们能插手的环节，帧从哪来、来多少帧全由
        // SurfaceFlinger 决定。要限帧必须让画面先经过一个 ImageReader（或 GL 中转）
        // 再自己按节奏往编码器 buffer 里送 —— 这正是 B 路线（SurfaceControl/shell
        // 抓屏 + buffer input）的形态，届时限帧是顺带的，不用额外做。
        //
        // 现阶段这个"帧率不设上限"是可控的：局域网实测 118 fps / 6.2 Mbps 下平板
        // 解码零丢帧，画面流畅；代价是手机侧耗电与发热偏高，且静止时编码器会自动
        // 掉到 0–2 fps（SurfaceFlinger 不产新帧），长时间挂机并不费电。
        fmt.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, config.fps.toFloat())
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
        var bytes = 0L
        var markMs = System.currentTimeMillis()
        var markFrames = 0
        var markBytes = 0L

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
                    bytes += info.size

                    // 每 2 秒报一次真实出帧率：帧率不对时第一眼要看这里，
                    // 它能把「编码器出不来」和「网络/解码跟不上」区分开。
                    val now = System.currentTimeMillis()
                    val span = now - markMs
                    if (span >= 2000) {
                        val df = frames - markFrames
                        val db = bytes - markBytes
                        Log.i(
                            TAG,
                            "编码统计：%.1f fps  %.0f kbps  累计 %d 帧".format(
                                df * 1000.0 / span, db * 8.0 / span, frames
                            )
                        )
                        markMs = now
                        markFrames = frames
                        markBytes = bytes
                    }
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
