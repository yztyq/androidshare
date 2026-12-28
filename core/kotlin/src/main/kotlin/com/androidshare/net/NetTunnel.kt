package com.androidshare.net

import com.androidshare.share.NetMsg
import com.androidshare.transport.CshrFrame
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicLong

/**
 * 手机侧隧道出口。平板那条 `NET_OPEN` 进来，这里就真去连一个 socket；
 * 之后的 `NET_DATA` 双向搬字节，`NET_CLOSE` 收尾。
 *
 * 为什么不在这里起 SOCKS5：平板侧既然自己写 TCP 栈，栈里每一段字节本来就知道
 * 目标 host:port，再包一层 SOCKS5 只是多一次协议转换和一个端口，没有收益。
 * 真要让 PC 借手机流量时再加独立 SOCKS5 服务端，与这条隧道互不相干。
 *
 * 线程模型：
 * - 每条流一个读线程（阻塞 read 出不了事件驱动）和一个写线程（队列里取）；
 * - `onData` 只入队不写 socket——它是链路读线程调用进来的，同步写会让整条链路
 *   等到这次 write 返回，一个大文件就能把视频流一起堵死。
 * - 不用 `android.util.Log`：这层要在纯 JVM 单测里跑，Log 会抛 "not mocked"。
 */
class NetTunnel(
    private val sender: Sender,
    private val log: (String) -> Unit = {},
    private val maxStreams: Int = 256,
    private val connectTimeoutMs: Int = 10_000,
    private val writeQueueDepth: Int = 256,
) {

    interface Sender {
        /** 发一个 CSHR 帧；返回 false 表示链路已断。 */
        fun sendFrame(type: Int, payload: ByteArray): Boolean
    }

    private class Stream(
        val id: Int,
        val host: String,
        val port: Int,
        val socket: Socket,
        depth: Int,
    ) {
        val queue = LinkedBlockingQueue<ByteArray>(depth)
        val outLock = Any()
        @Volatile var closed = false
    }

    private val streams = ConcurrentHashMap<Int, Stream>()
    private val pool = Executors.newCachedThreadPool(object : ThreadFactory {
        private val n = AtomicLong()
        override fun newThread(r: Runnable) =
            Thread(r, "as-net-" + n.incrementAndGet()).also { it.isDaemon = true }
    })

    /** 手机 -> 平板：平板的下行。 */
    val downBytes = AtomicLong()

    /** 平板 -> 手机：平板的上行。 */
    val upBytes = AtomicLong()

    val activeStreams: Int get() = streams.size

    // ------------------------------------------------------------ 入口

    fun onFrame(type: Int, payload: ByteArray) {
        when (type) {
            CshrFrame.NET_OPEN -> onOpen(payload)
            CshrFrame.NET_DATA -> onData(payload)
            CshrFrame.NET_CLOSE -> onClose(payload)
            CshrFrame.NET_DNS -> onDns(payload)
            else -> log("未知网络帧 ${CshrFrame.nameOf(type)}")
        }
    }

    fun shutdown() {
        for (st in streams.values.toList()) closeStream(st, NetMsg.CLOSE_NORMAL, notifyPeer = false)
        pool.shutdownNow()
    }

    // ------------------------------------------------------------ NET_OPEN

    private fun onOpen(payload: ByteArray) {
        val req = try {
            NetMsg.decodeOpenReq(payload)
        } catch (e: Exception) {
            log("NET_OPEN 载荷坏：${e.message}")
            return
        }
        if (streams.size >= maxStreams) {
            log("流上限 $maxStreams，拒 ${req.host}:${req.port}")
            sender.sendFrame(
                CshrFrame.NET_OPEN,
                NetMsg.encodeOpenResp(NetMsg.OpenResp(req.streamId, false, "stream limit")),
            )
            return
        }
        pool.execute {
            var s: Socket? = null
            try {
                val sock = Socket()
                sock.tcpNoDelay = true       // 隧道里全是小块请求帧，Nagle 会硬加 40 ms
                sock.keepAlive = true
                sock.connect(InetSocketAddress(req.host, req.port), connectTimeoutMs)
                s = sock

                val st = Stream(req.streamId, req.host, req.port, sock, writeQueueDepth)
                streams[req.streamId] = st
                sender.sendFrame(
                    CshrFrame.NET_OPEN,
                    NetMsg.encodeOpenResp(NetMsg.OpenResp(req.streamId, true, "")),
                )
                log("流 ${req.streamId} -> ${req.host}:${req.port}")

                pool.execute { pumpWrite(st) }
                pool.execute { pumpRead(st) }
            } catch (e: Exception) {
                try { s?.close() } catch (_: Exception) {}
                sender.sendFrame(
                    CshrFrame.NET_OPEN,
                    NetMsg.encodeOpenResp(
                        NetMsg.OpenResp(
                            req.streamId,
                            false,
                            e.message ?: e.javaClass.simpleName,
                        ),
                    ),
                )
                log("流 ${req.streamId} 连 ${req.host}:${req.port} 失败：${e.message}")
            }
        }
    }

    // ------------------------------------------------------------ NET_DATA

    private fun onData(payload: ByteArray) {
        val chunk = try {
            NetMsg.decodeData(payload)
        } catch (e: Exception) {
            log("NET_DATA 载荷坏：${e.message}")
            return
        }
        val st = streams[chunk.streamId] ?: return    // 已关闭的流还收到残包，正常
        if (chunk.data.isEmpty()) return
        if (!st.queue.offer(chunk.data)) {
            // 队列满说明对端发得比这条连接能写走快，只能丢——TCP 会自己退让重传
            log("流 ${st.id} 写队列满，丢 ${chunk.data.size} 字节")
        }
    }

    // ------------------------------------------------------------ NET_CLOSE

    private fun onClose(payload: ByteArray) {
        val c = try {
            NetMsg.decodeClose(payload)
        } catch (e: Exception) {
            log("NET_CLOSE 载荷坏：${e.message}")
            return
        }
        streams[c.streamId]?.let { closeStream(it, c.reason) }
    }

    // ------------------------------------------------------------ NET_DNS

    private fun onDns(payload: ByteArray) {
        val req = try {
            NetMsg.decodeDnsReq(payload)
        } catch (e: Exception) {
            log("NET_DNS 载荷坏：${e.message}")
            return
        }
        pool.execute {
            // InetAddress 会自己走系统解析（先 /etc/hosts、再 DNS），IPv4 优先取
            val ips = try {
                InetAddress.getAllByName(req.name)
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .distinct()
            } catch (e: Exception) {
                log("DNS ${req.name} 失败：${e.message}")
                emptyList()
            }
            sender.sendFrame(
                CshrFrame.NET_DNS,
                NetMsg.encodeDnsResp(NetMsg.DnsResp(req.reqId, ips.isNotEmpty(), ips)),
            )
        }
    }

    // ------------------------------------------------------------ 泵

    private fun pumpRead(st: Stream) {
        val buf = ByteArray(16 * 1024)
        try {
            val input = st.socket.getInputStream()
            while (!st.closed) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                downBytes.addAndGet(n.toLong())
                val data = buf.copyOf(n)
                if (!sender.sendFrame(CshrFrame.NET_DATA, NetMsg.encodeDataPayload(st.id, data))) break
            }
        } catch (e: Exception) {
            if (!st.closed) log("流 ${st.id} 读异常：${e.message}")
        } finally {
            closeStream(st, if (st.closed) NetMsg.CLOSE_NORMAL else NetMsg.CLOSE_PEER_EOF)
        }
    }

    private fun pumpWrite(st: Stream) {
        try {
            val out = st.socket.getOutputStream()
            while (!st.closed) {
                val data = st.queue.take()
                if (st.closed) break
                synchronized(st.outLock) { out.write(data) }
                out.flush()
                upBytes.addAndGet(data.size.toLong())
            }
        } catch (e: InterruptedException) {
            // shutdown 时正常
        } catch (e: Exception) {
            if (!st.closed) log("流 ${st.id} 写异常：${e.message}")
            closeStream(st, NetMsg.CLOSE_ERROR)
        }
    }

    // ------------------------------------------------------------ 收尾

    private fun closeStream(st: Stream, reason: Int, notifyPeer: Boolean = true) {
        if (!streams.remove(st.id, st)) return
        st.closed = true
        st.queue.offer(ByteArray(0))         // 叫醒写线程
        try { st.socket.close() } catch (_: Exception) {}
        if (notifyPeer) {
            sender.sendFrame(CshrFrame.NET_CLOSE, NetMsg.encodeClose(NetMsg.Close(st.id, reason)))
        }
        log("流 ${st.id} 关闭 reason=$reason，剩 ${streams.size} 条")
    }
}
