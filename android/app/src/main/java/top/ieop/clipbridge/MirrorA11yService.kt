package top.ieop.clipbridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * 远程控制用的无障碍服务：电脑发来的键鼠事件在这里变成手势/文本注入。
 *
 * 只做三件事：
 * - 点按 / 长按 / 滑动（dispatchGesture）
 * - 返回 / 主页 / 最近任务（performGlobalAction）
 * - 对当前焦点输入框追加文字、退格、回车（ACTION_SET_TEXT / ACTION_IME_ENTER）
 *
 * 坐标是 0..1 的归一化值，乘真实屏幕像素再用；注入全部在主线程执行。
 */
class MirrorA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    @Volatile private var lastPkg = ""

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 只记录前台包名（统计上报用，方便排查「手机屏幕上到底是什么/操作是否生效」），不读内容
        val ev = event ?: return
        if (ev.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val p = ev.packageName?.toString()
            if (!p.isNullOrEmpty()) lastPkg = p
        }
    }

    override fun onInterrupt() {}

    companion object {
        private const val TAG = "MirrorA11y"
        /** 每段连续手势的时长：电脑端每 ~40ms 续一段、静止时 ~120ms 保活一次，远小于它 */
        private const val DRAG_SLICE_MS = 450L
        private const val DRAG_END_MS = 20L
        /** 最近一次开始执行注入的时间戳（uptimeMillis*1000，us）：编码回调据此算「注入→画面被采集」延迟 */
        @Volatile var lastInjectAtUs: Long = 0L
        @Volatile private var instance: MirrorA11yService? = null
        private val main = Handler(Looper.getMainLooper())

        fun isEnabled(ctx: Context): Boolean {
            val expected = "${ctx.packageName}/${MirrorA11yService::class.java.name}"
            val flat = runCatching {
                SettingsSecureGet(ctx, "enabled_accessibility_services")
            }.getOrNull().orEmpty()
            if (flat.split(':').any { it.equals(expected, ignoreCase = true) }) return true
            return instance != null
        }

        private fun SettingsSecureGet(ctx: Context, key: String): String =
            android.provider.Settings.Secure.getString(ctx.contentResolver, key) ?: ""

        /** 电脑发来一条键鼠事件（JSON），转到主线程注入。 */
        fun handleInput(json: String) {
            val svc = instance ?: return
            val t0 = android.os.SystemClock.uptimeMillis()
            main.post {
                val q = android.os.SystemClock.uptimeMillis() - t0
                svc.stQSum += q
                svc.stQN++
                if (q > svc.stQMax) svc.stQMax = q
                runCatching { svc.inject(json) }.onFailure { Log.w(TAG, "inject failed: ${it.message}") }
            }
        }

        /** 投屏统计上报里拼进去的无障碍注入计数（判断连续手势在这台机器上是否派发成功）。 */
        fun statsJson(): String {
            val svc = instance ?: return "\"a11y\":\"off\""
            val q = if (svc.stQN > 0) "${svc.stQSum / svc.stQN}ms/${svc.stQMax}ms" else "-"
            return "\"a11y\":\"d${svc.stDownOk}/${svc.stDownFail} m${svc.stMoveOk}/${svc.stMoveFail}" +
                " e${svc.stEndOk}/${svc.stEndFail} fb${svc.stFallback} t${svc.stTap} s${svc.stSwipe}\"" +
                ",\"pkg\":\"${svc.lastPkg}\",\"a11yq\":\"$q\""
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    private fun inject(json: String) {
        lastInjectAtUs = android.os.SystemClock.uptimeMillis() * 1000L
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        val (sw, sh) = screenSize()
        val w = sw.toFloat()
        val h = sh.toFloat()
        when (o.optString("op")) {
            "down" -> {
                val x = (o.optDouble("x", 0.5) * w).toFloat()
                val y = (o.optDouble("y", 0.5) * h).toFloat()
                startDrag(x, y)
            }
            "move" -> {
                val x = (o.optDouble("x", 0.5) * w).toFloat()
                val y = (o.optDouble("y", 0.5) * h).toFloat()
                dragMove(x, y)
            }
            "up" -> {
                val x = (o.optDouble("x", 0.5) * w).toFloat()
                val y = (o.optDouble("y", 0.5) * h).toFloat()
                endDrag(x, y)
            }
            "tap" -> {
                val x = (o.optDouble("x", 0.5) * w).toFloat()
                val y = (o.optDouble("y", 0.5) * h).toFloat()
                tapAt(x, y, 40L)
            }
            "long" -> {
                val x = (o.optDouble("x", 0.5) * w).toFloat()
                val y = (o.optDouble("y", 0.5) * h).toFloat()
                tapAt(x, y, 600L)
            }
            "drag" -> {
                val x1 = (o.optDouble("x1", 0.5) * w).toFloat()
                val y1 = (o.optDouble("y1", 0.5) * h).toFloat()
                val x2 = (o.optDouble("x2", 0.5) * w).toFloat()
                val y2 = (o.optDouble("y2", 0.5) * h).toFloat()
                val ms = o.optLong("ms", 260L).coerceIn(80L, 1200L)
                swipe(x1, y1, x2, y2, ms)
            }
            "scroll" -> {
                val x = (o.optDouble("x", 0.5) * w).toFloat()
                val y = (o.optDouble("y", 0.5) * h).toFloat()
                // dir=up：内容往上看（手指向下划）；dir=down：内容往下翻（手指向上划）
                val up = o.optString("dir") == "up"
                val d = h * 0.16f
                if (up) swipe(x, (y - d).coerceAtLeast(0f), x, (y + d).coerceAtMost(h), 130L)
                else swipe(x, (y + d).coerceAtMost(h), x, (y - d).coerceAtLeast(0f), 130L)
            }
            "key" -> when (o.optString("k")) {
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                "enter" -> inputKey("enter")
                "del" -> inputKey("del")
            }
            "text" -> inputText(o.optString("t"))
        }
    }

    private fun tapAt(x: Float, y: Float, durationMs: Long) {
        stTap++
        val path = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchRemote(g)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        stSwipe++
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchRemote(g)
    }

    // 手势串行队列：无障碍服务同一时刻只能派发一个手势，连续点按/滚轮时后面的会被系统拒掉。
    // 排队按顺序派发（上一个完成/取消后立刻发下一个），快速操作不丢事件也不互相打断。
    private val gestureQueue = ArrayDeque<GestureDescription>()
    private var gestureBusy = false
    private val gestureCb = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            pumpGesture()
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            pumpGesture()
        }
    }

    /** 黑幕是全屏 NOT_TOUCHABLE 的，手势直接注入即可，不再需要切换悬浮窗标志。 */
    private fun dispatchRemote(g: GestureDescription) {
        if (dragActive) return // 拖动进行中不和它抢手势通道
        if (gestureQueue.size >= 24) return
        gestureQueue.addLast(g)
        if (!gestureBusy) pumpGesture()
    }

    private fun pumpGesture() {
        val next = gestureQueue.removeFirstOrNull()
        if (next == null) {
            gestureBusy = false
            return
        }
        gestureBusy = true
        val ok = runCatching { dispatchGesture(next, gestureCb, main) }.getOrDefault(false)
        if (!ok) {
            gestureBusy = false
            pumpGesture()
        }
    }

    // ---- 实时触摸流：电脑按下/拖动/抬起 → down / move / up，连续手势（continueStroke） ----
    //
    // 之前电脑端是松开鼠标才一次性发 tap/drag：拖拽过程中手机完全不动，松开才补一个滑动动画，
    // 手感就是「不跟手」。这里把一次触摸拆成连续的 stroke 分段：down 立即 dispatch 一个
    // willContinue=true 的短切片，之后每个 move 用 continueStroke 续上（间隔必须小于切片时长），
    // up 用 willContinue=false 收尾。这样手机上看到的是真正的实时手指拖动，按下瞬间也有按压反馈。
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragActive = false
    // 连续手势派发失败时退化为「松开时补一段 swipe」（旧行为）：至少拖动还能用，不会变成一串失效点按
    private var dragFallback = false
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragStartAt = 0L

    // 诊断计数（每 2s 随投屏统计上报给电脑）
    @Volatile private var stDownOk = 0
    @Volatile private var stDownFail = 0
    @Volatile private var stMoveOk = 0
    @Volatile private var stMoveFail = 0
    @Volatile private var stEndOk = 0
    @Volatile private var stEndFail = 0
    @Volatile private var stFallback = 0
    @Volatile private var stTap = 0
    @Volatile private var stSwipe = 0
    // 主线程队列等待统计（JNI 回调 → main.post 被执行的耗时）
    @Volatile private var stQSum = 0L
    @Volatile private var stQN = 0L
    @Volatile private var stQMax = 0L

    private fun startDrag(x: Float, y: Float) {
        // 新按下：丢掉之前排队的离散手势，避免队列里排着的滑动和手指冲突
        gestureQueue.clear()
        gestureBusy = false
        dragStartX = x
        dragStartY = y
        dragStartAt = android.os.SystemClock.uptimeMillis()
        dragFallback = false
        val path = Path().apply { moveTo(x, y) }
        val stroke = try {
            GestureDescription.StrokeDescription(path, 0, DRAG_SLICE_MS, true)
        } catch (_: Throwable) {
            stDownFail++; dragFallback = true; stFallback++
            return
        }
        val g = GestureDescription.Builder().addStroke(stroke).build()
        val ok = runCatching { dispatchGesture(g, null, main) }.getOrDefault(false)
        if (ok) {
            stDownOk++
            dragStroke = stroke
            dragLastX = x
            dragLastY = y
            dragActive = true
        } else {
            // 派发失败（上一手势还没释放等）：退回松手补 swipe
            stDownFail++; dragFallback = true; stFallback++
            dragActive = false
            dragStroke = null
        }
    }

    private fun dragMove(x: Float, y: Float) {
        if (dragFallback || !dragActive) return
        var tx = x
        var ty = y
        // 原地按住时的保活点：给一个 0.05px 的微小位移，避免零长度 path 被系统拒绝（不可见，不漂移）
        if (kotlin.math.abs(tx - dragLastX) + kotlin.math.abs(ty - dragLastY) < 0.01f) {
            tx = x + 0.05f
            ty = y + 0.05f
        }
        val path = Path().apply {
            moveTo(dragLastX, dragLastY)
            lineTo(tx, ty)
        }
        val next = try {
            dragStroke?.continueStroke(path, 0, DRAG_SLICE_MS, true)
        } catch (_: Throwable) {
            null
        }
        if (next == null) {
            stMoveFail++; stFallback++
            dragFallback = true
            dragActive = false
            dragStroke = null
            return
        }
        val g = GestureDescription.Builder().addStroke(next).build()
        val ok = runCatching { dispatchGesture(g, null, main) }.getOrDefault(false)
        if (ok) {
            stMoveOk++
            dragStroke = next
            dragLastX = tx
            dragLastY = ty
        } else {
            // 续手势被拒（上一段已超时/系统不支持）：退回松手补 swipe，而不是反复重启 down
            stMoveFail++; stFallback++
            dragFallback = true
            dragActive = false
            dragStroke = null
        }
    }

    private fun endDrag(x: Float, y: Float) {
        if (dragFallback || !dragActive) {
            dragActive = false
            dragStroke = null
            dragFallback = false
            gestureBusy = false
            val dx = x - dragStartX
            val dy = y - dragStartY
            if (dx * dx + dy * dy < 100f) {
                tapAt(x, y, 30L)
            } else {
                val ms = (android.os.SystemClock.uptimeMillis() - dragStartAt).coerceIn(120L, 600L)
                swipe(dragStartX, dragStartY, x, y, ms)
            }
            return
        }
        val path = Path().apply {
            moveTo(dragLastX, dragLastY)
            lineTo(x, y)
        }
        val next = try {
            dragStroke?.continueStroke(path, 0, DRAG_END_MS, false)
        } catch (_: Throwable) {
            null
        }
        dragActive = false
        dragStroke = null
        if (next != null) {
            val g = GestureDescription.Builder().addStroke(next).build()
            val ok = runCatching { dispatchGesture(g, null, main) }.getOrDefault(false)
            if (ok) {
                stEndOk++
            } else {
                stEndFail++
                swipeOrTap(dragStartX, dragStartY, x, y)
            }
        } else {
            stEndFail++
            swipeOrTap(dragStartX, dragStartY, x, y)
        }
    }

    private fun swipeOrTap(x1: Float, y1: Float, x2: Float, y2: Float) {
        gestureBusy = false
        val dx = x2 - x1
        val dy = y2 - y1
        if (dx * dx + dy * dy < 100f) tapAt(x2, y2, 40L)
        else swipe(x1, y1, x2, y2, (android.os.SystemClock.uptimeMillis() - dragStartAt).coerceIn(120L, 600L))
    }

    /** 当前有焦点的输入框；没有就看焦点节点的可编辑子节点。 */
    private fun editable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        // 有些 WebView / 自绘输入框 focus 不标 editable，再找一下可编辑节点
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 300) {
            val n = queue.removeFirst()
            if (n.isEditable && n.isFocused) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun inputText(t: String) {
        if (t.isEmpty()) return
        val node = editable()
        if (node == null) {
            Log.w(TAG, "no editable node for text")
            return
        }
        val old = node.text?.toString().orEmpty()
        if (!setNodeText(node, old + t)) Log.w(TAG, "setText failed")
    }

    private fun inputKey(k: String) {
        val node = editable()
        if (node == null) {
            Log.w(TAG, "no editable node for key $k")
            return
        }
        if (k == "del") {
            val old = node.text?.toString().orEmpty()
            if (old.isEmpty()) return
            val cut = if (old.isNotEmpty()) old.substring(0, old.offsetByCodePoints(old.length, -1)) else old
            setNodeText(node, cut)
        } else if (k == "enter") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (!node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    // 某些老输入框不认 IME_ENTER：退化成在文本后加换行（多行输入框有效）
                    val old = node.text?.toString().orEmpty()
                    if (!setNodeText(node, old + "\n")) Log.w(TAG, "enter failed")
                }
            } else {
                val old = node.text?.toString().orEmpty()
                setNodeText(node, old + "\n")
            }
        }
    }
}
