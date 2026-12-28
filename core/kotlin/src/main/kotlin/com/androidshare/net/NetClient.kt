package com.androidshare.net

import com.androidshare.share.NetMsg
import com.androidshare.transport.CshrFrame
import java.util.concurrent.atomic.AtomicInteger

/**
 * 平板侧隧道客户端：给 tun 里的每条连接分配 streamId，把上层的意图翻成 `NET_*` 帧，
 * 再把手机的应答回调给上层（[TcpStack]）。
 *
 * 为什么单独一层：streamId 的分配与回收是有状态的，而 TCP 栈那部分是纯算法、
 * 不该再管流号；分开之后流号能单独测，栈也能用假的 NetClient 测。
 *
 * streamId 从 1 开始，0 留给「未分配」。回收不做复用：16 位空间 65535 条，
 * 一条连接活不过几分钟，绕圈之前早就够用了；复用反而要防「旧包的流号恰好撞上新流」。
 */
class NetClient(
    private val sender: Sender,
    private val listener: Listener,
    private val log: (String) -> Unit = {},
) {

    interface Sender {
        fun sendFrame(type: Int, payload: ByteArray): Boolean
    }

    interface Listener {
        fun onOpenResp(streamId: Int, ok: Boolean, err: String)
        fun onData(streamId: Int, data: ByteArray)
        fun onClose(streamId: Int, reason: Int)
        fun onDnsResp(reqId: Int, ok: Boolean, ips: List<String>)
    }

    private val nextStream = AtomicInteger(1)
    private val nextDns = AtomicInteger(1)

    /**
     * 先分配号，再由上层发帧。
     *
     * 分开两步是因为：上层必须**先**把「这条流对应哪个本地端口」记进表，
     * 帧出去之后的应答才找得到人。合成一步的话，链路断开触发的同步失败回调
     * 会落在登记之前，那条记录就永远留在 pending 里。
     */
    fun allocateStream(): Int = nextStream.getAndIncrement() and 0xFFFF

    /** 按已分配的号发 NET_OPEN；返回 false 表示链路已断。 */
    fun open(streamId: Int, host: String, port: Int): Boolean =
        sender.sendFrame(
            CshrFrame.NET_OPEN,
            NetMsg.encodeOpenReq(NetMsg.OpenReq(streamId, host, port)),
        )

    fun data(streamId: Int, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (!sender.sendFrame(CshrFrame.NET_DATA, NetMsg.encodeDataPayload(streamId, bytes))) {
            log("流 $streamId 发送失败，链路可能已断")
        }
    }

    fun close(streamId: Int, reason: Int = NetMsg.CLOSE_NORMAL) {
        sender.sendFrame(CshrFrame.NET_CLOSE, NetMsg.encodeClose(NetMsg.Close(streamId, reason)))
    }

    fun dns(name: String): Int {
        val id = nextDns.getAndIncrement() and 0xFFFF
        sender.sendFrame(CshrFrame.NET_DNS, NetMsg.encodeDnsReq(NetMsg.DnsReq(id, name)))
        return id
    }

    /** 链路收到网络帧时调这里。 */
    fun onFrame(type: Int, payload: ByteArray) {
        when (type) {
            CshrFrame.NET_OPEN -> {
                val r = try {
                    NetMsg.decodeOpenResp(payload)
                } catch (e: Exception) {
                    log("NET_OPEN 应答坏：${e.message}")
                    return
                }
                listener.onOpenResp(r.streamId, r.ok, r.err)
            }
            CshrFrame.NET_DATA -> {
                val c = try {
                    NetMsg.decodeData(payload)
                } catch (e: Exception) {
                    log("NET_DATA 坏：${e.message}")
                    return
                }
                listener.onData(c.streamId, c.data)
            }
            CshrFrame.NET_CLOSE -> {
                val c = try {
                    NetMsg.decodeClose(payload)
                } catch (e: Exception) {
                    log("NET_CLOSE 坏：${e.message}")
                    return
                }
                listener.onClose(c.streamId, c.reason)
            }
            CshrFrame.NET_DNS -> {
                val r = try {
                    NetMsg.decodeDnsResp(payload)
                } catch (e: Exception) {
                    log("NET_DNS 应答坏：${e.message}")
                    return
                }
                listener.onDnsResp(r.reqId, r.ok, r.ips)
            }
        }
    }
}
