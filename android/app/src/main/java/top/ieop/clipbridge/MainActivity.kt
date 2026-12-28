package top.ieop.clipbridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 剪贴板里的一条：kind = text / image / file。 */
private data class ClipEntry(
    val kind: String,
    val text: String = "",
    val uri: Uri? = null,
    val mime: String = "",
    val name: String = "",
    val size: Long = 0L
)

/** 选择框里的一组（当前剪贴板 / 历史记录）。 */
private data class ClipPickGroup(val title: String, val entries: List<ClipEntry>)

private fun ClipHistEntry.toClipEntry(): ClipEntry = when (kind) {
    "text" -> ClipEntry(kind = "text", text = text)
    "image" -> ClipEntry(kind = "image", uri = Uri.parse(path), name = name, size = size)
    else -> ClipEntry(kind = "file", uri = Uri.parse(path), name = name, size = size)
}

private fun sameClip(a: ClipEntry, b: ClipEntry): Boolean {
    if (a.kind != b.kind) return false
    return if (a.kind == "text") a.text == b.text else a.name.isNotBlank() && a.name == b.name
}

/** 把剪贴板里所有条目读出来（不只看第 0 条）。顺序保持系统给的顺序。 */
private fun readClipEntries(ctx: Context): List<ClipEntry> {
    val clip = runCatching {
        ctx.getSystemService(ClipboardManager::class.java)?.primaryClip
    }.getOrNull() ?: return emptyList()
    val desc = clip.description
    val out = ArrayList<ClipEntry>(clip.itemCount)
    for (i in 0 until clip.itemCount) {
        val item = runCatching { clip.getItemAt(i) }.getOrNull() ?: continue
        val uri = item.uri
        val text = item.text?.toString()
        if (uri != null) {
            val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
                ?: runCatching { desc?.getMimeType(i) }.getOrNull()
                ?: ""
            val name = queryName(ctx, uri)
            val size = querySize(ctx, uri)
            // 图片优先：相册/截图复制过来往往只有 uri 没有 text
            if (mime.startsWith("image/") || text.isNullOrBlank()) {
                out += ClipEntry(
                    kind = if (mime.startsWith("image/")) "image" else "file",
                    uri = uri, mime = mime, name = name, size = size
                )
                continue
            }
        }
        if (!text.isNullOrBlank()) {
            out += ClipEntry(kind = "text", text = text)
        } else if (uri == null) {
            val html = item.htmlText
            if (!html.isNullOrBlank()) out += ClipEntry(kind = "text", text = html)
        }
    }
    return out
}

