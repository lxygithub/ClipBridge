package top.ieop.clipbridge

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * 手机 → 电脑的投屏：MediaProjection 录屏 → VirtualDisplay + ImageReader 取帧
 * → JPEG（长边 ≤1200，质量 55）→ Native 写 iroh 投屏流。
 *
 * 只在本机作为控制端发起投屏（PC 请求 → 通知 → Activity 同意录屏）后启动；
 * 帧间隔 ≥110ms（≈9fps），网络写阻塞时自然降帧，不攒帧。
 */
object MirrorProjection {
    private const val TAG = "MirrorProjection"
    private const val MAX_LONG_SIDE = 1200
    private const val FRAME_GAP_MS = 110L
    private const val JPEG_QUALITY = 55

    private val lock = Any()
    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var outW = 0
    private var outH = 0
    private var sentStart = false
    private var lastSentAt = 0L
    private var appCtx: Context? = null

    val isRunning: Boolean get() = running

    /** 用户同意录屏后调用（SyncService 已带 mediaProjection 类型切到前台）。 */
    fun start(ctx: Context, resultCode: Int, data: Intent) {
        synchronized(lock) {
            if (running) stopLocked()
            MirrorBlackout.hide(ctx)
            appCtx = ctx.applicationContext
            val mpm = ctx.getSystemService(MediaProjectionManager::class.java) ?: return
            val mp = runCatching { mpm.getMediaProjection(resultCode, data) }.getOrNull() ?: run {
                Log.w(TAG, "getMediaProjection returned null")
                return
            }
            val dm = ctx.resources.displayMetrics
            val sw = dm.widthPixels
            val sh = dm.heightPixels
            val longSide = maxOf(sw, sh)
            val scale = if (longSide > MAX_LONG_SIDE) MAX_LONG_SIDE.toFloat() / longSide else 1f
            val w = (((sw * scale).toInt()) and 0x7ffffffe).coerceAtLeast(2)
            val h = (((sh * scale).toInt()) and 0x7ffffffe).coerceAtLeast(2)

            val ht = HandlerThread("clipbridge-mirror").apply { start() }
            val cbHandler = Handler(ht.looper)
            val ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)

            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    // 系统回收录屏权限 / 用户在状态栏点停止
                    stop(ctx)
                }
            }
            runCatching { mp.registerCallback(cb, cbHandler) }

            ir.setOnImageAvailableListener({ r ->
                if (!running) return@setOnImageAvailableListener
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastSentAt < FRAME_GAP_MS) {
                    // 还没到下一帧时间：直接丢掉旧帧，下一帧永远是最新的
                    runCatching { r.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride
                    val buf = plane.buffer
                    val rowBytes = w * pixelStride
                    var pixels = ByteArray(w * h * 4)
                    if (rowStride == rowBytes && pixelStride == 4) {
                        buf.rewind()
                        buf.get(pixels, 0, minOf(pixels.size, buf.remaining()))
                    } else {
                        val row = ByteArray(rowBytes)
                        for (y in 0 until h) {
                            buf.position(minOf(y * rowStride, buf.limit()))
                            val n = minOf(rowBytes, buf.remaining())
                            buf.get(row, 0, n)
                            System.arraycopy(row, 0, pixels, y * rowBytes, n)
                        }
                    }
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
                    pixels = ByteArray(0)
                    val bos = ByteArrayOutputStream(64 * 1024)
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos)) return@setOnImageAvailableListener
                    bmp.recycle()
                    val jpeg = bos.toByteArray()
                    lastSentAt = now
                    if (!sentStart) {
                        if (!Native.nativeSendMirrorStart(w, h)) {
                            Log.w(TAG, "mirror start failed")
                            stop(ctx)
                            return@setOnImageAvailableListener
                        }
                        sentStart = true
                    }
                    if (!Native.nativeSendMirrorFrame(jpeg)) {
                        Log.w(TAG, "mirror frame write failed, stop")
                        stop(ctx)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "frame encode failed: ${e.message}")
                } finally {
                    runCatching { image.close() }
                }
            }, cbHandler)

            val display = runCatching {
                mp.createVirtualDisplay(
                    "ClipBridgeMirror", w, h, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    ir.surface, null, cbHandler
                )
            }.getOrNull()
            if (display == null) {
                runCatching { ir.close() }
                runCatching { mp.stop() }
                ht.quitSafely()
                Log.w(TAG, "createVirtualDisplay failed")
                return
            }

            projection = mp
            callback = cb
            vd = display
            reader = ir
            thread = ht
            handler = cbHandler
            outW = w
            outH = h
            sentStart = false
            lastSentAt = 0L
            running = true
            BridgeState.mirrorRunning.value = true
            Log.i(TAG, "mirror started ${sw}x${sh} → ${w}x${h}")
        }
    }

    /** 停止投屏并通知电脑（END 帧 + 结束流）。 */
    fun stop(ctx: Context? = null) {
        synchronized(lock) { stopLocked() }
        SyncService.pendingBlackout = false
        val c = ctx ?: appCtx
        MirrorBlackout.hide(c)
        if (c != null) {
            Notifier.cancelMirror(c)
            runCatching { Native.nativeSendMirrorEnd() }
        }
    }

    private fun stopLocked() {
        if (!running && projection == null) return
        running = false
        BridgeState.mirrorRunning.value = false
        BridgeState.mirrorBlackout.value = false
        val wasStarted = sentStart || projection != null
        sentStart = false
        runCatching { vd?.release() }
        vd = null
        runCatching { reader?.close() }
        reader = null
        val mp = projection
        projection = null
        val cb = callback
        callback = null
        if (mp != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb != null) {
                runCatching { mp.unregisterCallback(cb) }
            }
            runCatching { mp.stop() }
        }
        handler = null
        runCatching { thread?.quitSafely() }
        thread = null
        if (wasStarted) {
            // 通知电脑投屏流结束（幂等：流早断了也安全）
            runCatching { Native.nativeSendMirrorEnd() }
        }
    }
}
