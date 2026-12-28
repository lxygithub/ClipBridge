package top.ieop.clipbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * 通知渠道与通知构造。
 *
 * 文本消息用 LOW（无声、不弹窗），避免来回同步把手机震成筛子；
 * 常驻通知用 MIN（折叠进「其他通知」，尽量不打扰）。
 */
object Notifier {
    const val CH_TEXT = "clip_text"
    const val CH_FILE = "clip_file"
    const val CH_SERVICE = "service_alive"
    // v2：旧渠道创建时是 IMPORTANCE_LOW，MIUI 会把它折叠进「不重要通知」甚至藏起来；
    // 渠道重要性创建后改不了，只能换新 id 用 DEFAULT + 静音重建，保证通知栏一眼能看到。
    const val CH_MIRROR = "mirror_running_v2"
    const val FG_ID = 1
    const val FILE_ID = 2

    /** 发送进度用独立 id：和「接收文件」同 id 会互相覆盖，一边发一边收就全乱了 */
    const val SEND_ID = 3
    /** 投屏中常驻通知 / 「电脑请求投屏」提醒 */
    const val MIRROR_ID = 4
    /** 电脑请求投屏的提醒（点通知进 App 弹录屏授权） */
    const val MIRROR_REQ_ID = 5

    private const val TAG_TEXT = "clip_text"

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, "同步服务", NotificationManager.IMPORTANCE_MIN).apply {
                description = "保持与电脑的连接"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_MIRROR, "投屏到电脑", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "投屏进行中的常驻通知（手机黑屏 / 停止投屏）"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_TEXT, "来自电脑的文本", NotificationManager.IMPORTANCE_LOW).apply {
                description = "电脑剪贴板同步过来的文本"
                setShowBadge(true)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_FILE, "来自电脑的文件", NotificationManager.IMPORTANCE_LOW).apply {
                description = "电脑传来的文件"
            }
        )
    }

    /**
     * 文本通知：点正文回 app，点「复制」直接写剪贴板。
     * `imagePath` 非空表示这条其实是电脑发来的图片，额外挂一个「分享」（直接进微信等）。
     */
    fun showText(ctx: Context, seq: Long, text: String, imagePath: String? = null) {
        val body = text.take(4000)
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val copy = PendingIntent.getBroadcast(
            ctx,
            (seq and 0xffff).toInt().coerceAtLeast(1),
            Intent(ctx, CopyReceiver::class.java)
                .setAction(TAG_TEXT)
                .putExtra(CopyReceiver.EXTRA_TEXT, text),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val b = Notification.Builder(ctx, CH_TEXT)
            .setSmallIcon(R.drawable.ic_shortcut_clip)
            .setContentTitle(if (imagePath != null) "来自电脑的图片" else "来自电脑的文本")
            .setContentText(body.lineSequence().first().take(80))
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "复制", copy).build())
            .setAutoCancel(true)
        if (imagePath != null) {
            b.addAction(
                Notification.Action.Builder(null, "分享", ShareActivity.pending(ctx, imagePath)).build()
            )
        }
        val n = b.build()

        ctx.getSystemService(NotificationManager::class.java)
            .notify(10_000 + (seq % 500).toInt(), n)
    }

    /** 文件到达：进度通知（LOW），完成后改成「已保存」。 */
    fun updateFileProgress(ctx: Context, name: String, done: Long, total: Long) {
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        val open = PendingIntent.getActivity(
            ctx, 2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancel = PendingIntent.getService(
            ctx, 3,
            Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_CANCEL_TRANSFER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH_FILE)
            .setSmallIcon(R.drawable.ic_shortcut_file)
            .setContentTitle("接收文件 · $name")
            .setContentText("$pct% · ${human(done)} / ${human(total)}")
            .setProgress(100, pct, total <= 0)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "取消", cancel).build())
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(FILE_ID, n)
    }

    fun showFile(ctx: Context, name: String, size: Long, path: String? = null) {
        val open = PendingIntent.getActivity(
            ctx, 2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(ctx, CH_FILE)
            .setSmallIcon(R.drawable.ic_shortcut_file)
            .setContentTitle("文件已存到「下载/ClipBridge」 · $name")
            .setContentText(human(size) + " · 点开可查看或分享")
            .setContentIntent(open)
            .setAutoCancel(true)
        // 分享按钮：拿到的就是 inbox 里那份真文件，微信/QQ/网盘都能直接吃
        if (!path.isNullOrBlank()) {
            b.addAction(
                Notification.Action.Builder(null, "分享", ShareActivity.pending(ctx, path, name)).build()
            )
        }
        ctx.getSystemService(NotificationManager::class.java).notify(FILE_ID, b.build())
    }

    /**
     * 手机 → 电脑的进度。原来只有接收方向有进度通知，发送方向从头到尾静默，
     * 大文件看着就像卡住了；这里和 updateFileProgress 对称一份。
     */
    fun updateSendProgress(ctx: Context, name: String, done: Long, total: Long) {
        val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
        val open = PendingIntent.getActivity(
            ctx, 4,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH_FILE)
            .setSmallIcon(R.drawable.ic_shortcut_file)
            .setContentTitle("发送到电脑 · $name")
            .setContentText("$pct% · ${human(done)} / ${human(total)}")
            .setProgress(100, pct, total <= 0)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(SEND_ID, n)
    }

    /** 撤掉发送进度通知（没送出去、不会有结果回调时用）。 */
    fun cancelSendProgress(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(SEND_ID) }
    }

    /** 手机发文件的结果。 */
    fun showFileSent(ctx: Context, name: String, ok: Boolean) {
        val open = PendingIntent.getActivity(
            ctx, 2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH_FILE)
            .setSmallIcon(R.drawable.ic_shortcut_file)
            .setContentTitle(if (ok) "已发送 · $name" else "发送失败 · $name")
            .setContentText(if (ok) "电脑已校验并落盘" else "未完成，可重试")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        // 发送方向的进度条要先收掉，否则「已发送」下面还挂着一条 100% 的 ongoing
        nm.cancel(SEND_ID)
        nm.notify(FILE_ID, n)
    }

    /** 用户取消接收：把进度通知换成一条「已取消」。 */
    fun showFileCanceled(ctx: Context, name: String) {
        val n = Notification.Builder(ctx, CH_FILE)
            .setSmallIcon(R.drawable.ic_shortcut_file)
            .setContentTitle("已取消 · $name")
            .setContentText("半截文件已删除，电脑不会再重试")
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(FILE_ID, n)
    }

    /** 电脑请求投屏：点通知进 App 弹出系统录屏授权框。 */
    fun showMirrorRequest(ctx: Context) {
        val open = PendingIntent.getActivity(
            ctx, 6,
            Intent(ctx, MainActivity::class.java)
                .setAction(MIRROR_CONSENT_ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH_TEXT)
            .setSmallIcon(R.drawable.ic_shortcut_clip)
            .setContentTitle("电脑请求查看 / 控制手机屏幕")
            .setContentText("点这里，然后在系统弹框里允许录屏")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(MIRROR_REQ_ID, n)
    }

    fun cancelMirrorRequest(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(MIRROR_REQ_ID) }
    }

    /** 投屏进行中的常驻通知：带「手机黑屏 / 点亮屏幕」和「停止投屏」按钮。 */
    fun showMirrorRunning(ctx: Context, blackout: Boolean = false) {
        val stop = PendingIntent.getService(
            ctx, 7,
            Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_STOP_MIRROR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggle = PendingIntent.getService(
            ctx, 8,
            Intent(ctx, SyncService::class.java).setAction(SyncService.ACTION_TOGGLE_BLACKOUT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            ctx, 10,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH_MIRROR)
            .setSmallIcon(R.drawable.ic_shortcut_clip)
            .setContentIntent(open)
            .setContentTitle("正在投屏到电脑")
            .setContentText(if (blackout) "手机已黑屏（伪熄屏）· 电脑仍可操作" else "电脑可查看并操作本机屏幕")
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (blackout) "点亮屏幕" else "手机黑屏",
                    toggle
                ).build()
            )
            .addAction(Notification.Action.Builder(null, "停止投屏", stop).build())
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(MIRROR_ID, n)
    }

    /** 点「手机黑屏」但缺悬浮窗权限：挂一条通知，点它去系统授权页。 */
    fun showOverlayNeeded(ctx: Context) {
        val open = PendingIntent.getActivity(
            ctx, 9,
            Intent(ctx, MainActivity::class.java)
                .setAction(OVERLAY_PERM_ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CH_TEXT)
            .setSmallIcon(R.drawable.ic_shortcut_clip)
            .setContentTitle("手机黑屏需要「显示在其他应用上层」权限")
            .setContentText("点这里去开启，再回来点通知栏的「手机黑屏」")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(MIRROR_REQ_ID, n)
    }

    fun cancelMirror(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(MIRROR_ID) }
        cancelMirrorRequest(ctx)
    }


    /** 常驻通知：显示连接状态。 */
    fun serviceNotification(ctx: Context, state: String = "启动中"): Notification {
        val open = PendingIntent.getActivity(
            ctx, 1,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(ctx, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_shortcut_clip)
            .setContentTitle("ClipBridge")
            .setContentText(stateText(state))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    fun updateService(ctx: Context, state: String) {
        ctx.getSystemService(NotificationManager::class.java)
            .notify(FG_ID, serviceNotification(ctx, state))
    }

    fun stateText(state: String): String = when {
        state == "connected" -> "已连接电脑"
        state == "connecting" -> "正在连接电脑…"
        state == "disconnected" -> "未连接（自动重试中）"
        state.startsWith("error") -> "连接异常：${state.removePrefix("error:")}"
        else -> state
    }

    /** 1.2 MB / 340 KB 这类可读体积。 */
    fun human(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024)
        bytes >= 1024 -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
