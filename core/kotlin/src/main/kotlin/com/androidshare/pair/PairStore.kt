package com.androidshare.pair

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 配对结果的本地存储。
 *
 * 保留**最近四台**配对过的设备：配对是蓝牙一次性的事，配好之后人只想在首页
 * 直接点"建立连接"，不该每换一台就重配一遍。列表按"最近配对在前"排序，
 * 第一台即当前活动设备——通道同一时刻只有一条，认证密钥、热点口令都取它的。
 *
 * 旧版本只存一对（键 `peerId`/`peerName`/`pairKey`…），首次读取时自动迁移成
 * 列表里的一条，老用户升级后不会掉配对。
 *
 * 本机 id 是首次启动随机生成的 UUID，用来在 SAS 里区分两端，
 * 不取自序列号或 IMEI：那类标识不该进这一层，也不该出现在日志里。
 */
class PairStore(context: Context) {

    /** 一条配对记录。`pairKey` 是原始字节，落盘时才编码。 */
    data class Device(
        val peerId: String,
        val peerName: String,
        val peerVersion: String,
        val peerPlatform: String,
        val peerKernel: String,
        val pairKey: ByteArray,
        val pairedAt: Long,
    )

    private val sp = context.applicationContext
        .getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** 本机配对身份。首次访问时生成并落盘。 */
    val deviceId: String
        get() {
            val old = sp.getString(KEY_DEVICE_ID, null)
            if (old != null) return old
            val fresh = UUID.randomUUID().toString()
            sp.edit().putString(KEY_DEVICE_ID, fresh).apply()
            return fresh
        }

    /** 是否至少配对过一台。 */
    val isPaired: Boolean get() = devices().isNotEmpty()

    /** 当前活动设备（通道连的那台）；没配对返回 null。 */
    fun active(): Device? {
        val all = devices()
        if (all.isEmpty()) return null
        val id = sp.getString(KEY_ACTIVE_ID, "") ?: ""
        return all.firstOrNull { it.peerId == id } ?: all.first()
    }

    /** 历史配对设备，最近配对在前，最多 [MAX_DEVICES] 台。 */
    fun devices(): List<Device> {
        val raw = sp.getString(KEY_DEVICES, null)
        if (raw == null) {
            val migrated = migrateLegacy()
            if (migrated != null) return listOf(migrated)
            return emptyList()
        }
        return runCatching { decode(raw) }.getOrElse { emptyList() }
    }

    /** 对端名字，取活动设备。未配对为空串。 */
    val peerName: String get() = active()?.peerName ?: ""

    val peerId: String get() = active()?.peerId ?: ""

    /** 对端设备画像，配对握手时由对方自报。 */
    val peerVersion: String get() = active()?.peerVersion ?: "—"
    val peerPlatform: String get() = active()?.peerPlatform ?: "—"
    val peerKernel: String get() = active()?.peerKernel ?: "—"

    /** 活动设备的配对密钥；未配对返回 null。 */
    fun pairKey(): ByteArray? = active()?.pairKey

    fun pairedAt(): Long = active()?.pairedAt ?: 0L

    /**
     * 记一条配对结果。已存在同一 peerId 就更新并提到最前（重新配对=刷新密钥），
     * 超过四台时挤掉最久没配的那条。新配的自动成为活动设备。
     */
    fun save(
        peerId: String,
        peerName: String,
        key: ByteArray,
        peerVersion: String = "—",
        peerPlatform: String = "—",
        peerKernel: String = "—",
    ) {
        val fresh = Device(
            peerId = peerId,
            peerName = peerName,
            peerVersion = peerVersion,
            peerPlatform = peerPlatform,
            peerKernel = peerKernel,
            pairKey = key,
            pairedAt = System.currentTimeMillis(),
        )
        // 同一台设备重装 App 之后 deviceId 会重新生成，旧记录就留在列表里变成
        // "两条同名设备"；而旧那条的 pairKey 早已作废，用户点到它必然"点了没反应"
        // （对端会判签名不符）。所以除了按 peerId 覆盖，还要把"名字+版本+平台+内核
        // 四项全同"的旧记录一并清掉——这四项同时相同，基本只能是同一台机器同一套系统。
        val old = devices().filterNot { it.peerId == peerId }
        val stale = old.filter {
            peerName.isNotBlank() && peerName != "—" &&
                it.peerName == peerName &&
                it.peerVersion == peerVersion &&
                it.peerPlatform == peerPlatform &&
                it.peerKernel == peerKernel
        }
        val rest = old.filterNot { s -> stale.any { it.peerId == s.peerId } }
        val next = (listOf(fresh) + rest).take(MAX_DEVICES)
        write(next, activeId = peerId)
    }

