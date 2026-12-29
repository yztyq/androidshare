package com.androidshare.video

/**
 * 分片重组器（平板侧）。逐条移植 tools/display-check/assembler.py，两者的
 * 行为必须一致——PC 上把逻辑验过，再搬到平板上就不必重复调试。
 *
 * 两条硬约束来自 docs/02-protocol.md §6.2：
 *   1. 一帧收齐才送解码器，缺片整帧丢
 *   2. 丢帧要发 KEYFRAME_REQ，且等待期间不重复发
 */
class FrameAssembler(
    private val codec: Int = Cshr.CODEC_H264,
    /** 传输走 TCP，分片必然有序；置 false 可容忍乱序（仅调试用）。 */
    private val ordered: Boolean = true,
) {

    data class Stats(
        var framesOk: Int = 0,
        var framesDroppedIncomplete: Int = 0,
        var framesLost: Int = 0,
        var framesSkipped: Int = 0,
        var fragsLate: Int = 0,
        var fragsDup: Int = 0,
        var fragsBad: Int = 0,
        var fragsGap: Int = 0,
        var keyframeReqs: Int = 0,
        var rootFrames: Int = 0,
    )

    /** 收齐的一帧。nal 是完整 Annex-B 字节流。 */
    data class Frame(
        val frameSeq: Int,
        val ptsUs: Long,
        val nal: ByteArray,
        val fragCount: Int,
        val isEntry: Boolean,
        val hasSps: Boolean,
    )

    val stats = Stats()

    private var seq: Int = -1
    private var high: Int = -1
    private var pts: Long = 0
    private var count: Int = 0
    private val parts = HashMap<Int, ByteArray>()

    private var keyReqSeq = 0
    private var keyPending = false
    private var waitingKey = true

    /**
     * 喂一片 VIDEO_FRAME 载荷（含 24 字节头）。
     *
     * @return Pair(收齐的帧或 null, 需要发出的 KEYFRAME_REQ 载荷或 null)
     */
    fun push(payload: ByteArray): Pair<Frame?, ByteArray?> {
        val h = parseHeader(payload) ?: run {
            stats.fragsBad++
            return null to null
        }

        val s = h.frameSeq
        val idx = h.fragIndex
        val cnt = h.fragCount

        if (cnt <= 0 || idx < 0 || idx >= cnt) {
            stats.fragsBad++
            return null to null
        }
        if (cnt > 1 && h.fragLen > Cshr.MAX_FRAG) {
            stats.fragsBad++
            return null to null
        }

        if (s < high) {
            stats.fragsLate++
            return null to null
        }

        if (s > high) {
            if (high >= 0 && s != high + 1) {
                stats.framesLost += s - high - 1
                waitingKey = true
            }
            high = s
            if (seq >= 0) abandonCurrent()
            resetSlot(s)
            pts = h.ptsUs
            count = cnt
        } else if (seq < 0) {
            // 同一帧号但这一帧已经完成：重发的片
            stats.fragsDup++
            return null to null
        } else if (cnt != count) {
            stats.fragsBad++
            abandonCurrent()
            return null to nextKeyReq()
        }

        if (parts.containsKey(idx)) {
            stats.fragsDup++
            return null to null
        }

        if (ordered && parts.isNotEmpty()) {
            val maxIdx = parts.keys.maxOrNull() ?: -1
            if (idx > maxIdx + 1) {
                stats.fragsGap++
                abandonCurrent()
                return null to nextKeyReq()
            }
        }

        parts[idx] = payload.copyOfRange(Cshr.FRAME_HEADER_SIZE, Cshr.FRAME_HEADER_SIZE + h.fragLen)

        if (parts.size != count) return null to null

        var nal = ByteArray(0)
        for (i in 0 until count) {
            val p = parts[i] ?: run {
                stats.fragsBad++
                abandonCurrent()
                return null to nextKeyReq()
            }
            nal += p
        }

        val entry = Cshr.isEntryPoint(nal, codec)
        val hasSps = countParamSets(nal) > 0
        val frame = Frame(s, pts, nal, count, entry, hasSps)

        resetSlot(-1)
        stats.framesOk++

        if (entry) {
            stats.rootFrames++
            waitingKey = false
            keyPending = false
            return frame to null
        }

        if (waitingKey) {
            stats.framesSkipped++
            return null to nextKeyReq()
        }

        return frame to null
    }

    /** 收尾：挂着的半帧判死，必要时请求 IDR。 */
    fun flush(): ByteArray? {
        if (seq >= 0 && parts.isNotEmpty()) {
            abandonCurrent()
            return nextKeyReq()
        }
        return null
    }

    // ------------------------------------------------------------ 内部

    private data class Header(
        val ptsUs: Long, val frameSeq: Int, val fragIndex: Int,
        val fragCount: Int, val fragLen: Int,
    )

    private fun parseHeader(buf: ByteArray): Header? {
        if (buf.size < Cshr.FRAME_HEADER_SIZE) return null
        val b = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val pts = b.long
        val s = b.int
        val idx = b.int
        val cnt = b.int
        val len = b.int
        if (len < 0 || len > Cshr.MAX_FRAG || buf.size < Cshr.FRAME_HEADER_SIZE + len) return null
        return Header(pts, s, idx, cnt, len)
    }

    private fun resetSlot(s: Int) {
        seq = s
        parts.clear()
        count = 0
    }

    private fun abandonCurrent() {
        if (seq >= 0 && parts.isNotEmpty()) stats.framesDroppedIncomplete++
        resetSlot(-1)
        waitingKey = true
    }

    private fun nextKeyReq(): ByteArray? {
        if (keyPending) return null
        keyPending = true
        keyReqSeq++
        stats.keyframeReqs++
        return Cshr.encodeKeyframeReq(keyReqSeq)
    }

    private fun countParamSets(frame: ByteArray): Int {
        var n = 0
        Cshr.forEachNal(frame, codec) { t, _ ->
            // 只算 SPS：和 Python 侧 has_sps 的判定范围一致。
            // 把 PPS 也算进来会让「只有 PPS 没有 SPS」的畸形帧被判成可起播。
            val isSps = if (codec == Cshr.CODEC_H265) (t == 32 || t == 33) else (t == 7)
            if (isSps) n++
        }
        return n
    }
}
