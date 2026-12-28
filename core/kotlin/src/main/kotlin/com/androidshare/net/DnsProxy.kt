package com.androidshare.net

import java.util.concurrent.ConcurrentHashMap

/**
 * 平板侧 DNS 代理：把 tun 里的 UDP/53 查询翻成 `NET_DNS`，拿到 IPv4 列表后
 * **自己拼一条完整 DNS 应答**回写 tun。
 *
 * 为什么必须自己拼：`NET_DNS` 只传域名和结果，手机侧用 `InetAddress` 解析，
 * 中间不留原始报文。平板上的 libc/OkHttp 等的是一个合法 DNS 应答包，
 * 少一个字段它就当解析失败。
 *
 * 只处理 qdcount=1 的常见查询；多问题或带 EDNS 附加段的查询直接不应答，
 * 让上层超时后重试（真实网络里这种查询几乎只出现在探测工具里）。
 */
class DnsProxy(
    private val tun: TcpStack.TunWriter,
    private val net: NetClient,
    private val localIp: Int = TcpStack.IP_10_8_0_2,
    private val ttlSeconds: Int = 60,
    private val log: (String) -> Unit = {},
) {

    private class Pending(
        val dnsId: Int,
        val srcIp: Int,
        val srcPort: Int,
        /** 原样带回的 question 段（qname + qtype + qclass）。 */
        val question: ByteArray,
    )

    private val pending = ConcurrentHashMap<Int, Pending>()

    // ------------------------------------------------------------ tun -> 隧道

    fun onUdpPacket(buf: ByteArray, len: Int) {
        if (len < 20) return
        val vihl = buf[0].toInt() and 0xFF
        if (vihl ushr 4 != 4) return
        val ihl = (vihl and 0x0F) * 4
        if (ihl < 20 || len < ihl + 8) return
        if ((buf[9].toInt() and 0xFF) != 17) return

        val dstPort = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
        if (dstPort != 53) return

        val srcPort = ((buf[ihl].toInt() and 0xFF) shl 8) or (buf[ihl + 1].toInt() and 0xFF)
        val udpLen = ((buf[ihl + 4].toInt() and 0xFF) shl 8) or (buf[ihl + 5].toInt() and 0xFF)
        if (udpLen < 12 || ihl + udpLen > len) return

        val dnsOff = ihl + 8
        val dnsEnd = ihl + udpLen
        if (dnsEnd - dnsOff < 12) return

        val dnsId = ((buf[dnsOff].toInt() and 0xFF) shl 8) or (buf[dnsOff + 1].toInt() and 0xFF)
        val qdcount = ((buf[dnsOff + 4].toInt() and 0xFF) shl 8) or (buf[dnsOff + 5].toInt() and 0xFF)
        if (qdcount != 1) {
            log("DNS 查询 qdcount=$qdcount，不支持")
            return
        }

        val (name, qEnd) = parseQName(buf, dnsOff + 12, dnsEnd)
        if (name.isEmpty() || qEnd + 4 > dnsEnd) {
            log("DNS 查询域名解析失败")
            return
        }

        // question 段 = qname 起、到 qclass 结束（含 qtype 2 字节 + qclass 2 字节）
        val question = buf.copyOfRange(dnsOff + 12, qEnd + 4)
        val srcIp = u32(buf, 12).toInt()

        val reqId = net.dns(name)
        pending[reqId] = Pending(dnsId, srcIp, srcPort, question)
        log("DNS 查 $name -> 请求 $reqId（来自 :$srcPort）")
    }

    // ------------------------------------------------------------ 隧道 -> tun

    fun onDnsResp(reqId: Int, ok: Boolean, ips: List<String>) {
        val p = pending.remove(reqId) ?: return
        if (!ok || ips.isEmpty()) {
            log("DNS 请求 $reqId 无结果")
            return
        }
        val pkt = buildResponse(p, ips)
        tun.write(pkt)
        log("DNS 应答 ${ips.size} 条 -> :${p.srcPort}")
    }

    /** 链路断开：清掉挂着等应答的查询。 */
    fun clear() {
        pending.clear()
    }

    // ------------------------------------------------------------ 组包

    private fun buildResponse(p: Pending, ips: List<String>): ByteArray {
        val usable = ips.take(8)                       // 8 条够用，报文别撑破 MTU
        val dnsLen = 12 + p.question.size + usable.size * 16

        val total = 20 + 8 + dnsLen
        val out = ByteArray(total)

        // IPv4 头
        out[0] = 0x45
        putU16(out, 2, total)
        out[6] = 0x40
        out[8] = 64
        out[9] = 17
        putIp(out, 12, localIp)
        putIp(out, 16, p.srcIp)
        val ipSum = checksum(out, 0, 20)
        putU16(out, 10, ipSum)

        // UDP 头：校验和填 0，IPv4 允许
        putU16(out, 20, 53)
        putU16(out, 22, p.srcPort)
        putU16(out, 24, 8 + dnsLen)
        putU16(out, 26, 0)

        // DNS 报文
        val d = 28
        putU16(out, d, p.dnsId)
        putU16(out, d + 2, 0x8180)        // QR=1 RD=1 RA=1 RCODE=0
        putU16(out, d + 4, 1)             // qdcount
        putU16(out, d + 6, usable.size)   // ancount
        putU16(out, d + 8, 0)
        putU16(out, d + 10, 0)
        System.arraycopy(p.question, 0, out, d + 12, p.question.size)

        var off = d + 12 + p.question.size
        for (ip in usable) {
            out[off] = 0xC0.toByte()      // 指向 question 的域名，省字节
            out[off + 1] = 0x0C
            putU16(out, off + 2, 1)       // type A
            putU16(out, off + 4, 1)       // class IN
            putU32(out, off + 6, ttlSeconds.toLong())
            putU16(out, off + 10, 4)      // rdlength
            val q = ip.split('.')
            out[off + 12] = q[0].toInt().toByte()
            out[off + 13] = q[1].toInt().toByte()
            out[off + 14] = q[2].toInt().toByte()
            out[off + 15] = q[3].toInt().toByte()
            off += 16
        }
        return out
    }

    /** 解析域名标签；不支持压缩指针（查询里正常不出现）。返回域名与读完位置。 */
    private fun parseQName(msg: ByteArray, start: Int, end: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start
        while (i < end) {
            val l = msg[i].toInt() and 0xFF
            if (l == 0) return sb.toString() to (i + 1)
            if (l and 0xC0 != 0) return "" to end        // 压缩指针，放弃这条查询
            if (i + 1 + l > end) return "" to end
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(msg, i + 1, l, Charsets.US_ASCII))
            i += 1 + l
        }
        return "" to end
    }

    // ------------------------------------------------------------ 工具

    private fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xFF) shl 8
        while (sum ushr 16 != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun putU16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 8).toByte()
        b[off + 1] = v.toByte()
    }

    private fun putU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    private fun putIp(b: ByteArray, off: Int, ip: Int) {
        b[off] = (ip ushr 24).toByte()
        b[off + 1] = (ip ushr 16).toByte()
        b[off + 2] = (ip ushr 8).toByte()
        b[off + 3] = ip.toByte()
    }
}
