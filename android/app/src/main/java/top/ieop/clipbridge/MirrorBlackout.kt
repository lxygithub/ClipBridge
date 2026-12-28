package top.ieop.clipbridge

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * 投屏时的「伪熄屏」：全屏纯黑、不可触摸的悬浮窗 + 保持屏幕常亮，另外在底部挂一个
 * 很小的可点「轻点此处点亮屏幕」入口（手机端点它唤醒；不能用全屏可触摸遮罩，
 * HyperOS 会把可触摸遮罩整层采进投屏流，导致电脑端画面全黑）。
 *
 * 为什么不是真熄屏：普通 App 没有权限在物理屏幕断电后继续让 MediaProjection 出帧
 * （那是 scrcpy 靠 adb/root 调系统隐藏接口做的事）。这层黑幕盖在上面，
 * 底层 App 照常渲染、照常被采集，PC 端画面和键鼠注入完全不受影响。
 */
object MirrorBlackout {
    private const val TAG = "MirrorBlackout"
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var view: View? = null
    @Volatile private var wakeView: View? = null
    @Volatile private var showing = false

    fun canDraw(ctx: Context): Boolean =
        runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)

    fun isShowing(): Boolean = showing

    /** 显示黑幕；没有悬浮窗权限或添加失败返回 false。 */
    fun show(ctx: Context): Boolean {
        if (showing) return true
        if (!canDraw(ctx)) return false
        val app = ctx.applicationContext
        val run = {
            if (showing) true
            else try {
                val wm = app.getSystemService(WindowManager::class.java)
                if (wm == null) false else {
                    val v = View(app).apply { setBackgroundColor(Color.BLACK) }
                    val lp = WindowManager.LayoutParams().apply {
                        type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        format = PixelFormat.OPAQUE
                        alpha = 1.0f
                        // 把窗口亮度压到最低：HyperOS 会把悬浮窗按半透明合成，
                        // 仅靠黑幕盖不严；压亮度后物理屏幕接近全黑。
                        // 系统 dim 层会被采进投屏流，但 PC 端在黑屏期间有自动亮度增益补偿。
                        screenBrightness = 0.0f
                        // 必须保持 FLAG_NOT_TOUCHABLE：电脑键鼠注入的手势才能直接落到下层 App；
                        // HyperOS 对「不可触摸」悬浮窗按半透明合成，可触摸时会整层采进投屏流。
                        flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        width = WindowManager.LayoutParams.MATCH_PARENT
                        height = WindowManager.LayoutParams.MATCH_PARENT
                        gravity = Gravity.TOP or Gravity.START
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            layoutInDisplayCutoutMode =
                                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            layoutInDisplayCutoutMode =
                                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                        }
                    }
                    wm.addView(v, lp)

                    // 底部很小的可触摸「点亮」入口（只占文字大小区域，不挡全屏键鼠注入）
                    val wv = TextView(app).apply {
                        text = "轻点此处点亮屏幕"
                        setTextColor(0x55FFFFFF)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        gravity = Gravity.CENTER
                        setPadding(36, 18, 36, 18)
                        setBackgroundColor(Color.TRANSPARENT)
                        isClickable = true
                        setOnClickListener { wakeFromUser(app) }
                    }
                    val wlp = WindowManager.LayoutParams().apply {
                        type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        format = PixelFormat.TRANSLUCENT
                        flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        width = WindowManager.LayoutParams.WRAP_CONTENT
                        height = WindowManager.LayoutParams.WRAP_CONTENT
                        gravity = Gravity.BOTTOM or Gravity.START
                        x = 28
                        y = 120
                    }
                    runCatching { wm.addView(wv, wlp) }

                    view = v
                    wakeView = wv
                    showing = true
                    BridgeState.mirrorBlackout.value = true
                    true
                }
            } catch (e: Throwable) {
                Log.w(TAG, "show failed: ${e.message}")
                false
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return run()
        main.post { run() }
        return true
    }

    /** 用户在手机黑屏状态下点底部「点亮」：撤黑幕并同步通知电脑。 */
    private fun wakeFromUser(app: Context) {
        if (!showing) return
        hide(app)
        SyncService.pendingBlackout = false
        if (MirrorProjection.isRunning) {
            Notifier.showMirrorRunning(app, false)
            runCatching { Native.nativeSendMirrorBlackoutState(false) }
        }
    }

    fun hide(ctx: Context? = null) {
        val run = {
            val v = view
            val wv = wakeView
            view = null
            wakeView = null
            showing = false
            BridgeState.mirrorBlackout.value = false
            val wm = v?.context?.getSystemService(WindowManager::class.java)
                ?: wv?.context?.getSystemService(WindowManager::class.java)
            if (wm != null) {
                if (wv != null) runCatching { wm.removeView(wv) }
                if (v != null) runCatching { wm.removeView(v) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run()
        else main.post { run() }
    }
}
