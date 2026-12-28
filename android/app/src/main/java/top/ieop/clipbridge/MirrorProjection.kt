package top.ieop.clipbridge

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface

/**
 * 手机 → 电脑的投屏：MediaProjection → VirtualDisplay 直接渲染到 MediaCodec 输入 Surface
 * → 硬件 H.264 编码（AVC，Surface 输入，无 CPU 像素拷贝/JPEG 压缩）→ Native 写 iroh 投屏流。
 *
 * 首帧前把 MediaCodec 输出的 SPS/PPS（csd）拼在第一帧关键帧前面，
 * 电脑端据此初始化 Media Foundation H.264 解码器。
 */
object MirrorProjection {
    private const val TAG = "MirrorProjection"
    // 长边 1600（1080x2400 → 720x1600，均为 16 倍数）@20fps：硬件编码器持续满帧 30fps 编码
    // 会让手机明显发热，降一档分辨率/帧率/码率并拉长关键帧间隔，肉眼看仍清晰且不卡。
    private const val MAX_LONG_SIDE = 1600
    private const val FRAME_RATE = 20
    private const val BITRATE = 3_500_000
    // 画面静止判定：P 帧（帧间差分）小于该字节数视为「画面没变」；
    // 连续 IDLE_MS 没变化就暂停编码器，只每 PROBE_MS 探测一帧，避免静止画面空转发热。
    private const val STATIC_FRAME_BYTES = 900
    private const val IDLE_MS = 1500L
    private const val PROBE_MS = 600L
    private const val TICK_MS = 140L

    private val lock = Any()
    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var vd: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var outW = 0
    private var outH = 0
    private var sentStart = false
    private var sentConfig = false
    @Volatile private var configBytes: ByteArray? = null
    private var appCtx: Context? = null