/** 选择框里的一行：类型标签 + 内容预览，整行可点 = 发这一条。 */
@Composable
private fun ClipEntryRow(e: ClipEntry, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val label = when (e.kind) {
        "image" -> "图片"
        "file" -> "文件"
        else -> "文本"
    }
    val accent = if (e.kind == "text") Palette.teal else Palette.amber
    Row(
        Modifier
            .fillMaxWidth()
            .background(Palette.void, RoundedCornerShape(3.dp))
            .border(1.dp, Palette.border, RoundedCornerShape(3.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (e.kind == "image" && e.uri != null) {
            var bmp by remember(e.uri) { mutableStateOf<Bitmap?>(null) }
            LaunchedEffect(e.uri) {
                bmp = withContext(Dispatchers.IO) { decodeRefScaled(ctx, e.uri.toString(), 240) }
            }
            bmp?.let { b ->
                Image(
                    b.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    contentScale = ContentScale.Crop
                )
                Spacer(Modifier.width(8.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                when (e.kind) {
                    "text" -> "$label · ${e.text.length} 字"
                    else -> "$label" + if (e.size > 0) " · ${humanSize(e.size)}" else ""
                },
                color = accent,
                fontSize = 9.sp,
                letterSpacing = 0.8.sp
            )
            Spacer(Modifier.height(3.dp))
            Text(
                when (e.kind) {
                    "text" -> e.text
                    else -> e.name.ifBlank { e.uri?.toString().orEmpty() }
                },
                color = Palette.ink,
                fontSize = 11.sp,
                lineHeight = 17.sp,
                maxLines = if (e.kind == "text") 4 else 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(8.dp))
        Text("发送", color = accent, fontSize = 10.sp)
    }
}

/** 发剪贴板里选中的那一条：文本走 Sender.text，图片走 Sender.image，其余当文件。 */
private fun sendClipEntry(ctx: Context, e: ClipEntry) {
    Thread({
        var ok = false
        val msg = when (e.kind) {
            "text" -> {
                ok = Sender.text(ctx, e.text)
                if (ok) BridgeState.markSent(e.text)
                if (ok) "已发送到电脑" else "发送失败，已记在顶部红色条里"
            }
            "image" -> {
                val bmp = e.uri?.let { decodeRefScaled(ctx, it.toString(), 2000) }
                if (bmp == null) {
                    ok = false
                    "这张图片读不出来（可能授权已失效）"
                } else {
                    val png = bitmapToPng(bmp)
                    val name = if (e.name.endsWith(".png", ignoreCase = true)) e.name
                    else "剪贴板图片-${System.currentTimeMillis()}.png"
                    ok = Sender.image(ctx, png, name)
                    if (ok) {
                        val dir = File(ctx.filesDir, "sent_images").apply { mkdirs() }
                        val f = File(dir, "out_${System.currentTimeMillis()}.png")
                        runCatching { f.writeBytes(png) }
                        BridgeState.pushImage(f.absolutePath, bmp.width, bmp.height, outgoing = true)
                    }
                    if (ok) "已发送图片 ${bmp.width}×${bmp.height}"
                    else "发送失败，已记在顶部红色条里"
                }
            }
            else -> {
                val ref = e.uri?.toString().orEmpty()
                if (ref.isBlank()) {
                    ok = false
                    "这条没有可读的地址"
                } else {
                    ok = Sender.file(ctx, ref, e.name, e.size)
                    if (ok) "已发送，等待电脑校验" else "发送失败，已记在顶部红色条里"
                }
            }
        }
        Handler(Looper.getMainLooper()).post { toast(ctx, msg) }
    }, "send-clip-entry").start()
}

/** 从 content Uri 里取一个能当文件名的显示名。 */
private fun queryName(ctx: Context, uri: android.net.Uri): String {
    val fallback = "file-" + System.currentTimeMillis()
    val name = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
    return (name ?: fallback).replace(Regex("[\\\\/:*?\"<>|]"), "_")
}

/** 从 content Uri 里取文件大小：providers 给 SIZE 就用它，不给就按文件描述符量。 */
private fun querySize(ctx: Context, uri: android.net.Uri): Long {
    val fromCol = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if (idx >= 0 && c.moveToFirst()) c.getLong(idx) else -1L
        }
    }.getOrNull() ?: -1L
    if (fromCol > 0) return fromCol
    return runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
    }.getOrNull()?.takeIf { it > 0 } ?: 0L
}

/** 方向 3「一条通道」的色板。 */
object Palette {
    val void = Color(0xFF070E15)
    val panel = Color(0xFF0B141C)
    val border = Color(0xFF1B2836)
    val ink = Color(0xFFE4EBF2)
    val dim = Color(0xFF96A4B3)
    val faint = Color(0xFF8493A3)
    val amber = Color(0xFFFFB454)
    val teal = Color(0xFF4FD1C5)

    /** 发送失败：和电脑端 C_FAIL(#FF7A7A) 同一支红 */
    val fail = Color(0xFFFF7A7A)
}

private val clockFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
private val shortFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

/**
 * 主界面：一条通道。
 *
 * 上面是电脑节点，下面是本机；条目挂在中间那条线上，越新越靠上。
 * 断线时线变灰、节点变红，不用点进设置才知道。
 */
const val MIRROR_CONSENT_ACTION = "top.ieop.clipbridge.MIRROR_CONSENT"
const val OVERLAY_PERM_ACTION = "top.ieop.clipbridge.OVERLAY_PERM"

/** AlertDialog 里的 LocalContext 是 ContextThemeWrapper，不是 Activity；一路剥到真正的 MainActivity。 */
fun Context.findMainActivity(): MainActivity? {
    var c: Context? = this
    while (c != null) {
        if (c is MainActivity) return c
        c = (c as? ContextWrapper)?.baseContext
    }
    return null
}

class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs

    private val notifPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 录屏授权结果：允许就把结果交给 SyncService 带 mediaProjection 类型起前台并开始推流。 */
    private val mirrorConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                SyncService.startMirror(this, res.resultCode, data)
                toast(this, "已开始投屏到电脑")
                // 授权后把 ClipBridge 退到后台，手机回到桌面/原页面：
                // 否则被投的只是 ClipBridge 自己的静态界面，电脑上怎么点都几乎没画面变化，看起来就像「卡死」
                runCatching { moveTaskToBack(true) }
            } else {
                toast(this, "未允许录屏，投屏已取消")
            }
        }

    /** 弹系统「是否允许 ClipBridge 录制/投射屏幕」授权框（Android 14 每次投屏都要确认一次）。 */
    fun requestMirrorConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            toast(this, "这台手机不支持录屏投屏")
            return
        }
        runCatching { mirrorConsent.launch(mpm.createScreenCaptureIntent()) }
            .onFailure { toast(this, "打不开录屏授权框：${it.message}") }
    }

    private fun handleMirrorIntent(intent: Intent?) {
        val action = intent?.action
        if (action == OVERLAY_PERM_ACTION) {
            intent.action = null
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { toast(this, "打不开悬浮窗权限页：${it.message}") }
            return
        }
        if (action == MIRROR_CONSENT_ACTION || intent?.getBooleanExtra(EXTRA_MIRROR, false) == true) {
            intent.action = null
            intent.removeExtra(EXTRA_MIRROR)
            Handler(Looper.getMainLooper()).post {
                runCatching { Native.nativeSetForeground(true) }
                requestMirrorConsent()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleMirrorIntent(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Notifier.ensureChannels(this)
        handleMirrorIntent(intent)
        // M4：把上次的历史读回时间线（最多 200 条）
        BridgeState.attach(this)
        FailedSends.attach(this)
        askNotificationPermission()
        // Android 9 及以下：收到的文件要写公共「下载」目录，先要到存储权限（10+ 走 MediaStore，不需要）
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 0x51) }
        }

        // 已配对就顺手把常驻服务拉起来；只是建立连接，不会去读剪贴板
        if (prefs.isConfigured) SyncService.start(this)

        setContent {
            // 手动钉住的目标是 UI 状态：在电脑页一点就要立刻生效（节点卡、历史命名空间都跟着变）
            var pinned by remember { mutableStateOf(prefs.pinnedPeer) }
            var peersPage by remember { mutableStateOf(false) }
            var failedPage by remember { mutableStateOf(false) }

            val pickPeer: (String) -> Unit = { id ->
                val next = id.trim()
                if (next != prefs.pinnedPeer) {
                    prefs.pinnedPeer = next
                    prefs.rememberPeer(next, "")
                    pinned = prefs.pinnedPeer
                    // 会话还活着就只改目标（毫秒级）；自动模式或会话没起来才重建端点
                    Thread {
                        val switched = next.isNotBlank() &&
                            runCatching { Native.nativeSelectPeer(next) }.getOrDefault(false)
                        if (!switched) SyncService.restart(this@MainActivity)
                    }.start()
                }
            }

            if (peersPage) {
                PeerListScreen(
                    prefs = prefs,
                    onPick = pickPeer,
                    onBack = { peersPage = false }
                )
            } else if (failedPage) {
                FailedPage(onBack = { failedPage = false })
            } else {
                ChannelScreen(
                    peerId = pinned.ifBlank { prefs.peerId },
                    onOpenPeers = { peersPage = true },
                    onOpenFailed = { failedPage = true },
                    onSaveRelay = { relay ->
                        val changed = relay.trim() != prefs.relay
                        prefs.relay = relay
                        // relay 只在建端点时读一次，改了就得重建会话；没改就别白掐一次连接
                        if (changed) SyncService.restart(this) else SyncService.start(this)
                    }
                )
            }
        }
    }

    /**
     * 打开 app 就是最强的恢复信号：进程要是刚被系统杀过，这时候链路一定是断的。
     * 不等 supervisor 那套退避，直接把会话拆了重建，抢在用户动手之前连上。
     * 15 秒内只做一次，避免来回切前台把连接反复掐断。
     */
    override fun onResume() {
        super.onResume()
        // 刚从「允许安装未知应用」授权页回来：把上次点的那个安装包接着装完
        if (PendingApk.ref.isNotBlank() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
        ) {
            val ref = PendingApk.ref
            val name = PendingApk.name
            PendingApk.ref = ""
            PendingApk.name = ""
            installApk(this, ref, name)
        }
        // 刚从悬浮窗权限页回来：若之前点了「手机黑屏」现在有权限了，自动补上
        runCatching { SyncService.applyPendingBlackout(this) }
        // 前台节奏：更勤的探活，并且立刻踢一次（2.5s 探不通就断开重连，不等一分钟）
        runCatching { Native.nativeSetForeground(true) }
        if (!prefs.isConfigured) return
        // 前后台标记：后台时自愈阈值放得更松，别整夜反复重建端点
        SyncService.appVisible = true
        // MIUI/EMUI 常在后台把前台服务一起清掉：回前台先幂等拉一次服务，别等 15 分钟兜底闹钟
        SyncService.start(this)
        // 只有「很久很久没确认活着」才重建会话：重建要重开 endpoint，比让 supervisor
        // 直接重连慢得多（实测能差十几秒），所以常规快恢复交给上面的探活。
        // idle < 0 = 这个进程里还没有过活连接（会话刚建/服务刚被拉起来），交给服务自己连。
        val idle = runCatching { Native.nativeIdleMs() }.getOrDefault(-1L)
        if (idle < 0 || idle < RECOVER_IDLE_MS) return
        val now = System.currentTimeMillis()
        if (now - prefs.lastRecover < RECOVER_GAP_MS) return
        prefs.lastRecover = now
        SyncService.restart(this)
    }

    override fun onPause() {
        super.onPause()
        SyncService.appVisible = false
        // 后台把心跳放慢（20s、三次失败才断），省电优先
        runCatching { Native.nativeSetForeground(false) }
    }

    private companion object {
        const val EXTRA_MIRROR = "mirror"
        /** 两次「进前台就重建会话」之间的最小间隔 */
        const val RECOVER_GAP_MS = 15_000L

        /** 超过这么久没确认过链路活着，才值得推翻重来（-1 表示还没连过） */
        const val RECOVER_IDLE_MS = 45_000L
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun ChannelScreen(
    peerId: String,
    onOpenPeers: () -> Unit,
    onOpenFailed: () -> Unit,
    onSaveRelay: (String) -> Unit
) {
    val ctx = LocalContext.current
    val state by BridgeState.state.collectAsState()
    val items by BridgeState.items.collectAsState()
    val link by BridgeState.link.collectAsState()
    val peerName by BridgeState.peerName.collectAsState()

    // 链路状态和对端名字来自 Rust 侧，2 秒拉一次（读 mutex，开销可忽略）
    val prefs = remember { Prefs(ctx) }
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) {
                // 只在主界面可见时记剪贴板历史：Android 10+ 后台读不到，也没必要读
                if (SyncService.appVisible) runCatching { ClipHistory.poll(ctx) }
                BridgeState.link.value = runCatching { Native.nativePathStatus() }.getOrDefault("")
                val name = runCatching { Native.nativePeerName() }.getOrDefault("")
                BridgeState.peerName.value = name
                // 状态是「已连接」，但 Rust 侧很久没确认过链路活着（或多进程已经换了会话）：
                // 这就是「手机显示连着、电脑端早就没了」的那种假连接，直接翻成未连接。
                val idle = runCatching { Native.nativeIdleMs() }.getOrDefault(-1L)
                if (idle > STALE_LINK_MS && BridgeState.state.value == "connected") {
                    BridgeState.state.value = "disconnected"
                }
            }
            delay(2000)
        }
    }

    var settingsOpen by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<ClipItem?>(null) }
    // 图片预览是独立页面：和电脑页同一套做法，整页接管，返回键也回得去
    var preview by remember { mutableStateOf<ClipItem?>(null) }
    // 长按「发送当前剪贴板」：当前剪贴板 + 本机记下的剪贴板历史，摊出来让用户挑一条发
    var clipPicker by remember { mutableStateOf<List<ClipPickGroup>?>(null) }
    // 历史记录搜索关键字（空 = 全部显示）
    var search by remember { mutableStateOf("") }
    val query = search.trim()
    val shownItems = remember(items, query) {
        if (query.isEmpty()) items
        else items.filter { it.text.contains(query, ignoreCase = true) }
    }

    val connected = state == "connected"
    val accent = if (connected) Palette.teal else Color(0xFF8795A4)
    // 电脑的显示名：没收到过就用短 id 兜底
    val pcName = peerName.ifBlank { "PC · ${peerId.take(8)}…" }

    // 手机 → 电脑发文件：选一个文档，先复制到应用缓存再交给 native
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        Thread {
            val name = queryName(ctx, uri)
            val size = querySize(ctx, uri)
            // 统一走 Sender：它会把文件落一份到 outbox，发不出去就留成一条失败记录
            val ok = Sender.file(ctx, uri.toString(), name, size)
            Handler(Looper.getMainLooper()).post {
                toast(ctx, if (ok) "已发送，等待电脑校验" else "发送失败，已记在顶部红色条里")
            }
        }.start()
    }

    // 图片预览是整页，不是弹窗：返回键/左上角 ‹ 都能回来
    val previewing = preview
    if (previewing != null) {
        ImagePreviewPage(
            item = previewing,
            peer = pcName,
            onClose = { preview = null },
            onSent = { preview = null },
            onRemove = {
                BridgeState.items.value = BridgeState.items.value.filterNot { it.ts == previewing.ts }
                preview = null
            }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.void)
            // 状态栏底下留出安全距离：原先标题贴着状态栏，字也太小
            .statusBarsPadding()
            .padding(horizontal = 18.dp)
    ) {
        Spacer(Modifier.height(10.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "CLIPBRIDGE / 通道",
                color = Palette.dim,
                fontSize = 12.sp,
                letterSpacing = 2.sp
            )
            Spacer(Modifier.weight(1f))
            // 设置按钮做成 48dp 热区：原来是 12sp 文本 + TextButton 的窄内边距，很难点中
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clickable { settingsOpen = true },
                contentAlignment = Alignment.Center
            ) {
                Text("设置", color = Palette.dim, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(6.dp))

        NodeCard(
            connected = connected,
            title = pcName,
            state = state,
            accent = accent,
            link = link,
            onClick = onOpenPeers
        )

        // 正在投屏：应用内也放一条控制条（手机黑屏 / 点亮屏幕 / 停止投屏），
        // 不依赖通知栏按钮（MIUI 折叠通知时按钮藏得深）
        val mirrorOn by BridgeState.mirrorRunning.collectAsState()
        val mirrorDark by BridgeState.mirrorBlackout.collectAsState()
        if (mirrorOn) {
            Spacer(Modifier.height(10.dp))
            MirrorBanner(dark = mirrorDark)
        }

        // 正在发的那一笔：应用内也要看得见进度，不能只靠通知栏
        val sending by BridgeState.sending.collectAsState()
        sending?.let { sp ->
            Spacer(Modifier.height(10.dp))
            SendProgressRow(sp)
        }

        // 有发送失败就先把它顶在最上面：写在时间线底下等于没有
        val failed by FailedSends.list.collectAsState()
        if (failed.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            FailedEntryRow(count = failed.size, onClick = onOpenFailed)
        }

        Spacer(Modifier.height(12.dp))
        // 搜索历史记录：按正文 / 文件名筛选，忽略大小写
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .background(Palette.panel, RoundedCornerShape(4.dp))
                .border(1.dp, Palette.border, RoundedCornerShape(4.dp))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = search,
                onValueChange = { search = it },
                singleLine = true,
                textStyle = TextStyle(color = Palette.ink, fontSize = 12.sp),
                cursorBrush = SolidColor(Palette.teal),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    if (search.isEmpty()) {
                        Text("搜索历史记录…", color = Palette.faint, fontSize = 12.sp)
                    }
                    inner()
                }
            )
            if (search.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .clickable { search = "" }
                        .padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("清除", color = Palette.dim, fontSize = 10.sp)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row {
            Text("时间 · 方向 · 内容", color = Palette.faint, fontSize = 9.sp, letterSpacing = 1.4.sp)
            Spacer(Modifier.weight(1f))
            Text(
                if (query.isEmpty()) "共 ${items.size} 条" else "命中 ${shownItems.size} / 共 ${items.size} 条",
                color = Palette.faint,
                fontSize = 9.sp
            )
        }
        Spacer(Modifier.height(4.dp))

        // LazyColumn 带 key 时会按 key 保持滚动锚点：新条目插到头部后列表仍停在上一条，
        // 表现就是「发出去了但列表里看不见」。停靠在顶部时手动归位到 0。
        val listState = rememberLazyListState()
        val headKey = items.firstOrNull()?.let { "${it.seq}-${it.ts}" }
        LaunchedEffect(headKey) {
            if (headKey != null && listState.firstVisibleItemIndex <= 1) {
                listState.scrollToItem(0, 0)
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (items.isEmpty()) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    Text(
                        "通道已建立，还没有条目。\n电脑窗口里粘贴或发文件才会到这里；\n连上后会自动拉一次电脑端历史。",
                        color = Palette.faint,
                        fontSize = 12.sp,
                        lineHeight = 22.sp
                    )
                }
            } else if (shownItems.isEmpty()) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    Text(
                        "没有匹配「$query」的条目",
                        color = Palette.faint,
                        fontSize = 12.sp
                    )
                }
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(shownItems, key = { "${it.peer}-${it.seq}-${it.ts}" }) { item ->
                        TimelineRow(
                            item = item,
                            peer = pcName,
                            onClick = {
                                val fp = item.filePath
                                if (item.imagePath != null) {
                                    // 图片：直接进预览页（可缩放），不再弹详情框
                                    preview = item
                                } else if (item.isFile) {
                                    if (fp != null && isImageName(item.text)) {
                                        preview = item
                                    } else if (fp != null) {
                                        openFile(ctx, fp, item.text)
                                    } else {
                                        toast(ctx, "这个文件已经在「$pcName」上")
                                    }
                                } else {
                                    selected = item
                                }
                            },
                            onShare = when {
                                item.imagePath != null -> ({ shareFile(ctx, item.imagePath, item.text) })
                                item.isFile && item.filePath != null ->
                                    ({ shareFile(ctx, item.filePath, item.text) })
                                else -> null
                            },
                            onLocation = when {
                                item.isFile && item.filePath != null ->
                                    ({ openLocation(ctx, item.filePath!!, item.text) })
                                else -> null
                            }
                        )
                    }
                    item {
                        Text(
                            "更早的条目在电脑端历史里",
                            color = Palette.faint,
                            fontSize = 9.sp,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(start = 34.dp, top = 4.dp, bottom = 12.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlineAction(
                "发送当前剪贴板",
                Palette.teal,
                Modifier.weight(1f),
                hint = "长按选条目",
                onLongClick = {
                    // 当前剪贴板（系统只给最新这一条）+ ClipBridge 自己记的剪贴板历史。
                    // 读取和 content provider 查询放后台线程，主线程绝不阻塞在 provider 上。
                    Thread({
                        runCatching { ClipHistory.poll(ctx) }
                        val current = runCatching { readClipEntries(ctx) }.getOrDefault(emptyList())
                        val history = ClipHistory.snapshot(ctx)
                            .map { it.toClipEntry() }
                            .filterNot { h -> current.any { c -> sameClip(c, h) } }
                        val groups = buildList {
                            if (current.isNotEmpty()) add(ClipPickGroup("当前剪贴板", current))
                            if (history.isNotEmpty()) {
                                add(ClipPickGroup("历史记录 · 本机记下 ${history.size} 条", history))
                            }
                        }
                        Handler(Looper.getMainLooper()).post {
                            if (groups.isEmpty()) toast(ctx, "剪贴板里没有可发送的内容")
                            else clipPicker = groups
                        }
                    }, "read-clip-entries").start()
                }
            ) {
                // 先文字，没文字再看是不是一张图（手机截图后直接「复制图片」很常见）
                val text = readClipboard(ctx)
                if (!text.isNullOrBlank()) {
                    Thread {
                        val ok = Sender.text(ctx, text)
                        if (ok) BridgeState.markSent(text)
                        (ctx as? ComponentActivity)?.runOnUiThread {
                            toast(ctx, if (ok) "已发送到电脑" else "发送失败，已记在顶部红色条里")
                        }
                    }.start()
                    return@OutlineAction
                }
                val bmp = readClipboardImage(ctx)
                if (bmp == null) {
                    toast(ctx, "剪贴板为空")
                    return@OutlineAction
                }
                Thread {
                    val png = bitmapToPng(bmp)
                    val ok = Sender.image(ctx, png, "剪贴板图片-${System.currentTimeMillis()}.png")
                    if (ok) {
                        // 发出去的图留一份本地副本，时间线里才有缩略图可看
                        val dir = File(ctx.filesDir, "sent_images").apply { mkdirs() }
                        val f = File(dir, "out_${System.currentTimeMillis()}.png")
                        runCatching { f.writeBytes(png) }
                        BridgeState.pushImage(f.absolutePath, bmp.width, bmp.height, outgoing = true)
                    }
                    (ctx as? ComponentActivity)?.runOnUiThread {
                        toast(
                            ctx,
                            if (ok) "已发送图片 ${bmp.width}×${bmp.height}"
                            else "发送失败，已记在顶部红色条里"
                        )
                    }
                }.start()
            }
            OutlineAction("发文件", Palette.amber, Modifier.weight(1f)) {
                pickFile.launch(arrayOf("*/*"))
            }
        }
        Spacer(Modifier.height(22.dp))
    }

    selected?.let { item ->
        AlertDialog(
            onDismissRequest = { selected = null },
            containerColor = Palette.panel,
            title = {
                Text(
                    if (item.outgoing) "发往 $pcName" else "来自 $pcName",
                    color = Palette.ink,
                    fontSize = 14.sp
                )
            },
            text = {
                Column {
                    Text(item.text, color = Palette.ink, fontSize = 14.sp, lineHeight = 22.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "${clockFormat.format(Date(item.ts))} · " +
                            if (item.imagePath != null) {
                                "${item.imageW}×${item.imageH} 像素" +
                                    if (item.seq > 0) " · #${item.seq}" else ""
                            } else {
                                "${item.text.length} 字" +
                                    if (item.seq > 0) " · #${item.seq}" else ""
                            },
                        color = Palette.faint,
                        fontSize = 10.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        DetailAction("发回电脑") {
                            val img = item.imagePath
                            Thread {
                                val ok = if (img != null) {
                                    val png = runCatching { File(img).readBytes() }.getOrNull()
                                    if (png == null) false
                                    else Sender.image(ctx, png, "图片-${item.ts}.png")
                                } else {
                                    Sender.text(ctx, item.text)
                                }
                                if (ok) {
                                    if (img != null) {
                                        BridgeState.pushImage(img, item.imageW, item.imageH, outgoing = true)
                                    } else {
                                        BridgeState.markSent(item.text)
                                    }
                                }
                                (ctx as? ComponentActivity)?.runOnUiThread {
                                    toast(ctx, if (ok) "已发回电脑" else "发送失败，已记在顶部红色条里")
                                }
                            }.start()
                            selected = null
                        }
                        DetailAction("从列表移除") {
                            BridgeState.items.value = BridgeState.items.value.filterNot { it.ts == item.ts }
                            selected = null
                        }
                    }
                }
            },
            confirmButton = {
                val img = item.imagePath
                if (img != null) {
                    TextButton(onClick = {
                        openFile(ctx, img, item.text)
                        selected = null
                    }) { Text("用别的应用打开", color = Palette.teal) }
                } else {
                    TextButton(onClick = {
                        writeClipboard(ctx, item.text)
                        toast(ctx, "已复制到手机剪贴板")
                        selected = null
                    }) { Text("复制", color = Palette.teal) }
                }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) {
                    Text("关闭", color = Palette.dim)
                }
            }
        )
    }

    clipPicker?.let { groups ->
        val total = groups.sumOf { it.entries.size }
        AlertDialog(
            onDismissRequest = { clipPicker = null },
            containerColor = Palette.panel,
            title = {
                Text(
                    "剪贴板 · 选一条发送（$total 条）",
                    color = Palette.ink,
                    fontSize = 14.sp
                )
            },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    groups.forEachIndexed { gi, g ->
                        if (gi > 0) Spacer(Modifier.height(14.dp))
                        Text(
                            g.title,
                            color = Palette.faint,
                            fontSize = 9.sp,
                            letterSpacing = 1.2.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        g.entries.forEachIndexed { idx, e ->
                            ClipEntryRow(e) {
                                clipPicker = null
                                sendClipEntry(ctx, e)
                            }
                            if (idx != g.entries.lastIndex) Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { clipPicker = null }) {
                    Text("关闭", color = Palette.dim)
                }
            }
        )
    }

    if (settingsOpen) {
        SettingsDialog(
            relay0 = prefs.relay,
            peerCount = prefs.peerList().size,
            onManage = {
                settingsOpen = false
                onOpenPeers()
            },
            onClose = { settingsOpen = false },
            onSaveRelay = { relay ->
                onSaveRelay(relay)
                settingsOpen = false
            }
        )
    }
}

