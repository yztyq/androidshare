package com.androidshare.net

import com.androidshare.share.NetMsg
import com.androidshare.transport.CshrFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 最小 TCP 栈的自测。这里不跑真连接，而是直接喂构造好的 IP 包，
 * 断言「栈往外发了什么帧 / 往 tun 写了什么包」——栈的全部对外行为就这两条。
 *
 * 重点测三处最容易错的地方：
 *  1. SYN 必须触发 NET_OPEN，且 host/port 解析正确；
 *  2. SYN-ACK 的 ack 必须等于对端 SYN 的 seq+1，差一个数字对端就认为握手失败；
 *  3. FIN 必须换成 NET_CLOSE，漏了手机侧那道流就永远占着。
 */
class TcpStackTest {

    private lateinit var stackRef: Holder
    private lateinit var stack: TcpStack
    private lateinit var net: NetClient

    private val outFrames = LinkedBlockingQueue<Pair<Int, ByteArray>>()
    private val tunPackets = LinkedBlockingQueue<ByteArray>()

    /** 因为 listener 要回调 stack，而 stack 又要拿 net 构造，中间垫一层。 */
    private class Holder {
        var stack: TcpStack? = null
    }

    @Before
    fun setUp() {
        val holder = Holder()
        stackRef = holder

        val sender = object : NetClient.Sender {
            override fun sendFrame(type: Int, payload: ByteArray): Boolean {
                outFrames.put(type to payload)
                return true
            }
        }
        val listener = object : NetClient.Listener {
            override fun onOpenResp(streamId: Int, ok: Boolean, err: String) =
                holder.stack!!.onOpenResp(streamId, ok, err)

            override fun onData(streamId: Int, data: ByteArray) =
                holder.stack!!.onData(streamId, data)

            override fun onClose(streamId: Int, reason: Int) =
                holder.stack!!.onClose(streamId, reason)

            override fun onDnsResp(reqId: Int, ok: Boolean, ips: List<String>) { /* 本组不测 DNS */ }
        }
        net = NetClient(sender, listener)
        stack = TcpStack(tun = { p -> tunPackets.put(p) }, net = net)
        holder.stack = stack
    }

    // ------------------------------------------------------------ 握手

    @Test
    fun synTriggersOpenWithParsedTarget() {
        stack.onIpPacket(syn(50000, "93.184.216.34", 443, 1000), 40)

        val f = outFrames.poll(2, TimeUnit.SECONDS)
        assertNotNull("SYN 必须触发 NET_OPEN", f)
        assertEquals(CshrFrame.NET_OPEN, f!!.first)
        val req = NetMsg.decodeOpenReq(f.second)
        assertEquals("93.184.216.34", req.host)
        assertEquals(443, req.port)
        assertTrue("流号必须已分配", req.streamId > 0)
    }

    @Test
    fun openRespSendsSynAckWithCorrectAck() {
        stack.onIpPacket(syn(50000, "93.184.216.34", 443, 1000), 40)
        val openFrame = outFrames.poll(2, TimeUnit.SECONDS)!!
        val streamId = NetMsg.decodeOpenReq(openFrame.second).streamId

        stack.onOpenResp(streamId, true, "")
        val pkt = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull("应答成功必须回 SYN-ACK", pkt)

        val flags = pkt!![33].toInt() and 0xFF
        assertEquals("应为 SYN|ACK", 0x12, flags)
        // ack 字段在 TCP 头偏移 8，相对 IP 头偏移 20
        val ack = readU32(pkt, 28)
        assertEquals("ack 必须等于对端 SYN 的 seq+1", 1001L, ack)
        // 目标端口要回给发起方
        assertEquals(50000, readU16(pkt, 20))
    }

    @Test
    fun refusedOpenSendsRst() {
        stack.onIpPacket(syn(50001, "10.0.0.9", 80, 7), 40)
        val openFrame = outFrames.poll(2, TimeUnit.SECONDS)!!
        val streamId = NetMsg.decodeOpenReq(openFrame.second).streamId

        stack.onOpenResp(streamId, false, "Connection refused")
        val pkt = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull("连不上必须回 RST，否则平板要等满超时", pkt)
        val flags = pkt!![33].toInt() and 0xFF
        assertTrue("应带 RST 位", flags and TcpStack.F_RST != 0)
    }

    // ------------------------------------------------------------ 数据

    @Test
    fun payloadGoesToTunnelAndAckComesBack() {
        val streamId = handshake(50002, "1.2.3.4", 8080, 5000)
        outFrames.clear()
        tunPackets.clear()

        val body = "GET / HTTP/1.0\r\n\r\n".toByteArray(Charsets.UTF_8)
        stack.onIpPacket(data(50002, "1.2.3.4", 8080, 5001, body), 20 + 20 + body.size)

        val f = outFrames.poll(2, TimeUnit.SECONDS)
        assertNotNull("数据必须转成 NET_DATA", f)
        assertEquals(CshrFrame.NET_DATA, f!!.first)
        val chunk = NetMsg.decodeData(f.second)
        assertEquals(streamId, chunk.streamId)
        assertArrayEquals(body, chunk.data)

        val ackPkt = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull("收到数据必须立刻回 ACK", ackPkt)
        assertEquals("应为纯 ACK", TcpStack.F_ACK, ackPkt!![33].toInt() and 0xFF)
        assertEquals(5001L + body.size, readU32(ackPkt, 28))
    }

