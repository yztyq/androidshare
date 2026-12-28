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

    /** 一次只能有一个配对流程在跑：端口是独占的，两个 agent 会互相把 bind 抢掉。 */
    private var pairAgent: PairAgent? = null
    private var pairDialog: AlertDialog? = null

    /** 本端是否正在广播等人连进来（点了扫描才开，扫完就关）。 */
    private var beaconOn = false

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
            if (AppState.callText.isNotEmpty()) toast(AppState.callText) else toast("暂无通话")
        }
        findViewById<View>(R.id.card_sms).setOnClickListener {
            if (AppState.smsText.isNotEmpty()) toast(AppState.smsText) else toast("暂无短信")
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
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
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
            ui.postDelayed(this, 1000)
        }
    }

    private fun refresh() {
        val on = AppState.connected

        subTitle.text = when {
            on && AppState.peerName.isNotBlank() -> "通信共享 · 已连接${AppState.peerName}"
            on -> "通信共享 · 已连接"
            AppState.casting -> "通信共享 · 正在发送"
            AppState.receiving -> "通信共享 · 等待对方连接"
            else -> "通信共享 · 未连接"
        }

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
        val localTelephony = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val voice = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_VOICE) != 0
            )
        val sms = on && (
            if (settings.isSender) localTelephony
            else (AppState.peerCaps and CshrFrame.CAP_SMS) != 0
            )

        setFeature(
            iconCall, dotCall, subCall, voice,
            when {
                voice && AppState.callText.isNotEmpty() -> AppState.callText
                voice -> "已连接"
                on -> "对方未声明语音能力"
                else -> "需在手机侧授权"
            },
        )

        setFeature(
            iconSms, dotSms, subSms, sms,
            when {
                sms && AppState.smsText.isNotEmpty() -> AppState.smsText.take(18)
                sms -> "已连接"
                on -> "对方未声明短信能力"
                else -> "需在手机侧授权"
            },
        )

        val castOn = AppState.casting || AppState.receiving
        setFeature(
            iconCast, dotCast, subCast, castOn,
            when {
                AppState.casting -> "正在发送"
                AppState.receiving -> "正在接收"
                else -> "未连接"
            },
        )

        btnPair.text = getString(
            if (pairStore.isPaired) R.string.pair_action_paired else R.string.pair_scan,
        )

        // 广播开关：开着就写着"关闭广播"，一眼能看出来现在能不能被别人扫到
        btnBeacon.text = getString(
            when {
                pairStore.isPaired -> R.string.pair_action_paired
                beaconOn -> R.string.beacon_off
                else -> R.string.beacon_on
            },
        )
        btnBeacon.alpha = if (pairStore.isPaired) 0.5f else 1f

        // 右列填配对设备：没配对就明确写"未配对"，别留一片空白让人猜
        val paired = pairStore.isPaired
        findViewById<TextView>(R.id.peer_model).text =
            if (paired) pairStore.peerName.ifBlank { getString(R.string.peer_none) }
            else getString(R.string.peer_none)
        findViewById<TextView>(R.id.peer_version).text = if (paired) pairStore.peerVersion else "—"
        findViewById<TextView>(R.id.peer_platform).text = if (paired) pairStore.peerPlatform else "—"
        findViewById<TextView>(R.id.peer_kernel).text = if (paired) pairStore.peerKernel else "—"
    }

    private fun setFeature(
        icon: ImageView,
        dot: View,
        sub: TextView,
        on: Boolean,
        text: String,
    ) {
        icon.setBackgroundResource(if (on) R.drawable.bg_tile else R.drawable.bg_tile_off)
        icon.imageTintList =
            ColorStateList.valueOf(getColor(if (on) R.color.accent else R.color.text_sub))
        dot.setBackgroundResource(if (on) R.drawable.dot_on else R.drawable.dot_off)
        sub.text = text
        sub.setTextColor(getColor(if (on) R.color.accent else R.color.text_sub))
    }

    // ------------------------------------------------------------ 投屏卡片

    private fun onCastClick() {
        if (AppState.casting) {
            startService(ScreenCaptureService.stopIntent(this))
            AppState.casting = false
            toast("已停止发送")
            return
        }
        if (settings.isSender) requestCapture() else startReceiver()
    }

    private fun requestCapture() {
        if (settings.host.isBlank()) {
            toast("先在设置里填对方的 IP")
            showSettings()
            return
        }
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
        startService(intent)
        AppState.casting = true
        toast("开始投屏到 ${settings.host}:${settings.port}")
        Log.i(TAG, "起采集服务 → ${settings.host}:${settings.port}")
    }

    private fun startReceiver() {
        startActivity(
            Intent(this, ReceiverActivity::class.java)
                .putExtra(ReceiverActivity.EXTRA_PORT, settings.port),
        )
        AppState.receiving = true
    }

    // ------------------------------------------------------------ 网络共享

    /**
     * 网络共享是平板借手机的数据出去。它必须排在链路之后：
     * 隧道里所有帧都要走那条已经连上的 CSHR 连接，没连上就开隧道只是白建一个 tun。
     */
    private fun onNetClick() {
        if (AppState.netSharing) {
            stopService(Intent(this, SoftApHostService::class.java))
            stopService(Intent(this, SoftApClient::class.java))
            stopService(Intent(this, P2pHostService::class.java))
            stopService(Intent(this, P2pClient::class.java))
            AppState.netSharing = false
            toast("网络共享已关闭")
            return
        }
        // 软 AP 本身就是系统级能力，不依赖 CSHR 链路
        val sender = AppSettings(this).isSender
        val svc = if (sender) SoftApHostService::class.java else SoftApClient::class.java
        startForegroundService(Intent(this, svc))
        AppState.netSharing = true
        toast(if (sender) "热点已开启（本机当网关）" else "正在接入手机热点")
        Log.i(TAG, "起网络共享服务：${svc.simpleName}")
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
    private fun onPairClick() {
        if (pairStore.isPaired) showPairedInfo() else startScan()
    }

    private fun showPairedInfo() {
        val name = pairStore.peerName.ifBlank { "对端设备" }
        val at = pairStore.pairedAt().let {
            if (it <= 0) "" else java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
                .format(java.util.Date(it))
        }
        AlertDialog.Builder(this)
            .setTitle("已配对")
            .setMessage("已与「$name」配对${if (at.isNotEmpty()) "\n配对时间：$at" else ""}\n\n配对密钥用于链路认证，改热点口令不会影响它。")
            .setPositiveButton("重新配对") { _, _ -> startScan() }
            .setNeutralButton("解除配对") { _, _ ->
                pairStore.clear()
                Pairing.usePairKey(null)
                toast("已解除配对，认证回到口令派生")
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
        if (pairStore.isPaired) {
            showPairedInfo()
            return
        }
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
                        Pairing.usePairKey(pairStore.pairKey())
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
                Pairing.usePairKey(pairStore.pairKey())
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

        private val BT_PERMS = arrayOf(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.BLUETOOTH_ADVERTISE,
        )

        /** 联调入口：am start --ez netAutoStart true 直接拉起网络共享，省掉人工点卡片。 */
        const val EXTRA_NET_AUTOSTART = "netAutoStart"

        /** 权限只问一次，跨 Activity 重建保留。 */
        private var permAsked = false
    }
}
