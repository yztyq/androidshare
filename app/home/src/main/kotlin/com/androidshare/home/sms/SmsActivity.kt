package com.androidshare.home.sms

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R

/**
 * 短信：会话列表。
 *
 * 本机被设成默认短信应用后，桌面「短信」图标、「短信」类 intent 都进这里。
 * 内容只来自 [SmsStore]（自己发出去的 + 手机转发过来的），不读系统短信库。
 */
class SmsActivity : Activity() {

    private lateinit var list: LinearLayout
    private lateinit var tvEmpty: TextView

    private val onNewSms = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sms)

        list = findViewById(R.id.list)
        tvEmpty = findViewById(R.id.tv_empty)

        findViewById<View>(R.id.tv_back).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_new).setOnClickListener { askNumber() }

        // sms:123 / smsto:123 直接进会话
        intent?.data?.let { u: Uri ->
            val addr = u.schemeSpecificPart.substringBefore('?')
            if (addr.isNotBlank()) {
                SmsThreadActivity.start(this, addr)
                finish()
            }
        }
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

    override fun onResume() {
        super.onResume()
        render()
    }

    // ------------------------------------------------------------ 列表

    private fun render() {
        val threads = SmsStore.threads(this)
        list.removeAllViews()
        tvEmpty.visibility = if (threads.isEmpty()) View.VISIBLE else View.GONE

        threads.forEach { (addr, last) ->
            list.addView(row(addr, last))
        }
    }

    private fun row(address: String, last: SmsStore.Msg): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = address
            textSize = 16f
            setTextColor(getColor(R.color.text))
            setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = (if (last.out) "我：" else "") + last.body
            textSize = 13f
            setTextColor(getColor(R.color.text_sub))
            maxLines = 1
        })

        val time = TextView(this).apply {
            text = fmt(last.ts)
            textSize = 12f
            setTextColor(getColor(R.color.text_sub))
        }

        row.addView(col)
        row.addView(time)
        row.setOnClickListener { SmsThreadActivity.start(this, address) }
        return row
    }

    private fun fmt(ms: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(ms))

    // ------------------------------------------------------------ 新建

    private fun askNumber() {
        val et = EditText(this).apply {
            hint = "对方号码"
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle("新建短信")
            .setView(et)
            .setPositiveButton("确定") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isNotEmpty()) SmsThreadActivity.start(this, n)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        fun start(ctx: Context) {
            runCatching {
                ctx.startActivity(
                    Intent(ctx, SmsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
