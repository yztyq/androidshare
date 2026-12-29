package com.androidshare.video

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * CSHR 投屏通道载荷，逐字段对应 docs/02-protocol.md §6.2 / §6.3。
 *
 * 与 tools/display-check/cshr.py 是同一套定义的两端实现，
 * 任何字段变动必须两边同步，否则分片头会对不上。
 */
object Cshr {

    const val MSG_VIDEO_CONFIG = 0x40
    const val MSG_VIDEO_FRAME = 0x41
    const val MSG_INPUT = 0x42
    const val MSG_KEYFRAME_REQ = 0x43

    const val CODEC_H264 = 0x01
    const val CODEC_H265 = 0x02

    const val PROFILE_BASELINE = 0x42
    const val PROFILE_MAIN = 0x4D
    const val PROFILE_HIGH = 0x64

    /** 单片 NAL 负载上限，避免大包堵塞同一连接上的信令。 */
    const val MAX_FRAG = 60 * 1024

    const val CONFIG_SIZE = 24
    const val FRAME_HEADER_SIZE = 24
    const val INPUT_SIZE = 20

    const val ACT_DOWN = 0x01
    const val ACT_UP = 0x02
    const val ACT_MOVE = 0x03
    const val ACT_CANCEL = 0x04
    const val ACT_KEY = 0x10

    // ------------------------------------------------------------ 编解码

