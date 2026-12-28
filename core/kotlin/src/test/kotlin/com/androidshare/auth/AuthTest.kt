package com.androidshare.auth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话认证内核自测。
 *
 * 这一层错一个字节，表现是「两端都启动正常、就是连不上」，日志里只有一个
 * "认证失败"，几乎无法定位。所以不测"能通过"，重点测**不该通过的都通不过**：
 * 反射、重放、错密钥、名字顺序写反、nonce 顺序写反。
 */
class AuthTest {

    private val pass = "AndroidShare#2026"
    private val psk = Auth.derivePsk(pass)

    private val nonceC = ByteArray(16) { (it + 1).toByte() }
    private val nonceS = ByteArray(16) { (it + 101).toByte() }
    private val nameC = "红魔11 PRO+"
    private val nameS = "TB375FC"

    /** 客户端（拨号方）自己算出的 proof。 */
    private fun clientProof() = Auth.proof(psk, nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)

    /** 服务端（平板）自己算出的 proof。 */
    private fun serverProof() = Auth.proof(psk, nonceS, nonceC, nameS, nameC, Auth.ROLE_SERVER)

    @Test
    fun pskIsDeterministic() {
        assertArrayEquals(psk, Auth.derivePsk(pass))
        assertEquals(Auth.PSK_LEN, psk.size)
    }

    @Test
    fun differentPassphraseGivesDifferentPsk() {
        assertFalse(Auth.verify(psk, Auth.derivePsk("AndroidShare#2027")))
    }

    @Test
    fun serverVerifiesClientProof() {
        // 验证方（服务端）重算时，签名方是客户端
        val expected = Auth.proof(psk, nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
        assertTrue(Auth.verify(expected, clientProof()))
    }

    @Test
    fun clientVerifiesServerProof() {
        val expected = Auth.proof(psk, nonceS, nonceC, nameS, nameC, Auth.ROLE_SERVER)
        assertTrue(Auth.verify(expected, serverProof()))
    }

    @Test
    fun reflectionAttackFails() {
        // 攻击者把客户端交出的 proof 原样回给客户端当"服务端 proof"
        val expected = Auth.proof(psk, nonceS, nonceC, nameS, nameC, Auth.ROLE_SERVER)
        assertFalse(Auth.verify(expected, clientProof()))
    }

    @Test
    fun wrongPskFails() {
        val bad = Auth.derivePsk("wrong-pass")
        val expected = Auth.proof(psk, nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
        val forged = Auth.proof(bad, nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
        assertFalse(Auth.verify(expected, forged))
    }

    @Test
    fun replayingOldProofFails() {
        // 新连接换了 nonce，上一轮的 proof 不能再用
        val newNonceC = ByteArray(16) { (it + 7).toByte() }
        val expected = Auth.proof(psk, newNonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
        assertFalse(Auth.verify(expected, clientProof()))
    }

    @Test
    fun swappedNameOrderFails() {
        // 这是实现里最容易写反的一处
        val expected = Auth.proof(psk, nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
        val swapped = Auth.proof(psk, nonceC, nonceS, nameS, nameC, Auth.ROLE_CLIENT)
        assertFalse(Auth.verify(expected, swapped))
    }

    @Test
    fun swappedNonceOrderFails() {
        val expected = Auth.proof(psk, nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
        val swapped = Auth.proof(psk, nonceS, nonceC, nameC, nameS, Auth.ROLE_CLIENT)
        assertFalse(Auth.verify(expected, swapped))
    }

    @Test
    fun bothSidesDeriveSameSessionKey() {
        // 顺序固定为「客户端 nonce + 服务端 nonce」，两端各算各的必须一致
        val a = Auth.sessionKey(psk, nonceC, nonceS)
        val b = Auth.sessionKey(psk, nonceC, nonceS)
        assertArrayEquals(a, b)
        assertEquals(32, a.size)
        assertFalse(Auth.verify(a, psk))
    }

    @Test
    fun sessionKeyDiffersPerConnection() {
        val k1 = Auth.sessionKey(psk, nonceC, nonceS)
        val changed = nonceS.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val k2 = Auth.sessionKey(psk, nonceC, changed)
        assertFalse(Auth.verify(k1, k2))
    }

    @Test
    fun frameMacRoundTrips() {
        val sk = Auth.sessionKey(psk, nonceC, nonceS)
        val payload = byteArrayOf(1, 2, 3)
        val mac = Auth.frameMac(sk, 0x51, 1, 10, payload)
        assertEquals(Auth.MAC_LEN, mac.size)
        assertTrue(Auth.verify(mac, Auth.frameMac(sk, 0x51, 1, 10, payload)))
    }

    @Test
    fun frameMacRejectsTamperedPayload() {
        val sk = Auth.sessionKey(psk, nonceC, nonceS)
        val mac = Auth.frameMac(sk, 0x51, 1, 10, byteArrayOf(1, 2, 3))
        assertFalse(Auth.verify(mac, Auth.frameMac(sk, 0x51, 1, 10, byteArrayOf(1, 2, 4))))
    }

    @Test
    fun frameMacRejectsWrongSeq() {
        val sk = Auth.sessionKey(psk, nonceC, nonceS)
        val mac = Auth.frameMac(sk, 0x51, 1, 10, ByteArray(0))
        assertFalse(Auth.verify(mac, Auth.frameMac(sk, 0x51, 1, 11, ByteArray(0))))
    }

    @Test
    fun frameMacRejectsWrongType() {
        val sk = Auth.sessionKey(psk, nonceC, nonceS)
        val mac = Auth.frameMac(sk, 0x51, 1, 10, ByteArray(0))
        assertFalse(Auth.verify(mac, Auth.frameMac(sk, 0x50, 1, 10, ByteArray(0))))
    }

    @Test
    fun frameMacRejectsWrongSessionKey() {
        val sk1 = Auth.sessionKey(psk, nonceC, nonceS)
        val sk2 = Auth.sessionKey(psk, nonceS, nonceC)
        val m1 = Auth.frameMac(sk1, 0x51, 0, 1, ByteArray(0))
        val m2 = Auth.frameMac(sk2, 0x51, 0, 1, ByteArray(0))
        assertFalse(Auth.verify(m1, m2))
    }

    @Test
    fun authCapBitDoesNotCollideWithExistingCaps() {
        // 既有能力位只占低 5 位，认证标志放最高位，不冲突
        val existing = 0x1F
        assertEquals(0, Auth.CAP_AUTH and existing)
    }

    @Test(expected = IllegalArgumentException::class)
    fun proofRejectsShortPsk() {
        Auth.proof(ByteArray(8), nonceC, nonceS, nameC, nameS, Auth.ROLE_CLIENT)
    }
}
