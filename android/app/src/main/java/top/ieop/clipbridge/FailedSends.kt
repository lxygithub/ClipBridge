package top.ieop.clipbridge

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 一条发送失败记录。和电脑端的 failed.json 是一套东西，只是手机没有「文件路径」这回事：
 * 别的 app 分享过来的是 content:// Uri，能不能再读取决于对方还愿不愿意给，
 * 所以真正拿来回炉重发的是 outbox 里那份副本，source 只用来显示 + 兜底重新复制。
 *
 * kind = file / image / text
 */
data class FailedSend(
    val id: Long,
    val kind: String,
    val name: String,
    /** 原始位置：content://… 或绝对路径；text 类型为空 */
    val source: String,
    /** outbox 里那份副本（重发用）；text 类型为空 */
    val copy: String,
    /** text 类型的正文 */
    val text: String,
    val size: Long,
    val ts: Long,
    val reason: String,
    val peer: String,
    val tries: Int
)

/**
 * 失败记录：落盘 `filesDir/failed.json`，上限 200 条，同一条 60 秒内只记一次（次数累加）。
 * 发成功就按名字抹掉——和电脑端的 clear_fail 同义。
 */
object FailedSends {
    private const val CAP = 200
    private const val DEDUP_MS = 60_000L

    private var store: File? = null
    private var nextId = 1L
    private val lastAt = ConcurrentHashMap<String, Long>()

    val list = MutableStateFlow<List<FailedSend>>(emptyList())

    fun attach(ctx: Context) {
        if (store != null) return
        store = File(ctx.filesDir, "failed.json")
        runCatching {
            if (store!!.exists()) {
                val arr = JSONArray(store!!.readText())
                val out = ArrayList<FailedSend>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val rec = FailedSend(
                        id = o.optLong("id", 0),
                        kind = o.optString("kind", "file"),
                        name = o.optString("name"),
                        source = o.optString("source"),
                        copy = o.optString("copy"),
                        text = o.optString("text"),
                        size = o.optLong("size", 0),
                        ts = o.optLong("ts", 0),
                        reason = o.optString("reason"),
                        peer = o.optString("peer"),
                        tries = o.optInt("tries", 1)
                    )
                    if (rec.id <= 0) continue
                    out += rec
                    if (rec.id >= nextId) nextId = rec.id + 1
                }
                list.value = out.sortedByDescending { it.ts }
            }
        }
        pruneOrphans(ctx)
    }

    private fun json(r: FailedSend) = JSONObject().apply {
        put("id", r.id)
        put("kind", r.kind)
        put("name", r.name)
        put("source", r.source)
        put("copy", r.copy)
        if (r.text.isNotEmpty()) put("text", r.text)
        put("size", r.size)
        put("ts", r.ts)
        put("reason", r.reason)
        put("peer", r.peer)
        put("tries", r.tries)
    }

    private fun persist() {
        val f = store ?: return
        runCatching {
            val arr = JSONArray()
            list.value.forEach { arr.put(json(it)) }
            f.writeText(arr.toString())
        }
    }

    /** 记一条失败。同名 + 60 秒内算同一笔，只把次数和原因刷新一下。 */
    fun record(
        ctx: Context?,
        kind: String,
        name: String,
        source: String,
        copy: String,
        text: String,
        size: Long,
        reason: String,
        peer: String = BridgeState.peerName.value,
        addTry: Boolean = true
    ) {
        attach0(ctx)
        val now = System.currentTimeMillis()
        val key = "$kind|$name"
        val old = list.value.firstOrNull { it.kind == kind && it.name == name }
        val within = (lastAt[key] ?: 0L) > 0 && now - (lastAt[key] ?: 0L) < DEDUP_MS
        if (old != null && within) {
            val bumped = old.copy(
                ts = now,
                reason = reason,
                tries = old.tries + if (addTry) 1 else 0,
                copy = copy.ifBlank { old.copy },
                source = source.ifBlank { old.source }
            )
            list.value = list.value.map { if (it.id == old.id) bumped else it }
        } else {
            val rec = FailedSend(
                id = nextId++,
                kind = kind,
                name = name,
                source = source,
                copy = copy,
                text = text,
                size = size,
                ts = now,
                reason = reason,
                peer = peer,
                tries = 1
            )
            var next = (listOf(rec) + list.value).sortedByDescending { it.ts }
            if (next.size > CAP) {
                next.drop(CAP).forEach { dropCopy(it) }
                next = next.take(CAP)
            }
            list.value = next
        }
        lastAt[key] = now
        persist()
    }

    fun get(id: Long): FailedSend? = list.value.firstOrNull { it.id == id }

    fun remove(id: Long) {
        val rec = get(id) ?: return
        dropCopy(rec)
        list.value = list.value.filterNot { it.id == id }
        persist()
    }

    /** 发送成功：同名记录全抹掉，副本也一起清。 */
    fun clearByName(name: String) {
        if (name.isBlank()) return
        val hits = list.value.filter { it.name == name }
        if (hits.isEmpty()) return
        hits.forEach { dropCopy(it) }
        list.value = list.value.filterNot { it.name == name }
        lastAt.remove("file|$name")
        lastAt.remove("image|$name")
        persist()
    }

    /** 手动重发之后，这条记录不该再按 60 秒限流合并计数。 */
    fun bump(id: Long, reason: String) {
        list.value = list.value.map {
            if (it.id == id) it.copy(tries = it.tries + 1, ts = System.currentTimeMillis(), reason = reason)
            else it
        }
        persist()
    }

    fun dropCopy(r: FailedSend) {
        if (r.copy.isBlank()) return
        runCatching { File(r.copy).delete() }
    }

    /** 副本路径：先落一份再发，失败才有东西可重发。 */
    fun stagingPath(ctx: Context, name: String): File {
        val dir = File(ctx.filesDir, "outbox").apply { mkdirs() }
        val safe = name.ifBlank { "file" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        return File(dir, "${System.currentTimeMillis()}-$safe")
    }

    /** 启动时清一遍：outbox 里没人认领的旧副本（属主进程被杀在发送中的残留）。 */
    private fun pruneOrphans(ctx: Context) {
        val dir = File(ctx.filesDir, "outbox")
        if (!dir.isDirectory) return
        val alive = list.value.mapNotNull { it.copy.takeIf { c -> c.isNotBlank() } }.toSet()
        val now = System.currentTimeMillis()
        runCatching {
            dir.listFiles()?.forEach { f ->
                // 6 小时内的先留着：可能是正在发的那一笔
                if (f.absolutePath !in alive && now - f.lastModified() > 6L * 3600_000L) f.delete()
            }
        }
    }

    private fun attach0(ctx: Context?) {
        if (store == null && ctx != null) attach(ctx)
    }
}

