package com.androidshare.capture

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 采集端入口：填目标地址 → 请求投屏授权 → 起前台服务。
 *
 * 注意 Android 14 起每次投屏都必须重新请求授权，系统不给「记住上次选择」，
 * 所以这个 Activity 每次都走一次 `createScreenCaptureIntent()`。
 */
class CaptureActivity : Activity() {

    private lateinit var hostEdit: EditText
    private lateinit var portEdit: EditText
    private lateinit var status: TextView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_capture)

        hostEdit = findViewById(R.id.host)
        portEdit = findViewById(R.id.port)
        status = findViewById(R.id.status)
        startBtn = findViewById(R.id.btn_start)
        stopBtn = findViewById(R.id.btn_stop)

        portEdit.setText(DEFAULT_PORT.toString())

        startBtn.setOnClickListener { requestCapture() }
        stopBtn.setOnClickListener {
            startService(ScreenCaptureService.stopIntent(this))
            setStatus("已请求停止")
        }
    }

    private fun requestCapture() {
        val host = hostEdit.text.toString().trim()
        if (host.isEmpty()) {
            setStatus("先填接收端 IP")
            return
        }
        val port = portEdit.text.toString().trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            setStatus("端口要在 1..65535")
            return
        }

        pendingHost = host
        pendingPort = port

        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return

        if (resultCode != RESULT_OK || data == null) {
            setStatus("用户取消了投屏授权")
            return
        }

        val intent = ScreenCaptureService.startIntent(this, resultCode, data, pendingHost, pendingPort)
        if (Build.VERSION.SDK_INT >= 26) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
        setStatus("已启动，投屏到 $pendingHost:$pendingPort\n看日志：adb logcat -s AndroidShareCap AndroidShareLink")
        Log.i(TAG, "已请求启动采集服务 → $pendingHost:$pendingPort")
    }

    private fun setStatus(s: String) {
        status.text = s
        Log.i(TAG, s.replace("\n", " | "))
    }

    companion object {
        private const val TAG = "AndroidShareCap"
        private const val REQ_CAPTURE = 1001

        // PC 侧 tools/display-check/recv.py 的默认端口
        private const val DEFAULT_PORT = 7301

        private var pendingHost = ""
        private var pendingPort = DEFAULT_PORT
    }
}
