package top.ieop.clipbridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 配对过的电脑：id 是 EndpointId，name 是电脑自己报上来的显示名（还没连过时为空）。 */
data class KnownPeer(val id: String, val name: String) {
    val label: String get() = name.ifBlank { "PC · ${id.take(8)}…" }
}

/** 配对配置：Windows 的 EndpointId + relay 地址。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("clipbridge", Context.MODE_PRIVATE)

    /**
     * 用户手动钉住的那台电脑；空串 = 自动（哪台在线连哪台）。
     * 这是「默认连接哪台」的唯一开关：钉住之后 Rust 侧就只连这一台，不会偷偷换。
     */
    var pinnedPeer: String
        get() = sp.getString(KEY_PEER, "").orEmpty().trim()
        set(v) = sp.edit().putString(KEY_PEER, v.trim()).apply()

    var peerId: String
        get() = pinnedPeer.ifBlank { defaultPeers().firstOrNull().orEmpty() }
        set(v) {
            pinnedPeer = v
        }

    /** 出厂预置的一批电脑（BuildConfig，逗号分隔）。 */
    fun defaultPeers(): List<String> = BuildConfig.DEFAULT_PEERS
        .split(',', ';', '\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    /**
     * 这次连接要尝试的全部电脑：当前选中的那台优先，然后是出厂预置，最后是配对过的。
     * Rust 侧按顺序试，一台连不上就换下一台——换电脑用不必手动改配对。
     */
    fun connectionPeers(): List<String> {
        // 手动选了某台就只连它：用户在列表里点的是「连这台」，再自动换成别的会很困惑
        val pinned = pinnedPeer
        if (pinned.isNotEmpty()) return listOf(pinned)
        val out = LinkedHashSet<String>()
        defaultPeers().forEach { out.add(it) }
        knownPeers().forEach { out.add(it.id) }
        return out.toList()
    }

    /**
     * 电脑列表（名字 + id）：钉住的那台排最前，然后是配对过的，最后补上出厂预置。
     * 改名只影响显示，不动连接目标。
     */
    fun peerList(): List<KnownPeer> {
        val named = knownPeers().associateBy { it.id }
        val pinned = pinnedPeer
        val out = LinkedHashMap<String, KnownPeer>()
        if (pinned.isNotEmpty()) out[pinned] = named[pinned] ?: KnownPeer(pinned, "")
        knownPeers().forEach { out[it.id] = it }
        defaultPeers().forEach { if (!out.containsKey(it)) out[it] = KnownPeer(it, "") }
        // 钉住的那台提最前；sortedBy 是稳定排序，其余保持原顺序
        return out.values.sortedBy { if (pinned.isNotEmpty() && it.id == pinned) 0 else 1 }
    }

    /**
     * 固定 relay。留空 = 交给 iroh 默认地图自动挑（推荐）。
     *
     * 别钉 `aps1`：实测这台机器到 aps1 的 QAD 一直超时，拿不到自己的公网映射就打不了洞，
     * 只能全程走 relay。euc1/usw1 的 QAD 都是通的。要自建中继时把地址填这里即可。
     */
    var relay: String
        get() = sp.getString(KEY_RELAY, "").orEmpty()
        set(v) = sp.edit().putString(KEY_RELAY, v.trim()).apply()

    var autoStart: Boolean
        get() = sp.getBoolean(KEY_AUTO, true)
        set(v) = sp.edit().putBoolean(KEY_AUTO, v).apply()

    /** 上次「打开 app 立刻重连」的时间戳（毫秒）。用来掐住反复重连，别一进来就抖。 */
    var lastRecover: Long
        get() = sp.getLong(KEY_RECOVER, 0L)
        set(v) = sp.edit().putLong(KEY_RECOVER, v).apply()

    val isConfigured: Boolean get() = peerId.isNotEmpty()

    /**
     * M4 多台电脑配对：记得住每一次配对成功的电脑，设置页里可以随时切。
     * 连接成功后 UI 会把电脑报上来的名字补进来（同一个 id 只留一条）。
     */
    fun knownPeers(): List<KnownPeer> {
        val raw = sp.getString(KEY_PEERS, "").orEmpty()
        if (raw.isBlank()) {
            val self = peerId
            return if (self.isBlank()) emptyList() else listOf(KnownPeer(self, ""))
        }
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val id = o.optString("id").trim()
                if (id.isEmpty()) null else KnownPeer(id, o.optString("name"))
            }
        }.getOrDefault(emptyList())
    }

    /** 记住/更新一台电脑；`name` 为空时保留旧名字。 */
    fun rememberPeer(id: String, name: String) {
        val clean = id.trim()
        if (clean.isEmpty()) return
        val list = knownPeers().toMutableList()
        val idx = list.indexOfFirst { it.id == clean }
        val peer = KnownPeer(clean, name.trim().ifEmpty { if (idx >= 0) list[idx].name else "" })
        if (idx >= 0) list[idx] = peer else list.add(0, peer)
        val arr = JSONArray()
        list.take(10).forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
            })
        }
        sp.edit().putString(KEY_PEERS, arr.toString()).apply()
    }

    fun forgetPeer(id: String) {
        if (pinnedPeer == id.trim()) pinnedPeer = ""
        val arr = JSONArray()
        knownPeers().filterNot { it.id == id.trim() }.take(10).forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
            })
        }
        sp.edit().putString(KEY_PEERS, arr.toString()).apply()
    }

    companion object {
        const val ACTION_STOP = "top.ieop.clipbridge.STOP"

        /** 默认留空 = iroh 默认地图自动选。别钉 aps1，它的 QAD 实测超时。 */
        const val DEFAULT_RELAY = ""

        private const val KEY_PEER = "peer_id"
        private const val KEY_RELAY = "relay"
        private const val KEY_AUTO = "auto_start"
        private const val KEY_PEERS = "peers"
        private const val KEY_RECOVER = "last_recover"
    }
}

