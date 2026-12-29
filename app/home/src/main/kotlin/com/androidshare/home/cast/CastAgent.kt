package com.androidshare.home.cast

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.androidshare.home.AppSettings
import com.androidshare.home.FileLog
import com.androidshare.home.HomeActivity
import com.androidshare.home.Role
import com.androidshare.home.net.SoftApClient
import com.androidshare.home.telecom.CallBus
import com.androidshare.recv.MirrorService
import com.androidshare.share.AppState

/**
 * 投屏控制帧的**常驻**响应者。
 *
 * 为什么不能继续写在 `HomeActivity` 里：`OP_CAST_REQ / OP_CAST_OFFER / OP_CAST_STOP`
 * 这三帧的处理原来挂在首页 Activity 注册的那个 Listener 上，而首页不在栈里时
 * 这个 Listener 根本不存在。链路是服务撑着的，帧照样能收到、日志照样打
 * 「对端请求投屏」，但**没有人处理**——手机端不弹录屏授权，平板端不立 7301 监听。
 * 用户看到的就是"平板点投屏，手机完全没动静"以及"平板一直显示正在等待手机接入"。
 *
 * 现在由 Application 直接注册一次，与界面活不活着无关：
 * - 手机侧：拉首页（带 [HomeActivity.EXTRA_CAST_REQ]）+ 发一条高优先级通知，
 *   界面被系统拦住时用户点通知也能走到同一个入口；
 * - 平板侧：直接把接收端（软 AP 客户端 + [MirrorService]）立起来，不等界面。
 */
object CastAgent : CallBus.Listener {

    private const val TAG = "AndroidShareCast"
    private const val CH_ID = "androidshare_cast"
    private const val NOTIF_ID = 0x0CA5

    @Volatile
    private var app: Context? = null

    /** 在 `Application.onCreate` 里调一次。重复调用无害（addListener 自带去重）。 */
    fun init(ctx: Context) {
        app = ctx.applicationContext
        CallBus.addListener(this)
        FileLog.i(TAG, "投屏常驻代理已注册")
    }

    // ------------------------------------------------------------ 手机侧

    /**
     * 平板点了投屏。录屏授权只能由机上的人给，所以这里做两件事：
     * 试着把首页拉到前台（正常路径直接弹授权框），同时发通知兜底。
     */
    override fun onCastRequest() {
        val ctx = app ?: return
        if (!Role.isPhone(ctx)) return
        FileLog.i(TAG, "平板请求投屏 → 尝试拉起首页并通知")
        runCatching { notifyCastRequest(ctx) }
            .onFailure { FileLog.w(TAG, "投屏通知失败：${it.message}") }
        runCatching {
            ctx.startActivity(
                Intent(ctx, HomeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(HomeActivity.EXTRA_CAST_REQ, true),
            )
            FileLog.i(TAG, "已请求拉起首页（等它弹录屏授权）")
        }.onFailure { FileLog.w(TAG, "后台拉不起界面：${it.message}，改为等用户点通知") }
    }

    private fun notifyCastRequest(ctx: Context) {
        val nm = NotificationManagerCompat.from(ctx)
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannelCompat.Builder(CH_ID, NotificationManager.IMPORTANCE_HIGH)
                .setName("投屏请求")
                .setDescription("平板请求投屏时提醒你确认录屏")
                .build()
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            ctx,
            0x0CA5,
            Intent(ctx, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(HomeActivity.EXTRA_CAST_REQ, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(ctx, CH_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("平板请求投屏")
            .setContentText("点这里同意录屏，画面才会发到平板")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        nm.notify(NOTIF_ID, n)
    }

    // ------------------------------------------------------------ 平板侧

    /**
     * 手机要发画面了。这里必须先把接收端立起来，否则手机连 7301 时没人监听，
     * 它会一直重连，界面就停在「正在等待手机接入」。
     */
    override fun onCastOffer() {
        val ctx = app ?: return
        if (!Role.isPad(ctx)) return
        if (AppState.receiving) {
            FileLog.i(TAG, "接收端已在，忽略重复的投屏预告")
            return
        }
        val s = AppSettings(ctx)
        FileLog.i(TAG, "手机开始投屏 → 立接收端 port=${s.port}")
        runCatching { ctx.startForegroundService(Intent(ctx, SoftApClient::class.java)) }
            .onFailure { FileLog.w(TAG, "软 AP 客户端起不来：${it.message}") }
        runCatching { ctx.startForegroundService(MirrorService.startIntent(ctx, s.port, true)) }
            .onFailure { FileLog.w(TAG, "接收端起不来：${it.message}") }
        AppState.receiving = true
    }

    /** 对方停了投屏：把本端对应的服务收掉，别一直挂着"正在接收/正在发送"。 */
    override fun onCastStop() {
        val ctx = app ?: return
        if (AppState.casting) {
            runCatching { ctx.startService(Intent(ctx, com.androidshare.capture.ScreenCaptureService::class.java).setAction("com.androidshare.capture.STOP")) }
            AppState.casting = false
        }
        if (AppState.receiving) {
            runCatching { ctx.stopService(MirrorService.stopIntent(ctx)) }
            AppState.receiving = false
            AppState.mirroring = false
        }
        FileLog.i(TAG, "对方停止投屏，本端已收")
    }
}
