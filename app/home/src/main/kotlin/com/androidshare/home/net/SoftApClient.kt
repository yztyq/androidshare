package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.IBinder
import android.util.Log
import com.androidshare.home.AppSettings
import com.androidshare.net.sleepQuietly
import java.io.BufferedReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 平板侧：加入手机的软 AP，并把整机流量交给它。
 *
 * 为什么不用 WifiNetworkSpecifier：它是应用级的，只有发起请求的那个应用的流量会走它，
 * 系统里其他应用照旧走默认出口，做不到「整台平板借手机上网」。
 *
 * 为什么最终不靠 WifiNetworkSuggestion 自动连：实测在这台平板（TB375FC / ColorOS 17 移植）
 * 上，普通应用提交的建议只会进「网络建议」列表，不会自动接入 —— 服务起来了、
 * 建议也提交成功，但 cmd wifi status 仍是 "Wifi is not connected"。
 * 所以真正的接入动作走 root：`cmd wifi connect-network`（实测 15 秒内连上、拿到 172.16.242.159）。
 * 建议仍然保留提交，作用是让系统记住这个 SSID 的安全性，不指望它自己连。
 */
class SoftApClient : Service() {

    private val worker = Executors.newSingleThreadExecutor()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在接入热点"))
        val s = AppSettings(this)
        suggest(s)
        worker.execute {
            // 同样常驻看护：热点侧会被系统按空闲策略关掉再重开，平板这边得跟着重连。
            while (!Thread.currentThread().isInterrupted) {
                if (!isConnected()) {
                    val out = sh("cmd wifi connect-network ${AppSettings.AP_SSID} wpa2 ${s.apPassphrase}")
                    Log.i(TAG, "connect-network -> $out")
                }
                val ip = currentIp()
                notify(if (ip != null) "已接入热点 · $ip" else "正在接入热点")
                if (!sleepQuietly(WATCHDOG_MS)) return@execute
            }
        }
        return START_STICKY
    }

    private fun suggest(s: AppSettings) {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val suggestion = WifiNetworkSuggestion.Builder()
            .setSsid(AppSettings.AP_SSID)
            .setWpa2Passphrase(s.apPassphrase)
            .setIsAppInteractionRequired(false)
            .build()
        // 同名建议重复添加会失败，先按完全相同的字段移除一次
        runCatching { wm.removeNetworkSuggestions(listOf(suggestion)) }
            .onFailure { Log.w(TAG, "移除旧建议失败: ${it.message}") }
        val status = wm.addNetworkSuggestions(listOf(suggestion))
        Log.i(TAG, "addNetworkSuggestions -> $status（0 = 成功）")
    }

    private fun isConnected(): Boolean =
        sh("cmd wifi status").contains("connected to \"${AppSettings.AP_SSID}\"")

    private fun currentIp(): String? =
        Regex("""inet\s+(\d+\.\d+\.\d+\.\d+)/""")
            .find(sh("ip -4 -o addr show wlan0"))
            ?.groupValues?.get(1)

    /** 跑一条 root 命令，带 20 秒超时，理由同手机侧：别让 su 把看护线程挂死。 */
    private fun sh(cmd: String): String = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        if (!p.waitFor(SHELL_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            Log.w(TAG, "shell 超时: $cmd")
        }
        val out = p.inputStream.bufferedReader().use(BufferedReader::readText)
        out.trim()
    }.getOrElse {
        Log.w(TAG, "shell 失败: ${it.message}")
        ""
    }

    private fun notify(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "软 AP 接入", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联 · 网络共享")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AndroidShareSoftApCli"
        private const val CHANNEL = "androidshare_softap_client"
        private const val NOTIF_ID = 7306

        /** 与手机侧同频：热点会被系统关掉再重开，这里跟着重连。 */
        private const val WATCHDOG_MS = 30_000L

        /** 单条 root 命令上限，防止 su 卡住把看护线程挂死。 */
        private const val SHELL_TIMEOUT_SEC = 20L
    }
}
