package com.androidshare.video

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * 平板侧投屏画面 + 反向输入。
 *
 * 外面只要做两件事：
 *   - 收到 VIDEO_FRAME 载荷就调 [pushFrame]
 *   - 把 [onInput] 拿到的字节发回手机，把 [onKeyframeReq] 换成 KEYFRAME_REQ 发回
 *
 * 画面用 SurfaceView 而不是 TextureView：解码直出 Surface 零拷贝，
 * TextureView 要多一层合成，延迟和功耗都不划算。
 */
class DisplayShareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    /** 协商后的编码参数，必须在第一个分片到达前设置。 */
    var config: VideoConfig? = null
        set(value) {
            field = value
            assembler = null
            cachedEntry = null
        }

    /** 触摸 / 按键的回流字节（CSHR INPUT 载荷），直接丢给传输层。 */
    var onInput: ((ByteArray) -> Unit)? = null

    /** 需要向手机侧请求 IDR 时回调，参数是 CSHR KEYFRAME_REQ 的 4 字节。 */
    var onKeyframeReq: ((ByteArray) -> Unit)? = null

    private var assembler: FrameAssembler? = null
    private var decoder: VideoDecoder? = null
    private var cachedEntry: ByteArray? = null
    private var surfaceReady = false

    init {
        holder.addCallback(this)
    }

    // ------------------------------------------------------------ 视频入口

    /** 喂一片 VIDEO_FRAME 载荷。可在网络线程调用。 */
    fun pushFrame(payload: ByteArray) {
        val cfg = config
        if (cfg == null) return

        val asm = assembler ?: FrameAssembler(cfg.codec).also { assembler = it }
        val (frame, keyreq) = asm.push(payload)

        keyreq?.let { onKeyframeReq?.invoke(it) }
        if (frame == null) return

        // 首个入口帧留着当 csd，供解码器重建时复用
        if (frame.isEntry) cachedEntry = frame.nal

        val dec = decoder
        if (dec == null || !surfaceReady) return
        dec.feed(frame.nal, frame.ptsUs)
    }

    /** 网络断开等场景手动请求一次 IDR。 */
    fun requestKeyframe() {
        assembler?.let { asm ->
            // flush 会判死半帧并在需要时给出请求
            asm.flush()?.let { onKeyframeReq?.invoke(it) }
        }
    }

    // ------------------------------------------------------- Surface 生命周期

    override fun surfaceCreated(holder: SurfaceHolder) {
        // 真正的初始化放在 surfaceChanged，那里才有确定的尺寸
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val cfg = config ?: return
        surfaceReady = true
        decoder?.release()
        decoder = VideoDecoder(cfg, holder.surface) {
            assembler?.flush()?.let { onKeyframeReq?.invoke(it) }
        }
        decoder?.start(cachedEntry)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        decoder?.release()
        decoder = null
    }

    // -------------------------------------------------------------- 输入回流

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val cb = onInput ?: return super.onTouchEvent(event)

        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                cb(Cshr.encodeInput(Cshr.ACT_DOWN, event.getPointerId(i), nx(event.getX(i), w), ny(event.getY(i), h)))
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    cb(Cshr.encodeInput(Cshr.ACT_MOVE, event.getPointerId(i), nx(event.getX(i), w), ny(event.getY(i), h)))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                cb(Cshr.encodeInput(Cshr.ACT_UP, event.getPointerId(i), nx(event.getX(i), w), ny(event.getY(i), h)))
            }
            MotionEvent.ACTION_CANCEL -> {
                cb(Cshr.encodeInput(Cshr.ACT_CANCEL, 0, 0, 0))
            }
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        onInput?.invoke(Cshr.encodeInput(Cshr.ACT_KEY, 0, 0, 0, keyCode))
        return true
    }

    private fun nx(x: Float, w: Int) = (x / w * 65535f).toInt().coerceIn(0, 65535)
    private fun ny(y: Float, h: Int) = (y / h * 65535f).toInt().coerceIn(0, 65535)
}
