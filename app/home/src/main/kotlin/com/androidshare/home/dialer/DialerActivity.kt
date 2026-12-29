package com.androidshare.home.dialer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R
import com.androidshare.home.telecom.ShareCalls
import com.androidshare.share.AppState

/**
 * 拨号盘。
 *
 * 这是「平板用自带界面打电话」的入口：桌面上的「电话」图标、联系人的
 * `ACTION_DIAL`、都落在这里，拨出去一律走 [ShareCalls] 指定的自建电话账号，
 * 由手机用自己的 SIM 真实呼出。
 *
 * 通道没连上时不假装能拨：直接提示先回首页建连，免得用户看着"正在呼叫"转圈。
 */
class DialerActivity : Activity() {

    private lateinit var tvNumber: TextView
    private lateinit var tvPeer: TextView
    private val buf = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dialer)

        tvNumber = findViewById(R.id.tv_number)
        tvPeer = findViewById(R.id.tv_peer)

        findViewById<View>(R.id.tv_back).setOnClickListener { finish() }

        // 数字键：布局里是死键面，这里统一挂一次监听，省得每个键写一遍
        val pad = findViewById<TableLayout>(R.id.pad)
        for (r in 0 until pad.childCount) {
            val row = pad.getChildAt(r) as? TableRow ?: continue
            for (c in 0 until row.childCount) {
                val key = row.getChildAt(c) as? TextView ?: continue
                key.setOnClickListener { append(key.text.toString()) }
            }
        }

        val back = findViewById<TextView>(R.id.btn_backspace)
        back.setOnClickListener { removeLast() }
        back.setOnLongClickListener {
            if (buf.isNotEmpty()) {
                buf.setLength(0)
                render()
            }
            true
        }

        findViewById<View>(R.id.btn_call).setOnClickListener { dial() }

        // 从联系人/其他应用转过来的号码：ACTION_DIAL tel:xxx
        intent?.data?.schemeSpecificPart?.let { prefill(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.schemeSpecificPart?.let { prefill(it) }
    }

    override fun onResume() {
        super.onResume()
        tvPeer.text = if (AppState.connected) {
            "已连接 ${AppState.peerName.ifBlank { "手机" }}"
        } else {
            "未连接手机"
        }
    }

    // ------------------------------------------------------------ 号码输入

    private fun append(ch: String) {
        if (buf.length >= 32) return
        buf.append(ch)
        render()
    }

    private fun removeLast() {
        if (buf.isNotEmpty()) {
            buf.setLength(buf.length - 1)
            render()
        }
    }

    private fun prefill(number: String) {
        buf.setLength(0)
        buf.append(number.take(32))
        render()
    }

    private fun render() {
        tvNumber.text = buf.toString()
    }

    // ------------------------------------------------------------ 拨号

    private fun dial() {
        val number = buf.toString()
        if (number.isEmpty()) {
            toast("先输号码")
            return
        }
        if (!AppState.connected) {
            toast("通道未连接：先回「安卓互联」首页和手机建立连接")
            return
        }
        if (!ShareCalls.place(this, number)) {
            toast("拨号失败：电话账号未就绪")
            return
        }
        // 系统版（已设为默认电话应用）会由 Telecom 拉起界面；这里先拉一遍兜住回退版，
        // singleTop 下重复拉起只是复用同一个 Activity。
        InCallActivity.start(this, number)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        fun start(ctx: Context) {
            runCatching {
                ctx.startActivity(
                    Intent(ctx, DialerActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
