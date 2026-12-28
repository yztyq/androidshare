package com.androidshare.home

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.VpnService
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.androidshare.R
import com.androidshare.auth.Pairing
import com.androidshare.ble.BlePair
import com.androidshare.ble.BlePeer
import com.androidshare.capture.PhoneTelephony
import com.androidshare.capture.ScreenCaptureService
import com.androidshare.home.net.P2pClient
import com.androidshare.home.net.P2pHostService
import com.androidshare.home.net.SoftApClient
import com.androidshare.home.net.SoftApHostService
import com.androidshare.home.net.TunnelVpnService
import com.androidshare.pair.PairAgent
import com.androidshare.pair.PairChannel
import com.androidshare.pair.PairCrypto
import com.androidshare.pair.PairStore
import com.androidshare.recv.MirrorService
import com.androidshare.recv.ReceiverActivity
import com.androidshare.share.AppState
import com.androidshare.transport.CshrFrame
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 「安卓互联」主界面。
 *
 * 一个应用两副面孔：设置里选角色，发送端负责采集推送，接收端负责监听出画面。
 * 不拆成「手机版/平板版」两个包 —— 用户装的就该是同一个东西，
 * 换台设备换个角色而已。
 *
 * 界面不做二级页：四张卡点下去要么直接动作，要么弹一个对话框。
 * 齿轮里的设置也是对话框，不是新页面。
 */
class HomeActivity : Activity() {

    private lateinit var settings: AppSettings
    private lateinit var subTitle: TextView

    private lateinit var iconNet: ImageView
    private lateinit var dotNet: View
    private lateinit var subNet: TextView

    private lateinit var iconCall: ImageView
    private lateinit var dotCall: View
    private lateinit var subCall: TextView

    private lateinit var iconSms: ImageView
    private lateinit var dotSms: View
    private lateinit var subSms: TextView

    private lateinit var iconCast: ImageView
    private lateinit var dotCast: View
    private lateinit var subCast: TextView

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var btnPair: TextView
    private lateinit var btnBeacon: TextView
    private lateinit var pairStore: PairStore

    /** 蓝牙只做发现与交换 IP，不做数据传输，见 BlePair 的类注释。 */
    private val ble by lazy { BlePair(this) }

    /** 二次连接的请示/许可：一律先问过对端，才允许开热点建通道。 */
    private val consent by lazy { ConsentRunner(ble, pairStore) }

    /** 一次只能有一个配对流程在跑：端口是独占的，两个 agent 会互相把 bind 抢掉。 */
    private var pairAgent: PairAgent? = null
    private var pairDialog: AlertDialog? = null

    /** 本端是否正在广播等人连进来（点了扫描才开，扫完就关）。 */
    private var beaconOn = false

    /** 上一次由前台补起链路服务的时间，用来限频（对端没起时不至于每秒打一次）。 */
    private var linkTryAt = 0L

    /**
     * 右列设备列表的当前状态指纹。
     *
     * refresh() 每秒跑一次，若每次都重建那几行，手指正按在行上时 View 会被换掉，
     * ACTION_UP 就丢了——表现成"按钮时灵时不灵"。所以只有内容真变了才重建。
     */
    private var peerSig: String? = null