@Composable
private fun MirrorBanner(dark: Boolean) {
    val ctx = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Palette.panel, RoundedCornerShape(6.dp))
            .border(1.dp, if (dark) Palette.teal else Palette.amber, RoundedCornerShape(6.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text("正在投屏到电脑", color = Palette.ink, fontSize = 12.sp)
            Text(
                if (dark) "手机已黑屏（伪熄屏）· 电脑仍可操作" else "电脑可查看并操作本机屏幕",
                color = Palette.faint,
                fontSize = 9.sp
            )
        }
        Box(
            modifier = Modifier
                .background(
                    if (dark) Color(0xFF14312A) else Palette.void,
                    RoundedCornerShape(4.dp)
                )
                .border(1.dp, if (dark) Palette.teal else Palette.border, RoundedCornerShape(4.dp))
                .clickable {
                    if (!dark) {
                        if (!MirrorBlackout.canDraw(ctx)) {
                            SyncService.pendingBlackout = true
                            toast(ctx, "请先允许 ClipBridge「显示在其他应用上层」")
                            runCatching {
                                ctx.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${ctx.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }.onFailure { toast(ctx, "打不开悬浮窗权限页：${it.message}") }
                        } else if (MirrorBlackout.show(ctx)) {
                            SyncService.pendingBlackout = false
                            Notifier.showMirrorRunning(ctx, true)
                        } else {
                            toast(ctx, "黑屏失败：系统拒绝了悬浮窗，请检查悬浮窗权限")
                        }
                    } else {
                        SyncService.pendingBlackout = false
                        MirrorBlackout.hide(ctx)
                        Notifier.showMirrorRunning(ctx, false)
                    }
                }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                if (dark) "点亮屏幕" else "手机黑屏",
                color = if (dark) Palette.teal else Palette.amber,
                fontSize = 10.sp
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .background(Palette.void, RoundedCornerShape(4.dp))
                .border(1.dp, Palette.border, RoundedCornerShape(4.dp))
                .clickable {
                    ctx.startService(
                        Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_STOP_MIRROR)
                    )
                }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("停止投屏", color = Palette.dim, fontSize = 10.sp)
        }
    }
}

