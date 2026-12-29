package com.androidshare.home.sms

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 短信本地库。
 *
 * 不去碰系统短信数据库：平板自己没有可用的卡，系统短信栈里的东西跟这条通道
 * 没有任何关系；我们收发都记自己的，界面也只读自己的。
 *
 * 体积小、并发低（一个人手点），所以就用 SharedPreferences 存一段 JSON：
 * 每个号码一条线程，线程里是 [ts, body, out] 三元组。
 */
object SmsStore {

    private const val PREF = "as_sms_v1"
    private const val PREFIX = "t:"

    /** 一条消息。out=true 是本机发出，false 是收到。 */
    data class Msg(val ts: Long, val body: String, val out: Boolean)

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun append(ctx: Context, address: String, body: String, out: Boolean) {
        if (address.isBlank() || body.isBlank()) return
        val p = prefs(ctx)
        val key = PREFIX + address
        val arr = try {
            JSONArray(p.getString(key, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        // 只留最近 200 条，平板不是用来当归档的
        val item = JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("body", body)
            .put("out", out)
        val next = JSONArray()
        next.put(item)
        for (i in 0 until minOf(arr.length(), 199)) next.put(arr.getJSONObject(i))
        p.edit().putString(key, next.toString()).apply()
    }

    fun thread(ctx: Context, address: String): List<Msg> {
        val raw = prefs(ctx).getString(PREFIX + address, "[]") ?: "[]"
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            return emptyList()
        }
        val out = ArrayList<Msg>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Msg(o.optLong("ts"), o.optString("body"), o.optBoolean("out")))
        }
        return out
    }

    /** 会话列表：每个号码取最新一条，按时间倒序。 */
    fun threads(ctx: Context): List<Pair<String, Msg>> {
        val all = prefs(ctx).all
        val list = ArrayList<Pair<String, Msg>>()
        all.forEach { (k, v) ->
            if (!k.startsWith(PREFIX)) return@forEach
            val addr = k.removePrefix(PREFIX)
            val arr = try {
                JSONArray(v as? String ?: return@forEach)
            } catch (_: Exception) {
                return@forEach
            }
            val o = arr.optJSONObject(0) ?: return@forEach
            list.add(addr to Msg(o.optLong("ts"), o.optString("body"), o.optBoolean("out")))
        }
        return list.sortedByDescending { it.second.ts }
    }

    fun clear(ctx: Context, address: String) {
        prefs(ctx).edit().remove(PREFIX + address).apply()
    }
}