    /**
     * 把活动设备切到某台。
     *
     * 调用方拿到返回的记录后要接着 `Pairing.usePairKey(d.pairKey)`，并把热点口令
     * 换成 `Pairing.apPassphrase(d.pairKey)`：每台设备的口令不同，切了设备不换口令
     * 就连不上对方的热点。
     */
    fun setActive(peerId: String): Device? {
        val d = devices().firstOrNull { it.peerId == peerId } ?: return null
        sp.edit().putString(KEY_ACTIVE_ID, peerId).apply()
        return d
    }

    /** 解绑某一台（只删它，其余保留）。 */
    fun remove(peerId: String) {
        val left = devices().filterNot { it.peerId == peerId }
        val activeId = if (sp.getString(KEY_ACTIVE_ID, "") == peerId) {
            left.firstOrNull()?.peerId ?: ""
        } else {
            sp.getString(KEY_ACTIVE_ID, "") ?: ""
        }
        write(left, activeId)
    }

    /** 全部解绑，本机 id 留着（换一对时 SAS 里仍是同一台设备）。 */
    fun clear() {
        write(emptyList(), activeId = "")
        sp.edit()
            .remove(KEY_PEER_ID)
            .remove(KEY_PEER_NAME)
            .remove(KEY_PAIR_KEY)
            .remove(KEY_PAIRED_AT)
            .remove(KEY_PEER_VERSION)
            .remove(KEY_PEER_PLATFORM)
            .remove(KEY_PEER_KERNEL)
            .apply()
    }

    // ── 内部 ──────────────────────────────────────────────────────────────

    private fun write(list: List<Device>, activeId: String) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(
                JSONObject().apply {
                    put("peerId", d.peerId)
                    put("peerName", d.peerName)
                    put("peerVersion", d.peerVersion)
                    put("peerPlatform", d.peerPlatform)
                    put("peerKernel", d.peerKernel)
                    put("pairKey", Base64.encodeToString(d.pairKey, Base64.NO_WRAP))
                    put("pairedAt", d.pairedAt)
                }
            )
        }
        sp.edit()
            .putString(KEY_DEVICES, arr.toString())
            .putString(KEY_ACTIVE_ID, activeId)
            .apply()
    }

    private fun decode(raw: String): List<Device> {
        val arr = JSONArray(raw)
        val out = ArrayList<Device>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optString("pairKey", "")
            val bytes = runCatching { Base64.decode(key, Base64.NO_WRAP) }.getOrNull() ?: continue
            out.add(
                Device(
                    peerId = o.optString("peerId", ""),
                    peerName = o.optString("peerName", ""),
                    peerVersion = o.optString("peerVersion", "—"),
                    peerPlatform = o.optString("peerPlatform", "—"),
                    peerKernel = o.optString("peerKernel", "—"),
                    pairKey = bytes,
                    pairedAt = o.optLong("pairedAt", 0L),
                )
            )
        }
        return out
    }

    /** 老版本单条结构 → 列表一条，并顺手写成新格式。 */
    private fun migrateLegacy(): Device? {
        val keyB64 = sp.getString(KEY_PAIR_KEY, null) ?: return null
        val key = runCatching { Base64.decode(keyB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        val d = Device(
            peerId = sp.getString(KEY_PEER_ID, "") ?: "",
            peerName = sp.getString(KEY_PEER_NAME, "") ?: "",
            peerVersion = sp.getString(KEY_PEER_VERSION, "—") ?: "—",
            peerPlatform = sp.getString(KEY_PEER_PLATFORM, "—") ?: "—",
            peerKernel = sp.getString(KEY_PEER_KERNEL, "—") ?: "—",
            pairKey = key,
            pairedAt = sp.getLong(KEY_PAIRED_AT, 0L),
        )
        write(listOf(d), activeId = d.peerId)
        return d
    }

    companion object {
        /** 首页一列最多放得下四台，再多就该做二级页了。 */
        const val MAX_DEVICES = 4

        private const val NAME = "androidshare_pair"
        private const val KEY_DEVICE_ID = "deviceId"
        private const val KEY_DEVICES = "devices"
        private const val KEY_ACTIVE_ID = "activeId"

        // 老字段：只用于迁移，迁移后不再写
        private const val KEY_PEER_ID = "peerId"
        private const val KEY_PEER_NAME = "peerName"
        private const val KEY_PAIR_KEY = "pairKey"
        private const val KEY_PAIRED_AT = "pairedAt"
        private const val KEY_PEER_VERSION = "peerVersion"
        private const val KEY_PEER_PLATFORM = "peerPlatform"
        private const val KEY_PEER_KERNEL = "peerKernel"
    }
}
