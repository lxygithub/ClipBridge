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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 手机 → 电脑的投屏：MediaProjection → VirtualDisplay 直接渲染到 MediaCodec 输入 Surface
 * → 硬件 H.264 编码（AVC，Surface 输入，无 CPU 像素拷贝/JPEG 压缩）→ Native 写 iroh 投屏流。
 *
 * 关键帧携带 MediaCodec 输出的 SPS/PPS，队列溢出后电脑端仍能独立初始化解码器。
 *
 * 低延迟要点：
 * - 编码器**常开**，不再做「静止自动挂起 + 低频探测」：挂起判定（P 帧字节数）稍有不慎就会把
 *   打字/小范围变化当成静止，表现为操作后几百毫秒才出帧；每次恢复还要等关键帧，交互明显发粘。
 * - 帧的**网络写**放在独立发送线程 + 有界队列里：写流阻塞/抖动不会卡住 MediaCodec 回调线程
 *   （否则编码器输出缓冲释放不及时，整条管线都会停顿）。队列满时清空旧帧并向编码器要一个
 *   关键帧（PC 端也能按需发来关键帧请求），保证延迟不累积。
 */
object MirrorProjection {
    private const val TAG = "MirrorProjection"
    private const val FRAME_RATE = 60
    private const val HD_OPERATING_RATE = 90
    private const val SEND_QUEUE_FRAMES = 12
    private const val BASE_BITRATE = 8_000_000
    private const val HD_BITRATE = 12_000_000

    private data class Profile(val width: Int, val height: Int, val bitrate: Int)
    private class EncoderInput(val codec: MediaCodec, val surface: Surface, val profile: Profile)

    private fun profile(sw: Int, sh: Int, limit: Int, bitrate: Int): Profile {
        val scale = minOf(1f, limit.toFloat() / maxOf(sw, sh))
        // 取最近的 16 像素宏块，避免向上取整给长屏增加黑边。
        fun aligned(side: Int) = ((side * scale + 8).toInt() / 16).coerceAtLeast(1) * 16
        return Profile(aligned(sw), aligned(sh), bitrate)
    }

    private fun supportsHd(codec: MediaCodec, hd: Profile): Boolean = runCatching {
        val info = codec.codecInfo
        if (Build.VERSION.SDK_INT < 29 || !info.isHardwareAccelerated) return@runCatching false
        val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            ?: return@runCatching false
        // 高刷新率手机实测有超过 60fps 的突发，给快速滚动预留 50% 吞吐余量。
        val rate = HD_OPERATING_RATE.toDouble()
        caps.bitrateRange.contains(hd.bitrate) &&
            caps.areSizeAndRateSupported(hd.width, hd.height, rate) &&
            (caps.getAchievableFrameRatesFor(hd.width, hd.height)?.upper ?: rate) >= rate
    }.getOrDefault(false)

