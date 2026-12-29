package com.androidshare.home.telecom

import com.androidshare.home.FileLog

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.androidshare.home.dialer.InCallActivity
import com.androidshare.share.ShareMsg

/**
 * 接 LSPosed 注入模块从系统自带拨号器 / 短信应用转发过来的请求。
 *
 * 自带应用那边 `TelecomManager.placeCall` 被整段拦掉（ColorOS 的 Telecom 会把
 * 指定的电话账号改投回真实 SIM，只能在调用方拦），改发一条显式广播到这里。
 * 这里再走 AndroidShare 自己的通道，语义上等于"平板那张卡换成了手机的卡"。
 *
 * 用广播而不是 bindService：自带应用是被注入进程，bindService 会拉活整个
 * 服务栈、还要处理连接失败；广播是单向的，失败就失败，不会卡住拨号器界面。
 */
class NativeDialReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_DIAL -> {
                val number = intent.getStringExtra("number").orEmpty()
                if (number.isEmpty()) return
                // 号码脱敏：日志里只留后四位，仓库是公开的
                FileLog.i(TAG, "自带拨号器改投：***${number.takeLast(4)}")
                val req = CallBus.nextReqId()
                val ok = CallBus.sendBusiness(
                    ShareMsg.encodeDial(ShareMsg.Dial(req, 0, number)),
                )
                if (!ok) {
                    FileLog.w(TAG, "通道未就绪，拨号 ${req} 丢弃")
                    tip(context, "安卓互联未连接，这通电话没有拨出")
                    return
                }
                // 这一通不走 Telecom，系统里没有 Connection / Call。
                // 先把会话登记下来，通话界面才不会一进去就判"没有活动通话"自己关掉，
                // 手机侧回 OFFHOOK 时也才知道该把音频放起来（之前平板没声音就是缺这一步）。
                NativeCallSession.begin(req, number, context)
                InCallActivity.start(context, number)
            }

            ACTION_SMS -> {
                val number = intent.getStringExtra("number").orEmpty()
                val body = intent.getStringExtra("body").orEmpty()
                if (number.isEmpty()) return
                val req = CallBus.nextReqId()
                val ok = CallBus.sendBusiness(
                    ShareMsg.encodeSmsSend(ShareMsg.SmsSend(req, 0, number, body)),
                )
                FileLog.i(TAG, "自带短信改投：***${number.takeLast(4)} ${body.length} 字 → $ok")
                if (!ok) {
                    tip(context, "安卓互联未连接，短信没有发出")
                }
            }
        }
    }

    private fun tip(context: Context, text: String) {
        runCatching { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "AndroidShareNative"

        const val ACTION_DIAL = "com.androidshare.action.NATIVE_DIAL"
        const val ACTION_SMS = "com.androidshare.action.NATIVE_SMS"
    }
}
