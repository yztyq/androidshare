package com.androidshare.home.telecom

import com.androidshare.home.FileLog

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import com.androidshare.transport.CshrFrame

/**
 * 手机侧的通话音频采集。
 *
 * 平板那头要听见对方，只能由手机把通话下行音频取出来推过去。普通 App 取不到这段：
 * VOICE_DOWNLINK / VOICE_CALL 压在 CAPTURE_AUDIO_OUTPUT /
 * CAPTURE_VOICE_COMMUNICATION_OUTPUT 之下，是 signature 级权限，`install -g` 授不了，
 * 得靠 Magisk 把本 App 装成 priv-app 并在 privapp-permissions 里放行
 * （模块见仓库 magisk/androidshare-audio/）。
 *
 * 权限没到位时这里静默失败、只打日志，不牵连拨号本身。
 */
object CallAudioTap {
    private const val TAG = "AndroidShareAudio"

    /** 16k 单声道 16bit，20ms 正好一帧 640 字节，和平板侧 AudioTrack 参数一一对应。 */
    const val SAMPLE_RATE = 16000
    const val BYTES_PER_FRAME = 640

    @Volatile private var running = false
    private var rec: AudioRecord? = null
    private var thread: Thread? = null
    private var callback: Any? = null

    /** 静音用：通话中把手机本地听筒压到 0，声音只从平板出。 */
    private var appCtx: Context? = null
    private var am: android.media.AudioManager? = null
    private var prevVoiceVol = -1

    fun enable(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (callback != null) return
        if (Build.VERSION.SDK_INT < 31) {
            FileLog.w(TAG, "系统太旧，拿不到通话状态回调")
            return
        }
        val tm = app.getSystemService(TelephonyManager::class.java) ?: return
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                when (state) {
                    TelephonyManager.CALL_STATE_OFFHOOK -> start()
                    TelephonyManager.CALL_STATE_IDLE -> stop()
                }
            }
        }
        callback = cb
        runCatching { tm.registerTelephonyCallback(app.mainExecutor, cb) }
            .onFailure { FileLog.e(TAG, "注册通话状态监听失败", it) }
        FileLog.i(TAG, "通话音频采集已挂上状态监听")
    }

    @Synchronized
    private fun start() {
        if (running) return
        val r = open() ?: return
        val ok = runCatching {
            r.startRecording()
            r.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        if (!ok) {
            FileLog.w(TAG, "startRecording 失败")
            runCatching { r.release() }
            return
        }
        rec = r
        running = true
        muteLocal()
        thread = Thread({
            val buf = ByteArray(BYTES_PER_FRAME)
            var lastMute = System.currentTimeMillis()
            while (running) {
                val n = runCatching { r.read(buf, 0, buf.size) }.getOrDefault(-1)
                if (n > 0) {
                    // 满帧直接复用缓冲：CshrFrame 组帧时会拷走，不需要再分配
                    CallBus.send(CshrFrame.AUDIO, if (n == buf.size) buf else buf.copyOf(n))
                }
                // 通话建立时电话栈会把 VOICE_CALL 音量重新设回去，所以每 2 秒重申一次。
                // 这里只是本地 AudioManager 调用，不涉及 su，代价可以忽略。
                val now = System.currentTimeMillis()
                if (now - lastMute > 2000) {
                    lastMute = now
                    muteLocal()
                }
            }
        }, "share-audio-tap").also { it.start() }
        FileLog.i(TAG, "通话音频采集中")
    }

    /**
     * 手机本地静音：通话中把 STREAM_VOICE_CALL 压到 0。
     *
     * 用户要的效果是"手机贴耳朵也听不见、只有平板出声"。VOICE_DOWNLINK 是在音量
     * 控制的下游取的，把音量置 0 只影响本地喇叭，不影响推给平板的那一路。
     */
    @Synchronized
    private fun muteLocal() {
        val c = appCtx ?: return
        val a = am ?: (c.getSystemService(Context.AUDIO_SERVICE)
            as? android.media.AudioManager).also { am = it }
        if (a == null) return
        runCatching {
            if (prevVoiceVol < 0) {
                prevVoiceVol = a.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL)
            }
            // Android 12+ 把 STREAM_VOICE_CALL 的最低音量夹到 1，setStreamVolume(0) 只会得到
            // "最小音量"，贴着耳朵还是能听见。必须走 ADJUST_MUTE 才真正静音。
            a.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, 0, 0)
            if (a.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL) > 0) {
                a.adjustStreamVolume(
                    android.media.AudioManager.STREAM_VOICE_CALL,
                    android.media.AudioManager.ADJUST_MUTE, 0
                )
            }
        }.onFailure { FileLog.w(TAG, "本地静音失败：${it.message}") }
    }

    /** 通话结束把音量还回去，别把手机永久静音。 */
    @Synchronized
    private fun restoreLocal() {
        val a = am ?: return
        if (prevVoiceVol >= 0) {
            runCatching {
                a.adjustStreamVolume(
                    android.media.AudioManager.STREAM_VOICE_CALL,
                    android.media.AudioManager.ADJUST_UNMUTE, 0
                )
                a.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, prevVoiceVol, 0)
            }
            FileLog.i(TAG, "本地音量已恢复 $prevVoiceVol")
        }
        prevVoiceVol = -1
    }

    /**
     * 先试下行（只要对方的声音），再退到 VOICE_CALL（双向混音）。
     * 两者都要 signature 权限；都失败说明模块没生效。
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
        thread?.let { runCatching { it.join(400) } }
        thread = null
        rec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        rec = null
        restoreLocal()
        FileLog.i(TAG, "通话音频采集停止")
    }
}
