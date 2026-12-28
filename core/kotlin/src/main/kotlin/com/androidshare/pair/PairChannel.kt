package com.androidshare.pair

/**
 * 配对的传输通道抽象。
 *
 * 配对报文是 MAGIC + type + len + payload 的自定界格式，本质上是一段字节流。
 * 所以通道只要提供"按序写一段字节"和"按序读到一段字节"，上层就能用同一套握手代码——
 * 不管底下是 TCP（同网段手动填 IP）还是 BLE（不依赖任何网络的默认路径）。
 */
interface PairChannel {

    /** 发送一个完整报文。实现可能把它切成多少块、怎么写，上层不用管。 */
    fun write(bytes: ByteArray)

    /**
     * 阻塞取下一个完整报文，超时返回 null。
     * 报文不完整就继续等，不返回半包。
     */
    fun readPacket(timeoutMs: Long): Pair<Int, ByteArray>?

    fun close()
}

/** 配对报文的定界常量，通道实现和 [PairAgent] 共用同一套。 */
object PairWire {
    val MAGIC = byteArrayOf(0x41, 0x53, 0x50, 0x41)   // "ASPA"

    const val PKT_HELLO = 0x01
    const val PKT_CONFIRM = 0x02
    const val PKT_OK = 0x03
    const val PKT_REJECT = 0x04

    /** 单包上限：HELLO 带 P-256 公钥才 170 字节左右，4096 已经非常宽松。 */
    const val MAX_PACKET = 4096

    fun encode(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(4 + 1 + 4 + payload.size)
        System.arraycopy(MAGIC, 0, out, 0, 4)
        out[4] = type.toByte()
        out[5] = (payload.size ushr 24).toByte()
        out[6] = (payload.size ushr 16).toByte()
        out[7] = (payload.size ushr 8).toByte()
        out[8] = payload.size.toByte()
        System.arraycopy(payload, 0, out, 9, payload.size)
        return out
    }
}

/**
 * 把"零散到达的字节"拼成完整报文。
 *
 * BLE 单包只有 volley 到 MTU-3 字节，一个 HELLO 会被切成好几块；
 * TCP 也可能一次读到半个包。两边都走这同一个拼接器，少一套路径就少一类故障。
 */
class PacketAssembler {

    private val buf = java.io.ByteArrayOutputStream(512)

    /** 喂一段字节，返回这次能拼出来的完整报文（可能 0 个或多个）。 */
    @Synchronized
    fun feed(bytes: ByteArray): List<Pair<Int, ByteArray>> {
        buf.write(bytes)
        val out = ArrayList<Pair<Int, ByteArray>>(2)
        val raw = buf.toByteArray()
        var pos = 0
        while (true) {
            if (raw.size - pos < 9) break
            // 找 MAGIC，丢掉的字节说明流已经错位
            if (raw[pos] != 0x41.toByte() || raw[pos + 1] != 0x53.toByte() ||
                raw[pos + 2] != 0x50.toByte() || raw[pos + 3] != 0x41.toByte()
            ) {
                pos++
                continue
            }
            val type = raw[pos + 4].toInt() and 0xFF
            val len = ((raw[pos + 5].toInt() and 0xFF) shl 24) or
                ((raw[pos + 6].toInt() and 0xFF) shl 16) or
                ((raw[pos + 7].toInt() and 0xFF) shl 8) or
                (raw[pos + 8].toInt() and 0xFF)
            if (len < 0 || len > PairWire.MAX_PACKET) {
                pos++
                continue
            }
            if (raw.size - pos < 9 + len) break
            out.add(type to raw.copyOfRange(pos + 9, pos + 9 + len))
            pos += 9 + len
        }
        if (pos > 0) {
            buf.reset()
            if (pos < raw.size) buf.write(raw, pos, raw.size - pos)
        }
        return out
    }

    @Synchronized
    fun clear() = buf.reset()
}
