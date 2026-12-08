//! 选「真正在干活」的那块网卡。
//!
//! 开了 VPN（Clash/WireGuard/Tailscale 之类的 TUN 模式）之后，系统默认路由指向 TUN，
//! 端点如果按默认路由选地址，或者干脆绑 0.0.0.0，所有直连包都会钻进隧道：
//! - 发布出去的候选地址是 TUN 的内网地址（对端根本摸不到）
//! - 打洞的探测包也得过一遍代理，超时后只能退回 relay
//!
//! 这里把物理网卡挑出来（名字/类型/地址三重过滤），再让端点绑到这些地址上：
//! 同一子网走对应的卡，其余走默认那张卡，VPN 的 TUN 不参与。

use std::net::Ipv4Addr;

use windows_sys::Win32::Foundation::ERROR_BUFFER_OVERFLOW;
use windows_sys::Win32::NetworkManagement::IpHelper::{
    GetAdaptersAddresses, GAA_FLAG_INCLUDE_GATEWAYS, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER,
    GAA_FLAG_SKIP_MULTICAST,
    IP_ADAPTER_ADDRESSES_LH, IF_TYPE_PPP, IF_TYPE_SOFTWARE_LOOPBACK, IF_TYPE_TUNNEL,
};
use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
use windows_sys::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

/// 一块可以用作直连的物理 IPv4 网卡。
#[derive(Clone, Debug)]
pub struct V4Iface {
    /// 网卡名（Windows 控制面板里那个「以太网 / WLAN」）
    pub name: String,
    pub ip: Ipv4Addr,
    /// 子网前缀长度，给 iroh 做「同子网走这张卡」的路由用
    pub prefix: u8,
    /// 这块卡上配了默认网关：优先让它当 v4 默认出口
    pub gateway: bool,
}

/// 扫描结果：能用的网卡 + 被跳过的（只用于打日志，让人知道为什么没选它）。
pub struct Scan {
    pub ifaces: Vec<V4Iface>,
    pub skipped: Vec<String>,
}

/// 名字里带这些词的当成虚拟/VPN 网卡。
///
/// 只做子串匹配容易误伤（比如 "wg" 会命中 "swg"），所以短词按分词后的整词比。
const VPN_WORDS: &[&str] = &[
    "vpn", "tap", "tun", "tunnel", "wintun", "wireguard", "wg", "tailscale", "zerotier",
    "clash", "mihomo", "singbox", "openvpn", "ipsec", "ppp", "pppoe", "wsl", "vethernet",
    "vmware", "virtualbox", "hyper-v", "docker", "radmin", "hamachi", "anyconnect", "fortinet",
    "sangfor", "easyconnect", "astrill", "nordlynx", "proton", "outline", "shadowsocks", "v2ray",
    "xray", "tun2socks", "nekoray", "netch",
];

fn is_vpn_name(s: &str) -> bool {
    let low = s.to_lowercase();
    if VPN_WORDS.iter().any(|w| low.contains(w)) {
        return true;
    }
    // 分词后再看一遍短词（"WLAN" 不该被 "wg" 之类误伤，反过来也别漏掉 "wg0"）
    low.split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|t| !t.is_empty())
        .any(|t| VPN_WORDS.contains(&t))
}

