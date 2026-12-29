package com.androidshare.share

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 通信共享（通话 / 短信 / SIM 状态）的载荷编解码。
 *
 * 走的是 app 层：手机用公开 API 读自己的通话与短信，经 CSHR 连接推给平板；
 * 平板上的操作回推给手机执行。不需要 root，也不碰 HAL。
 *
 * 为什么不用 JSON：一是项目里投屏载荷已经是小端二进制，两套风格并存不好维护；
 * 二是 `org.json` 只有 Android 上有，纯 JVM 单测跑不起来，而这一层的正确性
 * 恰恰最该在编译期就被测住。
 *
 * 载荷外层不带长度，长度由 CSHR 帧头（docs/02-protocol.md §3）给出。
 * 首字节恒为 [op]，其余按 op 各自定义。
 *
 * 字符串统一 UTF-8、前缀 2 字节长度（小端），单串上限 65535 字节。
 * 短信正文实测最长约 1400 字节（长短信拼接后），余量足够。
 */
object ShareMsg {

    // ------------------------------------------------------------ op 定义

    /** 手机 -> 平板：SIM 卡状态。 */
    const val OP_SIM = 0x01

    /** 手机 -> 平板：通话状态变化。 */
    const val OP_CALL = 0x02

    /** 手机 -> 平板：新到短信。 */
    const val OP_SMS = 0x03

    /** 手机 -> 平板：信号强度变化。 */
    const val OP_SIGNAL = 0x04

    /** 平板 -> 手机：拨号。 */
    const val OP_DIAL = 0x11

    /** 平板 -> 手机：挂断。 */
    const val OP_HANGUP = 0x12

    /** 平板 -> 手机：接听。 */
    const val OP_ANSWER = 0x13

    /** 平板 -> 手机：发送短信。 */
    const val OP_SMS_SEND = 0x14

    /** 平板 -> 手机：请求全量同步（SIM + 通话 + 最近短信）。 */
    const val OP_SYNC = 0x15

    /**
     * 投屏控制（无载荷，只带 op 首字节）。
     *
     * 投屏本身走独立的一条连接（7301，视频帧不适合塞进这条业务通道），
     * 但"谁让谁开始"必须走这条已经建好的通道：
     *  - 平板点投屏 → [OP_CAST_REQ] 让手机去要采集授权；
     *  - 手机开始采集前 → [OP_CAST_OFFER] 告诉平板先把监听端立起来；
     *  - 任一方停止 → [OP_CAST_STOP]。
     * 缺了这三条信令，两端只能各点各的：手机点了平板没在听，平板点了手机没在采，
     * 表现就是"投屏不正常"。
     */
    const val OP_CAST_REQ = 0x16

    /** 手机 -> 平板：我马上开始发画面，你把 7301 监听起来。 */
    const val OP_CAST_OFFER = 0x17

    /** 任一方 -> 对方：这轮投屏结束了。 */
    const val OP_CAST_STOP = 0x18

    /** 手机 -> 平板：应答任意请求。 */
    const val OP_RESULT = 0x20

    // ------------------------------------------------------------ 通话状态

    const val CALL_IDLE = 0
    const val CALL_RINGING = 1
    const val CALL_OFFHOOK = 2

    /**
     * 只在本机用（不上线传输）：从自带拨号器拨出去、还没拿到手机侧回音时的状态。
     * 手机侧只会推 IDLE/RINGING/OFFHOOK 这三种，所以这里用 3 不会撞。
     */
    const val CALL_DIALING = 3

    // ------------------------------------------------------------ 数据类

    data class SimState(
        val slot: Int,
        /** 直传 `TelephonyManager.SIM_STATE_*`，见注释表。 */
        val simState: Int,
        val signalLevel: Int,
        val carrier: String,
        val number: String,
        /**
         * 卡身份三件套。Android 10+ 把 ICCID / IMSI 对普通应用屏蔽了
         * （`getSimSerialNumber()` / `getSubscriberId()` 恒返回空），
         * 只有 root 能读到；取不到就是空串，接收端按"未知"处理。
         *
         * 追加在尾部，老版本帧解到 [number] 就结束，靠 [decodeSim] 的
         * 剩余长度判断兜住，不会把老帧解崩。
         */
        val iccid: String = "",
        val imsi: String = "",
        val mcc: String = "",
        val mnc: String = "",
    )

    data class CallState(
        val state: Int,
        val slot: Int,
        val durationMs: Long,
        val number: String,
        val displayName: String,
    )

    data class SmsItem(
        val id: Long,
        val tsMillis: Long,
        val slot: Int,
        val address: String,
        val body: String,
    )

