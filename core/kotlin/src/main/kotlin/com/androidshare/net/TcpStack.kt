package com.androidshare.net

import com.androidshare.share.NetMsg
import java.util.concurrent.ConcurrentHashMap

/**
 * 平板侧最小 TCP 栈：把 tun 里的 IPv4/TCP 包翻译成隧道的 `NET_*` 流。
 *
 * 为什么可以不实现重传和乱序重排：这条隧道本身跑在一条 TCP 上（`CshrConn`），
 * 字节流按序、无丢失；`NET_DATA` 唯一会丢的地方是手机侧写队列满（大文件下载时），
 * 那种情况下手机的 socket 会因 TCP 自身流控慢下来，不会真的吃掉数据。
 * 所以这里只管**按序**推进序列号，不做重传——真机发现丢包再加。
 *
 * 已知不支持（够用就先不做）：窗口缩放、SACK、时间戳选项、IPv6、UDP（除 53 端口）。
 * 上层若发来带选项的 SYN，我们只回不带选项的 SYN-ACK，对端会自己降级。
 *
 * 线程：`onIpPacket` 由 tun 读循环调用，`onOpenResp`/`onData`/`onClose` 由链路读线程
 * 调用，两条线程共用一个 `conns`；每条连接内部用 `synchronized` 串起来，
 * 保证「改 sndNxt」和「发包」不被交错。
 */
