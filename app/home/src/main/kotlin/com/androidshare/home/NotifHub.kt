package com.androidshare.home

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * 「安卓互联」在通知栏只留一条。
 *
 * 以前通信共享、网络共享、文件互传、投屏各发各的，通知栏里"安卓互联"下面能挂
 * 三四条（用户 03:05 截图报的就是这个），而且正文里塞了 ALsim 信号格、热点 IP、
 * SSID 这种只有调试才看的东西。这里统一成：
 *   - 一个渠道 `androidshare_status`（低重要度、无声、无振动，不响不弹）
 *   - 一个 id [ID]
 *   - 标题固定「安卓互联」，正文只留一句状态（已连接 / 正在连接 / 未连接）
 *
 * 各前台服务仍然各自 `startForeground(ID, ...)`，但用的都是这一条：
 * 后写的覆盖前写的，通知栏里就永远只有一条。信号格已经挪到状态栏那枚胶囊上了，
 * 通知里不再重复。
 */
object NotifHub {
    const val ID = 7300

    private const val CHANNEL = "androidshare_status"

    /** 手机端（提供方）与平板端（使用方）的说法不一样，各说各的那一句。 */
    fun text(connected: Boolean, isPhone: Boolean): String = when {
        connected && isPhone -> "已连接 · 平板已接入"
        connected -> "已连接 · 手机在线"
        isPhone -> "等待平板接入"
        else -> "正在连接手机"
    }

    /** 建好渠道并造一条通知；正文只给一句状态。 */
    fun build(ctx: Context, text: String): Notification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            val ch = NotificationChannel(CHANNEL, "安卓互联", NotificationManager.IMPORTANCE_LOW)
            ch.setSound(null, null)
            ch.enableVibration(false)
            ch.setShowBadge(false)
            ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
            nm.createNotificationChannel(ch)
        }
        val icon = ctx.applicationInfo?.icon ?: android.R.drawable.stat_sys_data_bluetooth
        return Notification.Builder(ctx, CHANNEL)
            .setContentTitle("安卓互联")
            .setContentText(text)
            .setSmallIcon(icon)
            .setOngoing(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** 没连上就撤掉：别让"安卓互联"在通知栏留一条过期状态。 */
    fun cancel(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }
}
