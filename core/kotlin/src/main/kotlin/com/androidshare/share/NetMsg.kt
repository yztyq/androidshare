package com.androidshare.share

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 网络共享（隧道）的载荷编解码。
 *
 * 为什么是隧道而不是热点：热点要求平板断开它自己的 Wi-Fi，而平板与手机之间
 * 投屏、通信共享全靠那条局域网 TCP，一断全断；隧道让平板继续用 Wi-Fi 连局域网、
 * 只有上网流量进 tun，两条路并存。两端都不需要 root。
 *
 * 数据流：
 *  平板 tun 里出现一条 TCP → 分配 streamId → NET_OPEN(host, port) → 手机建真实 socket
 *  双向数据 → NET_DATA(streamId, bytes)
 *  任一端结束 → NET_CLOSE(streamId, reason)
 *  DNS 单独走 NET_DNS：tun 里的 UDP/53 无连接，不能照搬 TCP 流。
 *
 * 与 [ShareMsg] 同风格：小端、首字节 op、字符串 2 字节 UTF-8 长度前缀。
 * 不做二次加密与鉴权——链路本身已经由 CSHR 负责。
 */
object NetMsg {

    // ------------------------------------------------------------ op

    /** 平板 -> 手机：请帮我连 host:port。 */
    const val OP_OPEN_REQ = 0x01

    /** 手机 -> 平板：连上了没有。 */
    const val OP_OPEN_RESP = 0x02

    /** 双向：这条流上的字节。 */
    const val OP_DATA = 0x03

    /** 双向：这条流结束。 */
    const val OP_CLOSE = 0x04

    /** 平板 -> 手机：查一个域名。 */
    const val OP_DNS_REQ = 0x05

    /** 手机 -> 平板：域名解析结果。 */
    const val OP_DNS_RESP = 0x06

    // ------------------------------------------------------------ 地址类型
    // 与 SOCKS5 的 ATYP 取同值，两端可以复用同一套解析，少一份特例。

    const val AT_IPV4 = 0x01
    const val AT_DOMAIN = 0x03

    // ------------------------------------------------------------ 关闭原因

    const val CLOSE_NORMAL = 0      // 本端读完/写完后主动关
    const val CLOSE_PEER_EOF = 1    // 对端 FIN
    const val CLOSE_REFUSED = 2     // 连接被拒 / 不可达
    const val CLOSE_TIMEOUT = 3
    const val CLOSE_ERROR = 4
    const val CLOSE_STREAM_LIMIT = 5

    const val MAX_STREAM_ID = 0xFFFF

    // ------------------------------------------------------------ 数据类

    data class OpenReq(val streamId: Int, val host: String, val port: Int)

    data class OpenResp(val streamId: Int, val ok: Boolean, val err: String)

    /** 带 ByteArray 的不能靠 data class 自动生成的 equals，必须按内容比。 */
    class DataChunk(val streamId: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is DataChunk && other.streamId == streamId && other.data.contentEquals(data)

        override fun hashCode(): Int = 31 * streamId + data.contentHashCode()

        override fun toString(): String = "DataChunk($streamId, ${data.size}B)"
    }

    data class Close(val streamId: Int, val reason: Int)

    data class DnsReq(val reqId: Int, val name: String)

    data class DnsResp(val reqId: Int, val ok: Boolean, val ips: List<String>)

    // ------------------------------------------------------------ 辅助

