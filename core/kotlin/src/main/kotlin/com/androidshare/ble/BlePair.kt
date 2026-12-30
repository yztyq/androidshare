package com.androidshare.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.androidshare.pair.PacketAssembler
import com.androidshare.pair.PairChannel
import java.util.UUID

/**
 * 蓝牙配对发现。
 *
 * ## 为什么用蓝牙而不是手填 IP
 *
 * 手填 IP 要求两边先在同一张网里，还得自己去系统设置里翻地址——这是把工具的
 * 安装成本转嫁给用户。蓝牙不需要任何网络前提：两台设备互相看得见，就能开始配对。
 *
 * ## 蓝牙在这里只做两件事
 *
 *   1. **发现**：广播一个自定义 Service UUID，扫描端按该 UUID 过滤，
 *      列表里就只会出现装了本 App 的设备，不会混进耳机和手环。
 *   2. **交换 IP**：连上 GATT 后读三个短特征（id / 名字 / 本机 Wi-Fi IP）。
 *      拿到 IP 之后，配对握手仍旧走已经验证过的 7302 短连接。
 *
 * 也就是：蓝牙负责"找到并认出对方"，TCP 负责"验密钥"，画面与数据仍走 Wi-Fi。
 * BLE 吞吐只有几十 KB/s，本来也承载不了画面。
 *
 * ## 为什么特征值都压在 20 字节以内
 *
 * 默认 MTU 是 23，payload 只有 20 字节。不协商 MTU 就能一次读完，少一层分片，
 * 也就少一类"读了一半"的故障。
 */
object BleUuids {
    /** "ASHA" + "RE" 拼出来的自定义 128 位 UUID。 */
    val SERVICE: UUID = UUID.fromString("41534841-5245-0001-8000-00805f9b34fb")
    val CHAR_IP: UUID = UUID.fromString("41534841-5245-0002-8000-00805f9b34fb")
    val CHAR_ID: UUID = UUID.fromString("41534841-5245-0003-8000-00805f9b34fb")
    val CHAR_NAME: UUID = UUID.fromString("41534841-5245-0004-8000-00805f9b34fb")

    /**
     * 配对握手的双向通道：REQ 由扫描方写入（主机听），RSP 由主机 notify 回。
     *
     * 为什么不复用上面的只读特征：配对要的是双向字节流，读特征只能主机被动应答，
     * 表达不了"确认"这种对端主动发起的动作。
     */
    val CHAR_REQ: UUID = UUID.fromString("41534841-5245-0005-8000-00805f9b34fb")
    val CHAR_RSP: UUID = UUID.fromString("41534841-5245-0006-8000-00805f9b34fb")

    /** 订阅通知的标准描述符，不写它收不到 notify。 */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

/** 扫描到的一台候选设备。 */
data class BlePeer(
    val device: BluetoothDevice,
    val name: String,
    val rssi: Int,
)

/** 连上之后读到的身份。ip 可能为空——对方还没连上任何 Wi-Fi。 */
data class BleIdentity(
    val ip: String,
    val id: String,
    val name: String,
)

@SuppressLint("MissingPermission")
class BlePair(private val ctx: Context) {

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter

    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false

    /** 每次被读时现取，省得反复 setValue 还要同步。 */
    @Volatile var ipProvider: () -> String = { "" }
    @Volatile var idProvider: () -> String = { "" }
    @Volatile var nameProvider: () -> String = { "" }

    /**
     * 掉到文件日志的出口，由 app 层注入（FileLog）。
     *
     * 红魔那台 `logcat --pid` 对这个进程一行都不给，蓝牙这一路出问题时
     * 只能靠"发过去了但对方没反应"这种描述猜；所以配对/广播/连接状态
     * 全部走这个出口落到 as.log，出事就能直接看是哪一步断的。
     */
    @Volatile var logSink: ((String) -> Unit)? = null

    private fun note(msg: String) {
        try {
            logSink?.invoke(msg)
        } catch (_: Exception) {
        }
    }

    fun isEnabled(): Boolean = try {
        adapter?.isEnabled == true
    } catch (_: Exception) {
        false
    }

    fun deviceName(): String = try {
        adapter?.name ?: ""
    } catch (_: Exception) {
        ""
    }

    // ------------------------------------------------------------ 广播 + GATT

