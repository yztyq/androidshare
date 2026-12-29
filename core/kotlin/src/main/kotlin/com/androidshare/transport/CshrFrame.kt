package com.androidshare.transport

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * CSHR 帧信封，逐字段对应 docs/02-protocol.md §1 与 Python 侧 `cshr/frame.py`。
 *
 * 所有消息共用这一个 16 字节头，多字节一律小端：
 *
 *     magic(4) version(1) type(1) flags(2) seq(4) length(4)
 */
object CshrFrame {

    /** "CSHR"，4 字节。 */
    val MAGIC = byteArrayOf(0x43, 0x53, 0x48, 0x52)

    const val VERSION = 0x01
    const val HEADER_SIZE = 16
    const val MAX_PAYLOAD = 1 shl 20     // 1 MiB

    // ---- 帧标志位

    /**
     * 载荷尾部带 16 字节 HMAC 完整性标签。
     *
     * 只在会话认证完成后由发送方置位。接收方见位校验、去尾；
     * 认证已强制之后再来不带本位的帧，视为降级攻击，直接断开。
     */
    const val FLAG_MAC = 1 shl 0

    // ---- 消息类型（§2）
    const val HELLO = 0x01
    const val HELLO_ACK = 0x02
    const val PAIR_REQ = 0x03
    const val PAIR_RESP = 0x04
    const val RIL_REQ = 0x10
    const val RIL_RESP = 0x11
    const val RIL_IND = 0x12
    const val DATA = 0x20
    const val AUDIO = 0x21
    const val HEARTBEAT = 0x30
    const val HEARTBEAT_ACK = 0x31
    const val VIDEO_CONFIG = 0x40
    const val VIDEO_FRAME = 0x41
    const val INPUT = 0x42
    const val KEYFRAME_REQ = 0x43

    // ---- 网络共享（隧道）：平板把 tun 里的连接映射成流，手机按流号建真实 socket。
    // 四条都不加密、不做认证，跑在已建立的 CSHR 链路里，安全边界由链路本身负责。
    const val NET_OPEN = 0x50
    const val NET_DATA = 0x51
    const val NET_CLOSE = 0x52
    const val NET_DNS = 0x53

    const val ERROR = 0x7F

    // ---- 错误码（§8）
    const val E_VERSION = 0x01
    const val E_UNPAIRED = 0x02
    const val E_DECRYPT = 0x03
    const val E_REPLAY = 0x04
    const val E_TOO_LARGE = 0x05
    const val E_NO_CAP = 0x06
    const val E_INTERNAL = 0x07

    // ---- 能力位（§3）
    const val CAP_SMS = 1 shl 0
    const val CAP_DATA = 1 shl 1
    const val CAP_VOICE = 1 shl 2
    const val CAP_APDU = 1 shl 3
    const val CAP_MULTISIM = 1 shl 4

    data class Frame(
        val type: Int,
        val seq: Int,
        val payload: ByteArray,
        val flags: Int,
        val version: Int,
    ) {
        fun typeName(): String = nameOf(type)
    }

    fun nameOf(t: Int): String = when (t) {
        HELLO -> "HELLO"
        HELLO_ACK -> "HELLO_ACK"
        PAIR_REQ -> "PAIR_REQ"
        PAIR_RESP -> "PAIR_RESP"
        RIL_REQ -> "RIL_REQ"
        RIL_RESP -> "RIL_RESP"
        RIL_IND -> "RIL_IND"
        DATA -> "DATA"
        AUDIO -> "AUDIO"
        HEARTBEAT -> "HEARTBEAT"
        HEARTBEAT_ACK -> "HEARTBEAT_ACK"
        VIDEO_CONFIG -> "VIDEO_CONFIG"
        VIDEO_FRAME -> "VIDEO_FRAME"
        INPUT -> "INPUT"
        KEYFRAME_REQ -> "KEYFRAME_REQ"
        NET_OPEN -> "NET_OPEN"
        NET_DATA -> "NET_DATA"
        NET_CLOSE -> "NET_CLOSE"
        NET_DNS -> "NET_DNS"
        ERROR -> "ERROR"
        else -> "0x%02X".format(t)
    }

    class ProtocolException(message: String) : IOException(message)

    // ------------------------------------------------------------ 编解码

    fun encode(type: Int, seq: Int, payload: ByteArray = ByteArray(0), flags: Int = 0): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "载荷 ${payload.size} 超过 $MAX_PAYLOAD" }
        val b = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC)
        b.put(VERSION.toByte())
        b.put(type.toByte())
        b.putShort(flags.toShort())
        b.putInt(seq)
        b.putInt(payload.size)
        b.put(payload)
        return b.array()
    }

    /** 解一个完整帧（含头），用于内存内测试。socket 走 [readFrame]。 */
    fun decode(buf: ByteArray): Frame {
        if (buf.size < HEADER_SIZE) throw ProtocolException("帧头不足 16 字节")
        val b = ByteBuffer.wrap(buf, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { b.get(it) }
        if (!magic.contentEquals(MAGIC)) throw ProtocolException("magic 不是 CSHR")
        val version = b.get().toInt() and 0xFF
        val type = b.get().toInt() and 0xFF
        val flags = b.getShort().toInt() and 0xFFFF
        val seq = b.getInt()
        val length = b.getInt()
        if (length < 0 || length > MAX_PAYLOAD) throw ProtocolException("length $length 超限")
        if (buf.size < HEADER_SIZE + length) {
            throw ProtocolException("载荷不足：声明 $length，实收 ${buf.size - HEADER_SIZE}")
        }
        return Frame(type, seq, buf.copyOfRange(HEADER_SIZE, HEADER_SIZE + length), flags, version)
    }

    /** 读满 n 字节；对端关闭抛 [EOFException]。 */
    fun recvExact(input: InputStream, n: Int): ByteArray {
        if (n == 0) return ByteArray(0)
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = input.read(out, got, n - got)
            if (r < 0) throw EOFException("对端关闭")
            got += r
        }
        return out
    }

    /** 从流阻塞读一帧。 */
    fun readFrame(input: InputStream): Frame {
        val head = recvExact(input, HEADER_SIZE)
        val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { b.get(it) }
        if (!magic.contentEquals(MAGIC)) throw ProtocolException("magic 不是 CSHR")
        val version = b.get().toInt() and 0xFF
        val type = b.get().toInt() and 0xFF
        val flags = b.getShort().toInt() and 0xFFFF
        val seq = b.getInt()
        val length = b.getInt()
        if (length < 0 || length > MAX_PAYLOAD) throw ProtocolException("length $length 超限")
        val payload = if (length == 0) ByteArray(0) else recvExact(input, length)
        return Frame(type, seq, payload, flags, version)
    }

    /** ERROR 载荷：1 字节码 + 人类可读说明。 */
    fun errorPayload(code: Int, message: String = ""): ByteArray {
        val m = message.toByteArray(Charsets.UTF_8)
        val out = ByteArray(1 + m.size)
        out[0] = code.toByte()
        System.arraycopy(m, 0, out, 1, m.size)
        return out
    }
}
