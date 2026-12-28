package com.androidshare.pair

import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyPair
import java.security.SecureRandom

/**
 * 配对流程。走**独立短连接**（默认 7302），和投屏/通信共享那条 CSHR 链路无关。
 *
 * 不挂在已有连接上有两个原因：
 *   - 平板在接收画面时前台是 ReceiverActivity，主界面的配对入口根本点不到；
 *   - 业务连接断了照样该能配对，否则"先连上才能配对、配对完才能连"成了死结。
 *
 * ## 交互（用户要的就是这个形状）
 *
 * 谁发起谁等确认，另一方确认；配对码两端各自算出、都显示出来给人比对。
 *
 * ```
 * 发起方(A)                          接受方(B)
 *   listen(:7302)                       connect(A, 7302)
 *                    ←── HELLO ────
 *   ──── HELLO ───→
 *   算 shared/code                      算 shared/code
 *   显示「配对码 123 456」               显示「与 A 配对？码 123 456 [确认][拒绝]」
 *                                        用户点确认
 *                    ←── CONFIRM ────
 *   验 proof → 存 key
 *   ──── OK ──────→
 *                                        验 proof → 存 key
 * ======================== 配对完成 ========================
 * ```
 *
 * 配对码**不在报文里**：两端各自从 ECDH 共享秘密派生。中间人没有私钥就插不进
 * 这个值，它能做的只是让两端算出的码不一样——用户一眼就能看出来。
 *
 * 一次配对只记一台对端，重复配对准覆盖旧记录。
 */
