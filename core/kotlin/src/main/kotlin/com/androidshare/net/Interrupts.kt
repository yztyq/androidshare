package com.androidshare.net

/**
 * 可中断等待。
 *
 * 后台线程等外部状态（热点接口出现、P2P 组网完成、拿到 IP）时用的是 Thread.sleep，
 * 而服务被 stop 时 onDestroy 调 shutdownNow 会打断它、抛 InterruptedException。
 * 这个异常没人接就会一路抛到线程池、再到默认未捕获处理器，把整个进程杀掉 ——
 * 实测红魔 NX809J 上只要在等待窗口内关掉开关就必崩一次（10:46 崩在 P2pHostService、
 * 10:53 崩在 SoftApHostService，都是 java.lang.InterruptedException at Thread.sleep）。
 *
 * 所以所有轮询等待都走这里：返回 false 表示被中断，调用方直接收工返回，
 * 别让一次「关开关」把 App 带走。
 */
fun sleepQuietly(ms: Long): Boolean = try {
    Thread.sleep(ms)
    true
} catch (e: InterruptedException) {
    Thread.currentThread().interrupt()
    false
}
