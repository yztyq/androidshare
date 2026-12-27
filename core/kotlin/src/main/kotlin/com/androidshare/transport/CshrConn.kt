package com.androidshare.transport

import android.util.Log
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 一条已建立的 CSHR 连接：读帧、发帧、心跳、判死。
 *
 * 从 [CshrLink] 里抽出来的，因为平板侧需要**被动**的一端（[CshrServer] 等人连），
 * 而主动连人的逻辑（拨号 + 退避重连）只属于手机侧。把连接本身抽出来，两端就
 * 只各写自己的那一半，心跳和写队列不用重复实现两遍。
 *
 * 三个约束和客户端侧一致：
 *   - `send` 只入队，写 socket 在独立线程（编码线程不能被网络拖住）
 *   - 心跳 1.5 s 一次，检查周期 0.2 s，3 s 无入站帧判死
 *   - 队列满丢片并计数，不阻塞调用方
 */
class CshrConn(
    private val socket: Socket,
    private val deviceName: String,
    private val caps: Int,
    private val listener: Listener,
    queueDepth: Int = 64,
) {

    interface Listener {
        /** 收到业务帧（HELLO / 心跳已由内部处理）。 */
        fun onFrame(frame: CshrFrame.Frame)

        /** 对端 HELLO 解析出来之后回调，此时才知道它叫什么。 */
        fun onPeerHello(name: String, caps: Int) {}

        /** 连接关闭，只会回调一次。 */
        fun onClosed(reason: String)
    }

    data class Stats(
        var sentFrames: Long = 0,
        var sentBytes: Long = 0,
        var recvFrames: Long = 0,
        var droppedByQueue: Long = 0,
    )

    private val alive = AtomicBoolean(false)
    private val closedReported = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val lastRxMs = AtomicLong(0)
    private val out = ArrayBlockingQueue<Item>(queueDepth)
    private val writeLock = Any()

    val stats = Stats()

    @Volatile private var outStream: java.io.OutputStream? = null
    @Volatile private var closeReason: String? = null

    private var reader: Thread? = null
    private var writer: Thread? = null
    private var hb: Thread? = null

    private data class Item(val type: Int, val payload: ByteArray)

    val isAlive: Boolean get() = alive.get()

    /** 关闭原因，供调用方在重连时打日志。未关闭时返回"未记录"。 */
    fun reason(): String = closeReason ?: "未记录"

    // ------------------------------------------------------------ 生命周期

    fun start() {
        if (!alive.compareAndSet(false, true)) return
        outStream = socket.getOutputStream()
        lastRxMs.set(System.currentTimeMillis())
        seq.set(0)

        startWriter()
        startHeartbeat()
        sendHello()
        startReader()
    }

    fun close(reason: String) {
        if (!alive.compareAndSet(true, false)) {
            reportClosed(reason)
            return
        }
        closeReason = reason
        outStream = null
        try {
            socket.close()
        } catch (_: IOException) {
        }
        reader?.interrupt()
        writer?.interrupt()
        hb?.interrupt()
        out.clear()
        reportClosed(reason)
    }

    private fun reportClosed(reason: String) {
        if (closedReported.compareAndSet(false, true)) {
            Log.i(TAG, "连接关闭：$reason")
            try {
                listener.onClosed(reason)
            } catch (e: Exception) {
                Log.w(TAG, "onClosed 回调异常：$e")
            }
        }
    }

    // ------------------------------------------------------------ 发送

    /**
     * 入队一帧，立即返回。
     *
     * @return true 已入队；false 未连接或队列满（已计入 [Stats.droppedByQueue]）
     */
    fun send(type: Int, payload: ByteArray): Boolean {
        if (!alive.get()) return false
        if (out.offer(Item(type, payload))) return true
        stats.droppedByQueue++
        return false
    }

    private fun writeRaw(bytes: ByteArray): Boolean {
        val os = outStream ?: return false
        return try {
            synchronized(writeLock) {
                os.write(bytes)
                os.flush()
            }
            true
        } catch (e: IOException) {
            Log.w(TAG, "写失败：${e.message}")
            close("写失败")
            false
        }
    }

    private fun startWriter() {
        writer = Thread({
            while (alive.get()) {
                val item = try {
                    out.poll(200, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                } ?: continue

                if (!writeRaw(CshrFrame.encode(item.type, seq.getAndIncrement(), item.payload))) {
                    break
                }
                stats.sentFrames++
                stats.sentBytes += (CshrFrame.HEADER_SIZE + item.payload.size).toLong()
            }
        }, "as-conn-w").also { it.start() }
    }

    // ------------------------------------------------------------ 接收

    private fun startReader() {
        reader = Thread({
            try {
                val input = socket.getInputStream()
                while (alive.get()) {
                    val f = CshrFrame.readFrame(input)      // 阻塞
                    lastRxMs.set(System.currentTimeMillis())
                    stats.recvFrames++
                    dispatch(f)
                }
            } catch (e: Exception) {
                if (alive.get()) {
                    Log.i(TAG, "读循环结束：${e.message}")
                    close("读循环结束")
                }
            }
        }, "as-conn-r").also { it.start() }
    }

    private fun dispatch(f: CshrFrame.Frame) {
        when (f.type) {
            CshrFrame.HEARTBEAT -> send(CshrFrame.HEARTBEAT_ACK, ByteArray(0))
            CshrFrame.HEARTBEAT_ACK -> { /* 只刷新活跃时间 */ }
            CshrFrame.HELLO -> parsePeerHello(f.payload)
            else -> listener.onFrame(f)
        }
    }

    private fun parsePeerHello(payload: ByteArray) {
        if (payload.size < 26) {
            Log.w(TAG, "HELLO 载荷不足 ${payload.size} 字节")
            return
        }
        val b = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val proto = b.getInt()
        val nonce = ByteArray(16).also { b.get(it) }
        val peerCaps = b.getInt()
        val nlen = b.getShort().toInt() and 0xFFFF
        val nlenSafe = minOf(nlen, payload.size - 26)
        val name = String(payload, 26, nlenSafe, Charsets.UTF_8)

        Log.i(TAG, "对端 HELLO：$name proto=0x%08X caps=0x%02X nonce=%d字节"
            .format(proto, peerCaps, nonce.size))
        listener.onPeerHello(name, peerCaps)
    }

    private fun sendHello() {
        val name = deviceName.toByteArray(Charsets.UTF_8).let {
            if (it.size > 200) it.copyOf(200) else it
        }
        val nonce = ByteArray(16).also { Random.nextBytes(it) }
        val buf = java.nio.ByteBuffer.allocate(26 + name.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putInt(PROTO)
        buf.put(nonce)
        buf.putInt(caps)
        buf.putShort(name.size.toShort())
        buf.put(name)

        if (writeRaw(CshrFrame.encode(CshrFrame.HELLO, seq.getAndIncrement(), buf.array()))) {
            Log.i(TAG, "已发 HELLO：$deviceName caps=0x%02X".format(caps))
        }
    }

    // ------------------------------------------------------------ 心跳

    /**
     * 检查周期固定 0.2 s，不是「睡 1.5 s 再看」——后者会让判死最多晚 1.5 s 触发，
     * 直接超出「断网 3 s 判死」的设计（协议 §7 为此改过参数）。
     */
    private fun startHeartbeat() {
        hb = Thread({
            var nextBeat = System.currentTimeMillis()
            while (alive.get()) {
                try {
                    Thread.sleep(200)
                } catch (e: InterruptedException) {
                    break
                }
                val now = System.currentTimeMillis()

                if (now >= nextBeat) {
                    nextBeat = now + HEARTBEAT_MS
                    send(CshrFrame.HEARTBEAT, ByteArray(0))
                }
                if (now - lastRxMs.get() > DEAD_MS) {
                    Log.w(TAG, "心跳判死：${now - lastRxMs.get()}ms 无入站帧")
                    close("心跳超时")
                    break
                }
            }
        }, "as-conn-hb").also { it.start() }
    }

    companion object {
        private const val TAG = "AndroidShareConn"

        const val PROTO = 0x00010000
        private const val HEARTBEAT_MS = 1_500L
        private const val DEAD_MS = 3_000L
    }
}
