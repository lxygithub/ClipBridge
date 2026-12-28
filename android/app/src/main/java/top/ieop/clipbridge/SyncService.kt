package top.ieop.clipbridge

import android.app.AlarmManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * 实时模式常驻服务：持有到 Windows 的 iroh 长连接，收到推送就发通知。
 *
 * 生命周期：MainActivity / 开机自启 / 快捷方式入口都可以拉起它；
 * Rust 侧自带 supervisor，连接断了会 3s 退避重连，所以这里不做重连逻辑。
 */
class SyncService : Service(), BridgeListener {

    @Volatile
    private var started = false

    /** 上次确认真活着的时间（onState("connected")）；0 = 这次启动后还没连上过 */
    @Volatile
    private var lastConnectedAt = 0L

    /** 这次会话是什么时候拉起来的：还没连上过时，用它算「是不是已经等太久了」 */
    @Volatile
    private var startedAt = 0L

    /** 上次自愈的时间，防抖：重建端点要几秒，别来回抖 */
    @Volatile
    private var lastHealAt = 0L

    /** startBridge / 自愈 互斥：onStartCommand 和看门狗可能同时动手 */
    private val startLock = Any()

    @Volatile
    private var watchdog: Thread? = null

    private var netCallback: ConnectivityManager.NetworkCallback? = null

