package com.androidshare.home.file

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import com.androidshare.home.FileLog

/**
 * 文件互传的入口壳。
 *
 * 真正的窗口现在由 [FileManagerService] 用 WindowManager 挂在最上层 —— 这样它才能
 * 像投屏窗一样飘在桌面和其它 App 之上。这个 Activity 只干两件事：缺「所有文件访问」
 * 时把系统权限页拉起来，然后让服务起窗口、自己立刻退掉。
 *
 * 为什么入口还要留一个 Activity：运行时权限只有 Activity 能申请；纯 Service 里
 * `requestPermissions` 是拿不到回调的。
 */
class FileManagerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!hasAllFiles()) {
            // 老系统（< R）走运行时权限；R 及以上直接跳到「所有文件访问」页
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                launch()
            } else {
                runCatching {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE),
                        REQ_STORAGE,
                    )
                }.onFailure { launch() }
            }
        } else {
            launch()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) launch()
    }

    /** 起服务（它自己会 addView），然后这个壳退场。 */
    private fun launch() {
        runCatching { FileManagerService.start(this) }
            .onFailure { FileLog.w(TAG, "起文件互传服务失败：${it.message}") }
        finish()
    }

    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(true)
        } else {
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    companion object {
        private const val TAG = "AndroidShareFiles"
        private const val REQ_STORAGE = 7401

        /** 首页卡片、桌面入口都走这里。 */
        fun start(ctx: Context) {
            runCatching {
                ctx.startActivity(
                    Intent(ctx, FileManagerActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                )
            }
        }
    }
}
