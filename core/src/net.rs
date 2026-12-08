//! 端点：设备身份、relay 配置、peer 地址解析。

use std::path::Path;
use std::str::FromStr;
use std::time::Duration;

use anyhow::{Context, Result};
use iroh::endpoint::presets;
use iroh::endpoint::{IdleTimeout, QuicTransportConfig};
use iroh::{Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey, TransportAddr};

use crate::ALPN;

/// 读取现有密钥；不存在则生成并落盘，保证 `EndpointId` 跨重启稳定。
///
/// 存储格式为 64 位小写 hex（`SecretKey::from_str` 同时接受 hex 与 base32）。
pub fn load_or_create_secret(path: &Path) -> Result<SecretKey> {
    if let Ok(text) = std::fs::read_to_string(path) {
        let t = text.trim();
        if !t.is_empty() {
            return SecretKey::from_str(t).context("invalid key file");
        }
    }
    let key = SecretKey::generate();
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).context("create key dir")?;
    }
    std::fs::write(path, hex_encode(&key.to_bytes())).context("write key file")?;
    Ok(key)
}

fn hex_encode(bytes: &[u8; 32]) -> String {
    let mut out = String::with_capacity(64);
    for b in bytes {
        out.push_str(&format!("{b:02x}"));
    }
    out
}

/// 建端点：N0 preset（含 DNS/pkarr 发现服务）+ 官方 relay，等待地址发布最多 8 秒。
///
/// 用 `N0` 而不是 `Minimal` 是为了「只凭 EndpointId 就能连」：
/// relay 区域会随网络变化（实测拿到过 euc1 与 usw1），把 relay URL 写死在配置里迟早对不上，
/// 交给发现服务解析对端当前的家庭 relay 更可靠。
/// 默认 relay：空串 = 官方默认地图（use1/usw1/euc1/aps1 全在里面），由 iroh 自己挑最近且 QAD 可用的节点。
///
/// 实测（北京，2026-11-26，`info --diag`）：
/// - `euc1` QAD ✅ 153ms，`usw1` QAD ✅ 211ms
/// - `aps1` QAD ❌ 超时 1527ms —— 钉它等于让 QAD 永远失败，拿不到公网映射，打洞直接归零
/// 所以别钉单个亚太节点，交给默认地图；要多节点容错就别写死。
pub const DEFAULT_RELAY: &str = "";

/// 电脑端默认固定 UDP 端口。
///
/// 固定端口才谈得上端口映射：实测 4242 上路由器 UPnP 自动映射成功（公网映射
/// `117.133.83.22:4242`，内外端口一致），本机 NAT 被判成锥形；随机端口时公网端口跟着变，
/// 对端只能猜，打洞成功率就低。端口被占时换一个（`--port 4243`）。
pub const DEFAULT_PORT: u16 = 4242;

/// 端点建参数。默认值与 [build_endpoint] 一致，只是把「固定端口 / 只绑一块网卡」这两个
/// 决定打洞成败的旋钮露出来。
#[derive(Clone, Debug, Default)]
pub struct NetOptions {
    /// relay；空串 = 官方默认地图自动选
    pub relay: String,
    /// 本地 UDP 端口；0 = 随机。固定端口才能在路由器上做端口映射（打洞最有效的一招）
    pub port: u16,
    /// 只绑这一块网卡的地址；None = 0.0.0.0 绑全部接口
    pub bind_ip: Option<std::net::IpAddr>,
    /// 物理网卡多卡绑定（v4）：每块网卡一条 `(地址, 前缀长度)`。
    ///
    /// 空 = 不启用。非空时会 `clear_ip_transports()` 后逐卡建 socket：同一子网内的目标
    /// 走对应那块网卡的 socket，其余目标走 [Self::v4_default] 那块。
    ///
    /// 这是「绕开 VPN」的实现方式：VPN 的 TUN 接口不在列表里，系统默认路由（指向 TUN）
    /// 对这组 socket 不生效，包只会从物理网卡出去。
    pub v4_binds: Vec<(std::net::Ipv4Addr, u8)>,
    /// v4 默认路由用哪个绑定地址（必须是 [Self::v4_binds] 里的一个）
    pub v4_default: Option<std::net::Ipv4Addr>,
}

