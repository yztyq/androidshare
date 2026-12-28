package com.androidshare.home

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.androidshare.auth.Pairing
import com.androidshare.capture.PhoneTelephony
import com.androidshare.net.NetTunnel
import com.androidshare.share.AppState
import com.androidshare.transport.CshrFrame
import com.androidshare.transport.CshrLink

/**
 * 手机侧的"只连链路"服务：通信共享与网络共享出口都靠它，不需要投屏授权。
 *
 * 为什么和投屏分开：投屏必须先拿到 MediaProjection 授权（用户每次都要点一下系统弹窗），
 * 但"用平板接手机的电话、短信、上网"跟屏幕一点关系都没有。
 * 绑在一起的结果是——想发条短信也得先同意录屏，这不合理。
 *
 * 与 [com.androidshare.capture.ScreenCaptureService] 共用同一套协议和同一条
 * CSHR 链路形态，区别只在于这里不起编码器、不建 VirtualDisplay。
 */
class LinkService : Service() {

    private var link: CshrLink? = null
    private var telephony: PhoneTelephony? = null
    private var netTunnel: NetTunnel? = null

    /** 当前链路的目标地址，用来忽略"地址没变"的重连广播。 */
    private var currentHost: String = ""

    /** 平板那边开了网络共享又没连上时，会把地址告诉这里重试，省得再点一次课程界面。 */
    private val rebootRev = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val host = intent?.getStringExtra(EXTRA_HOST) ?: return
            val port = intent.getIntExtra(EXTRA_PORT, AppSettings.DEFAULT_PORT)
            if (host == currentHost && link != null) return
            Log.i(TAG, "收到重连请求 → $host:$port")
            stopAll("重新连接")
            startLink(host, port)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val f = IntentFilter(ACTION_RECONNECT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(rebootRev, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(rebootRev, f)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, AppSettings.DEFAULT_PORT)
                if (host.isBlank() || port <= 0) {
                    Log.e(TAG, "目标地址无效：$host:$port")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat(buildNotification("正在连 $host:$port"))
                if (link == null) startLink(host, port)
            }

            ACTION_STOP -> {
                stopAll("用户停止")
                stopSelf()
            }

            else -> Log.w(TAG, "未知指令：${intent?.action}")
        }
        return START_NOT_STICKY
    }

    private fun startLink(host: String, port: Int) {
        currentHost = host
        link = CshrLink(
            host = host,
            port = port,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            // 声明本机可以出短信与语音，平板据此点亮对应卡片
            caps = CshrFrame.CAP_SMS or CshrFrame.CAP_VOICE,
            listener = linkListener,
            psk = Pairing.psk(),
        ).also { it.start() }

        telephony = PhoneTelephony(
            ctx = this,
            sink = { type, payload -> link?.send(type, payload) ?: false },
        ).also { it.start() }

        // 平板 tun 里的每条 TCP 都从这条链路转发出去
        netTunnel = NetTunnel(
            sender = object : NetTunnel.Sender {
                override fun sendFrame(type: Int, payload: ByteArray) =
                    link?.send(type, payload) ?: false
            },
            log = { Log.i(TAG, "[网络] $it") },
        )
        Log.i(TAG, "链路启动 → $host:$port（不采集屏幕）")
    }

    private val linkListener = object : CshrLink.Listener {
        override fun onConnected() {
            Log.i(TAG, "链路已连上")
            AppState.connected = true
            updateNotification("已连上对方 · 通话 / 短信 / 网络共享可用")
        }

        override fun onPeerHello(name: String, caps: Int) {
            AppState.peerName = name
            AppState.peerCaps = caps
        }

        override fun onDisconnected(reason: String) {
            Log.w(TAG, "链路断开：$reason")
            AppState.connected = false
            updateNotification("链路断开：$reason")
        }

        override fun onFrame(frame: CshrFrame.Frame) {
            when (frame.type) {
                CshrFrame.RIL_REQ -> {
                    val t = telephony
                    if (t == null) Log.w(TAG, "收到 RIL 请求但通信共享未启动")
                    else t.onRequest(frame.payload)
                }
                CshrFrame.NET_OPEN, CshrFrame.NET_DATA,
                CshrFrame.NET_CLOSE, CshrFrame.NET_DNS -> {
                    val n = netTunnel
                    if (n == null) Log.w(TAG, "收到 ${frame.typeName()} 但出口未就绪")
                    else n.onFrame(frame.type, frame.payload)
                }
                CshrFrame.HEARTBEAT -> { /* 心跳由 CshrLink 内部回 ACK */ }
                CshrFrame.VIDEO_FRAME, CshrFrame.KEYFRAME_REQ, CshrFrame.INPUT ->
                    Log.d(TAG, "投屏帧 ${frame.typeName()}，本条链路不处理")
                else -> Log.d(TAG, "收到 ${frame.typeName()} ${frame.payload.size} 字节")
            }
        }
    }

    private fun stopAll(reason: String) {
        Log.i(TAG, "停止链路：$reason")
        AppState.clearLink()
        telephony?.stop()
        telephony = null
        netTunnel?.shutdown()
        netTunnel = null
        val l = link
        link = null
        currentHost = ""
        l?.stop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(rebootRev)
        } catch (_: Exception) {
        }
        stopAll("服务销毁")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "通信共享链路", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联 · 通信共享")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

    private fun startForegroundCompat(n: Notification) {
        // 与 SoftApHostService 一个路子：specialUse，不带 type 的 startForeground 在
        // Android 14 上仍然可用（本机已验证），省得再申请一类前台权限。
        startForeground(NOTIF_ID, n)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "AndroidShareLink"
        private const val CHANNEL = "androidshare_link"
        private const val NOTIF_ID = 7303

        const val ACTION_START = "com.androidshare.link.START"
        const val ACTION_STOP = "com.androidshare.link.STOP"

        /** 广播：对端地址变了（比如平板重新连上热点），让已在跑的链路换目标重连。 */
        const val ACTION_RECONNECT = "com.androidshare.link.RECONNECT"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        fun startIntent(ctx: Context, host: String, port: Int): Intent =
            Intent(ctx, LinkService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context): Intent =
            Intent(ctx, LinkService::class.java).setAction(ACTION_STOP)

        fun reconnect(ctx: Context, host: String, port: Int) {
            ctx.sendBroadcast(
                Intent(ACTION_RECONNECT)
                    .setPackage(ctx.packageName)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_PORT, port),
            )
        }
    }
}
