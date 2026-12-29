package com.androidshare.home.dialer

import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.os.Build

/**
 * 默认电话 / 默认短信角色的申请。
 *
 * 这是「平板用自带界面」的关键一步：只有握住默认电话角色，系统才会把通话
 * 交给我们画（InCallService）；握住默认短信角色，系统才认我们是短信应用。
 * 角色由用户在系统弹窗里点头，应用自己不能硬设。
 */
object RoleSetup {

    const val REQ_DIALER = 3001
    const val REQ_SMS = 3002

    fun held(ctx: Context, role: String): Boolean = try {
        ctx.getSystemService(RoleManager::class.java)?.isRoleHeld(role) == true
    } catch (_: Throwable) {
        false
    }

    /**
     * 发起角色申请。返回 true 表示弹窗已拉起（结果走 onActivityResult），
     * false 表示不用弹（已经持有 / 系统不支持 / 这台机器上没有该角色）。
     */
    fun request(activity: Activity, role: String, code: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val rm = activity.getSystemService(RoleManager::class.java) ?: return false
        if (rm.isRoleHeld(role)) return false
        if (!rm.isRoleAvailable(role)) return false
        return runCatching {
            activity.startActivityForResult(rm.createRequestRoleIntent(role), code)
        }.isSuccess
    }
}