    // 以下状态只在编码器回调线程（cbHandler）里读写
    private var lastActiveAt = 0L
    private var suspended = false
    private var probing = false
    private var probeStartAt = 0L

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
            // 宽高按 16 对齐：硬件编码器宏块是 16x16，不对齐时补的零像素(YUV 0,0,0)解码后会变成绿边
            val rawW = (sw * scale).toInt().coerceAtLeast(16)
            val rawH = (sh * scale).toInt().coerceAtLeast(16)
            val w = ((rawW + 15) / 16) * 16
            val h = ((rawH + 15) / 16) * 16

            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                // 限制进入编码器的帧率（API 29+），避免 VirtualDisplay 按屏幕刷新率推帧导致编码器空转发热
                runCatching { setInteger("max-fps-to-encoder", FRAME_RATE) }
                // 关键帧别每秒一次（每次 I 帧码率尖峰、发热明显），5 秒一次；PC 端积压时也能从关键帧恢复
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }
            val enc = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }.getOrNull()
            if (enc == null) {
                Log.w(TAG, "createEncoderByType failed")
                runCatching { mp.stop() }
                return
            }

            val ht = HandlerThread("clipbridge-mirror").apply { start() }
            val cbHandler = Handler(ht.looper)
            val cb = object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                    // Surface 输入模式不需要手动填输入缓冲
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    val csd0 = format.getByteBuffer("csd-0")
                    val csd1 = format.getByteBuffer("csd-1")
                    if (csd0 != null) {
                        val b0 = ByteArray(csd0.remaining()); csd0.get(b0)
                        configBytes = if (csd1 != null) {
                            val b1 = ByteArray(csd1.remaining()); csd1.get(b1)
                            b0 + b1
                        } else b0
                    }
                }

                override fun onOutputBufferAvailable(
                    codec: MediaCodec,
                    index: Int,
                    info: MediaCodec.BufferInfo
                ) {
                    val data = try {
                        val buf = codec.getOutputBuffer(index)
                        if (buf == null) ByteArray(0) else {
                            val out = ByteArray(buf.remaining())
                            buf.get(out)
                            out
                        }
                    } catch (e: Throwable) {
                        ByteArray(0)
                    } finally {
                        runCatching { codec.releaseOutputBuffer(index, false) }
                    }
                    if (!running) return
                    if (data.isEmpty()) return
                    val now = SystemClock.uptimeMillis()
                    val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (probing) {
                        // 探测帧：画面变了（帧明显变大）→ 恢复全速；仍是极小的差分帧 → 立刻重新挂起
                        if (data.size > STATIC_FRAME_BYTES) {
                            lastActiveAt = now
                            probing = false
                        } else {
                            probing = false
                            if (suspendEncoder(codec, true)) {
                                suspended = true
                            }
                        }
                    } else if (isKey || data.size > STATIC_FRAME_BYTES) {
                        lastActiveAt = now
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        configBytes = data
                        return
                    }
                    if (!sentStart) {
                        if (!Native.nativeSendMirrorStart(w, h, true)) {
                            Log.w(TAG, "mirror start failed")
                            postStop(ctx)
                            return
                        }
                        sentStart = true
                    }
                    var out = data
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (!sentConfig) {
                        val csd = configBytes
                        if (csd != null && csd.isNotEmpty()) {
                            if (!key) return // 等第一个带 SPS/PPS 的关键帧
                            out = csd + data
                            sentConfig = true
                        }
                    }
                    if (!Native.nativeSendMirrorFrame(out)) {
                        Log.w(TAG, "mirror frame write failed, stop")
                        postStop(ctx)
                    }
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w(TAG, "encoder error: ${e.message}")
                    postStop(ctx)
                }
            }

            val surface = runCatching {
                enc.setCallback(cb, cbHandler)
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val s = enc.createInputSurface()
                enc.start()
                s
            }.getOrNull()
            if (surface == null) {
                Log.w(TAG, "encoder configure failed")
                runCatching { enc.release() }
                runCatching { mp.stop() }
                ht.quitSafely()
                return
            }

            val mpCb = object : MediaProjection.Callback() {
                override fun onStop() {
                    // 系统回收录屏权限 / 用户在状态栏点停止
                    stop(ctx)
                }
            }
            runCatching { mp.registerCallback(mpCb, cbHandler) }

            val display = runCatching {
                mp.createVirtualDisplay(
                    "ClipBridgeMirror", w, h, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, cbHandler
                )
            }.getOrNull()
            if (display == null) {
                runCatching { enc.stop() }
                runCatching { enc.release() }
                runCatching { surface.release() }
                runCatching { mp.stop() }
                ht.quitSafely()
                Log.w(TAG, "createVirtualDisplay failed")
                return
            }

            projection = mp
            callback = mpCb
            vd = display
            encoder = enc
            inputSurface = surface
            thread = ht
            handler = cbHandler
            outW = w
            outH = h
            sentStart = false
            sentConfig = false
            configBytes = null
            running = true
            lastActiveAt = SystemClock.uptimeMillis()
            suspended = false
            probing = false
            probeStartAt = 0L
            BridgeState.mirrorRunning.value = true
            // 静止自动省电：持续 IDLE_MS 没看到「有变化」的帧就挂起编码器，之后每 PROBE_MS 恢复探测一帧；
            // 画面一变（或电脑发来键鼠操作）立即恢复 20fps，静止时编码器几乎不干活、也不往电脑发帧。
            cbHandler.post(object : Runnable {
                override fun run() {
                    if (!running || encoder !== enc) return
                    val now = SystemClock.uptimeMillis()
                    if (probing && now - probeStartAt > 600L) probing = false
                    if (now - lastActiveAt > IDLE_MS) {
                        if (!suspended && !probing) {
                            if (suspendEncoder(enc, true)) {
                                suspended = true
                            }
                        } else if (suspended && now - probeStartAt >= PROBE_MS) {
                            probeStartAt = now
                            if (suspendEncoder(enc, false)) {
                                suspended = false
                                probing = true
                            }
                        }
                    } else if (suspended) {
                        if (suspendEncoder(enc, false)) {
                            suspended = false
                            probing = false
                        }
                    }
                    cbHandler.postDelayed(this, TICK_MS)
                }
            })
            Log.i(TAG, "mirror started ${sw}x${sh} → ${w}x${h} h264 hw")
        }
    }

    private fun suspendEncoder(codec: MediaCodec, on: Boolean): Boolean = runCatching {
        codec.setParameters(Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (on) 1 else 0)
        })
    }.isSuccess

    /** 电脑发来键鼠操作：立刻唤醒编码器全速出帧（静止挂起时最多 0.6s 才探测到变化，交互不能等）。 */
    fun noteRemoteInput() = wakeEncoder()

    /** 手机本机有界面变化（无障碍事件）：同样立即唤醒，避免手机上滑动后要等探测周期。 */
    fun noteScreenActivity() = wakeEncoder()

    private var wakePosted = false
    private fun wakeEncoder() {
        val h = handler ?: return
        if (!running) return
        if (wakePosted) return
        wakePosted = true
        h.post {
            wakePosted = false
            if (!running) return@post
            lastActiveAt = SystemClock.uptimeMillis()
            probing = false
            if (suspended) {
                val codec = encoder ?: return@post
                if (suspendEncoder(codec, false)) suspended = false
                // 唤醒后立刻要一帧完整关键帧，PC 端不用等下一个 5 秒关键帧周期
                runCatching {
                    codec.setParameters(Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                }
            }
        }
    }

    private fun postStop(ctx: Context?) {
        val c = ctx ?: appCtx ?: return
        val h = handler
        if (h != null && android.os.Looper.myLooper() == h.looper) {
            h.post { stop(c) }
        } else {
            stop(c)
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
        val enc = encoder; encoder = null
        runCatching { vd?.release() }; vd = null
        runCatching { enc?.stop() }
        runCatching { enc?.release() }
        runCatching { inputSurface?.release() }; inputSurface = null
        projection?.let { mp ->
            callback?.let { runCatching { mp.unregisterCallback(it) } }
            runCatching { mp.stop() }
        }
        projection = null
        callback = null
        thread?.let { runCatching { it.quitSafely() } }
        thread = null
        handler = null
        sentStart = false
        sentConfig = false
        configBytes = null
        suspended = false
        probing = false
    }
}
