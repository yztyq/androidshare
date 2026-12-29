package com.androidshare.home.dialer

import android.content.Intent
import android.telecom.Call
import android.telecom.InCallService
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 本机作为「默认电话应用」时要提供给系统的通话 UI 宿主。
 *
 * Telecom 只把 [Call] 交到这里，界面画在哪由我们决定。这里做两件事：
 *  1) 把通话攒成一张清单，[InCallActivity] 直接读；
 *  2) 通话进来时把界面拉起来。
 *
 * 不管这通电话是「安卓互联」通道打出去的，还是平板自己那张卡打出去的，
 * 都走同一个界面——系统只认默认电话应用这一个 InCallService。
 */
class ShareInCallService : InCallService() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "通话界面宿主已绑定")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        Log.i(TAG, "onCallAdded state=${call.details.state} num=${numberOf(call)}")
        if (!calls.contains(call)) calls.add(call)
        openUi()
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        calls.remove(call)
        Log.i(TAG, "onCallRemoved 剩 ${calls.size} 通")
    }

    private fun openUi() {
        runCatching {
            startActivity(
                Intent(this, InCallActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }.onFailure { Log.w(TAG, "拉起通话界面失败：${it.message}") }
    }

    companion object {
        private const val TAG = "AndroidShareCall"

        @Volatile
        var instance: ShareInCallService? = null
            private set

        /** 当前挂着的通话（按加入顺序，最后一通是最新的）。 */
        val calls = CopyOnWriteArrayList<Call>()

        /** 界面要展示的那一通：优先没断开的最后一通。 */
        fun primary(): Call? = calls.lastOrNull {
            it.details.state != Call.STATE_DISCONNECTED
        }

        fun numberOf(c: Call): String =
            c.details.handle?.schemeSpecificPart.orEmpty().ifBlank {
                c.details.callerDisplayName?.toString().orEmpty()
            }
    }
}