@Composable
private fun NodeCard(
    connected: Boolean,
    title: String,
    state: String,
    accent: Color,
    link: String,
    onClick: () -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clickable(onClick = onClick)
            .background(Palette.panel, RoundedCornerShape(6.dp))
            .border(1.dp, Palette.border, RoundedCornerShape(6.dp))
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).background(accent, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                // 电脑的显示名（来自电脑的 HELLO）；没连上时 URL 里只有短 id 也不丑
                title,
                color = Palette.ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                // 「已连接」只说一遍：连通时右侧 PathChip 已经在报直连/中继 + RTT
                (if (connected) "已连接 · 点这里换电脑" else Notifier.stateText(state) + " · 点这里换电脑"),
                color = Palette.dim,
                fontSize = 10.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        PathChip(link)
    }
}

/// 链路徽标：直连/中继 + RTT；颜色按 60ms / 160ms 分档（与桌面端同一套语义）。
private data class LinkChip(val text: String, val fg: Color, val bg: Color)

/** 超过这么久没确认过链路活着，就当它已经断了（后台心跳 20s 一轮，留一倍余量）。 */
private const val STALE_LINK_MS = 45_000L

private fun linkChip(link: String, connected: Boolean): LinkChip {
    if (!connected) {
        return LinkChip("未连接", Color(0xFFA49587), Color(0xFF2A2220))
    }
    if (link.isBlank()) {
        return LinkChip("连接中", Palette.dim, Color(0xFF16212B))
    }
    val parts = link.split('|')
    val direct = parts.getOrNull(0) == "direct"
    val ms = parts.getOrNull(1)?.toLongOrNull()
    val head = if (direct) "直连" else "中继"
    val tail = ms?.let { " · " + (if (it >= 1000) "%.1f s".format(it / 1000.0) else "$it ms") } ?: ""
    val fg = when {
        ms == null -> Palette.dim
        ms <= 60 -> Color(0xFF7BE3A6)
        ms <= 160 -> Color(0xFFF5B95B)
        else -> Color(0xFFFF9A9A)
    }
    val bg = when {
        ms == null -> Color(0xFF16212B)
        ms <= 60 -> Color(0xFF14432B)
        ms <= 160 -> Color(0xFF4A3212)
        else -> Color(0xFF4A1D1D)
    }
    return LinkChip(head + tail, fg, bg)
}

