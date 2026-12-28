package com.androidshare.home.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.androidshare.home.HomeActivity
import com.androidshare.net.DnsProxy
import com.androidshare.net.NetClient
import com.androidshare.net.TcpStack
import com.androidshare.net.TunnelBus
import com.androidshare.share.AppState
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 平板侧隧道：建一个只走我们的 VpnService，把 tun 里读出的 IP 包交给最小 TCP 栈
 * 和 DNS 代理，最终经 CSHR 链路送到手机出口去连真实网络。
 *
 * 关键点：
 * - `addDisallowedApplication(自己)`：自己的 socket 不能进隧道。不然发给手机的
 *   那条 TCP 也会被自己吞掉，形成「隧道里跑隧道」的死循环。
 * - `addDnsServer(10.8.0.1)`：这个地址并不真存在，只是把平板上的 DNS 查询都诱到
 *   tun 里，由 [DnsProxy] 接手拼应答。所以 DNS 不能写成外部 8.8.8.8，
 *   那样查询会绕过隧道、用平板自己的网络，等于没共享。
 * - 平板自己的 Wi-Fi 保持连接：路由只接管默认网关，局域网段由系统按更精确的路由
 *   优先匹配，投屏/通信共享那条 TCP 不受影响——这正是选隧道而不选热点的原因。
 */
class TunnelVpnService : VpnService() {

    private var tun: ParcelFileDescriptor? = null
    private var input: FileInputStream? = null
    private var output: FileOutputStream? = null
    private var reader: Thread? = null

    @Volatile private var running = false

    private var net: NetClient? = null
    private var tcp: TcpStack? = null
    private var dns: DnsProxy? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("网络共享中"))
        if (!running) start()
        return START_STICKY
    }

    // ------------------------------------------------------------ 建隧道

    private fun start() {
        val builder = Builder()
            .setSession("安卓互联 · 网络共享")
            .addAddress(CLIENT_IP, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(DNS_IP)
            .setMtu(1500)

        // 自己不能走隧道，否则发给手机的那条 TCP 会被自己吞掉
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            Log.w(TAG, "排除自身失败（隧道可能自环）：${e.message}")
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            builder.setMetered(false)
        }

        val fd = try {
            builder.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish 抛异常：${e.message}")
            null
        }
        if (fd == null) {
            Log.e(TAG, "establish 返回 null（多半是没拿到 VPN 授权）")
            stopSelf()
            return
        }

        tun = fd
        input = FileInputStream(fd.fileDescriptor)
        output = FileOutputStream(fd.fileDescriptor)
        running = true
        AppState.netSharing = true

        val sender = object : NetClient.Sender {
            override fun sendFrame(type: Int, payload: ByteArray): Boolean =
                TunnelBus.sender?.invoke(type, payload) ?: false
        }
        val listener = object : NetClient.Listener {
            override fun onOpenResp(streamId: Int, ok: Boolean, err: String) {
                tcp?.onOpenResp(streamId, ok, err)
            }

            override fun onData(streamId: Int, data: ByteArray) {
                tcp?.onData(streamId, data)
            }

            override fun onClose(streamId: Int, reason: Int) {
                tcp?.onClose(streamId, reason)
            }

            override fun onDnsResp(reqId: Int, ok: Boolean, ips: List<String>) {
                dns?.onDnsResp(reqId, ok, ips)
            }
        }

        val nc = NetClient(sender, listener, log = { Log.i(TAG, it) })
        net = nc
        // 链路收到的 NET_* 帧从这里进来
        TunnelBus.onFrame = { t, p -> nc.onFrame(t, p) }
        tcp = TcpStack(tun = { p -> writeTun(p) }, net = nc, log = { Log.i(TAG, it) })
        dns = DnsProxy(tun = { p -> writeTun(p) }, net = nc, log = { Log.i(TAG, it) })

        reader = Thread({ readLoop() }, "as-tun").also { it.start() }
        Log.i(TAG, "隧道已建立 $CLIENT_IP/32，DNS -> $DNS_IP")
    }

    // ------------------------------------------------------------ 读循环

    private fun readLoop() {
        val buf = ByteArray(32 * 1024)
        val inp = input ?: return
        try {
            while (running) {
                val n = inp.read(buf)
                if (n <= 0) continue
                if (((buf[0].toInt() and 0xFF) ushr 4) != 4) continue
                when (buf[9].toInt() and 0xFF) {
                    6 -> tcp?.onIpPacket(buf, n)
                    17 -> dns?.onUdpPacket(buf, n)
                    // 其它协议（ICMP 等）直接丢弃：这套隧道只承诺 TCP 与 DNS
                }
            }
        } catch (e: Exception) {
            if (running) Log.w(TAG, "tun 读异常：${e.message}")
        }
    }

    /** 注意不能 `use{}`——那会把 tun 的 fd 关掉，整个隧道随之作废。 */
    private fun writeTun(packet: ByteArray) {
        val out = output ?: return
        try {
            out.write(packet)
        } catch (e: Exception) {
            Log.w(TAG, "写 tun 失败：${e.message}")
        }
    }

    // ------------------------------------------------------------ 收尾

    override fun onDestroy() {
        running = false
        AppState.netSharing = false
        TunnelBus.onFrame = null
        tcp?.resetAll()
        dns?.clear()
        reader?.interrupt()
        try { input?.close() } catch (_: Exception) {}
        try { output?.close() } catch (_: Exception) {}
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        input = null
        output = null
        Log.i(TAG, "隧道已关闭")
        super.onDestroy()
    }

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL, "网络共享", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, HomeActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("安卓互联")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "AndroidShareTun"
        private const val CHANNEL = "androidshare_tunnel"
        private const val NOTIF_ID = 7302

        /** 与 TcpStack.IP_10_8_0_2 一致。 */
        const val CLIENT_IP = "10.8.0.2"

        /** 不存在的地址，只用来把 DNS 查询诱进 tun。 */
        const val DNS_IP = "10.8.0.1"
    }
}
