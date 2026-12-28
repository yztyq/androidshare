package com.androidshare.home

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R
import com.androidshare.auth.Pairing
import com.androidshare.capture.PhoneTelephony
import com.androidshare.capture.ScreenCaptureService
import com.androidshare.home.net.P2pClient
import com.androidshare.home.net.P2pHostService
import com.androidshare.home.net.SoftApClient
import com.androidshare.home.net.SoftApHostService
import com.androidshare.home.net.TunnelVpnService
import com.androidshare.recv.ReceiverActivity
import com.androidshare.share.AppState
import com.androidshare.transport.CshrFrame

/**
 * 「安卓互联」主界面。
 *
 * 一个应用两副面孔：设置里选角色，发送端负责采集推送，接收端负责监听出画面。
 * 不拆成「手机版/平板版」两个包 —— 用户装的就该是同一个东西，
 * 换台设备换个角色而已。
 *
 * 界面不做二级页：四张卡点下去要么直接动作，要么弹一个对话框。
 * 齿轮里的设置也是对话框，不是新页面。
 */
class HomeActivity : Activity() {

    private lateinit var settings: AppSettings
    private lateinit var subTitle: TextView

    private lateinit var iconNet: ImageView
    private lateinit var dotNet: View
    private lateinit var subNet: TextView

    private lateinit var iconCall: ImageView
    private lateinit var dotCall: View
    private lateinit var subCall: TextView

    private lateinit var iconSms: ImageView
    private lateinit var dotSms: View
    private lateinit var subSms: TextView

    private lateinit var iconCast: ImageView
    private lateinit var dotCast: View
    private lateinit var subCast: TextView

    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        settings = AppSettings(this)

        // 会话认证的 PSK 是 PBKDF2 算出来的，别等点"投屏"才在主线程现算
        Pairing.prewarm()

        subTitle = findViewById(R.id.tv_subtitle)

        findViewById<TextView>(R.id.dev_model).text = DeviceInfo.model(this)
        findViewById<TextView>(R.id.dev_version).text = DeviceInfo.version()
        findViewById<TextView>(R.id.dev_platform).text = DeviceInfo.platform()
        findViewById<TextView>(R.id.dev_kernel).text = DeviceInfo.kernel()

        iconNet = findViewById(R.id.icon_net)
        dotNet = findViewById(R.id.dot_net)
        subNet = findViewById(R.id.sub_net)

        iconCall = findViewById(R.id.icon_call)
        dotCall = findViewById(R.id.dot_call)
        subCall = findViewById(R.id.sub_call)

        iconSms = findViewById(R.id.icon_sms)
        dotSms = findViewById(R.id.dot_sms)
        subSms = findViewById(R.id.sub_sms)

        iconCast = findViewById(R.id.icon_cast)
        dotCast = findViewById(R.id.dot_cast)
        subCast = findViewById(R.id.sub_cast)

        findViewById<View>(R.id.btn_settings).setOnClickListener { showSettings() }

        findViewById<View>(R.id.card_cast).setOnClickListener { onCastClick() }
        findViewById<View>(R.id.card_net).setOnClickListener { onNetClick() }
        findViewById<View>(R.id.card_call).setOnClickListener {
            if (AppState.callText.isNotEmpty()) toast(AppState.callText) else toast("暂无通话")
        }
        findViewById<View>(R.id.card_sms).setOnClickListener {
            if (AppState.smsText.isNotEmpty()) toast(AppState.smsText) else toast("暂无短信")
        }

        ui.post(tick)

        // 联调入口：am start --ez netAutoStart true 直接拉起网络共享。
        // 红魔的 AutoLaunch 会拦外部 start-foreground-service，走 App 内部启动才放行。
        // 用完立刻清掉：Activity 因配置变化重建时 getIntent() 仍是同一个 Intent，
        // 留着 extra 会在重建后再触发一次 onNetClick，那一次判定为「已开启」就把服务关了。
        if (intent?.getBooleanExtra(EXTRA_NET_AUTOSTART, false) == true) {
            intent.removeExtra(EXTRA_NET_AUTOSTART)
            ui.postDelayed({ onNetClick() }, 800)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        super.onDestroy()
    }

