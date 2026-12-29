package com.androidshare.home.telecom

import android.content.Context
import android.util.Log
import com.androidshare.share.ShareMsg

/**
 * "从自带拨号器拨出去"的那一通电话的会话状态。
 *
 * 为什么需要它：这条路绕开了 Telecom（`placeCall` 是在拨号器进程里被 hook 掉的），
 * 所以系统里既没有 [ShareConnectionService] 的 Connection，也没有 [ShareInCallService]
 * 的 Call。可通话界面 [com.androidshare.home.dialer.InCallActivity] 原来只认这两样，
 * 一进界面就判"没有活动通话"，1.2 秒后自己 finish —— 用户看到的就是"点了拨号，
 * 界面一闪就退回桌面，也没有声音"。
 *
 * 于是把这一通的状态单独记在这里：谁拨的、什么状态、挂断发哪儿。界面和音频都看它。
 */
object NativeCallSession {

    private const val TAG = "AndroidShareCall"

    /** 没有通话时的 reqId。 */
    private const val NONE = -1

    @Volatile
    private var reqId: Int = NONE

    /** 这通电话的号码（脱敏前，只在本进程里用）。 */
    @Volatile
    var number: String = ""
        private set

    /** 最近一次从手机侧收到的通话状态：DIALING / OFFHOOK / IDLE。 */
    @Volatile
    var state: Int = ShareMsg.CALL_IDLE
        private set

    /** 失败原因（拨不出去时给界面用）。 */
    @Volatile
    var error: String = ""
        private set

    private val listener = object : CallBus.Listener {
        override fun onResult(req: Int, reqOp: Int, ok: Boolean, err: String) {
            if (!isMine(req) || reqOp != ShareMsg.OP_DIAL) return
            if (!ok) {
                Log.w(TAG, "自带拨号失败 reqId=$req: $err")
                error = err.ifBlank { "手机侧未接通" }
                state = ShareMsg.CALL_IDLE
            }
        }

        override fun onRemoteCallState(state: Int, number: String, displayName: String, durationMs: Long) {
            if (reqId == NONE) return
            if (number.isNotEmpty() && this@NativeCallSession.number.isEmpty()) {
                this@NativeCallSession.number = number
            }
            Log.i(TAG, "自带拨号状态 → $state（reqId=$reqId）")
            this@NativeCallSession.state = state
            if (state == ShareMsg.CALL_OFFHOOK) {
                CallAudioPlayer.start()
            }
            if (state == ShareMsg.CALL_IDLE) {
                CallAudioPlayer.stop()
                clear()
            }
        }

        override fun onHangupRequest(req: Int) {
            if (!isMine(req)) return
            Log.i(TAG, "手机侧挂断 reqId=$req")
            CallAudioPlayer.stop()
            clear()
        }
    }

    private fun isMine(req: Int) = reqId != NONE && req == reqId

    /** 拨号器那边把请求发出去了：登记这一通，界面随后才起得来。 */
    fun begin(req: Int, num: String, ctx: Context) {
        reqId = req
        number = num
        state = ShareMsg.CALL_DIALING
        error = ""
        CallAudioPlayer.init(ctx)
        CallBus.addListener(listener)
        Log.i(TAG, "登记自带拨号 reqId=$req")
    }

    fun isActive(): Boolean = reqId != NONE

    /** 界面上的挂断：发 OP_HANGUP，让手机侧真的挂掉。 */
    fun hangup(): Boolean {
        if (reqId == NONE) return false
        val ok = CallBus.sendBusiness(ShareMsg.encodeHangup(ShareMsg.Hangup(reqId)))
        Log.i(TAG, "自带拨号挂断 reqId=$reqId ok=$ok")
        CallAudioPlayer.stop()
        clear()
        return true
    }

    private fun clear() {
        reqId = NONE
        state = ShareMsg.CALL_IDLE
        CallBus.removeListener(listener)
    }
}
