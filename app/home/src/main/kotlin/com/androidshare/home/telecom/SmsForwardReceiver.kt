package com.androidshare.home.telecom

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import com.androidshare.home.Role
import com.androidshare.share.ShareMsg

/**
 * 手机侧：把本机收到的短信转发给平板。
 *
 * 平板要"用短信界面收发"，但平板自己没有可用的卡；真正收到短信的是手机。
 * 这里监听 SMS_RECEIVED（每个持 RECEIVE_SMS 的应用都会收到），编码成
 * [ShareMsg.SmsItem] 走 DATA 帧送过去，平板落自己的库并刷新会话。
 *
 * 平板上不转发（它收到的是它自己那条路），否则两端会互相转。
 */
class SmsForwardReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!Role.isPhone(context)) return

        val msgs = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull().orEmpty()
        if (msgs.isEmpty()) return

        val body = buildString {
            msgs.forEach { append(it.displayMessageBody ?: "") }
        }
        val from = msgs.firstOrNull()?.displayOriginatingAddress.orEmpty()
        if (body.isBlank() || from.isBlank()) return

        val ts = System.currentTimeMillis()
        val sent = CallBus.sendBusiness(
            ShareMsg.encodeSms(ShareMsg.SmsItem(ts, ts, 0, from, body)),
        )
        Log.i(TAG, "转发短信 $from ${body.length} 字 → $sent")
    }

    companion object {
        private const val TAG = "AndroidShareSms"
    }
}