    // ------------------------------------------------------------ 状态刷新

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    private fun refresh() {
        val on = AppState.connected

        subTitle.text = when {
            on && AppState.peerName.isNotBlank() -> "通信共享 · 已连接${AppState.peerName}"
            on -> "通信共享 · 已连接"
            AppState.casting -> "通信共享 · 正在发送"
            AppState.receiving -> "通信共享 · 等待对方连接"
            else -> "通信共享 · 未连接"
        }

        // 网络共享：隧道开着、链路也在，两件事都真才点亮
        val netOn = AppState.netSharing && AppState.connected
        val netText = when {
            !AppState.connected -> "需先连上手机"
            AppState.netSharing -> "网络共享 · 已开启"
            else -> "网络共享 · 未开启"
        }
        setFeature(iconNet, dotNet, subNet, netOn, netText)

        // 通话/短信"能不能用"从哪看，取决本机角色：
        //   发送端 = 拿我自己的 SIM 出去，看本机有没有 telephony；
        //   接收端 = 借用对方的 SIM，看对端 HELLO 声明的能力位。
        // 一律只看对端的话，手机明明插着卡却会显示"对方未声明语音能力"。
        val localTelephony = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val voice = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_VOICE) != 0
            )
        val sms = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_SMS) != 0
            )

        setFeature(
            iconCall, dotCall, subCall, voice,
            when {
                voice && AppState.callText.isNotEmpty() -> AppState.callText
                voice -> "已连接"
                on -> "对方未声明语音能力"
                else -> "需在手机侧授权"
            },
        )

        setFeature(
            iconSms, dotSms, subSms, sms,
            when {
                sms && AppState.smsText.isNotEmpty() -> AppState.smsText.take(18)
                sms -> "已连接"
                on -> "对方未声明短信能力"
                else -> "需在手机侧授权"
            },
        )

        val castOn = AppState.casting || AppState.receiving
        setFeature(
            iconCast, dotCast, subCast, castOn,
            when {
                AppState.casting -> "正在发送"
                AppState.receiving -> "正在接收"
                else -> "未连接"
            },
        )
    }

    private fun setFeature(
        icon: ImageView,
        dot: View,
        sub: TextView,
        on: Boolean,
        text: String,
    ) {
        icon.setBackgroundResource(if (on) R.drawable.bg_tile else R.drawable.bg_tile_off)
        icon.imageTintList =
            ColorStateList.valueOf(getColor(if (on) R.color.accent else R.color.text_sub))
        dot.setBackgroundResource(if (on) R.drawable.dot_on else R.drawable.dot_off)
        sub.text = text
        sub.setTextColor(getColor(if (on) R.color.accent else R.color.text_sub))
    }

    // ------------------------------------------------------------ 投屏卡片

    private fun onCastClick() {
        if (AppState.casting) {
            startService(ScreenCaptureService.stopIntent(this))
            AppState.casting = false
            toast("已停止发送")
            return
        }
        if (settings.isSender) requestCapture() else startReceiver()
    }

    private fun requestCapture() {
        if (settings.host.isBlank()) {
            toast("先在设置里填对方的 IP")
            showSettings()
            return
        }
        // 通信共享的权限先要一遍，被拒也照样能投屏，只是对应功能降级
        if (!permsGranted()) {
            if (!permAsked) {
                permAsked = true
                @Suppress("DEPRECATION")
                requestPermissions(PhoneTelephony.PERMISSIONS, REQ_PERMS)
            }
            return
        }
        goCapture()
    }

    private fun permsGranted(): Boolean = PhoneTelephony.PERMISSIONS.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val missing = PhoneTelephony.PERMISSIONS.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            toast("缺 ${missing.size} 项权限，通话短信会降级")
        }
        goCapture()
    }

    private fun goCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) startTunnel()
            else toast("没给 VPN 授权，网络共享用不了")
            return
        }
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消投屏授权")
            return
        }
        val intent = ScreenCaptureService.startIntent(
            this, resultCode, data, settings.host, settings.port,
        )
        startService(intent)
        AppState.casting = true
        toast("开始投屏到 ${settings.host}:${settings.port}")
        Log.i(TAG, "起采集服务 → ${settings.host}:${settings.port}")
    }

    private fun startReceiver() {
        startActivity(
            Intent(this, ReceiverActivity::class.java)
                .putExtra(ReceiverActivity.EXTRA_PORT, settings.port),
        )
        AppState.receiving = true
    }

    // ------------------------------------------------------------ 网络共享

    /**
     * 网络共享是平板借手机的数据出去。它必须排在链路之后：
     * 隧道里所有帧都要走那条已经连上的 CSHR 连接，没连上就开隧道只是白建一个 tun。
     */
    private fun onNetClick() {
        if (AppState.netSharing) {
            stopService(Intent(this, SoftApHostService::class.java))
            stopService(Intent(this, SoftApClient::class.java))
            stopService(Intent(this, P2pHostService::class.java))
            stopService(Intent(this, P2pClient::class.java))
            AppState.netSharing = false
            toast("网络共享已关闭")
            return
        }
        // 软 AP 本身就是系统级能力，不依赖 CSHR 链路
        val sender = AppSettings(this).isSender
        val svc = if (sender) SoftApHostService::class.java else SoftApClient::class.java
        startForegroundService(Intent(this, svc))
        AppState.netSharing = true
        toast(if (sender) "热点已开启（本机当网关）" else "正在接入手机热点")
        Log.i(TAG, "起网络共享服务：${svc.simpleName}")
    }

    /** 旧路线保留：VpnService 隧道，暂时不再从这里启动。 */
    private fun startTunnel() {
        startForegroundService(Intent(this, TunnelVpnService::class.java))
        toast("网络共享已开启")
        Log.i(TAG, "起隧道服务")
    }

    // ------------------------------------------------------------ 设置

    private fun showSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val rg = v.findViewById<RadioGroup>(R.id.rg_role)
        val etHost = v.findViewById<EditText>(R.id.et_host)
        val etPort = v.findViewById<EditText>(R.id.et_port)

        rg.check(if (settings.isSender) R.id.rb_send else R.id.rb_recv)
        etHost.setText(settings.host)
        etPort.setText(settings.port.toString())

        AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(v)
            .setPositiveButton("保存") { _, _ ->
                settings.role = if (rg.checkedRadioButtonId == R.id.rb_recv) {
                    AppSettings.ROLE_RECV
                } else {
                    AppSettings.ROLE_SEND
                }
                settings.host = etHost.text.toString()
                etPort.text.toString().toIntOrNull()
                    ?.takeIf { it in 1..65535 }
                    ?.let { settings.port = it }
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AndroidShareHome"
        private const val REQ_CAPTURE = 1001
        private const val REQ_PERMS = 1002
        private const val REQ_VPN = 1003

        /** 联调入口：am start --ez netAutoStart true 直接拉起网络共享，省掉人工点卡片。 */
        const val EXTRA_NET_AUTOSTART = "netAutoStart"

        /** 权限只问一次，跨 Activity 重建保留。 */
        private var permAsked = false
    }
}