impl NetOptions {
    pub fn with_relay(relay: impl Into<String>) -> Self {
        Self {
            relay: relay.into(),
            ..Default::default()
        }
    }
}

pub async fn build_endpoint(secret: SecretKey) -> Result<Endpoint> {
    build_endpoint_with_relay(secret, DEFAULT_RELAY).await
}

/// 同 [build_endpoint]，但可以钉死一个 relay（空串 = 官方默认地图，自动选最近）。
///
/// 为什么要钉：默认地图里节点会自己挑，北京实测挑到了 euc1（法兰克福），
/// 传大文件只有 70KB/s 还老被 idle 超时掐断。钉到 aps1（新加坡）能少一半 RTT。
pub async fn build_endpoint_with_relay(secret: SecretKey, relay_url: &str) -> Result<Endpoint> {
    build_endpoint_opts(secret, &NetOptions::with_relay(relay_url)).await
}

/// 完整版：relay + 端口 + 网卡全在这里定。
///
/// 绑 `0.0.0.0` 会把 WireGuard / Tailscale / ZeroTier / WSL 等所有接口的地址都当成本机候选
/// 发布出去，对端要逐个试，真正能用的往往只有一个，探测窗口就这么被摊薄了。
/// 绑到单块网卡（`bind_ip`）只发那一个地址；配 `port` 固定端口，再在路由器上做一条 UDP
/// 映射，PC 这一侧就变成「端口可预测」，打洞成功率会明显不一样。
pub async fn build_endpoint_opts(secret: SecretKey, opts: &NetOptions) -> Result<Endpoint> {
    let mut builder = Endpoint::builder(presets::N0)
        .secret_key(secret)
        .alpns(vec![ALPN.to_vec()])
        // QUIC 层：链路烂的时候别急着判死
        // - keep_alive 3s：一条 PING 只要 3s 没发就会补，relay 路径不会因为静默被判 30s idle
        // - 连接级 idle 60s：默认 30s，跨网抖动一下就断
        // - 路径级 idle 15s 是 iroh 上限（再大也会被 clamp），保持默认
        .transport_config(transport_config())
        // UPnP/PCAP/NAT-PMP 默认就开；显式写上是为了别让人以为它被关了
        .portmapper_config(iroh::endpoint::PortmapperConfig::default());

    if !opts.v4_binds.is_empty() {
        // 多卡：每块物理网卡一条 transport（带自己的子网前缀），只有一块当默认路由。
        // VPN 的 TUN 不在其中，于是「默认路由指向 VPN」这件事对这组 socket 不再成立。
        builder = builder.clear_ip_transports();
        for (ip, prefix) in &opts.v4_binds {
            let is_default = opts.v4_default == Some(*ip);
            builder = builder
                .bind_addr_with_opts(
                    std::net::SocketAddr::new(std::net::IpAddr::V4(*ip), opts.port),
                    iroh::endpoint::BindOpts::default()
                        .set_prefix_len(*prefix)
                        .set_is_default_route(is_default)
                        // 某块网卡在这期间没了也别让整个端点起不来
                        .set_is_required(false),
                )
                .with_context(|| format!("bind {ip}/{prefix}"))?;
        }
        // v6 保持全绑：公网 v6 直连是手机出门在外的唯一快路径，不能因为绑了 v4 单卡就丢
        builder = builder
            .bind_addr_with_opts(
                std::net::SocketAddr::new(
                    std::net::IpAddr::V6(std::net::Ipv6Addr::UNSPECIFIED),
                    opts.port,
                ),
                iroh::endpoint::BindOpts::default().set_is_required(false),
            )
            .context("bind [::]")?;
    } else if opts.port != 0 || opts.bind_ip.is_some() {
        // 默认双栈：绑 `[::]` 才能同时开 v4/v6 两个 socket。
        // 以前写的是 `0.0.0.0`，iroh 只建一个 v4 socket，`net_report` 于是报
        // `udp_v6=false`、发布地址里一条 v6 都没有 —— 手机有公网 v6 也没法直连，
        // 只能一路 relay。只有显式 `--bind-ip` 指定了具体网卡时才退成单栈。
        let ip = opts.bind_ip.unwrap_or(std::net::IpAddr::V6(
            std::net::Ipv6Addr::UNSPECIFIED,
        ));
        builder = builder
            .bind_addr(std::net::SocketAddr::new(ip, opts.port))
            .context("invalid bind address")?;
    }

    if opts.relay.is_empty() {
        builder = builder.relay_mode(RelayMode::Default);
    } else {
        // 钉单节点：两端 home relay 一致，打洞的引荐请求走同一条中继，
        // 不会出现「我发 euc1、你发 usw1」这种跨区绕路。
        let url = RelayUrl::from_str(&opts.relay).context("invalid relay url")?;
        let map = iroh::RelayMap::from_iter([iroh::RelayConfig::from(url)]);
        builder = builder.relay_mode(RelayMode::Custom(map));
    }

    let ep = builder.bind().await.context("bind endpoint")?;

    let online = tokio::time::timeout(Duration::from_secs(8), ep.online()).await;
    if online.is_err() {
        eprintln!("[endpoint] warning: not online within 8s, relay may be unreachable");
    }
    Ok(ep)
}