@Composable
private fun PathChip(link: String) {
    val chip = linkChip(link, connected = BridgeState.state.value == "connected")
    Box(
        Modifier
            .background(chip.bg, RoundedCornerShape(20.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(chip.text, color = chip.fg, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
/**
 * 图片预览页（整页，不是弹窗）：双指缩放、双击在 1x / 2.5x 之间切换，放大后可拖动。
 * 底部保留「分享」「发回电脑」「移除」——原先弹窗里能干的事一件都没少。
 */
@Composable
private fun ImagePreviewPage(
    item: ClipItem,
    peer: String,
    onClose: () -> Unit,
    onSent: () -> Unit,
    onRemove: () -> Unit
) {
    val ctx = LocalContext.current
    // imagePath 一定是私有目录的 PNG；filePath 可能是「下载」目录的路径或 content://
    val ref = item.imagePath ?: item.filePath
    val name = item.text.ifBlank { "图片" }
    var bmp by remember(ref) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(ref) { mutableStateOf(false) }
    var scale by remember(ref) { mutableStateOf(1f) }
    var offset by remember(ref) { mutableStateOf(Offset.Zero) }

    // 系统返回键回时间线
    BackHandler(onBack = onClose)

    LaunchedEffect(ref) {
        val r = ref ?: return@LaunchedEffect
        // 手机拍的照片动辄 4000px，按长边先降一次采样，别为了看大图把内存打爆
        val got = withContext(Dispatchers.IO) { decodeRefScaled(ctx, r, 2400) }
        bmp = got
        failed = got == null
    }

    Column(Modifier.fillMaxSize().background(Palette.void).statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 14.dp, top = 6.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(40.dp).clickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Palette.ink, fontSize = 26.sp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    color = Palette.ink,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    when {
                        item.imagePath != null -> "${item.imageW}×${item.imageH} 像素 · 来自 $peer"
                        item.isFile -> "文件 · " + humanSize(item.fileSize) + " · 来自 $peer"
                        else -> peer
                    },
                    color = Palette.faint,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds(),
            contentAlignment = Alignment.Center
        ) {
            val b = bmp
            if (b != null) {
                Image(
                    b.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        // 缩放/位移只作用在绘制层，不参与测量，所以放大不会把布局撑歪
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                        .pointerInput(ref) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val next = (scale * zoom).coerceIn(1f, 5f)
                                scale = next
                                // 回到原始大小就顺手把位移归零，免得图停在屏幕外
                                offset = if (next <= 1f) Offset.Zero else offset + pan
                            }
                        }
                        .pointerInput(ref) {
                            detectTapGestures(onDoubleTap = {
                                if (scale > 1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            })
                        }
                )
            } else {
                Text(
                    if (failed) "这张图打不开" else "读取中…",
                    color = Palette.faint,
                    fontSize = 12.sp
                )
            }
        }

        Text(
            "双指缩放 · 双击放大 · 拖动查看",
            color = Palette.faint,
            fontSize = 9.sp,
            letterSpacing = 0.8.sp,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlineAction("分享", Palette.teal, Modifier.weight(1f)) {
                ref?.let { shareFile(ctx, it, name) }
            }
            OutlineAction("发回电脑", Palette.amber, Modifier.weight(1f)) {
                Thread {
                    val src = ref.orEmpty()
                    val ok = when {
                        item.imagePath != null -> readRef(ctx, item.imagePath)
                            ?.let { png -> Sender.image(ctx, png, "图片-${item.ts}.png") }
                            ?: false
                        src.isNotBlank() -> Sender.file(ctx, src, name, item.fileSize)
                        else -> false
                    }
                    if (ok) {
                        if (item.imagePath != null) {
                            BridgeState.pushImage(item.imagePath, item.imageW, item.imageH, outgoing = true)
                        } else if (ref != null) {
                            BridgeState.pushFile(name, item.fileSize, null, outgoing = true)
                        }
                    }
                    Handler(Looper.getMainLooper()).post {
                        toast(ctx, if (ok) "已发回电脑" else "发送失败，已记在顶部红色条里")
                        if (ok) onSent()
                    }
                }.start()
            }
            OutlineAction("移除", Palette.dim, Modifier.weight(1f)) { onRemove() }
        }
    }
}

/// 后缀像不像图片：这类文件点了就进预览页，不甩给系统看图器。
private fun isImageName(name: String): Boolean =
    when (name.substringAfterLast('.', "").lowercase()) {
        "png", "jpg", "jpeg", "webp", "bmp", "gif", "jfif", "heic", "avif" -> true
        else -> false
    }

/// 按长边降采样解码（私有路径 / content:// 都认），`inSampleSize` 只能取 2 的幂，够用就行。
private fun decodeRefScaled(ctx: Context, ref: String, maxSide: Int): Bitmap? {
    if (!ref.startsWith("content://")) return decodeScaled(File(ref), maxSide)
    val uri = Uri.parse(ref)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
    val sample = sampleFor(bounds.outWidth, bounds.outHeight, maxSide) ?: return null
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()
}

private fun decodeScaled(file: File, maxSide: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val sample = sampleFor(bounds.outWidth, bounds.outHeight, maxSide) ?: return null
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
}

private fun sampleFor(w: Int, h: Int, maxSide: Int): Int? {
    if (w <= 0 || h <= 0) return null
    var sample = 1
    while (maxOf(w / sample, h / sample) > maxSide) sample *= 2
    return sample
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TimelineRow(
    item: ClipItem,
    peer: String,
    onClick: () -> Unit,
    onShare: (() -> Unit)? = null,
    onLocation: (() -> Unit)? = null
) {
    val ctx = LocalContext.current
    val accent = if (item.outgoing) Palette.amber else Palette.teal
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(Modifier.width(30.dp).fillMaxHeight()) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(Color(0xFF1E2C39))
            )
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 9.dp)
                    .size(7.dp)
                    .background(accent.copy(alpha = 0.18f), CircleShape)
                    .border(1.dp, accent, CircleShape)
            )
        }
        Column(Modifier.weight(1f).padding(top = 4.dp, bottom = 8.dp)) {
            Text(
                clockFormat.format(Date(item.ts)) +
                    if (item.outgoing) " · 发往 $peer" else " · 来自 $peer",
                color = Palette.faint,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.6.sp
            )
            Spacer(Modifier.height(4.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Palette.panel, RoundedCornerShape(3.dp))
                    .border(1.dp, Palette.border, RoundedCornerShape(3.dp))
                    .combinedClickable(
                        onClick = { onClick() },
                        onLongClick = { onShare?.invoke() }
                    )
                    .height(IntrinsicSize.Min)
            ) {
                Box(Modifier.width(2.dp).fillMaxHeight().background(accent))
                Row(
                    Modifier.weight(1f).padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                Column(Modifier.weight(1f)) {
                    item.imagePath?.let { path ->
                        var bmp by remember(path) { mutableStateOf<Bitmap?>(null) }
                        LaunchedEffect(path) {
                            bmp = withContext(Dispatchers.IO) { decodeRefScaled(ctx, path, 900) }
                        }
                        bmp?.let { b ->
                            Image(
                                b.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 150.dp),
                                contentScale = ContentScale.Fit
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                    Text(
                        item.text,
                        color = Palette.ink,
                        fontSize = 12.sp,
                        lineHeight = 19.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            item.isFile && item.filePath != null ->
                                "文件 · " + humanSize(item.fileSize) +
                                    if (item.outgoing) " · 已在电脑上" else " · 已存到 下载/ClipBridge"
                            item.isFile -> "文件 · 已在电脑上"
                            item.imagePath != null -> "图片 · ${item.imageW}×${item.imageH}"
                            item.seq > 0 -> "#${item.seq} · ${item.text.length} 字"
                            else -> "已送达 · ${item.text.length} 字"
                        },
                        color = Palette.faint,
                        fontSize = 8.sp,
                        letterSpacing = 0.8.sp
                    )
                }
                // 文件才有「位置」：收到的落「下载」，抽屉里能翻到
                if (onLocation != null) {
                    Box(
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .height(30.dp)
                            .border(1.dp, Palette.border, RoundedCornerShape(3.dp))
                            .clickable { onLocation() }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("位置", color = Palette.dim, fontSize = 10.sp, letterSpacing = 0.6.sp)
                    }
                }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OutlineAction(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
    hint: String? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val base = modifier
        .height(if (hint != null) 46.dp else 42.dp)
        .border(1.dp, color, RoundedCornerShape(3.dp))
    Box(
        modifier = (if (onLongClick != null) {
            base.combinedClickable(
                onClick = onClick,
                onLongClick = {
                    // 先震一下：长按有没有被识别，手上立刻有反馈
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }
            )
        } else {
            base.clickable { onClick() }
        }),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = color, fontSize = 12.sp, letterSpacing = 0.6.sp)
            if (hint != null) {
                Text(
                    hint,
                    color = color.copy(alpha = 0.55f),
                    fontSize = 8.sp,
                    letterSpacing = 0.4.sp
                )
            }
        }
    }
}

/** 一台电脑在列表里的状态：先探测中，之后是已连接 / 在线 / 离线。 */
private enum class PeerState { Probing, Connected, Online, Offline }

private fun peerStateColor(st: PeerState): Color = when (st) {
    PeerState.Connected -> Palette.teal
    PeerState.Online -> Palette.teal.copy(alpha = 0.45f)
    PeerState.Probing -> Palette.amber.copy(alpha = 0.7f)
    PeerState.Offline -> Palette.border
}

private fun peerStateText(st: PeerState): String = when (st) {
    PeerState.Connected -> "已连接"
    PeerState.Online -> "在线"
    PeerState.Probing -> "检测中"
    PeerState.Offline -> "离线"
}

/**
 * 电脑页（独立页面，不是弹窗）：本地维护的 EndpointId 清单，显示名字 + 在线状态，
 * 点一台就切过去并钉为默认；首行「自动」= 哪台在线连哪台。
 */
@Composable
private fun PeerListScreen(
    prefs: Prefs,
    onPick: (String) -> Unit,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val state by BridgeState.state.collectAsState()
    var connectedId by remember { mutableStateOf(runCatching { Native.nativePeerId() }.getOrDefault("")) }
    var list by remember { mutableStateOf(prefs.peerList()) }
    var pinned by remember { mutableStateOf(prefs.pinnedPeer) }
    var status by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var probing by remember { mutableStateOf(true) }
    // 每台最后一次探测的结果 + 时间：在线的不必每 5 秒真拨一次（PC 侧会多出一进一出）
    val lastProbe = remember { HashMap<String, Pair<Long, Boolean>>() }
    var newId by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }
    val ids = list.map { it.id }

    // 系统返回键也回通道页，不然只能点左上角
    BackHandler(onBack = onBack)

    // 在线状态只能在 IO 线程问（JNI 会真拨一次，最多 2.5s），几台并行探，别串着等
    LaunchedEffect(ids) {
        while (true) {
            probing = true
            val now = System.currentTimeMillis()
            // 当前目标这台不探：它连没连上本来就由 state 直接反映，
            // 再去拨一次反而会和 supervisor 自己的连接抢（PC 侧只留最新一条）
            val cur = connectedId
            val todo = ids.filter { id ->
                if (id == cur) return@filter false
                val last = lastProbe[id]
                last == null || !last.second || now - last.first > 15_000
            }
            val got = withContext(Dispatchers.IO) {
                coroutineScope {
                    todo.map { id ->
                        async { id to runCatching { Native.nativePeerOnline(id) }.getOrDefault(false) }
                    }.awaitAll().toMap()
                }
            }
            val merged = HashMap<String, Boolean>()
            ids.forEach { id ->
                val fresh = got[id]
                if (fresh != null) {
                    lastProbe[id] = now to fresh
                    merged[id] = fresh
                } else {
                    lastProbe[id]?.let { merged[id] = it.second }
                }
            }
            connectedId = withContext(Dispatchers.IO) {
                runCatching { Native.nativePeerId() }.getOrDefault("")
            }
            status = merged
            probing = false
            delay(5000)
        }
    }

    fun stateOf(id: String): PeerState = when {
        state == "connected" && connectedId == id -> PeerState.Connected
        probing && !status.containsKey(id) -> PeerState.Probing
        status[id] == true -> PeerState.Online
        else -> PeerState.Offline
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.void)
            .statusBarsPadding()
            .padding(horizontal = 18.dp)
    ) {
        Spacer(Modifier.height(10.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Palette.dim, fontSize = 24.sp)
            }
            Spacer(Modifier.width(4.dp))
            Text("电脑", color = Palette.ink, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            val vpn by BridgeState.vpnBypass.collectAsState()
            Text(
                "${list.size} 台 · 5 秒刷新" + if (vpn) " · 已绕 VPN" else "",
                color = Palette.faint,
                fontSize = 9.sp
            )
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn(Modifier.weight(1f)) {
            // 自动：多台轮流试，哪台在线连哪台
            item {
                PeerRow(
                    title = "自动选择",
                    subtitle = "哪台在线连哪台",
                    dot = if (pinned.isEmpty()) Palette.teal else Palette.border,
                    labelColor = Palette.dim,
                    stateLabel = if (pinned.isEmpty()) "默认" else "",
                    active = pinned.isEmpty(),
                    onClick = {
                        onPick("")
                        pinned = prefs.pinnedPeer
                    }
                )
                Spacer(Modifier.height(8.dp))
            }

            // 两台电脑可能因为系统镜像/复制主机名而重名（COMPUTERNAME 相同）：
            // 名字撞车时把短 id 缀在名字后面，列表里才分得清谁是谁
            val dupNames = list.groupingBy { it.label }.eachCount().filterValues { it > 1 }.keys
            items(list, key = { it.id }) { p ->
                val st = stateOf(p.id)
                val isPinned = p.id == pinned
                PeerRow(
                    title = if (p.label in dupNames) "${p.label} · ${p.id.take(8)}" else p.label,
                    subtitle = p.id.take(8) + "…",
                    dot = peerStateColor(st),
                    labelColor = if (st == PeerState.Probing) Palette.amber else Palette.dim,
                    stateLabel = peerStateText(st) + if (isPinned) " · 默认" else "",
                    active = isPinned,
                    onClick = {
                        onPick(p.id)
                        pinned = prefs.pinnedPeer
                    },
                    onRemove = {
                        prefs.forgetPeer(p.id)
                        list = prefs.peerList()
                        pinned = prefs.pinnedPeer
                    }
                )
                Spacer(Modifier.height(6.dp))
            }

            item {
                Spacer(Modifier.height(18.dp))
                Text("添加电脑", color = Palette.faint, fontSize = 9.sp, letterSpacing = 1.2.sp)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = newId,
                    onValueChange = { newId = it },
                    label = { Text("电脑上的 EndpointId（电脑窗口左上角点一下就能复制）") },
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = Palette.ink,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("名字（可留空，连上后自动填）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Palette.ink, fontSize = 12.sp)
                )
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = {
                        val id = newId.trim()
                        if (id.length != 64) {
                            toast(ctx, "EndpointId 应该是 64 位十六进制")
                            return@TextButton
                        }
                        prefs.rememberPeer(id, newName.trim())
                        list = prefs.peerList()
                        newId = ""
                        newName = ""
                    }
                ) { Text("加入列表", color = Palette.teal, fontSize = 12.sp) }
                Spacer(Modifier.height(22.dp))
            }
        }
    }
}

/** 发送进度条：细一条，粘在节点卡下面，名字 + 百分比 + 已发/总量。 */
@Composable
private fun SendProgressRow(sp: BridgeState.SendProgress) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Palette.panel, RoundedCornerShape(3.dp))
            .border(1.dp, Palette.border, RoundedCornerShape(3.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "发送到电脑 · ${sp.name}",
                color = Palette.ink,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Text("${sp.percent}%", color = Palette.amber, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.height(8.dp))
        // 自绘细进度条：一根槽 + 一根填充，避免为一条进度条引入额外组件
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(Palette.border, RoundedCornerShape(2.dp))
        ) {
            Box(
                Modifier
                    .fillMaxWidth((sp.percent / 100f).coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(Palette.amber, RoundedCornerShape(2.dp))
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            humanSize(sp.done) + " / " + humanSize(sp.total),
            color = Palette.faint,
            fontSize = 8.sp,
            letterSpacing = 0.8.sp
        )
    }
}

/** 时间线上面那条红色入口：有失败就把人往里引，别让记录埋在底下。 */
@Composable
private fun FailedEntryRow(count: Int, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0x14FF7A7A), RoundedCornerShape(3.dp))
            .border(1.dp, Palette.fail, RoundedCornerShape(3.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("!", color = Palette.fail, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("发送失败 · $count 条", color = Palette.fail, fontSize = 12.sp, letterSpacing = 0.6.sp)
            Spacer(Modifier.height(2.dp))
            Text("没送达，点开可以重发、打开或忽略", color = Palette.faint, fontSize = 9.sp)
        }
        Text("›", color = Palette.fail, fontSize = 18.sp)
    }
}