    fun startBeacon(): Boolean {
        val a = adapter ?: run {
            note("起广播失败：拿不到 BluetoothAdapter")
            return false
        }
        if (!a.isEnabled) {
            Log.w(TAG, "蓝牙没开，配对扫描不可用")
            note("起广播失败：蓝牙没开")
            return false
        }
        if (server != null) {
            // 坑：server 非空不代表广播还在发。对端连过、系统抢占广播、或某次 stopBeacon
            // 之后 advertising 已被置 false，而 server 仍留着；原来这里直接 return true，
            // 表现就是"点开启广播什么也没干"，对端扫描 0 台、永远建不上连。
            note("GATT server 已在，检查广播：advertising=$advertising")
            if (!advertising) startAdvertise()
            return true
        }

        val srv = try {
            manager?.openGattServer(ctx, serverCallback)
        } catch (e: Exception) {
            Log.w(TAG, "开 GATT server 失败：${e.message}")
            note("开 GATT server 异常：${e.javaClass.simpleName} ${e.message}")
            null
        } ?: run {
            note("开 GATT server 返回 null")
            return false
        }

        val service = BluetoothGattService(BleUuids.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(newChar(BleUuids.CHAR_IP))
        service.addCharacteristic(newChar(BleUuids.CHAR_ID))
        service.addCharacteristic(newChar(BleUuids.CHAR_NAME))
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                BleUuids.CHAR_REQ,
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            ),
        )
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                BleUuids.CHAR_RSP,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        BleUuids.CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    ),
                )
            },
        )
        val added = srv.addService(service)
        server = srv
        startAdvertise()
        Log.i(TAG, "配对广播已开，service=${BleUuids.SERVICE}")
        note("配对广播已开 service=${BleUuids.SERVICE} addService=$added")
        return true
    }

    fun stopBeacon() {
        try {
            if (advertising) advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        advertising = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        // 通道对象一起摘：server 都关了，留着这两条 link 只会让 route() 把包投进
        // 一个再也不会有人读的队列里（现象是"对方发了、本机毫无反应"）。
        hostLink = null
        consentLink = null
        lastPeer = null
    }

    private fun newChar(uuid: UUID): BluetoothGattCharacteristic =
        BluetoothGattCharacteristic(
            uuid,
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply { value = ByteArray(0) }

    private fun startAdvertise() {
        val adv = try {
            adapter?.bluetoothLeAdvertiser
        } catch (_: Exception) {
            null
        } ?: run {
            Log.w(TAG, "这台设备不支持 BLE 广播")
            note("这台设备没有 BLE advertiser，广播起不来")
            return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(BleUuids.SERVICE))
            .setIncludeDeviceName(false)   // 名字走 GATT 读，广播包留给 UUID
            .build()
        // 名字塞进 scan response：主包留给 UUID，名字再长也不会把主包挤爆
        val resp = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        try {
            if (advWithName) {
                adv.startAdvertising(settings, data, resp, advertiseCallback)
            } else {
                adv.startAdvertising(settings, data, advertiseCallback)
            }
        } catch (e: Exception) {
            Log.w(TAG, "起广播失败：${e.message}")
            note("startAdvertising 异常：${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 名字放不进广播包时（超 31 字节）自动退到不带名字，只靠 UUID 被发现。 */
    private var advWithName = true

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            Log.i(TAG, "广播已生效")
            note("广播已生效 withName=$advWithName")
        }

        override fun onStartFailure(errorCode: Int) {
            // 3 = ALREADY_STARTED：前面那次广播其实还在发，是正常状态，不能当成失败
            // 把 advertising 打成 false，否则下一次调用又会重复去启一遍。
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) {
                advertising = true
                Log.i(TAG, "广播已在发（重复启动）")
                note("广播已在发（重复启动）")
                return
            }
            advertising = false
            Log.w(TAG, "广播失败 code=$errorCode")
            note("广播失败 code=$errorCode withName=$advWithName")
            // 1 = DATA_TOO_LARGE：多半是设备名太长，去掉名字重来一次
            if (advWithName && errorCode == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE) {
                advWithName = false
                startAdvertise()
            }
        }
    }

    // ------------------------------------------------------------ 配对通道

    /** 主机端的配对通道；对端往 CHAR_REQ 写东西时由 serverCallback 交给它。 */
    @Volatile private var hostLink: BleLink? = null

    /**
     * 主机端的**授权待命**通道。和 [hostLink] 必须分开存。
     *
     * 原来两者共用一个 `hostLink` 槽，实测后果很硬：用户点一下「开启广播」（走配对通道
     * [openHostChannel]，会新建一条 link 覆盖 `hostLink`），授权待命那条 link 就被顶掉，
     * 对端发来的 CONSENT_REQ 入的是新 link 的队列，而 [com.androidshare.home.ConsentRunner]
     * 的读线程还阻塞在旧 link 上——于是"发过去了、对方永远没反应"。
     */
    @Volatile private var consentLink: BleLink? = null

    /** 主机侧统一拼包再按 type 分派：配对报文 0x01-0x04 归配对通道，0x21-0x23 归授权通道。 */
    private val router = PacketAssembler()

    /** 最近一次写进来的对端；notify 回写要用它，不能再看 hostLink（可能为空）。 */
    @Volatile private var lastPeer: BluetoothDevice? = null

    @Volatile private var lastMtu: Int = 23

    /** notify 是异步的，onNotificationSent 才表示发出去，用它给连发节流。 */
    @Volatile private var notifyGate: java.util.concurrent.CountDownLatch? = null

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            Log.i(TAG, "server 侧连接：status=$status newState=$newState dev=${device?.address}")
            if (newState == BluetoothProfile.STATE_CONNECTED) lastPeer = device
            if (newState == BluetoothProfile.STATE_DISCONNECTED && lastPeer?.address == device?.address) lastPeer = null
            note("server 连接事件 status=$status newState=$newState dev=${device?.address} link=${hostLink != null}")
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic?,
        ) {
            val uuid = characteristic?.uuid ?: return
            val bytes = when (uuid) {
                BleUuids.CHAR_IP -> fit(ipProvider(), 20)
                BleUuids.CHAR_ID -> fit(idProvider(), 18)
                BleUuids.CHAR_NAME -> fit(nameProvider(), 20)
                else -> return
            }
            val body = if (offset >= bytes.size) ByteArray(0) else bytes.copyOfRange(offset, bytes.size)
            try {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, body)
            } catch (e: Exception) {
                Log.w(TAG, "回读响应失败：${e.message}")
            }
        }
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val uuid = characteristic?.uuid ?: return
            if (uuid != BleUuids.CHAR_REQ) {
                note("写请求落到非 REQ 特征：$uuid")
                return
            }
            val body = value ?: ByteArray(0)
            Log.i(TAG, "收到写请求 ${body.size}B resp=$responseNeeded")
            val h = hostLink
            note(
                "收到写请求 ${body.size}B resp=$responseNeeded " +
                    "hostLink=${h?.let { System.identityHashCode(it) }} " +
                    "consentLink=${consentLink?.let { System.identityHashCode(it) }}",
            )
            if (body.isNotEmpty()) {
                if (device != null) lastPeer = device
                for (p in router.feed(body)) route(device, p)
            }
            if (responseNeeded) {
                try {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                } catch (_: Exception) {
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
            notifyGate?.countDown()
        }

        /**
         * 对端协商上来的 MTU。
         *
         * 以前这里没实现，[lastMtu] 永远停在默认 23——于是主机侧回包永远按 20 字节
         * 一片发。一个 205B 的 HELLO/ACCEPT 要切 11 片、每片等一次 onNotificationSent，
         * 配对握手光"发"就要好几秒。
         */
        override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) {
            lastMtu = mtu.coerceAtLeast(23)
            hostLink?.mtu = lastMtu
            consentLink?.mtu = lastMtu
            note("MTU 协商 → $mtu")
        }

        /**
         * 对端写 CCCD 订阅 notify，必须回响应。
         *
         * 这一笔不回，客户端的 GATT 队列会一直挂着这个未完成的操作，
         * 之后它发什么 writeCharacteristic 都直接返回 false——整条配对通道像死了一样。
         */
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice?,
            requestId: Int,
            descriptor: BluetoothGattDescriptor?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            Log.i(TAG, "descriptor 写：${descriptor?.uuid} ${value?.size ?: 0}B resp=$responseNeeded")
            note("descriptor 写 ${descriptor?.uuid} resp=$responseNeeded")
            if (responseNeeded) {
                try {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                } catch (e: Exception) {
                    Log.w(TAG, "descriptor 响应失败：${e.message}")
                }
            }
        }
    }

    /**
     * 主机侧收到整包后的分派。
     *
     * 依据是 `PairWire` 帧头里的 type：配对流程只用 0x01-0x04，授权流程只用 0x21-0x23，
     * 两者没有交集，所以可以按 type 精确路由，不必靠"哪个通道最后建立"这种时序猜测。
     */
    private fun route(device: BluetoothDevice?, p: Pair<Int, ByteArray>) {
        // 按**区间**判断，不要逐个枚举 0x21/0x22/0x23。
        // 真机踩过：PKT_PUSH(0x25)、PKT_BYE(0x26) 加上来之后这里没跟着补，断开通知
        // 就被当成配对包 routing 到 hostLink(=null)，日志一句"配对通道没开，丢弃"，
        // 对端根本不知道要关热点。授权类报文是 0x21 起的一段，整段归它。
        val isConsent = p.first in ConsentWire.PKT_REQ..0x3F
        val l = if (isConsent) consentLink else hostLink
        if (l == null) {
            note("包 type=${p.first} ${p.second.size}B 到了，但${if (isConsent) "授权" else "配对"}通道没开，丢弃")
            return
        }
        if (l.peer == null && device != null) l.peer = device
        lastMtu = l.mtu
        l.offerPacket(p)
        note("路由 type=${p.first} ${p.second.size}B → ${if (isConsent) "授权" else "配对"}通道")
    }

    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private val found = LinkedHashMap<String, BlePeer>()

    fun isScanning(): Boolean = scanCallback != null

    /**
     * 扫 [durationMs] 毫秒；每发现一台回调一次，到点回调完成。
     * 回调在 BLE 的 binder 线程上，UI 层自己 post 回主线程。
     */
    fun scan(
        durationMs: Long = 8000,
        onUpdate: (List<BlePeer>) -> Unit,
        onDone: (List<BlePeer>) -> Unit,
    ) {
        stopScan()
        found.clear()
        val a = adapter
        if (a == null || !a.isEnabled) {
            onDone(emptyList())
            return
        }
        val sc = try {
            a.bluetoothLeScanner
        } catch (_: Exception) {
            null
        } ?: run {
            onDone(emptyList())
            return
        }
        scanner = sc

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val r = result ?: return
                val d = r.device ?: return
                val addr = d.address ?: return
                val nm = r.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                    ?: runCatching { d.name?.takeIf { it.isNotBlank() } }.getOrNull()
                    ?: found[addr]?.name
                    // 名字读不到时给个能区分的东西，别一排都是"未命名设备"
                    ?: "设备 ${addr.takeLast(5)}"
                found[addr] = BlePeer(d, nm, r.rssi)
                onUpdate(found.values.sortedByDescending { it.rssi })
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "扫描失败 code=$errorCode")
                note("扫描失败 code=$errorCode")
                scanCallback = null
                onDone(found.values.sortedByDescending { it.rssi })
            }
        }
        scanCallback = cb

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleUuids.SERVICE))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            sc.startScan(listOf(filter), settings, cb)
            Log.i(TAG, "开始扫描 ${durationMs}ms")
            note("开始扫描 ${durationMs}ms")
        } catch (e: Exception) {
            Log.w(TAG, "起扫描失败：${e.message}")
            note("起扫描异常：${e.javaClass.simpleName} ${e.message}")
            scanCallback = null
            onDone(emptyList())
            return
        }

        // 到点就停，别让扫描一直占着射频
        HANDLER.postDelayed({
            if (scanCallback === cb) {
                stopScan()
                val list = found.values.sortedByDescending { it.rssi }
                note("扫描结束，发现 ${list.size} 台：${list.joinToString { "${it.name}@${it.device.address}" }}")
                onDone(list)
            }
        }, durationMs)
    }

    fun stopScan() {
        val cb = scanCallback ?: return
        scanCallback = null
        try {
            scanner?.stopScan(cb)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------ 读身份

    /** 连上去读三个特征，读完就断开。任一特征读不到就当作空。 */
    fun resolve(
        device: BluetoothDevice,
        onOk: (BleIdentity) -> Unit,
        onFail: (String) -> Unit,
    ) {
        val got = HashMap<UUID, String>()
        val gattRef = arrayOfNulls<BluetoothGatt>(1)
        var finished = false

        fun closeQuietly() {
            val g = gattRef[0] ?: return
            try {
                g.disconnect()
                g.close()
            } catch (_: Exception) {
            }
        }

        fun okOnce(ident: BleIdentity) {
            if (finished) return
            finished = true
            closeQuietly()
            onOk(ident)
        }

        fun failOnce(why: String) {
            if (finished) return
            finished = true
            closeQuietly()
            onFail(why)
        }

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt?, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try {
                        g?.discoverServices()
                    } catch (_: Exception) {
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (got.size < 3) failOnce("连接中断")
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt?, status: Int) {
                val svc = try {
                    g?.getService(BleUuids.SERVICE)
                } catch (_: Exception) {
                    null
                }
                if (svc == null) {
                    failOnce("对端没有配对服务")
                    return
                }
                for (u in listOf(BleUuids.CHAR_IP, BleUuids.CHAR_ID, BleUuids.CHAR_NAME)) {
                    val ch = svc.getCharacteristic(u) ?: continue
                    try {
                        g?.readCharacteristic(ch)
                    } catch (_: Exception) {
                    }
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                g: BluetoothGatt,
                ch: BluetoothGattCharacteristic,
                status: Int,
            ) {
                val v = ch.value ?: ByteArray(0)
                got[ch.uuid] = String(v)
                if (got.size >= 3) {
                    okOnce(
                        BleIdentity(
                            ip = got[BleUuids.CHAR_IP] ?: "",
                            id = got[BleUuids.CHAR_ID] ?: "",
                            name = got[BleUuids.CHAR_NAME] ?: "",
                        )
                    )
                }
            }

            // API 33+ 走这个重载
            override fun onCharacteristicRead(
                g: BluetoothGatt,
                ch: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                got[ch.uuid] = String(value)
                if (got.size >= 3) {
                    okOnce(
                        BleIdentity(
                            ip = got[BleUuids.CHAR_IP] ?: "",
                            id = got[BleUuids.CHAR_ID] ?: "",
                            name = got[BleUuids.CHAR_NAME] ?: "",
                        )
                    )
                }
            }
        }

        try {
            gattRef[0] = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            failOnce("连不上：${e.message}")
            return
        }

        // 连上了但特征一直读不回来，不能干等
        HANDLER.postDelayed({ failOnce("读取超时") }, 8000)
    }

    // ------------------------------------------------------------ 配对通道（纯蓝牙）

    /**
     * 主机端：起广播和 GATT server，等扫描方写进来。
     *
     * 配对阶段**不需要** Wi-Fi、热点或任何网络前提——这几百字节的握手，
     * 蓝牙自己跑得完。配对成功之后才去开通道。
     */
    fun openHostChannel(onOpen: (PairChannel) -> Unit, onFail: (String) -> Unit) {
        if (!startBeacon()) {
            onFail("蓝牙广播起不来")
            return
        }
        var ref: BleLink? = null
        val link = BleLink(
            writer = { bytes -> notifyPeer(bytes) },
            // 只摘自己这一条。**不撤广播**：广播是两条通道共用的入口，配对通道收尾时
            // 一撤，授权待命（以及马上要来的第二次建连）就全变成"对端扫不到本机"。
            closer = { if (hostLink != null && hostLink === ref) hostLink = null },
        )
        ref = link
        hostLink = link
        onOpen(link)
    }

    /**
     * 授权待命：起广播和 GATT server，等对端来问"可以连吗"。
     *
     * 与 [openHostChannel] 只差一处：这一条关闭时**不撤广播**。二次连接是反复发生的，
     * 对端随时可能来问；撤了广播就得等下一次广告生效，中间那两秒对方会以为你没开蓝牙。
     */
    fun openConsentHost(onOpen: (BleLink) -> Unit, onFail: (String) -> Unit) {
        if (!startBeacon()) {
            onFail("蓝牙广播起不来")
            return
        }
        var ref: BleLink? = null
        val link = BleLink(
            writer = { bytes -> notifyPeer(bytes) },
            // 这里原来写的是 `hostLink = null`，清的是**配对通道**的槽。
            // 后果很直接：授权待命每收一次 REQ 就 close 一次通道，一 close 就把
            // 配对通道摘掉，之后对端发来的配对报文全部落进 "配对通道没开，丢弃"
            // （真机日志实测就是这个），配对永久停在"正在交换密钥…"。
            closer = { if (consentLink != null && consentLink === ref) consentLink = null },
        )
        ref = link
        link.markOpen()
        consentLink = link
        note("授权通道已建 link=${System.identityHashCode(link)} server=${System.identityHashCode(this)}")
        onOpen(link)
    }

    /** 撤掉授权待命。要去做配对（独占 server/advertiser）之前先调这个。 */
    fun stopConsentHost() {
        val l = consentLink
        consentLink = null
        try {
            l?.close()
        } catch (_: Exception) {
        }
    }

    /** 把一段字节按 MTU 切片，逐片 notify 给对端，等上一片真发出去再发下一片。 */
    private fun notifyPeer(bytes: ByteArray) {
        val dev = lastPeer ?: hostLink?.peer ?: consentLink?.peer ?: return
        val srv = server ?: return
        val rsp = try {
            srv.getService(BleUuids.SERVICE)?.getCharacteristic(BleUuids.CHAR_RSP)
        } catch (_: Exception) {
            null
        } ?: return
        for (part in chunk(bytes, (lastMtu - 3).coerceAtLeast(20))) {
            val gate = java.util.concurrent.CountDownLatch(1)
            notifyGate = gate
            try {
                rsp.value = part
                srv.notifyCharacteristicChanged(dev, rsp, false)
                gate.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            } finally {
                notifyGate = null
            }
        }
    }

    /** 扫描端：连上对端、订阅 RSP、交出一条能读能写的通道。 */
    fun openClientChannel(
        device: BluetoothDevice,
        onOpen: (PairChannel) -> Unit,
        onFail: (String) -> Unit,
    ) {
        val link = BleLink(
            writer = { bytes -> writePeer(clientLink, bytes) },
            closer = { clientLink = null },
        )

        /**
         * 通道只放行一次。
         *
         * 以前是"descriptor 回调里放行一次 + 800ms 兜底再放行一次"，两处都只看
         * `link.isOpen`。真机上这两处会各放行一次：第二趟进到 pickPeer 的 onOpen，
         * 上一趟已经占住了 PairAgent，于是它 `newAgent()` 拿到 null、把刚建好的通道
         * 直接 close 掉——握手还没发出去通道就没了，10 秒后报"配对通道连接超时"。
         */
        val opened = java.util.concurrent.atomic.AtomicBoolean(false)

        fun openOnce(why: String) {
            if (!opened.compareAndSet(false, true)) return
            note("client 通道就绪（$why）")
            link.markOpen()
            onOpen(link)
        }

        fun fail(why: String) {
            note("client 通道失败：$why")
            try {
                link.gatt?.disconnect()
                link.gatt?.close()
            } catch (_: Exception) {
            }
            onFail(why)
        }

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt?, status: Int, newState: Int) {
                Log.i(TAG, "客户端状态：status=$status newState=$newState")
                note("client 状态 status=$status newState=$newState")
                when {
                    newState == BluetoothProfile.STATE_CONNECTED -> {
                        link.gatt = g
                        // 先把 MTU 谈起来：20 字节一片时，一个 205B 的握手包要切 11 片、
                        // 每片等一次回调，配对光传输就慢上几秒。517 谈成后一片就够。
                        // 但有的栈 requestMtu 不回回调，所以下面还有一条 1.2s 的兜底：
                        // 谁先到谁触发服务发现（ensureDiscover 只放行一次）。
                        val asked = try {
                            g?.requestMtu(517) == true
                        } catch (_: Exception) {
                            false
                        }
                        note("client 已连接，requestMtu=$asked")
                        if (!asked) link.ensureDiscover(g)
                        HANDLER.postDelayed({ link.ensureDiscover(g) }, 1200)
                    }

                    newState == BluetoothProfile.STATE_DISCONNECTED -> {
                        if (!link.isOpen) {
                            fail(if (status == BluetoothGatt.GATT_SUCCESS) "连接中断" else "连接失败 code=$status")
                        }
                    }
                }
            }

            override fun onMtuChanged(g: BluetoothGatt?, mtu: Int, status: Int) {
                link.mtu = mtu.coerceAtLeast(23)
                note("client MTU=$mtu status=$status")
                link.ensureDiscover(g)
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                ch: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                link.deliver(value)
            }

            override fun onCharacteristicWrite(
                g: BluetoothGatt?,
                ch: BluetoothGattCharacteristic?,
                status: Int,
            ) {
                writeGate?.countDown()
            }

            @Suppress("DEPRECATION")
            override fun onServicesDiscovered(g: BluetoothGatt?, status: Int) {
                note("client 服务发现回调 status=$status")
                val svc = try {
                    g?.getService(BleUuids.SERVICE)
                } catch (_: Exception) {
                    null
                }
                val rsp = svc?.getCharacteristic(BleUuids.CHAR_RSP)
                val req = svc?.getCharacteristic(BleUuids.CHAR_REQ)
                if (svc == null || rsp == null || req == null) {
                    note("client 服务发现：svc=${svc != null} rsp=${rsp != null} req=${req != null}（对端没有配对通道）")
                    fail("对端没有配对通道")
                    return
                }
                note("client 服务发现 OK，开始订阅 RSP")
                // 订阅分三步，每步都落日志：以前整段包在一个 try 里，抛了异常只走一个
                // 不带日志的 fail()，现场只剩"10 秒后超时"，完全看不出卡在哪一步。
                val notif = try {
                    g?.setCharacteristicNotification(rsp, true) == true
                } catch (e: Exception) {
                    note("setCharacteristicNotification 异常：${e.javaClass.simpleName} ${e.message}")
                    false
                }
                val cccd = try {
                    rsp.getDescriptor(BleUuids.CCCD)
                } catch (_: Exception) {
                    null
                }
                if (cccd == null) {
                    note("CCCD 缺失，直接放行（本地开启通知=$notif）")
                    openOnce("无 CCCD")
                    return
                }
                val wrote = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        // 33 起这个重载返回 BluetoothStatusCodes.SUCCESS(0)，不再是 Boolean
                        g?.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                            BluetoothStatusCodes.SUCCESS
                    } else {
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        g?.writeDescriptor(cccd) == true
                    }
                } catch (e: Exception) {
                    note("写 CCCD 异常：${e.javaClass.simpleName} ${e.message}")
                    false
                }
                note("订阅：setNotification=$notif writeCccd=$wrote")
                if (!wrote && !notif) {
                    fail("订阅通知失败（写 CCCD 被拒）")
                    return
                }
                // 有的栈写完 descriptor 不回 onDescriptorWrite，不能干等。
                HANDLER.postDelayed({ openOnce("CCCD 回调兜底 800ms") }, 800)
            }

            @Suppress("DEPRECATION")
            override fun onDescriptorWrite(
                g: BluetoothGatt?,
                d: BluetoothGattDescriptor?,
                status: Int,
            ) {
                if (d?.uuid != BleUuids.CCCD) return
                note("CCCD 写回调 status=$status")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("订阅通知失败 status=$status")
                    return
                }
                openOnce("CCCD 写回调 status=$status")
            }
        }

        try {
            link.gatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            note("client connectGatt 异常：${e.javaClass.simpleName} ${e.message}")
            onFail("连不上：${e.message}")
            return
        }
        clientLink = link
        note("client connectGatt 已发起 dev=${device.address}")
        // 连上来了但服务/订阅一直不回来，不能干等。判据用 opened 而不是 link.isOpen：
        // 只按 isOpen 判的话，通道已经放行、握手正在跑，这里 10 秒一到照样把它掐断。
        HANDLER.postDelayed({
            if (!opened.get()) {
                note("client 配对通道连接超时（10s 内没走完服务发现/订阅）")
                fail("配对通道连接超时")
            }
        }, 10_000)
    }

    @Volatile private var clientLink: BleLink? = null

    @Volatile private var writeGate: java.util.concurrent.CountDownLatch? = null

    @Suppress("DEPRECATION")
    private fun writePeer(link: BleLink?, bytes: ByteArray) {
        val l = link ?: return
        val g = l.gatt ?: return
        val req = try {
            g.getService(BleUuids.SERVICE)?.getCharacteristic(BleUuids.CHAR_REQ)
        } catch (_: Exception) {
            null
        } ?: run {
            Log.w(TAG, "写失败：拿不到 REQ 特征")
            note("写失败：拿不到 REQ 特征")
            return
        }
        for (part in chunk(bytes, (l.mtu - 3).coerceAtLeast(20))) {
            var ok = false
            // 栈一次只受理一个 GATT 操作，服务发现/订阅刚结束就写会被挡回来。
            // 挡回来就等一会儿重来，别把这一片直接丢掉。
            //
            // 写成功的分支**不能**再 sleep：WRITE_TYPE_NO_RESPONSE 本来就是发完就走，
            // 每片等 400ms 的结果是 11 片的握手包凭空多花 4.4 秒（配对"慢"的主要来源）。
            for (attempt in 1..5) {
                val gate = java.util.concurrent.CountDownLatch(1)
                writeGate = gate
                try {
                    req.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    req.value = part
                    val sent = g.writeCharacteristic(req)
                    if (sent) {
                        // 只给 60ms 让栈把这一笔排上队，不追求回调一定回来
                        gate.await(60, java.util.concurrent.TimeUnit.MILLISECONDS)
                        ok = true
                        break
                    }
                    Log.w(TAG, "写被拒（第 $attempt 次），${part.size}B")
                    note("写被拒（第 $attempt 次），${part.size}B")
                } catch (e: Exception) {
                    Log.w(TAG, "写异常（第 $attempt 次）：${e.message}")
                    note("写异常（第 $attempt 次）：${e.javaClass.simpleName} ${e.message}")
                } finally {
                    writeGate = null
                }
                Thread.sleep(120)
            }
            if (!ok) {
                Log.w(TAG, "这一片没发出去，${part.size}B")
                note("这一片没发出去，${part.size}B")
            }
        }
    }

    /** 按 size 切片；最后一片可以更短。 */
    private fun chunk(bytes: ByteArray, size: Int): List<ByteArray> {
        if (bytes.size <= size) return listOf(bytes)
        val out = ArrayList<ByteArray>(bytes.size / size + 1)
        var pos = 0
        while (pos < bytes.size) {
            val n = minOf(size, bytes.size - pos)
            out.add(bytes.copyOfRange(pos, pos + n))
            pos += n
        }
        return out
    }

    // ------------------------------------------------------------ 杂项

    /** 截到 n 字节且不切断 UTF-8 字符，读特征才能一次读完。 */
    private fun fit(s: String, n: Int): ByteArray {
        val b = try {
            s.toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            ByteArray(0)
        }
        if (b.size <= n) return b
        var end = n
        while (end > 0 && (b[end].toInt() and 0xC0) == 0x80) end--
        return b.copyOf(end)
    }

    companion object {
        private const val TAG = "AndroidShareBle"
        private val HANDLER = Handler(Looper.getMainLooper())
    }
}

