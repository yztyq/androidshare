package com.androidshare.home.telecom

import com.androidshare.home.FileLog

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.util.Log
import com.androidshare.home.net.RootShell
import com.androidshare.share.ShareMsg

/**
 * 手机侧的拨号执行器。
 *
 * 平板的拨号请求进来后，这里在手机本地真实拨出（走手机自己的 SIM），
 * 再把成败回给平板。不伪装 IMEI、不碰 SIM 数据，只是一次本机拨号。
 *
 * 两条路径：
 *  1) 有 CALL_PHONE 权限 → TelecomManager.placeCall（install -g 即可，红魔/一加都行）
 *  2) 没权限 → root 跑 `am start -a CALL`（红魔 Magisk 有 root）
 */
object RemoteDialer : CallBus.Listener {

    private const val TAG = "AndroidShareCall"

    @Volatile
    private var enabled = false

    private var appCtx: Context? = null

    fun enable(ctx: Context) {
        appCtx = ctx.applicationContext
        if (enabled) return
        enabled = true
        CallBus.addListener(this)
        FileLog.i(TAG, "手机侧拨号执行器已启用")
    }

    override fun onDialRequest(reqId: Int, slot: Int, number: String) {
        FileLog.i(TAG, "收到拨号请求 $number")
        val (ok, err) = tryLocalDial(number)
        FileLog.i(TAG, "本地拨号结果 ok=$ok err=$err")
        reply(reqId, ShareMsg.OP_DIAL, ok, err)
    }

    /**
     * 平板要发短信：这里用手机自己的 SIM 真实发出去。
     *
     * 走系统 [SmsManager]，超长内容自动拆多条。发送是异步的，系统只回"已交出去"，
     * 真正的送达回执要等运营商，所以这里 ok 只代表已提交给短信栈。
     */
    override fun onSmsSendRequest(reqId: Int, slot: Int, number: String, body: String) {
        FileLog.i(TAG, "收到短信请求 $number ${body.length} 字")
        val (ok, err) = trySendSms(number, body)
        FileLog.i(TAG, "短信提交结果 ok=$ok err=$err")
        reply(reqId, ShareMsg.OP_SMS_SEND, ok, err)
    }

    private fun trySendSms(number: String, body: String): Pair<Boolean, String> {
        val ctx = appCtx ?: return false to "上下文为空"
        return try {
            val sms = ctx.getSystemService(android.telephony.SmsManager::class.java)
                ?: return false to "系统没有 SmsManager"
            val parts = sms.divideMessage(body)
            if (parts.size <= 1) {
                sms.sendTextMessage(number, null, body, null, null)
            } else {
                // 一条短信 70 字（中文）上限，超了必须分批，否则系统直接抛异常
                sms.sendMultipartTextMessage(number, null, parts, null, null)
            }
            true to ""
        } catch (t: Throwable) {
            FileLog.e(TAG, "短信发送失败", t)
            false to (t.message ?: t.javaClass.simpleName).take(120)
        }
    }

    override fun onHangupRequest(reqId: Int) {
        FileLog.i(TAG, "收到挂断请求")
        var ok = false
        // 先走 TelecomService，失败再 root
        appCtx?.let { ctx ->
            ok = runCatching {
                @Suppress("DEPRECATION")
                ctx.getSystemService(TelecomManager::class.java).endCall()
                true
            }.getOrDefault(false)
        }
        if (!ok) {
            val out = runCatching { RootShell.exec("input keyevent 6", 10) }.getOrDefault("")
            ok = out.isNotEmpty() && !out.contains("Error")
        }
        reply(reqId, ShareMsg.OP_HANGUP, ok, if (ok) "" else "挂断失败")
    }

    private fun tryLocalDial(number: String): Pair<Boolean, String> {
        val uri = Uri.parse("tel:${Uri.encode(number)}")

        // 路径一：TelecomManager，需要 CALL_PHONE
        appCtx?.let { ctx ->
            val r = runCatching {
                val tm = ctx.getSystemService(TelecomManager::class.java)
                tm.placeCall(uri, Bundle().apply {
                    putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
                })
            }
            if (r.isSuccess) return true to ""
            FileLog.w(TAG, "placeCall 失败，准备 root 兜底：${r.exceptionOrNull()?.message}")
        }

        // 路径二：root + am start
        val out = runCatching {
            RootShell.exec("am start -a android.intent.action.CALL -d '$uri'", 15)
        }.getOrDefault("")
        val ok = out.contains("Starting:") && !out.contains("Error")
        return ok to if (ok) "" else out.trim().take(120)
    }

    private fun reply(reqId: Int, reqOp: Int, ok: Boolean, err: String) {
        val sent = CallBus.sendBusiness(ShareMsg.encodeResult(ShareMsg.Result(reqId, reqOp, ok, err)))
        if (!sent) FileLog.w(TAG, "结果回不去：链路已断")
    }
}