class PairAgent(
    private val store: PairStore,
    private val port: Int = DEFAULT_PORT,
) {

    interface Listener {
        /** 发起方已经在本机监听，可以开始等了。 */
        fun onWaiting()

        /**
         * 两端已经算出配对码。接受方在这里弹确认框；发起方只显示码、等对方确认。
         *
         * @param role 本端角色，[PairCrypto.ROLE_INITIATOR] 或 [PairCrypto.ROLE_JOINER]
         */
        fun onCode(code: Int, peerName: String, role: Byte)

        fun onPaired(peerName: String)

        /** 对端拒绝，或握手校验没过。 */
        fun onRejected(reason: String)

        /** 连接层面的失败：对不上 IP、超时、端口被占。 */
        fun onFailed(reason: String)
    }

    private val kp: KeyPair = PairCrypto.newKeyPair()
    private val myNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }

    @Volatile private var role: Byte = PairCrypto.ROLE_INITIATOR
    @Volatile private var listener: Listener? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var server: ServerSocket? = null
    @Volatile private var channel: PairChannel? = null
    @Volatile private var cancelled = false

    private var peerNonce: ByteArray? = null
    private var peerId: String = ""
    private var peerName: String = ""
    private var peerVersion: String = "—"
    private var peerPlatform: String = "—"
    private var peerKernel: String = "—"
    private var shared: ByteArray? = null
    private var code: Int = -1
    private var pairKey: ByteArray? = null

    /** 接受方的决定：null 还没决定，true 确认，false 拒绝。 */
    private val decision = Object()
    private var decided: Boolean? = null

    private val writeLock = Any()

    // ------------------------------------------------------------ 入口

    /** 发起方：监听，等对方连进来。 */
    fun startInitiator(l: Listener) {
        listener = l
        role = PairCrypto.ROLE_INITIATOR
        cancelled = false
        Thread({
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket(port).apply { soTimeout = ACCEPT_TIMEOUT_MS }
                server = ss
                Log.i(TAG, "配对：本机监听 $port，等对方连进来")
                l.onWaiting()

                val s = ss.accept()
                s.soTimeout = STALL_TIMEOUT_MS
                attach(s)
                channel = TcpPairChannel(s)
                runHandshake(asInitiator = true)
            } catch (e: SocketTimeoutException) {
                fail(l, "等待超时，没等到对方连进来")
            } catch (e: Exception) {
                if (!cancelled) fail(l, "配对失败：${e.message}")
            } finally {
                closeQuietly(ss)
            }
        }, "as-pair-srv").start()
    }

    /** 接受方：连发起方。 */
    fun startJoiner(host: String, l: Listener) {
        listener = l
        role = PairCrypto.ROLE_JOINER
        cancelled = false
        Thread({
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                s.soTimeout = STALL_TIMEOUT_MS
                attach(s)
                channel = TcpPairChannel(s)
                runHandshake(asInitiator = false)
            } catch (e: SocketTimeoutException) {
                fail(l, "连接 $host:$port 超时")
            } catch (e: Exception) {
                if (!cancelled) fail(l, "配对失败：${e.message}")
            }
        }, "as-pair-cli").start()
    }

    /** 接受方点了确认。 */
    fun confirm() = decide(true)

    /**
     * 直接在一条已经建好的通道上跑握手——蓝牙配对走这条。
     *
     * 与 TCP 入口的区别只有"谁先说话"和"通道怎么来"：蓝牙上台的扫描方先发 HELLO，
     * 主机端等着收；握手逻辑一份代码，不复制第二遍。
     */
    fun runOnChannel(asInitiator: Boolean, ch: PairChannel, l: Listener) {
        listener = l
        role = if (asInitiator) PairCrypto.ROLE_INITIATOR else PairCrypto.ROLE_JOINER
        cancelled = false
        channel = ch
        Thread({
            try {
                runHandshake(asInitiator)
            } catch (e: Exception) {
                if (!cancelled) fail(l, "配对失败：${e.message}")
            } finally {
                try {
                    ch.close()
                } catch (_: Exception) {
                }
            }
        }, if (asInitiator) "as-pair-host" else "as-pair-join").start()
    }

    /** 接受方点了拒绝。 */
    fun reject() = decide(false)

    fun cancel() {
        cancelled = true
        decide(false)
        closeQuietly(server)
        closeQuietly(socket)
    }

    private fun decide(v: Boolean) {
        synchronized(decision) {
            if (decided != null) return
            decided = v
            decision.notifyAll()
        }
    }

    private fun attach(s: Socket) {
        socket = s
        Log.i(TAG, "配对：已连接 ${s.inetAddress?.hostAddress}:${s.port}")
    }

    // ------------------------------------------------------------ 握手

    private fun runHandshake(asInitiator: Boolean) {
        if (channel == null) return

        // 发起方先说话。
        // 蓝牙上扫描方就是发起方，它连上后立刻写 REQ；主机端要等这一笔写才知道
        // 该 notify 给谁（link.peer 是收到写请求时才记住的），所以不能让主机先发。
        // TCP 两条路径同样成立：client 连上后先读，server accept 后先发。
        if (asInitiator) sendHello()
        val theirs = readPacket() ?: return fail(listener, "对端没发 HELLO")
        if (theirs.first != PairWire.PKT_HELLO) return fail(listener, "第一个包不是 HELLO（0x%02X）".format(theirs.first))
        parseHello(theirs.second)
        if (!asInitiator) sendHello()

        val peerPub = PairCrypto.decodePublic(peerPubBytes ?: return fail(listener, "HELLO 里没有公钥"))
        shared = PairCrypto.sharedSecret(kp.private, peerPub)

        // 顺序固定：发起方的 id/nonce 在前。两端必须用同一套顺序算，
        // 否则各自算出的码不一样，用户会看到两个不同的数字。
        val idInit = if (asInitiator) store.deviceId else peerId
        val idJoin = if (asInitiator) peerId else store.deviceId
        val nonceInit = if (asInitiator) myNonce else peerNonce!!
        val nonceJoin = if (asInitiator) peerNonce!! else myNonce
        val sc = PairCrypto.sasCode(
            shared!!,
            idInitiator = idInit,
            idJoiner = idJoin,
            nonceInitiator = nonceInit,
            nonceJoiner = nonceJoin,
        )
        code = sc
        pairKey = PairCrypto.pairKey(shared!!, sc, idInit, idJoin)
        Log.i(TAG, "配对：已算出配对码 ${PairCrypto.formatCode(sc)}，对端=$peerName，本端角色=${if (asInitiator) "发起" else "接受"}")

        listener?.onCode(sc, peerName, role)

        if (asInitiator) {
            // 发起方等接受方确认
            val p = readPacket() ?: return fail(listener, "对方没有回应")
            when (p.first) {
                PairWire.PKT_REJECT -> return rejectBy(listener, "对方拒绝了配对")
                PairWire.PKT_CONFIRM -> {
                    val expect = PairCrypto.proof(pairKey!!, code, PairCrypto.ROLE_JOINER)
                    if (!PairCrypto.verify(expect, p.second)) {
                        return rejectBy(listener, "对端证明不符，配对码可能不一致")
                    }
                    store.save(peerId, peerName, pairKey!!, peerVersion, peerPlatform, peerKernel)
                    sendPacket(PairWire.PKT_OK, PairCrypto.proof(pairKey!!, code, PairCrypto.ROLE_INITIATOR))
                    Log.i(TAG, "配对：完成，已保存与 $peerName 的配对密钥")
                    listener?.onPaired(peerName)
                }
                else -> rejectBy(listener, "意外的包 0x%02X".format(p.first))
            }
        } else {
            // 接受方等用户点确认
            val ok = awaitDecision()
            if (!ok) {
                sendPacket(PairWire.PKT_REJECT, ByteArray(0))
                return rejectBy(listener, "已拒绝")
            }
            sendPacket(PairWire.PKT_CONFIRM, PairCrypto.proof(pairKey!!, code, PairCrypto.ROLE_JOINER))
            val p = readPacket() ?: return fail(listener, "对方没有回 OK")
            if (p.first != PairWire.PKT_OK) return rejectBy(listener, "对方拒绝了配对")
            val expect = PairCrypto.proof(pairKey!!, code, PairCrypto.ROLE_INITIATOR)
            if (!PairCrypto.verify(expect, p.second)) {
                return rejectBy(listener, "对方证明不符")
            }
            store.save(peerId, peerName, pairKey!!, peerVersion, peerPlatform, peerKernel)
            Log.i(TAG, "配对：完成，已保存与 $peerName 的配对密钥")
            listener?.onPaired(peerName)
        }
        closeQuietly(socket)
    }

    private fun awaitDecision(): Boolean {
        val deadline = System.currentTimeMillis() + DECIDE_TIMEOUT_MS
        synchronized(decision) {
            while (decided == null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                try {
                    decision.wait(left)
                } catch (e: InterruptedException) {
                    return false
                }
            }
            return decided == true
        }
    }

    // ------------------------------------------------------------ 报文

    private var peerPubBytes: ByteArray? = null

    private fun sendHello() {
        val id = store.deviceId.toByteArray()
        val name = myName().toByteArray()
        val pub = PairCrypto.encodePublic(kp.public)
        val buf = java.io.ByteArrayOutputStream()
        val d = DataOutputStream(buf)
        d.writeShort(id.size); d.write(id)
        d.writeShort(name.size); d.write(name)
        d.writeShort(pub.size); d.write(pub)
        d.write(myNonce)
        // 设备画像一起带过去：对端主界面右列要显示这三项，省得配完再单独问一次
        writeStr(d, deviceVersion ?: "—")
        writeStr(d, devicePlatform ?: "—")
        writeStr(d, deviceKernel ?: "—")
        d.flush()
        sendPacket(PairWire.PKT_HELLO, buf.toByteArray())
        Log.i(TAG, "配对：已发 HELLO（id=${store.deviceId.take(8)}… name=${myName()}）")
    }

    private fun parseHello(p: ByteArray) {
        val d = DataInputStream(p.inputStream())
        peerId = readStr(d)
        peerName = readStr(d)
        val pubLen = d.readUnsignedShort()
        peerPubBytes = ByteArray(pubLen).also { d.readFully(it) }
        peerNonce = ByteArray(16).also { d.readFully(it) }
        // 老版本不带画像段，读不到就留占位，不影响配对本身
        peerVersion = readStr(d)
        peerPlatform = readStr(d)
        peerKernel = readStr(d)
        Log.i(TAG, "配对：收到 HELLO，对端=$peerName id=${peerId.take(8)}… $peerVersion")
    }

    private fun writeStr(d: DataOutputStream, s: String) {
        val b = s.toByteArray()
        d.writeShort(b.size)
        d.write(b)
    }

    private fun readStr(d: DataInputStream, def: String = "—"): String = try {
        val n = d.readUnsignedShort()
        String(ByteArray(n).also { d.readFully(it) })
    } catch (_: Exception) {
        def
    }

    private fun sendPacket(type: Int, payload: ByteArray) {
        val ch = channel ?: return
        synchronized(writeLock) {
            ch.write(PairWire.encode(type, payload))
        }
    }

    private fun readPacket(): Pair<Int, ByteArray>? =
        channel?.readPacket(STALL_TIMEOUT_MS.toLong())

    // ------------------------------------------------------------ 杂项

    private fun myName(): String = deviceName ?: "Android 设备"

    /** 由调用方（UI 层）注入本机显示名。 */
    @Volatile var deviceName: String? = null

    /** 同上：本机画像，握手时自报，对端右列直接显示。 */
    @Volatile var deviceVersion: String? = null
    @Volatile var devicePlatform: String? = null
    @Volatile var deviceKernel: String? = null

    /** 握手拿到的对端画像，配对完成后写进 PairStore。 */
    fun peerProfile(): Triple<String, String, String> =
        Triple(peerVersion, peerPlatform, peerKernel)

    private fun fail(l: Listener?, why: String) {
        Log.w(TAG, "配对：$why")
        closeQuietly(socket)
        l?.onFailed(why)
    }

    private fun rejectBy(l: Listener?, why: String) {
        Log.w(TAG, "配对：$why")
        closeQuietly(socket)
        l?.onRejected(why)
    }

    private fun closeQuietly(c: AutoCloseable?) {
        try {
            c?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "AndroidSharePair"

        const val DEFAULT_PORT = 7302

        private const val ACCEPT_TIMEOUT_MS = 120_000
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val STALL_TIMEOUT_MS = 120_000
        private const val DECIDE_TIMEOUT_MS = 120_000
    }
}