    private fun openEncoder(
        sw: Int, sh: Int, handler: Handler, callback: (Profile) -> MediaCodec.Callback
    ): EncoderInput? {
        val base = profile(sw, sh, 1280, BASE_BITRATE)
        val hd = profile(sw, sh, 1600, HD_BITRATE)
        var tryHd = hd.width > base.width || hd.height > base.height
        while (true) {
            val codec = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }.getOrNull() ?: return null
            val selected = if (tryHd && supportsHd(codec, hd)) hd else base
            var surface: Surface? = null
            try {
                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, selected.width, selected.height
                ).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, selected.bitrate)
                    // HyperOS 上 KEY_MAX_FPS_TO_ENCODER 会误丢动画帧，跟随虚拟屏实际出帧。
                    setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                    if (selected == hd) setInteger(MediaFormat.KEY_OPERATING_RATE, HD_OPERATING_RATE)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 8)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
                codec.setCallback(callback(selected), handler)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                codec.start()
                return EncoderInput(codec, surface, selected)
            } catch (e: Exception) {
                Log.w(TAG, "encoder failed for $selected", e)
                runCatching { surface?.release() }
                runCatching { codec.release() }
                if (selected == base) return null
                // 部分机型报告的能力与实际配置不符，在创建 VirtualDisplay 前回退。
                tryHd = false
            }
        }
    }

    private val lock = Any()
    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var vd: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private var appCtx: Context? = null

    // 发送线程 + 有界队列（只在编码器回调线程 cbHandler 里入队，stopLocked 里清空/停止）
    private var sendQueue: ArrayBlockingQueue<ByteArray>? = null
    @Volatile private var sendRunning = false
    private var senderThread: Thread? = null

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

            val ht = HandlerThread("clipbridge-mirror").apply { start() }
            val cbHandler = Handler(ht.looper)
            val queue = ArrayBlockingQueue<ByteArray>(SEND_QUEUE_FRAMES)
            var peakQueue = 0
            class EncoderCallback(val selected: Profile) : MediaCodec.Callback() {
                private var sentStart = false
                private var configBytes: ByteArray? = null
                private var dropping = false

                // 厂商编码器可能忽略一次 IDR 请求，等待期间限频重试。
                private var nextRetryMs = 0L
                private fun requestRecovery(codec: MediaCodec) {
                    nextRetryMs = SystemClock.uptimeMillis() + 300
                    cbHandler.post {
                        if (running && encoder === codec && dropping) requestSyncFrame(codec)
                    }
                }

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
                    if (data.isEmpty()) return
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        configBytes = data
                        return
                    }
                    if (!running || encoder !== codec) return
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    statEnc++
                    if (key) statKf++
                    if (!sentStart) {
                        if (!key) return
                        if (!Native.nativeSendMirrorStart(selected.width, selected.height, true)) {
                            Log.w(TAG, "mirror start failed")
                            postStop(ctx)
                            return
                        }
                        sentStart = true
                    }
                    val csd = configBytes
                    val out = if (key && csd != null) csd + data else data
                    // 发送队列积压（网络抖动/带宽不够）：丢掉排队旧帧，之后的 P 帧也先不送，
                    // 立刻向编码器要一个关键帧，让电脑端从关键帧重新对齐，延迟不会越积越长。
                    if (dropping) {
                        if (!key) {
                            statDropFrames++
                            if (SystemClock.uptimeMillis() >= nextRetryMs) requestRecovery(codec)
                            return
                        }
                        dropping = false
                        statDropState = false
                    }
                    // 延迟埋点（都在 cbHandler 线程）：采集→编码输出耗时、无障碍注入→画面被采集耗时
                    val nowUs = SystemClock.uptimeMillis() * 1000L
                    val pts = info.presentationTimeUs
                    if (pts > 0 && nowUs > pts) {
                        val d = nowUs - pts
                        if (d < 2_000_000L) {
                            encLatSum += d; encLatN++
                            if (d > encLatMax) encLatMax = d
                        }
                    }
                    // 取走并清零：每帧只看「最新一次注入 → 本帧编码输出」的真实延迟（不被静止期拉偏）
                    val injAt = MirrorA11yService.lastInjectAtUs.getAndSet(0L)
                    if (injAt > 0 && nowUs >= injAt) {
                        val d = nowUs - injAt
                        if (d < 1_500_000L) {
                            i2cSum += d; i2cN++
                            if (d > i2cMax) i2cMax = d
                        }
                    }
                    if (!queue.offer(out)) {
                        while (queue.poll() != null) statDropFrames++
                        if (key) {
                            // 关键帧本身不能丢：没有它后面的 P 帧都解不了
                            queue.offer(out)
                            dropping = false
                            statDropState = false
                        } else {
                            dropping = true
                            statDropState = true
                            statDropFrames++
                            // 在编解码回调线程里不直接调 setParameters，post 回本线程队列下一轮再调，避免和回调重入
                            requestRecovery(codec)
                        }
                    }
                    peakQueue = maxOf(peakQueue, queue.size)
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    if (!running || encoder !== codec) return
                    Log.w(TAG, "encoder error: ${e.message}")
                    postStop(ctx)
                }
            }

            val input = openEncoder(sw, sh, cbHandler, ::EncoderCallback)
            if (input == null) {
                Log.w(TAG, "encoder configure failed")
                runCatching { mp.stop() }
                ht.quitSafely()
                return
            }
            val codec = input.codec
            val surface = input.surface
            val (w, h, initialBitrate) = input.profile

            val mpCb = object : MediaProjection.Callback() {
                override fun onStop() {
                    // 系统回收录屏权限 / 用户在状态栏点停止
                    if (handler === cbHandler) stop(ctx)
                }
            }
            runCatching { mp.registerCallback(mpCb, cbHandler) }

            // 先置 running 再建 VirtualDisplay：首帧回调可能来得很快，别让最早的关键帧被 !running 丢掉
            projection = mp
            callback = mpCb
            encoder = codec
            inputSurface = surface
            thread = ht
            handler = cbHandler
            encLatSum = 0; encLatN = 0; encLatMax = 0
            i2cSum = 0; i2cN = 0; i2cMax = 0
            statEnc = 0; statSent = 0; statDropFrames = 0; statKf = 0; statKeyReq = 0; statDropState = false
            running = true
            BridgeState.mirrorRunning.value = true

            val display = runCatching {
                mp.createVirtualDisplay(
                    "ClipBridgeMirror", w, h, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, cbHandler
                )
            }.getOrNull()
            if (display == null) {
                Log.w(TAG, "createVirtualDisplay failed")
                stopLocked()
                BridgeState.mirrorRunning.value = false
                runCatching { mp.stop() }
                return
            }
            vd = display

            // 独立发送线程：JNI 写 iroh 流可能阻塞（弱网/抖动），不能拖住编码器回调线程
            sendQueue = queue
            sendRunning = true
            val appCtxForStop = appCtx
            val st = Thread({
                try {
                    while (sendRunning && handler === cbHandler) {
                        val f = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        if (!sendRunning || !running || handler !== cbHandler) break
                        if (!Native.nativeSendMirrorFrame(f)) {
                            if (handler !== cbHandler) break
                            Log.w(TAG, "mirror frame write failed, stop")
                            postStop(appCtxForStop)
                            break
                        }
                        statSent++
                    }
                } catch (_: InterruptedException) {
                    // stopLocked 主动中断：正常退出
                }
            }, "clipbridge-mirror-tx")
            st.isDaemon = true
            st.start()
            senderThread = st
            // 每 2s 把手机侧编码/发送/丢帧/无障碍注入计数发给电脑写进日志（诊断卡顿到底卡在哪一段）
            val statRun = object : Runnable {
                var pEnc = 0L; var pSent = 0L; var pDrop = 0L; var pKf = 0L; var pReq = 0L
                var bitrate = initialBitrate
                var stableWindows = 0

                // 队列接近满载时快速降码率。连续 3 个活跃窗口通畅后再逐步恢复。
                fun adjustBitrate(dropped: Boolean, sent: Long) {
                    val congested = dropped || peakQueue >= SEND_QUEUE_FRAMES * 3 / 4
                    stableWindows = if (peakQueue <= 2 && !dropped && sent >= FRAME_RATE) {
                        stableWindows + 1
                    } else 0
                    val next = when {
                        congested -> (bitrate * 3 / 4).coerceAtLeast(4_000_000)
                        stableWindows >= 3 -> (bitrate + 1_000_000).coerceAtMost(initialBitrate)
                        else -> return
                    }
                    stableWindows = 0
                    if (next == bitrate) return
                    runCatching {
                        codec.setParameters(Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next)
                        })
                        bitrate = next
                    }.onFailure { Log.w(TAG, "bitrate update failed", it) }
                }

                override fun run() {
                    if (!running || handler !== cbHandler) return
                    val enc = statEnc; val sent = statSent; val drop = statDropFrames
                    val kf = statKf; val req = statKeyReq
                    val q = queue.size
                    adjustBitrate(drop > pDrop, sent - pSent)
                    val encLat = if (encLatN > 0) "${encLatSum / encLatN / 1000}ms/${encLatMax / 1000}ms" else "-"
                    val i2c = if (i2cN > 0) "${i2cSum / i2cN / 1000}ms/${i2cMax / 1000}ms" else "-"
                    val json = "{\"enc\":${enc - pEnc},\"sent\":${sent - pSent},\"kf\":${kf - pKf}" +
                        ",\"drop\":${drop - pDrop},\"keyReq\":${req - pReq}" +
                        ",\"dropState\":$statDropState,\"q\":$q,\"total\":$sent" +
                        ",\"qMax\":$peakQueue,\"bitrate\":$bitrate" +
                        ",\"enclat\":\"$encLat\",\"i2c\":\"$i2c\"," +
                        MirrorA11yService.statsJson() + "}"
                    pEnc = enc; pSent = sent; pDrop = drop; pKf = kf; pReq = req
                    peakQueue = q
                    encLatSum = 0; encLatN = 0; encLatMax = 0
                    i2cSum = 0; i2cN = 0; i2cMax = 0
                    Thread({ runCatching { Native.nativeSendStats(json) } }, "clipbridge-mirror-stat").start()
                    cbHandler.postDelayed(this, 2000)
                }
            }
            cbHandler.postDelayed(statRun, 2000)
            Log.i(TAG, "mirror started ${sw}x${sh} → ${w}x${h} h264 bitrate=$initialBitrate")
        }
    }

    private fun requestSyncFrame(codec: MediaCodec) {
        runCatching {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }
    }

    /** 电脑端发现积压/需要重新对齐时发来：立刻让编码器出一个关键帧（不等周期关键帧）。 */
    fun requestKeyFrame() {
        val h = handler ?: return
        if (!running) return
        statKeyReq++
        h.post {
            if (!running || handler !== h) return@post
            val codec = encoder ?: return@post
            requestSyncFrame(codec)
        }
    }

    // 诊断计数（供每 2s 的统计上报）
    @Volatile private var statEnc = 0L
    @Volatile private var statSent = 0L
    @Volatile private var statDropFrames = 0L
    @Volatile private var statKf = 0L
    @Volatile private var statKeyReq = 0L
    @Volatile private var statDropState = false
    // 以下延迟统计只在 cbHandler 线程读写
    private var encLatSum = 0L
    private var encLatN = 0L
    private var encLatMax = 0L
    private var i2cSum = 0L
    private var i2cN = 0L
    private var i2cMax = 0L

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
        sendRunning = false
        sendQueue?.clear()
        sendQueue = null
        senderThread?.interrupt()
        senderThread = null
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
    }
}