    /**
     * 巡检里会被反复问到、但其实一辈子不变的东西，问一次就记住。
     *
     * `hasSystemFeature` 是同步 binder 到 PackageManagerService：系统一忙，它就跟着慢，
     * 而它每秒被问一次，等于把一个外部延迟直接挂到我们主线程上。
     */
    private val localTelephony: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
    }

    private val colPeer: View by lazy { findViewById(R.id.col_peer) }
    private val boxPeer: LinearLayout by lazy { findViewById(R.id.peer_list) }

    /** 被动侧的配对状态机：被连进来时用，和主动侧的 [pairAgent] 分开，互不打断。 */
    private var hostAgent: PairAgent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        settings = AppSettings(this)

        // 口令注入与 PSK 预热都在 ShareApp.onCreate 里做过了：那才是任何入口都绕不过的时机

        subTitle = findViewById(R.id.tv_subtitle)

        findViewById<TextView>(R.id.dev_model).text = DeviceInfo.model(this)
        findViewById<TextView>(R.id.dev_version).text = DeviceInfo.version()
        findViewById<TextView>(R.id.dev_platform).text = DeviceInfo.platform()
        findViewById<TextView>(R.id.dev_kernel).text = DeviceInfo.kernel()

        iconNet = findViewById(R.id.icon_net)
        dotNet = findViewById(R.id.dot_net)
        subNet = findViewById(R.id.sub_net)

        iconCall = findViewById(R.id.icon_call)
        dotCall = findViewById(R.id.dot_call)
        subCall = findViewById(R.id.sub_call)

        iconSms = findViewById(R.id.icon_sms)
        dotSms = findViewById(R.id.dot_sms)
        subSms = findViewById(R.id.sub_sms)

        iconCast = findViewById(R.id.icon_cast)
        dotCast = findViewById(R.id.dot_cast)
        subCast = findViewById(R.id.sub_cast)

        findViewById<View>(R.id.btn_settings).setOnClickListener { showSettings() }

        pairStore = PairStore(this)
        btnPair = findViewById(R.id.btn_pair)
        btnPair.setOnClickListener { onPairClick() }
        btnBeacon = findViewById(R.id.btn_beacon)
        btnBeacon.setOnClickListener { onBeaconClick() }

        // 这里只把"我能告诉别人什么"准备好，不开广播、不开监听。
        // 没配对之前蓝牙、热点、Wi-Fi 一概不碰——配对这台机器单独就能完成，
        // 不该为了配对先把网络支起来。等用户点了「配对扫描」再开广播。
        ble.nameProvider = { DeviceInfo.model(this) }
        ble.idProvider = { pairStore.deviceId }
        ble.ipProvider = { localIpv4() }

        findViewById<View>(R.id.card_cast).setOnClickListener { onCastClick() }
        findViewById<View>(R.id.card_net).setOnClickListener { onNetClick() }
        findViewById<View>(R.id.card_call).setOnClickListener {
            ensureChannel {
                AppState.callOn = true
                if (AppState.callText.isNotEmpty()) toast(AppState.callText) else toast("通话共享已开启，平板可直接拨号")
                refresh()
            }
        }
        findViewById<View>(R.id.card_sms).setOnClickListener {
            ensureChannel {
                AppState.smsOn = true
                if (AppState.smsText.isNotEmpty()) toast(AppState.smsText) else toast("短信共享已开启，短信会同步到平板")
                refresh()
            }
        }

        ui.post(tick)

        // 联调入口：am start --ez netAutoStart true 直接拉起网络共享。
        // 红魔的 AutoLaunch 会拦外部 start-foreground-service，走 App 内部启动才放行。
        // 用完立刻清掉：Activity 因配置变化重建时 getIntent() 仍是同一个 Intent，
        // 留着 extra 会在重建后再触发一次 onNetClick，那一次判定为「已开启」就把服务关了。
        if (intent?.getBooleanExtra(EXTRA_NET_AUTOSTART, false) == true) {
            intent.removeExtra(EXTRA_NET_AUTOSTART)
            ui.postDelayed({ onNetClick() }, 800)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // 已配对就待命：对端点「建立连接」时要能立刻问到我。
        // 不待命的话，对端只能看到「对端未响应」，用户会以为功能坏了。
        if (pairStore.isPaired && !consent.isServing) {
            consent.startServing { ask -> showConsentAsk(ask) }
        }
    }

    override fun onPause() {
        super.onPause()
        // 授权框得点在首页上才算数，Activity 看不见时就不占着广播了
        consent.stopServing()
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        consent.stopServing()
        // 配对通道不能留在后台：它占着蓝牙收发，Activity 走了就该收
        pairAgent?.cancel()
        pairAgent = null
        hostAgent?.cancel()
        hostAgent = null
        stopHostChannel()
        super.onDestroy()
    }

    // ------------------------------------------------------------ 状态刷新

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            // 两秒巡检一次。这些状态都是秒级的事，一秒一次换不来更多信息。
            // 点亮/熄灭的那一刻各条链路会主动调 refresh()，不靠这里兜。
            ui.postDelayed(this, 2000)
        }
    }

    private fun refresh() {
        val on = AppState.connected

        // 点了投屏但对端地址还没学到（首次配对后热点刚起）：地址一出来就自己开始，
        // 不再让用户"等一会儿再点一次"——那看起来就像点了没反应。
        if (pendingCast && settings.isSender && !AppState.casting) {
            val h = settings.host.ifBlank { AppState.peerIp }
            if (h.isNotBlank()) {
                pendingCast = false
                settings.host = h
                requestCapture()
            }
        }

        // 「想连但还没连上」时由前台补一脚：从后台服务里再去起另一个前台服务，
        // Android 12+ 会按"后台启动"拒掉——手机一锁屏就复现，表现成点了没反应。
        // Activity 可见时启动是允许的，所以在这里兜。5 秒一次，对端迟迟不来也不至于打转。
        // 地址优先用服务刚学到的 ARP 值，没有就退回上次连过的地址（同一台平板重连时不变）。
        val reachable = AppState.peerIp.ifBlank { settings.host }
        // 只有手机（发送端）往外连；平板是接收端，它一主动连就会连到自己头上。
        // 地址为空也照样起：服务自己会站住等 ARP 把地址等出来（以前这里要求地址非空，
        // 地址没学到时按钮点了就完全没动作）。
        if (settings.isSender && settings.wantChannel && !AppState.connected && !AppState.casting) {
            val now = System.currentTimeMillis()
            if (now - linkTryAt > 8000) {
                linkTryAt = now
                runCatching {
                    startForegroundService(LinkService.startIntent(this, reachable, settings.port))
                }.onFailure { Log.w(TAG, "前台补起链路失败：${it.message}") }
            }
        }

        // 平板侧的对称兜底：热点看护在通道通了之后会自己退场（省一个前台服务和一条线程），
        // 真断了（AppState 回到未连接）就在前台把它重新拉起来，否则热点掉了没人管。
        if (!settings.isSender && settings.wantChannel && !AppState.connected && !AppState.apUp) {
            val now = System.currentTimeMillis()
            if (now - linkTryAt > 8000) {
                linkTryAt = now
                runCatching {
                    startForegroundService(Intent(this, SoftApClient::class.java))
                    AppState.apUp = true
                }.onFailure { Log.w(TAG, "前台补起热点看护失败：${it.message}") }
            }
        }
        // 同样只在内容变化时才写：setText 每次都会触发一次 layout pass，
        // 每秒无条件写一遍，主线程就一直在做无意义的排版。
        val statusText = when {
            on && AppState.peerName.isNotBlank() -> "通信共享 · 已连接 ${AppState.peerName}"
            on -> "通信共享 · 已连接"
            AppState.casting -> "通信共享 · 正在发送"
            AppState.receiving -> "通信共享 · 等待对方连接"
            else -> "通信共享 · 未连接"
        }
        if (subTitle.text?.toString() != statusText) subTitle.text = statusText

        // 网络共享：隧道开着、链路也在，两件事都真才点亮
        val netOn = AppState.netSharing && AppState.connected
        val netText = when {
            !AppState.connected -> "需先连上手机"
            AppState.netSharing -> "网络共享 · 已开启"
            else -> "网络共享 · 未开启"
        }
        setFeature(iconNet, dotNet, subNet, netOn, netText)

        // 通话/短信"能不能用"从哪看，取决本机角色：
        //   发送端 = 拿我自己的 SIM 出去，看本机有没有 telephony；
        //   接收端 = 借用对方的 SIM，看对端 HELLO 声明的能力位。
        // 一律只看对端的话，手机明明插着卡却会显示"对方未声明语音能力"。
        val localTelephony = this.localTelephony
        val voiceCap = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_VOICE) != 0
            )
        val smsCap = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_SMS) != 0
            )
        // 通道通了只代表"这条能力可以用"，点亮要用户自己点开这张卡
        val voice = voiceCap && AppState.callOn
        val sms = smsCap && AppState.smsOn

        setFeature(
            iconCall, dotCall, subCall, voice,
            when {
                voice && AppState.callText.isNotEmpty() -> AppState.callText
                voice -> "已开启"
                voiceCap -> "通道已就绪 · 点此开启"
                on -> "对方未声明语音能力"
                else -> "需先连上手机"
            },
        )

        setFeature(
            iconSms, dotSms, subSms, sms,
            when {
                sms && AppState.smsText.isNotEmpty() -> AppState.smsText.take(18)
                sms -> "已开启"
                smsCap -> "通道已就绪 · 点此开启"
                on -> "对方未声明短信能力"
                else -> "需先连上手机"
            },
        )

        // 投屏：只有真的在收发画面才点亮。监听端开着、通道通了都只是"可以投"，不算开着。
        val castOn = AppState.casting || AppState.mirroring
        setFeature(
            iconCast, dotCast, subCast, castOn,
            when {
                AppState.casting -> "正在发送"
                AppState.mirroring -> "正在接收"
                on -> "通道已就绪 · 点此投屏"
                else -> "需先连上手机"
            },
        )

        // 配对入口永远是「配对扫描」：配对完成之后点它也不藏起来，
        // 只是改成弹设备信息（里面有取消配对），否则配对完就找不到重新配的路了。
        // 只在字面真变了才写。TextView.setText 收到一个新构造的相同字符串时不会短路，
        // 一路 requestLayout + invalidate 走到底；这块屏 2944×1840 一次全刷就是几十毫秒，
        // 每秒刷一遍，主线程就长期挂在这上面。
        val pairLabel = getString(R.string.pair_scan)
        if (btnPair.text?.toString() != pairLabel) btnPair.text = pairLabel

        // 广播开关：开着就写着"关闭广播"，一眼能看出来现在能不能被别人扫到
        val beaconLabel = getString(if (beaconOn) R.string.beacon_off else R.string.beacon_on)
        if (btnBeacon.text?.toString() != beaconLabel) btnBeacon.text = beaconLabel

        // 右列填历史配对设备：一台都没有就把整列收起来
        showPeerList()
    }

    // ------------------------------------------------------------ 配对设备列表

    /**
     * 右列：历史配对过的设备，最近配的在上，最多四台。
     *
     * 每行三件事：绿点/红点（这台现在连没连上）、名字与状态、这一台自己的
     * 「建立连接 / 断开连接」。通道同一时刻只有一条，所以只有"活动设备且链路在"
     * 那一行是绿的，其余都是红的——这也顺带回答了"我到底连着谁"。
     */
    private fun showPeerList() {
        val col = colPeer
        val box = boxPeer
        val list = pairStore.devices()
        val activeId = pairStore.active()?.peerId ?: ""

        // 内容没变就什么都不做，免得每秒重建把手上的点击打断
        val sig = buildString {
            append(if (AppState.connected) "1" else "0").append('|').append(activeId)
            list.forEach {
                append(';').append(it.peerId).append(',').append(it.peerName)
                    .append(',').append(it.pairedAt)
            }
        }
        if (sig == peerSig) return
        peerSig = sig

        box.removeAllViews()
        if (list.isEmpty()) {
            col.visibility = View.GONE
            return
        }
        col.visibility = View.VISIBLE

        list.forEach { d ->
            val row = layoutInflater.inflate(R.layout.item_peer_device, box, false)
            // 绿点只在"这就是活动设备，且链路确实通了"时亮；断开后立刻回红
            val linked = AppState.connected && d.peerId == activeId
            row.findViewById<View>(R.id.dot)
                .setBackgroundResource(if (linked) R.drawable.dot_online else R.drawable.dot_offline)
            row.findViewById<TextView>(R.id.name).text = d.peerName.ifBlank { "对端设备" }
            row.findViewById<TextView>(R.id.state).text = if (linked) {
                val plat = d.peerPlatform.takeIf { it.isNotBlank() && it != "—" }
                if (plat != null) "已连接 · $plat" else "已连接"
            } else {
                val at = fmtPairedAt(d.pairedAt)
                if (at.isNotEmpty()) "未连接 · 配对 $at" else "未连接"
            }

            val action = row.findViewById<TextView>(R.id.action)
            action.text = getString(if (linked) R.string.disconnect else R.string.connect_action)
            action.setOnClickListener { switchPeer(d.peerId, linked) }
            // 长按看这台是谁、解绑它（解绑只动这一条，其余保留）
            row.setOnLongClickListener {
                showPairedInfo(d.peerId)
                true
            }
            box.addView(row)
        }
    }

    /**
     * 点某台设备的「建立连接 / 断开连接」。
     *
     * 连着的那台点断开就是断链路；没连的点建立，先把活动设备切到它——每台的
     * 配对密钥不同，热点口令由密钥派生，切了设备不换密钥就连不上人家 —— 再建通道。
     * 如果当前正连着另一台，先静默收掉旧链路，避免两条同时挂着打架。
     */
    private fun switchPeer(peerId: String, linked: Boolean) {
        val t0 = android.os.SystemClock.elapsedRealtime()
        if (linked) {
            disconnectAll()
            Log.i("ASTime", "disconnectAll +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            return
        }
        if (AppState.connected || AppState.apUp) {
            val old = pairStore.active()?.peerId
            if (old != null && old != peerId) {
                Log.i(TAG, "切换活动配对设备：$old → $peerId，先收掉旧链路")
                silentDisconnect()
                Log.i("ASTime", "  silentDisconnect +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            }
        }
        val d = pairStore.setActive(peerId) ?: return
        syncActiveKey(d)
        Log.i("ASTime", "  setActive+syncKey +${android.os.SystemClock.elapsedRealtime() - t0}ms")
        // 不清 settings.host：它就是"上次连过的地址"，同一个热点里地址一般不变，
        // 清掉会让手机侧只能干等 ARP 学习，表现成点了「建立连接」半天没反应。
        // 真换了网段也不要紧，服务学到 ARP 后 AppState.peerIp 优先于它。

        // 先问、后连：对方点了同意才开热点/连热点。
        // 授权待命和配对广播共用同一个 GATT server，问之前先把自己的待命收掉，
        // 否则对端一写进来就被"待命"那条吃掉，永远等不到应答。
        val who = d.peerName.ifBlank { "对端设备" }
        consent.stopServing()
        toast("已向「$who」请求建立连接，等待对方确认")
        Log.i(TAG, "向 $peerId 发起建连请求（蓝牙信令）")
        consent.request(peerId) { outcome ->
            when (outcome) {
                ConsentRunner.Outcome.ACCEPTED -> {
                    toast("「$who」已同意，正在建通道")
                    ensureChannel()
                    Log.i("ASTime", "  ensureChannel +${android.os.SystemClock.elapsedRealtime() - t0}ms")
                }

                ConsentRunner.Outcome.REJECTED -> {
                    toast("「$who」拒绝了本次连接请求")
                    AppState.connected = false
                }

                ConsentRunner.Outcome.NO_PEER ->
                    toast("没扫到对端：请确认对方 App 开着并停在首页")

                ConsentRunner.Outcome.TIMEOUT ->
                    toast("对端未响应：请确认对方 App 在前台")
            }
            // 问完（无论结果）回到待命，否则下一次对端来请求就没人应答了
            if (pairStore.isPaired && !isFinishing && !consent.isServing) {
                consent.startServing { ask -> showConsentAsk(ask) }
            }
            refresh()
        }
    }

    /**
     * 对端来请求建连：问人。
     *
     * 验证码两端显示同一个，用户对一眼再点同意。码对不上就是有人在中间动报文——
     * 这比"发起方生成一个码发过来"可靠，因为中间人改 nonce 只会让两端算出的码不同。
     */
    private fun showConsentAsk(ask: ConsentRunner.Ask) {
        if (isFinishing) return
        val name = ask.peerName.ifBlank { "对端设备" }
        AlertDialog.Builder(this)
            .setTitle("「$name」请求建立连接")
            .setMessage(
                "验证码  ${ask.code}\n\n" +
                    "请确认对方屏幕上显示的是同一组数字，再点同意。\n" +
                    "同意之后才会开热点、建通道。",
            )
            .setPositiveButton("同意") { _, _ ->
                ask.respond(true)
                toast("已同意，正在建通道")
                ensureChannel()
            }
            .setNegativeButton("拒绝") { _, _ ->
                ask.respond(false)
                toast("已拒绝本次连接请求")
            }
            .setCancelable(false)
            .show()
    }

    /** 把 [PairStore.active] 的密钥与热点口令同步进认证层（配对成功、切换设备、解绑后都要走一遍）。 */
    private fun syncActiveKey(d: PairStore.Device?) {
        Pairing.usePairKey(d?.pairKey)
        if (d == null) return
        val pwd = Pairing.apPassphrase(d.pairKey)
        if (settings.apPassphrase != pwd) settings.apPassphrase = pwd
        Pairing.use(pwd)
    }

    /** 静默收链路：不提示、不清 wantChannel 之外的东西，给"切设备"用。 */
    private fun silentDisconnect() {
        stopService(ScreenCaptureService.stopIntent(this))
        stopService(MirrorService.stopIntent(this))
        startService(LinkService.stopIntent(this))
        stopService(Intent(this, SoftApHostService::class.java))
        stopService(Intent(this, SoftApClient::class.java))
        stopService(Intent(this, P2pHostService::class.java))
        stopService(Intent(this, P2pClient::class.java))
        AppState.netSharing = false
        AppState.apUp = false
        AppState.casting = false
        AppState.clearLink()
    }

    /** 配对时间压成"MM-dd HH:mm"，太长的串会把一行的状态挤断。 */
    private fun fmtPairedAt(ms: Long): String {
        if (ms <= 0) return ""
        return java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(ms))
    }

    // ------------------------------------------------------------ 断开连接

    /**
     * 一键断掉当前链路：先把跑在这条链路上的服务停掉，再收通道，最后撤网段。
     *
     * 顺序不能反——先断网段的话，采集/投屏服务会在断网瞬间疯狂重连，
     * 日志里会刷一片失败，看起来像"连不上"而不是"我主动断的"。
     * 配对关系保留：断开的是连接，不是这份信任，下次还能直接用。
     */
    private fun disconnectAll() {
        stopService(ScreenCaptureService.stopIntent(this))
        stopService(MirrorService.stopIntent(this))
        startService(LinkService.stopIntent(this))
        stopService(Intent(this, SoftApHostService::class.java))
        stopService(Intent(this, SoftApClient::class.java))
        stopService(Intent(this, P2pHostService::class.java))
        stopService(Intent(this, P2pClient::class.java))

        settings.wantChannel = false
        AppState.netSharing = false
        AppState.apUp = false
        AppState.casting = false
        AppState.clearLink()
        toast("已断开连接")
        Log.i(TAG, "用户点了断开连接，链路与相关服务全部收掉")
        refresh()
    }

    /**
     * 每张卡上一次刷成什么样，用来去抖。
     *
     * [refresh] 每秒跑一次，而 `setBackgroundResource` 每次都会重新解析 drawable、
     * 触发一次 invalidate。稳态下这四张卡的内容根本不变，却每秒重设 16 次属性，
     * 白白把主线程和内存都拖住（这台平板内存本来就吃紧，整机一忙就"卡住"）。
     */
    private val featureSig = HashMap<View, String>()

    private fun setFeature(
        icon: ImageView,
        dot: View,
        sub: TextView,
        on: Boolean,
        text: String,
    ) {
        val sig = "$on|$text"
        if (featureSig[sub] == sig) return
        featureSig[sub] = sig
        icon.setBackgroundResource(if (on) R.drawable.bg_tile else R.drawable.bg_tile_off)
        icon.imageTintList =
            ColorStateList.valueOf(getColor(if (on) R.color.accent else R.color.text_sub))
        dot.setBackgroundResource(if (on) R.drawable.dot_on else R.drawable.dot_off)
        sub.text = text
        sub.setTextColor(getColor(if (on) R.color.accent else R.color.text_sub))
    }

    // ------------------------------------------------------------ 通道（配对之后才开）

    /**
     * 没配对就不给开通道。
     *
     * 这不是为了多一次点击：链路靠配对密钥认证，没这份密钥就只能退回到热点口令派生值，
     * 那等于谁抄了口令都能连上来。所以按钮先拦住，并顺手把配对入口递出去。
     */
    private fun requirePaired(): Boolean {
        if (pairStore.isPaired) return true
        AlertDialog.Builder(this)
            .setTitle("先配对")
            .setMessage(
                "通道只在配对之后建立。\n\n" +
                    "A 端点右上「开启广播」，B 端点「配对扫描」→ 选中对方 → 两端显示同一个配对码，" +
                    "被请求方点确认即完成配对。",
            )
            .setPositiveButton("开启广播") { _, _ -> onBeaconClick() }
            .setNegativeButton("关闭", null)
            .show()
        return false
    }

    /**
     * 建通道：一条通道 = 网段可达 + 一条 CSHR 连接，通话 / 短信 / 网络共享 / 投屏都跑在同一份上。
     *
     * 手机侧（有 SIM 的那台）：开软 AP 当网关 → 从 ARP 拿到对方地址 → 主动连过去；
     * 平板侧：接入那个热点 → 起来监听等手机连进来。
     * 两边都不再需要手填 IP，地址要么来自 ARP，要么由对端主动连过来。
     */
    private fun ensureChannel(then: (() -> Unit)? = null) {
        if (!requirePaired()) return
        val t0 = android.os.SystemClock.elapsedRealtime()

        // 记下这份愿望：对端晚接入时由 SoftApHostService 自动补连
        settings.wantChannel = true

        if (settings.isSender) {
            if (!AppState.apUp) {
                startForegroundService(Intent(this, SoftApHostService::class.java))
                AppState.apUp = true
                Log.i("ASTime", "    startSoftApHost +${android.os.SystemClock.elapsedRealtime() - t0}ms")
                toast("正在建通道：开热点 → 等对端接入")
            }
            connectWhenPeerArrives(then)
        } else {
            if (!AppState.apUp) {
                startForegroundService(Intent(this, SoftApClient::class.java))
                AppState.apUp = true
                Log.i("ASTime", "    startSoftApClient +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            }
            // 平板侧要有个监听端：ReceiverActivity 就是那个 CshrServer
            if (!AppState.receiving) startReceiver(ui = false)
            Log.i("ASTime", "    startReceiver +${android.os.SystemClock.elapsedRealtime() - t0}ms")
            toast(if (AppState.connected) "通道已就绪" else "正在接入热点，等待手机连入")
            then?.invoke()
        }
    }

    /**
     * 手机侧：等 ARP 里出现对端再连。
     *
     * 连得太早一定失败——热点刚起来时对方还没拿到 IP。这里轮询 [AppState.peerIp]，
     * 由 SoftApHostService 每轮看护时从 `ip neigh` 刷新，最多等 [PEER_WAIT_SEC] 秒。
     */
    private fun connectWhenPeerArrives(then: (() -> Unit)? = null, waited: Int = 0) {
        // ARP 还没学到就先用上次连过的地址试一把：同一台平板重连时地址基本不变，
        // 这样点了「建立连接」是立刻动，而不是干等一轮看护。
        val ip = AppState.peerIp.ifBlank { settings.host }
        if (ip.isNotEmpty()) {
            startForegroundService(LinkService.startIntent(this, ip, settings.port))
            // 旧的手填路径也跟着补上，投屏卡片还在用它
            settings.host = ip
            Log.i(TAG, "通道已建立 → $ip:${settings.port}")
            toast("通道已建立 → $ip")
            if (then != null) ui.postDelayed(then, 800)
            return
        }
        if (waited >= PEER_WAIT_SEC) {
            // 不算失败：愿望已经记在设置里，对端一接进热点就会自动连上
            toast("热点已就绪，等对端接入后会自动连上")
            return
        }
        ui.postDelayed({ connectWhenPeerArrives(then, waited + 1) }, 1000)
    }

    // ------------------------------------------------------------ 投屏卡片

    private fun onCastClick() {
        if (AppState.casting) {
            startService(ScreenCaptureService.stopIntent(this))
            AppState.casting = false
            toast("已停止发送")
            return
        }
        if (!requirePaired()) return
        // 出画面的方向固定是 手机 → 平板，与谁点这张卡片无关。
        if (settings.isSender) {
            // 热点必须同时起来，否则平板无处可连；采集自带重连，平板后接入也能自己连上
            if (!AppState.apUp) {
                startForegroundService(Intent(this, SoftApHostService::class.java))
                AppState.apUp = true
            }
            settings.wantChannel = true
            val host = settings.host.ifBlank { AppState.peerIp }
            if (host.isBlank()) {
                // 第一次用、还没有对方地址：先把 ARP 等出来，地址一学到就由 refresh() 自动接上
                pendingCast = true
                toast("热点正在开启，对端接入后自动开始投屏")
                ensureChannel()
                return
            }
            settings.host = host
            requestCapture()
        } else {
            startReceiver()
        }
    }

    private fun requestCapture() {
        // 地址不再靠手抄：配对之后由 ARP / 对端接入自动填进 settings.host，
        // 万一还没有就先建通道，连上后再点一次投屏即可。
        val host = settings.host.ifBlank { AppState.peerIp }
        if (host.isBlank()) {
            pendingCast = true
            toast("热点正在开启，对端接入后自动开始投屏")
            ensureChannel()
            return
        }
        settings.host = host
        // 通信共享的权限先要一遍，被拒也照样能投屏，只是对应功能降级
        if (!permsGranted()) {
            if (!permAsked) {
                permAsked = true
                @Suppress("DEPRECATION")
                requestPermissions(PhoneTelephony.PERMISSIONS, REQ_PERMS)
            }
            return
        }
        goCapture()
    }

    private fun permsGranted(): Boolean = PhoneTelephony.PERMISSIONS.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT) {
            if (btPermsReady()) ble.startBeacon() else toast("没给蓝牙权限，配对扫描用不了")
            return
        }
        if (requestCode != REQ_PERMS) return
        val missing = PhoneTelephony.PERMISSIONS.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            toast("缺 ${missing.size} 项权限，通话短信会降级")
        }
        goCapture()
    }

    private fun goCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) startTunnel()
            else toast("没给 VPN 授权，网络共享用不了")
            return
        }
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消投屏授权")
            return
        }
        val intent = ScreenCaptureService.startIntent(
            this, resultCode, data, settings.host, settings.port,
        )
        // 投屏和通信共享跑的是同一套协议、同一个端口：只连不采的链路先让位，
        // 否则平板侧 CshrServer 上会挂两条连接，帧和 RIL 请求分到哪条说不清。
        startService(LinkService.stopIntent(this))
        startService(intent)
        AppState.casting = true
        toast("开始投屏到 ${settings.host}:${settings.port}")
        Log.i(TAG, "起采集服务 → ${settings.host}:${settings.port}")
    }

    private fun startReceiver(ui: Boolean = true) {
        // 接收端也得先把网段接上：没有这条通路，手机那边连不进来。
        // 放在这里而不是只在 ensureChannel 里，是因为投屏卡片直接就能走到这一步。
        if (!settings.isSender && !AppState.apUp) {
            startForegroundService(Intent(this, SoftApClient::class.java))
            AppState.apUp = true
        }
        // 画面是悬浮小窗，平板本身继续可用：不再跳一个占满屏幕的页面。
        // 只建通道（ui=false）时不摆窗口——浮窗会压住主页右上的按钮，点不到「断开连接」。
        startForegroundService(MirrorService.startIntent(this, settings.port, ui))
        AppState.receiving = true
    }

    // ------------------------------------------------------------ 网络共享

    /**
     * 网络共享是平板借手机的数据出去。它必须排在链路之后：
     * 隧道里所有帧都要走那条已经连上的 CSHR 连接，没连上就开隧道只是白建一个 tun。
     */
    private fun onNetClick() {
        if (AppState.netSharing) {
            // 只关"共享"这一层：链路还在，通话 / 短信 / 投屏继续可用。
            // 以前这里连软 AP 和链路一起收，等于顺手把通道断了。
            AppState.netSharing = false
            stopService(Intent(this, TunnelVpnService::class.java))
            toast("网络共享已关闭（通道保留）")
            return
        }
        // 共享跑在通道上：先有通道再谈共享，没连上就去建
        if (!AppState.connected) {
            AppState.netSharing = true
            ensureChannel()
            toast("正在建通道，连上后即开启网络共享")
            return
        }
        AppState.netSharing = true
        toast("网络共享已开启")
    }

    /** 旧路线保留：VpnService 隧道，暂时不再从这里启动。 */
    private fun startTunnel() {
        startForegroundService(Intent(this, TunnelVpnService::class.java))
        toast("网络共享已开启")
        Log.i(TAG, "起隧道服务")
    }

    // ------------------------------------------------------------ 配对

    /**
     * 配对不是"把口令换个地方写"：它是两台设备之间建立一份只有它们知道的密钥。
     * 配对成功后这条密钥优先于热点口令派生值，会话认证改用它（要重连一次才生效）。
     *
     * 已经有配对记录时，点进来就是管理页（看是谁、解绑），不再无条件重新配对——
     * 否则手滑一次就把正常的关系覆盖掉了。
     */
    /**
     * 「配对扫描」永远能扫：配过一台不代表不给配第二台，右列那四台就是配出来的。
     * 想解绑哪台，去右列长按那台。
     */
    private fun onPairClick() {
        // 配对要独占 GATT server 和广播：先让授权待命让位，否则对端写进来的
        // 配对报文会被"待命"那条链接吃掉，配对永远停在等待。
        consent.stopServing()
        startScan()
    }

    /** 这台配对的详情与解绑。列表行里长按某台进来；不传就是当前活动设备。 */
    private fun showPairedInfo(peerId: String? = null) {
        val d = peerId?.let { id -> pairStore.devices().firstOrNull { it.peerId == id } }
            ?: pairStore.active()
        if (d == null) {
            startScan()
            return
        }
        val name = d.peerName.ifBlank { "对端设备" }
        val at = fmtPairedAt(d.pairedAt)
        AlertDialog.Builder(this)
            .setTitle("已配对")
            .setMessage(
                "已与「$name」配对${if (at.isNotEmpty()) "\n配对时间：$at" else ""}\n\n" +
                    "配对密钥用于链路认证，改热点口令不会影响它。",
            )
            .setPositiveButton("解绑这台") { _, _ ->
                pairStore.remove(d.peerId)
                // 解完可能换了活动设备，密钥与热点口令都要跟着换；链路先静默收掉
                if (AppState.connected || AppState.apUp) silentDisconnect()
                syncActiveKey(pairStore.active())
                toast("已解绑「$name」，其余配对设备保留")
                refresh()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ------------------------------------------------------------ 配对：开启广播

    /**
     * A 端开广播：广播包里带本 App 的 Service UUID，别人扫到的就只会是装了安卓互联的设备。
     * 开了之后本机等别人连进来，配对请求由对方（扫描方）提出。
     *
     * 广播不是常驻的：不开就谁也不知道这台机器在附近，符合"没配对前什么都不启动"。
     */
    private fun onBeaconClick() {
        if (beaconOn) {
            stopHostChannel()
            refresh()
            toast("已关闭广播")
            return
        }
        if (!btPermsReady()) {
            askBtPerms()
            toast("先给蓝牙权限，广播要用")
            return
        }
        if (!ble.isEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("开启广播")
                .setMessage("蓝牙没开。广播靠蓝牙发，先在系统设置里把蓝牙打开。")
                .setPositiveButton("好", null)
                .show()
            return
        }
        // 广播和授权待命共用一个 GATT server，开配对广播前先让位
        consent.stopServing()
        openHostChannel()
    }

    // ------------------------------------------------------------ 配对：蓝牙扫描

    /**
     * 配对第一步不再是手填 IP，而是蓝牙扫描。
     *
     * 扫的是自定义 Service UUID，列表里只会出现装了本 App 的设备；
     * 点一台过去就连它的配对通道，握手由本端（扫描方）发起。
     *
     * 这里**不**开本机广播：一端广播、一端扫描，角色不重叠，界面和密钥都不会打架。
     */
    private fun startScan() {
        if (!btPermsReady()) {
            askBtPerms()
            toast("先给蓝牙权限，配对扫描要用")
            return
        }
        if (!ble.isEnabled()) {
            AlertDialog.Builder(this)
                .setTitle("配对扫描")
                .setMessage("蓝牙没开。配对靠蓝牙发现设备，先在系统设置里把蓝牙打开。")
                .setPositiveButton("好", null)
                .show()
            return
        }

        val d = AlertDialog.Builder(this)
            .setTitle("配对扫描")
            .setMessage(getString(R.string.pair_scanning))
            .setNegativeButton("取消") { _, _ -> ble.stopScan() }
            .create()
        d.show()

        ble.scan(SCAN_MS, { _ ->
            // 中间结果不刷新列表：重建对话框会让"取消"点不稳
        }, { peers ->
            post {
                if (d.isShowing) d.dismiss()
                onScanDone(peers)
            }
        })
    }

    private fun onScanDone(peers: List<BlePeer>) {
        if (peers.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("没扫到设备")
                .setMessage(
                    "附近没有在广播的「安卓互联」设备。\n\n" +
                        "让对方那一端点一下「开启广播」（两边蓝牙都要开着），再扫一次。",
                )
                .setPositiveButton("重新扫描") { _, _ -> startScan() }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val labels = peers.map { "${it.name}    ${signalText(it.rssi)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择配对设备")
            .setItems(labels) { _, which -> pickPeer(peers[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pickPeer(peer: BlePeer) {
        val d = AlertDialog.Builder(this)
            .setTitle("配对")
            .setMessage("正在连到「${peer.name}」…")
            .setNegativeButton("取消", null)
            .create()
        d.show()

        // 谁连过去谁就是发起方：链路由它建立，配对请求也由它提出。
        // 这一整段只走蓝牙，不碰 Wi-Fi、不碰热点——配对完成才去开通道。
        ble.openClientChannel(peer.device, { ch ->
            post {
                if (d.isShowing) d.dismiss()
                pairAsInitiator(ch, peer.name)
            }
        }, { why ->
            post {
                if (d.isShowing) d.dismiss()
                toast("连不上「${peer.name}」：$why")
            }
        })
    }

    private fun signalText(rssi: Int): String = when {
        rssi >= -55 -> "强"
        rssi >= -70 -> "中"
        else -> "弱"
    }

    private fun btPermsReady(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return BT_PERMS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun askBtPerms() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val need = BT_PERMS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) {
            @Suppress("DEPRECATION")
            requestPermissions(need.toTypedArray(), REQ_BT)
        }
    }

    /**
     * A 端开广播：起 GATT server + 带 UUID 的广播，等对端连进来。
     *
     * 这里**不弹任何对话框**：刚开广播时没人连，先弹"配对请求"反而莫名其妙。
     * 真正的对话框等对端把请求写进来、双方算出同一个码之后才开。
     */
    private fun openHostChannel() {
        if (beaconOn) return
        ble.openHostChannel({ ch ->
            post {
                beaconOn = true
                refresh()
                toast(getString(R.string.beacon_waiting))
                val agent = newAgent() ?: run {
                    try {
                        ch.close()
                    } catch (_: Exception) {
                    }
                    return@post
                }
                hostAgent = agent
                agent.runOnChannel(false, ch, object : PairAgent.Listener {
                    override fun onWaiting() = Unit

                    override fun onCode(code: Int, peerName: String, role: Byte) = post {
                        showJoinDialog(agent, code, peerName)
                    }

                    override fun onPaired(peerName: String) = post {
                        syncActiveKey(pairStore.active())
                        pairDialog?.takeIf { it.isShowing }?.apply {
                            setMessage(pairedDoneText(peerName))
                            getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
                            getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                        }
                        if (hostAgent === agent) hostAgent = null
                        // 配上了就不用再招手了
                        stopHostChannel()
                        refresh()
                    }

                    override fun onRejected(reason: String) = post {
                        pairDialog?.takeIf { it.isShowing }?.apply {
                            setMessage("配对未完成：$reason")
                            getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
                            getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                        }
                        if (hostAgent === agent) hostAgent = null
                    }

                    override fun onFailed(reason: String) = post {
                        Log.w(TAG, "被动配对失败：$reason")
                        if (hostAgent === agent) hostAgent = null
                    }
                })
            }
        }, { why ->
            post { Log.w(TAG, "起配对广播失败：$why") }
        })
    }

    /** 对端连进来提请求时的确认框：显示码，由本机用户点头。 */
    private fun showJoinDialog(agent: PairAgent, code: Int, peerName: String) {
        val d = AlertDialog.Builder(this)
            .setTitle("配对请求")
            .setMessage(
                "「$peerName」请求与本机配对。\n\n配对码\n${PairCrypto.formatCode(code)}\n\n" +
                    "核对对方屏幕上是同一串，一致再点「确认」。",
            )
            .setPositiveButton("确认") { _, _ -> agent.confirm() }
            .setNegativeButton("拒绝") { _, _ -> agent.reject() }
            .create()
        d.setOnDismissListener { if (hostAgent === agent) hostAgent = null }
        d.show()
        pairDialog = d
    }

    /** 发起方：请求已发出，把码显示出来，等对面确认。 */
    private fun pairAsInitiator(ch: PairChannel, peerNameHint: String) {
        // 自己要连过去了，就别再挂着"等别人连进来"的广播，
        // 否则两套通道同时对端说话，界面和密钥都会打架。
        stopHostChannel()

        val agent = newAgent() ?: run {
            try {
                ch.close()
            } catch (_: Exception) {
            }
            return
        }
        val d = AlertDialog.Builder(this)
            .setTitle("配对请求已发出")
            .setMessage("已连上「$peerNameHint」，正在交换密钥…")
            .setNegativeButton("取消") { _, _ -> endPair("已取消配对") }
            .create()
        d.setOnDismissListener { if (pairAgent === agent) pairAgent = null }
        d.show()
        pairDialog = d

        agent.runOnChannel(true, ch, object : PairAgent.Listener {
            override fun onWaiting() = Unit

            override fun onCode(code: Int, peerName: String, role: Byte) = post {
                d.setMessage(
                    "「$peerName」已收到配对请求。\n\n配对码\n${PairCrypto.formatCode(code)}\n\n" +
                        "核对对方屏幕上是同一串，对上之后在那台设备上点「确认」。",
                )
            }

            override fun onPaired(peerName: String) = post {
                syncActiveKey(pairStore.active())
                d.setMessage(pairedDoneText(peerName))
                d.getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                if (pairAgent === agent) pairAgent = null
                stopHostChannel()
                refresh()
            }

            override fun onRejected(reason: String) = post {
                d.setMessage("配对未完成：$reason")
                d.getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                if (pairAgent === agent) pairAgent = null
            }

            override fun onFailed(reason: String) = post {
                d.setMessage("配对失败：$reason")
                d.getButton(DialogInterface.BUTTON_NEGATIVE)?.text = "好"
                if (pairAgent === agent) pairAgent = null
            }
        })
    }

    private fun pairedDoneText(peerName: String) = buildString {
        append("已与「$peerName」配对完成。\n\n")
        append("从现在起认证用这把配对密钥，改热点口令不会影响它。")
        append("接下来去开共享通道（网络共享 / 投屏）就能按这个身份连上。")
    }

    /** 收掉"等别人连进来"的那套：停广播、关 server、撤掉被动配对的状态机。 */
    private fun stopHostChannel() {
        beaconOn = false
        hostAgent?.cancel()
        hostAgent = null
        try {
            ble.stopBeacon()
        } catch (_: Exception) {
        }
    }

    /** 本机在 Wi-Fi 上的地址；给蓝牙特征读走的现值。 */
    private fun localIpv4(): String {
        try {
            for (n in NetworkInterface.getNetworkInterfaces()) {
                val name = n.name ?: continue
                if (!n.isUp || n.isLoopback) continue
                if (!name.startsWith("wlan")) continue
                for (a in n.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        return a.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    // ---- 旧的 TCP 配对入口（手填 IP / 监听 7302）已废弃：
    // 配对必须能在"两端都还没有网络"时完成，所以整条流程搬到了蓝牙上。

    private fun newAgent(): PairAgent? {
        if (pairAgent != null) {
            toast("已有配对流程在进行")
            return null
        }
        return PairAgent(pairStore).also {
            it.deviceName = DeviceInfo.model(this)
            // 这三项随 HELLO 一起过去，对端首页右列就能显示，不用配完再单独问一遍
            it.deviceVersion = DeviceInfo.version()
            it.devicePlatform = DeviceInfo.platform()
            it.deviceKernel = DeviceInfo.kernel()
            pairAgent = it
        }
    }

    private fun endPair(msg: String) {
        pairAgent?.cancel()
        pairAgent = null
        pairDialog?.dismiss()
        pairDialog = null
        stopHostChannel()
        toast(msg)
    }

    // ------------------------------------------------------------ 设置

    private fun showSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val rg = v.findViewById<RadioGroup>(R.id.rg_role)
        val etHost = v.findViewById<EditText>(R.id.et_host)
        val etPort = v.findViewById<EditText>(R.id.et_port)

        rg.check(if (settings.isSender) R.id.rb_send else R.id.rb_recv)
        etHost.setText(settings.host)
        etPort.setText(settings.port.toString())

        AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(v)
            .setPositiveButton("保存") { _, _ ->
                settings.role = if (rg.checkedRadioButtonId == R.id.rb_recv) {
                    AppSettings.ROLE_RECV
                } else {
                    AppSettings.ROLE_SEND
                }
                settings.host = etHost.text.toString()
                etPort.text.toString().toIntOrNull()
                    ?.takeIf { it in 1..65535 }
                    ?.let { settings.port = it }
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun post(block: () -> Unit) {
        ui.post(block)
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AndroidShareHome"
        private const val REQ_CAPTURE = 1001
        private const val REQ_PERMS = 1002
        private const val REQ_VPN = 1003
        private const val REQ_BT = 1004

        /** 扫太久用户会以为卡住；6 秒够走到隔壁房间。 */
        private const val SCAN_MS = 6000L

        /** 手机侧等对端接进热点、ARP 里出现地址的上限。 */
        private const val PEER_WAIT_SEC = 25

        private val BT_PERMS = arrayOf(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_ADVERTISE,
        )

        /** 联调入口：am start --ez netAutoStart true 直接拉起网络共享，省掉人工点卡片。 */
        const val EXTRA_NET_AUTOSTART = "netAutoStart"

        /** 权限只问一次，跨 Activity 重建保留。 */
        private var permAsked = false

        /** 点了投屏但还在等对端地址：学到地址后由 refresh() 自动续上。 */
        private var pendingCast = false
    }
}
