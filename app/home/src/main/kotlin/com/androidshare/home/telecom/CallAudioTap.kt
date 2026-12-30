package com.androidshare.home.telecom

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.telephony.TelephonyManager
import com.androidshare.home.FileLog
import com.androidshare.transport.CshrFrame
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 手机侧的通话音频采集。
 *
 * 平板那头要听见对方，只能由手机把通话下行取出来推过去。这段 PCM 普通 App 取不到：
 * `VOICE_DOWNLINK` 压在 `CAPTURE_AUDIO_OUTPUT` 之下，是 signature|privileged 权限。
 *
 * 取法走 [RootTap]：用一个 uid=0 的 app_process 进程去开 AudioRecord（audioserver 对
 * root 直接放行），PCM 经 127.0.0.1 回传给本进程。这样不用把 APK 刷成 priv-app、不用重启。
 * 万一 root 那条路没起来（没 root / 被策略拦），退回本进程直采 —— 那只有在 apk 真的被
 * 装成 priv-app 时才开得动。
 *
 * 触发不用 TelephonyCallback 了：手机上 READ_PHONE_STATE 没授权时该回调静默不派发
 * （2026-12-30 实测 granted=false，日志里十九条"已挂上状态监听"，通话时一条采集日志都没有）。
 * 改成 500ms 轮询 callState + AudioManager.mode，两者都不依赖那个权限也能读到。
 */
object CallAudioTap {
    private const val TAG = "AndroidShareAudio"

    /** 16k 单声道 16bit，20ms 正好一帧 640 字节，和平板侧 AudioTrack 参数一一对应。 */
    const val SAMPLE_RATE = 16000
    const val BYTES_PER_FRAME = 640

    private const val TAP_PORT = 7399
    private const val ACCEPT_TIMEOUT_MS = 4000
    private const val POLL_MS = 500L

    @Volatile private var running = false
    private var appCtx: Context? = null
    private var am: AudioManager? = null
    private var prevVoiceVol = -1

    private var server: ServerSocket? = null
    private var proc: Process? = null
    private var reader: Thread? = null
    private var watcher: Thread? = null

    fun enable(ctx: Context) {
        appCtx = ctx.applicationContext
        if (watcher != null) return
        watcher = Thread({
            while (true) {
                val on = inCall()
                if (on && !running) runCatching { start() }
                    .onFailure { FileLog.e(TAG, "启动采集失败", it) }
                if (!on && running) runCatching { stop() }
                Thread.sleep(POLL_MS)
            }
        }, "share-call-watch").also { it.start() }
        FileLog.i(TAG, "通话监听已挂上（轮询话务状态与音频模式）")
    }

    /** 通话中判定：先看话务状态（有权限时最准），没权限就退回看音频模式。 */
    private fun inCall(): Boolean {
        val c = appCtx ?: return false
        val cs = runCatching { c.getSystemService(TelephonyManager::class.java)?.callState }
            .getOrNull() ?: TelephonyManager.CALL_STATE_IDLE
        if (cs == TelephonyManager.CALL_STATE_OFFHOOK) return true
        val m = runCatching { am()?.mode }.getOrNull() ?: AudioManager.MODE_NORMAL
        return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION
    }

