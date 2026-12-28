package com.androidshare.net

import com.androidshare.share.NetMsg
import com.androidshare.transport.CshrFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 隧道出口的自测。用本机回环当真对端，把「建流 -> 发数据 -> 收回显 -> 断开」
 * 整条走一遍，另外把三种失败路径（连不上、流超限、未知流号）测住。
 *
 * 这一层最容易出的错是把流号弄混或忘记发 OPEN_RESP，平板上表现是「网页一直转圈」，
 * 所以每个断言都按真实帧类型等，不做宽泛的超时。
 */
class NetTunnelTest {

    private class Collector : NetTunnel.Sender {
        private val frames = LinkedBlockingQueue<Pair<Int, ByteArray>>()

        override fun sendFrame(type: Int, payload: ByteArray): Boolean {
            frames.put(type to payload)
            return true
        }

        /** 等指定类型的一帧；期间其它类型直接丢弃。 */
        fun await(type: Int, timeoutMs: Long = 4000): ByteArray? {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val f = frames.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (f.first == type) return f.second
            }
            return null
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun openEchoThenClose() {
        val server = ServerSocket(0)
        val port = server.localPort
        val collector = Collector()
        val tunnel = NetTunnel(collector)

        val peer = thread {
            server.accept().use { s ->
                val buf = ByteArray(4)
                var got = 0
                while (got < 4) {
                    val n = s.getInputStream().read(buf, got, 4 - got)
                    if (n < 0) break
                    got += n
                }
                s.getOutputStream().write(buf)
                s.getOutputStream().flush()
            }
        }

        tunnel.onFrame(CshrFrame.NET_OPEN, NetMsg.encodeOpenReq(NetMsg.OpenReq(1, "127.0.0.1", port)))
        val openResp = collector.await(CshrFrame.NET_OPEN)
        assertNotNull("没收到 OPEN 应答", openResp)
        assertTrue(NetMsg.decodeOpenResp(openResp!!).ok)

        tunnel.onFrame(CshrFrame.NET_DATA, NetMsg.encodeDataPayload(1, byteArrayOf(1, 2, 3, 4)))
        val data = collector.await(CshrFrame.NET_DATA)
        assertNotNull("没收到回显", data)
        val chunk = NetMsg.decodeData(data!!)
        assertEquals(1, chunk.streamId)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), chunk.data)

        autoClose(tunnel, server, peer)
    }

    @Test
    fun refusedConnectReportsNotOk() {
        val collector = Collector()
        val tunnel = NetTunnel(collector, connectTimeoutMs = 1500)
        val port = freePort()          // 刚释放，没人听

        tunnel.onFrame(CshrFrame.NET_OPEN, NetMsg.encodeOpenReq(NetMsg.OpenReq(2, "127.0.0.1", port)))
        val resp = collector.await(CshrFrame.NET_OPEN)
        assertNotNull("失败也该有应答，否则平板会一直等", resp)
        val r = NetMsg.decodeOpenResp(resp!!)
        assertEquals(2, r.streamId)
        assertFalse(r.ok)

        tunnel.shutdown()
    }

    @Test
    fun streamLimitRejectsImmediately() {
        val collector = Collector()
        val tunnel = NetTunnel(collector, maxStreams = 0)

        tunnel.onFrame(CshrFrame.NET_OPEN, NetMsg.encodeOpenReq(NetMsg.OpenReq(3, "127.0.0.1", 80)))
        val resp = collector.await(CshrFrame.NET_OPEN)
        assertNotNull("超限也必须回拒绝帧", resp)
        val r = NetMsg.decodeOpenResp(resp!!)
        assertFalse(r.ok)
        assertEquals("stream limit", r.err)

        tunnel.shutdown()
    }

    @Test
    fun dnsLocalhostResolves() {
        val collector = Collector()
        val tunnel = NetTunnel(collector)

        tunnel.onFrame(CshrFrame.NET_DNS, NetMsg.encodeDnsReq(NetMsg.DnsReq(7, "localhost")))
        val resp = collector.await(CshrFrame.NET_DNS)
        assertNotNull("DNS 没应答", resp)
        val r = NetMsg.decodeDnsResp(resp!!)
        assertEquals(7, r.reqId)
        assertTrue(r.ok)
        assertTrue("localhost 应解析出 127.0.0.1，实得 ${r.ips}", r.ips.contains("127.0.0.1"))

        tunnel.shutdown()
    }

    @Test
    fun dataForUnknownStreamIsIgnored() {
        val collector = Collector()
        val tunnel = NetTunnel(collector)
        // 流已经关掉之后残包到达是常态，不能崩、也不该回任何东西
        tunnel.onFrame(CshrFrame.NET_DATA, NetMsg.encodeDataPayload(999, byteArrayOf(9)))
        tunnel.onFrame(CshrFrame.NET_CLOSE, NetMsg.encodeClose(NetMsg.Close(999, NetMsg.CLOSE_NORMAL)))
        tunnel.shutdown()
    }

    @Test
    fun badPayloadDoesNotThrow() {
        val collector = Collector()
        val tunnel = NetTunnel(collector)
        // 截断的 NET_OPEN / 空载荷，只记日志，不能把整条链路带崩
        tunnel.onFrame(CshrFrame.NET_OPEN, byteArrayOf(NetMsg.OP_OPEN_REQ.toByte(), 1))
        tunnel.onFrame(CshrFrame.NET_DATA, ByteArray(0))
        tunnel.shutdown()
    }

    private fun autoClose(tunnel: NetTunnel, server: ServerSocket, peer: Thread) {
        tunnel.shutdown()
        try { server.close() } catch (_: Exception) {}
        peer.join(2000)
    }
}
