package top.ieop.clipbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.io.File

/**
 * 通知栏「分享」按钮的落点：一个没有界面的壳子。
 *
 * 为什么不在收到的广播里直接 startActivity：Android 10 起后台进程弹 Activity 会被拦，
 * 而通知上的 PendingIntent.getActivity 属于用户主动操作，系统放行。
 * 所以这里只做一件事——把 app 私有目录里的文件挂成 content:// 再交给系统分享面板，
 * 微信/QQ/邮件这些目标 app 拿到的就是可读的临时授权 URI。
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ref = intent?.getStringExtra(EXTRA_PATH).orEmpty()
        val name = intent?.getStringExtra(EXTRA_NAME).orEmpty()
        if (ref.isNotBlank()) {
            runCatching {
                // 收到的文件现在落在「下载」目录，ref 可能是 content:// 也可能还是私有路径
                val uri = uriOf(this, ref)
                startActivity(chooserFor(this, uri, name.ifBlank { File(ref).name }))
            }
        }
        finish()
    }

    companion object {
        const val EXTRA_PATH = "top.ieop.clipbridge.extra.SHARE_PATH"
        const val EXTRA_NAME = "top.ieop.clipbridge.extra.SHARE_NAME"

        /** 通知按钮用：给这条通知挂一个「分享」动作。requestCode 按路径区分，别互相覆盖。 */
        fun pending(ctx: Context, path: String, name: String = ""): android.app.PendingIntent {
            val i = Intent(ctx, ShareActivity::class.java)
                .putExtra(EXTRA_PATH, path)
                .putExtra(EXTRA_NAME, name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return android.app.PendingIntent.getActivity(
                ctx,
                path.hashCode() and 0x7fff,
                i,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
    }
}

internal fun chooserFor(ctx: Context, file: File): Intent =
    chooserFor(ctx, uriOf(ctx, file.absolutePath), file.name)

/** 文件 → 系统分享面板的 Intent（调用方负责 startActivity）。 */
internal fun chooserFor(ctx: Context, uri: Uri, name: String): Intent {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeOfName(name)
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, "分享 $name")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .also { chooser ->
            // 部分国产 ROM 只认 chooser 这一层的授权，两边都给上更稳
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
}

internal fun fileMime(file: File): String = mimeOfName(file.name)

internal fun mimeOfName(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "pdf" -> "application/pdf"
        "txt", "md", "log" -> "text/plain"
        "apk" -> "application/vnd.android.package-archive"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}
