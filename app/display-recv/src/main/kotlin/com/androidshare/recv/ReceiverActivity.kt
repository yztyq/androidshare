package com.androidshare.recv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log

/**
 * 投屏的入口页 —— 现在已经没有界面了。
 *
 * 起初这里是全屏播放手机画面，问题是平板被占死：投屏期间别的应用都用不了。
 * 现在画面改由 [MirrorService] 的悬浮窗显示，这个 Activity 只做一件事：
 * 把服务拉起来，然后立刻退掉，让平板回到原来的界面。
 *
 * 留着它是因为主界面与旧版本都用这个组件名启动投屏，删掉会留下断链。
 */
class ReceiverActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
        Log.i(TAG, "进入投屏入口，拉起悬浮窗服务 port=$port")
        startForegroundService(MirrorService.startIntent(this, port))
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // 单实例：重复点「投屏」只把服务再叫一次，不会重复 bind 端口
        startForegroundService(MirrorService.startIntent(this, intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT))
        finish()
    }

    companion object {
        private const val TAG = "AndroidShareRecv"

        /** 主界面传进来的端口。 */
        const val EXTRA_PORT = "port"

        private const val DEFAULT_PORT = 7301
    }
}
