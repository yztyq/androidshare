package com.androidshare.pair

import android.content.Context
import android.util.Base64
import java.util.UUID

/**
 * 配对结果的本地存储。
 *
 * 一台设备只记**一对**：这是两台之间的点对点工具，不是多设备网络。
 * 再配对一次就覆盖上一对——解对比记错人更不容易出事。
 *
 * 本机 id 是首次启动随机生成的 UUID，用来在 SAS 里区分两端，
 * 不取自序列号或 IMEI：那类标识不该进这一层，也不该出现在日志里。
 */
class PairStore(context: Context) {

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

    val isPaired: Boolean get() = sp.contains(KEY_PAIR_KEY)

    /** 对端名字，配对时记下。未配对为空串。 */
    val peerName: String get() = sp.getString(KEY_PEER_NAME, "") ?: ""

    val peerId: String get() = sp.getString(KEY_PEER_ID, "") ?: ""

    /** 对端设备画像，配对握手时由对方自报，桌面右列直接显示这三个值。 */
    val peerVersion: String get() = sp.getString(KEY_PEER_VERSION, "—") ?: "—"
    val peerPlatform: String get() = sp.getString(KEY_PEER_PLATFORM, "—") ?: "—"
    val peerKernel: String get() = sp.getString(KEY_PEER_KERNEL, "—") ?: "—"

    /** 配对密钥；未配对返回 null。 */
    fun pairKey(): ByteArray? {
        val s = sp.getString(KEY_PAIR_KEY, null) ?: return null
        return try {
            Base64.decode(s, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun pairedAt(): Long = sp.getLong(KEY_PAIRED_AT, 0L)

    fun save(
        peerId: String,
        peerName: String,
        key: ByteArray,
        peerVersion: String = "—",
        peerPlatform: String = "—",
        peerKernel: String = "—",
    ) {
        sp.edit()
            .putString(KEY_PEER_ID, peerId)
            .putString(KEY_PEER_NAME, peerName)
            .putString(KEY_PAIR_KEY, Base64.encodeToString(key, Base64.NO_WRAP))
            .putLong(KEY_PAIRED_AT, System.currentTimeMillis())
            .putString(KEY_PEER_VERSION, peerVersion)
            .putString(KEY_PEER_PLATFORM, peerPlatform)
            .putString(KEY_PEER_KERNEL, peerKernel)
            .apply()
    }

    /** 解除配对：只删配对记录，本机 id 留着（换一对时 SAS 里仍是同一台设备）。 */
    fun clear() {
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

    companion object {
        private const val NAME = "androidshare_pair"
        private const val KEY_DEVICE_ID = "deviceId"
        private const val KEY_PEER_ID = "peerId"
        private const val KEY_PEER_NAME = "peerName"
        private const val KEY_PAIR_KEY = "pairKey"
        private const val KEY_PAIRED_AT = "pairedAt"
        private const val KEY_PEER_VERSION = "peerVersion"
        private const val KEY_PEER_PLATFORM = "peerPlatform"
        private const val KEY_PEER_KERNEL = "peerKernel"
    }
}
