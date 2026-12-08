package top.ieop.clipbridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log

/**
 * 强制绕开 VPN。
 *
 * 问题：手机开着 VPN（Clash/Surge/系统 VPN 的 TUN 模式）时，IP 层的默认路由指向 tun0，
 * 我们发的 UDP 全被塞进隧道——发往 PC 局域网地址的包进隧道后被代理规则丢掉/绕远，
 * 打洞探不通，iroh 只能退回 relay，于是「一开 VPN 就永远中继」。
 *
 * 做法：把整个进程绑到 VPN 底下的那块物理网络（`bindProcessToNetwork`）。
 * netd 会给之后创建的每个 socket 打上这张网络的 fwmark，Rust 侧 iroh 建的 UDP socket
 * 也走同一条规则，于是包从 Wi-Fi/流量直接出去，不再经过 tun。
 *
 * 注意：绑定是按「创建时刻」生效的。VPN 开关、换网之后必须重建 endpoint，
 * 由 SyncService 的看门狗/网络回调负责（它本来就会重建）。
 */
object VpnBypass {
    private const val TAG = "ClipBridgeVpn"

    /** 当前是否已经绕开 VPN 走物理网络 */
    @Volatile
    var active = false
        private set

    /**
     * 按当前网络状况应用一次绑定。返回「现在是否已绕开 VPN」。
     * 没有 VPN 时会把绑定解掉，恢复系统默认行为。
     */
    fun apply(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val current = cm.activeNetwork
        val caps = current?.let { cm.getNetworkCapabilities(it) }
        val vpnOn = caps != null &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))

        if (!vpnOn) {
            if (active) {
                runCatching { cm.bindProcessToNetwork(null) }
                active = false
                BridgeState.setVpnBypass(false)
                Log.i(TAG, "VPN 已关闭，恢复系统默认网络")
            }
            return false
        }

        val under = pickUnderlying(cm)
        if (under == null) {
            Log.w(TAG, "VPN 在跑，但没有可用的物理网络，只能继续走 VPN")
            return false
        }
        val ok = runCatching { cm.bindProcessToNetwork(under) }.isSuccess
        active = ok
        BridgeState.setVpnBypass(ok)
        if (ok) {
            Log.i(TAG, "已绑定物理网络 ${interfaceOf(cm, under)}，绕开 VPN")
        } else {
            Log.w(TAG, "bindProcessToNetwork 失败，继续走 VPN")
        }
        return ok
    }

    /** 挑一块 VPN 底下的物理网络：有线 > Wi-Fi > 蜂窝。 */
    private fun pickUnderlying(cm: ConnectivityManager): Network? {
        var best: Network? = null
        var bestScore = -1
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
            val score = when {
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                best = n
            }
        }
        return best
    }

    private fun interfaceOf(cm: ConnectivityManager, n: Network): String =
        runCatching { cm.getLinkProperties(n)?.interfaceName }.getOrNull() ?: n.toString()
}