/**
 * 发送失败页（独立页面，和电脑页同一套做法）：一条条列出来，点某条就地展开详情，
 * 给「重新发送 / 打开位置 / 忽略」。记录形状和电脑端 failed.json 对齐。
 */
@Composable
private fun FailedPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val rows by FailedSends.list.collectAsState()
    var openId by remember { mutableStateOf(0L) }
    var busyId by remember { mutableStateOf(0L) }

    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Palette.void)
            .statusBarsPadding()
            .padding(horizontal = 18.dp)
    ) {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(40.dp).clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Text("‹", color = Palette.dim, fontSize = 24.sp)
            }
            Spacer(Modifier.width(4.dp))
            Text("发送失败", color = Palette.ink, fontSize = 15.sp)
            Spacer(Modifier.weight(1f))
            Text("${rows.size} 条 · 重发成功会自动消失", color = Palette.faint, fontSize = 9.sp)
        }
        Spacer(Modifier.height(10.dp))

        if (rows.isEmpty()) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                Text(
                    "没有发送失败的记录。\n发出去的东西都到电脑上了。",
                    color = Palette.faint,
                    fontSize = 12.sp,
                    lineHeight = 22.sp
                )
            }
            return@Column
        }

        LazyColumn(Modifier.weight(1f)) {
            items(rows, key = { it.id }) { r ->
                val expanded = openId == r.id
                val busy = busyId == r.id
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Palette.panel, RoundedCornerShape(3.dp))
                        .border(
                            1.dp,
                            if (expanded) Palette.fail else Palette.fail.copy(alpha = 0.45f),
                            RoundedCornerShape(3.dp)
                        )
                        .clickable { openId = if (expanded) 0L else r.id }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("!", color = Palette.fail, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                r.name,
                                color = Palette.fail,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                (if (r.size > 0) humanSize(r.size) + " · " else "") +
                                    shortFormat.format(Date(r.ts)) +
                                    " · 已试 ${r.tries} 次" +
                                    if (r.peer.isNotBlank()) " · 发往 ${r.peer}" else "",
                                color = Palette.faint,
                                fontSize = 8.sp,
                                letterSpacing = 0.6.sp
                            )
                        }
                        Text(if (expanded) "⌃" else "⌄", color = Palette.faint, fontSize = 12.sp)
                    }

                    if (expanded) {
                        Spacer(Modifier.height(10.dp))
                        Text("原始位置", color = Palette.faint, fontSize = 8.sp, letterSpacing = 1.2.sp)
                        Spacer(Modifier.height(3.dp))
                        Text(
                            when {
                                r.kind == "text" -> "（文本，正文已保存，重发即可）"
                                r.source.isBlank() -> "（没有留下位置）"
                                else -> r.source
                            },
                            color = Palette.ink,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 15.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("原因：${r.reason}", color = Palette.amber, fontSize = 10.sp, lineHeight = 16.sp)
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlineAction(
                                if (busy) "重试中…" else "重新发送",
                                Palette.fail,
                                Modifier.weight(1f)
                            ) {
                                if (busy) return@OutlineAction
                                busyId = r.id
                                Thread({
                                    val msg = Sender.retry(ctx, r)
                                    Handler(Looper.getMainLooper()).post {
                                        busyId = 0L
                                        toast(ctx, msg)
                                        if (FailedSends.get(r.id) == null) openId = 0L
                                    }
                                }, "failed-retry").start()
                            }
                            OutlineAction("打开文件", Palette.dim, Modifier.weight(1f)) {
                                if (r.kind == "text") {
                                    writeClipboard(ctx, r.text)
                                    toast(ctx, "文本已复制到剪贴板")
                                } else {
                                    val ref = r.copy.ifBlank { r.source }
                                    if (ref.isBlank() || !refExists(ctx, ref)) {
                                        toast(ctx, "原始文件已经不在了")
                                    } else {
                                        openFile(ctx, ref, r.name)
                                    }
                                }
                            }
                            OutlineAction("忽略", Palette.dim, Modifier.weight(0.7f)) {
                                FailedSends.remove(r.id)
                                openId = 0L
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            item { Spacer(Modifier.height(18.dp)) }
        }
    }
}

