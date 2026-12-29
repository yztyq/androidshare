package com.androidshare.home

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.androidshare.capture.PhoneTelephony
import com.androidshare.home.file.FileHost
import com.androidshare.home.file.FileLink
import com.androidshare.home.telecom.CallAudioPlayer
import com.androidshare.home.telecom.CallAudioTap
import com.androidshare.home.telecom.CallBus
import com.androidshare.home.telecom.RemoteDialer
import com.androidshare.share.AppState
import com.androidshare.share.FileMsg
import com.androidshare.transport.CshrFrame
import com.androidshare.transport.CshrServer

/**
 * 手机侧监听服务：等平板连进来。
 *
 * 之前 home 里只有 [LinkService]（客户端，用来连对端）。手机作为"资源提供方"
 * 需要的是一个监听端，复用 core 已有的 [CshrServer]。
 *
 * 进来什么就把什么交给业务层：
 *  - DATA 帧 → [CallBus]（拨号/挂断等信令都在这条上）
 *  - 平板一连上就把 SIM 与信号推过去，不等它问
 */
class LinkServerService : Service() {

    companion object {
        private const val TAG = "AndroidShareSrvSvc"

        const val ACTION_START = "com.androidshare.home.LINK_SERVER_START"
        const val ACTION_STOP = "com.androidshare.home.LINK_SERVER_STOP"
        const val EXTRA_PORT = "port"

        private const val CH_ID = "as_server"
        private const val NOTIF_ID = NotifHub.ID

        fun start(ctx: Context, port: Int = AppSettings.CHANNEL_PORT) {
            ctx.startService(
                Intent(ctx, LinkServerService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_PORT, port)
            )
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, LinkServerService::class.java).setAction(ACTION_STOP))
        }
    }

    private var server: CshrServer? = null
    private var telephony: PhoneTelephony? = null

    /** 平板接进来的这条连接在 [AppState] 里占的那一份引用，保证加减成对。 */
    @Volatile
    private var refHeld = false

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 角色自校验：监听端只属于手机（提供方）。
     *
     * 平板要是也把 7303 监听起来，它自己的 LinkService 会连到自己头上；
     * 两个方向同时"在跑服务"，界面状态就开始来回跳。所以这里不符就退场。
     */
    override fun onCreate() {
        super.onCreate()
        if (!Role.isPhone(this)) {
            FileLog.w(TAG, "本机是 PAD 角色，7303 监听不该在这里起，退场")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 注意 intent 可能是 null：进程被杀之后系统用 START_STICKY 把服务拉回来，
        // 这时候不会带任何 intent。老代码只认带 action 的 intent，于是服务"活着"
        // 却一次都没进 startServer，7303 永远不监听——界面上就表现为一直等待对方连接。
        when (intent?.action) {
            ACTION_STOP -> {
                stopServer()
                stopSelf()
            }

            else -> {
                val port = intent?.getIntExtra(EXTRA_PORT, AppSettings.CHANNEL_PORT)
                    ?: AppSettings.CHANNEL_PORT
                // 首页 refresh() 每 8 秒会来敲一次门，正常重复启动不再落盘（以前每次
                // 一行，日志十几分钟就是几百行，真出问题时什么都看不见）。只有
                // "系统带 null intent 把服务拉回来"这种异常重建才留痕。
                if (intent?.action == null) {
                    FileLog.i(TAG, "系统重建无 action，port=$port startId=$startId")
                }
                startServer(port)
            }
        }
        return START_STICKY
    }

    private fun startServer(port: Int) {
        if (server?.isRunning == true) {
            Log.i(TAG, "监听已在 $port，不重复起")
            return
        }
        foreground()

        // 先把服务端立起来：7303 上的监听是后面所有功能的前提，
        // 任何一步初始化出问题都不该让它起不来。
        val caps = CshrFrame.CAP_SMS or CshrFrame.CAP_VOICE
        server = CshrServer(
            port = port,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            caps = caps,
            listener = object : CshrServer.Listener {
                override fun onClientConnected(name: String) {
                    FileLog.i(TAG, "平板接入：$name，推送 SIM/信号")
                    // 手机这边也要把自己标成已连接：这条连接是平板连进来的，
                    // 客户端侧（平板）自己会 attach，手机端以前没人记这一笔，
                    // 于是手机上明明被连进来了，首页还写着"未连接"。
                    if (!refHeld) {
                        refHeld = true
                        AppState.attachLink()
                    }
                    telephony?.pushAll()
                    // 通知栏那一条跟着真实接入状态走：不然平板明明进来了，手机上还写着「等待平板接入」
                    runCatching {
                        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                            .notify(NOTIF_ID, NotifHub.build(this@LinkServerService, NotifHub.text(true, true)))
                    }
                }

                override fun onClientDisconnected(reason: String) {
                    FileLog.i(TAG, "平板断开：$reason")
                    if (refHeld) {
                        refHeld = false
                        AppState.detachLink()
                    }
                    runCatching {
                        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                            .notify(NOTIF_ID, NotifHub.build(this@LinkServerService, NotifHub.text(AppState.connected, true)))
                    }
                }

                override fun onFrame(frame: CshrFrame.Frame) {
                    // DATA 与 RIL_IND 都是业务帧：前者是对端的请求，后者是对端主动上报的状态
                    when (frame.type) {
                        CshrFrame.DATA, CshrFrame.RIL_IND -> {
                            // 文件互传与通话共用一个 DATA 通道，靠载荷首字节分开：
                            // 手机会在文件帧里发 chunk，几十 KB 一块，绝不能塞给 CallBus
                            // 逐条解——那边每个 op 都会走到日志与监听器广播里。
                            if (FileMsg.isFileOp(frame.payload)) {
                                FileHost.onPayload(frame.payload)
                            } else {
                                CallBus.dispatch(frame.payload)
                            }
                        }

                        CshrFrame.AUDIO -> CallAudioPlayer.write(frame.payload)
                    }
                }
            },
        ).also {
            // bind 失败会抛，别让它把整个前台服务带走；留下来落盘才好查
            try {
                it.start()
                FileLog.i(TAG, "已监听 0.0.0.0:$port caps=0x%02X".format(caps))
            } catch (t: Throwable) {
                FileLog.e(TAG, "监听 $port 失败", t)
            }
        }

        telephony = PhoneTelephony.get(
            ctx = this,
            sink = { type, payload -> server?.send(type, payload) ?: false },
            log = { m -> Log.i(TAG, m) },
        ).also { it.start() }

        // 手机侧发出去的信令（结果回执、通话状态）都从这条连接走
        CallBus.sender = { type, payload -> server?.send(type, payload) ?: false }
        // 文件互传复用同一条通道：注入发送口 + 把 Context 交给宿主，
        // 它要拿 StorageManager 才能把 SD 卡也列出来。
        FileLink.sender = { type, payload -> server?.send(type, payload) ?: false }
        FileHost.attach(this)
        // 只有手机端才当"拨号执行端"；平板端不该有这条服务（onCreate 已自校验退场）
        if (Role.isPhone(this)) {
            RemoteDialer.enable(this)
            // 手机侧还要把通话下行音频采出来推给平板
            CallAudioTap.enable(this)
        }
    }

    private fun stopServer() {
        runCatching { server?.stop() }
        server = null
        CallBus.sender = null
        FileLink.sender = null
        runCatching { telephony?.stop() }
        telephony = null
        Log.i(TAG, "监听已停")
    }

    private fun foreground() {
        // 通知栏只有一条「安卓互联」，内容由 NotifHub 统一（不带设备名 / IP / 信号细节）
        startForeground(NOTIF_ID, NotifHub.build(this, NotifHub.text(false, true)))
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }
}