    @Synchronized
    private fun start() {
        if (running) return
        val ctx = appCtx ?: return
        val srv = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getLoopbackAddress(), TAP_PORT))
            }
        }.getOrNull()
        if (srv == null) {
            FileLog.w(TAG, "本地端口 $TAP_PORT 打不开，本次不采集")
            return
        }
        server = srv
        running = true
        muteLocal()
        val apk = runCatching {
            ctx.packageManager.getApplicationInfo(ctx.packageName, 0).sourceDir
        }.getOrNull()
        val cmd = "CLASSPATH=$apk app_process /system/bin " +
            "com.androidshare.home.telecom.RootTap $TAP_PORT > /data/local/tmp/as_tap.log 2>&1"
        proc = runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)) }
            .onFailure { FileLog.w(TAG, "拉不起 root 采集器：${it.message}") }
            .getOrNull()
        reader = Thread({ pump(srv) }, "share-audio-pump").also { it.start() }
        FileLog.i(TAG, "通话中，开始取下行音频")
    }

    /** 等 root 采集器连过来，接到就按帧往链路推。 */
    private fun pump(srv: ServerSocket) {
        val sock: Socket? = runCatching {
            srv.soTimeout = ACCEPT_TIMEOUT_MS
            srv.accept()
        }.getOrNull()
        if (sock == null) {
            FileLog.w(TAG, "root 采集器 ${ACCEPT_TIMEOUT_MS}ms 内没连上，改用本进程直采")
            server = null
            runCatching { srv.close() }
            direct()
            return
        }
        FileLog.i(TAG, "root 采集器已接入")
        val ins = runCatching { sock.getInputStream() }.getOrNull()
        if (ins != null) {
            val buf = ByteArray(BYTES_PER_FRAME)
            var lastMute = 0L
            while (running) {
                if (!readFully(ins, buf)) break
                CallBus.send(CshrFrame.AUDIO, buf.copyOf())
                // 通话建立时电话栈会把 VOICE_CALL 音量重新设回去，每 2 秒重申一次
                val now = System.currentTimeMillis()
                if (now - lastMute > 2000) {
                    lastMute = now
                    muteLocal()
                }
            }
        }
        runCatching { sock.close() }
        FileLog.i(TAG, "下行音频通路结束")
    }

    private fun readFully(ins: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = runCatching { ins.read(buf, off, buf.size - off) }.getOrDefault(-1)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    /** 兜底：本进程直采。只有在 APK 真被装成 priv-app（权限生效）时才开得动。 */
    private fun direct() {
        val r = open() ?: run {
            FileLog.w(TAG, "本进程也开不了采集源，本次没有下行音频")
            return
        }
        val ok = runCatching {
            r.startRecording()
            r.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        if (!ok) {
            FileLog.w(TAG, "startRecording 失败")
            runCatching { r.release() }
            return
        }
        FileLog.i(TAG, "本进程采集已启动")
        val buf = ByteArray(BYTES_PER_FRAME)
        var lastMute = 0L
        while (running) {
            val n = runCatching { r.read(buf, 0, buf.size) }.getOrDefault(-1)
            if (n > 0) CallBus.send(CshrFrame.AUDIO, if (n == buf.size) buf.copyOf() else buf.copyOf(n))
            val now = System.currentTimeMillis()
            if (now - lastMute > 2000) {
                lastMute = now
                muteLocal()
            }
        }
        runCatching { r.stop() }
        runCatching { r.release() }
    }

    /**
     * 先试下行（只要对方的声音），再退到 VOICE_CALL（双向混音）。
     * 两者都要 signature 权限；都失败说明 priv-app 模块没生效。
     */
    private fun open(): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_DOWNLINK,
            MediaRecorder.AudioSource.VOICE_CALL,
        )
        for (src in sources) {
            val r = runCatching {
                val min = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(min, BYTES_PER_FRAME * 8))
                    .build()
            }.getOrNull()
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) {
                FileLog.i(TAG, "采集源 $src 可用")
                return r
            }
            runCatching { r?.release() }
            FileLog.w(TAG, "采集源 $src 不可用（多为 priv-app 权限未生效）")
        }
        return null
    }

    @Synchronized
    private fun stop() {
        if (!running) return
        running = false
        runCatching { server?.close() }
        server = null
        reader?.let { runCatching { it.join(800) } }
        reader = null
        runCatching { proc?.destroy() }
        proc = null
        // su 起的是 app_process，destroy 只杀到中间的 su，补一枪
        runCatching {
            Runtime.getRuntime().exec(
                arrayOf("su", "-c", "pkill -f com.androidshare.home.telecom.RootTap"),
            )
        }
        restoreLocal()
        FileLog.i(TAG, "通话音频采集停止")
    }

    private fun am(): AudioManager? {
        val c = appCtx ?: return null
        return am ?: (c.getSystemService(Context.AUDIO_SERVICE) as? AudioManager).also { am = it }
    }

    /**
     * 手机本地静音：通话中把 STREAM_VOICE_CALL 压到 0。
     *
     * 用户要的效果是"手机贴耳朵也听不见、只有平板出声"。VOICE_DOWNLINK 取的是调制解调器
     * 下来的原始下行，在音量控制的上游，置 0 只影响本地喇叭。
     */
    @Synchronized
    private fun muteLocal() {
        val a = am() ?: return
        runCatching {
            if (prevVoiceVol < 0) {
                prevVoiceVol = a.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            }
            // Android 12+ 把 STREAM_VOICE_CALL 最低音量夹到 1，setStreamVolume(0) 只得到
            // "最小音量"，贴着耳朵还是能听见。必须走 ADJUST_MUTE 才真正静音。
            a.setStreamVolume(AudioManager.STREAM_VOICE_CALL, 0, 0)
            if (a.getStreamVolume(AudioManager.STREAM_VOICE_CALL) > 0) {
                a.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_MUTE, 0)
            }
        }.onFailure { FileLog.w(TAG, "本地静音失败：${it.message}") }
    }

    /** 通话结束把音量还回去，别把手机永久静音。 */
    @Synchronized
    private fun restoreLocal() {
        val a = am() ?: return
        if (prevVoiceVol >= 0) {
            runCatching {
                a.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, AudioManager.ADJUST_UNMUTE, 0)
                a.setStreamVolume(AudioManager.STREAM_VOICE_CALL, prevVoiceVol, 0)
            }
            FileLog.i(TAG, "本地音量已恢复 $prevVoiceVol")
        }
        prevVoiceVol = -1
    }
}
