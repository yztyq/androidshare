package com.androidshare.home.telecom

import com.androidshare.home.FileLog

import android.util.Log
import com.androidshare.share.ShareMsg
import com.androidshare.transport.CshrFrame
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 电话业务的收发总线。
 *
 * Telecom 层（[ShareConnectionService]）只负责把"这通电话"映射成系统认识的
 * Connection；字节从哪条链路出去由 LinkService 注入的 [sender] 决定。两边不互相
 * import：链路没起来时拨号会立刻拿到 false，而不是空指针崩在 Telecom 回调里。
 */
object CallBus {
    private const val TAG = "AndroidShareCall"

    /** LinkService 在链路启动时注入；链路断开、服务停止时置空。 */
    @Volatile
    var sender: ((Int, ByteArray) -> Boolean)? = null

    /** 本机每通电话一个 reqId，收到 OP_RESULT 时靠它找回是哪一通。 */
    private val seq = AtomicInteger(1)

    fun nextReqId(): Int {
        var v = seq.incrementAndGet()
        if (v > 0x7FFF) {
            seq.set(1)
            v = 2
        }
        return v
    }

    fun send(type: Int, payload: ByteArray): Boolean {
        val s = sender ?: run {
            FileLog.w(TAG, "链路未就绪，丢弃 ${payload.size} 字节")
            return false
        }
        return try {
            s(type, payload)
        } catch (t: Throwable) {
            FileLog.e(TAG, "发送失败", t)
            false
        }
    }

    /** 业务帧统一走 DATA，op 首字节自己区分是拨号、短信还是结果。 */
    fun sendBusiness(payload: ByteArray): Boolean = send(CshrFrame.DATA, payload)

    interface Listener {
        fun onResult(reqId: Int, reqOp: Int, ok: Boolean, err: String) {}
        fun onRemoteCallState(state: Int, number: String, displayName: String, durationMs: Long) {}
        fun onRemoteRing(number: String) {}

        /** 手机侧的看这里：平板要拨一个号码。 */
        fun onDialRequest(reqId: Int, slot: Int, number: String) {}

        /** 手机侧的看这里：平板那边挂断了。 */
        fun onHangupRequest(reqId: Int) {}

        /** 手机侧的看这里：平板要发一条短信。 */
        fun onSmsSendRequest(reqId: Int, slot: Int, number: String, body: String) {}

        /** 平板侧的看这里：手机把本机收到的短信转发过来了。 */
        fun onSmsReceived(tsMillis: Long, address: String, body: String) {}

        /** 平板侧的看这里：手机那张卡的身份/状态。 */
        fun onSimState(sim: ShareMsg.SimState) {}

        /** 平板侧的看这里：手机那张卡的信号。 */
        fun onRemoteSignal(slot: Int, level: Int, dBm: Int) {}

        /** 手机侧的看这里：平板点了投屏，要我去申请采集授权。 */
        fun onCastRequest() {}

        /** 平板侧的看这里：手机要开始发画面了，先把监听端立起来。 */
        fun onCastOffer() {}

        /** 两侧都看：对方把投屏停了。 */
        fun onCastStop() {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /** 链路侧收到 DATA 帧后原样丢进来，这里按 op 首字节分派。 */
    fun dispatch(payload: ByteArray) {
        when (ShareMsg.opOf(payload)) {
            ShareMsg.OP_RESULT -> {
                val r = runCatching { ShareMsg.decodeResult(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "结果 reqId=${r.reqId} op=${r.reqOp} ok=${r.ok} err=${r.err}")
                listeners.forEach { runCatching { it.onResult(r.reqId, r.reqOp, r.ok, r.err) } }
            }

            ShareMsg.OP_CALL -> {
                val c = runCatching { ShareMsg.decodeCall(payload) }.getOrNull() ?: return
                if (c.state == ShareMsg.CALL_RINGING) {
                    listeners.forEach { runCatching { it.onRemoteRing(c.number) } }
                }
                listeners.forEach {
                    runCatching { it.onRemoteCallState(c.state, c.number, c.displayName, c.durationMs) }
                }
            }

            ShareMsg.OP_DIAL -> {
                val d = runCatching { ShareMsg.decodeDial(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "拨号请求 reqId=${d.reqId} 号码=${d.number}")
                listeners.forEach { runCatching { it.onDialRequest(d.reqId, d.slot, d.number) } }
            }

            ShareMsg.OP_HANGUP -> {
                val h = runCatching { ShareMsg.decodeHangup(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "挂断请求 reqId=${h.reqId}")
                listeners.forEach { runCatching { it.onHangupRequest(h.reqId) } }
            }

            ShareMsg.OP_SMS_SEND -> {
                val s = runCatching { ShareMsg.decodeSmsSend(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "短信请求 reqId=${s.reqId} 号码=${s.number} ${s.body.length} 字")
                listeners.forEach {
                    runCatching { it.onSmsSendRequest(s.reqId, s.slot, s.number, s.body) }
                }
            }

            ShareMsg.OP_SMS -> {
                val s = runCatching { ShareMsg.decodeSms(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "短信转发 ${s.address} ${s.body.length} 字")
                listeners.forEach {
                    runCatching { it.onSmsReceived(s.tsMillis, s.address, s.body) }
                }
            }

            ShareMsg.OP_SIM -> {
                val s = runCatching { ShareMsg.decodeSim(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "远端 SIM slot=${s.slot} state=${s.simState} 运营商=${s.carrier} 号=${s.number}")
                listeners.forEach { runCatching { it.onSimState(s) } }
            }

            ShareMsg.OP_SIGNAL -> {
                val g = runCatching { ShareMsg.decodeSignal(payload) }.getOrNull() ?: return
                FileLog.i(TAG, "远端信号 slot=${g.slot} level=${g.level} ${g.dBm}dBm")
                listeners.forEach { runCatching { it.onRemoteSignal(g.slot, g.level, g.dBm) } }
            }

            ShareMsg.OP_CAST_REQ -> {
                FileLog.i(TAG, "对端请求投屏")
                listeners.forEach { runCatching { it.onCastRequest() } }
            }

            ShareMsg.OP_CAST_OFFER -> {
                FileLog.i(TAG, "对端要开始投屏，准备接收")
                listeners.forEach { runCatching { it.onCastOffer() } }
            }

            ShareMsg.OP_CAST_STOP -> {
                FileLog.i(TAG, "对端停止了投屏")
                listeners.forEach { runCatching { it.onCastStop() } }
            }

            else -> Log.d(TAG, "未处理业务帧 op=${ShareMsg.opOf(payload)}")
        }
    }
}