/// 枚举物理网卡。失败（没有 iphlpapi、内存不足）就返回空，调用方退回原来的双栈全绑。
pub fn scan() -> Scan {
    let mut ifaces = Vec::new();
    let mut skipped = Vec::new();

    let mut size: u32 = 16 * 1024;
    let mut buf: Vec<u8> = Vec::new();
    unsafe {
        loop {
            buf.clear();
            buf.resize(size as usize, 0);
            let rc = GetAdaptersAddresses(
                AF_INET as u32,
                // 必须显式要网关：不加这个 flag，FirstGatewayAddress 恒为 null，
                // 一块卡都标不上「默认出口」，v4 侧就彻底没有默认路由了
                GAA_FLAG_INCLUDE_GATEWAYS
                    | GAA_FLAG_SKIP_ANYCAST
                    | GAA_FLAG_SKIP_MULTICAST
                    | GAA_FLAG_SKIP_DNS_SERVER,
                std::ptr::null(),
                buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH,
                &mut size,
            );
            if rc == 0 {
                break;
            }
            if rc != ERROR_BUFFER_OVERFLOW {
                return Scan { ifaces, skipped };
            }
        }

        let mut p = buf.as_ptr() as *const IP_ADAPTER_ADDRESSES_LH;
        while !p.is_null() {
            let a = &*p;
            p = a.Next;

            let name = pwstr(a.FriendlyName);
            let desc = pwstr(a.Description);

            if a.OperStatus != IfOperStatusUp {
                continue;
            }
            match a.IfType {
                IF_TYPE_SOFTWARE_LOOPBACK => continue,
                // 隧道类型的适配器（wintun/WireGuard/Tailscale 都是）直接跳过
                IF_TYPE_TUNNEL | IF_TYPE_PPP => {
                    skipped.push(format!("{name}（隧道）"));
                    continue;
                }
                _ => {}
            }
            if is_vpn_name(&name) || is_vpn_name(&desc) {
                skipped.push(format!("{name}（虚拟/VPN）"));
                continue;
            }
            // IPv4 指标 0xFFFFFFFF = 没启用 v4
            if a.Ipv4Metric == u32::MAX {
                continue;
            }

            let gateway = !a.FirstGatewayAddress.is_null();
            let mut u = a.FirstUnicastAddress;
            let mut got = None;
            while !u.is_null() {
                let uni = &*u;
                u = uni.Next;
                let sa = uni.Address.lpSockaddr;
                if sa.is_null() {
                    continue;
                }
                let (family, addr) = (
                    (*sa).sa_family,
                    if (*sa).sa_family == AF_INET {
                        let v4 = &*(sa as *const SOCKADDR_IN);
                        Some(Ipv4Addr::from(v4.sin_addr.S_un.S_addr.to_ne_bytes()))
                    } else {
                        None
                    },
                );
                if family != AF_INET {
                    continue;
                }
                let Some(ip) = addr else { continue };
                // 只留能直连的私有地址：APIPA 169.254、Tailscale 用的 100.64/10 都不要
                if !ip.is_private() || ip.is_link_local() || is_cgnat(ip) {
                    continue;
                }
                got = Some((ip, uni.OnLinkPrefixLength.max(1).min(32)));
                break;
            }

            if let Some((ip, prefix)) = got {
                ifaces.push(V4Iface {
                    name,
                    ip,
                    prefix,
                    gateway,
                });
            }
        }
    }

    // 排序：先看有没有网关，再看是不是最典型的家用网段，最后 IP 小的在前（稳定输出）
    ifaces.sort_by_key(|i| (!i.gateway, rank(i.ip), u32::from(i.ip)));
    // 一块带网关的都没有（个别精简驱动不给）也不能让 v4 没默认路由：
    // 排最前的那块兜底当出口，否则发往公网的包无处可去
    if !ifaces.is_empty() && !ifaces.iter().any(|i| i.gateway) {
        ifaces[0].gateway = true;
    }
    Scan { ifaces, skipped }
}

/// 家用/办公网段的偏好顺序：192.168 最常见，其次 10/8，最后 172.16/12。
fn rank(ip: Ipv4Addr) -> u8 {
    let o = ip.octets();
    match o[0] {
        192 => 0,
        10 => 1,
        _ => 2,
    }
}

/// 100.64.0.0/10：CGNAT 段，Tailscale 默认就用它
fn is_cgnat(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (o[1] & 0xC0) == 64
}

unsafe fn pwstr(p: *const u16) -> String {
    if p.is_null() {
        return String::new();
    }
    let mut len = 0usize;
    while *p.add(len) != 0 {
        len += 1;
        if len > 512 {
            break;
        }
    }
    String::from_utf16_lossy(std::slice::from_raw_parts(p, len))
}