    @Test
    fun tunnelDataBecomesTcpSegment() {
        handshake(50003, "1.2.3.4", 443, 900)
        tunPackets.clear()

        val payload = ByteArray(1500) { (it and 0xFF).toByte() }
        stack.onData(1, payload)

        // 1500 字节超过 MSS 1400，必须切成两段
        val first = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull(first)
        val second = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull("超 MSS 必须切包，否则平板按畸形包丢弃", second)

        val f1 = first!!
        val f2 = second!!
        assertEquals("应为 PSH|ACK", 0x18, f1[33].toInt() and 0xFF)
        assertEquals(1400, readU16(f1, 2) - 40)             // 总长 - IP 头 - TCP 头
        assertEquals(100, readU16(f2, 2) - 40)
    }

    // ------------------------------------------------------------ 断开

    @Test
    fun finBecomesClose() {
        handshake(50004, "1.2.3.4", 80, 3000)
        outFrames.clear()

        stack.onIpPacket(fin(50004, "1.2.3.4", 80, 3001 + 5), 40)

        val f = outFrames.poll(2, TimeUnit.SECONDS)
        assertNotNull("FIN 必须换成 NET_CLOSE", f)
        assertEquals(CshrFrame.NET_CLOSE, f!!.first)
        assertEquals(1, NetMsg.decodeClose(f.second).streamId)
        assertEquals(0, stack.activeCount)
    }

    @Test
    fun resetAllRstsEverything() {
        handshake(50005, "1.2.3.4", 80, 100)
        tunPackets.clear()
        stack.resetAll()
        val pkt = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull("链路断开时全部连接要 RST", pkt)
        assertTrue("应带 RST", (pkt!![33].toInt() and 0xFF) and TcpStack.F_RST != 0)
        assertEquals(0, stack.activeCount)
    }

    // ------------------------------------------------------------ 构造与读取

    /** 走完一次完整握手，返回分配到的 streamId。 */
    private fun handshake(srcPort: Int, dstIp: String, dstPort: Int, seq: Long): Int {
        stack.onIpPacket(syn(srcPort, dstIp, dstPort, seq), 40)
        val openFrame = outFrames.poll(2, TimeUnit.SECONDS)!!
        val id = NetMsg.decodeOpenReq(openFrame.second).streamId
        stack.onOpenResp(id, true, "")
        tunPackets.clear()
        return id
    }

    private fun syn(srcPort: Int, dstIp: String, dstPort: Int, seq: Long): ByteArray {
        val p = emptyIp(dstIp, 40, srcPort, dstPort, seq, 0, TcpStack.F_SYN)
        return p
    }

    private fun fin(srcPort: Int, dstIp: String, dstPort: Int, seq: Long): ByteArray =
        emptyIp(dstIp, 40, srcPort, dstPort, seq, 0, TcpStack.F_FIN or TcpStack.F_ACK)

    private fun data(srcPort: Int, dstIp: String, dstPort: Int, seq: Long, body: ByteArray): ByteArray {
        val p = emptyIp(dstIp, 20 + 20 + body.size, srcPort, dstPort, seq, 0,
            TcpStack.F_ACK or TcpStack.F_PSH)
        System.arraycopy(body, 0, p, 40, body.size)
        return p
    }

    private fun emptyIp(
        dstIp: String, totalLen: Int,
        srcPort: Int, dstPort: Int, seq: Long, ack: Long, flags: Int,
    ): ByteArray {
        val p = ByteArray(totalLen)
        p[0] = 0x45
        p[2] = ((totalLen ushr 8) and 0xFF).toByte()
        p[3] = (totalLen and 0xFF).toByte()
        p[8] = 64
        p[9] = 6
        p[12] = 10.toByte(); p[13] = 8.toByte(); p[14] = 0.toByte(); p[15] = 2.toByte()
        val o = dstIp.split('.')
        p[16] = o[0].toInt().toByte()
        p[17] = o[1].toInt().toByte()
        p[18] = o[2].toInt().toByte()
        p[19] = o[3].toInt().toByte()
        p[20] = ((srcPort ushr 8) and 0xFF).toByte()
        p[21] = (srcPort and 0xFF).toByte()
        p[22] = ((dstPort ushr 8) and 0xFF).toByte()
        p[23] = (dstPort and 0xFF).toByte()
        p[24] = ((seq ushr 24) and 0xFF).toByte()
        p[25] = ((seq ushr 16) and 0xFF).toByte()
        p[26] = ((seq ushr 8) and 0xFF).toByte()
        p[27] = (seq and 0xFF).toByte()
        p[28] = ((ack ushr 24) and 0xFF).toByte()
        p[29] = ((ack ushr 16) and 0xFF).toByte()
        p[30] = ((ack ushr 8) and 0xFF).toByte()
        p[31] = (ack and 0xFF).toByte()
        p[32] = 0x50
        p[33] = flags.toByte()
        p[34] = 0xFF.toByte()
        p[35] = 0xFF.toByte()
        return p
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readU32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)
}
