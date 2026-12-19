package top.ieop.clipbridge

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 本机剪贴板历史的一条：text / image / file，图片和文件已抄进应用私有目录。 */
data class ClipHistEntry(
    val kind: String,
    val text: String = "",
    val path: String = "",
    val name: String = "",
    val w: Int = 0,
    val h: Int = 0,
    val size: Long = 0L,
    val ts: Long = 0L
)

/**
 * Android 10+ 只允许前台应用读「当前这一条」剪贴板，系统/输入法自带的剪切板历史读不到
 * （那是输入法或厂商系统应用的私有数据，没有公开 API）。
 * 所以 ClipBridge 自己记一份：主界面在前台时轮询剪贴板，每次复制都留一条；图片和文件在复制那一刻
 * 就抄进应用私有目录，避免临时 URI 授权过期。长按「发送当前剪贴板」时从这份历史里挑。
 */
object ClipHistory {
    private const val FILE_NAME = "clip_history.json"
    private const val MAX_ENTRIES = 40
    private const val MAX_FILE_BYTES = 20L * 1024 * 1024
    private const val MAX_IMAGE_SIDE = 2000

    private var loaded = false
    private val entries = ArrayList<ClipHistEntry>()
    private var lastStamp = -1L
    private var lastFingerprint = ""

    private fun historyDir(ctx: Context): File = File(ctx.filesDir, "clip_history").apply { mkdirs() }

    private fun ensureLoaded(ctx: Context) {
        if (loaded) return
        loaded = true
        val f = File(ctx.filesDir, FILE_NAME)
        if (!f.isFile) return
        runCatching {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val e = ClipHistEntry(
                    kind = o.optString("kind"),
                    text = o.optString("text"),
                    path = o.optString("path"),
                    name = o.optString("name"),
                    w = o.optInt("w"),
                    h = o.optInt("h"),
                    size = o.optLong("size"),
                    ts = o.optLong("ts")
                )
                if (e.kind == "text" && e.text.isNotBlank()) entries.add(e)
                else if (e.kind != "text" && e.path.isNotBlank() && File(e.path).isFile) entries.add(e)
            }
        }
    }

    private fun persist(ctx: Context) {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject().apply {
                put("kind", e.kind)
                put("text", e.text)
                put("path", e.path)
                put("name", e.name)
                put("w", e.w)
                put("h", e.h)
                put("size", e.size)
                put("ts", e.ts)
            })
        }
        runCatching { File(ctx.filesDir, FILE_NAME).writeText(arr.toString()) }
    }

    fun snapshot(ctx: Context): List<ClipHistEntry> = synchronized(this) {
        ensureLoaded(ctx)
        entries.toList()
    }

    /** 主界面在前台时定期调；剪贴板没变就什么都不做（读 mutex 级别开销）。 */
    @Synchronized
    fun poll(ctx: Context) {
        ensureLoaded(ctx)
        val cm = runCatching { ctx.getSystemService(ClipboardManager::class.java) }.getOrNull() ?: return
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0) return
        val desc = clip.description
        val stamp = desc?.timestamp ?: 0L
        val item = runCatching { clip.getItemAt(0) }.getOrNull() ?: return
        val text = item.text?.toString()
        val uri = item.uri
        val token = text?.takeIf { it.isNotBlank() } ?: uri?.toString()
        if (token.isNullOrBlank()) return
        if (stamp == lastStamp && token == lastFingerprint) return
        lastStamp = stamp
        lastFingerprint = token

        val now = System.currentTimeMillis()
        if (uri != null) {
            val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
                ?: runCatching { desc?.getMimeType(0) }.getOrNull()
                ?: ""
            val name = clipName(ctx, uri)
            // 同一条已经在历史里（比如重复复制同一张图）：置顶即可，不重复存副本
            val existing = entries.indexOfFirst { it.kind != "text" && it.name == name }
            if (existing == 0) return
            val entry = if (mime.startsWith("image/")) recordImage(ctx, uri, name, now)
            else recordFile(ctx, uri, name, now)
            if (entry == null) return
            if (existing > 0) entries.removeAt(existing)
            entries.add(0, entry)
        } else if (text != null) {
            val existing = entries.indexOfFirst { it.kind == "text" && it.text == text }
            if (existing == 0) return
            if (existing > 0) entries.removeAt(existing)
            entries.add(
                0,
                ClipHistEntry(
                    kind = "text",
                    text = text,
                    size = text.toByteArray().size.toLong(),
                    ts = now
                )
            )
        }
        trim(ctx)
        persist(ctx)
    }

    private fun trim(ctx: Context) {
        while (entries.size > MAX_ENTRIES) {
            val e = entries.removeAt(entries.lastIndex)
            if (e.kind != "text" && e.path.isNotBlank()) runCatching { File(e.path).delete() }
        }
    }

    private fun clipName(ctx: Context, uri: Uri): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "clip-${System.currentTimeMillis()}"
        val name = runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
        return (name ?: fallback).replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    private fun clipSize(ctx: Context, uri: Uri): Long {
        val fromCol = runCatching {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) c.getLong(idx) else -1L
            }
        }.getOrNull() ?: -1L
        if (fromCol > 0) return fromCol
        return runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull()?.takeIf { it > 0 } ?: 0L
    }

    private fun recordImage(ctx: Context, uri: Uri, name: String, now: Long): ClipHistEntry? {
        val bmp: Bitmap = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_IMAGE_SIDE) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull() ?: return null
        val file = File(historyDir(ctx), "img_$now.png")
        val ok = runCatching {
            file.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { file.delete() }
            return null
        }
        val size = file.length()
        return ClipHistEntry(
            kind = "image",
            path = file.absolutePath,
            name = name,
            w = bmp.width,
            h = bmp.height,
            size = size,
            ts = now
        )
    }

    private fun recordFile(ctx: Context, uri: Uri, name: String, now: Long): ClipHistEntry? {
        val size = clipSize(ctx, uri)
        if (size > MAX_FILE_BYTES) return null
        val file = File(historyDir(ctx), "file_${now}_$name")
        val copied = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) return null
                        out.write(buf, 0, n)
                    }
                    total
                }
            }
        }.getOrNull() ?: return null
        return ClipHistEntry(
            kind = "file",
            path = file.absolutePath,
            name = name,
            size = copied,
            ts = now
        )
    }
}