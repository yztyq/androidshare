package com.androidshare.transport

import android.util.Log
import com.androidshare.auth.Auth
import java.io.IOException
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 一条已建立的 CSHR 连接：读帧、发帧、心跳、判死，外加**会话认证**。
 *
 * 从 [CshrLink] 里抽出来的，因为平板侧需要**被动**的一端（[CshrServer] 等人连），
 * 而主动连人的逻辑（拨号 + 退避重连）只属于手机侧。把连接本身抽出来，两端就
 * 只各写自己的那一半，心跳和写队列不用重复实现两遍。
 *
 * ## 会话认证
 *
 * 只有链路层（WPA2）时，"进得来"等于"是自己人"。这一层拿墙上多一道锁：
 * 双方各有一个 16 字节 nonce，随 HELLO 交换；客户端先交 proof，服务端验完
 * 再交自己的 proof，两端都通过才允许业务帧通行。没有 PSK 的攻击者连不上会话。
 *
 * 三个刻意的设计：
 *   - **协商而非强制**：HELLO 的 caps 最高位声明支持认证，双方都支持才握手。
 *     PSK 为空或对端不支持时按明文继续，老版本不会被直接踢掉。
 *   - **握手期间缓冲业务帧**：认证完成前上层很可能已经在 send（投屏、通话都在
 *     `onConnected` 里抢着发），这些帧先进 pending，认证完成后统一放行。
 *   - **MAC 渐进启用**：两端切换时刻不可能绝对同时。先到 established 的一端
 *     先发带 MAC 的帧，接收端在收到第一个合法 MAC 帧之前**容忍**无 MAC 帧，
 *     收到后就锁死——之后再来无 MAC 帧按降级攻击断开。
 *
 * 三个运行约束和客户端侧一致：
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
    private val role: Byte = Auth.ROLE_CLIENT,
    private val psk: ByteArray? = null,
) {

    interface Listener {
        /** 收到业务帧（HELLO / 心跳 / 配对帧已由内部处理）。 */
        fun onFrame(frame: CshrFrame.Frame)

        /** 对端 HELLO 解析出来之后回调，此时才知道它叫什么。 */
        fun onPeerHello(name: String, caps: Int) {}

        /**
         * 会话可用了：认证通过，或双方都未启用认证。
         *
         * 不改 [onConnected] 的时机是为了兼容已有调用方——认证前发的业务帧
         * 会被内部缓冲，不会丢，所以上层不必等这个回调才开工。
         */
        fun onAuthenticated() {}

        /** 连接关闭，只会回调一次。 */
        fun onClosed(reason: String)
    }

    data class Stats(
        var sentFrames: Long = 0,
        var sentBytes: Long = 0,
        var recvFrames: Long = 0,
        var droppedByQueue: Long = 0,
        var authFailures: Long = 0,
        var rejectedFrames: Long = 0,
    )

    private val alive = AtomicBoolean(false)
    private val closedReported = AtomicBoolean(false)
    private val established = AtomicBoolean(false)
    private val macEnforced = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val lastRxMs = AtomicLong(0)
    private val lastPeerSeq = AtomicInteger(-1)
    private val out = ArrayBlockingQueue<Item>(queueDepth)
    private val pending = ArrayDeque<Item>()
    private val pendingLock = Any()
    private val writeLock = Any()

    val stats = Stats()

    @Volatile private var outStream: java.io.OutputStream? = null
    @Volatile private var closeReason: String? = null
    @Volatile private var sessionKey: ByteArray? = null

    private val localNonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
    @Volatile private var peerNonce: ByteArray? = null
    @Volatile private var peerName: String? = null
    @Volatile private var peerCaps: Int = 0

    private var reader: Thread? = null
    private var writer: Thread? = null
    private var hb: Thread? = null

    /** mac = 这一帧在写出时是否应附带完整性标签（握手帧永远 false）。 */
    private data class Item(val type: Int, val payload: ByteArray, val mac: Boolean)

    val isAlive: Boolean get() = alive.get()

    /** 会话是否可用于业务（认证通过或双方未启用）。 */
    val isEstablished: Boolean get() = established.get()

    /** 本端是否已经开始强制校验对端帧。供诊断用。 */
    val isMacEnforced: Boolean get() = macEnforced.get()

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
        synchronized(pendingLock) { pending.clear() }
        reportClosed(reason)
    }

    private fun reportClosed(reason: String) {
        if (closedReported.compareAndSet(false, true)) {
            CshrLog.i(TAG, "连接关闭：$reason")
            try {
                listener.onClosed(reason)
            } catch (e: Exception) {
                CshrLog.w(TAG, "onClosed 回调异常：$e")
            }
        }
    }

    // ------------------------------------------------------------ 发送

    /**
     * 入队一帧，立即返回。
     *
     * 认证未完成时，业务帧进 pending 缓冲；握手帧与心跳直接下发
     * （心跳必须照发，否则握手期间就先被判死了）。
     *
     * @return true 已入队；false 未连接或队列满（已计入 [Stats.droppedByQueue]）
     */
    fun send(type: Int, payload: ByteArray): Boolean {
        if (!alive.get()) return false

        if (isControlType(type) || established.get()) {
            if (out.offer(Item(type, payload, mac = true))) return true
            stats.droppedByQueue++
            return false
        }

        synchronized(pendingLock) {
            if (pending.size >= PENDING_MAX) {
                stats.droppedByQueue++
                return false
            }
            pending.addLast(Item(type, payload, mac = true))
            return true
        }
    }

    private fun isControlType(t: Int): Boolean = when (t) {
        CshrFrame.HELLO, CshrFrame.HELLO_ACK,
        CshrFrame.PAIR_REQ, CshrFrame.PAIR_RESP,
        CshrFrame.HEARTBEAT, CshrFrame.HEARTBEAT_ACK,
        CshrFrame.ERROR -> true
        else -> false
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
            CshrLog.w(TAG, "写失败：${e.message}")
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

                val s = seq.getAndIncrement()
                val sk = sessionKey
                var payload = item.payload
                var flags = 0

                if (item.mac && sk != null && established.get()) {
                    payload = payload + Auth.frameMac(sk, item.type, flags, s, payload)
                    flags = CshrFrame.FLAG_MAC
                }

                if (!writeRaw(CshrFrame.encode(item.type, s, payload, flags))) {
                    break
                }
                stats.sentFrames++
                stats.sentBytes += (CshrFrame.HEADER_SIZE + payload.size).toLong()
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
                    CshrLog.i(TAG, "读循环结束：${e.message}")
                    close("读循环结束")
                }
            }
        }, "as-conn-r").also { it.start() }
    }

    private fun dispatch(raw: CshrFrame.Frame) {
        var f = raw
        val sk = sessionKey

        if (established.get() && sk != null) {
            val hasMac = (f.flags and CshrFrame.FLAG_MAC) != 0
            if (hasMac) {
                if (f.payload.size < Auth.MAC_LEN) {
                    reject("帧声明带 MAC 但载荷只有 ${f.payload.size} 字节")
                    return
                }
                val bodyLen = f.payload.size - Auth.MAC_LEN
                val body = f.payload.copyOf(bodyLen)
                val mac = f.payload.copyOfRange(bodyLen, f.payload.size)
                val plainFlags = f.flags and CshrFrame.FLAG_MAC.inv()
                val expect = Auth.frameMac(sk, f.type, plainFlags, f.seq, body)
                if (!Auth.verify(expect, mac)) {
                    reject("帧 MAC 校验失败（type=${f.typeName()} seq=${f.seq}）")
                    return
                }
                macEnforced.set(true)
                f = CshrFrame.Frame(f.type, f.seq, body, plainFlags, f.version)
            } else if (macEnforced.get()) {
                reject("已强制完整性校验，却收到无 MAC 的 ${f.typeName()}")
                return
            }

            if (f.seq <= lastPeerSeq.get()) {
                reject("seq 回退（${f.seq} <= ${lastPeerSeq.get()}），疑似重放")
                return
            }
        }
        lastPeerSeq.set(f.seq)

        when (f.type) {
            CshrFrame.HEARTBEAT -> send(CshrFrame.HEARTBEAT_ACK, ByteArray(0))
            CshrFrame.HEARTBEAT_ACK -> { /* 只刷新活跃时间 */ }
            CshrFrame.HELLO -> handlePeerHello(f.payload)
            CshrFrame.PAIR_REQ -> handlePairReq(f.payload)
            CshrFrame.PAIR_RESP -> handlePairResp(f.payload)
            else -> listener.onFrame(f)
        }
    }

    private fun reject(why: String) {
        stats.rejectedFrames++
        stats.authFailures++
        CshrLog.w(TAG, "拒绝帧：$why")
        sendErrorNow(CshrFrame.E_DECRYPT, why)
        close("完整性校验失败：$why")
    }

    // ------------------------------------------------------------ 认证握手

    private fun sendErrorNow(code: Int, msg: String) {
        try {
            writeRaw(CshrFrame.encode(CshrFrame.ERROR, seq.getAndIncrement(), CshrFrame.errorPayload(code, msg)))
        } catch (_: Exception) {
        }
    }

    /** 握手帧直接下发，不进 pending、不带 MAC。 */
    private fun sendControl(type: Int, payload: ByteArray): Boolean {
        if (!out.offer(Item(type, payload, mac = false))) {
            stats.droppedByQueue++
            return false
        }
        return true
    }

    private fun parseHello(payload: ByteArray): Triple<ByteArray, Int, String>? {
        if (payload.size < 26) {
            CshrLog.w(TAG, "HELLO 载荷不足 ${payload.size} 字节")
            return null
        }
        val b = java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.getInt()                                   // proto
        val nonce = ByteArray(NONCE_LEN).also { b.get(it) }
        val peerCap = b.getInt()
        val nlen = b.getShort().toInt() and 0xFFFF
        val nlenSafe = minOf(nlen, payload.size - 26)
        val name = String(payload, 26, nlenSafe, Charsets.UTF_8)
        return Triple(nonce, peerCap, name)
    }

    private fun handlePeerHello(payload: ByteArray) {
        val parsed = parseHello(payload) ?: return
        val nonce = parsed.first
        peerCaps = parsed.second
        peerNonce = nonce
        peerName = parsed.third

        CshrLog.i(TAG, "对端 HELLO：${parsed.third} caps=0x%08X nonce=%d字节".format(peerCaps, nonce.size))
        try {
            listener.onPeerHello(parsed.third, peerCaps)
        } catch (e: Exception) {
            CshrLog.w(TAG, "onPeerHello 回调异常：$e")
        }

        val p = psk
        if (p == null) {
            CshrLog.i(TAG, "本端未配置 PSK，按明文会话继续")
            markEstablished()
            return
        }
        if ((peerCaps and Auth.CAP_AUTH) == 0) {
            CshrLog.w(TAG, "对端不支持会话认证（caps=0x%08X），按明文继续".format(peerCaps))
            markEstablished()
            return
        }

        if (role == Auth.ROLE_CLIENT) {
            val proof = Auth.proof(p, localNonce, nonce, deviceName, parsed.third, Auth.ROLE_CLIENT)
            sendControl(CshrFrame.PAIR_REQ, proof)
            CshrLog.i(TAG, "已发 PAIR_REQ，等待服务端 proof")
        } else {
            CshrLog.i(TAG, "等待对端 PAIR_REQ")
        }
    }

    /** 服务端：验客户端 proof，回自己的 proof。 */
    private fun handlePairReq(payload: ByteArray) {
        val p = psk ?: run {
            stats.authFailures++
            sendErrorNow(CshrFrame.E_UNPAIRED, "本端未配置 PSK")
            close("收到 PAIR_REQ 但未配置 PSK")
            return
        }
        val pn = peerNonce ?: run {
            stats.authFailures++
            sendErrorNow(CshrFrame.E_UNPAIRED, "缺少对端 HELLO")
            close("收到 PAIR_REQ 但没见过对端 HELLO")
            return
        }
        val expect = Auth.proof(p, pn, localNonce, peerName ?: "", deviceName, Auth.ROLE_CLIENT)
        if (!Auth.verify(expect, payload)) {
            stats.authFailures++
            CshrLog.w(TAG, "客户端 proof 校验失败")
            sendErrorNow(CshrFrame.E_DECRYPT, "客户端 proof 校验失败")
            close("客户端认证失败")
            return
        }

        sessionKey = Auth.sessionKey(p, nonceClient = pn, nonceServer = localNonce)
        val self = Auth.proof(p, localNonce, pn, deviceName, peerName ?: "", Auth.ROLE_SERVER)
        sendControl(CshrFrame.PAIR_RESP, self)
        CshrLog.i(TAG, "客户端认证通过，已回 PAIR_RESP")
        markEstablished()
    }

    /** 客户端：验服务端 proof。 */
    private fun handlePairResp(payload: ByteArray) {
        val p = psk ?: run {
            stats.authFailures++
            close("收到 PAIR_RESP 但未配置 PSK")
            return
        }
        val pn = peerNonce ?: run {
            stats.authFailures++
            close("收到 PAIR_RESP 但没见过对端 HELLO")
            return
        }
        val expect = Auth.proof(p, pn, localNonce, peerName ?: "", deviceName, Auth.ROLE_SERVER)
        if (!Auth.verify(expect, payload)) {
            stats.authFailures++
            CshrLog.w(TAG, "服务端 proof 校验失败")
            sendErrorNow(CshrFrame.E_DECRYPT, "服务端 proof 校验失败")
            close("服务端认证失败")
            return
        }

        sessionKey = Auth.sessionKey(p, nonceClient = localNonce, nonceServer = pn)
        CshrLog.i(TAG, "服务端认证通过")
        markEstablished()
    }

    private fun markEstablished() {
        if (!established.compareAndSet(false, true)) return
        flushPending()
        CshrLog.i(TAG, "会话可用（%s），放行缓冲帧".format(if (sessionKey != null) "已派生会话密钥" else "明文模式"))
        try {
            listener.onAuthenticated()
        } catch (e: Exception) {
            CshrLog.w(TAG, "onAuthenticated 回调异常：$e")
        }
    }

    private fun flushPending() {
        synchronized(pendingLock) {
            while (pending.isNotEmpty()) {
                val item = pending.removeFirst()
                if (!out.offer(item)) stats.droppedByQueue++
            }
        }
    }

    private fun sendHello() {
        val name = deviceName.toByteArray(Charsets.UTF_8).let {
            if (it.size > 200) it.copyOf(200) else it
        }
        val helloCaps = if (psk != null) caps or Auth.CAP_AUTH else caps

        // 必须发 localNonce 本身：对端拿它算 proof，本端验 PAIR_RESP 时用的也是它。
        // 这里另生成一个的话，两端永远算不到一起去。
        val nonce = localNonce

        val buf = java.nio.ByteBuffer.allocate(26 + name.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putInt(PROTO)
        buf.put(nonce)
        buf.putInt(helloCaps)
        buf.putShort(name.size.toShort())
        buf.put(name)

        if (writeRaw(CshrFrame.encode(CshrFrame.HELLO, seq.getAndIncrement(), buf.array()))) {
            CshrLog.i(TAG, "已发 HELLO：$deviceName caps=0x%08X role=%c".format(helloCaps, role.toInt().toChar()))
        }
    }

    // ------------------------------------------------------------ 心跳

    /**
     * 检查周期固定 0.2 s。
     *
     * 判死阈值从 3 s 放宽到 12 s（2026-12-29 真机结论）：手机开热点、平板接热点这条
     * 路上，平板的 Wi-Fi 一旦进省电或碰上信道忙，连续丢掉四五个心跳是常态。3 s 判死
     * 会把"其实还连着"的链路反复掐掉再重连，界面上就是"手机一直已连接、平板一会儿
     * 就未连接"。12 s ≈ 丢 6 个心跳，只有对端真的走了才会到。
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
                    CshrLog.w(TAG, "心跳判死：${now - lastRxMs.get()}ms 无入站帧")
                    close("心跳超时")
                    break
                }
            }
        }, "as-conn-hb").also { it.start() }
    }

    companion object {
        private const val TAG = "AndroidShareConn"

        const val PROTO = 0x00010000
        private const val NONCE_LEN = 16
        private const val PENDING_MAX = 128
        private const val HEARTBEAT_MS = 2_000L

        /**
         * 判死门槛：连续 15 个心跳没回才认定对端走了。
         *
         * 原来 12 s（≈6 个心跳）：平板 Wi-Fi 碰上信道忙、省电扫描、漫游，一次连丢
         * 六七个心跳并不稀奇，于是链路被反复掐断重连，界面上就是"手机一直已连接、
         * 平板一会儿未连接"。判死放宽到 30 s 后，真断线只是晚 18 秒才反应，
         * 换来的是不再把好链路当坏链路杀掉。
         */
        private const val DEAD_MS = 30_000L
    }
}
