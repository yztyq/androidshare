package com.androidshare.video

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout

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
            // 接真机时 config 来自网络（VIDEO_CONFIG），一定晚于 surfaceCreated；
            // 只靠 surfaceChanged 建解码器会永远等不到那一次回调，画面就一直是黑的。
            // post 一下是因为 config 通常在网络线程设置，别在这儿碰 SurfaceView。
            if (value != null) post { rebuildDecoder() }
        }

    /** 触摸 / 按键的回流字节（CSHR INPUT 载荷），直接丢给传输层。 */
    var onInput: ((ByteArray) -> Unit)? = null

    /** 需要向手机侧请求 IDR 时回调，参数是 CSHR KEYFRAME_REQ 的 4 字节。 */
    var onKeyframeReq: ((ByteArray) -> Unit)? = null

    /** 解码器统计，给上层显示用。null 表示还没建解码器。 */
    val decoderStats: String?
        get() = decoder?.let {
            "进 ${it.fedFrames} / 丢 ${it.droppedFrames} / 出 ${it.renderedFrames}"
        }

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

    /**
     * 按源画面宽高比，把自身缩放到父容器内的最大内接矩形并居中。
     *
     * 不调这一步，MATCH_PARENT 的 SurfaceView 会直接被拉伸：
     * 手机竖屏 1080×2400 铺到平板横屏 2944×1840 上，字全被压扁。
     * 触摸坐标是按本 View 尺寸归一化的，所以缩完之后触点也正好落在画面内。
     */
    fun applyAspect(srcW: Int, srcH: Int) {
        if (srcW <= 0 || srcH <= 0) return
        post {
            val parentView = parent as? View ?: return@post
            val pw = parentView.width
            val ph = parentView.height
            if (pw <= 0 || ph <= 0) return@post
            val scale = minOf(pw.toFloat() / srcW, ph.toFloat() / srcH)
            val lp = layoutParams as? FrameLayout.LayoutParams ?: return@post
            lp.width = (srcW * scale).toInt().coerceAtLeast(1)
            lp.height = (srcH * scale).toInt().coerceAtLeast(1)
            lp.gravity = Gravity.CENTER
            layoutParams = lp
        }
    }

    // ------------------------------------------------------- Surface 生命周期

    override fun surfaceCreated(holder: SurfaceHolder) {
        // 真正的初始化放在 surfaceChanged，那里才有确定的尺寸
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        rebuildDecoder()
    }

    /**
     * config 与 surface 谁先到都有可能：自环 demo 里 surface 先，真机接网络时 config 先。
     * 两边都到齐才建解码器，谁后到谁触发这一次。
     */
    private fun rebuildDecoder() {
        val cfg = config ?: return
        if (!surfaceReady) return
        val surf = holder.surface
        if (surf == null || !surf.isValid) return

        decoder?.release()
        decoder = VideoDecoder(cfg, surf) {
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
