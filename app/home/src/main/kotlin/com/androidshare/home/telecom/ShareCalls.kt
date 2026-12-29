package com.androidshare.home.telecom

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.util.Log

/**
 * 用本应用注册的电话账号发起一次呼叫。
 *
 * 系统拨号器的默认路径永远指向 SIM 账号；要走我们这条通道，必须显式带上
 * EXTRA_PHONE_ACCOUNT_HANDLE。界面上的通话按钮与联调入口都走这里。
 */
object ShareCalls {
    private const val TAG = "AndroidShareCall"

    fun place(ctx: Context, number: String): Boolean {
        if (number.isBlank()) {
            Log.w(TAG, "号码为空，拒绝拨号")
            return false
        }
        val tm = ctx.getSystemService(TelecomManager::class.java) ?: return false
        val uri = Uri.fromParts("tel", number, null)
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccounts.handle(ctx))
            // 平板通话默认免提更实用；后续音频通道接上后由我们自己控路由。
            putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
        }
        return try {
            tm.placeCall(uri, extras)
            Log.i(TAG, "placeCall → $number")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "placeCall 失败", t)
            false
        }
    }
}
