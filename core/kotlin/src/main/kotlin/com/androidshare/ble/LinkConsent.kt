package com.androidshare.ble

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 二次连接的授权信令：**对方点头之后才建通道**。
 *
 * ## 为什么要多这一问一答
 *
 * 首次配对已经用 ECDH + 配对码把信任建立起来了，但"信任"和"此刻允许你连进来"
 * 是两件事。原来的「建立连接」是单方动作：本机一按就去开热点或连热点，对端只能
 * 被动接受——谁拿着配对记录都能随时把通道拉起来。改成先问一句、对方确认，才和
 * 用户对"互联"的直觉一致。
 *
 * ## 为什么走蓝牙而不是别的
 *
 * 问这一句的时候，热点还没起、Wi-Fi 同网段不存在、TCP 更没有，四个通道一个都还没
 * 通。唯一不依赖网络的链路就是 BLE，所以请求只能从这里出去。蓝牙在这里**只送
 * 几十字节的信令**，画面和共享数据仍旧全部走 Wi-Fi，不会拿 BLE 的几十 KB/s 去扛。
 *
 * ## 报文
 *
 * ```
 * REQ    = nonce(8) | HMAC(pairKey, "AS-CONSENT-v1|req"|nonce|peerId|name)(32) | len(id) id | len(name) name
 * ACCEPT = nonce(8)
 * REJECT = nonce(8)
 * ```
 *
 * - `nonce` 每次现生成：同一个 `pairKey` 下重放旧 REQ 也过不了"这次是不是新的"这一关，
 *   而且 4 位验证码由 `nonce` 派生，重放会让两端显示的码对不上。
 * - REQ 里带发起方的 `peerId`：应答方据此在自己的配对记录里取出对应的 `pairKey`
 *   来验 HMAC，不用靠"连上来的蓝牙地址"猜是谁（地址在双模设备上还可能是随机化的）。
 * - 验证码只给人看，不进任何字段——两端各自算，算出来不一样就说明中间有人在动报文。
 */
object ConsentWire {

    const val PKT_REQ = 0x21
    const val PKT_ACCEPT = 0x22
    const val PKT_REJECT = 0x23

    /**
     * "我认识你这个 id，但密钥对不上"。
     *
     * 原来自求签名不符时**静默丢弃**：发起方什么都收不到，只能等 60s 超时，界面
     * 表现为"点了建立连接、对方毫无反应"。而真实原因往往是本机还留着这个对端的
     * 旧配对记录（对端重装过 App、deviceId 变了，或同一台设备配了两次），老的
     * pairKey 早已作废。这种情况下必须让发起方知道"去重新配对"，而不是傻等。
     *
     * 回这个包不泄露任何密钥信息：只回显 nonce，连"正确的 proof 该是什么"都不给。
     */
    const val PKT_STALE = 0x24

    private const val NONCE_LEN = 8
    private const val PROOF_LEN = 32

    fun req(nonce: ByteArray, proof: ByteArray, peerId: String, name: String): ByteArray {
        val id = peerId.toByteArray(Charsets.UTF_8)
        val nm = name.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream(NONCE_LEN + PROOF_LEN + 2 + id.size + nm.size)
        out.write(nonce)
        out.write(proof)
        out.write(id.size)
        out.write(id)
        out.write(nm.size)
        out.write(nm)
        return out.toByteArray()
    }

    fun parseReq(payload: ByteArray): ConsentReq? {
        if (payload.size < NONCE_LEN + PROOF_LEN + 2) return null
        var pos = 0
        val nonce = payload.copyOfRange(pos, pos + NONCE_LEN)
        pos += NONCE_LEN
        val proof = payload.copyOfRange(pos, pos + PROOF_LEN)
        pos += PROOF_LEN

        val idLen = payload[pos].toInt() and 0xFF
        pos++
        if (pos + idLen > payload.size) return null
        val id = String(payload, pos, idLen, Charsets.UTF_8)
        pos += idLen

        var name = ""
        if (pos < payload.size) {
            val nmLen = payload[pos].toInt() and 0xFF
            pos++
            if (pos + nmLen <= payload.size) name = String(payload, pos, nmLen, Charsets.UTF_8)
        }
        return ConsentReq(nonce, proof, id, name)
    }

    /** ACCEPT / REJECT 只回显 nonce，让发起方确认"这条应答是对着我这次请求的"。 */
    fun echo(nonce: ByteArray): ByteArray = nonce

    /**
     * 同意时把**热点三件套一起回过去**：`nonce(8) | sLen | ssid | pLen | pass | iLen | ip`。
     *
     * 为什么不用"事后再去读 CHAR_IP"：那要再开一条 GATT 连接，而此刻对端正忙着
     * 起软 AP，实测读 4 轮全是「读取超时」。这条应答通道本来就已经开着、一问一答
     * 走完就关，把凭据塞进去零成本。
     *
     * 为什么连热点名和口令也要给：平板自己是算得出来的，但"算"依赖两端 pairKey 一致、
     * 时间场次同桶；真机上两边场次差一点点就是三个候选轮流连、全部失败。手机既然
     * 已经把热点开起来了，直接报现值最省事。
     */
    fun accept(nonce: ByteArray, ssid: String, pass: String, ip: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(96)
        out.write(nonce)
        for (s in listOf(ssid, pass, ip)) {
            val b = s.toByteArray(Charsets.UTF_8)
            val n = b.size.coerceAtMost(60)
            out.write(n)
            out.write(b, 0, n)
        }
        return out.toByteArray()
    }

