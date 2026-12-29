package com.androidshare.demo

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.FrameLayout
import com.androidshare.video.Cshr
import com.androidshare.video.DisplayShareView
import com.androidshare.video.VideoConfig

/**
 * 自环演示：没有手机、没有传输层、没有网络，纯本机把「编码 → 分片 → 重组 →
 * 解码 → 上屏」跑一遍。
 *
 * 跑起来应该看到彩色竖条纹横向移动、一条亮线向下移动。如果黑屏，先看
 * `adb logcat -s AndroidShareLoop AndroidShare`。
 *
 * 这个界面刻意做得很素：它只验证投屏链路，不承担 UI 演示。
 */
class MainActivity : Activity() {

    private lateinit var view: DisplayShareView
    private var source: LoopbackSource? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val cfg = VideoConfig(
            width = 1280,
            height = 720,
            bitrate = 2_000_000,
            fps = 15,
            gopFrames = 30,
            codec = Cshr.CODEC_H264,
            profile = Cshr.PROFILE_BASELINE,
        )

        view = DisplayShareView(this)
        view.config = cfg
        view.keepScreenOn = true

        findViewById<FrameLayout>(R.id.root).addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val src = LoopbackSource(view, cfg)
        source = src

        // 平板侧判死之后要一个 IDR —— 自环里直接让编码器插一帧
        view.onKeyframeReq = { req ->
            Log.i(TAG, "平板侧请求 IDR，requestSeq=${leInt(req)}")
            src.requestSyncFrame()
        }

        // 自环没人消费输入，只记一笔，证明触摸回流这半分链接到了
        view.onInput = { bytes ->
            Log.d(TAG, "输入回流 ${bytes.size} 字节 action=${bytes[0].toInt() and 0xFF}")
        }

        src.start()
    }

    override fun onResume() {
        super.onResume()
        source?.start()
    }

    override fun onPause() {
        source?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        source?.stop()
        source = null
        super.onDestroy()
    }

    private fun leInt(b: ByteArray): Int =
        if (b.size < 4) -1
        else (b[0].toInt() and 0xFF) or
            ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or
            ((b[3].toInt() and 0xFF) shl 24)

    companion object {
        private const val TAG = "AndroidShare"
    }
}
