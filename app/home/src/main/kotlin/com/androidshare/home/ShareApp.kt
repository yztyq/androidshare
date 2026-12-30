package com.androidshare.home

import android.app.Application
import com.androidshare.auth.Pairing
import com.androidshare.home.cast.CastAgent
import com.androidshare.home.diag.MainWatchdog
import com.androidshare.home.telecom.PhoneAccounts
import com.androidshare.pair.PairStore

/**
 * 进程入口：把设置里的热点口令灌进 [Pairing]。
 *
 * 这件事**不能放在 `HomeActivity.onCreate`**。接收端和服务不是从 HomeActivity 起的：
 * 系统恢复 Activity、通知栏入口、`am start`、甚至崩溃后重启，都可能直接拉起
 * `ReceiverActivity` 或 `ScreenCaptureService`。那时候口令还是默认值，而手机侧
 * 用的是用户改过的值——两端各自算得出 PSK，就是算不到一起去，表现为"连上了但
 * 立刻断开"，且日志里只有一句认证失败。
 *
 * Application.onCreate 在进程初始化时恰好执行一次，任何入口都绕过不了。
 */
class ShareApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // 进程一起来就把文件日志挂上：红魔那台机器 logcat 读不出来，
        // 不落盘的话出了事只能靠猜。
        FileLog.init(this)

        val settings = AppSettings(this)
        val pairKey = PairStore(this).pairKey()

        // 配对过：热点口令跟着配对密钥走，两端算出来是同一串，
        // 于是"配对完成 → 点卡片就能开通道"，不用再有人去同步口令。
        if (pairKey != null) {
            val pwd = Pairing.apPassphrase(pairKey)
            if (settings.apPassphrase != pwd) settings.apPassphrase = pwd
        }

        // 口令跟随设置；空值由 Pairing.use 自己回落到默认
        Pairing.use(settings.apPassphrase)

        // 配对过就用配对密钥，没配对才走口令派生。
        // 这一步必须在这里：服务/接收端被系统直接拉起时也要拿到同一份密钥。
        Pairing.usePairKey(pairKey)

        // 电话账号也在这里注册：Telecom 可能在任何入口被拉起，账号必须早就存在，
        // 否则「拨号器里选安卓互联」这一步根本不会出现这个选项。
        // registerPhoneAccount 是幂等的，重复调用不会多出账号。
        PhoneAccounts.ensure(this)

        // 投屏控制帧的响应者必须常驻：首页不在栈里时也要能被叫醒。
        // 以前它挂在 HomeActivity 上，用户一退出首页，「平板点投屏」就变成无人处理。
        CastAgent.init(this)

        // 主线程看门狗：这台平板上「点不动、锁屏解锁才好」是主线程真的超过 5 秒没跑消息，
        // 但用户报上来时往往已经自己恢复，抓不到现场。放到进程里自己抓，卡住就落栈。
        MainWatchdog.start(filesDir)
    }
}
