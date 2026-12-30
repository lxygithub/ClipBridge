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
        /** 每段连续手势的时长：按屏幕帧节奏切片（6ms 一段，匹配 120Hz 触控/显示采样） */
        private const val DRAG_SLICE_MS = 6L
        private const val DRAG_END_MS = 6L
        /** 滚轮：虚拟手指每个切片 8ms，最高移动速度（px/s），松手前先在终点静止 WHEEL_HOLD_MS 再抬起 */
        private const val WHEEL_SLICE_MS = 8L
        private const val WHEEL_SPEED_PX_PER_S = 2600f
        private const val WHEEL_HOLD_MS = 130L
        /** 一格滚轮移动的屏高比例（0.035*2400 ≈ 84px，接近桌面滚轮 3~4 行） */
        private const val WHEEL_STEP_RATIO = 0.035f
        /**
         * 最近一次注入的时间戳（uptimeMillis*1000，us）：编码回调取走并清零，
         * 这样每个采样都是「这次注入 → 紧随其后的第一帧编码输出」，不会被静止期拉偏。
         */
        val lastInjectAtUs = java.util.concurrent.atomic.AtomicLong(0L)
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
        lastInjectAtUs.set(android.os.SystemClock.uptimeMillis() * 1000L)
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
                // dir=up：内容往上看（手指往下划）；dir=down：内容往下翻（手指往上划）
                val up = o.optString("dir") == "up"
                val n = o.optInt("n", 1).coerceIn(1, 3)
                onWheel(x, y, up, n)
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
        wheelCancel()
        stTap++
        val path = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        dispatchRemote(g)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        wheelCancel()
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

    // ---- 滚轮：一根「虚拟手指」连续滑动 ----
    //
    // 之前一格滚轮 = 一段独立 swipe + 停住再抬手：每格只有 6~10 帧画面，中间还停 120ms，
    // 快速滚轮时后一格直接取消前一格，滚起来一卡一卡。
    // 现在滚轮按住不动，把每格滚轮量累加成一个目标位移（一格约 3.5% 屏高），
    // 主线程按 8ms 切片以固定速度（2600px/s）把手指朝目标推过去：连续滚 = 连续 60fps 滚动；
    // 停下来后手指在原地静止 ≥130ms 再抬起，松手速度≈0 不会触发 fling。
    private var wheelActive = false
    private var wheelStroke: GestureDescription.StrokeDescription? = null
    private var wheelX = 0f
    private var wheelLastY = 0f
    private var wheelTargetY = 0f
    private var wheelLastEmitAt = 0L
    private var wheelArrivedAt = 0L
    private var wheelTickPending = false

    private fun onWheel(x: Float, y: Float, up: Boolean, n: Int) {
        if (dragActive) return
        val h = resources.displayMetrics.heightPixels.toFloat()
        if (!wheelActive) {
            gestureQueue.clear()
            gestureBusy = false
            val path = Path().apply { moveTo(x, y) }
            val stroke = try {
                GestureDescription.StrokeDescription(path, 0, WHEEL_SLICE_MS, true)
            } catch (_: Throwable) {
                return
            }
            val ok = runCatching {
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, main)
            }.getOrDefault(false)
            if (!ok) return
            wheelStroke = stroke
            wheelX = x
            wheelLastY = y
            wheelTargetY = y
            wheelLastEmitAt = android.os.SystemClock.uptimeMillis()
            wheelActive = true
            stDownOk++
        }
        // 方向：up（内容往上看）= 手指往下划（y 变大）
        val step = h * WHEEL_STEP_RATIO * n
        wheelTargetY = (wheelTargetY + if (up) step else -step).coerceIn(1f, h - 1f)
        wheelArrivedAt = 0L
        ensureWheelTick(0L)
    }

    private fun ensureWheelTick(delay: Long) {
        if (!wheelActive) return
        if (wheelTickPending) {
            if (delay > 0L) return
            main.removeCallbacks(wheelTick)
        }
        wheelTickPending = true
        main.postDelayed(wheelTick, delay)
    }

    private val wheelTick = object : Runnable {
        override fun run() {
            wheelTickPending = false
            if (!wheelActive) return
            val now = android.os.SystemClock.uptimeMillis()
            val lastR = Math.round(wheelLastY)
            val targetR = Math.round(wheelTargetY)
            if (targetR != lastR) {
                val maxStep = WHEEL_SPEED_PX_PER_S * WHEEL_SLICE_MS / 1000f
                var ny = wheelLastY + (wheelTargetY - wheelLastY).coerceIn(-maxStep, maxStep)
                // 每段至少跨过 1px（取整后要变），否则这一帧没有任何触点变化
                if (Math.round(ny) == lastR) {
                    ny = if (targetR > lastR) (lastR + 1).toFloat() else (lastR - 1).toFloat()
                }
                if (wheelEmit(ny)) {
                    val wait = (WHEEL_SLICE_MS -
                        (android.os.SystemClock.uptimeMillis() - wheelLastEmitAt)).coerceAtLeast(0L)
                    ensureWheelTick(wait)
                }
                return
            }
            // 已经走到目标：在终点静止够 WHEEL_HOLD_MS 再抬手
            if (wheelArrivedAt == 0L) wheelArrivedAt = now
            val still = now - wheelArrivedAt
            if (still >= WHEEL_HOLD_MS) {
                wheelLift()
            } else {
                ensureWheelTick(WHEEL_HOLD_MS - still + 2)
            }
        }
    }

    private fun wheelEmit(ny: Float): Boolean {
        val cur = wheelStroke ?: return false
        val path = Path().apply {
            moveTo(wheelX, wheelLastY)
            lineTo(wheelX, ny)
        }
        val next = try {
            cur.continueStroke(path, 0, WHEEL_SLICE_MS, true)
        } catch (_: Throwable) {
            null
        }
        if (next == null) {
            wheelCancel()
            return false
        }
        val ok = runCatching {
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, main)
        }.getOrDefault(false)
        if (!ok) {
            wheelCancel()
            return false
        }
        wheelStroke = next
        wheelLastY = ny
        wheelLastEmitAt = android.os.SystemClock.uptimeMillis()
        stMoveOk++
        return true
    }

    private fun wheelLift() {
        val cur = wheelStroke
        wheelActive = false
        wheelStroke = null
        main.removeCallbacks(wheelTick)
        wheelTickPending = false
        if (cur == null) return
        // 零长度续段：手指原地抬起（已静止 ≥130ms，VelocityTracker 最近窗口无位移 → 不触发 fling）
        val path = Path().apply { moveTo(wheelX, wheelLastY) }
        val up = try {
            cur.continueStroke(path, 0, WHEEL_SLICE_MS, false)
        } catch (_: Throwable) {
            null
        }
        if (up != null) {
            runCatching {
                dispatchGesture(GestureDescription.Builder().addStroke(up).build(), null, main)
            }
        }
    }

    private fun wheelCancel() {
        if (!wheelActive && !wheelTickPending) return
        wheelActive = false
        wheelStroke = null
        main.removeCallbacks(wheelTick)
        wheelTickPending = false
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
    // AOSP MotionEventInjector 的时序规则：新派发的 gesture 若在上一个还在播时到达，会被排到
    // 「上一个 gesture 最后一个事件的时刻」之后（mLastScheduledEventTime），按顺序慢慢播。
    // 所以不能每个 move 都续一段长 stroke（原来 450ms/段 + 120ms 保活）：队列会越排越长，
    // 触摸按 450ms/段慢动作重放，松手后画面还在拖，延迟累积到几秒 —— 这就是「不跟手」。
    //
    // 现在按屏幕帧节奏切片（DRAG_SLICE_MS≈16ms）：主线程每拍最多续一段、只朝最新目标点走，
    // 两次 move 之间的多余位置直接合并；静止按住时不派发（指针保持按下，不需要保活事件）；
    // 抬手用最后一小段 willContinue=false 收尾。任意时刻排队中的触摸事件最多只有一段。
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragTargetX = 0f
    private var dragTargetY = 0f
    private var dragLastEmitAt = 0L
    private var dragActive = false
    private var dragTickPending = false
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
        // 新按下：丢掉之前排队的离散手势/滚轮，避免和手指冲突
        wheelCancel()
        main.removeCallbacks(dragTick)
        dragTickPending = false
        gestureQueue.clear()
        gestureBusy = false
        dragStartX = x
        dragStartY = y
        dragStartAt = android.os.SystemClock.uptimeMillis()
        dragFallback = false
        dragTargetX = x
        dragTargetY = y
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
            dragLastEmitAt = android.os.SystemClock.uptimeMillis()
            dragActive = true
        } else {
            // 派发失败（上一手势还没释放等）：退回松手补 swipe
            stDownFail++; dragFallback = true; stFallback++
            dragActive = false
            dragStroke = null
        }
    }

    private fun sameRounded(ax: Float, ay: Float, bx: Float, by: Float): Boolean =
        Math.round(ax) == Math.round(bx) && Math.round(ay) == Math.round(by)

    private fun failDrag() {
        stMoveFail++; stFallback++
        dragFallback = true
        dragActive = false
        dragStroke = null
        dragTickPending = false
        main.removeCallbacks(dragTick)
    }

    /** 拍子：把当前位置朝最新目标点续一小段；还没走到就在下一拍继续。 */
    private val dragTick = object : Runnable {
        override fun run() {
            dragTickPending = false
            if (!dragActive || dragFallback) return
            dragEmit()
            if (!dragActive || dragFallback) return
            if (!sameRounded(dragTargetX, dragTargetY, dragLastX, dragLastY)) {
                val wait = (DRAG_SLICE_MS -
                    (android.os.SystemClock.uptimeMillis() - dragLastEmitAt)).coerceAtLeast(0L)
                dragTickPending = true
                main.postDelayed(this, wait)
            }
        }
    }

    /** 派发一段到当前目标点的短 stroke；返回是否真的派发了一段。 */
    private fun dragEmit(): Boolean {
        val cur = dragStroke
        if (!dragActive || dragFallback || cur == null) return false
        if (sameRounded(dragTargetX, dragTargetY, dragLastX, dragLastY)) return false
        val path = Path().apply {
            moveTo(dragLastX, dragLastY)
            lineTo(dragTargetX, dragTargetY)
        }
        val next = try {
            cur.continueStroke(path, 0, DRAG_SLICE_MS, true)
        } catch (_: Throwable) {
            null
        }
        if (next == null) {
            failDrag()
            return false
        }
        val g = GestureDescription.Builder().addStroke(next).build()
        val ok = runCatching { dispatchGesture(g, null, main) }.getOrDefault(false)
        if (!ok) {
            failDrag()
            return false
        }
        stMoveOk++
        dragStroke = next
        dragLastX = dragTargetX
        dragLastY = dragTargetY
        dragLastEmitAt = android.os.SystemClock.uptimeMillis()
        return true
    }

    private fun dragMove(x: Float, y: Float) {
        if (dragFallback || !dragActive) return
        dragTargetX = x
        dragTargetY = y
        if (sameRounded(x, y, dragLastX, dragLastY)) return
        // 按节拍续段：距上一段已过一个切片就立刻派发（不绕主线程事件队列一轮），
        // 否则排到切片结束再发，保证排队中的触摸事件永远不超过一段
        val wait = (DRAG_SLICE_MS -
            (android.os.SystemClock.uptimeMillis() - dragLastEmitAt)).coerceAtLeast(0L)
        if (wait <= 0L) {
            if (dragTickPending) {
                main.removeCallbacks(dragTick)
                dragTickPending = false
            }
            dragEmit()
        } else if (!dragTickPending) {
            dragTickPending = true
            main.postDelayed(dragTick, wait)
        }
    }

    private fun endDrag(x: Float, y: Float) {
        dragTickPending = false
        main.removeCallbacks(dragTick)
        if (dragFallback || !dragActive || dragStroke == null) {
            dragActive = false
            dragStroke = null
            dragFallback = false
            gestureBusy = false
            swipeOrTap(dragStartX, dragStartY, x, y)
            return
        }
        dragTargetX = x
        dragTargetY = y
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
                return
            }
        }
        stEndFail++
        swipeOrTap(dragStartX, dragStartY, x, y)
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
