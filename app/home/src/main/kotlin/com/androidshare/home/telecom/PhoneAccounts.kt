package com.androidshare.home.telecom

import android.content.ComponentName
import android.content.Context
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log

/**
 * 把「安卓互联」注册成一个系统认识的电话账号。
 *
 * 两种身份，按权限一路降级：
 *
 *  1) **SIM 账号**（`CAPABILITY_SIM_SUBSCRIPTION`）—— 平板自带拨号器会把我们
 *     列进「选择 SIM / 通话账号」，用户拨号时现选「安卓互联」，走的就是这条。
 *     这是"不换掉自带电话、只加一张虚拟卡"的关键。注册这种账号需要
 *     `MODIFY_PHONE_STATE`（signature|privileged），普通安装拿不到，
 *     必须把 APK 装成 priv-app 并进 privapp-permissions 白名单。
 *
 *  2) **self-managed 账号** —— 拿不到特权时的回落，只能由应用自己 placeCall，
 *     系统拨号器里看不到它。
 *
 * 两者共用同一个账号 handle：换身份只是重注册，不会在系统里多出一张卡。
 */
object PhoneAccounts {

    private const val TAG = "AndroidShareCall"

    /** 账号 ID 必须稳定，否则每次改都会在系统里多出一个重复账号。 */
    private const val ID = "androidshare"

    /** 拨号器「选择 SIM」列表里显示的名字，短一点才不被截断。 */
    private const val LABEL = "安卓互联"

    fun handle(ctx: Context): PhoneAccountHandle =
        PhoneAccountHandle(ComponentName(ctx, ShareConnectionService::class.java), ID)

    fun ensure(ctx: Context): Boolean {
        // Telecom 不允许把一个已注册的 self-managed 账号就地改成 SIM 账号，
        // 报 "cannot change a self-managed phone account ... to other kinds"。
        // 所以换身份之前先把旧账号注销掉；已是 SIM 的则不动（重注册本就是幂等更新）。
        val tm = ctx.getSystemService(TelecomManager::class.java)
        if (tm != null && !isSim(ctx)) {
            runCatching { tm.unregisterPhoneAccount(handle(ctx)) }
                .onFailure { Log.w(TAG, "注销旧账号失败：${it.message}") }
        }

        // 先试 SIM 账号
        val sim = runCatching { register(ctx, sim = true) }
        if (sim.isSuccess) {
            // 拨号器只列 enabled 的账号。enabled 在新注册的 SIM 账号上默认是 true，
            // 但系统设置里被用户关过一次就会留在关的状态，这里主动开一下。
            // 走反射是因为 enablePhoneAccount 在部分厂商 SDK 上被标成 SystemApi，
            // 直接写符号会编译不过。
            runCatching {
                val tm = ctx.getSystemService(TelecomManager::class.java)
                val m = TelecomManager::class.java.getMethod(
                    "enablePhoneAccount",
                    PhoneAccountHandle::class.java,
                    Boolean::class.javaPrimitiveType,
                )
                m.invoke(tm, handle(ctx), true)
            }
            Log.i(TAG, "电话账号已注册（可作为 SIM 选择）：${statusText(ctx)}")
            return true
        }
        Log.w(TAG, "SIM 账号注册不通过（缺 MODIFY_PHONE_STATE），回落 self-managed：${sim.exceptionOrNull()?.message}")

        return runCatching { register(ctx, sim = false) }
            .onSuccess { Log.i(TAG, "电话账号已注册（self-managed）：${statusText(ctx)}") }
            .onFailure { Log.w(TAG, "注册电话账号失败", it) }
            .isSuccess
    }

    private fun register(ctx: Context, sim: Boolean) {
        val tm = ctx.getSystemService(TelecomManager::class.java)
            ?: throw IllegalStateException("没有 TelecomManager")

        val caps = if (sim) {
            PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION
        } else {
            PhoneAccount.CAPABILITY_SELF_MANAGED
        }

        val account = PhoneAccount.builder(handle(ctx), LABEL)
            .setCapabilities(caps)
            .setShortDescription(
                if (sim) "经已连接手机的 SIM 拨打和接听" else "经安卓互联通道呼叫已连接的手机",
            )
            .setSupportedUriSchemes(listOf("tel"))
            .build()

        // 无权限时这里抛 SecurityException，由 ensure 捕获后降级
        tm.registerPhoneAccount(account)
    }

    /** 当前账号是不是"可选 SIM"那一版（决定 Connection 要不要打 self-managed 标记）。 */
    fun isSim(ctx: Context): Boolean = try {
        val caps = ctx.getSystemService(TelecomManager::class.java)
            ?.getPhoneAccount(handle(ctx))?.capabilities ?: 0
        (caps and PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) != 0
    } catch (_: Throwable) {
        false
    }

    /** 账号是否已在系统里启用（用户可在 设置→通话 里关掉，这里只读不改）。 */
    fun isEnabled(ctx: Context): Boolean = try {
        val tm = ctx.getSystemService(TelecomManager::class.java)
        tm?.getPhoneAccount(handle(ctx))?.isEnabled == true
    } catch (_: Throwable) {
        false
    }

    fun statusText(ctx: Context): String {
        val tm = ctx.getSystemService(TelecomManager::class.java)
        val acc = try {
            tm?.getPhoneAccount(handle(ctx))
        } catch (_: Throwable) {
            null
        } ?: return "未注册"
        val kind = if (isSim(ctx)) "SIM 可选" else "self-managed"
        return (if (acc.isEnabled) "已启用" else "已注册但未启用") + " · $kind"
    }
}
