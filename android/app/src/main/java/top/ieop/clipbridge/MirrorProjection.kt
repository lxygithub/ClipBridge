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
 * 首帧前把 MediaCodec 输出的 SPS/PPS（csd）拼在第一帧关键帧前面，
 * 电脑端据此初始化 Media Foundation H.264 解码器。
 *
 * 低延迟要点：
 * - 编码器**常开**，不再做「静止自动挂起 + 低频探测」：挂起判定（P 帧字节数）稍有不慎就会把
 *   打字/小范围变化当成静止，表现为操作后几百毫秒才出帧；每次恢复还要等关键帧，交互明显发粘。
 *   静止画面本身 P 帧很小、码率极低，20fps 常开的发热可以接受。
 * - 帧的**网络写**放在独立发送线程 + 有界队列里：写流阻塞/抖动不会卡住 MediaCodec 回调线程
 *   （否则编码器输出缓冲释放不及时，整条管线都会停顿）。队列满时清空旧帧并向编码器要一个
 *   关键帧（PC 端也能按需发来关键帧请求），保证延迟不累积。
 */
object MirrorProjection {
    private const val TAG = "MirrorProjection"
    // 参考 scrcpy 的取向：屏幕在动就按显示节奏出帧（60fps）、给足码率，不靠降帧率/丢帧省资源。
    // 长边 1280（1080x2400 → 576x1280，均为 16 倍数、比例与屏幕一致）：
    // PC 端投屏窗按手机比例自适应后画面区只有 350~450px 宽，720x1600 编码纯属浪费；
    // 576x1280 像素少 36%，全屏切换动画/快速滚动时编码器不堆积（之前 enclat 会飙到 100~230ms，画面一顿一顿）。
    private const val MAX_LONG_SIDE = 1280
    private const val FRAME_RATE = 60
    // 8Mbps（scrcpy 默认）：整屏切换动画/高速滚动时 VBR 有足够余量，编码器不会因为攒帧排队
    // （6M 时切页瞬间 enclat 会飙到 240~254ms，画面卡 0.25s）；静止页面几乎不发数据。
    private const val BITRATE = 8_000_000
    // 发送队列最多攒几帧（60fps 下 12 帧 = 200ms）：只用来吸收网络/调度抖动
    private const val SEND_QUEUE_FRAMES = 12

    private class OutFrame(val data: ByteArray, val key: Boolean)

    private val lock = Any()
    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var vd: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    private var outW = 0
    private var outH = 0
    private var sentStart = false
    private var sentConfig = false
    @Volatile private var configBytes: ByteArray? = null
    private var appCtx: Context? = null

    // 发送线程 + 有界队列（只在编码器回调线程 cbHandler 里入队，stopLocked 里清空/停止）
    private var sendQueue: ArrayBlockingQueue<OutFrame>? = null
    @Volatile private var sendRunning = false
    private var senderThread: Thread? = null
    // 队列溢出后进入「丢到下一个关键帧」状态：只在 cbHandler 线程读写
    private var dropping = false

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
                // 不再设 KEY_MAX_FPS_TO_ENCODER：在 HyperOS 上它的限帧实现会把 60Hz 内容砍成 ~30-45fps
                // （日志里连纯动画窗口都只有 30~47fps），画面反而更卡；现在让编码器跟着虚拟屏出帧
                // （scrcpy 默认也不设这个上限），帧率由码率 6Mbps 与发送队列兜底。
                // 实时优先级；desired encoder latency=0 帧（设备支持时输出不攒帧）
                runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
                runCatching { setInteger(MediaFormat.KEY_LATENCY, 0) }
                // 周期关键帧 8 秒（scrcpy 默认 10s）：I 帧体积大、编码重，切页/滚动时撞上周期 I 帧容易
                // 排队卡顿；异常丢帧时 PC 会立刻请求关键帧（几十毫秒），不依赖这个周期兜底
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 8)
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
            val queue = ArrayBlockingQueue<OutFrame>(SEND_QUEUE_FRAMES)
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
                    // 发送队列积压（网络抖动/带宽不够）：丢掉排队旧帧，之后的 P 帧也先不送，
                    // 立刻向编码器要一个关键帧，让电脑端从关键帧重新对齐，延迟不会越积越长。
                    if (dropping) {
                        if (!key) {
                            statDropFrames++
                            return
                        }
                        dropping = false
                        statDropState = false
                        queue.clear()
                    }
                    statEnc++
                    if (key) statKf++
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
                    if (!queue.offer(OutFrame(out, key))) {
                        queue.clear()
                        if (key) {
                            // 关键帧本身不能丢：没有它后面的 P 帧都解不了
                            queue.offer(OutFrame(out, true))
                            dropping = false
                            statDropState = false
                        } else {
                            dropping = true
                            statDropState = true
                            statDropFrames++
                            // 在编解码回调线程里不直接调 setParameters，post 回本线程队列下一轮再调，避免和回调重入
                            cbHandler.post { if (running) requestSyncFrame(codec) }
                        }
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

            // 先置 running 再建 VirtualDisplay：首帧回调可能来得很快，别让最早的关键帧被 !running 丢掉
            projection = mp
            callback = mpCb
            encoder = enc
            inputSurface = surface
            thread = ht
            handler = cbHandler
            outW = w
            outH = h
            sentStart = false
            sentConfig = false
            configBytes = null
            dropping = false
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
                    while (sendRunning) {
                        val f = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        if (!sendRunning || !running) break
                        if (!Native.nativeSendMirrorFrame(f.data)) {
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
                override fun run() {
                    if (!running || handler !== cbHandler) return
                    val enc = statEnc; val sent = statSent; val drop = statDropFrames
                    val kf = statKf; val req = statKeyReq
                    val q = sendQueue?.size ?: -1
                    val encLat = if (encLatN > 0) "${encLatSum / encLatN / 1000}ms/${encLatMax / 1000}ms" else "-"
                    val i2c = if (i2cN > 0) "${i2cSum / i2cN / 1000}ms/${i2cMax / 1000}ms" else "-"
                    val json = "{\"enc\":${enc - pEnc},\"sent\":${sent - pSent},\"kf\":${kf - pKf}" +
                        ",\"drop\":${drop - pDrop},\"keyReq\":${req - pReq}" +
                        ",\"dropState\":$statDropState,\"q\":$q,\"total\":$sent" +
                        ",\"enclat\":\"$encLat\",\"i2c\":\"$i2c\"," +
                        MirrorA11yService.statsJson() + "}"
                    pEnc = enc; pSent = sent; pDrop = drop; pKf = kf; pReq = req
                    encLatSum = 0; encLatN = 0; encLatMax = 0
                    i2cSum = 0; i2cN = 0; i2cMax = 0
                    Thread({ runCatching { Native.nativeSendStats(json) } }, "clipbridge-mirror-stat").start()
                    cbHandler.postDelayed(this, 2000)
                }
            }
            cbHandler.postDelayed(statRun, 2000)
            Log.i(TAG, "mirror started ${sw}x${sh} → ${w}x${h} h264 hw")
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
            if (!running) return@post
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
        sentStart = false
        sentConfig = false
        configBytes = null
        dropping = false
    }
}
