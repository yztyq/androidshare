package com.androidshare.home.telecom

import android.os.Handler
import android.os.Looper
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import com.androidshare.share.ShareMsg

/**
 * 平板侧的通话出口。
 *
 * 走 self-managed：系统只管把「拨号器点了拨号」这件事交给我们，通话音频由我们
 * 自己接管（后续用 AUDIO 帧在两端对传），不依赖任何 RIL / SIM 卡账号。
 *
 * 一次呼叫的时序：
 *   Dialer → Telecom → onCreateOutgoingConnection → 发 OP_DIAL
 *   → 手机侧真实拨号 → 回 OP_RESULT → setActive()（系统界面变「通话中」）
 * 失败或 15 秒没回音则 setDisconnected，系统界面显示呼叫失败，不会挂在拨号中。
 */
class ShareConnectionService : ConnectionService() {

    override fun onCreate() {
        super.onCreate()
        // 音频播放器要跟着通话走：通上开场、挂断收场
        CallAudioPlayer.init(this)
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        val address = request.address
        val number = address?.schemeSpecificPart.orEmpty()
        Log.i(TAG, "拨号请求：$number（账号类型：${if (PhoneAccounts.isSim(this)) "SIM" else "self-managed"}）")
        val call = ShareCall(number)
        // self-managed 账号必须打上这个标记；SIM 账号反而不该打，
        // 否则 Telecom 会把它当成"应用自管通话"，不走正常的通话路由。
        if (!PhoneAccounts.isSim(this)) {
            call.setConnectionProperties(Connection.PROPERTY_SELF_MANAGED)
        }
        call.setAddress(address, TelecomManager.PRESENTATION_ALLOWED)
        call.setCallerDisplayName(number, TelecomManager.PRESENTATION_ALLOWED)
        call.setAudioModeIsVoip(true)
        call.setInitializing()
        call.setDialing()
        call.begin()
        return call
    }

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ): Connection {
        // 来电方向这一期未接：手机侧还没往通道里推 RINGING。
        Log.i(TAG, "来电请求，暂未支持")
        return Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR, "暂不支持来电"))
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        Log.w(TAG, "来电建立失败")
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest,
    ) {
        Log.w(TAG, "拨号建立失败")
    }

    /**
     * 一通 self-managed 通话。
     *
     * 对照关系：reqId 是本机发出去的拨号序号，手机侧回 OP_RESULT 时原样带回，
     * 用它过滤掉别的通话的结果（多通并存时不会串）。
     */
    private class ShareCall(private val number: String) : Connection(), CallBus.Listener {

        private val reqId = CallBus.nextReqId()
        private val main = Handler(Looper.getMainLooper())
        private var settled = false

        private val timeout = Runnable {
            if (!settled) {
                Log.w(TAG, "拨号超时 reqId=$reqId")
                fail("手机侧没有响应")
            }
        }

        fun begin() {
            current = this
            CallBus.addListener(this)
            main.postDelayed(timeout, 15_000L)
            val sent = CallBus.sendBusiness(ShareMsg.encodeDial(ShareMsg.Dial(reqId, 0, number)))
            if (!sent) fail("通道未连接")
        }

        override fun onResult(reqId: Int, reqOp: Int, ok: Boolean, err: String) {
            if (reqId != this.reqId || reqOp != ShareMsg.OP_DIAL || settled) return
            main.post {
                if (settled) return@post
                if (ok) {
                    settled = true
                    main.removeCallbacks(timeout)
                    Log.i(TAG, "手机侧已拨出 reqId=$reqId")
                    setActive()
                    CallAudioPlayer.start()
                } else {
                    fail(err.ifBlank { "手机侧拨号失败" })
                }
            }
        }

        /**
         * 手机侧上报的通话状态。
         *
         * 这条以前是断的：手机侧用 RIL_IND 推，平板只认 DATA，于是"对方挂了"永远收不到，
         * 平板就一直停在通话中，下一通也拨不出去。
         */
        override fun onRemoteCallState(
            state: Int,
            number: String,
            displayName: String,
            durationMs: Long,
        ) {
            main.post {
                when (state) {
                    ShareMsg.CALL_OFFHOOK -> if (!settled) {
                        settled = true
                        main.removeCallbacks(timeout)
                        Log.i(TAG, "手机侧通话中 reqId=$reqId")
                        setActive()
                        CallAudioPlayer.start()
                    }

                    ShareMsg.CALL_IDLE -> {
                        if (settled) {
                            Log.i(TAG, "手机侧已挂断 reqId=$reqId")
                            end(CONNECTION_END_REMOTE)
                        } else {
                            fail("手机侧未接通")
                        }
                    }
                }
            }
        }

        override fun onDisconnect() {
            Log.i(TAG, "本机挂断 reqId=$reqId")
            CallBus.sendBusiness(ShareMsg.encodeHangup(ShareMsg.Hangup(reqId)))
            end(CONNECTION_END_LOCAL)
        }

        override fun onAbort() {
            CallBus.sendBusiness(ShareMsg.encodeHangup(ShareMsg.Hangup(reqId)))
            end(CONNECTION_END_LOCAL)
        }

        private fun fail(reason: String) {
            Log.w(TAG, "拨号失败：$reason")
            main.removeCallbacks(timeout)
            settled = true
            clearCurrent()
            CallBus.removeListener(this)
            CallAudioPlayer.stop()
            setDisconnected(DisconnectCause(DisconnectCause.ERROR, reason))
            destroy()
        }

        private fun end(endKind: Int) {
            if (!settled) settled = true
            main.removeCallbacks(timeout)
            clearCurrent()
            CallBus.removeListener(this)
            CallAudioPlayer.stop()
            if (endKind == CONNECTION_END_LOCAL) {
                setDisconnected(DisconnectCause(DisconnectCause.LOCAL, "通话结束"))
            } else {
                setDisconnected(DisconnectCause(DisconnectCause.REMOTE, "对端结束"))
            }
            destroy()
        }

        private fun clearCurrent() {
            if (current === this) current = null
        }

        companion object {
            private const val TAG = "AndroidShareCall"
            private const val CONNECTION_END_LOCAL = 1
            private const val CONNECTION_END_REMOTE = 2

            /** 系统 InCallUI 由 Telecom 管，App 内没有按钮，挂断入口只能从代码走。 */
            @Volatile
            var current: ShareCall? = null
                private set
        }
    }

    companion object {
        private const val TAG = "AndroidShareCall"

        /** 挂掉当前这通电话。走的是本机挂断那条路径，会真的发 OP_HANGUP 给手机。 */
        fun hangupCurrent(): Boolean {
            val c = ShareCall.current ?: return false
            c.onDisconnect()
            return true
        }

        /** 当前有没有一通我们自己的通话在挂着（界面用它判断要不要留在前台）。 */
        fun hasCurrent(): Boolean = ShareCall.current != null
    }
}