/// 猜「主网卡」的地址：拿一个临时 UDP socket 连一下公网，OS 选出来的源地址就是默认出口那块网卡。
///
/// 只用来给 `--bind-ip auto` 兜底，连不通（比如全被墙）就返回 None，调用方退回绑全部接口。
pub fn detect_primary_ip() -> Option<std::net::IpAddr> {
    let sock = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("1.1.1.1:53").ok()?;
    sock.local_addr().ok().map(|a| a.ip())
}

/// 传输层的 QUIC 参数：都是「链路差的时候别自己判死」的取向。
///
/// keepalive 从 3s 放到 15s：15s 仍然远小于家用 NAT 的 30s 超时，路径不会被判死，
/// 但手机侧从「每 3 秒被叫醒一次无线」变成「每 15 秒一次」，待机耗电差一个档。
fn transport_config() -> QuicTransportConfig {
    QuicTransportConfig::builder()
        .keep_alive_interval(Duration::from_secs(15))
        .default_path_keep_alive_interval(Duration::from_secs(15))
        .max_idle_timeout(Some(
            // 45s = 三次 keepalive 都没回 ACK。手机端自己 15s 一轮探活，通常它先发现；
            // 这条主要是兜住「手机被冻住、连探活都没发出去」的情况，别让电脑端一直挂着幽灵设备。
            IdleTimeout::try_from(Duration::from_secs(45)).unwrap_or_default(),
        ))
        .build()
}

/// 解析命令行给的 `peer_id` + `relay_url`。relay 可为空（只依赖直连地址）。
pub fn parse_peer(peer_id: &str, relay_url: &str) -> Result<EndpointAddr> {
    parse_peer_extra(peer_id, relay_url, &[])
}

/// 同 [parse_peer]，但可以额外塞一批「上次连成功时记下来的地址」。
///
/// 为什么需要：默认的发现链是 DNS(TXT) + pkarr(HTTPS)。这两条都是走公网的，
/// 断网、DoH 被墙、或者刚重启完 DNS 还没热的时候会整个失败，日志里就是
/// `All address lookup services failed`——明明在同一台路由器下面，却要走公网才知道对方在哪。
/// 记住上次用过的 relay URL 和直连 IP，重连时可以完全跳过发现服务。
/// 条目格式：`relay:<url>` 或 `ip:<socket addr>`，解析不了的直接忽略。
pub fn parse_peer_extra(
    peer_id: &str,
    relay_url: &str,
    extra: &[String],
) -> Result<EndpointAddr> {
    let id = EndpointId::from_str(peer_id).context("invalid peer id")?;
    let mut addrs: Vec<TransportAddr> = Vec::new();
    if !relay_url.is_empty() {
        let url = RelayUrl::from_str(relay_url).context("invalid relay url")?;
        addrs.push(TransportAddr::Relay(url));
    }
    for item in extra {
        if let Some(u) = item.strip_prefix("relay:") {
            if let Ok(url) = RelayUrl::from_str(u) {
                addrs.push(TransportAddr::Relay(url));
            }
        } else if let Some(a) = item.strip_prefix("ip:") {
            if let Ok(addr) = a.parse::<std::net::SocketAddr>() {
                addrs.push(TransportAddr::Ip(addr));
            }
        }
    }
    Ok(EndpointAddr::from_parts(id, addrs))
}