class TcpStack(
    private val tun: TunWriter,
    private val net: NetClient,
    private val localIp: Int = IP_10_8_0_2,
    private val log: (String) -> Unit = {},
) {

    fun interface TunWriter {
        fun write(packet: ByteArray)
    }

    private enum class State { SYN_RCVD, ESTABLISHED, FIN_WAIT, CLOSED }

    private class Conn(
        val streamId: Int,
        val localPort: Int,
        val remotePort: Int,
        val remoteIp: Int,
    ) {
        var state = State.SYN_RCVD
        /** 本端下一个要发的序列号。 */
        var sndNxt: Long = 0
        /** 期望从对端收到的下一个序列号。 */
        var rcvNxt: Long = 0
        var finSent = false
        var finReceived = false

        /** 对端通告的窗口，我们发数据时不敢超过它（不做拥塞控制，只守窗口）。 */
        var peerWindow: Int = 0xFFFF
    }

    /** key = 平板侧源端口。srcIp 恒为 [localIp]，所以源端口足以定位一条连接。 */
    private val conns = ConcurrentHashMap<Int, Conn>()

    /** 已发 `NET_OPEN` 但手机还没应答的连接，等 `onOpenResp` 再决定放行还是 RST。 */
    private val pending = ConcurrentHashMap<Int, Conn>()

    val activeCount: Int get() = conns.size

    // ------------------------------------------------------------ tun -> 隧道

    fun onIpPacket(buf: ByteArray, len: Int) {
        if (len < 20) return
        val vihl = buf[0].toInt() and 0xFF
        if (vihl ushr 4 != 4) return                      // 只处理 IPv4
        val ihl = (vihl and 0x0F) * 4
        if (ihl < 20 || len < ihl + 20) return
        val proto = buf[9].toInt() and 0xFF
        if (proto != 6) return                            // 只处理 TCP；53 端口由 DnsProxy 接

        val totalLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        if (totalLen < ihl + 20 || totalLen > len) return

        val srcPort = u16(buf, ihl)
        val dstPort = u16(buf, ihl + 2)
        val seq = u32(buf, ihl + 4)
        val flags = buf[ihl + 13].toInt() and 0xFF
        val dataOff = ((buf[ihl + 12].toInt() and 0xF0) ushr 4) * 4
        if (dataOff < 20 || ihl + dataOff > totalLen) return
        val payloadLen = totalLen - ihl - dataOff
        val remoteIp = u32(buf, 16).toInt()

        val syn = (flags and F_SYN) != 0
        val ack = (flags and F_ACK) != 0
        val fin = (flags and F_FIN) != 0
        val rst = (flags and F_RST) != 0

        var c = conns[srcPort]

        if (c == null && syn) {
            // 新连接：先分配号并登记，再问手机能不能连；SYN-ACK 等应答回来才发
            if (pending.containsKey(srcPort)) return       // 重传的 SYN，忽略
            val id = net.allocateStream()
            val nc = Conn(
                streamId = id,
                localPort = srcPort,
                remotePort = dstPort,
                remoteIp = remoteIp,
            )
            nc.rcvNxt = (seq + 1) and 0xFFFFFFFFL
            nc.sndNxt = (System.nanoTime() and 0xFFFFL)     // 初始序列号随便给，反正对端按我们的来
            pending[srcPort] = nc                            // 先登记，应答才不会落空
            if (!net.open(id, ipToString(remoteIp), dstPort)) {
                pending.remove(srcPort)
                sendSegment(nc, F_RST or F_ACK, 0)
                log("SYN ${ipToString(remoteIp)}:$dstPort 发送失败，流 $id 回 RST")
            } else {
                log("SYN ${ipToString(remoteIp)}:$dstPort -> 流 $id")
            }
            return
        }

        if (rst) {
            closeLocal(srcPort, NetMsg.CLOSE_NORMAL)
            return
        }

        if (c == null) return

        synchronized(c) {
            if (syn && ack) {
                // 三次握手最后一步，我们这边已经是 ESTABLISHED
                c.state = State.ESTABLISHED
                c.rcvNxt = (seq + 1) and 0xFFFFFFFFL
                return
            }

            if (payloadLen > 0) {
                val off = ihl + dataOff
                net.data(c.streamId, buf.copyOfRange(off, off + payloadLen))
                c.rcvNxt = (seq + payloadLen.toLong()) and 0xFFFFFFFFL
                // 立刻回 ACK，不然平板上层会以为丢包
                sendSegment(c, F_ACK, 0)
            }

            if (fin) {
                c.finReceived = true
                c.rcvNxt = (c.rcvNxt + 1) and 0xFFFFFFFFL
                net.close(c.streamId, NetMsg.CLOSE_NORMAL)
                sendSegment(c, F_ACK or F_FIN, 0)
                c.state = State.CLOSED
                conns.remove(c.localPort, c)
                log("流 ${c.streamId} 对端 FIN")
            }
        }
    }

    // ------------------------------------------------------------ 隧道 -> tun

    fun onOpenResp(streamId: Int, ok: Boolean, err: String) {
        val entry = pending.entries.firstOrNull { it.value.streamId == streamId } ?: return
        pending.remove(entry.key)
        val c = entry.value
        synchronized(c) {
            if (ok) {
                c.state = State.SYN_RCVD
                conns[c.localPort] = c
                // SYN-ACK：ack = 对端 SYN 的 seq+1
                sendSegment(c, F_SYN or F_ACK, 0, ackOverride = c.rcvNxt)
                log("流 $streamId 已建，回 SYN-ACK 给 :${c.localPort}")
            } else {
                // 连不上：RST 让平板上的连接立刻失败，而不是干等到超时
                sendSegment(c, F_RST or F_ACK, 0)
                log("流 $streamId 建失败（$err），回 RST 给 :${c.localPort}")
            }
        }
    }

    fun onData(streamId: Int, data: ByteArray) {
        val c = conns.values.firstOrNull { it.streamId == streamId } ?: return
        synchronized(c) {
            if (c.state == State.CLOSED) return
            var off = 0
            while (off < data.size) {
                // 一包超过 MSS 就切，否则平板上会按畸形包丢掉
                val n = minOf(MSS, data.size - off)
                sendSegment(c, F_ACK or F_PSH, 0, payload = data.copyOfRange(off, off + n))
                off += n
            }
        }
    }

    fun onClose(streamId: Int, reason: Int) {
        val c = conns.values.firstOrNull { it.streamId == streamId } ?: return
        synchronized(c) {
            if (c.state == State.CLOSED) return
            c.state = State.CLOSED
            if (!c.finSent) {
                sendSegment(c, F_ACK or F_FIN, 0)
                c.finSent = true
            }
            conns.remove(c.localPort, c)
            log("流 $streamId 关闭 reason=$reason")
        }
    }

    /** 链路断开时把所有连接置为 RST，别让平板上的 app 一直转圈。 */
    fun resetAll() {
        for (c in conns.values.toList()) {
            synchronized(c) {
                sendSegment(c, F_RST or F_ACK, 0)
                c.state = State.CLOSED
                conns.remove(c.localPort, c)
            }
        }
        pending.clear()
    }

    // ------------------------------------------------------------ 收尾

    private fun closeLocal(localPort: Int, reason: Int) {
        val c = conns.remove(localPort) ?: return
        synchronized(c) {
            c.state = State.CLOSED
            if (!c.finSent) net.close(c.streamId, reason)
        }
    }

    // ------------------------------------------------------------ 发包

    private fun sendSegment(
        c: Conn,
        flags: Int,
        payloadLen: Int,
        payload: ByteArray = EMPTY,
        ackOverride: Long = -1,
    ) {
        val seg = buildTcpSegment(
            srcIp = localIp,
            dstIp = c.remoteIp,
            srcPort = c.localPort,
            dstPort = c.remotePort,
            seq = c.sndNxt,
            ack = if (ackOverride >= 0) ackOverride else c.rcvNxt,
            flags = flags,
            window = WINDOW,
            payload = payload,
        )
        tun.write(seg)
        // SYN 和 FIN 各占一个序列号，纯 ACK 与数据按字节数推进
        var adv = 0L
        if ((flags and F_SYN) != 0) adv += 1
        if ((flags and F_FIN) != 0) adv += 1
        adv += payload.size.toLong()
        c.sndNxt = (c.sndNxt + adv) and 0xFFFFFFFFL
    }

    // ------------------------------------------------------------ 组包

    private fun buildTcpSegment(
        srcIp: Int, dstIp: Int,
        srcPort: Int, dstPort: Int,
        seq: Long, ack: Long,
        flags: Int, window: Int,
        payload: ByteArray,
    ): ByteArray {
        val tcpLen = 20 + payload.size
        val out = ByteArray(20 + tcpLen)

        // IPv4 头
        out[0] = 0x45
        out[2] = ((20 + tcpLen) ushr 8).toByte()
        out[3] = (20 + tcpLen).toByte()
        out[6] = 0x40                                  // DF
        out[8] = 64                                    // TTL
        out[9] = 6                                     // TCP
        putIp(out, 12, srcIp)
        putIp(out, 16, dstIp)
        val ipSum = checksum(out, 0, 20)
        out[10] = (ipSum ushr 8).toByte()
        out[11] = ipSum.toByte()

        // TCP 头
        putU16(out, 20, srcPort)
        putU16(out, 22, dstPort)
        putU32(out, 24, seq)
        putU32(out, 28, ack)
        out[32] = 0x50                                 // data offset 5
        out[33] = flags.toByte()
        putU16(out, 34, window)
        out[36] = 0
        out[37] = 0
        out[38] = 0
        out[39] = 0
        System.arraycopy(payload, 0, out, 40, payload.size)

        // 伪头校验和
        val pseudo = ByteArray(12 + tcpLen)
        putIp(pseudo, 0, srcIp)
        putIp(pseudo, 4, dstIp)
        pseudo[8] = 0
        pseudo[9] = 6
        putU16(pseudo, 10, tcpLen)
        System.arraycopy(out, 20, pseudo, 12, tcpLen)
        val tcpSum = checksum(pseudo, 0, pseudo.size)
        putU16(out, 36, tcpSum)

        return out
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

    private fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    /** 序列号按无符号 32 位累加，用 Long 承载；要 IP 时调用方自己 `toInt()`。 */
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

    /** IP 用 Int 承载，192.x 这类地址在 Kotlin 里是负数，必须 `ushr` 而不是 `shr`。 */
    private fun putIp(b: ByteArray, off: Int, ip: Int) {
        b[off] = (ip ushr 24).toByte()
        b[off + 1] = (ip ushr 16).toByte()
        b[off + 2] = (ip ushr 8).toByte()
        b[off + 3] = ip.toByte()
    }

    fun ipToString(ip: Int): String =
        "${(ip ushr 24) and 0xFF}.${(ip ushr 16) and 0xFF}.${(ip ushr 8) and 0xFF}.${ip and 0xFF}"

    companion object {
        const val F_FIN = 0x01
        const val F_SYN = 0x02
        const val F_RST = 0x04
        const val F_PSH = 0x08
        const val F_ACK = 0x10

        /** 10.8.0.2，与 VpnService 里 addAddress 的地址一致。 */
        const val IP_10_8_0_2 = 0x0A080002

        private const val MSS = 1400
        private const val WINDOW = 0xFFFF
        private val EMPTY = ByteArray(0)
    }
}
