package com.androidshare.video

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.androidshare.transport.CshrFrame
import java.security.MessageDigest

/**
 * 与 Python 参考实现对拍。
 *
 * `vectors.json` 由 `tools/display-check/make_vectors.py` 生成——里面的期望值不是
 * 手写的，是 Python 版真的跑一遍录下来的。所以这个测试一旦通过，就说明两份实现
 * 在分片重组、丢片判死、CSD 提取这几处逐字节一致。
 *
 * 向量有变动（协议改字段、改了判死条件）时，必须重跑生成器，别手改 JSON。
 */
class VectorTest {

    private val root: JSONObject by lazy {
        val stream = javaClass.classLoader!!.getResourceAsStream("vectors.json")
            ?: error("找不到 vectors.json，先跑 tools/display-check/make_vectors.py")
        JSONObject(String(stream.use { it.readBytes() }, Charsets.UTF_8))
    }

    // ------------------------------------------------------------ 工具

    private fun hex(s: String): ByteArray {
        require(s.length % 2 == 0) { "hex 长度必须是偶数" }
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            out[i] = ((s[i * 2].digitToInt(16) shl 4) or s[i * 2 + 1].digitToInt(16)).toByte()
        }
        return out
    }

    private fun sha256(b: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(b)
        val sb = StringBuilder(d.size * 2)
        for (x in d) {
            val v = x.toInt() and 0xFF
            sb.append(Character.forDigit(v shr 4, 16)).append(Character.forDigit(v and 0x0F, 16))
        }
        return sb.toString()
    }

    private fun leInt(b: ByteArray): Int =
        (b[0].toInt() and 0xFF) or
            ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or
            ((b[3].toInt() and 0xFF) shl 24)

    // ------------------------------------------------------------ 布局

    @Test
    fun protoLayoutMatchesPython() {
        val p = root.getJSONObject("proto")
        assertEquals("单片上限", p.getInt("maxFrag"), Cshr.MAX_FRAG)
        assertEquals("VIDEO_FRAME 头长", p.getInt("frameHeaderSize"), Cshr.FRAME_HEADER_SIZE)
        assertEquals("INPUT 长", p.getInt("inputSize"), Cshr.INPUT_SIZE)
        assertEquals("VIDEO_CONFIG 长", p.getInt("configSize"), Cshr.CONFIG_SIZE)
    }

    @Test
    fun videoConfigRoundTrips() {
        val p = root.getJSONObject("proto").getJSONObject("videoConfig")
        val buf = hex(p.getString("hex"))
        assertEquals(Cshr.CONFIG_SIZE, buf.size)

        val c = Cshr.decodeConfig(buf)
        assertEquals(p.getInt("width"), c.width)
        assertEquals(p.getInt("height"), c.height)
        assertEquals(p.getInt("bitrate"), c.bitrate)
        assertEquals(p.getInt("fps"), c.fps)
        assertEquals(p.getInt("gopFrames"), c.gopFrames)
        assertEquals(p.getInt("codec"), c.codec)
        assertEquals(p.getInt("profile"), c.profile)

        // 编回去必须逐字节相同（字节序错了这里会立刻炸）
        assertArrayEquals(buf, Cshr.encodeConfig(c))
    }

    @Test
    fun inputEncodesSameBytes() {
        val p = root.getJSONObject("proto").getJSONObject("input")
        val want = hex(p.getString("hex"))
        val got = Cshr.encodeInput(
            p.getInt("action"), p.getInt("pointerId"), p.getInt("x"), p.getInt("y"), p.getInt("keyCode"),
        )
        assertArrayEquals(want, got)
        assertEquals(Cshr.INPUT_SIZE, got.size)
    }

    @Test
    fun keyframeReqEncodesSameBytes() {
        val p = root.getJSONObject("proto").getJSONObject("keyframeReq")
        val want = hex(p.getString("hex"))
        val got = Cshr.encodeKeyframeReq(p.getInt("requestSeq"))
        assertArrayEquals(want, got)
    }

    @Test
    fun csdExtractionMatchesPython() {
        val p = root.getJSONObject("proto").getJSONObject("csd")
        val input = hex(p.getString("inputHex"))
        val got = Cshr.extractCsd(input, Cshr.CODEC_H264)

        assertEquals("CSD 长度", p.getInt("expectLen"), got.size)
        assertEquals("CSD 内容", p.getString("expectSha256"), sha256(got))
        assertArrayEquals(hex(p.getString("expectHex")), got)
    }

    @Test
    fun splitFrameMatchesPython() {
        val p = root.getJSONObject("proto").getJSONObject("split")
        val nal = hex(p.getString("nalHex"))
        val want = p.getJSONArray("fragHex")
        val wantSha = p.getJSONArray("fragSha256")

        val got = Cshr.splitFrame(
            ptsUs = p.getLong("ptsUs"),
            frameSeq = p.getInt("frameSeq"),
            nal = nal,
            maxFrag = p.getInt("maxFrag"),
        )

        assertEquals("分片数", want.length(), got.size)
        for (i in got.indices) {
            assertEquals("第 $i 片", wantSha.getString(i), sha256(got[i]))
            assertArrayEquals("第 $i 片字节", hex(want.getString(i)), got[i])
        }

        // 拼回去必须还原原始帧
        val joined = ByteArray(got.sumOf { it.size - Cshr.FRAME_HEADER_SIZE })
        var at = 0
        for (f in got) {
            val len = f.size - Cshr.FRAME_HEADER_SIZE
            System.arraycopy(f, Cshr.FRAME_HEADER_SIZE, joined, at, len)
            at += len
        }
        assertArrayEquals("拼回原帧", nal, joined)
    }

    @Test
    fun envelopeMatchesPython() {
        val e = root.getJSONObject("proto").getJSONObject("envelope")

        assertEquals("帧头长度", e.getInt("headerSize"), CshrFrame.HEADER_SIZE)
        assertEquals("载荷上限", e.getInt("maxPayload"), CshrFrame.MAX_PAYLOAD)
        assertArrayEquals("magic", hex(e.getString("magicHex")), CshrFrame.MAGIC)

        val payload = hex(e.getString("payloadHex"))
        val want = hex(e.getString("hex"))
        val got = CshrFrame.encode(
            e.getInt("type"), e.getInt("seq"), payload, e.getInt("flags"),
        )
        assertArrayEquals("信封字节", want, got)

        val f = CshrFrame.decode(want)
        assertEquals("type", e.getInt("type"), f.type)
        assertEquals("seq", e.getInt("seq"), f.seq)
        assertEquals("flags", e.getInt("flags"), f.flags)
        assertEquals("version", e.getInt("version"), f.version)
        assertArrayEquals("payload", payload, f.payload)

        val names = e.getJSONObject("typeNames")
        assertEquals(CshrFrame.HELLO, names.getInt("HELLO"))
        assertEquals(CshrFrame.HELLO_ACK, names.getInt("HELLO_ACK"))
        assertEquals(CshrFrame.VIDEO_CONFIG, names.getInt("VIDEO_CONFIG"))
        assertEquals(CshrFrame.VIDEO_FRAME, names.getInt("VIDEO_FRAME"))
        assertEquals(CshrFrame.INPUT, names.getInt("INPUT"))
        assertEquals(CshrFrame.KEYFRAME_REQ, names.getInt("KEYFRAME_REQ"))
        assertEquals(CshrFrame.HEARTBEAT, names.getInt("HEARTBEAT"))
        assertEquals(CshrFrame.HEARTBEAT_ACK, names.getInt("HEARTBEAT_ACK"))
        assertEquals(CshrFrame.ERROR, names.getInt("ERROR"))
    }

    // ------------------------------------------------------------ 重组器

    @Test
    fun assemblerMatchesPythonOnAllCases() {
        val cases = root.getJSONArray("cases")
        assertTrue("向量为空", cases.length() > 0)

        for (ci in 0 until cases.length()) {
            val c = cases.getJSONObject(ci)
            val name = c.getString("name")
            val asm = FrameAssembler(
                codec = c.getInt("codec"),
                ordered = c.getBoolean("ordered"),
            )

            val steps = c.getJSONArray("steps")
            for (si in 0 until steps.length()) {
                val st = steps.getJSONObject(si)
                val where = "$name 第 $si 片"
                val (frame, keyReq) = asm.push(hex(st.getString("payloadHex")))

                if (st.isNull("frame")) {
                    assertNull("$where：不该产出帧", frame)
                } else {
                    val f = st.getJSONObject("frame")
                    assertNotNull("$where：应产出帧", frame)
                    val got = frame!!
                    assertEquals("$where frameSeq", f.getInt("frameSeq"), got.frameSeq)
                    assertEquals("$where ptsUs", f.getLong("ptsUs"), got.ptsUs)
                    assertEquals("$where fragCount", f.getInt("fragCount"), got.fragCount)
                    assertEquals("$where isEntry", f.getBoolean("isEntry"), got.isEntry)
                    assertEquals("$where hasSps", f.getBoolean("hasSps"), got.hasSps)
                    assertEquals("$where nalLen", f.getInt("nalLen"), got.nal.size)
                    assertEquals("$where nal 内容", f.getString("nalSha256"), sha256(got.nal))
                }

                if (st.isNull("keyReq")) {
                    assertNull("$where：不该请求 IDR", keyReq)
                } else {
                    assertNotNull("$where：应请求 IDR", keyReq)
                    assertEquals("$where requestSeq", st.getInt("keyReq"), leInt(keyReq!!))
                }
            }

            // flush：挂着的半帧要被判死
            val tail = asm.flush()
            if (c.isNull("flushKeyReq")) {
                assertNull("$name flush 不该请求 IDR", tail)
            } else {
                assertNotNull("$name flush 应请求 IDR", tail)
                assertEquals("$name flush requestSeq", c.getInt("flushKeyReq"), leInt(tail!!))
            }

            val e = c.getJSONObject("expectStats")
            val s = asm.stats
            assertEquals("$name framesOk", e.getInt("framesOk"), s.framesOk)
            assertEquals("$name framesDroppedIncomplete", e.getInt("framesDroppedIncomplete"), s.framesDroppedIncomplete)
            assertEquals("$name framesLost", e.getInt("framesLost"), s.framesLost)
            assertEquals("$name framesSkipped", e.getInt("framesSkipped"), s.framesSkipped)
            assertEquals("$name fragsLate", e.getInt("fragsLate"), s.fragsLate)
            assertEquals("$name fragsDup", e.getInt("fragsDup"), s.fragsDup)
            assertEquals("$name fragsBad", e.getInt("fragsBad"), s.fragsBad)
            assertEquals("$name fragsGap", e.getInt("fragsGap"), s.fragsGap)
            assertEquals("$name keyframeReqs", e.getInt("keyframeReqs"), s.keyframeReqs)
            assertEquals("$name rootFrames", e.getInt("rootFrames"), s.rootFrames)
        }
    }

    @Test
    fun oversizedFragmentIsRejected() {
        val p = root.getJSONArray("cases")
        for (i in 0 until p.length()) {
            if (p.getJSONObject(i).getString("name") != "oversize_frag") continue
            val c = p.getJSONObject(i)
            val asm = FrameAssembler(codec = c.getInt("codec"), ordered = c.getBoolean("ordered"))
            val st = c.getJSONArray("steps").getJSONObject(0)
            val (frame, keyReq) = asm.push(hex(st.getString("payloadHex")))
            assertNull(frame)
            assertNull(keyReq)
            assertEquals(1, asm.stats.fragsBad)
            return
        }
        error("向量里没有 oversize_frag 用例")
    }
}
