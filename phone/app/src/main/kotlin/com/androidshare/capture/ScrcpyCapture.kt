package com.androidshare.capture

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.androidshare.transport.CshrLog as Log
import com.androidshare.video.Cshr
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 手机侧屏幕采集：用 scrcpy-server（v5.2）替代 MediaProjection → VirtualDisplay → MediaCodec。
 *
 * 链路形态：
 *   1. 从 assets 释放 `scrcpy-server.jar` 到私有目录，root 拷到 /data/local/tmp（SELinux 最宽松）；
 *      两边大小一致就跳过拷贝（每次重连不再重复拷 700KB、也不再额外起 su）；
 *   2. 建 abstract unix socket `scrcpy_<scid>`：先试 App 建 LocalServerSocket、server 反向 connect
 *      （scrcpy 默认的 tunnel_forward=false 形态）；6 秒没等到就换成 server 监听、App 去连
 *      （tunnel_forward=true），两种权限方向总有一个能通；
 *   3. root 起 `app_process / com.genymobile.scrcpy.Server 5.2 scid=...`；
 *   4. 视频 socket 上按 scrcpy 协议读：
 *        u32 codec id（"h264"）→ 之后是 12 字节包头：
 *          · session 包（首 bit=1）：flags, width, height
 *          · media 包：u64 ptsAndFlags（bit62=config, bit61=key）+ u32 size + payload
 *      每帧经 [onSample] 交给原来的 CshrFrame 分片 / 平板解码链路。
 *
 * 控制（触摸/按键）走 scrcpy 的 control 通道（视频之后 server 连进来的第二条 socket，control=true）：
 *   - 触摸：INJECT_TOUCH_EVENT，DOWN/MOVE/UP 实时发（拖动不再是"抬手后回放一段"）；
 *   - 按键：INJECT_KEYCODE；
 *   - 对端要 IDR：发 RESET_VIDEO，server 重启编码器 → 立刻得到新 CSD + IDR；
 *   - 控制通道没建起来时，服务退回老的 [InputInject]（su -c input ...）兜底。
 *
 * server 异常退出会自己重启（连续失败 [MAX_RESTARTS] 次才报错给上层）。
 */
