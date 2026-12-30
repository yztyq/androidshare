package com.androidshare.video

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView

/**
 * 悬浮窗里用的投屏画面。
 *
 * 和 [DisplayShareView] 是同一份逻辑，只是底子从 SurfaceView 换成 TextureView。
 * 原因是硬约束：目标窗口是 `TYPE_APPLICATION_OVERLAY` 上的半透明悬浮窗，
 * SurfaceView 靠"在窗口上打个洞、自己单独一层合成"，在半透明悬浮窗里这个洞
 * 打不出来 —— 表现就是窗口在、键盘在、状态在，画面永远全黑。TextureView
 * 是普通 View 的三维合成，跟窗口格式怎么设无关，代价是多一次纹理合成。
 *
 * 悬浮窗只有几百像素宽，这点合成开销可以忽略；独立全屏播放仍用 SurfaceView 那条路。
 */
class TextureShareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextureView(context, attrs), TextureView.SurfaceTextureListener {

    /** 协商后的编码参数，必须在第一个分片到达前设置。 */
    var config: VideoConfig? = null
        set(value) {
            field = value
            assembler = null
            cachedEntry = null
            post { rebuildDecoder() }
        }

    var onInput: ((ByteArray) -> Unit)? = null

    var onKeyframeReq: ((ByteArray) -> Unit)? = null

    private var assembler: FrameAssembler? = null
    private var decoder: VideoDecoder? = null
    private var cachedEntry: ByteArray? = null
    private var outSurface: Surface? = null
    private var texWidth = 0
    private var texHeight = 0

    /** 解码统计计数器（只在主线程 pushFrame 里改，不用原子）。 */
    private var statIn = 0L
    private var statDrop = 0L
    private var statOut = 0L

    init {
        surfaceTextureListener = this
    }

    // ------------------------------------------------------------ 视频入口

    fun pushFrame(payload: ByteArray) {
        val cfg = config ?: return

        val asm = assembler ?: FrameAssembler(cfg.codec).also { assembler = it }
        val (frame, keyreq) = asm.push(payload)

        keyreq?.let { onKeyframeReq?.invoke(it) }
        if (frame == null) return

        statIn++
        if (frame.isEntry) cachedEntry = frame.nal

        val dec = decoder
        if (dec == null) {
            // 还没建起解码器（窗口刚摆、SurfaceTexture 还没 available）：这一帧只能丢
            statDrop++
            return
        }
        dec.feed(frame.nal, frame.ptsUs)
        statOut++
    }

    /**
     * 解码统计：进 = 完整帧到达，丢 = 没解码器只能扔掉的，出 = 真正喂进解码器送显的。
     * 三个数差值能区分"网络没送够"和"本地解码/送显跟不上"。
     */
    fun decoderStats(): Triple<Long, Long, Long> = Triple(statIn, statDrop, statOut)

    // ------------------------------------------------------ 纹理生命周期

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        texWidth = width
        texHeight = height
        releaseSurface()
        outSurface = Surface(st)
        rebuildDecoder()
    }

    /**
     * 窗口尺寸一变，SurfaceTexture 的默认缓冲也跟着变，旧的编解码器要重建。
     * 重建后必须等一个新的 IDR，否则会一直花屏 —— 所以重建时顺手请求关键帧。
     */
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
        texWidth = width
        texHeight = height
        rebuildDecoder()
    }

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        decoder?.release()
        decoder = null
        releaseSurface()
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
        // Buffer 尺寸与 View 尺寸一变就重算一次等比变换（有缓存，不变时直接返回）
        applyAspect()
    }

    /**
     * 画面等比（防拉伸保险）。
     *
     * TextureView 默认会把 buffer **铺满整个 View**，窗口尺寸与视频比例有任何差
     * （取整、旋转瞬间的旧尺寸）都会被拉变形。这里按最小缩放比算出一个中心缩放
     * 系数 kx/ky：比例一致时 kx≈ky≈1（等价 identity，不动画面），
     * 不一致时把画面等比缩到中间、四周留空，绝不拉长压扁。
     */
    private var lastBufW = 0
    private var lastBufH = 0
    private var lastViewW = 0
    private var lastViewH = 0

    private fun applyAspect() {
        // 视频实际像素取协商好的编码尺寸（config 随手机会话尺寸更新）
        val cfg = config ?: return
        val bw = cfg.width.toFloat()
        val bh = cfg.height.toFloat()
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (bw <= 0f || bh <= 0f || vw <= 0f || vh <= 0f) return
        val iw = bw.toInt()
        val ih = bh.toInt()
        val ivw = vw.toInt()
        val ivh = vh.toInt()
        if (iw == lastBufW && ih == lastBufH && ivw == lastViewW && ivh == lastViewH) return
        lastBufW = iw
        lastBufH = ih
        lastViewW = ivw
        lastViewH = ivh

        val s = minOf(vw / bw, vh / bh)          // 显示时每个视频像素占几个 View 像素
        val kx = (bw * s) / vw                    // 相对"铺满"要多缩多少
        val ky = (bh * s) / vh
        val m = Matrix()
        m.setScale(kx, ky, vw / 2f, vh / 2f)      // 以 View 中心为锚点缩放
        setTransform(m)
    }

    private fun rebuildDecoder() {
        val cfg = config ?: return
        val surf = outSurface ?: return
        if (!surf.isValid) return

        decoder?.release()
        decoder = VideoDecoder(cfg, surf) {
            assembler?.flush()?.let { onKeyframeReq?.invoke(it) }
        }
        decoder?.start(cachedEntry)
    }

    private fun releaseSurface() {
        outSurface?.let { runCatching { it.release() } }
        outSurface = null
    }

    // -------------------------------------------------------------- 输入回流

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val cb = onInput ?: return super.onTouchEvent(event)

        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                cb(
                    Cshr.encodeInput(
                        Cshr.ACT_DOWN, event.getPointerId(i), nx(event.getX(i), w), ny(event.getY(i), h),
                    ),
                )
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    cb(
                        Cshr.encodeInput(
                            Cshr.ACT_MOVE, event.getPointerId(i), nx(event.getX(i), w), ny(event.getY(i), h),
                        ),
                    )
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                cb(
                    Cshr.encodeInput(
                        Cshr.ACT_UP, event.getPointerId(i), nx(event.getX(i), w), ny(event.getY(i), h),
                    ),
                )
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
