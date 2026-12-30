package top.ieop.clipbridge

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 投屏时的「伪熄屏」：全屏纯黑、不可触摸的悬浮窗 + 保持屏幕常亮。
 * 黑幕上不再放任何手机端可点的「点亮」入口（之前底部那条可触摸窗口既碍事又会被采进投屏流），
 * 熄灭/点亮统一由电脑端投屏页的「手机黑屏 / 点亮屏幕」按钮控制（MSG_BLACKOUT）。
 *
 * 为什么不是真熄屏：普通 App 没有权限在物理屏幕断电后继续让 MediaProjection 出帧
 * （那是 scrcpy 靠 adb/root 调系统隐藏接口做的事）。这层黑幕盖在上面，
 * 底层 App 照常渲染、照常被采集，PC 端画面和键鼠注入完全不受影响。
 */
object MirrorBlackout {
    private const val TAG = "MirrorBlackout"
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var view: View? = null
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

                    view = v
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

    /** 用户按电源键点亮屏幕后自动撤黑幕（SyncService 收到 ACTION_SCREEN_ON 时调用）。 */
    fun wakeFromScreenOn(ctx: Context?) {
        if (!showing) return
        val app = ctx?.applicationContext ?: view?.context?.applicationContext ?: return
        main.post { wakeFromUser(app) }
    }

    /** 用户在手机黑屏状态下按电源键：撤黑幕并同步通知电脑。 */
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
            val cur = view
            view = null
            showing = false
            BridgeState.mirrorBlackout.value = false
            if (cur != null) {
                val wm = cur.context.getSystemService(WindowManager::class.java)
                if (wm != null) runCatching { wm.removeView(cur) }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run()
        else main.post { run() }
    }
}