    /** 黑屏中用户按电源键点亮屏幕：收到亮屏广播就自动撤黑幕并通知电脑 */
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                if (MirrorBlackout.isShowing()) MirrorBlackout.wakeFromScreenOn(this@SyncService)
            }
        }
    }
    private var screenReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        // 服务可能先于 Activity 起来（开机自启），历史也在这里读一次
        BridgeState.attach(this)
        // 发送失败记录同理：后台发出去的东西也得留痕
        FailedSends.attach(this)
        watchNetwork()
        watchHealth()
        runCatching {
            registerReceiver(screenOnReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            })
            screenReceiverRegistered = true
        }
    }

    /**
     * 网络变化是「连不上」最常见的触发点：休眠掉网、Wi-Fi 换 4G、飞行模式进出。
     * 新网一起来给 5 秒自连机会，还连不上就把会话整个重建（endpoint 绑的旧 socket 已经废了）。
     */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // 换网/VPN 开关都会走到这里：先按新网络重新决定要不要绕 VPN，
                // 再决定是否自愈（绑定只对之后创建的 socket 生效，旧连接得重建才吃到）
                runCatching { VpnBypass.apply(this@SyncService) }
                if (BridgeState.state.value == "connected") return
                Handler(Looper.getMainLooper()).postDelayed({
                    if (BridgeState.state.value != "connected") heal("network changed")
                }, 5000)
            }
        }
        // 只关心「当前默认网络」，别为每个网卡都存一份
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess { netCallback = cb }
        if (netCallback == null) {
            // 老系统/个别 ROM 上 registerDefaultNetworkCallback 会抛，退回全量回调
            runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb) }
                .onSuccess { netCallback = cb }
        }
    }

    /**
     * 保活看门狗：MIUI/EMUI 把后台网络掐了之后，iroh 的 endpoint 有时会卡在「拨不通但也不报错」，
     * 光靠 Rust 里的退避重连永远连不上——表现就是回到前台一直「未连接（自动重试中）」。
     * 这里按「多久没真连上」判断，超时就 nativeStop + nativeStart 重建会话（和手动杀进程重开等价的快路径）。
     */
    private fun watchHealth() {
        if (watchdog != null) return
        watchdog = Thread({
            while (true) {
                try {
                    Thread.sleep(10_000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
                if (!started) continue
                val now = System.currentTimeMillis()
                val since = if (lastConnectedAt > 0) lastConnectedAt else startedAt
                val down = BridgeState.state.value != "connected"
                // 后台放宽阈值：整夜待机 + 断网时不停重建端点只会白耗电
                val limit = if (appVisible) UNHEALTHY_MS else UNHEALTHY_BG_MS
                if (down && now - since > limit) heal("stuck ${(now - since) / 1000}s")
            }
        }, "bridge-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /** 现在有没有可用的数据网络：没有网络时重建端点纯属白折腾，等 onAvailable 就行。 */
    private fun hasNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val net = cm.activeNetwork ?: return false
        val cap = cm.getNetworkCapabilities(net) ?: return false
        return cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 重建会话：先把旧 endpoint 关掉（阻塞，放子线程），再按当前配置重新连。 */
    private fun heal(reason: String) {
        if (!hasNetwork()) return
        val now = System.currentTimeMillis()
        val gap = if (appVisible) HEAL_GAP_MS else HEAL_GAP_BG_MS
        if (lastHealAt != 0L && now - lastHealAt < gap) return
        synchronized(startLock) {
            if (lastHealAt != 0L && now - lastHealAt < gap) return
            lastHealAt = now
            Log.w(TAG, "self-heal: $reason")
        }
        // 让 UI 立刻从「自动重试中」翻成「正在连接」，别让人以为卡死了
        BridgeState.set("connecting")
        Notifier.updateService(this, "connecting")
        Thread({
            runCatching { Native.nativeStop() }
            val prefs = Prefs(this)
            if (prefs.isConfigured) startBridge(prefs)
        }, "bridge-heal").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须第一时间 startForeground，否则 5s 内会被系统判 ANR/崩溃
        if (intent?.action == ACTION_START_MIRROR) {
            // 用户刚同意录屏：带 mediaProjection 类型切前台（Android 14 要求先有该类型 FGS 才能取 MediaProjection）
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        Notifier.FG_ID,
                        Notifier.serviceNotification(this, BridgeState.state.value),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(Notifier.FG_ID, Notifier.serviceNotification(this, BridgeState.state.value))
                }
            }
            val code = intent.getIntExtra(EXTRA_MIRROR_CODE, 0)
            val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_MIRROR_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_MIRROR_DATA)
            }
            if (data == null) {
                Log.w(TAG, "mirror start without consent data")
                return START_STICKY
            }
            Notifier.cancelMirrorRequest(this)
            MirrorProjection.start(this, code, data)
            Notifier.showMirrorRunning(this)
        } else {
            // 不能再用 2 参 startForeground：Android 14 会按 Manifest 里声明的全部类型
            // （含 mediaProjection）起前台，而普通启动时用户还没授权录屏 → SecurityException 闪退。
            // 普通启动只显式声明 specialUse，等用户同意录屏后才在 START_MIRROR 分支加上 mediaProjection。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    Notifier.FG_ID,
                    Notifier.serviceNotification(this, BridgeState.state.value),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(Notifier.FG_ID, Notifier.serviceNotification(this, BridgeState.state.value))
            }
        }

        if (intent?.action == ACTION_STOP_MIRROR) {
            MirrorProjection.stop(this)
            MirrorBlackout.hide(this)
            return START_STICKY
        }

        if (intent?.action == ACTION_TOGGLE_BLACKOUT) {
            toggleBlackout()
            return START_STICKY
        }

        if (intent?.action == Prefs.ACTION_STOP) {
            Native.nativeStop()
            started = false
            cancelWake()
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_RESTART) {
            // 切到另一台电脑 / 外部要求重建：先拆旧连接（nativeStop 会阻塞，放子线程），再按新配置重连
            synchronized(startLock) {
                started = false
                lastConnectedAt = 0L
                // 外部显式要求重建时不防抖（用户点了切换就该立刻换）
                lastHealAt = 0L
            }
            Thread {
                Native.nativeStop()
                val prefs = Prefs(this)
                if (prefs.isConfigured) startBridge(prefs)
            }.start()
            return START_STICKY
        }

        if (intent?.action == ACTION_CANCEL_TRANSFER) {
            // 通知栏「取消」：Rust 侧会中断接收、删掉半截文件并让 PC 停止重试
            Thread { Native.nativeCancelTransfer() }.start()
            return START_STICKY
        }

        val prefs = Prefs(this)
        if (!prefs.isConfigured) {
            if (MirrorProjection.isRunning) return START_STICKY
            Log.w(TAG, "no peer configured, service stops")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!started) startBridge(prefs)
        // 15 分钟一次的兜底唤醒：服务被系统/厂商后台策略杀掉后，靠它把前台服务再拉回来。
        // inexact + ELAPSED_REALTIME_WAKEUP 不亮屏，Doze 下由系统合并，尽量少耗电。
        scheduleWake()
        return START_STICKY
    }

    private fun scheduleWake() {
        val am = getSystemService(AlarmManager::class.java)
        if (am == null) {
            Log.w(TAG, "no AlarmManager, wake-up skipped")
            return
        }
        val pi = PendingIntent.getBroadcast(
            this,
            WAKE_REQUEST,
            Intent(this, WakeReceiver::class.java).setAction(ACTION_WAKE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + WAKE_INTERVAL_MS,
            WAKE_INTERVAL_MS,
            pi
        )
    }

    private fun cancelWake() {
        val am = getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            this,
            WAKE_REQUEST,
            Intent(this, WakeReceiver::class.java).setAction(ACTION_WAKE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
    }

    private fun startBridge(prefs: Prefs) {
        synchronized(startLock) {
            started = true
            startedAt = System.currentTimeMillis()
            // 新会话的「多久没连上」从这里重新算，别拿上一轮的连接时间去比
            lastConnectedAt = 0L
        }
        // 建 endpoint 前先决定走不走 VPN：TUN 一旦接管默认路由，直连候选就变成隧道内网地址，
        // 对端摸不到，结果就是「一开 VPN 永远中继」
        runCatching { VpnBypass.apply(this) }
        val dir = filesDir.absolutePath
        // 逗号分隔的多台电脑：Rust 侧按顺序试，一台连不上自动换下一台
        val peer = prefs.connectionPeers().joinToString(",")
        val relay = prefs.relay
        // 建端点会阻塞几秒（等 relay online），不能占主线程
        Thread({
            val ok = runCatching {
                Native.nativeStart(dir, peer, relay, deviceName(), this)
            }.getOrDefault(false)
            if (!ok) {
                started = false
                BridgeState.set("error:启动失败")
                Notifier.updateService(this, "error:启动失败")
            }
        }, "bridge-start").start()
    }

    /** 当前目标电脑的 id：给时间线条目打上归属，多台电脑的 seq 才不会互相覆盖 */
    private fun peerKey(): String = runCatching { Native.nativePeerId() }.getOrDefault("")

    /** 电脑端要显示的设备名：厂商 + 型号，去掉「小米 小米15」这种重复前缀。 */
    private fun deviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val brand = Build.MANUFACTURER?.trim().orEmpty()
        if (model.isEmpty()) return "Android"
        val pretty = model.replaceFirstChar { it.uppercase() }
        return if (brand.isEmpty() || model.lowercase().startsWith(brand.lowercase())) {
            pretty
        } else {
            "$brand $pretty"
        }
    }

    override fun onClipText(seq: Long, text: String) {
        BridgeState.lastSeq.value = seq
        BridgeState.push(ClipItem(seq = seq, text = text, peer = peerKey()))
        Notifier.showText(this, seq, text)
    }

    override fun onState(state: String) {
        BridgeState.set(state)
        Notifier.updateService(this, state)
        if (state == "connected") {
            lastConnectedAt = System.currentTimeMillis()
        }
    }

    /** 电脑自报名字：id 与名字出自同一条 HELLO，直接落配对表（列表里就不会重名串味） */
    override fun onPeerName(id: String, name: String) {
        if (id.isBlank() || name.isBlank()) return
        runCatching { Prefs(this).rememberPeer(id, name) }
    }

    override fun onFile(name: String, path: String, size: Long) {
        // 电脑发来的文件直接进系统「下载」目录：导出成功就只留那一份，私有 inbox 那份删掉；
        // 导出失败（权限被拒/空间不足）才退回私有路径，至少还能点开看
        // 大文件别在回调线程里搬：那根线程同时还在推进这条连接（心跳、下一个文件都靠它）
        if (size <= INLINE_COPY_BYTES) {
            deliver(name, size, path)
        } else {
            Thread { deliver(name, size, path) }.start()
        }
    }

    /** 落地 + 进时间线 + 通知。导出到「下载」成功就用那份，失败退回私有路径。 */
    private fun deliver(name: String, size: Long, path: String) {
        val exported = Downloads.export(this, File(path))
        // 落盘时可能因重名被改名，列表和通知都用真实文件名
        val shown = exported?.name ?: name
        val ref = exported?.ref ?: path
        // 文件不再是独立列表，直接作为一条普通时间线条目（点开就能看）
        BridgeState.pushFile(name = shown, size = size, path = ref, outgoing = false)
        Notifier.showFile(this, shown, size, path = ref)
    }

    override fun onImage(seq: Long, path: String, w: Long, h: Long) {
        BridgeState.lastSeq.value = seq
        BridgeState.pushImage(path, w.toInt(), h.toInt(), outgoing = false, peer = peerKey())
        // 图片也挂「分享」，通知栏里一步就能甩进微信
        Notifier.showText(this, seq, "图片 ${w}×${h} · 已存到手机", imagePath = path)
    }

    /** 历史快照：只填时间线，不通知（否则一次补 20 条会炸一堆通知）。 */
    override fun onHistory(json: String) {
        val obj = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        val rows = obj.optJSONArray("items") ?: return
        val list = ArrayList<ClipItem>(rows.length())
        for (i in 0 until rows.length()) {
            val row = runCatching { rows.getJSONArray(i) }.getOrNull() ?: continue
            list += ClipItem(
                seq = row.getLong(0),
                text = row.getString(1),
                peer = peerKey(),
                // 电脑侧给的是秒级 mtime
                ts = row.optLong(2, 0L) * 1000L
            )
        }
        BridgeState.pushHistory(list)
    }

    /** 手机发出去的进度：通知栏 + 应用内进度条一起推。 */
    override fun onFileSendProgress(name: String, done: Long, total: Long) {
        BridgeState.setSending(name, done, total)
        Notifier.updateSendProgress(this, name, done, total)
    }

    override fun onFileProgress(name: String, done: Long, total: Long) {
        // total == 0 是「被取消」的约定信号
        if (total <= 0) Notifier.showFileCanceled(this, name)
        else Notifier.updateFileProgress(this, name, done, total)
    }

    override fun onMirrorRequest() {
        // 已经在投屏（用户是从手机端发起的）就忽略重复请求，别弹出无效的授权提醒
        if (MirrorProjection.isRunning) return
        Notifier.showMirrorRequest(this)
    }

    override fun onMirrorStop() {
        // 这个回调来自 Rust/JNI 网络线程：不能在该线程直接调 nativeSendMirrorEnd
        // （会重入 tokio runtime 导致 panic）；MediaCodec/悬浮窗收尾也统一回主线程做
        Handler(Looper.getMainLooper()).post {
            MirrorProjection.stop(this)
            MirrorBlackout.hide(this)
            pendingBlackout = false
        }
    }

    override fun onMirrorInput(json: String) {
        MirrorA11yService.handleInput(json)
    }

    override fun onMirrorKeyframe() {
        MirrorProjection.requestKeyFrame()
    }

    /** 电脑投屏页点了「手机黑屏 / 点亮屏幕」。 */
    override fun onMirrorBlackout(on: Boolean) {
        Handler(Looper.getMainLooper()).post {
            if (on) {
                if (!MirrorProjection.isRunning) return@post
                if (MirrorBlackout.show(this)) {
                    pendingBlackout = false
                    Notifier.showMirrorRunning(this, true)
                } else {
                    pendingBlackout = true
                    Notifier.showOverlayNeeded(this)
                }
            } else {
                pendingBlackout = false
                MirrorBlackout.hide(this)
                if (MirrorProjection.isRunning) Notifier.showMirrorRunning(this, false)
            }
        }
    }

    /** 通知栏「手机黑屏 / 点亮屏幕」按钮。 */
    private fun toggleBlackout() {
        if (MirrorBlackout.isShowing()) {
            MirrorBlackout.hide(this)
            if (MirrorProjection.isRunning) Notifier.showMirrorRunning(this, false)
            return
        }
        if (!MirrorProjection.isRunning) return
        if (!MirrorBlackout.canDraw(this)) {
            pendingBlackout = true
            Notifier.showOverlayNeeded(this)
            return
        }
        if (MirrorBlackout.show(this)) {
            pendingBlackout = false
            Notifier.showMirrorRunning(this, true)
        } else {
            pendingBlackout = true
            Notifier.showOverlayNeeded(this)
        }
    }

    override fun onFileSent(name: String, ok: Boolean) {
        // 收尾：不管成没成，应用内的进度条都得撤掉
        BridgeState.clearSending()
        if (ok) {
            // 文件本体在电脑上，条目里只留流水，点开提示位置
            InFlight.ok(name)
            BridgeState.pushFile(name = name, size = 0, path = null, outgoing = true)
        } else {
            // 校验没过：把 outbox 里那份副本挂到失败记录上，列表里能重发
            InFlight.fail(this, name, "电脑校验没过（传输中断）")
        }
        Notifier.showFileSent(this, name, ok)
    }

    override fun onDestroy() {
        netCallback?.let { cb ->
            runCatching {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            }
        }
        netCallback = null
        watchdog?.interrupt()
        watchdog = null
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOnReceiver) }
            screenReceiverRegistered = false
        }
        MirrorProjection.stop(this)
        Native.nativeStop()
        started = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "SyncService"

        /** 这么大的文件直接当场搬；更大的挪到工作线程，别卡住连接回调线程 */
        private const val INLINE_COPY_BYTES = 8L * 1024 * 1024

        const val ACTION_CANCEL_TRANSFER = "top.ieop.clipbridge.CANCEL_TRANSFER"
        const val ACTION_RESTART = "top.ieop.clipbridge.RESTART"
        const val ACTION_WAKE = "top.ieop.clipbridge.WAKE"
        const val ACTION_START_MIRROR = "top.ieop.clipbridge.START_MIRROR"
        const val ACTION_STOP_MIRROR = "top.ieop.clipbridge.STOP_MIRROR"
        const val ACTION_TOGGLE_BLACKOUT = "top.ieop.clipbridge.TOGGLE_BLACKOUT"
        const val EXTRA_MIRROR_CODE = "mirror_code"
        const val EXTRA_MIRROR_DATA = "mirror_data"

        /** 兜底唤醒周期：15 分钟是 AlarmManager 能用的最短周期，再短就是白耗电。 */
        private const val WAKE_INTERVAL_MS = 15L * 60L * 1000L

        /** 多久没真连上就重建会话。连接本身有 12s 超时 + 8s 退避，45s 够跑两三轮了。 */
        private const val UNHEALTHY_MS = 45_000L

        /** 两次自愈之间的最小间隔：重建端点要几秒，太勤反而一直连不上。 */
        private const val HEAL_GAP_MS = 60_000L

        /** 后台阈值放得更松：待机整夜也不该每分钟重建一次端点 */
        private const val UNHEALTHY_BG_MS = 5L * 60L * 1000L
        private const val HEAL_GAP_BG_MS = 10L * 60L * 1000L

        /** App 是否在前台：MainActivity 的 onResume/onPause 维护 */
        @Volatile
        var appVisible = false

        /** 电脑/通知栏已请求黑屏、但当时还没给悬浮窗权限：授权回来（onResume）自动补上 */
        @Volatile
        var pendingBlackout = false

        fun applyPendingBlackout(ctx: Context) {
            if (!pendingBlackout || !MirrorProjection.isRunning) return
            if (!MirrorBlackout.canDraw(ctx)) return
            if (MirrorBlackout.show(ctx)) {
                pendingBlackout = false
                Notifier.showMirrorRunning(ctx, true)
            }
        }
        private const val WAKE_REQUEST = 1001

        /** 换了目标电脑：断开旧连接、按新配置重来。 */
        fun restart(context: Context) {
            context.startService(
                Intent(context, SyncService::class.java).setAction(ACTION_RESTART)
            )
        }

        /** 通知栏「取消」按钮用：不新起服务，直接投给已运行的服务。 */
        fun cancelTransfer(context: Context) {
            context.startService(
                Intent(context, SyncService::class.java).setAction(ACTION_CANCEL_TRANSFER)
            )
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SyncService::class.java))
        }

        /** 用户同意录屏后把结果交给服务，由服务带 mediaProjection 类型启动投屏。 */
        fun startMirror(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, SyncService::class.java)
                .setAction(ACTION_START_MIRROR)
                .putExtra(EXTRA_MIRROR_CODE, resultCode)
                .putExtra(EXTRA_MIRROR_DATA, data)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, SyncService::class.java).setAction(Prefs.ACTION_STOP)
            )
        }
    }
}