/** 电脑页的一行：状态点 + 名字 + 短 id + 右侧状态 / 移除。 */
@Composable
private fun PeerRow(
    title: String,
    subtitle: String,
    dot: Color,
    labelColor: Color,
    stateLabel: String,
    active: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Palette.panel, RoundedCornerShape(6.dp))
            .border(
                1.dp,
                if (active) Palette.teal else Palette.border,
                RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).background(dot, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (active) Palette.teal else Palette.ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle,
                color = Palette.faint,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1
            )
        }
        if (stateLabel.isNotEmpty()) {
            Text(stateLabel, color = labelColor, fontSize = 9.sp)
        }
        if (onRemove != null) {
            Text(
                "移除",
                color = Palette.faint,
                fontSize = 9.sp,
                modifier = Modifier
                    .clickable(onClick = onRemove)
                    .padding(start = 12.dp, top = 6.dp, bottom = 6.dp)
            )
        }
    }
}

@Composable
private fun SettingsDialog(
    relay0: String,
    peerCount: Int,
    onManage: () -> Unit,
    onClose: () -> Unit,
    onSaveRelay: (String) -> Unit
) {
    var relay by remember { mutableStateOf(relay0) }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Palette.panel,
        title = { Text("连接设置", color = Palette.ink, fontSize = 14.sp) },
        text = {
            Column {
                // 电脑都挪进独立列表了：这儿只留一个入口，免得两处都能加机器
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Palette.void, RoundedCornerShape(4.dp))
                        .border(1.dp, Palette.border, RoundedCornerShape(4.dp))
                        .clickable(onClick = onManage)
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("电脑 · $peerCount 台", color = Palette.ink, fontSize = 13.sp)
                        Text("名字、在线状态、切换连接", color = Palette.faint, fontSize = 9.sp)
                    }
                    Text("管理 ›", color = Palette.teal, fontSize = 11.sp)
                }
                Spacer(Modifier.height(10.dp))
                val actCtx = LocalContext.current
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Palette.void, RoundedCornerShape(4.dp))
                        .border(1.dp, Palette.border, RoundedCornerShape(4.dp))
                        .clickable {
                            val act = actCtx.findMainActivity()
                            if (act != null) act.requestMirrorConsent()
                            else toast(actCtx, "找不到界面，请从桌面重新打开 ClipBridge")
                        }
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("投屏到电脑", color = Palette.ink, fontSize = 13.sp)
                        Text("在电脑端「投屏」页用键鼠操作本机；点这里允许录屏", color = Palette.faint, fontSize = 9.sp)
                    }
                    Text("开始 ›", color = Palette.teal, fontSize = 11.sp)
                }
                Spacer(Modifier.height(10.dp))
                val ctxA = LocalContext.current
                val owner = LocalLifecycleOwner.current
                var a11yOn by remember { mutableStateOf(MirrorA11yService.isEnabled(ctxA)) }
                DisposableEffect(owner) {
                    val obs = LifecycleEventObserver { _, e ->
                        if (e == Lifecycle.Event.ON_RESUME) a11yOn = MirrorA11yService.isEnabled(ctxA)
                    }
                    owner.lifecycle.addObserver(obs)
                    onDispose { owner.lifecycle.removeObserver(obs) }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            runCatching {
                                ctxA.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (a11yOn) "远程控制（无障碍）· 已开启" else "远程控制（无障碍）· 未开启，点这里去开启 ClipBridge",
                        color = if (a11yOn) Palette.teal else Palette.amber,
                        fontSize = 10.sp
                    )
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = relay,
                    onValueChange = { relay = it },
                    label = { Text("Relay 地址（留空自动发现）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = Palette.ink,
                        fontSize = 12.sp
                    )
                )
                // 保活：允许忽略电池优化，系统才不会在待机几分钟后把前台服务冻住
                Spacer(Modifier.height(14.dp))
                val ctx = LocalContext.current
                val ignoring = runCatching {
                    ctx.getSystemService(PowerManager::class.java)
                        ?.isIgnoringBatteryOptimizations(ctx.packageName) == true
                }.getOrDefault(false)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { if (!ignoring) requestIgnoreBattery(ctx) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (ignoring) "后台保活 · 已允许（忽略电池优化）" else "后台保活 · 未允许，点这里申请",
                        color = if (ignoring) Palette.teal else Palette.dim,
                        fontSize = 10.sp
                    )
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    "构建 ${BuildConfig.BUILD_STAMP}",
                    color = Palette.faint,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSaveRelay(relay) }) { Text("保存", color = Palette.teal) }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("取消", color = Palette.dim) }
        }
    )
}

@Composable
private fun DetailAction(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .height(32.dp)
            .border(1.dp, Palette.border, RoundedCornerShape(3.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Palette.dim, fontSize = 11.sp)
    }
}


private fun humanSize(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    n < 1024L * 1024 * 1024 -> "%.1f MB".format(n / 1024.0 / 1024.0)
    else -> "%.2f GB".format(n / 1024.0 / 1024.0 / 1024.0)
}

