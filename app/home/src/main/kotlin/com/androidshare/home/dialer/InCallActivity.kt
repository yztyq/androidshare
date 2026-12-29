package com.androidshare.home.dialer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.util.Log
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R
import com.androidshare.home.telecom.CallBus
import com.androidshare.home.telecom.NativeCallSession
import com.androidshare.home.telecom.ShareConnectionService
import com.androidshare.share.ShareMsg

/**
 * 通话中界面。
 *
 * 两个来源，一个界面：
 *  1) 系统版：本机是默认电话应用时，Telecom 把 [Call] 交给 [ShareInCallService]，
 *     这里读它、注册回调，挂断走 `Call.disconnect()`（系统会回头调 Connection.onDisconnect）。
 *  2) 回退版：还没拿到默认电话角色时，界面自己拉起，状态靠 [CallBus] 推，
 *     挂断直接找 [ShareConnectionService]。—— 这样"没设角色"也不会失去挂断入口。
 */
class InCallActivity : Activity(), CallBus.Listener {

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var tvState: TextView
    private lateinit var tvNumber: TextView
    private lateinit var tvTimer: TextView
    private lateinit var btnMute: TextView
    private lateinit var btnSpeaker: TextView
    private lateinit var btnHangup: TextView

    /** 系统版通话；为空表示走回退版。 */
    private var sysCall: Call? = null

    /** 回退版：这通电话的号码（拨号时带进来，之后由通道状态刷新）。 */
    private var fallbackNumber = ""

    /**
     * 第三版：从自带拨号器拨出去的那一通。
     *
     * 它绕开了 Telecom，系统里既没有 Connection 也没有 Call —— 只认那两样的界面会
     * 一进来就判"没有活动通话"并自己关掉（实测点完拨号界面一闪就退回桌面）。
     * 这一版的存活由 [NativeCallSession] 说了算。
     */
    private var nativeMode = false

    private var activeAt = 0L
    private var muted = false
    private var finished = false