/// 打印本机端点信息，便于手工复制给另一台设备。
pub fn print_endpoint_info(ep: &Endpoint) {
    let addr = ep.addr();
    println!("ID:     {}", ep.id());
    println!(
        "RELAY:  {}",
        addr.relay_urls()
            .next()
            .map(|u| u.to_string())
            .unwrap_or_else(|| "(none)".into())
    );
    println!(
        "DIRECT: {}",
        addr.ip_addrs()
            .map(|a| a.to_string())
            .collect::<Vec<_>>()
            .join(",")
    );
}

/// 打洞诊断：NAT 类型、公网映射、各 relay 延迟、本机实际发布了哪些候选地址。
///
/// `net_report` 是异步探测出来的，这里轮询最多 `wait_secs` 秒；期间不发任何业务数据。
pub async fn print_diagnostics(ep: &Endpoint, wait_secs: u64) {
    println!("--- 打洞诊断 ---");
    let mut watcher = ep.net_report();
    let mut report = None;
    for _ in 0..(wait_secs * 2) {
        match iroh::Watcher::get(&mut watcher) {
            Some(r) if r.global_v4.is_some() || r.global_v6.is_some() => {
                report = Some(r);
                break;
            }
            Some(r) => {
                report = Some(r);
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
            None => tokio::time::sleep(Duration::from_millis(500)).await,
        }
    }

    let addr = ep.addr();
    let published: Vec<String> = addr.ip_addrs().map(|a| a.to_string()).collect();
    println!("本地绑定:  {}", if local_port(ep) == 0 { "(未知)".into() } else { format!("UDP {}", local_port(ep)) });
    println!("发布候选: {}", if published.is_empty() { "(无)".into() } else { published.join(", ") });

    let Some(r) = report else {
        println!("NAT 类型:  探测未完成（relay 不通或还没测完）");
        return;
    };

    let mapping = match (r.mapping_varies_by_dest_ipv4, r.mapping_varies_by_dest_ipv6) {
        (Some(true), _) | (_, Some(true)) => "对称 NAT（换目的地端口就变）→ 打洞很难，需要端口预测/端口映射",
        (Some(false), _) | (_, Some(false)) => "锥形 NAT（端口稳定复用）→ 打洞条件好",
        _ => "未知（探测样本不够）",
    };
    println!("NAT 类型:  {mapping}");
    println!(
        "公网映射:  v4={}  v6={}",
        r.global_v4.map(|a| a.to_string()).unwrap_or_else(|| "(无)".into()),
        r.global_v6.map(|a| a.to_string()).unwrap_or_else(|| "(无)".into())
    );
    println!(
        "UDP 可用:  v4={} v6={}",
        r.udp_v4, r.udp_v6
    );
    println!(
        "首选 relay: {}",
        r.preferred_relay
            .as_ref()
            .map(|u| u.to_string())
            .unwrap_or_else(|| "(无)".into())
    );

    let mut lat: Vec<(String, Duration)> = Vec::new();
    for (_probe, url, ms) in r.relay_latency.iter() {
        lat.push((url.to_string(), ms));
    }
    lat.sort_by_key(|(_, ms)| *ms);
    for (url, ms) in lat.iter().take(4) {
        println!("  relay {} → {}ms", url, ms.as_millis());
    }

    println!("--- 结论 ---");
    if r.global_v4.is_none() && r.global_v6.is_none() {
        println!("· 没有测到公网映射：QAD 失败，只能靠 relay 中转。先确认 relay 的 UDP 端口没被拦。");
    } else if matches!(r.mapping_varies_by_dest_ipv4, Some(true)) {
        println!("· 对称 NAT：换 relay 节点救不了，必须固定端口 + 路由器映射，或同网段直连。");
    } else {
        println!("· 端口稳定：若直连仍不成立，多半是防火墙拦 UDP 入站 / 路由器不支持回环，做一条固定端口映射再试。");
    }
}

/// 端点实际用的 UDP 端口（从已发布地址里反推；取不到就当 0）。
fn local_port(ep: &Endpoint) -> u16 {
    ep.addr()
        .ip_addrs()
        .find(|a| !a.ip().is_unspecified())
        .map(|a| a.port())
        .unwrap_or(0)
}