    private fun alloc(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    /** 只取已写入部分，避免多分配的尾部零字节被发出去。 */
    private fun ByteBuffer.done(): ByteArray = array().copyOf(position())

    private fun ByteBuffer.putStr(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        require(b.size <= 0xFFFF) { "字符串过长：${b.size} 字节，上限 65535" }
        putShort(b.size.toShort())
        put(b)
    }

    private fun ByteBuffer.getStr(): String {
        require(remaining() >= 2) { "读字符串长度时只剩 ${remaining()} 字节" }
        val n = short.toInt() and 0xFFFF      // short 有符号，不脱符号会读出负数长度
        require(n <= remaining()) { "字符串长度 $n 超出剩余 ${remaining()} 字节" }
        val b = ByteArray(n)
        get(b)
        return String(b, Charsets.UTF_8)
    }

    private fun wrap(payload: ByteArray): ByteBuffer {
        require(payload.isNotEmpty()) { "空的网络共享载荷" }
        val b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        b.get()                               // 跳过 op
        return b
    }

    /** 只取首字节判 op，不改动传入数组。 */
    fun opOf(payload: ByteArray): Int =
        if (payload.isEmpty()) -1 else payload[0].toInt() and 0xFF

    // ------------------------------------------------------------ 编码

    fun encodeOpenReq(v: OpenReq): ByteArray {
        val isIp = isIpv4(v.host)
        val hostBytes = if (isIp) 4 else 2 + v.host.toByteArray(Charsets.UTF_8).size
        val b = alloc(1 + 2 + 1 + hostBytes + 2)
        b.put(OP_OPEN_REQ.toByte())
        b.putShort(v.streamId.toShort())
        if (isIp) {
            b.put(AT_IPV4.toByte())
            for (x in v.host.split('.')) b.put(x.toInt().toByte())
        } else {
            b.put(AT_DOMAIN.toByte())
            b.putStr(v.host)
        }
        b.putShort(v.port.toShort())
        return b.done()
    }

    fun encodeOpenResp(v: OpenResp): ByteArray {
        val b = alloc(1 + 2 + 1 + 2 + v.err.toByteArray(Charsets.UTF_8).size)
        b.put(OP_OPEN_RESP.toByte())
        b.putShort(v.streamId.toShort())
        b.put(if (v.ok) 1 else 0)
        b.putStr(v.err)
        return b.done()
    }

    /** 完整 NET_DATA 载荷（含 op）。裸片段不单独给出口，免得两处都拼 op。 */
    fun encodeDataPayload(streamId: Int, data: ByteArray): ByteArray {
        val b = alloc(1 + 2 + data.size)
        b.put(OP_DATA.toByte())
        b.putShort(streamId.toShort())
        b.put(data)
        return b.done()
    }

    fun encodeClose(v: Close): ByteArray {
        val b = alloc(1 + 2 + 1)
        b.put(OP_CLOSE.toByte())
        b.putShort(v.streamId.toShort())
        b.put(v.reason.toByte())
        return b.done()
    }

    fun encodeDnsReq(v: DnsReq): ByteArray {
        val n = v.name.toByteArray(Charsets.UTF_8).size
        val b = alloc(1 + 2 + 2 + n)
        b.put(OP_DNS_REQ.toByte())
        b.putShort(v.reqId.toShort())
        b.putStr(v.name)
        return b.done()
    }

    fun encodeDnsResp(v: DnsResp): ByteArray {
        val ips = v.ips.take(16)
        val b = alloc(1 + 2 + 1 + 1 + ips.size * 4)
        b.put(OP_DNS_RESP.toByte())
        b.putShort(v.reqId.toShort())
        b.put(if (v.ok) 1 else 0)
        b.put(ips.size.toByte())
        for (ip in ips) {
            val p = ip.split('.')
            require(p.size == 4) { "非 IPv4：$ip" }
            for (x in p) b.put(x.toInt().toByte())
        }
        return b.done()
    }

    // ------------------------------------------------------------ 解码

    fun decodeOpenReq(payload: ByteArray): OpenReq {
        val b = wrap(payload)
        require(b.remaining() >= 3) { "NET_OPEN 载荷过短" }
        val sid = b.short.toInt() and 0xFFFF
        val at = b.get().toInt() and 0xFF
        val host = when (at) {
            AT_IPV4 -> {
                require(b.remaining() >= 4) { "IPv4 不足 4 字节" }
                "${b.get().toInt() and 0xFF}.${b.get().toInt() and 0xFF}." +
                    "${b.get().toInt() and 0xFF}.${b.get().toInt() and 0xFF}"
            }
            AT_DOMAIN -> b.getStr()
            else -> throw IllegalArgumentException("未知 addrType $at")
        }
        require(b.remaining() >= 2) { "缺端口" }
        return OpenReq(sid, host, b.short.toInt() and 0xFFFF)
    }

    fun decodeOpenResp(payload: ByteArray): OpenResp {
        val b = wrap(payload)
        require(b.remaining() >= 3) { "NET_OPEN_RESP 载荷过短" }
        val sid = b.short.toInt() and 0xFFFF
        val ok = b.get().toInt() != 0
        val err = if (b.remaining() >= 2) b.getStr() else ""
        return OpenResp(sid, ok, err)
    }

    fun decodeData(payload: ByteArray): DataChunk {
        require(payload.size >= 3) { "NET_DATA 载荷至少 3 字节" }
        val b = ByteBuffer.wrap(payload, 1, payload.size - 1).order(ByteOrder.LITTLE_ENDIAN)
        val sid = b.short.toInt() and 0xFFFF
        val d = ByteArray(b.remaining())
        b.get(d)
        return DataChunk(sid, d)
    }

    fun decodeClose(payload: ByteArray): Close {
        val b = wrap(payload)
        require(b.remaining() >= 2) { "NET_CLOSE 载荷过短" }
        val sid = b.short.toInt() and 0xFFFF
        val reason = if (b.hasRemaining()) b.get().toInt() and 0xFF else CLOSE_NORMAL
        return Close(sid, reason)
    }

    fun decodeDnsReq(payload: ByteArray): DnsReq {
        val b = wrap(payload)
        require(b.remaining() >= 4) { "NET_DNS_REQ 载荷过短" }
        val rid = b.short.toInt() and 0xFFFF
        return DnsReq(rid, b.getStr())
    }

    fun decodeDnsResp(payload: ByteArray): DnsResp {
        val b = wrap(payload)
        require(b.remaining() >= 4) { "NET_DNS_RESP 载荷过短" }
        val rid = b.short.toInt() and 0xFFFF
        val ok = b.get().toInt() != 0
        val count = b.get().toInt() and 0xFF
        val ips = ArrayList<String>(count)
        repeat(count) {
            require(b.remaining() >= 4) { "DNS 应答 IPv4 不足 4 字节" }
            ips += "${b.get().toInt() and 0xFF}.${b.get().toInt() and 0xFF}." +
                "${b.get().toInt() and 0xFF}.${b.get().toInt() and 0xFF}"
        }
        return DnsResp(rid, ok, ips)
    }

    // ------------------------------------------------------------ IPv4 判定

    fun isIpv4(s: String): Boolean {
        val parts = s.split('.')
        if (parts.size != 4) return false
        for (p in parts) {
            if (p.isEmpty() || p.length > 3) return false
            val v = p.toIntOrNull() ?: return false
            if (v < 0 || v > 255) return false
        }
        return true
    }
}