/**
 * TCP 版的通道：同网段手动填 IP 时用它。
 * 默认路径是蓝牙（见 [com.androidshare.ble.BlePair.openHostChannel]），
 * 这条留着是因为 PC/不同局域网之类场景仍然需要一个直连口子。
 */
private class TcpPairChannel(private val s: Socket) : PairChannel {

    private val out = DataOutputStream(s.getOutputStream())
    private val inp = DataInputStream(s.getInputStream())
    private val assembler = PacketAssembler()
    private val pending = ArrayDeque<Pair<Int, ByteArray>>()

    override fun write(bytes: ByteArray) {
        synchronized(this) {
            out.write(bytes)
            out.flush()
        }
    }

    override fun readPacket(timeoutMs: Long): Pair<Int, ByteArray>? {
        synchronized(this) {
            pending.removeFirstOrNull()?.let { return it }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            s.soTimeout = left.toInt().coerceAtLeast(1)
            val buf = ByteArray(1024)
            val n = try {
                inp.read(buf)
            } catch (_: Exception) {
                return null
            }
            if (n <= 0) return null
            synchronized(this) {
                for (p in assembler.feed(buf.copyOf(n))) pending.addLast(p)
                return pending.removeFirstOrNull()
            }
        }
    }

    override fun close() {
        try {
            s.close()
        } catch (_: Exception) {
        }
    }
}
