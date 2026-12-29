package com.androidshare.capture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import com.androidshare.share.ShareMsg
import com.androidshare.transport.CshrFrame
import java.util.concurrent.Executor

/**
 * 手机侧的通信共享：读本机通话 / 短信 / SIM 状态推给平板，并执行平板发来的操作。
 *
 * 全部走公开 API，不需要 root，也不碰 HAL。代价是它只能"转述"手机的状态，
 * 平板那边不是真的插了张 SIM 卡 —— 平板上系统拨号器不会认这路通话，接打电话
 * 都得在安卓互联自己的界面里完成。这是 app 层路线绕不开的边界。
 *
 * 另一个边界：这台手机是单卡（`product:CN_P875A02`），双卡槽的遍历代码写了但
 * 没有真机验证，`slot` 字段目前恒为 0。
 */
class PhoneTelephony private constructor(
    private var ctx: Context,
    private var sink: (Int, ByteArray) -> Boolean,
    private var log: (String) -> Unit = { Log.i(TAG, it) },
) {

    private val main = Handler(Looper.getMainLooper())
    private val tm: TelephonyManager? = ctx.getSystemService(TelephonyManager::class.java)

    @Suppress("DEPRECATION")
    private var legacy: PhoneStateListener? = null
    private var modern: TelephonyCallback? = null
    private var smsObserver: ContentObserver? = null

    /** 已经推送过的最大短信 id，避免重复推。启动时先对齐到当前最大值。 */
    private var lastSmsId = 0L

    /** 通话开始时刻，用来算时长。0 表示当前不在通话。 */
    private var callStartedAt = 0L
    private var lastCallState = ShareMsg.CALL_IDLE

    private var running = false

    /**
     * 每 20 秒补推一次信号。
     *
     * 只靠"信号变化回调 + 新连接 pushAll"不够稳：平板重连时手机侧的 pushAll 往往
     * 早于会话真正可用，帧被丢掉，平板的状态栏那格 AL-sim 就一直空着（实测好几次）。
     * 有了这个心跳，平板最迟 20 秒内一定能拿到格数。
     */
    private val signalTicker = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { pushSignal() }
            main.postDelayed(this, 20_000)
        }
    }

    // ------------------------------------------------------------ 生命周期

    fun start() {
        if (running) return
        running = true

        pushSim()
        lastSmsId = maxSmsId()
        log("短信基线 id=$lastSmsId")

        // 通话监听在进程内只注册这一次，之后一直挂着（见 stop 里的说明）。
        if (modern == null && legacy == null) watchCallState()
        watchSms()
        main.removeCallbacks(signalTicker)
        main.postDelayed(signalTicker, 3_000)
        log("通信共享已启动")
    }

    /**
     * 对端刚连上时主动推一遍 SIM 与信号。
     *
     * 通道是后于本服务建起来的，启动那一次 push 发出去的时候还没人接，
     * 所以每次新连接进来都要补推，否则对端界面一直是空的。
     */
    fun pushAll() {
        if (!running) return
        pushSim()
        pushSignal()
    }

    fun stop() {
        if (!running) return
        running = false

        // 通话状态回调故意不注销：它是进程内唯一的一份，注销了下次还得再注册，
        // 反复建链/断链就会把注册次数堆上去，最后撞满 TelephonyRegistry 的上限
        // 把进程打死。留着它，进程结束由系统回收。

        smsObserver?.let { runCatching { ctx.contentResolver.unregisterContentObserver(it) } }
        smsObserver = null
        main.removeCallbacks(signalTicker)

        log("通信共享已停止")
    }

    // ------------------------------------------------------------ 权限

    private fun has(p: String) =
        ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------ SIM / 信号

    private fun signalLevel(): Int {
        val t = tm ?: return 0
        // signalStrength 可能为 null（无 SIM 或刚开机没注册），level 取值 0..4
        return runCatching { t.signalStrength?.level ?: 0 }.getOrDefault(0)
    }

    private fun pushSim() {
        val t = tm ?: return
        if (!has(Manifest.permission.READ_PHONE_STATE)) {
            log("没有 READ_PHONE_STATE，SIM 状态读不到")
            return
        }
        // 卡身份（ICCID/IMSI/MCC/MNC）普通 API 读不到，只能走 root；拿不到就用空串
        val card = rootSimInfo()
        val carrier = runCatching { t.simOperatorName.ifBlank { t.networkOperatorName } }
            .getOrDefault("")
            .ifBlank { card?.carrier ?: "" }
        // line1Number 要 READ_PHONE_NUMBERS 或 READ_SMS；读不到就算了，不是致命项
        val number = runCatching { t.line1Number ?: "" }.getOrDefault("")
            .ifBlank { card?.number ?: "" }
        val v = ShareMsg.SimState(
            slot = card?.slot ?: 0,
            simState = runCatching { t.simState }.getOrDefault(0),
            signalLevel = signalLevel(),
            carrier = carrier ?: "",
            number = number,
            iccid = card?.iccid ?: "",
            imsi = card?.imsi ?: "",
            mcc = card?.mcc ?: "",
            mnc = card?.mnc ?: "",
        )
        emit(CshrFrame.RIL_IND, ShareMsg.encodeSim(v))
        // 号码 / 卡号一律打码：这里是日志，不是仓库，但仍不该出现明文
        log("SIM：state=${v.simState} 运营商=${v.carrier} 号=${mask(v.number)}" +
                " iccid=${mask(v.iccid)} imsi=${mask(v.imsi)}" +
                " plmn=${v.mcc}${v.mnc} 信号=${v.signalLevel}")
    }

    /** 卡身份在日志里只露头，够判断"有没有读到"即可。 */
    private fun mask(s: String): String =
        if (s.isBlank()) "(无)" else s.take(2) + "****"

    /**
     * 从 telephony provider 的 siminfo 表读当前卡的 ICCID / IMSI / MCC / MNC / 号码。
     *
     * 为什么必须 root：Android 10 起 `getSimSerialNumber()` / `getSubscriberId()`
     * 对普通应用直接返回空，只有特权或 root 能拿到。OPPO 虚拟 modem 注册虚拟卡
     * 要的正是这几项，所以这一步绕不开。
     *
     * 多行里只认真正在槽上的那条：没有实体槽的历史残留 `sim_id` / `port_index`
     * 都是 -1，不能拿来当当前卡。
     */
    private fun rootSimInfo(): SimCard? {
        val out = runCatching {
            val p = ProcessBuilder("su", "-c",
                "content query --uri content://telephony/siminfo")
                .redirectErrorStream(true)
                .start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            text
        }.getOrElse {
            log("读 siminfo 失败：$it")
            return null
        }
        if (!out.contains("Row:")) {
            log("读 siminfo 无结果（可能没给 su 授权）")
            return null
        }

        fun parse(line: String): Map<String, String> =
            line.substringAfter("Row:").trim()
                .split(", ")
                .mapNotNull { kv ->
                    val i = kv.indexOf('=')
                    if (i <= 0) null else kv.substring(0, i).trim() to kv.substring(i + 1).trim()
                }
                .toMap()

        val rows = out.lineSequence()
            .filter { it.startsWith("Row:") }
            .map(::parse)
            .toList()
        val cur = rows.firstOrNull { (it["sim_id"]?.toIntOrNull() ?: -1) >= 0 }
            ?: rows.firstOrNull { (it["port_index"]?.toIntOrNull() ?: -1) >= 0 }
            ?: return null
        return SimCard(
            slot = (cur["port_index"]?.toIntOrNull() ?: 0).coerceAtLeast(0),
            iccid = cur["icc_id"] ?: "",
            imsi = cur["imsi"] ?: "",
            mcc = cur["mcc_string"] ?: "",
            mnc = cur["mnc_string"] ?: "",
            number = cur["number"] ?: "",
            // "没有服务"是 provider 给的占位，不能当运营商名
            carrier = cur["carrier_name"].orEmpty()
                .takeIf { it.isNotBlank() && it != "没有服务" }
                ?: cur["display_name"].orEmpty(),
        )
    }

    /** root 读出来的一张卡。 */
    private data class SimCard(
        val slot: Int,
        val iccid: String,
        val imsi: String,
        val mcc: String,
        val mnc: String,
        val number: String,
        val carrier: String,
    )

    private fun pushSignal() {
        val level = signalLevel()
        val dbm = runCatching { tm?.signalStrength?.cellSignalStrengths?.firstOrNull()?.dbm }
            .getOrNull() ?: 0
        emit(CshrFrame.RIL_IND, ShareMsg.encodeSignal(ShareMsg.Signal(0, level, dbm)))
    }

    // ------------------------------------------------------------ 通话状态

    @Suppress("DEPRECATION")
    private fun watchCallState() {
        val t = tm ?: return

        // 注册失败不该拖死进程：撞上 TelephonyRegistry 的监听器上限时，
        // 抛的是 IllegalStateException，只记一笔继续跑，别把链路一起带走。
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                // 31+ 只能拿到三态，号码得自己去 CallLog 里捞
                val exec = Executor { r -> main.post(r) }
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = onCallState(state, null)
                }
                t.registerTelephonyCallback(exec, cb)
                modern = cb
            } else {
                // 无参构造是 API 1 就有的，带 Executor 的构造要 31+，这里只能用它
                val l = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) =
                        onCallState(state, phoneNumber)

                    override fun onSignalStrengthsChanged(s: android.telephony.SignalStrength) =
                        pushSignal()
                }
                t.listen(
                    l,
                    PhoneStateListener.LISTEN_CALL_STATE or PhoneStateListener.LISTEN_SIGNAL_STRENGTHS,
                )
                legacy = l
            }
        }.onFailure { log("注册通话状态监听失败：${it.message}") }
    }

    private fun onCallState(state: Int, numberHint: String?) {
        val mapped = when (state) {
            TelephonyManager.CALL_STATE_RINGING -> ShareMsg.CALL_RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> ShareMsg.CALL_OFFHOOK
            else -> ShareMsg.CALL_IDLE
        }

        if (mapped == lastCallState) {
            // 状态没变就只刷新一下通话时长，别让平板上的计时器停住
            if (mapped == ShareMsg.CALL_OFFHOOK && callStartedAt > 0) {
                pushCall(mapped, currentPeer().orEmpty())
            }
            return
        }

        val peer = if (mapped == ShareMsg.CALL_RINGING) resolveIncoming() else currentPeer()

        when (mapped) {
            ShareMsg.CALL_RINGING -> { callStartedAt = 0 }
            ShareMsg.CALL_OFFHOOK -> { if (callStartedAt == 0L) callStartedAt = System.currentTimeMillis() }
            else -> { callStartedAt = 0 }
        }

        lastCallState = mapped
        pushCall(mapped, peer ?: numberHint.orEmpty())
        pushSignal()
    }

    private fun pushCall(state: Int, peer: String) {
        val dur = if (callStartedAt > 0) System.currentTimeMillis() - callStartedAt else 0
        val (num, name) = splitPeer(peer)
        val v = ShareMsg.CallState(state, 0, dur, num, name)
        emit(CshrFrame.RIL_IND, ShareMsg.encodeCall(v))
        log("通话：state=$state 对方=${if (num.isBlank()) "(未知)" else num} 时长=${dur / 1000}s")
    }

    /** 当前通话对象，用来在 OFFHOOK 后仍然显示号码。 */
    private var peerDuringCall: String = ""

    private fun currentPeer(): String? = peerDuringCall.ifBlank { null }

    /** 来电号码 31+ 拿不到，从 CallLog 里捞最近 60 秒内的一条来电。 */
    private fun resolveIncoming(): String? {
        if (!has(Manifest.permission.READ_CALL_LOG)) {
            log("没有 READ_CALL_LOG，来电号码只能显示未知")
            return null
        }
        return runCatching {
            val since = System.currentTimeMillis() - 60_000
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE),
                "${CallLog.Calls.DATE} >= ?",
                arrayOf(since.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0) ?: ""
                    val name = c.getString(1) ?: ""
                    peerDuringCall = if (name.isNotBlank()) "$n|$name" else n
                    peerDuringCall
                } else null
            }
        }.getOrNull()
    }

    private fun splitPeer(peer: String): Pair<String, String> {
        val i = peer.indexOf('|')
        return if (i > 0) peer.substring(0, i) to peer.substring(i + 1) else peer to ""
    }

    // ------------------------------------------------------------ 短信

    private fun maxSmsId(): Long = runCatching {
        if (!has(Manifest.permission.READ_SMS)) return 0L
        ctx.contentResolver.query(
            Uri.parse("content://sms/inbox"),
            arrayOf("_id"),
            null, null,
            "_id DESC",
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
    }.getOrDefault(0L)

    private fun watchSms() {
        if (smsObserver != null) return
        if (!has(Manifest.permission.READ_SMS)) {
            log("没有 READ_SMS，短信共享不可用")
            return
        }
        val o = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean, uri: Uri?) = pollSms()
        }
        // 监听整个 sms 表：新到的短信会先落 inbox 再更新序号，只盯 inbox 会漏掉
        ctx.contentResolver.registerContentObserver(Uri.parse("content://sms/"), true, o)
        smsObserver = o
        log("短信监听已注册")
    }

    private fun pollSms() {
        if (!has(Manifest.permission.READ_SMS)) return
        val cr = ctx.contentResolver
        val rows = mutableListOf<ShareMsg.SmsItem>()
        runCatching {
            cr.query(
                Uri.parse("content://sms/inbox"),
                arrayOf("_id", "address", "body", "date"),
                "_id > ?",
                arrayOf(lastSmsId.toString()),
                "_id ASC",
            )?.use { c ->
                while (c.moveToNext() && rows.size < 20) {
                    rows += ShareMsg.SmsItem(
                        id = c.getLong(0),
                        tsMillis = c.getLong(3),
                        slot = 0,
                        address = c.getString(1) ?: "",
                        body = c.getString(2) ?: "",
                    )
                }
            }
        }.onFailure { log("读短信失败：$it") }

        for (v in rows) {
            emit(CshrFrame.RIL_IND, ShareMsg.encodeSms(v))
            lastSmsId = maxOf(lastSmsId, v.id)
            log("短信 #${v.id} 来自 ${v.address}：${v.body.take(30)}")
        }
    }

    // ------------------------------------------------------------ 平板发来的请求

    fun onRequest(payload: ByteArray) {
        when (ShareMsg.opOf(payload)) {
            ShareMsg.OP_DIAL -> {
                val v = runCatching { ShareMsg.decodeDial(payload) }.getOrNull() ?: return
                reply(v.reqId, ShareMsg.OP_DIAL, doDial(v.number))
            }
            ShareMsg.OP_HANGUP -> {
                val v = runCatching { ShareMsg.decodeHangup(payload) }.getOrNull() ?: return
                reply(v.reqId, ShareMsg.OP_HANGUP, doHangup())
            }
            ShareMsg.OP_ANSWER -> {
                val v = runCatching { ShareMsg.decodeAnswer(payload) }.getOrNull() ?: return
                reply(v.reqId, ShareMsg.OP_ANSWER, doAnswer())
            }
            ShareMsg.OP_SMS_SEND -> {
                val v = runCatching { ShareMsg.decodeSmsSend(payload) }.getOrNull() ?: return
                reply(v.reqId, ShareMsg.OP_SMS_SEND, doSendSms(v.number, v.body))
            }
            ShareMsg.OP_SYNC -> {
                val v = runCatching { ShareMsg.decodeSync(payload) }.getOrNull() ?: return
                pushSim()
                pushSignal()
                pushCall(lastCallState, currentPeer().orEmpty())
                pollSms()
                reply(v.reqId, ShareMsg.OP_SYNC, null)
            }
            else -> log("不认识的请求 op=0x${ShareMsg.opOf(payload).toString(16)}")
        }
    }

    private fun reply(reqId: Int, reqOp: Int, err: String?) {
        emit(
            CshrFrame.RIL_RESP,
            ShareMsg.encodeResult(ShareMsg.Result(reqId, reqOp, err == null, err ?: "")),
        )
        if (err != null) log("请求 0x${reqOp.toString(16)} 失败：$err")
    }

    private fun doDial(number: String): String? {
        if (number.isBlank()) return "号码为空"
        if (!has(Manifest.permission.CALL_PHONE)) return "缺少 CALL_PHONE 权限"
        return runCatching {
            // ACTION_CALL 会直接拨出去，不走系统拨号盘；号码必须 encode，否则 * # 会截断
            ctx.startActivity(
                Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            log("拨号 $number")
            null
        }.getOrElse { "拨号失败：$it" }
    }

    private fun doHangup(): String? {
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) return "缺少 ANSWER_PHONE_CALLS 权限"
        val tc = ctx.getSystemService(TelecomManager::class.java) ?: return "拿不到 TelecomManager"
        if (!runCatching { tc.isInCall }.getOrDefault(false)) return "当前没有通话"
        return runCatching {
            if (!tc.endCall()) "系统拒绝挂断" else { log("挂断"); null }
        }.getOrElse { "挂断失败：$it" }
    }

    private fun doAnswer(): String? {
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) return "缺少 ANSWER_PHONE_CALLS 权限"
        val tc = ctx.getSystemService(TelecomManager::class.java) ?: return "拿不到 TelecomManager"
        return runCatching {
            tc.acceptRingingCall()
            log("接听")
            null
        }.getOrElse { "接听失败：$it" }
    }

    @Suppress("DEPRECATION")
    private fun doSendSms(number: String, body: String): String? {
        if (number.isBlank()) return "号码为空"
        if (body.isBlank()) return "内容为空"
        if (!has(Manifest.permission.SEND_SMS)) return "缺少 SEND_SMS 权限"
        val sm = if (Build.VERSION.SDK_INT >= 31) {
            ctx.getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        } ?: return "拿不到 SmsManager"

        return runCatching {
            val parts = sm.divideMessage(body)
            if (parts.size > 1) {
                sm.sendMultipartTextMessage(number, null, parts, null, null)
            } else {
                sm.sendTextMessage(number, null, body, null, null)
            }
            log("发短信给 $number（${parts.size} 段）：${body.take(30)}")
            null
        }.getOrElse { "发短信失败：$it" }
    }

    // ------------------------------------------------------------ 出口

    private fun emit(type: Int, payload: ByteArray) {
        if (!sink(type, payload)) log("发送失败（链路未连？）type=0x${type.toString(16)}")
    }

    companion object {
        private const val TAG = "AndroidShareTel"

        @Volatile
        private var instance: PhoneTelephony? = null

        /**
         * 进程内只留一个实例。
         *
         * TelephonyRegistry 对单个 pid 能挂的监听器数量有硬上限，超了直接抛
         * IllegalStateException 把整个进程打死（`has exceeded the number of
         * permissible registered listeners`）。而 LinkService 与
         * LinkServerService 每次建链都会要一份 PhoneTelephony——用普通构造的话，
         * 旧实例的 callback 一直挂着不释放，来回连几次就撞上限：这正是"建立连接
         * 时卡住、手机端崩掉"的根源。
         *
         * 连接会重来，sink 也就跟着换，所以每次取用时把 sink/log 刷成最新的。
         */
        fun get(
            ctx: Context,
            sink: (Int, ByteArray) -> Boolean,
            log: (String) -> Unit = { Log.i(TAG, it) },
        ): PhoneTelephony = synchronized(this) {
            val cur = instance
            if (cur != null) {
                cur.sink = sink
                cur.log = log
                cur
            } else {
                PhoneTelephony(ctx.applicationContext, sink, log).also { instance = it }
            }
        }

        /** 通信共享要用到的全部运行时权限，CaptureActivity 申请时直接用这个数组。 */
        val PERMISSIONS = arrayOf(
            Manifest.permission.READ_PHONE_STATE,     // SIM 状态、信号
            Manifest.permission.READ_PHONE_NUMBERS,   // 本机号码
            Manifest.permission.READ_CALL_LOG,        // 来电号码与联系人名
            Manifest.permission.READ_SMS,             // 读短信
            Manifest.permission.RECEIVE_SMS,          // 短信到达通知
            Manifest.permission.SEND_SMS,             // 代发短信
            Manifest.permission.CALL_PHONE,           // 拨号
            Manifest.permission.ANSWER_PHONE_CALLS,   // 接听、挂断
        )
    }
}