/**
 * 发送中的一笔：nativeSendFile 返回 true 只代表「数据写完了」，电脑那边还要校验，
 * 结果晚一点才从 onFileSent 回来。这份副本要留到那时侯才能删。
 */
object InFlight {
    data class Pending(
        val kind: String,
        val name: String,
        val source: String,
        val copy: String,
        val size: Long
    )

    private val map = ConcurrentHashMap<String, Pending>()

    fun put(p: Pending) {
        if (p.name.isNotBlank()) map[p.name] = p
    }

    fun take(name: String): Pending? = map.remove(name)

    /** 电脑回报成功：副本可以删了，同名的失败记录也一并抹掉。 */
    fun ok(name: String) {
        val p = take(name) ?: return
        runCatching { File(p.copy).delete() }
        FailedSends.clearByName(name)
    }

    /** 电脑回报失败：把副本挂到一条失败记录上，用户能一键重发。 */
    fun fail(ctx: Context?, name: String, reason: String) {
        val p = take(name)
        FailedSends.record(
            ctx = ctx,
            kind = if (p?.kind.isNullOrBlank()) "file" else p.kind,
            name = name,
            source = p?.source.orEmpty(),
            copy = p?.copy.orEmpty(),
            text = "",
            size = p?.size ?: 0L,
            reason = reason
        )
    }
}

/**
 * 统一的发送入口：把「复制一份到 outbox → 交给 native → 失败记一条」这套动作收在一处，
 * 免得每个发送点各写一遍（原来四处发送各写各的，失败就只有一句 toast，回头查不到）。
 */
object Sender {

    /** 发文件。`source` 是 content:// 或绝对路径，`name` 是显示名。 */
    fun file(
        ctx: Context,
        source: String,
        name: String,
        size: Long,
        reason: String = "没连上电脑（数据没送出去）",
        retries: Int = 1,
        gapMs: Long = 0L
    ): Boolean {
        FailedSends.attach(ctx)
        val stage = FailedSends.stagingPath(ctx, name)
        if (!copyInto(ctx, source, stage)) {
            FailedSends.record(
                ctx, "file", name, source, "", "", size, "读不到原始文件（复制失败）"
            )
            return false
        }
        val bytes = if (size > 0) size else stage.length()
        val ok = loop(retries, gapMs) { Native.nativeSendFile(stage.absolutePath) }
        if (ok) {
            // 校验结果还没回来，副本先留着
            InFlight.put(InFlight.Pending("file", name, source, stage.absolutePath, bytes))
            // 兜底：电脑万一没回 COMPLETE，进度条不能永远挂着
            scheduleClear(name, 30_000L)
        } else {
            // 根本没送出去：不会再有 onFileSent，进度条得当场撤掉
            clearProgress(name)
            Notifier.cancelSendProgress(ctx)
            FailedSends.record(ctx, "file", name, source, stage.absolutePath, "", bytes, reason)
        }
        return ok
    }

