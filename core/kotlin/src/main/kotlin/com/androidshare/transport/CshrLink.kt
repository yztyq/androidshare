package com.androidshare.transport

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 手机侧的 CSHR 客户端链路：连 PC/平板、发帧、收发心跳、断线自动重连。
 *
 * 行为刻意对齐 `transport/cshr/link.py`：
 *   - 心跳 1.5 s 一次，连续 3 s 没收到任何帧就判死（协议 §7 为此把原来的
 *     5 s / 3 次改掉了，15 s 检测过不了「断网 5 s 内恢复」验收）
 *   - 退避 1/2/4/8/16/30 s，带 ±25% 抖动
 *
 * **发送永不阻塞调用方**。编码线程一帧只有 30～60 ms 预算，等 socket 写等于
 * 把卡顿直接传导到画面。所以 `send` 只往有界队列里丢，真正写 socket 在
 * 独立的写线程；队列满就丢片并计数——丢片会让对端重组失败并请求 IDR，
 * 这比把整条流水线堵死要好。
 *
 * 加密与配对（PAIR_REQ/RESP + ECDH）尚未接入，当前只跑明文。协议本身支持
 * 明文模式（Python 侧 `plain=True`），首通阶段够用。
 */
class CshrLink(
    private val host: String,
    private val port: Int,
    private val deviceName: String,
    private val caps: Int = 0,
    private val listener: Listener,
    private val sendQueueDepth: Int = 64,
) {

    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onFrame(frame: CshrFrame.Frame)
    }

    data class Stats(
        var sentFrames: Long = 0,
        var sentBytes: Long = 0,
        var recvFrames: Long = 0,
        var droppedByQueue: Long = 0,
        var reconnects: Int = 0,
    )

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val lastRxMs = AtomicLong(0)
    private val out = ArrayBlockingQueue<Item>(sendQueueDepth)
    private val writeLock = Any()

    val stats = Stats()

    @Volatile private var socket: Socket? = null
    @Volatile private var outStream: java.io.OutputStream? = null

    private var runner: Thread? = null
    private var writer: Thread? = null
    private var hb: Thread? = null

    private data class Item(val type: Int, val payload: ByteArray)

    val isConnected: Boolean get() = connected.get()

    // ------------------------------------------------------------ 生命周期

    fun start() {
        if (!running.compareAndSet(false, true)) return
        runner = Thread({ runLoop() }, "as-link").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        closeSocket("主动停止")
        runner?.interrupt()
        writer?.interrupt()
        runner = null
        writer = null
        out.clear()
    }

    /**
     * 入队一帧，立即返回。
     *
     * @return true 已入队；false 未连接或队列满（已计入 [Stats.droppedByQueue]）
     */
    fun send(type: Int, payload: ByteArray): Boolean {
        if (!connected.get()) return false
        if (out.offer(Item(type, payload))) return true
        stats.droppedByQueue++
        return false
    }

    // ------------------------------------------------------------ 连接循环

    private fun runLoop() {
        var attempt = 0

        while (running.get()) {
            var reason = "未知"
            try {
                val s = Socket()
                s.tcpNoDelay = true          // 视频帧都是小包，Nagle 会硬加 40 ms
                s.keepAlive = true
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

                socket = s
                outStream = s.getOutputStream()
                connected.set(true)
                lastRxMs.set(System.currentTimeMillis())
                attempt = 0
                Log.i(TAG, "已连接 $host:$port")
                listener.onConnected()

                startWriter()
                startHeartbeat()
                sendHello()

                // 阻塞读，直到断开
                reason = readLoop(s)
            } catch (e: Exception) {
                reason = e.message ?: e.javaClass.simpleName
            } finally {
                val wasConnected = connected.getAndSet(false)
                closeSocket(reason)
                if (wasConnected) {
                    try {
                        listener.onDisconnected(reason)
                    } catch (e: Exception) {
                        Log.w(TAG, "onDisconnected 回调异常：$e")
                    }
                }
            }

            if (!running.get()) break

            attempt++
            stats.reconnects++
            val delay = backoffMs(attempt)
            Log.w(TAG, "断开（$reason），${delay}ms 后第 $attempt 次重连")
            try {
                Thread.sleep(delay)
            } catch (e: InterruptedException) {
                break
            }
        }
        Log.i(TAG, "链路线程退出")
    }

    private fun readLoop(s: Socket): String {
        val input = s.getInputStream()
        while (running.get()) {
            val f = CshrFrame.readFrame(input)     // 阻塞
            lastRxMs.set(System.currentTimeMillis())
            stats.recvFrames++

            when (f.type) {
                CshrFrame.HEARTBEAT -> send(CshrFrame.HEARTBEAT_ACK, ByteArray(0))
                CshrFrame.HEARTBEAT_ACK -> { /* 只刷新活跃时间 */ }
                else -> listener.onFrame(f)
            }
        }
        return "读循环结束"
    }

    // ------------------------------------------------------------ 写线程

    private fun startWriter() {
        if (writer?.isAlive == true) return
        writer = Thread({
            while (running.get() && connected.get()) {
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
        }, "as-link-w").also { it.start() }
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
            closeSocket("写失败")
            false
        }
    }

    private fun sendHello() {
        // HELLO 载荷：proto(4) nonce(16) caps(4) nameLen(2) name(N)，见协议 §3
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

        if (!writeRaw(CshrFrame.encode(CshrFrame.HELLO, seq.getAndIncrement(), buf.array()))) {
            Log.w(TAG, "HELLO 发送失败")
        } else {
            Log.i(TAG, "已发 HELLO：$deviceName caps=0x%02X".format(caps))
        }
    }

    // ------------------------------------------------------------ 心跳

    /**
     * 心跳线程。检查周期固定 0.2 s，而不是「睡 1.5 s 再看」——后者会让判死
     * 最多晚 1.5 s 触发，直接超出「断网 3 s 判死」的设计。
     */
    private fun startHeartbeat() {
        hb?.interrupt()
        hb = Thread({
            var nextBeat = System.currentTimeMillis()
            while (running.get() && connected.get()) {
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
                    closeSocket("心跳超时")
                    break
                }
            }
        }, "as-link-hb").also { it.start() }
    }

    // ------------------------------------------------------------ 内部

    private fun closeSocket(reason: String) {
        connected.set(false)
        val s = socket
        socket = null
        outStream = null
        if (s != null) {
            try {
                s.close()
            } catch (_: IOException) {
            }
            Log.i(TAG, "socket 已关闭：$reason")
        }
    }

    private fun backoffMs(attempt: Int): Long {
        val base = minOf(30_000L, 1_000L shl minOf(attempt - 1, 5))
        val jitter = (base * 0.25 * (Random.nextDouble() * 2 - 1)).toLong()
        return (base + jitter).coerceAtLeast(200L)
    }

    companion object {
        private const val TAG = "AndroidShareLink"

        const val PROTO = 0x00010000
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val HEARTBEAT_MS = 1_500L
        private const val DEAD_MS = 3_000L
    }
}
