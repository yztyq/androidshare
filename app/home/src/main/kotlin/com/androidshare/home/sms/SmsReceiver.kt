package com.androidshare.home.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * 平板侧的 SMS_DELIVER 接收器。
 *
 * 这个 receiver 存在的意义首先不是"收短信"（平板自己没有可用的卡），
 * 而是**资格**：系统判定一个应用能不能当默认短信应用，看的就是它有没有带
 * BROADCAST_SMS 保护的 SMS_DELIVER 接收器。没有它，`ROLE_SMS` 申请直接不合格。
 *
 * 真收到（比如以后插了卡）就落本地库，并在界面刷新用广播里通知一声。
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val msgs = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull().orEmpty()
        if (msgs.isEmpty()) return

        val body = buildString {
            msgs.forEach { append(it.displayMessageBody ?: "") }
        }
        val from = msgs.firstOrNull()?.displayOriginatingAddress.orEmpty()
        if (body.isBlank() || from.isBlank()) return

        Log.i(TAG, "收到短信 $from ${body.length} 字")
        SmsStore.append(context, from, body, false)
        context.sendBroadcast(Intent(ACTION_NEW_SMS).setPackage(context.packageName))
    }

    companion object {
        private const val TAG = "AndroidShareSms"

        /** 界面用它刷新：收到新短信、或会话内容有变。 */
        const val ACTION_NEW_SMS = "com.androidshare.action.NEW_SMS"
    }
}
