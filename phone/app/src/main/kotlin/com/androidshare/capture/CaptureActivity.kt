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

        // 通信共享的权限先要一遍。只问一次：被拒之后还反复弹窗，用户会以为程序坏了，
        // 而 PhoneTelephony 内部每处都自带权限检查，缺权限只是对应功能降级。
        if (!permAsked && !permsGranted()) {
            permAsked = true
            @Suppress("DEPRECATION")
            requestPermissions(PhoneTelephony.PERMISSIONS, REQ_PERMS)
            return
        }

        goCapture()
    }

    private fun permsGranted(): Boolean = PhoneTelephony.PERMISSIONS.all {
        checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return

        val missing = PhoneTelephony.PERMISSIONS.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            setStatus("通信权限已齐，继续投屏授权")
        } else {
            // 短信/通话这些被拒，投屏照样能用，别在这里拦死
            setStatus("缺 ${missing.size} 项权限，相关功能会降级：\n" +
                missing.joinToString("、") { it.substringAfterLast('.') })
        }
        goCapture()
    }

    private fun goCapture() {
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
        private const val REQ_PERMS = 1002

        // PC 侧 tools/display-check/recv.py 的默认端口
        private const val DEFAULT_PORT = 7301

        private var pendingHost = ""
        private var pendingPort = DEFAULT_PORT

        /** 权限只问一次，跨 Activity 重建保留。 */
        private var permAsked = false
    }
}