class ScrcpyCapture(
    private val ctx: Context,
    private val scid: Int,
    private val maxSize: Int,
    private val maxFps: Int,
    private val bitRate: Int,
    /** scrcpy 没有「按需插 IDR」的控制消息，除了 RESET_VIDEO 外还能靠缩短 GOP（秒）兜底。 */
    private val iframeIntervalSec: Int = 1,
    private val onSession: (width: Int, height: Int) -> Unit,
    private val onSample: (ptsUs: Long, seq: Int, nal: ByteArray, isKey: Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {

    @Volatile private var running = false
    private var server: LocalServerSocket? = null
    private var sock: LocalSocket? = null
    @Volatile private var controlSock: LocalSocket? = null
    @Volatile private var controlOut: OutputStream? = null
    private var proc: Process? = null
    private var thread: Thread? = null
    private val controlLock = Any()

    /** 当前 scrcpy 会话（视频）宽高。控制通道要求触摸坐标 + screenW/screenH 都按这个尺寸给。 */
    @Volatile var sessionWidth = 0
        private set
    @Volatile var sessionHeight = 0
        private set

    /** 控制通道是否已就绪（没就绪时上层退回 InputInject）。 */
    val controlReady: Boolean get() = controlOut != null

    /** 编码器给的 SPS/PPS（config 包），缓存后在每个关键帧前面补一份。 */
    @Volatile private var csd: ByteArray? = null
    private var seq = 0

    /** 连续失败次数：流起来就清零，连续超过 [MAX_RESTARTS] 次才报 onError。 */
    private var fails = 0
    @Volatile private var lastResetAt = 0L

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "as-scrcpy").also { it.start() }
    }

    fun stop() {
        if (!running) return
        running = false
        detachControl()
        runCatching { sock?.close() }
        sock = null
        runCatching { server?.close() }
        server = null
        thread?.interrupt()
        thread = null
        // kill 放到后台线程，别卡调用方（主线程）最多 2 秒
        Thread({ killServerProc() }, "as-scrcpy-kill").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "scrcpy 采集已停止")
    }

    /**
     * 对端（平板）发 KEYFRAME_REQ 时调这里。
     * scrcpy 没有「请求关键帧」的控制消息，但 RESET_VIDEO 会让 server 重启编码器，
     * 新编码器上来第一帧就是 IDR，顺带一份新 CSD —— 比干等下一个 GOP 快得多。
     * 节流一下（[RESET_MIN_INTERVAL_MS]），避免对端连发请求导致编码器反复重启。
     */
    fun requestKeyFrame() {
        val now = System.currentTimeMillis()
        if (lastResetAt != 0L && now - lastResetAt < RESET_MIN_INTERVAL_MS) {
            Log.i(TAG, "对端请求 IDR：${now - lastResetAt}ms 前刚重置过编码器，节流忽略")
            return
        }
        if (sendControl(ScrcpyControl.resetVideo())) {
            lastResetAt = now
            Log.i(TAG, "对端请求 IDR：已发 RESET_VIDEO，server 重启编码器（马上出新 CSD + IDR）")
        } else {
            Log.i(TAG, "对端请求 IDR：控制通道未就绪，等下一个关键帧（GOP ${iframeIntervalSec}s）")
        }
    }

    /** 发一条触摸事件（坐标按当前会话尺寸给，越界会夹回范围内）。 */
    fun sendTouch(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float): Boolean {
        val sw = sessionWidth
        val sh = sessionHeight
        if (sw <= 0 || sh <= 0) {
            // MOVE 每帧都有，只记按下/抬起，免得刷屏
            if (action != ScrcpyControl.ACTION_MOVE) {
                Log.w(TAG, "触摸注入缺会话尺寸（${sw}x$sh），本帧丢弃 action=$action")
            }
            return false
        }
        val ok = sendControl(
            ScrcpyControl.touch(
                action = action,
                pointerId = pointerId,
                x = x.coerceIn(0, sw - 1),
                y = y.coerceIn(0, sh - 1),
                screenW = sw,
                screenH = sh,
                pressure = pressure,
            ),
        )
        if (!ok && action != ScrcpyControl.ACTION_MOVE) {
            Log.w(TAG, "触摸注入没发出去 action=$action（控制通道${if (controlOut != null) "在" else "已没了"}）")
        }
        return ok
    }

    /** 发一次按键（DOWN + UP）。keyCode 用 AOSP KeyEvent 编号。 */
    fun sendKeycode(keyCode: Int): Boolean {
        val down = sendControl(ScrcpyControl.keycode(ScrcpyControl.ACTION_DOWN, keyCode))
        val up = sendControl(ScrcpyControl.keycode(ScrcpyControl.ACTION_UP, keyCode))
        return down && up
    }

    // ------------------------------------------------------------ 主循环

    private fun runLoop() {
        while (running) {
            try {
                ensureServerJar()
                val socketName = "scrcpy_%08x".format(scid)
                val (video, ctrl) = connectServer(socketName)
                sock = video
                attachControl(ctrl)
                Log.i(TAG, "scrcpy-server 已接入（控制通道：${if (ctrl != null) "已连" else "无，输入退回 su input"}）")

                readStream(video.inputStream)
                if (!running) break
                throw IllegalStateException("scrcpy 视频流结束（server 退出或连接断开）")
            } catch (t: Throwable) {
                cleanupAttempt()
                if (!running) {
                    Log.i(TAG, "scrcpy 已停止：${t.message}")
                    return
                }
                fails++
                Log.e(TAG, "scrcpy 失败（连续第 $fails 次）：${t.message ?: t.javaClass.simpleName}")
                if (fails > MAX_RESTARTS) {
                    onError(t.message ?: t.javaClass.simpleName)
                    return
                }
                val delay = (fails * RESTART_DELAY_MS).toLong().coerceAtMost(3000L)
                Log.w(TAG, "scrcpy-server 异常退出，${delay}ms 后自动重启（第 $fails 次重试）")
                try {
                    Thread.sleep(delay)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    /** 一次尝试失败后的收摊：关控制通道/视频 socket/监听、杀残留 server。 */
    private fun cleanupAttempt() {
        detachControl()
        runCatching { sock?.close() }
        sock = null
        runCatching { server?.close() }
        server = null
        killServerProc()
    }

    /**
     * 建立与 scrcpy-server 的 socket 连接，返回（视频 socket，控制 socket 或 null）。
     * 方式 A（默认）：App 建 [LocalServerSocket]，server 反向 `connect()` 过来（先 video 后 control）；
     * 方式 B（兜底）：server 用 `LocalServerSocket` 监听，App [LocalSocket.connect] 两次（先 video 后 control）。
     * 两个方向受 SELinux 约束不同，A 不通就换 B。
     */
    private fun connectServer(socketName: String): Pair<LocalSocket, LocalSocket?> {
        // --- 方式 A ---
        val ss = LocalServerSocket(socketName)
        server = ss
        startServer(socketName, tunnelForward = false)
        Log.i(TAG, "方式A：等 scrcpy-server 反向接入 $socketName …")
        val accepted = acceptWithTimeout(ss, 6000)
        if (accepted != null) {
            Log.i(TAG, "方式A：scrcpy-server 视频通道已连入")
            // audio=false，所以 video 之后紧跟着连进来的就是 control
            val ctrl = acceptWithTimeout(ss, 3000)
            if (ctrl == null) Log.w(TAG, "方式A：3 秒内没等到控制通道接入，输入退回 su input")
            return accepted to ctrl
        }

        Log.w(TAG, "方式A 6 秒内没等到接入，改方式B（server 监听、App 去连）")
        killServerProc()
        runCatching { ss.close() }
        server = null
        if (!running) throw IllegalStateException("已停止")

        // --- 方式 B ---
        startServer(socketName, tunnelForward = true)
        val video = connectRetry(socketName, 8000)
            ?: throw IllegalStateException("scrcpy-server 没就绪（方式A/B 都没连上）")
        Log.i(TAG, "方式B：已连上 scrcpy-server 的视频通道")
        val ctrl = connectRetry(socketName, 3000)
        if (ctrl == null) Log.w(TAG, "方式B：3 秒内没连上控制通道，输入退回 su input")
        return video to ctrl
    }

    private fun connectRetry(socketName: String, timeoutMs: Long): LocalSocket? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running && System.currentTimeMillis() < deadline) {
            try {
                val s = LocalSocket()
                s.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                return s
            } catch (_: Throwable) {
                Thread.sleep(200)
            }
        }
        return null
    }

    private fun acceptWithTimeout(ss: LocalServerSocket, timeoutMs: Long): LocalSocket? {
        val done = CountDownLatch(1)
        val holder = arrayOfNulls<LocalSocket>(1)
        Thread({
            try {
                holder[0] = ss.accept()
                done.countDown()
            } catch (_: Throwable) {
            }
        }, "as-scrcpy-accept").apply {
            isDaemon = true
            start()
        }
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
        return holder[0]
    }

    private fun startServer(socketName: String, tunnelForward: Boolean): Process {
        val cmd = "CLASSPATH=$TMP_JAR app_process / com.genymobile.scrcpy.Server $SERVER_VERSION" +
            " scid=%08x".format(scid) +
            " tunnel_forward=$tunnelForward video=true audio=false control=true" +
            " video_codec=h264 video_source=display" +
            " max_size=$maxSize max_fps=$maxFps video_bit_rate=$bitRate" +
            " video_codec_options=i-frame-interval=$iframeIntervalSec" +
            " send_device_meta=false send_dummy_byte=false send_frame_meta=true send_stream_meta=true" +
            " power_on=false cleanup=false log_level=info"
        Log.i(TAG, "启动 scrcpy-server：$cmd")
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        proc = p
        Thread({
            try {
                p.inputStream.bufferedReader().forEachLine { Log.i(SRV_TAG, it) }
            } catch (_: Throwable) {
            }
        }, "as-scrcpy-log").apply {
            isDaemon = true
            start()
        }
        return p
    }

    // ------------------------------------------------------------ 控制通道

    /** 把 control socket 挂上：发送走 [controlOut]，另起线程把 server 回过来的设备消息读走。 */
    private fun attachControl(ctrl: LocalSocket?) {
        if (ctrl == null) return
        val out = runCatching { ctrl.outputStream }.getOrNull()
        if (out == null) {
            runCatching { ctrl.close() }
            return
        }
        controlSock = ctrl
        controlOut = out
        Thread({
            try {
                val ins = ctrl.inputStream
                val buf = ByteArray(4096)
                while (running && ins.read(buf) >= 0) {
                    // server 会从控制通道回设备消息（剪贴板等），这里只读走、不处理
                }
                if (running) Log.w(TAG, "控制通道被对端关闭")
            } catch (t: Throwable) {
                if (running) Log.i(TAG, "控制通道读取结束：${t.message}")
            } finally {
                if (controlSock === ctrl) {
                    controlOut = null
                    controlSock = null
                }
            }
        }, "as-scrcpy-ctrl").apply {
            isDaemon = true
            start()
        }
    }

    private fun detachControl() {
        controlOut = null
        runCatching { controlSock?.close() }
        controlSock = null
    }

    private fun sendControl(msg: ByteArray): Boolean {
        val out = controlOut ?: return false
        return try {
            synchronized(controlLock) {
                out.write(msg)
                out.flush()
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "控制消息发送失败：${t.message}")
            false
        }
    }

    // ------------------------------------------------------------ 视频流

    private fun readStream(raw: InputStream) {
        val din = DataInputStream(raw.buffered(1 shl 16))
        val codecId = din.readInt()
        Log.i(TAG, "codec id=0x%08x".format(codecId))
        if (codecId == 0) throw IllegalStateException("scrcpy 拒绝提供视频流（codec id=0）")
        if (codecId != CODEC_ID_H264) Log.w(TAG, "非 H.264 codec id=0x%08x，仍按 H.264 解析".format(codecId))
        fails = 0 // 流已经出数据：连续失败计数清零

        // 每 2 秒报一次真实出帧率/码率：验证 scrcpy 编码器是不是在按 30fps 出、码率有没有顶到上限
        var frames = 0L
        var bytes = 0L
        var markMs = System.currentTimeMillis()
        var markFrames = 0L
        var markBytes = 0L
        var keys = 0L

        while (running) {
            // 每个包的前 4 字节：session 包最高位=1；media 包最高位=0（bit30=config, bit29=key, 低位是 pts 高位）
            val a = din.readInt()
            if (a < 0) {
                val w = din.readInt()
                val h = din.readInt()
                csd = null
                sessionWidth = w
                sessionHeight = h
                Log.i(TAG, "会话 ${w}x$h（clientResized=${(a and 1) != 0}）")
                onSession(w, h)
                continue
            }
            val b = din.readInt()
            val size = din.readInt()
            val config = (a and 0x40000000) != 0
            val key = (a and 0x20000000) != 0
            val pts = ((a.toLong() and 0x1FFFFFFFL) shl 32) or (b.toLong() and 0xFFFFFFFFL)
            if (size < 0 || size > MAX_PACKET) throw IllegalStateException("非法包长：$size")
            val payload = ByteArray(size)
            din.readFully(payload)

            if (config) {
                csd = payload
                Log.i(TAG, "拿到 CSD ${size} 字节：${hexHead(payload)}")
                continue
            }
            val base = csd
            val nal = if (key && base != null && Cshr.extractCsd(payload, Cshr.CODEC_H264).isEmpty()) {
                base + payload
            } else {
                payload
            }
            val s = seq
            seq = if (seq == Int.MAX_VALUE) 0 else seq + 1
            onSample(pts, s, nal, key)

            frames++
            bytes += nal.size
            if (key) keys++
            val now = System.currentTimeMillis()
            val span = now - markMs
            if (span >= 2000) {
                val df = frames - markFrames
                val db = bytes - markBytes
                Log.i(
                    TAG,
                    "帧统计：%.1f fps  %.0f kbps  累计 %d 帧 / %d 关键帧".format(
                        df * 1000.0 / span, db * 8.0 / span, frames, keys,
                    ),
                )
                markMs = now
                markFrames = frames
                markBytes = bytes
            }
        }
    }

    // ------------------------------------------------------------ 工具

    /** 释放 assets 里的 server jar 并放到 /data/local/tmp；两边大小一致就跳过拷贝。 */
    private fun ensureServerJar() {
        val localJar = File(ctx.filesDir, ASSET_JAR)
        val assetSize = runCatching { ctx.assets.openFd(ASSET_JAR).use { it.length } }.getOrDefault(-1L)
        if (localJar.length() <= 0 || (assetSize > 0 && localJar.length() != assetSize)) {
            copyAsset(ASSET_JAR, localJar)
        } else {
            Log.i(TAG, "沿用已释放的 ${localJar.absolutePath} ${localJar.length()} 字节")
        }
        // 一次 su 搞定：/data/local/tmp 里的副本大小对得上就什么都不做
        val size = localJar.length()
        val cmd = "s=\$(stat -c %s $TMP_JAR 2>/dev/null || echo 0); " +
            "if [ \"\$s\" != \"$size\" ]; then cp -f '${localJar.absolutePath}' $TMP_JAR && chmod 644 $TMP_JAR && echo copied; " +
            "else echo reused; fi"
        execRoot(cmd)
    }

    private fun copyAsset(name: String, dst: File) {
        ctx.assets.open(name).use { ins ->
            dst.outputStream().use { out -> ins.copyTo(out, 64 * 1024) }
        }
        Log.i(TAG, "已释放 ${dst.absolutePath} ${dst.length()} 字节")
    }

    private fun execRoot(cmd: String): String {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            runCatching { p.destroy() }
            Log.w(TAG, "root 命令超时：$cmd")
            return "超时"
        }
        val out = runCatching { p.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
        if (out.isNotEmpty()) Log.i(TAG, "root: $out")
        return out
    }

    private fun killServerProc() {
        val p = proc
        proc = null
        runCatching { p?.destroy() }
        runCatching {
            val k = ProcessBuilder("su", "-c", "pkill -f com.genymobile.scrcpy.Server").start()
            k.waitFor(2, TimeUnit.SECONDS)
        }
    }

    private fun hexHead(b: ByteArray, n: Int = 16): String =
        b.take(n).joinToString(" ") { "%02x".format(it) }

    companion object {
        private const val TAG = "AndroidShareScrcpy"
        private const val SRV_TAG = "AndroidShareScrcpySrv"
        private const val SERVER_VERSION = "5.2"
        private const val ASSET_JAR = "scrcpy-server.jar"
        private const val TMP_JAR = "/data/local/tmp/as_scrcpy.jar"
        private const val CODEC_ID_H264 = 0x68323634
        private const val MAX_PACKET = 16 * 1024 * 1024

        /** server 连续失败这么多次就放弃、上报 onError（流起来会清零）。 */
        private const val MAX_RESTARTS = 6
        private const val RESTART_DELAY_MS = 800

        /** 两次 RESET_VIDEO 的最小间隔。 */
        private const val RESET_MIN_INTERVAL_MS = 800L
    }
}