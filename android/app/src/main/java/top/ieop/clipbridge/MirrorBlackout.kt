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
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * 投屏时的「伪熄屏」：全屏纯黑、不可触摸的悬浮窗 + 保持屏幕常亮。
 *
 * 为什么不是真熄屏：普通 App 没有权限在物理屏幕断电后继续让 MediaProjection 出帧
 * （那是 scrcpy 靠 adb/root 调系统隐藏接口做的事）。这层黑幕盖在上面，
 * 底层 App 照常渲染、照常被采集，PC 端画面和键鼠注入完全不受影响；
 * OLED 上黑像素不发光，省电效果接近熄屏。
 */
object MirrorBlackout {
    private const val TAG = "MirrorBlackout"
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var view: View? = null
    @Volatile private var lpRef: WindowManager.LayoutParams? = null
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
                    val v = View(app).apply {
                        setBackgroundColor(Color.BLACK)
                        isClickable = true
                        // 黑屏时物理屏幕全局拦截触摸：点一下屏幕就点亮（退出黑屏）
                        setOnTouchListener { _, ev ->
                            if (ev.actionMasked == MotionEvent.ACTION_UP) wakeFromUser(app)
                            true
                        }
                    }
                    val lp = WindowManager.LayoutParams().apply {
                        type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        format = PixelFormat.OPAQUE
                        alpha = 1.0f
                        // FLAG_SECURE：这层黑幕不进入 MediaProjection/截图（电脑端仍然看到下层真实画面），
                        // 但手机物理屏幕上它照样是纯黑不透明。
                        // 不能再设 screenBrightness=0：系统 dim 层会被采进投屏流，把电脑端画面压成全黑。
                        // 也不能常驻 FLAG_NOT_TOUCHABLE：否则手机点屏幕无法点亮；
                        // 电脑远程手势注入前会临时加回该 flag（setPassThrough），手势结束再恢复。
                        flags = WindowManager.LayoutParams.FLAG_SECURE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        width = WindowManager.LayoutParams.MATCH_PARENT
                        height = WindowManager.LayoutParams.MATCH_PARENT
                        gravity = Gravity.TOP or Gravity.START
                        // 系统调暗窗口会叠一层 dim 层并被 MediaProjection 采入，
                        // 所以 PC 端黑屏期间会自动做亮度/增益补偿。
                        // 纯黑悬浮窗在 OLED 上黑像素本来就不发光（照样省电），LCD 只是遮光不省背光。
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
                    lpRef = lp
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

    /** 电脑通过无障碍注入手势期间，临时让黑幕不拦截触摸，让事件落到下层 App。 */
    fun setPassThrough(pass: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) applyPassThrough(pass)
        else main.post { applyPassThrough(pass) }
    }

    private fun applyPassThrough(pass: Boolean) {
        val v = view ?: return
        val lp = lpRef ?: return
        val wm = v.context.getSystemService(WindowManager::class.java) ?: return
        lp.flags = if (pass) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        runCatching { wm.updateViewLayout(v, lp) }
    }

    /** 用户在手机黑屏状态下点屏幕：点亮（撤黑幕）并同步通知电脑。 */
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
            view = null
            lpRef = null
            showing = false
            BridgeState.mirrorBlackout.value = false
            if (v != null) {
                runCatching {
                    v.context.getSystemService(WindowManager::class.java)?.removeView(v)
                }.onFailure { Log.w(TAG, "hide failed: ${it.message}") }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run()
        else main.post { run() }
    }
}
