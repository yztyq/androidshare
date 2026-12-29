package com.androidshare.home

import android.content.Context
import android.os.Build

/**
 * 主界面「设备信息」卡的四行内容。
 *
 * 全部来自 Build / 系统属性，不读任何需要权限的东西 —— 这几行纯展示，
 * 不该为了它去要 READ_PHONE_STATE。
 */
object DeviceInfo {

    /** 「平板 · OPD2601」。这台 TB375FC 刷了 ColorOS，ro.product.model 是 OPD2601。 */
    fun model(ctx: Context): String {
        val form = if (isTablet(ctx)) "平板" else "手机"
        return "$form · ${Build.MODEL}"
    }

    /** ColorOS 17.0.1.201 这类版本串。Build.DISPLAY 在移植 ROM 上就是完整的 OTA 版本号。 */
    fun version(): String = Build.DISPLAY?.takeIf { it.isNotBlank() } ?: Build.VERSION.RELEASE

    /**
     * 「联发科 MT6897」。SOC_MODEL 要 API 31，低版本退到 HARDWARE
     * （MTK 平台这里通常是 mt6897 之类的代号）。
     */
    fun platform(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null
        val vendor = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null
        val chip = soc?.takeIf { it.isNotBlank() } ?: Build.HARDWARE
        val brand = when {
            vendor.isNullOrBlank() -> ""
            vendor.equals("MediaTek", true) -> "联发科 "
            vendor.equals("Qualcomm", true) -> "高通 "
            else -> "$vendor "
        }
        return brand + chip
    }

    /** 「5.15.153」：os.version 形如 5.15.153-android13-8-xxxx，取第一段。 */
    fun kernel(): String {
        val v = System.getProperty("os.version").orEmpty()
        return v.substringBefore('-').ifBlank { v }
    }

    /** 只看最小宽度：>=600dp 一律当平板，别再叠 screenLayout 位运算，容易把优先级搞错。 */
    fun isPad(ctx: Context): Boolean =
        ctx.resources.configuration.smallestScreenWidthDp >= 600

    private fun isTablet(ctx: Context): Boolean = isPad(ctx)
}
