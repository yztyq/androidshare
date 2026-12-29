package com.androidshare.home.sms

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R
import com.androidshare.home.telecom.CallBus
import com.androidshare.share.AppState
import com.androidshare.share.ShareMsg

/**
 * 一个号码的短信会话。
 *
 * 发送不经系统短信栈：系统那边只有平板自己那张无服务的卡，发不出去。
 * 这里统一走 [CallBus] 的 OP_SMS_SEND，让手机用它的卡真实发出；
 * 手机回的 OP_RESULT 决定这条算"已发出"还是"失败"。
 */
class SmsThreadActivity : Activity(), CallBus.Listener {

    private lateinit var address: String
    private lateinit var list: LinearLayout
    private lateinit var sv: ScrollView
    private lateinit var etBody: EditText

    /** reqId → 待确认的内容，收到回执才落库。 */
    private val pending = HashMap<Int, String>()

    private val onNewSms = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sms_thread)

        address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty()
        list = findViewById(R.id.list)
        sv = findViewById(R.id.sv)
        etBody = findViewById(R.id.et_body)

        findViewById<TextView>(R.id.tv_peer).text = address
        findViewById<View>(R.id.tv_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_send).setOnClickListener { send() }

        CallBus.addListener(this)
        render()
    }

    override fun onDestroy() {
        CallBus.removeListener(this)
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        val f = IntentFilter(SmsReceiver.ACTION_NEW_SMS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(onNewSms, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(onNewSms, f)
        }
    }

    override fun onStop() {
        runCatching { unregisterReceiver(onNewSms) }
        super.onStop()
    }

    // ------------------------------------------------------------ 发送

    private fun send() {
        val body = etBody.text.toString().trim()
        if (body.isEmpty()) return
        if (!AppState.connected) {
            toast("通道未连接：先回「安卓互联」首页和手机建立连接")
            return
        }
        val reqId = CallBus.nextReqId()
        val ok = CallBus.sendBusiness(
            ShareMsg.encodeSmsSend(ShareMsg.SmsSend(reqId, 0, address, body)),
        )
        if (!ok) {
            toast("发送失败：通道未就绪")
            return
        }
        pending[reqId] = body
        toast("发送中…")
    }

    override fun onResult(reqId: Int, reqOp: Int, ok: Boolean, err: String) {
        if (reqOp != ShareMsg.OP_SMS_SEND) return
        val body = pending.remove(reqId) ?: return
        runOnUiThread {
            if (ok) {
                SmsStore.append(this, address, body, true)
                etBody.setText("")
                render()
            } else {
                toast("发送失败：${err.ifBlank { "手机侧拒收" }}")
            }
        }
    }

    override fun onSmsReceived(tsMillis: Long, address: String, body: String) {
        if (address != this.address) return
        runOnUiThread {
            SmsStore.append(this, address, body, false)
            render()
        }
    }

    // ------------------------------------------------------------ 气泡

    private fun render() {
        list.removeAllViews()
        SmsStore.thread(this, address).forEach { m ->
            list.addView(bubble(m.body, m.out))
        }
        if (list.childCount == 0) {
            list.addView(TextView(this).apply {
                text = "这个会话还没有内容"
                textSize = 13f
                setTextColor(getColor(R.color.text_sub))
                gravity = Gravity.CENTER
                setPadding(0, dp(24), 0, dp(24))
            })
        }
        sv.post { sv.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubble(text: String, out: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (out) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5) }
        }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(getColor(R.color.text))
            setBackgroundResource(if (out) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxWidth = (resources.displayMetrics.widthPixels * 0.62f).toInt()
        }
        row.addView(tv)
        return row
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        private const val EXTRA_ADDRESS = "as_sms_address"

        fun start(ctx: Context, address: String) {
            runCatching {
                ctx.startActivity(
                    Intent(ctx, SmsThreadActivity::class.java)
                        .putExtra(EXTRA_ADDRESS, address)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
