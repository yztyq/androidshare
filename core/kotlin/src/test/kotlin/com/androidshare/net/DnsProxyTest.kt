package com.androidshare.net

import com.androidshare.share.NetMsg
import com.androidshare.transport.CshrFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * DNS 代理的自测。这里最该测住的是「拼出来的应答报文是不是合法 DNS」——
 * 字段错一位，平板上看不出任何错误，只表现为「域名解析失败」，极难定位。
 *
 * 断言直接按 DNS 头偏移读：qdcount 在 4、ancount 在 6、answer 从 question 之后开始。
 */
class DnsProxyTest {

    private val outFrames = LinkedBlockingQueue<Pair<Int, ByteArray>>()
    private val tunPackets = LinkedBlockingQueue<ByteArray>()

    private lateinit var proxy: DnsProxy
    private lateinit var net: NetClient

    @Before
    fun setUp() {
        val sender = object : NetClient.Sender {
            override fun sendFrame(type: Int, payload: ByteArray): Boolean {
                outFrames.put(type to payload)
                return true
            }
        }
        val listener = object : NetClient.Listener {
            override fun onOpenResp(streamId: Int, ok: Boolean, err: String) {}
            override fun onData(streamId: Int, data: ByteArray) {}
            override fun onClose(streamId: Int, reason: Int) {}
            override fun onDnsResp(reqId: Int, ok: Boolean, ips: List<String>) =
                proxy.onDnsResp(reqId, ok, ips)
        }
        net = NetClient(sender, listener)
        proxy = DnsProxy(tun = { p -> tunPackets.put(p) }, net = net)
    }

    @Test
    fun dnsQueryBecomesNetDnsRequest() {
        val pkt = dnsQuery(5353, "www.example.com", 0x1234)
        proxy.onUdpPacket(pkt, pkt.size)

        val f = outFrames.poll(2, TimeUnit.SECONDS)
        assertNotNull("UDP/53 必须转成 NET_DNS", f)
        assertEquals(CshrFrame.NET_DNS, f!!.first)
        val req = NetMsg.decodeDnsReq(f.second)
        assertEquals("www.example.com", req.name)
    }

    @Test
    fun responseIsValidDnsAnswer() {
        val pkt = dnsQuery(5353, "example.com", 0x4321)
        proxy.onUdpPacket(pkt, pkt.size)
        val f = outFrames.poll(2, TimeUnit.SECONDS)!!
        val reqId = NetMsg.decodeDnsReq(f.second).reqId

        proxy.onDnsResp(reqId, true, listOf("93.184.216.34"))
        val resp = tunPackets.poll(2, TimeUnit.SECONDS)
        assertNotNull("拿到结果必须拼出应答", resp)

        // IP 头
        assertEquals("IPv4", 4, (resp!![0].toInt() and 0xF0) ushr 4)
        assertEquals("UDP", 17, resp[9].toInt() and 0xFF)
        // UDP 头：源端口 53、目的端口是查询方
        assertEquals(53, readU16(resp, 20))
        assertEquals(5353, readU16(resp, 22))
        // DNS 头
        assertEquals("id 必须原样带回", 0x4321, readU16(resp, 28))
        assertEquals("qr+rd+ra 标志", 0x8180, readU16(resp, 30))
        assertEquals("qdcount", 1, readU16(resp, 32))
        assertEquals("ancount", 1, readU16(resp, 34))
        // answer 起点 = 28 + 12 + question 长度；question 是 example.com(13) + 4
        val ans = 28 + 12 + 13 + 4
        assertEquals("name 指针", 0xC0, resp[ans].toInt() and 0xFF)
        assertEquals("type A", 1, readU16(resp, ans + 2))
        assertEquals("rdlength", 4, readU16(resp, ans + 10))
        assertEquals("93.184.216.34", ipAt(resp, ans + 12))
    }

    @Test
    fun nonDnsUdpIsIgnored() {
        val pkt = dnsQuery(5353, "example.com", 1)
        // 把目的端口改成 8888
        pkt[22] = 0x22.toByte()
        pkt[23] = 0xB8.toByte()
        proxy.onUdpPacket(pkt, pkt.size)
        assertEquals("非 53 端口不该产生任何帧", 0, outFrames.size)
    }

    @Test
    fun emptyResultProducesNoPacket() {
        val pkt = dnsQuery(5353, "nope.invalid", 2)
        proxy.onUdpPacket(pkt, pkt.size)
        val f = outFrames.poll(2, TimeUnit.SECONDS)!!
        val reqId = NetMsg.decodeDnsReq(f.second).reqId

        proxy.onDnsResp(reqId, false, emptyList())
        assertTrue("解析失败不该伪造应答", tunPackets.isEmpty())
    }

    // ------------------------------------------------------------ 构造

    /** 构造一个完整的 UDP/53 查询包（IPv4 + UDP + DNS）。 */
    private fun dnsQuery(srcPort: Int, name: String, dnsId: Int): ByteArray {
        val qname = ArrayList<Byte>()
        for (label in name.split('.')) {
            qname.add(label.length.toByte())
            label.toByteArray(Charsets.US_ASCII).forEach { qname.add(it) }
        }
        qname.add(0)
        val qLen = qname.size + 4                 // + qtype + qclass
        val dnsLen = 12 + qLen
        val udpLen = 8 + dnsLen
        val total = 20 + udpLen
        val p = ByteArray(total)

        p[0] = 0x45
        p[2] = ((total ushr 8) and 0xFF).toByte()
        p[3] = (total and 0xFF).toByte()
        p[8] = 64
        p[9] = 17
        p[12] = 10.toByte(); p[13] = 8.toByte(); p[14] = 0.toByte(); p[15] = 2.toByte()
        p[16] = 8.toByte(); p[17] = 8.toByte(); p[18] = 8.toByte(); p[19] = 8.toByte()

        p[20] = ((srcPort ushr 8) and 0xFF).toByte()
        p[21] = (srcPort and 0xFF).toByte()
        p[22] = 0; p[23] = 53
        p[24] = ((udpLen ushr 8) and 0xFF).toByte()
        p[25] = (udpLen and 0xFF).toByte()

        p[28] = ((dnsId ushr 8) and 0xFF).toByte()
        p[29] = (dnsId and 0xFF).toByte()
        p[30] = 0x01                              // RD
        p[31] = 0
        p[32] = 0; p[33] = 1                      // qdcount = 1
        p[34] = 0; p[35] = 0
        p[36] = 0; p[37] = 0
        p[38] = 0; p[39] = 0

        var o = 40
        for (b in qname) p[o++] = b
        p[o++] = 0; p[o++] = 1                    // qtype A
        p[o++] = 0; p[o] = 1                      // qclass IN
        return p
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun ipAt(b: ByteArray, off: Int): String =
        "${b[off].toInt() and 0xFF}.${b[off + 1].toInt() and 0xFF}." +
            "${b[off + 2].toInt() and 0xFF}.${b[off + 3].toInt() and 0xFF}"
}
