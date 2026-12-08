package top.ieop.clipbridge

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * 电脑发来的文件落到系统「下载/ClipBridge」目录，而不是只躺在 app 私有目录里，
 * 也不再和别的东西一起堆在「下载」根目录（一眼能找到，删起来也不会误伤别的文件）。
 *
 * - Android 10+：走 MediaStore.Downloads（`IS_PENDING` 边写边发），不需要任何存储权限；
 * - Android 9 及以下：直接写公共 Download 目录（需要 WRITE_EXTERNAL_STORAGE，见 Manifest）。
 *
 * 导出后私有目录那份就删掉——只留一份，免得 2GB 的文件在手机里占两遍。
 * 返回的 `ref` 供后续打开/分享用：10+ 是 content URI，9 及以下是绝对路径。
 */
object Downloads {
    /** 收到的文件统一放「下载/ClipBridge」，不散在下载根目录 */
    const val SUBDIR = "ClipBridge"

    data class Exported(val ref: String, val name: String)

    fun export(ctx: Context, src: File): Exported? {
        if (!src.isFile) return null
        val name = src.name
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportMediaStore(ctx, src, name)
        } else {
            exportLegacy(src, name)
        }
    }

    private fun exportMediaStore(ctx: Context, src: File, name: String): Exported? {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeOfName(name))
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
            .getOrNull() ?: return null
        val ok = runCatching {
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            } ?: error("openOutputStream 返回 null")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        src.delete()
        return Exported(uri.toString(), name)
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(src: File, name: String): Exported? {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SUBDIR
        )
        if (!dir.exists() && !dir.mkdirs()) return null
        val dest = unique(dir, name)
        val ok = runCatching {
            src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
            true
        }.getOrDefault(false)
        if (!ok) {
            dest.delete()
            return null
        }
        src.delete()
        return Exported(dest.absolutePath, name)
    }

    /** 重名就加「 (1)」「 (2)」，别把上个同名文件盖掉。 */
    private fun unique(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists()) {
            f = File(dir, "$base ($i)$ext")
            i++
        }
        return f
    }
}

/** `filePath` 里存的既可能是绝对路径，也可能是 content:// —— 统一判存在性。 */
internal fun refExists(ctx: Context?, ref: String): Boolean {
    if (ref.isBlank()) return false
    if (!ref.startsWith("content://")) return File(ref).exists()
    val c = ctx ?: return true
    return runCatching {
        c.contentResolver.openFileDescriptor(Uri.parse(ref), "r")?.use { true } ?: false
    }.getOrDefault(false)
}

/** 读一个 ref 的全部字节（发回电脑用）。 */
internal fun readRef(ctx: Context, ref: String): ByteArray? = runCatching {
    if (ref.startsWith("content://")) {
        ctx.contentResolver.openInputStream(Uri.parse(ref))?.use { it.readBytes() }
    } else {
        File(ref).readBytes()
    }
}.getOrNull()

/** ref → 可交给别的 app 的 URI：content:// 直接用，绝对路径走 FileProvider。 */
internal fun uriOf(ctx: Context, ref: String): Uri = if (ref.startsWith("content://")) {
    Uri.parse(ref)
} else {
    androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", File(ref))
}
