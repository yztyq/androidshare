package com.androidshare.home.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * MMS 的 WAP push 接收器 —— 只为资格存在。
 *
 * 系统判定「能不能当默认短信应用」的第二条硬条件，是 manifest 里必须有一个
 * 带 BROADCAST_WAP_PUSH 保护、监听 WAP_PUSH_DELIVER、
 * data type 为 application/vnd.wap.mms-message 的 receiver。
 * 没有它，ROLE_SMS 申请会被判 not qualified。
 *
 * 彩信本身这一期不做：收到只记一行日志，不解析、不落库。
 */
class MmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "收到 WAP push（彩信未实现，忽略）：${intent.action}")
    }

    companion object {
        private const val TAG = "AndroidShareSms"
    }
}
