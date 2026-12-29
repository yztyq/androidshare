package com.androidshare.home

import android.content.Context
import android.content.pm.PackageManager

/**
 * 本机在互联里的角色：一次判定、全局只读。
 *
 * 为什么不再用 [DeviceInfo.isPad]：那只看最小屏幕宽度（smallestScreenWidthDp >= 600），
 * 分屏、小窗、折叠屏能把手机算成平板，也能把带卡的车机/平板算成手机。真正决定
 * "谁能把 SIM 借出去"的是这台机器有没有 telephony —— 只有它能读卡、能拨号。
 *
 * 判定依据必须走能力而不是型号名，否则换设备就判错；判定结果要缓存，因为
 * 每个服务 onCreate 都会问一次，而 PackageManager 查询本身要走 binder。
 *
 * 两侧各自该起什么、不该起什么，见 [Role] 的使用处：每个服务 onCreate 第一件事
 * 就是自校验，角色不符立刻 stopSelf 并落盘一行日志 —— 这样即使被别处误启动，
 * 也不会出现"同一台机器上同时跑着客户端和服务端"那种互相踩状态的情况。
 */
object Role {

    const val PHONE = "phone"
    const val PAD = "pad"

    /** 进程内只算一次。Context 用的是 applicationContext，不存在泄漏也不会失效。 */
    @Volatile
    private var cached: String? = null

    fun of(ctx: Context): String {
        cached?.let { return it }
        val pm = ctx.applicationContext.packageManager
        val r = if (pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) PHONE else PAD
        cached = r
        return r
    }

    /** 提供方：开热点、监听 7303、拿着真 SIM 拨号与发短信。 */
    fun isPhone(ctx: Context): Boolean = of(ctx) == PHONE

    /** 使用方：接热点、连 7303、借对方的 SIM。 */
    fun isPad(ctx: Context): Boolean = of(ctx) == PAD
}