    fun encodeConfig(c: VideoConfig): ByteArray {
        val b = ByteBuffer.allocate(CONFIG_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(c.width)
        b.putInt(c.height)
        b.putInt(c.bitrate)
        b.putInt(c.fps)
        b.putInt(c.gopFrames)
        b.put(c.codec.toByte())
        b.put(c.profile.toByte())
        b.putShort(0)
        return b.array()
    }

    fun decodeConfig(buf: ByteArray, offset: Int = 0): VideoConfig {
        val b = ByteBuffer.wrap(buf, offset, CONFIG_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        return VideoConfig(
            width = b.int,
            height = b.int,
            bitrate = b.int,
            fps = b.int,
            gopFrames = b.int,
            codec = b.get().toInt() and 0xFF,
            profile = b.get().toInt() and 0xFF,
        )
    }

    fun encodeInput(action: Int, pointerId: Int, x: Int, y: Int, keyCode: Int = 0): ByteArray {
        require(x in 0..0xFFFF && y in 0..0xFFFF) { "坐标必须先归一化到 0..65535" }
        val b = ByteBuffer.allocate(INPUT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.put(action.toByte())
        b.put(pointerId.toByte())
        b.putShort(0)
        b.putInt(x)
        b.putInt(y)
        b.putInt(keyCode)
        b.putInt(0)
        return b.array()
    }

    fun encodeKeyframeReq(requestSeq: Int): ByteArray {
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(requestSeq)
        return b.array()
    }

    /** 拼一片 VIDEO_FRAME 载荷（24 字节头 + NAL 分片）。 */
    fun encodeVideoFrame(
        ptsUs: Long,
        frameSeq: Int,
        fragIndex: Int,
        fragCount: Int,
        nal: ByteArray,
    ): ByteArray {
        require(nal.size <= MAX_FRAG) { "单片 ${nal.size} 字节超过上限 $MAX_FRAG" }
        val b = ByteBuffer.allocate(FRAME_HEADER_SIZE + nal.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putLong(ptsUs)
        b.putInt(frameSeq)
        b.putInt(fragIndex)
        b.putInt(fragCount)
        b.putInt(nal.size)
        b.put(nal)
        return b.array()
    }

    /**
     * 把一整帧切成若干 VIDEO_FRAME 载荷，对应 Python 侧 `cshr.split_frame`。
     *
     * 采集端（手机侧）与自环 demo 都走这里，切片规则必须与 Python 一致，
     * 否则两端重组结果对不上。
     */
    fun splitFrame(
        ptsUs: Long,
        frameSeq: Int,
        nal: ByteArray,
        maxFrag: Int = MAX_FRAG,
    ): List<ByteArray> {
        require(nal.isNotEmpty()) { "空帧" }
        require(maxFrag in 1..MAX_FRAG) { "maxFrag 必须在 1..$MAX_FRAG" }

        val count = (nal.size + maxFrag - 1) / maxFrag
        val out = ArrayList<ByteArray>(count)
        for (i in 0 until count) {
            val from = i * maxFrag
            val to = minOf(from + maxFrag, nal.size)
            out.add(encodeVideoFrame(ptsUs, frameSeq, i, count, nal.copyOfRange(from, to)))
        }
        return out
    }

    // ------------------------------------------------------------ NAL 判断

    /** 遍历 Annex-B 里的 NAL 头字节。返回 nalType 与起始偏移。 */
    fun forEachNal(annexb: ByteArray, codec: Int, block: (type: Int, start: Int) -> Unit) {
        var i = 0
        val n = annexb.size
        while (i + 2 < n) {
            if (annexb[i].toInt() == 0 && annexb[i + 1].toInt() == 0) {
                if (annexb[i + 2].toInt() == 1) {
                    val hdr = i + 3
                    if (hdr < n) block(nalType(annexb[hdr].toInt() and 0xFF, codec), i)
                    i = hdr
                    continue
                }
                if (i + 3 < n && annexb[i + 2].toInt() == 0 && annexb[i + 3].toInt() == 1) {
                    val hdr = i + 4
                    if (hdr < n) block(nalType(annexb[hdr].toInt() and 0xFF, codec), i)
                    i = hdr
                    continue
                }
            }
            i++
        }
    }

    private fun nalType(hdr: Int, codec: Int): Int =
        if (codec == CODEC_H265) (hdr shr 1) and 0x3F else hdr and 0x1F

    /** 这一帧能否作为解码入口（从 IDR 起头）。 */
    fun isEntryPoint(frame: ByteArray, codec: Int): Boolean {
        var ok = false
        forEachNal(frame, codec) { t, _ ->
            if (codec == CODEC_H265) {
                if (t in 16..21) ok = true
            } else if (t == 5) ok = true
        }
        return ok
    }

    /** 取出 SPS/PPS（含起始码）作为 MediaFormat 的 csd-0，长度可能为 0。 */
    fun extractCsd(frame: ByteArray, codec: Int): ByteArray {
        val n = frame.size
        var begin = -1
        var end = -1
        var i = 0
        while (i + 2 < n) {
            val sc = if (frame[i].toInt() == 0 && frame[i + 1].toInt() == 0) {
                when {
                    frame[i + 2].toInt() == 1 -> 3
                    i + 3 < n && frame[i + 2].toInt() == 0 && frame[i + 3].toInt() == 1 -> 4
                    else -> 0
                }
            } else 0

            if (sc > 0) {
                val hdrOff = i + sc
                if (hdrOff < n) {
                    val t = nalType(frame[hdrOff].toInt() and 0xFF, codec)
                    val isParam = if (codec == CODEC_H265) (t == 32 || t == 33 || t == 34) else (t == 7 || t == 8)
                    if (isParam && begin < 0) begin = i
                    if (!isParam && begin >= 0 && end < 0) {
                        end = i
                        break
                    }
                }
                i = hdrOff
                continue
            }
            i++
        }
        if (begin < 0) return ByteArray(0)
        if (end < 0) end = n
        return frame.copyOfRange(begin, end)
    }
}

data class VideoConfig(
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val fps: Int,
    val gopFrames: Int,
    val codec: Int = Cshr.CODEC_H264,
    val profile: Int = Cshr.PROFILE_BASELINE,
) {
    /**
     * 两端各发一次，取交集。宽高/码率/帧率服从更保守的一方，GOP 取短；
     * codec 不一致时退回 H.264。
     */
    fun intersect(other: VideoConfig): VideoConfig = VideoConfig(
        width = minOf(width, other.width),
        height = minOf(height, other.height),
        bitrate = minOf(bitrate, other.bitrate),
        fps = minOf(fps, other.fps),
        gopFrames = minOf(gopFrames, other.gopFrames),
        codec = if (codec == other.codec) codec else Cshr.CODEC_H264,
        profile = minOf(profile, other.profile),
    )
}
