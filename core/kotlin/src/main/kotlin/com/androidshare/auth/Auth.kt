package com.androidshare.auth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 会话层认证：证明两端持有同一个预共享密钥（PSK），并派生本次连接的会话密钥。
 *
 * 为什么需要：链路层（WPA2 口令）只管"进得来"，进得来之后任何拿到口令的人
 * 都会被当成自己人。这一层补的是"你是谁"——没有 PSK 就算接进网络也开不了会话。
 *
 * 设计取舍：
 *   - 只用 HMAC-SHA256 / PBKDF2，全部是 JDK 与 Android 都自带的标准件，
 *     不引第三方库，也不碰 BouncyCastle。
 *   - 挑战应答绑定**双方 nonce + 双方设备名 + 角色**。少任何一项都能被攻击者
 *     把自己收到的 proof 反射回去（reflection）冒充对端。
 *   - nonce 每次连接由 [java.security.SecureRandom] 重新生成，旧 proof 无法重放。
 *   - 先做「认证 + 完整性」，不做加密。sessionKey 已经派好，加密是下一步的事。
 *
 * 这一层不防"主动中继"（攻击者不知道 PSK 也能把两端的 proof 原样转发）。
 * 防中继需要 ECDH 绑定信道，留作后续；当前威胁模型是同一 Wi-Fi 下的旁观者
 * 与蹭网者，中继需要主动双向转发，成本远高于收益。
 */
object Auth {

    /** 认证协议版本，进 proof 的域分隔串里，换版本等于换一套密钥空间。 */
    const val VERSION = 1

    const val PSK_LEN = 32
    const val PROOF_LEN = 32
    const val MAC_LEN = 16

    const val ROLE_CLIENT: Byte = 0x43      // 'C'，主动拨号那端
    const val ROLE_SERVER: Byte = 0x53      // 'S'，等人连的那端

    /** HELLO 的 caps 高位用来声明"我支持会话认证"，避免和老版本互不兼容。 */
    const val CAP_AUTH = 1 shl 31

    private const val SALT = "androidshare-pairing-v1"
    private const val ITERATIONS = 120_000
    private const val HMAC = "HmacSHA256"

    /**
     * 从口令派生 PSK。
     *
     * 当前的口令就是热点口令——两端本来就知道它，不需要额外的配对交互。
     * 将来换成随机口令或配对码时，只要换传进来的 string，协议不用动。
     *
     * 固定盐 + 高迭代是为了让"猜口令"变慢；口令一旦随机化，这里就是真正的门槛。
     */
    fun derivePsk(passphrase: String): ByteArray {
        val spec = PBEKeySpec(
            passphrase.toCharArray(),
            SALT.toByteArray(Charsets.UTF_8),
            ITERATIONS,
            PSK_LEN * 8,
        )
        try {
            val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return f.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(key, HMAC))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    private fun str(s: String) = s.toByteArray(Charsets.UTF_8)

    /**
     * 某一方的 proof。
     *
     * 参数一律以「签名方 / 验证方」命名，不以「本地 / 对端」命名：
     * 验证方重算时，签名方是**对方**。用 local/peer 命名最容易在这一步写反，
     * 而写反的表现是"两端都能自洽、就是互验不过"，极难查。
     *
     * nonceSigner 在前、nonceVerifier 在后，再加角色字节，两端的 proof 必然不同——
     * 攻击者拿客户端的 proof 当服务端的 proof 用会直接验不过。
     */
    fun proof(
        psk: ByteArray,
        nonceSigner: ByteArray,
        nonceVerifier: ByteArray,
        nameSigner: String,
        nameVerifier: String,
        role: Byte,
    ): ByteArray {
        require(psk.size == PSK_LEN) { "PSK 长度应为 $PSK_LEN，实际 ${psk.size}" }
        return hmac(
            psk,
            str("AS-AUTH-$VERSION"),
            byteArrayOf(role),
            nonceSigner,
            nonceVerifier,
            str(nameSigner),
            str(nameVerifier),
        )
    }

    /**
     * 会话密钥。两端算同一个值：顺序固定为「客户端 nonce + 服务端 nonce」，
     * 与谁先发 HELLO 无关。
     */
    fun sessionKey(psk: ByteArray, nonceClient: ByteArray, nonceServer: ByteArray): ByteArray {
        require(psk.size == PSK_LEN) { "PSK 长度应为 $PSK_LEN，实际 ${psk.size}" }
        return hmac(psk, str("AS-SESSION-$VERSION"), nonceClient, nonceServer)
    }

    /** 常数时间比较，避免按字节提前返回泄露前缀。 */
    fun verify(expected: ByteArray, actual: ByteArray): Boolean =
        MessageDigest.isEqual(expected, actual)

    /**
     * 单帧完整性标签。
     *
     * 覆盖 type / flags / seq / payload：seq 由连接内单调递增，重放旧帧会因
     * seq 不符被拒；改任何一个字节都会让 MAC 对不上。
     */
    fun frameMac(
        sessionKey: ByteArray,
        type: Int,
        flags: Int,
        seq: Int,
        payload: ByteArray,
    ): ByteArray {
        val head = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        head.put(type.toByte())
        head.putShort(flags.toShort())
        head.putInt(seq)
        return hmac(sessionKey, str("AS-FRAME-$VERSION"), head.array(), payload)
            .copyOf(MAC_LEN)
    }
}