    data class Signal(
        val slot: Int,
        val level: Int,
        /** 信号强度，单位 dBm，恒为负数（-50 强、-110 弱）。 */
        val dBm: Int,
    )

    data class Dial(val reqId: Int, val slot: Int, val number: String)

    data class Hangup(val reqId: Int)

    data class Answer(val reqId: Int)

    data class SmsSend(val reqId: Int, val slot: Int, val number: String, val body: String)

    data class Sync(val reqId: Int)

    data class Result(val reqId: Int, val reqOp: Int, val ok: Boolean, val err: String)

    // ------------------------------------------------------------ 辅助

    private fun ByteBuffer.putStr(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        // 超长在这里就拦下，别让它跑到对端才被拒
        require(b.size <= 0xFFFF) { "字符串过长：${b.size} 字节，上限 65535" }
        putShort(b.size.toShort())
        put(b)
    }

    private fun ByteBuffer.getStr(): String {
        val n = short.toInt() and 0xFFFF      // short 是有符号的，不脱符号会读出负数长度
        require(n <= remaining()) { "字符串长度 $n 超出剩余 ${remaining()} 字节" }
        val b = ByteArray(n)
        get(b)
        return String(b, Charsets.UTF_8)
    }

    /** 只取首字节判 op，不改动传入数组。 */
    fun opOf(payload: ByteArray): Int =
        if (payload.isEmpty()) -1 else payload[0].toInt() and 0xFF