    /** 发图片：PNG 已经编好了，失败时把字节落一份进 outbox，重发走同一套。 */
    fun image(
        ctx: Context,
        png: ByteArray,
        name: String = "图片-${System.currentTimeMillis()}.png",
        reason: String = "没连上电脑（图片没送出去）",
        retries: Int = 1,
        gapMs: Long = 0L
    ): Boolean {
        FailedSends.attach(ctx)
        val ok = loop(retries, gapMs) { Native.nativeSendImage(png) }
        if (ok) {
            FailedSends.clearByName(name)
            clearProgress(name)
            Notifier.cancelSendProgress(ctx)
            return true
        }
        clearProgress(name)
        Notifier.cancelSendProgress(ctx)
        val stage = FailedSends.stagingPath(ctx, name)
        val wrote = runCatching { stage.writeBytes(png); true }.getOrDefault(false)
        FailedSends.record(
            ctx, "image", name, "", if (wrote) stage.absolutePath else "", "", png.size.toLong(), reason
        )
        return false
    }

    /** 发文本：失败就把正文存下来，回头还能重发。 */
    fun text(
        ctx: Context,
        text: String,
        reason: String = "没连上电脑（文本没送出去）",
        retries: Int = 1,
        gapMs: Long = 0L
    ): Boolean {
        FailedSends.attach(ctx)
        val ok = loop(retries, gapMs) { Native.nativeSendText(text) }
        clearProgress("")
        if (!ok) {
            val name = text.trim().lineSequence().firstOrNull().orEmpty().take(24).ifBlank { "（空文本）" }
            FailedSends.record(
                ctx, "text", name, "", "", text, text.toByteArray().size.toLong(), reason
            )
        }
        return ok
    }

    /**
     * 重发一条失败记录。返回给用户看的一句话。
     * 顺序：outbox 副本 → 按原始位置重新复制 → 原始文件不在了。
     */
    fun retry(ctx: Context, rec: FailedSend): String {
        when (rec.kind) {
            "text" -> {
                val ok = runCatching { Native.nativeSendText(rec.text) }.getOrDefault(false)
                if (ok) {
                    FailedSends.remove(rec.id)
                    BridgeState.markSent(rec.text)
                    return "已重新发送"
                }
                FailedSends.bump(rec.id, "重试失败：电脑还是没连上")
                return "还没连上电脑，稍后再试"
            }
            "image" -> {
                val png = rec.copy.takeIf { it.isNotBlank() }?.let { File(it).takeIf(File::isFile)?.readBytes() }
                    ?: rec.source.takeIf { it.isNotBlank() }?.let { readRef(ctx, it) }
                if (png == null) {
                    FailedSends.bump(rec.id, "原始图片已经不在了")
                    return "原始图片已经不在了"
                }
                val ok = runCatching { Native.nativeSendImage(png) }.getOrDefault(false)
                if (ok) {
                    FailedSends.remove(rec.id)
                    return "已重新发送"
                }
                FailedSends.bump(rec.id, "重试失败：电脑还是没连上")
                return "还没连上电脑，稍后再试"
            }
            else -> {
                val copy = rec.copy.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
                if (copy != null) {
                    val ok = runCatching { Native.nativeSendFile(copy.absolutePath) }.getOrDefault(false)
                    if (ok) {
                        InFlight.put(InFlight.Pending("file", rec.name, rec.source, copy.absolutePath, rec.size))
                        return "正在重试 · ${rec.name}"
                    }
                    FailedSends.bump(rec.id, "重试失败：电脑还是没连上")
                    return "还没连上电脑，稍后再试"
                }
                if (rec.source.isNotBlank() && refExists(ctx, rec.source)) {
                    // 副本被清掉了，但原始位置还能读：重新复制一份再发
                    return if (file(ctx, rec.source, rec.name, rec.size)) {
                        "已重新排队 · ${rec.name}"
                    } else {
                        "还没连上电脑，稍后再试"
                    }
                }
                FailedSends.bump(rec.id, "原始文件已经不在了")
                return "原始文件已经不在了"
            }
        }
    }

    /** 进度条只认当前这一笔：名字对得上（或给空串=无条件）才清。 */
    private fun clearProgress(name: String) {
        val cur = BridgeState.sending.value ?: return
        if (name.isBlank() || cur.name == name) BridgeState.clearSending()
    }

    /** 成功后延时兜底清理：正常情况下 onFileSent 会先把它清掉。 */
    private fun scheduleClear(name: String, afterMs: Long) {
        Thread({
            runCatching { Thread.sleep(afterMs) }
            clearProgress(name)
        }, "send-progress-gc").apply { isDaemon = true }.start()
    }

    private fun loop(retries: Int, gapMs: Long, block: () -> Boolean): Boolean {
        var ok = false
        var i = 0
        val n = retries.coerceAtLeast(1)
        while (!ok && i < n) {
            ok = runCatching(block).getOrDefault(false)
            if (!ok && i < n - 1 && gapMs > 0) runCatching { Thread.sleep(gapMs) }
            i++
        }
        return ok
    }

    private fun copyInto(ctx: Context, source: String, dest: File): Boolean = runCatching {
        if (source.startsWith("content://")) {
            ctx.contentResolver.openInputStream(Uri.parse(source))?.use { input ->
                dest.outputStream().use { input.copyTo(it) }
            } ?: error("打不开 $source")
        } else {
            File(source).inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
        }
        true
    }.getOrDefault(false)
}
