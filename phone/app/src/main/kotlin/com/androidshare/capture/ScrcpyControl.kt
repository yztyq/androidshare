package com.androidshare.capture

import java.nio.ByteBuffer

/**
 * scrcpy-server（v5.2）控制通道的报文编码。
 *
 * server 端 `ControlMessageReader` 用 DataInputStream 读 → 全部大端。
 * 只编用得到的三种：
 *  - INJECT_TOUCH_EVENT(2)：action(u8) pointerId(i64) x(i32) y(i32) screenW(u16) screenH(u16)
 *      pressure(u16 定点) actionButton(i32) buttons(i32)
 *  - INJECT_KEYCODE(0)：action(u8) keycode(i32) repeat(i32) metaState(i32)
 *  - RESET_VIDEO(17)：空消息（让 server 重启编码器 → 新 CSD + IDR）
 *
 * 坐标必须按**会话（视频）尺寸**给：server 端 PositionMapper 会拿报文里的 screenW/screenH
 * 跟当前视频尺寸比对，不一致直接丢事件（日志 "Ignore positional event generated for size ..."）。
 */
object ScrcpyControl {

    const val TYPE_INJECT_KEYCODE = 0
    const val TYPE_INJECT_TOUCH_EVENT = 2
    const val TYPE_RESET_VIDEO = 17

    /** 与 android.view.MotionEvent.ACTION_* / KeyEvent.ACTION_* 同值。 */
    const val ACTION_DOWN = 0
    const val ACTION_UP = 1
    const val ACTION_MOVE = 2
    const val ACTION_CANCEL = 3

    private const val TOUCH_SIZE = 1 + 1 + 8 + 4 + 4 + 2 + 2 + 2 + 4 + 4
    private const val KEYCODE_SIZE = 1 + 1 + 4 + 4 + 4

    fun touch(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        screenW: Int,
        screenH: Int,
        pressure: Float,
    ): ByteArray {
        val buf = ByteBuffer.allocate(TOUCH_SIZE)
        buf.put(TYPE_INJECT_TOUCH_EVENT.toByte())
        buf.put(action.toByte())
        buf.putLong(pointerId)
        buf.putInt(x)
        buf.putInt(y)
        buf.putShort(screenW.toShort())
        buf.putShort(screenH.toShort())
        buf.putShort((pressure.coerceIn(0f, 1f) * 0xFFFF).toInt().toShort())
        buf.putInt(0) // actionButton：虚拟指头不用
        buf.putInt(0) // buttons：Controller 对 finger 会强制清 0
        return buf.array()
    }

    fun keycode(action: Int, keyCode: Int, repeat: Int = 0, metaState: Int = 0): ByteArray {
        val buf = ByteBuffer.allocate(KEYCODE_SIZE)
        buf.put(TYPE_INJECT_KEYCODE.toByte())
        buf.put(action.toByte())
        buf.putInt(keyCode)
        buf.putInt(repeat)
        buf.putInt(metaState)
        return buf.array()
    }

    fun resetVideo(): ByteArray = byteArrayOf(TYPE_RESET_VIDEO.toByte())
}