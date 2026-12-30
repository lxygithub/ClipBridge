package top.ieop.clipbridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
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
        /** 拖动每段 stroke 的时长：用「距上一段的真实经过时间」，上限 48ms（久停后移动不出现长拖尾） */
        private const val DRAG_MAX_MS = 48L
        /** 按下时那一下 DOWN 手势的时长（只需几十微秒内落地，取小值） */
        private const val DRAG_DOWN_MS = 4L
        /** 滚轮：虚拟手指每个切片 8ms，最高移动速度（px/s），松手前先在终点静止 WHEEL_HOLD_MS 再抬起 */
        private const val WHEEL_SLICE_MS = 8L
        private const val WHEEL_SPEED_PX_PER_S = 1600f
        private const val WHEEL_HOLD_MS = 130L
        /** 一格滚轮移动的屏高比例（0.035*2400 ≈ 84px，接近桌面滚轮 3~4 行） */
        private const val WHEEL_STEP_RATIO = 0.035f
        /**
         * 最近一次注入的时间戳（uptimeMillis*1000，us）：编码回调取走并清零，
         * 这样每个采样都是「这次注入 → 紧随其后的第一帧编码输出」，不会被静止期拉偏。
         */
        val lastInjectAtUs = java.util.concurrent.atomic.AtomicLong(0L)
        @Volatile private var instance: MirrorA11yService? = null

        /**
         * 输入专用线程（和 RustDesk 一样不占主线程）：主线程要跑界面/无障碍事件回调，
         * 偶尔被占住几十毫秒（日志里 a11yq 曾到 56ms），输入排队后成批涌入，触摸就会一跳一跳。
         * 所有键鼠事件/手势回调/滚轮节拍统一在这条线程上串行执行。
         */
        private val inputHandler: Handler by lazy {
            val t = android.os.HandlerThread("clipbridge-input")
            t.start()
            Handler(t.looper)
        }

        private class PendingInput(val at: Long, val json: String)
        private val inputLock = Any()
        private val inputQueue = ArrayDeque<PendingInput>()
        private var inputDrainScheduled = false
        private val drainInputs = Runnable {
            while (true) {
                val next: PendingInput
                synchronized(inputLock) {
                    if (inputQueue.isEmpty()) {
                        inputDrainScheduled = false
                        return@Runnable
                    }
                    next = inputQueue.removeFirst()
                }
                val svc = instance ?: continue
                val q = android.os.SystemClock.uptimeMillis() - next.at
                svc.stQSum += q
                svc.stQN++
                if (q > svc.stQMax) svc.stQMax = q
                runCatching { svc.inject(next.json) }.onFailure { Log.w(TAG, "inject failed: ${it.message}") }
            }
        }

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

        /**
         * 电脑发来一条键鼠事件（JSON）：交给输入专用线程处理，不经过主线程。
         * 队列里连续排队的 move 只保留最新一条（位置以最新为准，时间戳沿用最早那条便于观察排队延迟）。
         */
        fun handleInput(json: String) {
            if (instance == null) return
            val now = android.os.SystemClock.uptimeMillis()
            val isMove = json.startsWith("{\"op\":\"move\"")
            synchronized(inputLock) {
                val last = if (inputQueue.isEmpty()) null else inputQueue[inputQueue.size - 1]
                if (isMove && last != null && last.json.startsWith("{\"op\":\"move\"")) {
                    inputQueue[inputQueue.size - 1] = PendingInput(last.at, json)
                } else {
                    inputQueue.addLast(PendingInput(now, json))
                }
                if (inputDrainScheduled) return
                inputDrainScheduled = true
            }
            inputHandler.post(drainInputs)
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
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, inputHandler)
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
            inputHandler.removeCallbacks(wheelTick)
        }
        wheelTickPending = true
        inputHandler.postDelayed(wheelTick, delay)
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
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, inputHandler)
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
        inputHandler.removeCallbacks(wheelTick)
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
                dispatchGesture(GestureDescription.Builder().addStroke(up).build(), null, inputHandler)
            }
        }
    }

    private fun wheelCancel() {
        if (!wheelActive && !wheelTickPending) return
        wheelActive = false
        wheelStroke = null
        inputHandler.removeCallbacks(wheelTick)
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
        val ok = runCatching { dispatchGesture(next, gestureCb, inputHandler) }.getOrDefault(false)
        if (!ok) {
            gestureBusy = false
            pumpGesture()
        }
    }

    // ---- 实时触摸流：电脑按下/拖动/抬起 → down / move / up，连续手势（continueStroke） ----
    //
    // 参考 RustDesk 的 InputService（同为无障碍 dispatchGesture，没有 ADB/root）：
    // 每来一个鼠标 move 就**立刻**续一段 continueStroke，时长 = 「距上一段的真实经过时间」，
    // 不再用固定切片/攒批。这样每段手势正好占用真实流逝的时间：AOSP MotionEventInjector
    // 按 mLastScheduledEventTime 顺序排期时不会积压（之前每段固定 450ms 会越排越长变慢动作），
    // 而且框架会按屏幕刷新率在时长内插值出中间触点——鼠标 30Hz 也能滑出 120Hz 连续轨迹，
    // 不会像固定 6ms 切片那样「瞬移一下再停一下」。时长上限 DRAG_MAX_MS 防止久按后拖出长拖尾；
    // 静止按住不派发，指针保持按下（长按自然成立）。
    private var dragStroke: GestureDescription.StrokeDescription? = null
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var dragLastEmitAt = 0L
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
        // 新按下：丢掉之前排队的离散手势/滚轮，避免和手指冲突
        wheelCancel()
        gestureQueue.clear()
        gestureBusy = false
        dragStartX = x
        dragStartY = y
        dragStartAt = android.os.SystemClock.uptimeMillis()
        dragFallback = false
        val path = Path().apply { moveTo(x, y) }
        val stroke = try {
            GestureDescription.StrokeDescription(path, 0, DRAG_DOWN_MS, true)
        } catch (_: Throwable) {
            stDownFail++; dragFallback = true; stFallback++
            return
        }
        val g = GestureDescription.Builder().addStroke(stroke).build()
        val ok = runCatching { dispatchGesture(g, null, inputHandler) }.getOrDefault(false)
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
    }

    /**
     * 立刻把手指从上一个点续到 (x, y)，时长 = 距上一段的真实经过时间（1..DRAG_MAX_MS）。
     * willContinue=false 用于抬手收尾（结束时同样用真实间隔，手指自然滑到终点再抬起）。
     */
    private fun emitDragTo(x: Float, y: Float, willContinue: Boolean): Boolean {
        val cur = dragStroke
        if (!dragActive || dragFallback || cur == null) return false
        val now = android.os.SystemClock.uptimeMillis()
        val dur = (now - dragLastEmitAt).coerceIn(1L, DRAG_MAX_MS)
        val path = Path().apply {
            moveTo(dragLastX, dragLastY)
            lineTo(x, y)
        }
        val next = try {
            cur.continueStroke(path, 0, dur, willContinue)
        } catch (_: Throwable) {
            null
        }
        if (next == null) {
            failDrag()
            return false
        }
        val ok = runCatching {
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, inputHandler)
        }.getOrDefault(false)
        if (!ok) {
            failDrag()
            return false
        }
        dragStroke = next
        dragLastX = x
        dragLastY = y
        dragLastEmitAt = now
        if (willContinue) stMoveOk++ else stEndOk++
        return true
    }

    private fun dragMove(x: Float, y: Float) {
        if (dragFallback || !dragActive) return
        if (sameRounded(x, y, dragLastX, dragLastY)) return
        emitDragTo(x, y, true)
    }

    private fun endDrag(x: Float, y: Float) {
        if (dragFallback || !dragActive || dragStroke == null) {
            dragActive = false
            dragStroke = null
            dragFallback = false
            gestureBusy = false
            swipeOrTap(dragStartX, dragStartY, x, y)
            return
        }
        val ok = emitDragTo(x, y, false)
        dragActive = false
        dragStroke = null
        if (!ok) {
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