    private val callCb = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            if (call !== sysCall) return
            renderSys(call)
        }

        override fun onDetailsChanged(call: Call, details: Call.Details) {
            if (call !== sysCall) return
            val num = details.handle?.schemeSpecificPart.orEmpty()
            if (num.isNotEmpty()) tvNumber.text = num
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_incall)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        tvState = findViewById(R.id.tv_state)
        tvNumber = findViewById(R.id.tv_number)
        tvTimer = findViewById(R.id.tv_timer)
        btnMute = findViewById(R.id.btn_mute)
        btnSpeaker = findViewById(R.id.btn_speaker)
        btnHangup = findViewById(R.id.btn_hangup)

        fallbackNumber = intent.getStringExtra(EXTRA_NUMBER).orEmpty()
        tvNumber.text = fallbackNumber

        btnHangup.setOnClickListener { hangup() }
        btnMute.setOnClickListener { toggleMute() }
        btnSpeaker.setOnClickListener { toggleSpeaker() }

        tvTimer.text = "00:00"
    }

    override fun onResume() {
        super.onResume()
        bind()
    }

    override fun onDestroy() {
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(watchdog)
        sysCall?.unregisterCallback(callCb)
        sysCall = null
        CallBus.removeListener(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------ 绑定来源

    private fun bind() {
        val c = ShareInCallService.primary()
        if (c != null) {
            sysCall = c
            CallBus.removeListener(this)
            c.registerCallback(callCb)
            renderSys(c)
            Log.i(TAG, "系统版通话：state=${c.details.state} num=${ShareInCallService.numberOf(c)}")
            return
        }

        // 自带拨号器拨出去的那一通：会话状态在 NativeCallSession 里，先认它。
        // 这一支必须排在"没有活动通话就关界面"之前，否则界面还是会秒退。
        sysCall = null
        CallBus.addListener(this)
        if (NativeCallSession.isActive()) {
            nativeMode = true
            tvState.text = "正在呼叫…"
            if (fallbackNumber.isEmpty()) tvNumber.text = NativeCallSession.number
            ui.removeCallbacks(watchdog)
            ui.post(watchdog)
            return
        }

        // 回退版：只在我们自己的通话上工作，没有就立刻退出，不留一个空界面
        if (!ShareConnectionService.hasCurrent()) {
            // 可能是 Telecom 刚创建、Call 还没到；给它 1.2 秒再判一次
            ui.postDelayed({
                if (!finished && ShareInCallService.primary() == null &&
                    !ShareConnectionService.hasCurrent() && !NativeCallSession.isActive()
                ) {
                    Log.w(TAG, "没有活动通话，关闭界面")
                    finish()
                }
            }, 1200)
            return
        }
        tvState.text = "正在呼叫…"
    }

    /**
     * 自带拨号那一路的看护：手机侧的通话状态是异步推过来的，
     * 界面自己不轮询就只能等 CallBus 回调，而 CALL_IDLE 回调可能早于界面创建。
     * 半秒看一次，最坏多显示半秒，比"界面不回消息"好。
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (finished) return
            if (!nativeMode) return
            if (!NativeCallSession.isActive()) {
                // 会话已经结束（对方挂了/失败了/被挂断）：界面留着没有意义
                if (tvState.text?.toString() != "通话结束") tvState.text = "通话结束"
                finished = true
                ui.postDelayed({ if (!isFinishing) finish() }, 500)
                return
            }
            when (NativeCallSession.state) {
                ShareMsg.CALL_OFFHOOK -> {
                    tvState.text = "通话中"
                    if (activeAt == 0L) {
                        activeAt = System.currentTimeMillis()
                        ui.removeCallbacks(ticker)
                        ui.post(ticker)
                    }
                }

                ShareMsg.CALL_RINGING -> tvState.text = "对方振铃…"
                else -> {
                    val err = NativeCallSession.error
                    tvState.text = if (err.isNotEmpty()) "呼叫失败：$err" else "正在呼叫…"
                }
            }
            ui.postDelayed(this, 500)
        }
    }

    private fun renderSys(call: Call) {
        val d = call.details
        tvState.text = when (d.state) {
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "正在呼叫…"
            Call.STATE_RINGING -> "来电"
            Call.STATE_ACTIVE -> "通话中"
            Call.STATE_HOLDING -> "已保持"
            Call.STATE_DISCONNECTING -> "正在挂断…"
            Call.STATE_DISCONNECTED -> "通话结束"
            else -> "通话中"
        }
        val num = d.handle?.schemeSpecificPart.orEmpty()
        if (num.isNotEmpty()) tvNumber.text = num

        if (d.state == Call.STATE_ACTIVE && activeAt == 0L) {
            activeAt = System.currentTimeMillis()
            ui.removeCallbacks(ticker)
            ui.post(ticker)
        }
        if (d.state == Call.STATE_DISCONNECTED) {
            finished = true
            ui.postDelayed({ finish() }, 700)
        }
    }

    // ------------------------------------------------------------ 回退版：通道状态

    override fun onRemoteCallState(
        state: Int,
        number: String,
        displayName: String,
        durationMs: Long,
    ) {
        if (sysCall != null) return
        ui.post {
            if (number.isNotEmpty()) tvNumber.text = number
            when (state) {
                ShareMsg.CALL_OFFHOOK -> {
                    tvState.text = "通话中"
                    if (activeAt == 0L) {
                        activeAt = System.currentTimeMillis()
                        ui.removeCallbacks(ticker)
                        ui.post(ticker)
                    }
                }

                ShareMsg.CALL_IDLE -> {
                    tvState.text = "通话结束"
                    finished = true
                    ui.postDelayed({ finish() }, 700)
                }
            }
        }
    }

    override fun onResult(reqId: Int, reqOp: Int, ok: Boolean, err: String) {
        if (sysCall != null) return
        if (reqOp != ShareMsg.OP_DIAL) return
        ui.post {
            if (!ok) {
                tvState.text = "呼叫失败：${err.ifBlank { "手机侧未接通" }}"
                finished = true
                ui.postDelayed({ finish() }, 1500)
            }
        }
    }

    // ------------------------------------------------------------ 按钮

    private fun hangup() {
        if (finished) return
        tvState.text = "正在挂断…"
        finished = true

        // 自带拨号那一路：系统里没有 Connection 可 disconnect，只能发 OP_HANGUP 让手机真挂
        if (nativeMode) {
            val ok = NativeCallSession.hangup()
            Log.i(TAG, "自带拨号挂断 ok=$ok")
            ui.postDelayed({ finish() }, 500)
            return
        }

        val c = sysCall
        if (c != null) {
            runCatching { c.disconnect() }
                .onFailure { Log.w(TAG, "系统版挂断失败：${it.message}") }
            ui.postDelayed({ finish() }, 1200)
            return
        }

        val ok = ShareConnectionService.hangupCurrent()
        Log.i(TAG, "回退版挂断 ok=$ok")
        ui.postDelayed({ finish() }, 600)
    }

    private fun toggleMute() {
        val svc = ShareInCallService.instance
        if (svc == null) {
            toast("静音要在系统通话里生效")
            return
        }
        muted = !muted
        svc.setMuted(muted)
        btnMute.text = if (muted) "已静音" else "静音"
    }

    private fun toggleSpeaker() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val on = !am.isSpeakerphoneOn
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = on
        btnSpeaker.text = if (on) "免提中" else "免提"
        Log.i(TAG, "免提 → $on")
    }

    // ------------------------------------------------------------ 计时

    private val ticker = object : Runnable {
        override fun run() {
            if (activeAt <= 0L) return
            val sec = ((System.currentTimeMillis() - activeAt) / 1000).coerceAtLeast(0)
            tvTimer.text = String.format(
                java.util.Locale.CHINA, "%02d:%02d", sec / 60, sec % 60,
            )
            ui.postDelayed(this, 500)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        private const val TAG = "AndroidShareCall"
        private const val EXTRA_NUMBER = "as_number"

        fun start(ctx: Context, number: String) {
            runCatching {
                ctx.startActivity(
                    Intent(ctx, InCallActivity::class.java)
                        .putExtra(EXTRA_NUMBER, number)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
    }
}