    private fun alloc(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * 只取已写入的部分。容量给多给少只影响分配、不影响载荷：多给的部分
     * 如果直接 `array()` 会变成尾部一串零字节被发出去，对端虽然不会多读，
     * 但字节级对拍和长度断言都会被这串零搞乱。
     */
    private fun ByteBuffer.done(): ByteArray = array().copyOf(position())

    private fun wrap(payload: ByteArray, skipOp: Boolean = true): ByteBuffer {
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        if (skipOp) b.get()
        return b
    }

    // ------------------------------------------------------------ 编码

    fun encodeSim(v: SimState): ByteArray {
        val b = alloc(4 + 2 + v.carrier.toByteArray(Charsets.UTF_8).size + 2 +
                v.number.toByteArray(Charsets.UTF_8).size +
                8 + v.iccid.toByteArray(Charsets.UTF_8).size +
                v.imsi.toByteArray(Charsets.UTF_8).size +
                v.mcc.toByteArray(Charsets.UTF_8).size +
                v.mnc.toByteArray(Charsets.UTF_8).size)
        b.put(OP_SIM.toByte())
        b.put(v.slot.toByte())
        b.put(v.simState.toByte())
        b.put(v.signalLevel.toByte())
        b.putStr(v.carrier)
        b.putStr(v.number)
        b.putStr(v.iccid)
        b.putStr(v.imsi)
        b.putStr(v.mcc)
        b.putStr(v.mnc)
        return b.done()
    }

    fun encodeCall(v: CallState): ByteArray {
        val b = alloc(1 + 3 + 4 + 8 + v.number.toByteArray(Charsets.UTF_8).size +
                v.displayName.toByteArray(Charsets.UTF_8).size)
        b.put(OP_CALL.toByte())
        b.put(v.state.toByte())
        b.put(v.slot.toByte())
        b.put(0)
        b.putInt((v.durationMs / 1000).toInt())   // 秒，够用 136 年
        b.putStr(v.number)
        b.putStr(v.displayName)
        return b.done()
    }

    fun encodeSms(v: SmsItem): ByteArray {
        val b = alloc(1 + 4 + 8 + 1 + 4 + v.address.toByteArray(Charsets.UTF_8).size +
                v.body.toByteArray(Charsets.UTF_8).size)
        b.put(OP_SMS.toByte())
        b.putInt(v.id.toInt())
        b.putLong(v.tsMillis)
        b.put(v.slot.toByte())
        b.putStr(v.address)
        b.putStr(v.body)
        return b.done()
    }

    fun encodeSignal(v: Signal): ByteArray {
        val b = alloc(4)
        b.put(OP_SIGNAL.toByte())
        b.put(v.slot.toByte())
        b.put(v.level.toByte())
        b.put(v.dBm.toByte())        // dBm 为负，byte 直接承载 -128..127
        return b.done()
    }

    fun encodeDial(v: Dial): ByteArray {
        val b = alloc(4 + 4 + v.number.toByteArray(Charsets.UTF_8).size)
        b.put(OP_DIAL.toByte())
        b.putShort(v.reqId.toShort())
        b.put(v.slot.toByte())
        b.put(0)
        b.putStr(v.number)
        return b.done()
    }

    fun encodeHangup(v: Hangup): ByteArray = alloc(3).put(OP_HANGUP.toByte())
        .putShort(v.reqId.toShort()).done()

    fun encodeAnswer(v: Answer): ByteArray = alloc(3).put(OP_ANSWER.toByte())
        .putShort(v.reqId.toShort()).done()

    fun encodeSmsSend(v: SmsSend): ByteArray {
        // 1 op + 2 reqId + 1 slot + 1 保留 + (2+号码) + (2+正文)
        val b = alloc(9 + v.number.toByteArray(Charsets.UTF_8).size +
                v.body.toByteArray(Charsets.UTF_8).size)
        b.put(OP_SMS_SEND.toByte())
        b.putShort(v.reqId.toShort())
        b.put(v.slot.toByte())
        b.put(0)
        b.putStr(v.number)
        b.putStr(v.body)
        return b.done()
    }

    fun encodeSync(v: Sync): ByteArray = alloc(3).put(OP_SYNC.toByte()).done()

    /** 投屏控制帧没有载荷，序号与 op 各一字节：够用来在日志里对上，也不占带宽。 */
    fun encodeCast(op: Int, seq: Int): ByteArray =
        alloc(3).put(op.toByte()).put((seq and 0xFF).toByte()).done()

    fun castSeqOf(payload: ByteArray): Int =
        if (payload.size >= 2) payload[1].toInt() and 0xFF else 0

    fun encodeResult(v: Result): ByteArray {
        val b = alloc(5 + 2 + v.err.toByteArray(Charsets.UTF_8).size)
        b.put(OP_RESULT.toByte())
        b.putShort(v.reqId.toShort())
        b.put(v.reqOp.toByte())
        b.put(if (v.ok) 1 else 0)
        b.putStr(v.err)
        return b.done()
    }

    // ------------------------------------------------------------ 解码

    fun decodeSim(payload: ByteArray): SimState {
        val b = wrap(payload)
        val slot = b.get().toInt() and 0xFF
        val simState = b.get().toInt() and 0xFF
        val signalLevel = b.get().toInt() and 0xFF
        val carrier = b.getStr()
        val number = b.getStr()
        // 卡身份是后加的：老版本帧解到这里已经没有剩余字节，缺省当未知
        fun optStr() = if (b.remaining() > 0) b.getStr() else ""
        return SimState(
            slot = slot,
            simState = simState,
            signalLevel = signalLevel,
            carrier = carrier,
            number = number,
            iccid = optStr(),
            imsi = optStr(),
            mcc = optStr(),
            mnc = optStr(),
        )
    }

    fun decodeCall(payload: ByteArray): CallState {
        val b = wrap(payload)
        val state = b.get().toInt() and 0xFF
        val slot = b.get().toInt() and 0xFF
        b.get()                               // 保留位
        val durSec = b.int.toLong()
        return CallState(
            state = state,
            slot = slot,
            durationMs = durSec * 1000,
            number = b.getStr(),
            displayName = b.getStr(),
        )
    }

    fun decodeSms(payload: ByteArray): SmsItem {
        val b = wrap(payload)
        val id = b.int.toLong() and 0xFFFFFFFFL   // 按无符号还原，避免高位短信 id 变负
        return SmsItem(
            id = id,
            tsMillis = b.long,
            slot = b.get().toInt() and 0xFF,
            address = b.getStr(),
            body = b.getStr(),
        )
    }

    fun decodeSignal(payload: ByteArray): Signal {
        val b = wrap(payload)
        return Signal(
            slot = b.get().toInt() and 0xFF,
            level = b.get().toInt() and 0xFF,
            dBm = b.get().toInt(),            // 有符号，不要 and 0xFF
        )
    }

    fun decodeDial(payload: ByteArray): Dial {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val slot = b.get().toInt() and 0xFF
        b.get()
        return Dial(reqId, slot, b.getStr())
    }

    fun decodeHangup(payload: ByteArray): Hangup =
        Hangup(wrap(payload).short.toInt() and 0xFFFF)

    fun decodeAnswer(payload: ByteArray): Answer =
        Answer(wrap(payload).short.toInt() and 0xFFFF)

    fun decodeSmsSend(payload: ByteArray): SmsSend {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val slot = b.get().toInt() and 0xFF
        b.get()
        return SmsSend(reqId, slot, b.getStr(), b.getStr())
    }

    fun decodeSync(payload: ByteArray): Sync =
        Sync(wrap(payload).short.toInt() and 0xFFFF)

    fun decodeResult(payload: ByteArray): Result {
        val b = wrap(payload)
        val reqId = b.short.toInt() and 0xFFFF
        val reqOp = b.get().toInt() and 0xFF
        val ok = (b.get().toInt() and 0xFF) != 0
        return Result(reqId, reqOp, ok, b.getStr())
    }
}