    /** 旧格式（只有地址）留给"对端还是老版本"的兼容场景。 */
    fun ipOf(payload: ByteArray): String = apOf(payload)?.third ?: ""

    /**
     * 解析 ACCEPT 里的 (热点名, 口令, 地址)；老版本只有地址时前两项为空串。
     *
     * 新格式三个长度段必须首尾正好对齐，否则按老格式（nonce|len|ip）解，避免把
     * 老包的残余字节误读成热点名。
     */
    fun apOf(payload: ByteArray): Triple<String, String, String>? {
        if (payload.size <= NONCE_LEN) return null
        // 先按新格式（nonce + 三段长度前缀）解，三段必须首尾正好对齐
        var pos = NONCE_LEN
        val parts = ArrayList<String>(3)
        var shaped = true
        for (k in 0 until 3) {
            if (pos >= payload.size) {
                shaped = false
                break
            }
            val len = payload[pos].toInt() and 0xFF
            pos += 1
            if (len == 0) {
                parts += ""
            } else if (pos + len <= payload.size) {
                parts += String(payload, pos, len, Charsets.UTF_8)
                pos += len
            } else {
                shaped = false
                break
            }
        }
        if (shaped && parts.size == 3) {
            return Triple(parts[0].trim(), parts[1].trim(), parts[2].trim())
        }
        // 退回老格式：nonce | len | ip
        val len = payload[NONCE_LEN].toInt() and 0xFF
        if (len <= 0 || NONCE_LEN + 1 + len > payload.size) return null
        val ip = String(payload, NONCE_LEN + 1, len, Charsets.UTF_8).trim()
        return Triple("", "", ip)
    }

    /** 手机是发起方时，收到平板的 ACCEPT 之后把热点凭据补发给它。 */
    const val PKT_PUSH = 0x25

    /**
     * 「我要断开，请把热点关掉」。
     *
     * 谁能开热点，谁才能关热点。平板点断开时自己没有关热点的能力，只能请手机去关；
     * 手机收到就 stop-softap。断开本身不等回执——热点一消失，平板自然就没连线了，
     * 这条信令只是把这个过程从「等到空闲回收」加速到「立刻」。
     */
    const val PKT_BYE = 0x26

    /**
     * 「请求已收到，正在等人点头」。
     *
     * 没有这条回执时，发起方只能干等一个固定窗口：人要是慢了几秒（看验证码、放下手里的东西、
     * 屏幕刚点亮），窗口就过期了，弹窗这边再点「同意」也只是往一条收掉的链路里写——真机两次
     * 都卡在这里。应答方收到 REQ 立刻回这条，发起方据此把窗口从 20 秒延到给人确认的长度。
     * 回执 echo 原 nonce，和 ACCEPT/REJECT 同一套校验。
     */
    const val PKT_RCV = 0x27

    fun pushAp(ssid: String, pass: String, ip: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(96)
        for (s in listOf(ssid, pass, ip)) {
            val b = s.toByteArray(Charsets.UTF_8)
            val n = b.size.coerceAtMost(60)
            out.write(n)
            out.write(b, 0, n)
        }
        return out.toByteArray()
    }

    fun parsePushAp(payload: ByteArray): Triple<String, String, String>? {
        var pos = 0
        val parts = ArrayList<String>(3)
        repeat(3) {
            if (pos >= payload.size) return null
            val len = payload[pos].toInt() and 0xFF
            pos += 1
            if (len > 0 && pos + len <= payload.size) {
                parts += String(payload, pos, len, Charsets.UTF_8)
                pos += len
            } else if (len == 0) {
                parts += ""
            } else {
                return null
            }
        }
        return Triple(parts[0].trim(), parts[1].trim(), parts[2].trim())
    }

    fun parseEcho(payload: ByteArray): ByteArray? =
        if (payload.size >= NONCE_LEN) payload.copyOfRange(0, NONCE_LEN) else null
}

data class ConsentReq(
    val nonce: ByteArray,
    val proof: ByteArray,
    val peerId: String,
    val peerName: String,
)

object ConsentCrypto {

    private const val LABEL = "AS-CONSENT-v1"
    private val rng = SecureRandom()

    fun nonce(): ByteArray = ByteArray(8).also { rng.nextBytes(it) }

    /**
     * 4 位验证码，两端各算一次必须相同。
     *
     * 只取 4 位是刻意的：它要在对话框里一眼比对完，太长用户就不看了；而它能防的
     * 只是"同网段有人冒充"，真正的完整性由 HMAC 和后续 CSHR 的 PSK 认证负责。
     */
    fun code(pairKey: ByteArray, nonce: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairKey, "HmacSHA256"))
        mac.update(LABEL.toByteArray())
        mac.update(2)
        mac.update(nonce)
        val h = mac.doFinal()
        val v = ((h[0].toInt() and 0xFF) shl 8) or (h[1].toInt() and 0xFF)
        return (v % 10000).toString().padStart(4, '0')
    }

    fun proof(pairKey: ByteArray, nonce: ByteArray, peerId: String, name: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pairKey, "HmacSHA256"))
        mac.update(LABEL.toByteArray())
        mac.update(1)
        mac.update(nonce)
        mac.update(0)
        mac.update(peerId.toByteArray(Charsets.UTF_8))
        mac.update(0)
        mac.update(name.toByteArray(Charsets.UTF_8))
        return mac.doFinal()
    }

    fun verify(expected: ByteArray, actual: ByteArray): Boolean =
        MessageDigest.isEqual(expected, actual)
}
