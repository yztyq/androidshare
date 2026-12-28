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
        val a = adapter ?: return false
        if (!a.isEnabled) {
            Log.w(TAG, "蓝牙没开，配对扫描不可用")
            return false
        }
        if (server != null) return true

        val srv = try {
            manager?.openGattServer(ctx, serverCallback)
        } catch (e: Exception) {
            Log.w(TAG, "开 GATT server 失败：${e.message}")
            null
        } ?: return false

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
        srv.addService(service)
        server = srv
        startAdvertise()
        Log.i(TAG, "配对广播已开，service=${BleUuids.SERVICE}")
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
        }
    }

    /** 名字放不进广播包时（超 31 字节）自动退到不带名字，只靠 UUID 被发现。 */
    private var advWithName = true

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            Log.i(TAG, "广播已生效")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            Log.w(TAG, "广播失败 code=$errorCode")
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

    /** notify 是异步的，onNotificationSent 才表示发出去，用它给连发节流。 */
    @Volatile private var notifyGate: java.util.concurrent.CountDownLatch? = null

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
            Log.i(TAG, "server 侧连接：status=$status newState=$newState dev=${device?.address}")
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
            if (uuid != BleUuids.CHAR_REQ) return
            val body = value ?: ByteArray(0)
            Log.i(TAG, "收到写请求 ${body.size}B resp=$responseNeeded")
            if (body.isNotEmpty()) hostLink?.deliver(device, body)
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
            if (responseNeeded) {
                try {
                    server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                } catch (e: Exception) {
                    Log.w(TAG, "descriptor 响应失败：${e.message}")
                }
            }
        }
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
        } catch (e: Exception) {
            Log.w(TAG, "起扫描失败：${e.message}")
            scanCallback = null
            onDone(emptyList())
            return
        }

        // 到点就停，别让扫描一直占着射频
        HANDLER.postDelayed({
            if (scanCallback === cb) {
                stopScan()
                onDone(found.values.sortedByDescending { it.rssi })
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
        val link = BleLink(
            writer = { bytes -> notifyPeer(bytes) },
            closer = {
                hostLink = null
                stopBeacon()
            },
        )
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
        val link = BleLink(
            writer = { bytes -> notifyPeer(bytes) },
            closer = { hostLink = null },
        )
        link.markOpen()
        hostLink = link
        onOpen(link)
    }

    /** 撤掉授权待命。要去做配对（独占 server/advertiser）之前先调这个。 */
    fun stopConsentHost() {
        val l = hostLink
        hostLink = null
        try {
            l?.close()
        } catch (_: Exception) {
        }
    }

    /** 把一段字节按 MTU 切片，逐片 notify 给对端，等上一片真发出去再发下一片。 */
    private fun notifyPeer(bytes: ByteArray) {
        val link = hostLink ?: return
        val dev = link.peer ?: return
        val srv = server ?: return
        val rsp = try {
            srv.getService(BleUuids.SERVICE)?.getCharacteristic(BleUuids.CHAR_RSP)
        } catch (_: Exception) {
            null
        } ?: return
        for (part in chunk(bytes, (link.mtu - 3).coerceAtLeast(20))) {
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

        fun fail(why: String) {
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
                when {
                    newState == BluetoothProfile.STATE_CONNECTED -> {
                        link.gatt = g
                        // 不在这里谈 MTU：有的栈 requestMtu 不回回调，一卡就整条流程停住。
                        // 配对报文统共几百字节，默认 20 字节一片分着传完全够用。
                        try {
                            g?.discoverServices()
                        } catch (_: Exception) {
                        }
                    }

                    newState == BluetoothProfile.STATE_DISCONNECTED -> {
                        if (!link.isOpen) {
                            fail(if (status == BluetoothGatt.GATT_SUCCESS) "连接中断" else "连接失败 code=$status")
                        }
                    }
                }
            }

            override fun onMtuChanged(g: BluetoothGatt?, mtu: Int, status: Int) {
                link.mtu = mtu
                try {
                    g?.discoverServices()
                } catch (_: Exception) {
                }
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
                val svc = try {
                    g?.getService(BleUuids.SERVICE)
                } catch (_: Exception) {
                    null
                }
                val rsp = svc?.getCharacteristic(BleUuids.CHAR_RSP)
                val req = svc?.getCharacteristic(BleUuids.CHAR_REQ)
                if (svc == null || rsp == null || req == null) {
                    fail("对端没有配对通道")
                    return
                }
                try {
                    g?.setCharacteristicNotification(rsp, true)
                    val cccd = rsp.getDescriptor(BleUuids.CCCD)
                    if (cccd != null) {
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        g?.writeDescriptor(cccd)
                        // 有的栈写完 descriptor 不回 onDescriptorWrite，不能干等
                        HANDLER.postDelayed({
                            if (!link.isOpen) {
                                link.markOpen()
                                onOpen(link)
                            }
                        }, 2500)
                    } else {
                        link.markOpen()
                        onOpen(link)
                    }
                } catch (e: Exception) {
                    fail("订阅通知失败：${e.message}")
                }
            }

            @Suppress("DEPRECATION")
            override fun onDescriptorWrite(
                g: BluetoothGatt?,
                d: BluetoothGattDescriptor?,
                status: Int,
            ) {
                if (d?.uuid != BleUuids.CCCD) return
                if (!link.isOpen) {
                    link.markOpen()
                    onOpen(link)
                }
            }
        }

        try {
            link.gatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            onFail("连不上：${e.message}")
            return
        }
        clientLink = link
        // 连上来了但服务/订阅一直不回来，不能干等
        HANDLER.postDelayed({ if (!link.isOpen) fail("配对通道连接超时") }, 10_000)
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
            return
        }
        for (part in chunk(bytes, (l.mtu - 3).coerceAtLeast(20))) {
            var ok = false
            // 栈一次只受理一个 GATT 操作，服务发现/订阅刚结束就写会被挡回来。
            // 挡回来就等一会儿重来，别把这一片直接丢掉。
            for (attempt in 1..5) {
                val gate = java.util.concurrent.CountDownLatch(1)
                writeGate = gate
                try {
                    req.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    req.value = part
                    val sent = g.writeCharacteristic(req)
                    if (sent) {
                        gate.await(400, java.util.concurrent.TimeUnit.MILLISECONDS)
                        ok = true
                        break
                    }
                    Log.w(TAG, "写被拒（第 $attempt 次），${part.size}B")
                } catch (e: Exception) {
                    Log.w(TAG, "写异常（第 $attempt 次）：${e.message}")
                } finally {
                    writeGate = null
                }
                Thread.sleep(120)
            }
            if (!ok) Log.w(TAG, "这一片没发出去，${part.size}B")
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

    fun markOpen() {
        isOpen = true
    }

    /** 主机端收字节时顺便记住是谁写的。 */
    fun deliver(device: BluetoothDevice?, bytes: ByteArray) {
        if (device != null && peer == null) peer = device
        deliver(bytes)
    }

    fun deliver(bytes: ByteArray) {
        for (p in assembler.feed(bytes)) queue.offer(p)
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