/** 长按分享：ref 可能是私有目录路径，也可能是「下载」目录的 content://。 */
private fun shareFile(ctx: Context, ref: String, name: String = "") {
    // 和通知栏「分享」按钮走同一套构造，少一处重复
    runCatching {
        ctx.startActivity(chooserFor(ctx, uriOf(ctx, ref), name.ifBlank { File(ref).name }))
    }.onFailure { toast(ctx, "分享失败：${it.message}") }
}

/** 给人看的路径：content:// 反推不出真实路径，收到的文件一律在「下载」下。 */
private fun friendlyPath(ref: String, name: String): String {
    val shown = name.ifBlank { runCatching { Uri.parse(ref).lastPathSegment }.getOrNull().orEmpty() }
    return if (ref.startsWith("content://")) {
        "内部存储/Download/" + Downloads.SUBDIR + "/" + shown.ifBlank { "…" }
    } else {
        ref
    }
}

/**
 * 看不到 / 打不开的时候，直接把路径摊出来——总比一句「打不开」强。
 * 用系统 AlertDialog（不是 Compose 的），这样在非 Compose 的调用点也能用。
 */
private fun showPathDialog(ctx: Context, title: String, ref: String, name: String = "") {
    val shown = friendlyPath(ref, name)
    val body = buildString {
        append(shown)
        if (ref.isNotBlank() && ref != shown) append("\n\n原始引用：").append(ref)
        if (shown.startsWith("/data/") || (shown.contains("/files/") && !shown.contains("/storage/"))) {
            append("\n\n这是 app 私有目录，文件管理看不到；要给别人就用「分享」。")
        }
    }
    runCatching {
        android.app.AlertDialog.Builder(ctx)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("复制路径") { d, _ ->
                writeClipboard(ctx, shown)
                toast(ctx, "路径已复制")
                d.dismiss()
            }
            .setNegativeButton("关闭", null)
            .show()
    }.onFailure {
        // 没有 Activity 上下文（极端情况）就只能退化成 toast
        toast(ctx, shown)
    }
}

/**
 * 「打开文件位置」：安卓没有资源管理器，能做的就是把系统文件管理拉到「下载」目录。
 * 收到的文件都导到公共下载（MediaStore），所以固定打开 primary:Download 这一层；
 * 还在 app 私有目录里的（导出失败的兜底）文件管理根本看不到，直接说清楚。
 */
private fun openLocation(ctx: Context, ref: String, name: String = "") {
    val public = ref.startsWith("content://") ||
        ref.contains("/Download/") || ref.contains("/Downloads/")
    if (!public) {
        showPathDialog(ctx, "文件在 app 私有目录里", ref, name)
        return
    }
    // 先定位到「下载/ClipBridge」，老 ROM 或目录还没建出来时退回「下载」根
    val folders = listOf(
        "primary%3ADownload%2F" + Downloads.SUBDIR,
        "primary%3ADownload"
    )
    for (folder in folders) {
        val opened = runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(
                        Uri.parse("content://com.android.externalstorage.documents/document/$folder"),
                        "vnd.android.document/directory"
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        }.getOrDefault(false)
        if (opened) {
            if (name.isNotBlank()) toast(ctx, "已打开「下载/ClipBridge」，找 $name")
            return
        }
    }
    // 有些 ROM 的文件管理不认上面那个 URI，退回「系统文件」入口
    val filesApp = runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_APP_FILES)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    }.getOrDefault(false)
    if (!filesApp) showPathDialog(ctx, "这台手机没有能打开文件夹的应用", ref, name)
}

private fun openFile(ctx: Context, ref: String, name: String = "") {
    // 安装包要单独走安装流程：直接甩 ACTION_VIEW 会被系统判「没有权限安装」
    if (name.ifBlank { File(ref).name }.lowercase().endsWith(".apk")) {
        installApk(ctx, ref, name.ifBlank { File(ref).name })
        return
    }
    val shown = name.ifBlank { File(ref).name }
    runCatching {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriOf(ctx, ref), mimeOfName(shown))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(view)
    }.onFailure { showPathDialog(ctx, "没有能打开它的 app", ref, shown) }
}

/**
 * 装一个 APK。两个坑：
 *  1. 清单里没有 REQUEST_INSTALL_PACKAGES，`canRequestPackageInstalls()` 恒 false，系统一律拒绝——
 *     这条权限是普通权限，装上就有，不用弹窗申请；
 *  2. 还差用户级的「允许此来源安装应用」（Android 8+ 按 app 单独授权）。没给就直接把人送到授权页，
 *     回来再点一次就能装，比让用户自己翻设置快。
 * 另外系统安装器只认真实文件：收到的东西落在「下载」是 content://，先抄到 cache 再交出去。
 */
private object PendingApk {
    @Volatile var ref: String = ""
    @Volatile var name: String = ""
}

private fun installApk(ctx: Context, ref: String, name: String) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        !ctx.packageManager.canRequestPackageInstalls()
    ) {
        // 记下来：从授权页回来时自动接着装，不用再点一次
        PendingApk.ref = ref
        PendingApk.name = name
        toast(ctx, "先允许 ClipBridge 安装应用，回来会自动继续")
        runCatching {
            ctx.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${ctx.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_SECURITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        return
    }

    val dir = File(ctx.cacheDir, "apk").apply { mkdirs() }
    // 只留这一次要装的，别让旧安装包一直堆着
    runCatching { dir.listFiles()?.forEach { if (it.name != name) it.delete() } }
    val dest = File(dir, name.ifBlank { "app-${System.currentTimeMillis()}.apk" })
    val ok = runCatching {
        if (dest.isFile && dest.length() > 0L) return@runCatching true
        (if (ref.startsWith("content://")) {
            ctx.contentResolver.openInputStream(Uri.parse(ref))
        } else {
            File(ref).inputStream()
        })?.use { input -> dest.outputStream().use { input.copyTo(it) } } ?: error("打不开 $ref")
        true
    }.getOrDefault(false)
    if (!ok) {
        showPathDialog(ctx, "安装包读不出来（可能已经被删了）", ref, name)
        return
    }

    runCatching {
        val uri = uriOf(ctx, dest.absolutePath)
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            // 低版本 ROM 只认 ClipData 这一层的授权
            clipData = ClipData.newRawUri(dest.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(view)
    }.onFailure { toast(ctx, "没有能安装它的应用：${it.message}") }
}

/**
 * nativeSendFile 只认真实路径，content:// 先抄一份到 cache 再发。
 * 文件名保留原名，电脑端靠后缀决定落盘名字。
 */
private fun materialize(ctx: Context, ref: String, name: String): String? {
    if (!ref.startsWith("content://")) return ref
    val tmp = File(ctx.cacheDir, "resend-" + System.currentTimeMillis() + "-" + name.ifBlank { "file" })
    val ok = runCatching {
        ctx.contentResolver.openInputStream(Uri.parse(ref))?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        } ?: error("打不开 $ref")
        true
    }.getOrDefault(false)
    return if (ok) tmp.absolutePath else null
}

private fun readClipboard(ctx: Context): String? {
    val clip = ctx.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).text?.toString()
}

private fun writeClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("ClipBridge", text))
}

/**
 * 剪贴板里的图：Android 10+ 复制图片走的是 content Uri（`ClipData.Item.getUri`），
 * 只有部分厂商会直接给 Bitmap，所以这里按 Uri 解码。
 */
private fun readClipboardImage(ctx: Context): Bitmap? {
    val clip = ctx.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    val uri = clip.getItemAt(0).uri ?: return null
    return runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
    }.getOrNull()
}

/** 编成 PNG 上链路：长边压到 2000 以内，帧上限 16MB 兜得住。 */
private fun bitmapToPng(src: Bitmap): ByteArray {
    val max = 2000
    val long = maxOf(src.width, src.height)
    val bmp = if (long > max) {
        val s = max.toFloat() / long
        Bitmap.createScaledBitmap(
            src,
            (src.width * s).toInt().coerceAtLeast(1),
            (src.height * s).toInt().coerceAtLeast(1),
            true
        )
    } else src
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
    return out.toByteArray()
}

private fun toast(ctx: Context, msg: String) =
    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

/**
 * 申请「忽略电池优化」：厂商的省电策略最容易杀掉的就是这种常驻前台服务，
 * 加了白名单之后待机几个小时也不会被冻住。老系统直接跳到电池优化列表页。
 */
private fun requestIgnoreBattery(ctx: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val pm = ctx.getSystemService(PowerManager::class.java)
    if (pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true) return
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${ctx.packageName}"))
    runCatching { ctx.startActivity(direct) }.onFailure {
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}