/**
 * 一条已经建立的 BLE 配对通道：字节进 [PacketAssembler] 成包，出包按 MTU 切片。
 *
 * 主机端靠 notify 回写、扫描端靠写特征发送，差异都收在 writer 里，
 * 上层（[com.androidshare.pair.PairAgent]）看到的是一条普通的双向流。
 */
class BleLink internal constructor(
    private val writer: (ByteArray) -> Unit,
    private val closer: () -> Unit,
) : PairChannel {

    private val assembler = PacketAssembler()
    private val queue = java.util.concurrent.LinkedBlockingQueue<Pair<Int, ByteArray>>()

    /** 主机端：对端设备，notify 要知道发给谁。 */
    @Volatile var peer: BluetoothDevice? = null

    /** 协商出来的 MTU；没谈成就是默认 23。 */
    @Volatile var mtu: Int = 23

    @Volatile var gatt: BluetoothGatt? = null

    @Volatile var isOpen: Boolean = false
        private set

    /** 服务发现只发一次：requestMtu 和"MTU 没回调"的兜底都有可能来敲这道门。 */
    @Volatile private var discoverStarted = false

    fun ensureDiscover(g: BluetoothGatt?) {
        if (g == null || discoverStarted) return
        discoverStarted = true
        try {
            g.discoverServices()
        } catch (_: Exception) {
        }
    }

    fun markOpen() {
        isOpen = true
    }

    /** 主机端收字节时顺便记住是谁写的。 */
    fun deliver(device: BluetoothDevice?, bytes: ByteArray) {
        if (device != null && peer == null) peer = device
        deliver(bytes)
    }

    fun deliver(bytes: ByteArray) {
        val pkts = assembler.feed(bytes)
        // 分片到了却拼不出包时，只看"收到写请求 20B"是完全没法定位的：
        // 到底是首字节没对上 MAGIC，还是长度字段把整帧判成"还没收完"，
        // 必须把首 4 字节和拼包结果一起落盘。
        com.androidshare.transport.CshrLog.i(
            "AndroidShareBle",
            "投递 ${bytes.size}B → 拼出 ${pkts.size} 包（首4=" +
                bytes.take(4).joinToString(" ") { String.format("%02X", it) } +
                " self=${System.identityHashCode(this@BleLink)}）",
        )
        for (p in pkts) queue.offer(p)
    }

    /** 已经拼好的整包直接入队（主机侧由 [BlePair] 的路由器统一拼包后调用）。 */
    fun offerPacket(p: Pair<Int, ByteArray>) {
        queue.offer(p)
    }

    override fun write(bytes: ByteArray) = writer(bytes)

    override fun readPacket(timeoutMs: Long): Pair<Int, ByteArray>? =
        queue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    override fun close() {
        isOpen = false
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        try {
            closer()
        } catch (_: Exception) {
        }
    }
}
