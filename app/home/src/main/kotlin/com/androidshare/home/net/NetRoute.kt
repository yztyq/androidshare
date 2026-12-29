package com.androidshare.home.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 平板侧：手机的热点地址 = 本机 Wi-Fi 的默认网关。
 *
 * 为什么不用 /proc/net/route：Android 的路由不是放在 main 表里的，
 * 每条网络有自己的 table（1002 之类），/proc/net/route 只看 main 表，
 * 实测平板接进热点后那一行只剩 10.231.187.0/24 的直连路由、没有默认路由，
 * 于是这里永远返回 null，平板就永远不连手机。
 *
 * ConnectivityManager + LinkProperties 才是标准取法：既能拿到默认路由的
 * gateway，也能退到 DHCP server 地址（软 AP 上两者都是手机自己）。
 */
object NetRoute {

    fun defaultGateway(ctx: Context): String? {
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
        if (cm != null) {
            // 只认 Wi-Fi：软 AP 接进来的一定是一条 Wi-Fi 网络。
            val wifi = cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            if (wifi != null) {
                val lp = runCatching { cm.getLinkProperties(wifi) }.getOrNull()
                val gw = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway
                if (gw is Inet4Address) return gw.hostAddress
                if (Build.VERSION.SDK_INT >= 30) {
                    val dhcp = lp?.dhcpServerAddress
                    if (dhcp is Inet4Address) return dhcp.hostAddress
                }
            }
        }
        return mainTableGateway()
    }

    /**
     * 兜底：读内核 main 路由表。
     *
     * /proc/net/route 的 Gateway 是**小端**十六进制，要倒过来拼。
     * Destination 为 00000000 的那一行才是默认路由。
     */
    private fun mainTableGateway(): String? = try {
        val f = File("/proc/net/route")
        if (!f.exists()) null
        else f.readLines().drop(1).firstNotNullOfOrNull { line ->
            val p = line.trim().split(Regex("\\s+"))
            if (p.size < 3 || p[1] != "00000000") return@firstNotNullOfOrNull null
            val g = p[2]
            if (g.length != 8 || g == "00000000") return@firstNotNullOfOrNull null
            runCatching {
                val b = byteArrayOf(
                    g.substring(6, 8).toInt(16).toByte(),
                    g.substring(4, 6).toInt(16).toByte(),
                    g.substring(2, 4).toInt(16).toByte(),
                    g.substring(0, 2).toInt(16).toByte(),
                )
                InetAddress.getByAddress(b).hostAddress
            }.getOrNull()
        }
    } catch (_: Throwable) {
        null
    }
}
