package com.androidshare.share

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网络共享载荷的编解码自测。
 *
 * 这层错一位的表现是「网页打不开」或「连上但收不到数据」，现场极难定位，
 * 所以在编译期就把每个 op 的往返、长度、边界都测住。
 * 特别测了空数据块与 65535 号流：tun 里 0 字节读很常见，流号也会顶到上限。
 */
class NetMsgTest {

    // ------------------------------------------------------------ NET_OPEN

    @Test
    fun openReqIpv4RoundTrips() {
        val v = NetMsg.OpenReq(streamId = 7, host = "192.168.3.108", port = 7301)
        assertEquals(v, NetMsg.decodeOpenReq(NetMsg.encodeOpenReq(v)))
    }

    @Test
    fun openReqDomainRoundTrips() {
        val v = NetMsg.OpenReq(streamId = 0xFFFF, host = "www.example.com", port = 443)
        assertEquals(v, NetMsg.decodeOpenReq(NetMsg.encodeOpenReq(v)))
    }

    @Test
    fun openReqIpv4LengthIsExact() {
        val v = NetMsg.OpenReq(1, "10.0.0.1", 80)
        // 1 op + 2 流号 + 1 addrType + 4 IPv4 + 2 端口
        assertEquals(10, NetMsg.encodeOpenReq(v).size)
    }

    @Test
    fun openReqDomainLengthIsExact() {
        val v = NetMsg.OpenReq(1, "a.io", 80)
        // 1 + 2 + 1 + (2+4) + 2
        assertEquals(12, NetMsg.encodeOpenReq(v).size)
    }

    @Test
    fun openRespRoundTripsOk() {
        val v = NetMsg.OpenResp(streamId = 9, ok = true, err = "")
        assertEquals(v, NetMsg.decodeOpenResp(NetMsg.encodeOpenResp(v)))
    }

    @Test
    fun openRespRoundTripsRefused() {
        val v = NetMsg.OpenResp(streamId = 9, ok = false, err = "Connection refused")
        assertEquals(v, NetMsg.decodeOpenResp(NetMsg.encodeOpenResp(v)))
    }

    @Test
    fun openRespOkLengthIsExact() {
        // 1 op + 2 流号 + 1 ok + 2 空串长度
        assertEquals(6, NetMsg.encodeOpenResp(NetMsg.OpenResp(1, true, "")).size)
    }

    // ------------------------------------------------------------ NET_DATA

    @Test
    fun dataRoundTrips() {
        val bytes = "GET / HTTP/1.1\r\n".toByteArray(Charsets.UTF_8)
        val back = NetMsg.decodeData(NetMsg.encodeDataPayload(42, bytes))
        assertEquals(42, back.streamId)
        assertArrayEquals(bytes, back.data)
    }

    @Test
    fun dataCarriesEmptyChunk() {
        // tun 读到 0 字节是常态，这种块也必须能原样过协议
        val back = NetMsg.decodeData(NetMsg.encodeDataPayload(3, ByteArray(0)))
        assertEquals(3, back.streamId)
        assertEquals(0, back.data.size)
    }

    @Test
    fun dataLengthIsExact() {
        assertEquals(3 + 5, NetMsg.encodeDataPayload(1, ByteArray(5)).size)
    }

    @Test
    fun dataChunkEqualityIsByContent() {
        // 两个内容相同的块必须相等；字节数组不能用引用比
        assertEquals(NetMsg.DataChunk(1, byteArrayOf(1, 2)), NetMsg.DataChunk(1, byteArrayOf(1, 2)))
        assertFalse(NetMsg.DataChunk(1, byteArrayOf(1, 2)) == NetMsg.DataChunk(2, byteArrayOf(1, 2)))
    }

    // ------------------------------------------------------------ NET_CLOSE

    @Test
    fun closeRoundTrips() {
        val v = NetMsg.Close(streamId = 100, reason = NetMsg.CLOSE_PEER_EOF)
        assertEquals(v, NetMsg.decodeClose(NetMsg.encodeClose(v)))
    }

    @Test
    fun closeWithoutReasonDefaultsToNormal() {
        // 老版本只发 2 字节流号也不该崩，按正常关闭处理
        val payload = byteArrayOf(NetMsg.OP_CLOSE.toByte(), 5, 0)
        assertEquals(NetMsg.Close(5, NetMsg.CLOSE_NORMAL), NetMsg.decodeClose(payload))
    }

    // ------------------------------------------------------------ NET_DNS

    @Test
    fun dnsReqRoundTrips() {
        val v = NetMsg.DnsReq(reqId = 12, name = "www.example.com")
        assertEquals(v, NetMsg.decodeDnsReq(NetMsg.encodeDnsReq(v)))
    }

    @Test
    fun dnsRespRoundTrips() {
        val v = NetMsg.DnsResp(3, true, listOf("1.2.3.4", "10.0.0.255"))
        assertEquals(v, NetMsg.decodeDnsResp(NetMsg.encodeDnsResp(v)))
    }

    @Test
    fun dnsRespCarriesEmptyList() {
        val v = NetMsg.DnsResp(4, false, emptyList())
        val back = NetMsg.decodeDnsResp(NetMsg.encodeDnsResp(v))
        assertFalse(back.ok)
        assertTrue(back.ips.isEmpty())
    }

    @Test
    fun dnsRespCapsAtSixteen() {
        val many = (1..20).map { "10.0.0.$it" }
        val back = NetMsg.decodeDnsResp(NetMsg.encodeDnsResp(NetMsg.DnsResp(1, true, many)))
        assertEquals(16, back.ips.size)
        assertEquals("10.0.0.16", back.ips.last())
    }

    // ------------------------------------------------------------ 判定与边界

    @Test
    fun ipv4ParserRejectsBadShapes() {
        assertTrue(NetMsg.isIpv4("0.0.0.0"))
        assertTrue(NetMsg.isIpv4("255.255.255.255"))
        assertFalse(NetMsg.isIpv4("256.0.0.1"))
        assertFalse(NetMsg.isIpv4("1.2.3"))
        assertFalse(NetMsg.isIpv4("1.2.3.4.5"))
        assertFalse(NetMsg.isIpv4("a.b.c.d"))
        assertFalse(NetMsg.isIpv4(""))
        assertFalse(NetMsg.isIpv4("1.2.3."))
    }

    @Test
    fun opOfEmptyPayloadIsMinusOne() {
        assertEquals(-1, NetMsg.opOf(ByteArray(0)))
        assertEquals(NetMsg.OP_DATA, NetMsg.opOf(byteArrayOf(NetMsg.OP_DATA.toByte())))
    }

    @Test(expected = IllegalArgumentException::class)
    fun truncatedOpenReqThrows() {
        // 只有 op + 流号，缺 addrType
        NetMsg.decodeOpenReq(byteArrayOf(NetMsg.OP_OPEN_REQ.toByte(), 1, 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun truncatedDataThrows() {
        NetMsg.decodeData(byteArrayOf(NetMsg.OP_DATA.toByte(), 1))
    }
}
