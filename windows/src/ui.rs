//! Windows 端常驻界面：托盘 + 全局热键 + 主窗口（粘贴/拖入区 + 日志与文件双栏）。
//!
//! 刻意不引入 GUI 框架：标题、粘贴区、状态徽标都用 GDI 自绘，
//! 只有两个列表用内置 LISTBOX（自带滚动条，省得自己写虚拟化）。
//!
//! 线程模型：Win32 消息循环必须在主线程；iroh 网络任务跑在独立 tokio 线程，
//! 两边只通过 `App`（Mutex + Atomic）、发送通道和 `PostMessageW(WM_APP_REFRESH)` 交互。

use std::path::{Path, PathBuf};
use std::ptr;
use std::sync::atomic::{AtomicIsize, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use anyhow::Result;
use tokio::sync::mpsc::UnboundedSender;
use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, POINT, RECT, WPARAM};
use windows_sys::Win32::Graphics::Gdi::{
    BeginPaint, CreateBitmap, CreateCompatibleBitmap, CreateCompatibleDC, CreateFontW, CreatePen, CreateSolidBrush,
    DeleteDC, DeleteObject, DrawTextW, EndPaint, FillRect, GetDC, LineTo, MoveToEx, Polygon,
    GetStockObject, InvalidateRect, ReleaseDC, RoundRect, SelectObject, NULL_BRUSH, NULL_PEN, SetBkColor, SetBkMode, SetTextColor, DT_CENTER,
    DT_SINGLELINE, DT_VCENTER, HBRUSH, HDC, PAINTSTRUCT, PS_SOLID, TRANSPARENT,
    DT_RIGHT, DT_END_ELLIPSIS, BitBlt, SRCCOPY, SaveDC, RestoreDC, IntersectClipRect,
    DT_WORDBREAK, DT_NOPREFIX, DT_EXPANDTABS, DT_CALCRECT, ScreenToClient,
    MONITORINFO, MONITOR_DEFAULTTONEAREST,
};
use windows_sys::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, GetClipboardData, OpenClipboard, SetClipboardData,
};
use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
use windows_sys::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GHND};
use windows_sys::Win32::System::Ole::CF_UNICODETEXT;
use windows_sys::Win32::UI::Controls::Dialogs::{
    GetOpenFileNameW, OFN_FILEMUSTEXIST, OFN_NOCHANGEDIR, OFN_PATHMUSTEXIST, OPENFILENAMEW,
};
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    GetKeyState, RegisterHotKey, SetFocus, ReleaseCapture, SetCapture, MOD_ALT, MOD_CONTROL, VK_A,
    VK_BACK, VK_CONTROL, VK_DELETE, VK_ESCAPE, VK_RETURN, VK_SHIFT, VK_V,
};
use windows_sys::Win32::UI::Shell::{
    DragAcceptFiles, DragFinish, DragQueryFileW, Shell_NotifyIconW, ShellExecuteW, NIF_ICON,
    NIF_MESSAGE, NIF_TIP, NIM_ADD, NIM_DELETE, NOTIFYICONDATAW,
};
use windows_sys::Win32::UI::WindowsAndMessaging::*;

use crate::clipimg;
use crate::failed::{Failed, FailedStore, Origins};
use crate::queue::Store;

const WM_APP_REFRESH: u32 = WM_APP + 10;
/// 投屏帧到了：只重绘画面，不重算列表
const WM_APP_MIRROR: u32 = WM_APP + 11;
const WM_TRAY: u32 = WM_APP + 1;
const TIMER_TICK: usize = 1;
/// 复制/发送后的浮动提示，1.2 秒后自动消失
const TIMER_HINT: usize = 2;
/// 投屏拖动中的位置采样/保活节拍（25ms ≈ 40Hz）
const TIMER_MIRROR_DRAG: usize = 3;
/// 诊断计数：PC 发出的键鼠事件总数 / 实际贴到窗口的投屏帧数（每 3s 随日志输出差值）
pub static INPUT_SENT: AtomicU64 = AtomicU64::new(0);
pub static UI_BLITS: AtomicU64 = AtomicU64::new(0);
/// 最早一条「已发出但还没等到下一帧」的输入事件时间戳（epoch ms，0=无）；解码线程据此统计输入→画面延迟
pub static PENDING_INPUT_AT: AtomicU64 = AtomicU64::new(0);

const CMD_OPEN: usize = 2001;
const CMD_AUTOSTART: usize = 2003;
const CMD_QUIT: usize = 2004;

const CLASS_NAME: &str = "ClipBridgeWnd";

/// 构建戳：CI 会注入 `20261202-1733-<sha7>`，本地 `cargo build` 就只有 "dev"。
/// 用途只有一个——一眼看出手头这个 exe 是不是最新构建，省得「改了却不生效」白查半天。
pub const BUILD_STAMP: &str = match option_env!("CLIPBRIDGE_BUILD") {
    Some(s) => s,
    None => "dev",
};
const TRAY_UID: u32 = 1;
const HOTKEY_ID: i32 = 1;

// 版面：标题 0..56，两块热区 78..150，发送目标行 152..176，搜索框 188..218，列表标题 234..256，条目从这里开始
const LIST_TOP: i32 = 264;
const PEER_TOP: i32 = 152;
const PEER_H: i32 = 24;
const SEARCH_TOP: i32 = 188;
const SEARCH_H: i32 = 30;
const IDC_SEARCH: usize = 1001;
/// 搜索框空着时的占位提示（自绘：没开 comctl32 v6，EM_SETCUEBANNER 不生效）
const SEARCH_PLACEHOLDER: &str = "搜索历史记录（正文 / 文件名）";
/// 搜索框 EDIT 子控件原来的窗口过程（子类化用）
static EDIT_ORIG_PROC: AtomicIsize = AtomicIsize::new(0);
const ROW_H: i32 = 46;
const ROW_GAP: i32 = 6;
const ROW_STRIDE: i32 = ROW_H + ROW_GAP;

// 和手机端「一条通道」同一套色板；COLORREF 是 0x00BBGGRR，别写反
const C_BG: u32 = 0x0015_0E07; // #070E15
const C_PANEL: u32 = 0x001C_140B; // #0B141C
const C_INK: u32 = 0x00F2_EBE4; // #E4EBF2
const C_DIM: u32 = 0x00B3_A496; // #96A4B3
const C_FAINT: u32 = 0x0066_5B52; // #525B66
const C_TEAL: u32 = 0x00C0_D37B; // #7BD3C0
const C_AMBER: u32 = 0x005B_B9F5; // #F5B95B
const C_BORDER: u32 = 0x0032_2318; // #182332
/// 弹窗正文区的「下沉」底色：比面板暗一档，和列表里的卡片区分开
const C_SUNK: u32 = 0x0012_0A06; // #060A12

// 两块热区各自的底色，靠色相区分，不再用一条分隔线硬切
const C_ROW_HOVER: u32 = 0x00281D12; // #121D28
/// 选中的行：比悬浮再亮一档，靠「底色 + 满色边框」表示选中
const C_ROW_SEL: u32 = 0x00342A19; // #192A34

// 列表行按方向上色，口径与手机端时间线完全一致：
//   发 = 琥珀 #F5B95B，收 = 青 #7BD3C0
// 之前用「蓝 vs 青」，两个色相太近，扫一眼分不出来；手机端用的就是琥珀/青，蓝色不再参与方向语义。
// 静默时走 *_DIM（暗一档，1px 边框不刺眼），悬浮时才提亮到满色。
const C_SEND: u32 = 0x005B_B9F5; // #F5B95B 琥珀
const C_SEND_DIM: u32 = 0x0033_668A; // #8A6633 暗琥珀
const C_RECV: u32 = 0x00C0_D37B; // #7BD3C0 青
const C_RECV_DIM: u32 = 0x006B_7644; // #44766B 暗青
/// 发送失败：偏红，和发/收的琥珀/青明确区分开
const C_FAIL: u32 = 0x007A_7AFF; // #FF7A7A
const C_FAIL_DIM: u32 = 0x0044_448A; // #8A4444

/// 窗口与控件共用的画刷/字体（进程生命周期内复用）。
static BG_BRUSH: std::sync::OnceLock<isize> = std::sync::OnceLock::new();
static UI_FONT: std::sync::OnceLock<isize> = std::sync::OnceLock::new();
static TITLE_FONT: std::sync::OnceLock<isize> = std::sync::OnceLock::new();
static SMALL_FONT: std::sync::OnceLock<isize> = std::sync::OnceLock::new();

fn bg_brush() -> HBRUSH {
    let raw = *BG_BRUSH.get_or_init(|| unsafe { CreateSolidBrush(C_BG) as isize });
    raw as *mut core::ffi::c_void
}

/// 搜索框 EDIT 控件的底色画刷（WM_CTLCOLOREDIT 里返回）
static PANEL_BRUSH: std::sync::OnceLock<isize> = std::sync::OnceLock::new();
fn panel_brush() -> HBRUSH {
    let raw = *PANEL_BRUSH.get_or_init(|| unsafe { CreateSolidBrush(C_PANEL) as isize });
    raw as *mut core::ffi::c_void
}

unsafe fn font_of(px: i32, weight: i32) -> WPARAM {
    let face = wide("Microsoft YaHei UI");
    CreateFontW(
        px,
        0,
        0,
        0,
        weight,
        0,
        0,
        0,
        1u32,
        0,
        0,
        0,
        0u32,
        face.as_ptr(),
    ) as isize as WPARAM
}

unsafe fn ui_font() -> WPARAM {
    *UI_FONT.get_or_init(|| font_of(16, 400) as isize) as WPARAM
}

unsafe fn title_font() -> WPARAM {
    *TITLE_FONT.get_or_init(|| font_of(26, 600) as isize) as WPARAM
}

unsafe fn small_font() -> WPARAM {
    *SMALL_FONT.get_or_init(|| font_of(14, 400) as isize) as WPARAM
}

#[link(name = "dwmapi")]
extern "system" {
    fn DwmSetWindowAttribute(hwnd: HWND, attr: u32, pv: *const core::ffi::c_void, cb: u32) -> i32;
}

pub struct HistoryItem {
    pub seq: u64,
    pub text: String,
    pub mtime: u64,
    /// 收进来的条目记着发件设备名；电脑自己发出去的是 None
    pub from: Option<String>,
}

/// 一条连接当前的链路状态，给标题栏那枚徽标用。
#[derive(Clone, Copy, Default)]
pub struct LinkInfo {
    pub connected: bool,
    /// 只有一台时才有意义：true = 打洞成功走 IP 直连；false = 走 relay
    pub direct: bool,
    /// 单台是它自己的延迟；多台时取最慢的那台（徽标只报汇总，具体每台的延迟在「发给」胶囊上）
    pub rtt_ms: u64,
    /// 在线设备台数
    pub peers: usize,
    /// 其中走直连的台数
    pub direct_n: usize,
}

/// 列表里的一行：文本 / 文件 / 剪贴板图片。
pub enum RowKind {
    Text { seq: u64, text: String },
    File { path: PathBuf },
    Image { path: PathBuf },
    /// 发送失败的文件：点开是失败详情面板（重新发送 / 打开位置 / 忽略）
    Failed { id: u64 },
}

pub struct Row {
    /// 稳定身份：`t<seq>` / `f<路径>` / `i<路径>`。列表每 2 秒重排，选中状态按它记才不会串行
    pub key: String,
    pub kind: RowKind,
    pub mtime: u64,
    /// true = 电脑发出去的，false = 手机发过来的；决定行边框配色
    pub outgoing: bool,
    /// 预渲染的一行主文案
    pub title: String,
    /// 右侧元信息（大小 / 时间）
    pub meta: String,
}

/// 一台连上来的手机：id 是 EndpointId，name 来自它的 HELLO（还没收到名字时为空）。
#[derive(Clone, Default)]
pub struct PeerSlot {
    pub id: String,
    pub name: String,
    /// 这台现在走没走直连；胶囊上顺带把延迟写出来，多台时才知道「这个 586 ms 是谁的」
    pub direct: bool,
    pub rtt_ms: u64,
}

pub struct App {
    pub store: Arc<Store>,
    items: Mutex<Vec<HistoryItem>>,
    rows: Mutex<Vec<Row>>,
    link: Mutex<LinkInfo>,
    /// 连着的所有手机（网络线程每 2 秒同步一次）
    peers: Mutex<Vec<PeerSlot>>,
    /// 连过的 EndpointId → 名字（名字可能比连接晚到，先记着）
    peer_names: Mutex<std::collections::HashMap<String, String>>,
    /// 只发给这一台；None = 广播给全部
    target: Mutex<Option<String>>,
    /// 每条条目发出去那一刻到底给了谁（Row::key → 标签）。写死在这里，
    /// 之后再点「发给」行也**不会**改写历史条目的副标题。
    delivered: Mutex<std::collections::HashMap<String, String>>,
    /// 上面那份投递记录落盘的位置，重启后历史条目还认得自己当初发给谁
    delivered_path: PathBuf,
    /// 列表里选中的行（存 Row::key）。Ctrl+点追加/取消，Shift+点从锚点连选，Delete 一次性删掉
    selected: Mutex<std::collections::HashSet<String>>,
    /// Shift 连选的起点（行号，-1 = 还没点过任何行）
    anchor: AtomicIsize,
    /// 删掉的东西不直接抹掉，挪到这儿还能捞回来
    trash: PathBuf,
    inbox: PathBuf,
    outbox: PathBuf,
    /// 剪贴板图片落地目录（`in_`/`out_` 前缀区分收发的方向）
    images: PathBuf,
    /// 列表缩略图缓存：路径 → (mtime, 位图)
    thumbs: Mutex<std::collections::HashMap<PathBuf, (u64, clipimg::Thumb)>>,
    sender: Mutex<Option<UnboundedSender<Outgoing>>>,
    msg_hwnd: AtomicIsize,
    hist_hwnd: AtomicIsize,
    /// 0 = 条目页，1 = 日志页（同一个窗口里翻页，不再单开窗口）
    page: AtomicIsize,
    scroll: AtomicIsize,
    hover: AtomicIsize,
    /// 鼠标是否停在顶部那张发送卡片上：0 否、1 是
    zone_hover: AtomicIsize,
    /// 底部浮动提示，1.2 秒后清掉
    hint: Mutex<Option<String>>,
    /// 多行文本的详情弹窗：Some(完整文本)。单行点一下还是直接复制，不弹。
    detail: Mutex<Option<String>>,
    /// 详情弹窗的正文滚动量（负值向上）
    detail_scroll: AtomicIsize,
    /// 正文最大滚动量：绘制时按真实文字高度算出来，滚轮据此夹取
    detail_max: AtomicIsize,
    /// 图片预览：点图片（或图片类型的文件）进来的大图面板
    preview: Mutex<Option<Preview>>,
    /// 发送失败记录（落盘 failed.json）
    failed: FailedStore,
    /// outbox 副本名 → 原始路径
    origins: Origins,
    /// 失败详情面板：Some(id)
    fail: Mutex<Option<u64>>,
    /// 失败面板上一帧的几何（内容自适应高度，点击命中要跟它一致）
    fail_box: Mutex<Option<RECT>>,
    /// 本机 EndpointId：窗口里能看、能一键复制，手机端配对要用它
    self_id: Mutex<String>,
    /// 鼠标是否停在那枚「本机 ID」胶囊上
    id_hover: AtomicIsize,
    /// 历史记录搜索框里的关键字（空 = 不筛选）
    search: Mutex<String>,
    /// 搜索框 EDIT 子窗口句柄
    search_hwnd: AtomicIsize,
    /// 投屏状态：0 空闲、1 已请求等手机授权、2 投屏中
    mirror_state: AtomicIsize,
    /// 最近一帧投屏画面（BGRA 自上而下，DIB 原生序），由网络线程写入
    mirror_frame: Mutex<Option<MirrorFrame>>,
    /// 解码后的 DIB 缓存：(版本号, 位图)，只在 UI 线程用
    mirror_dib: Mutex<Option<(u64, clipimg::Thumb)>>,
    /// 左键按在投屏画面上：上一次已发送的光标位置 + 发送时刻（按下开始、松手清空）
    mirror_down: Mutex<Option<MirrorDrag>>,
    /// 右键按下的位置与时刻：短按=返回键，按住 ≥450ms=长按（手机端 600ms 长按）
    mirror_rdown: Mutex<Option<(POINT, Instant)>>,
    /// 投屏帧版本号（每来一帧 +1，DIB 缓存据此重建）
    mirror_ver: std::sync::atomic::AtomicU64,
    /// 是否让手机进入伪熄屏（黑幕）: 0 否 1 是
    mirror_blackout: AtomicIsize,
    /// 黑屏时的自动亮度补偿增益（平滑值，避免帧间闪烁）
    mirror_gain: Mutex<f32>,
    /// 原始投屏画面尺寸（START 协商尺寸），决定显示区域的宽高比
    mirror_src: Mutex<(u32, u32)>,
    /// UI 侧当前投屏画面区像素尺寸：解码线程按它把帧缩放到正好显示大小，UI 直接 1:1 BitBlt
    mirror_target_w: std::sync::atomic::AtomicU32,
    mirror_target_h: std::sync::atomic::AtomicU32,
    /// 是否已有一条待处理的投屏重绘消息（合并帧通知，避免消息队列被刷爆导致鼠标键盘无响应）
    mirror_notify_pending: std::sync::atomic::AtomicBool,
    /// 滚轮累计量（以「档」为单位，1 档 = 120）：精确触控板的小增量先攒够再发
    wheel_acc: Mutex<f64>,
    /// 进入投屏页前的窗口矩形 + 是否最大化（离开投屏页时恢复原大小）
    saved_win: Mutex<Option<(RECT, bool)>>,
    /// 新投屏流开始（手机屏幕尺寸已知）：等 UI 线程把窗口调成手机屏幕比例
    mirror_fit_pending: std::sync::atomic::AtomicBool,
}

/// 一帧手机投屏：解码后的 BGRA 像素（w×h×4，自上而下，DIB 原生字节序）。
pub struct MirrorFrame {
    pub w: u32,
    pub h: u32,
    pub pixels: Vec<u8>,
}

/// 投屏拖动状态：按下起点、最近一次发给手机的坐标 + 时间（保活用）。
struct MirrorDrag {
    /// 按下时的坐标：前 120ms 内位移 <5px 的抖动当作「按住不动」（长按），不当拖动发出去
    origin: POINT,
    down_at: Instant,
    sent: POINT,
    at: Instant,
}

/// 预览中的图：已经缩到长边 ≤1600 的位图 + 原始尺寸，面板里再按窗口大小贴合。
pub struct Preview {
    path: PathBuf,
    name: String,
    src_w: u32,
    src_h: u32,
    bmp: clipimg::Thumb,
}

/// 交给网络线程的一份待发内容：文本走 store 排队，图片直接带着 PNG 字节走。
pub enum Outgoing {
    Text(String),
    Image(Vec<u8>),
    /// 请求手机开始投屏
    MirrorReq,
    /// 通知手机停止投屏
    MirrorStop,
    /// 电脑键鼠事件（JSON）发给手机
    Input(String),
    /// 切换手机伪熄屏（黑幕）
    Blackout(bool),
}

impl App {
    pub fn new(store: Arc<Store>, dir: &Path) -> Self {
        let items = store
            .all()
            .unwrap_or_default()
            .into_iter()
            .map(|(seq, text, mtime)| HistoryItem {
                seq,
                text,
                mtime,
                from: store.incoming_from(seq),
            })
            .collect();
        Self {
            store,
            items: Mutex::new(items),
            rows: Mutex::new(Vec::new()),
            link: Mutex::new(LinkInfo::default()),
            peers: Mutex::new(Vec::new()),
            peer_names: Mutex::new(std::collections::HashMap::new()),
            target: Mutex::new(None),
            delivered: Mutex::new(load_delivered(&dir.join("delivered.tsv"))),
            delivered_path: dir.join("delivered.tsv"),
            selected: Mutex::new(std::collections::HashSet::new()),
            anchor: AtomicIsize::new(-1),
            trash: dir.join("trash"),
            inbox: dir.join("inbox"),
            outbox: dir.join("outbox"),
            images: dir.join("images"),
            thumbs: Mutex::new(std::collections::HashMap::new()),
            sender: Mutex::new(None),
            msg_hwnd: AtomicIsize::new(0),
            hist_hwnd: AtomicIsize::new(0),
            page: AtomicIsize::new(0),
            scroll: AtomicIsize::new(0),
            hover: AtomicIsize::new(-1),
            zone_hover: AtomicIsize::new(0),
            hint: Mutex::new(None),
            detail: Mutex::new(None),
            detail_scroll: AtomicIsize::new(0),
            detail_max: AtomicIsize::new(0),
            preview: Mutex::new(None),
            failed: FailedStore::open(dir),
            origins: Origins::open(dir),
            fail: Mutex::new(None),
            fail_box: Mutex::new(None),
            self_id: Mutex::new(String::new()),
            id_hover: AtomicIsize::new(0),
            search: Mutex::new(String::new()),
            search_hwnd: AtomicIsize::new(0),
            mirror_state: AtomicIsize::new(0),
            mirror_frame: Mutex::new(None),
            mirror_dib: Mutex::new(None),
            mirror_down: Mutex::new(None),
            mirror_rdown: Mutex::new(None),
            mirror_ver: std::sync::atomic::AtomicU64::new(0),
            mirror_blackout: AtomicIsize::new(0),
            mirror_gain: Mutex::new(1.0),
            mirror_src: Mutex::new((0, 0)),
            mirror_target_w: std::sync::atomic::AtomicU32::new(0),
            mirror_target_h: std::sync::atomic::AtomicU32::new(0),
            mirror_notify_pending: std::sync::atomic::AtomicBool::new(false),
            wheel_acc: Mutex::new(0.0),
            saved_win: Mutex::new(None),
            mirror_fit_pending: std::sync::atomic::AtomicBool::new(false),
        }
    }

    /// 打开文本详情；列表里多行文本不再「一点就把几屏字塞进剪贴板」。
    pub fn open_detail(&self, text: &str) {
        self.detail_scroll.store(0, Ordering::Relaxed);
        self.detail_max.store(0, Ordering::Relaxed);
        *self.detail.lock().unwrap() = Some(text.to_string());
    }

    /// 打开图片预览。解码失败只给提示，不弹空面板。
    pub fn open_preview(&self, path: &Path) -> bool {
        let name = path
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_else(|| "图片".to_string());
        let Some((bmp, src_w, src_h)) = (unsafe { clipimg::make_fit(path, 1600) }) else {
            self.set_hint("这张图打不开（格式不认识或文件坏了）");
            return false;
        };
        if let Some(old) = self.preview.lock().unwrap().replace(Preview {
            path: path.to_path_buf(),
            name,
            src_w,
            src_h,
            bmp,
        }) {
            unsafe { old.bmp.destroy() };
        }
        true
    }

    fn close_preview(&self) -> bool {
        let taken = self.preview.lock().unwrap().take();
        if let Some(p) = taken {
            unsafe { p.bmp.destroy() };
            true
        } else {
            false
        }
    }

    fn preview_open(&self) -> bool {
        self.preview.lock().unwrap().is_some()
    }

    /// 记一次发送失败。`outbox_path` 是 outbox 里那份副本，原始路径从 origins 里还原。
    pub fn record_fail(&self, outbox_path: &Path, reason: &str, peer: &str) {
        let Some(name) = outbox_path
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
        else {
            return;
        };
        let orig = self
            .origins
            .get(&name)
            .unwrap_or_else(|| outbox_path.to_path_buf());
        let size = std::fs::metadata(outbox_path).map(|m| m.len()).unwrap_or(0);
        // 原因只留一行短句：`{err:#}` 常常是好几句叠一起，面板里塞不下
        let short: String = reason
            .lines()
            .next()
            .unwrap_or("")
            .trim()
            .chars()
            .take(120)
            .collect();
        self.failed.record(&orig, &name, size, &short, peer);
        self.refresh();
    }

    /// 发成功了：清掉同名的失败记录。
    pub fn clear_fail(&self, name: &str) {
        self.failed.remove_by_name(name);
        self.origins.forget(name);
    }

    pub fn fail_list(&self) -> Vec<Failed> {
        self.failed.list()
    }

    pub fn fail_of(&self, id: u64) -> Option<Failed> {
        self.failed.get(id)
    }

    /// 重新发送：副本还在 outbox 就直接交给监视器重试，副本没了就从原始文件重新排队。
    /// 返回给用户看的一句话。
    pub fn retry_fail(&self, id: u64) -> String {
        let Some(f) = self.failed.get(id) else {
            return "这条记录已经不在了".to_string();
        };
        let copy = self.outbox.join(&f.name);
        if copy.is_file() {
            // 文件还在队列里：监视器每 2 秒就会重试一轮，这里不清记录——
            // 真发成功了 watch_outbox 会自己把这条抹掉，发不出去就还留着
            return format!("正在重试 · {}", f.name);
        }
        let orig = Path::new(&f.path);
        if !orig.is_file() {
            return format!("原始文件不在了：{}", f.path);
        }
        match self.queue_file(orig) {
            Ok(_) => {
                self.failed.remove(id);
                format!("已重新排队 · {}", f.name)
            }
            Err(err) => format!("重新排队失败：{err}"),
        }
    }

    /// 用户点「忽略」：只在列表里消失，文件本身不动。
    pub fn dismiss_fail(&self, id: u64) {
        self.failed.remove(id);
    }

    pub fn open_fail(&self, id: u64) {
        *self.fail.lock().unwrap() = Some(id);
    }

    pub fn close_fail(&self) -> bool {
        self.fail.lock().unwrap().take().is_some()
    }

    fn fail_open(&self) -> bool {
        self.fail.lock().unwrap().is_some()
    }

    pub fn close_detail(&self) {
        *self.detail.lock().unwrap() = None;
    }

    fn detail_text(&self) -> Option<String> {
        self.detail.lock().unwrap().clone()
    }

    /// 网络线程建好端点后把本机 ID 交进来（标题行那枚胶囊是唯一的展示入口）。
    pub fn set_self_id(&self, id: String) {
        *self.self_id.lock().unwrap() = id;
    }

    pub fn self_id(&self) -> String {
        self.self_id.lock().unwrap().clone()
    }

    /// 网络线程把"发一段文本"的通道交进来（手动粘贴走这里）。
    pub fn set_sender(&self, tx: UnboundedSender<Outgoing>) {
        *self.sender.lock().unwrap() = Some(tx);
    }

    pub fn send_text(&self, text: String) -> bool {
        match self.sender.lock().unwrap().as_ref() {
            Some(tx) => tx.send(Outgoing::Text(text)).is_ok(),
            None => false,
        }
    }

    /// 发一张已编码好的 PNG。图片不写 store（文本库只存字），只在 images 目录留一份可回看。
    pub fn send_image(&self, png: Vec<u8>, w: u32, h: u32) -> bool {
        if let Some(path) = self.save_image(&png, w, h, true) {
            // 图片按文件名记投递对象（路径会随归档搬家，名字不会）
            if let Some(name) = path.file_name().map(|s| s.to_string_lossy().to_string()) {
                let label = self.current_target_label();
                self.note_delivered(&format!("fname:{name}"), &label);
            }
        }
        match self.sender.lock().unwrap().as_ref() {
            Some(tx) => tx.send(Outgoing::Image(png)).is_ok(),
            None => false,
        }
    }

    /// 落盘一张图片：文件名里带方向和尺寸，列表就不必每次解码 PNG 才知道多大。
    /// `outgoing` = 电脑发出去的（`out_` 前缀），否则是手机发来的（`in_`）。
    pub fn save_image(&self, png: &[u8], w: u32, h: u32, outgoing: bool) -> Option<PathBuf> {
        let _ = std::fs::create_dir_all(&self.images);
        let ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .ok()?
            .as_millis();
        let name = format!(
            "{}_{ms:013}_{w}x{h}.png",
            if outgoing { "out" } else { "in" }
        );
        let path = self.images.join(name);
        std::fs::write(&path, png).ok()?;
        self.refresh();
        Some(path)
    }

    /// 列表缩略图：按路径缓存，文件变了（mtime 不同）就重建。
    pub fn thumb(&self, path: &Path, mtime: u64) -> Option<Arc<clipimg::Thumb>> {
        {
            let cache = self.thumbs.lock().unwrap();
            if let Some((m, t)) = cache.get(path) {
                if *m == mtime {
                    return Some(Arc::new(clipimg::Thumb {
                        hbmp: t.hbmp,
                        dc: t.dc,
                        w: t.w,
                        h: t.h,
                        bits: t.bits,
                    }));
                }
            }
        }
        let thumb = unsafe { clipimg::make_thumb(path, 34) }?;
        let mut cache = self.thumbs.lock().unwrap();
        // 缓存别无限长：超过 120 张就整体丢掉重建（列表本身也只留 200 行）
        if cache.len() > 120 {
            for (_, (_, t)) in cache.drain() {
                unsafe { t.destroy() };
            }
        }
        let boxed = Arc::new(thumb);
        cache.insert(
            path.to_path_buf(),
            (
                mtime,
                clipimg::Thumb {
                    hbmp: boxed.hbmp,
                    dc: boxed.dc,
                    w: boxed.w,
                    h: boxed.h,
                    bits: boxed.bits,
                },
            ),
        );
        Some(boxed)
    }

    pub fn set_link(&self, info: LinkInfo) {
        let mut cur = self.link.lock().unwrap();
        // 连接状态变了才重绘，免得每秒都刷一次整个窗口
        let changed = cur.connected != info.connected
            || cur.direct != info.direct
            || cur.rtt_ms / 50 != info.rtt_ms / 50;
        *cur = info;
        drop(cur);
        if changed {
            self.refresh();
        }
    }

    /// 手机连上来时报上自己的名字。按 EndpointId 记，多台手机互不覆盖。
    pub fn learn_peer_name(&self, id: &str, name: &str) {
        let name = name.trim();
        if id.is_empty() || name.is_empty() {
            return;
        }
        let changed = {
            let mut names = self.peer_names.lock().unwrap();
            names.insert(id.to_string(), name.to_string()).as_deref() != Some(name)
        };
        if changed {
            self.sync_peer_names();
            self.refresh();
        }
    }

    /// 网络线程每 2 秒把「当前连着的手机」同步过来（顺序按 id，稳定不乱跳）。
    pub fn set_peers(&self, mut list: Vec<PeerSlot>) {
        list.sort_by(|a, b| a.id.cmp(&b.id));
        let changed = {
            let mut cur = self.peers.lock().unwrap();
            let same = cur.len() == list.len()
                && cur.iter().zip(list.iter()).all(|(a, b)| {
                    a.id == b.id
                        && a.name == b.name
                        && a.direct == b.direct
                        // 延迟抖几个 ms 不值得整窗重绘，按 20ms 一档比
                        && a.rtt_ms / 20 == b.rtt_ms / 20
                });
            if same {
                false
            } else {
                *cur = list;
                true
            }
        };
        if changed {
            // 选中的那台断开了就退回「全部」，否则界面显示发了却没人收
            let mut target = self.target.lock().unwrap();
            if let Some(t) = target.as_ref() {
                let alive = self.peers.lock().unwrap().iter().any(|p| &p.id == t);
                if !alive {
                    *target = None;
                }
            }
            drop(target);
            self.refresh();
        }
    }

    fn sync_peer_names(&self) {
        let names = self.peer_names.lock().unwrap().clone();
        let mut peers = self.peers.lock().unwrap();
        for p in peers.iter_mut() {
            if p.name.is_empty() {
                if let Some(n) = names.get(&p.id) {
                    p.name = n.clone();
                }
            }
        }
    }

    pub fn peer_slots(&self) -> Vec<PeerSlot> {
        self.sync_peer_names();
        self.peers.lock().unwrap().clone()
    }

    /// 当前发送目标：None = 全部在线设备。
    pub fn target_peer(&self) -> Option<String> {
        self.target.lock().unwrap().clone()
    }

    /// 点选目标设备（None = 全部）。
    pub fn set_target(&self, id: Option<String>) {
        let mut t = self.target.lock().unwrap();
        if *t == id {
            return;
        }
        *t = id;
        drop(t);
        // 只重绘「发给」那一行和标题，历史条目的副标题是发出去那一刻定下的，不受影响
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed);
        if hwnd != 0 {
            unsafe { PostMessageW(hwnd as HWND, WM_APP_REFRESH, 0, 0) };
        }
    }

    /// 记下某条条目真正发给了谁（网络线程在投递前调用）。写一次就不再改动。
    pub fn note_delivered(&self, key: &str, label: &str) {
        let mut map = self.delivered.lock().unwrap();
        if map.get(key).map(|s| s.as_str()) == Some(label) {
            return;
        }
        map.insert(key.to_string(), label.to_string());
        save_delivered(&self.delivered_path, &map);
        drop(map);
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed);
        if hwnd != 0 {
            unsafe { PostMessageW(hwnd as HWND, WM_APP_REFRESH, 0, 0) };
        }
    }

    /// 这条条目当初发给了谁；没记录（老数据 / 没连上）就返回 None。
    pub fn delivered_of(&self, key: &str) -> Option<String> {
        self.delivered.lock().unwrap().get(key).cloned()
    }

    /// 当前选择下「发给谁」的文字，网络线程发送前拿它写进投递记录。
    pub fn current_target_label(&self) -> String {
        self.peer_label()
    }

    /// 列表行与副标题用的对端标签：选了单台就是它的名字，否则「全部设备」。
    fn peer_label(&self) -> String {
        let peers = self.peer_slots();
        let target = self.target_peer();
        let pick = |p: &PeerSlot| -> String {
            if p.name.is_empty() {
                format!("手机 · {}…", &p.id[..8.min(p.id.len())])
            } else {
                p.name.clone()
            }
        };
        if let Some(t) = target.as_ref() {
            if let Some(p) = peers.iter().find(|p| &p.id == t) {
                return pick(p);
            }
        }
        match peers.len() {
            0 => "手机".to_string(),
            1 => pick(&peers[0]),
            n => format!("全部设备（{n} 台）"),
        }
    }

    /// 收到的条目用：广播模式下没法知道具体是哪台发的，就写「手机」。
    fn peer_label_in(&self) -> String {
        let peers = self.peer_slots();
        if let Some(t) = self.target_peer() {
            if let Some(p) = peers.iter().find(|p| p.id == t) {
                return if p.name.is_empty() {
                    format!("手机 · {}…", &p.id[..8.min(p.id.len())])
                } else {
                    p.name.clone()
                };
            }
        }
        match peers.len() {
            0 => "手机".to_string(),
            1 => {
                let p = &peers[0];
                if p.name.is_empty() {
                    format!("手机 · {}…", &p.id[..8.min(p.id.len())])
                } else {
                    p.name.clone()
                }
            }
            _ => "手机".to_string(),
        }
    }

    /// EndpointId → 给人看的设备名（名字还没到时退回短 id）。
    pub fn peer_display(&self, id: &str) -> String {
        let names = self.peer_names.lock().unwrap();
        match names.get(id) {
            Some(n) if !n.trim().is_empty() => n.clone(),
            _ => format!("手机 · {}…", &id[..8.min(id.len())]),
        }
    }

    /// 新条目：进内存 + 刷新窗口（网络线程调用）。
    pub fn add(&self, seq: u64, text: &str) {
        self.add_item(seq, text, None);
    }

    /// 手机发过来的条目：记下发件设备，列表里显示「来自 xxx」。
    pub fn add_in(&self, seq: u64, text: &str, from: &str) {
        self.add_item(seq, text, Some(from.to_string()));
    }

    fn add_item(&self, seq: u64, text: &str, from: Option<String>) {
        let mtime = crate::queue::now_secs();
        self.items.lock().unwrap().insert(
            0,
            HistoryItem {
                seq,
                text: text.to_string(),
                mtime,
                from,
            },
        );
        self.refresh();
    }

    pub fn refresh(&self) {
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed);
        if hwnd != 0 {
            unsafe { PostMessageW(hwnd as HWND, WM_APP_REFRESH, 0, 0) };
        }
    }

    /// 这一行选没选中。
    pub fn is_selected(&self, key: &str) -> bool {
        self.selected.lock().unwrap().contains(key)
    }

    pub fn selection_len(&self) -> usize {
        self.selected.lock().unwrap().len()
    }

    /// 删除时文件被挪去的地方，提示里要写给用户看。
    pub fn trash_dir(&self) -> &Path {
        &self.trash
    }

    /// Ctrl+点：把这行加进选中或移出去。
    pub fn toggle_selected(&self, key: &str) {
        {
            let mut set = self.selected.lock().unwrap();
            if !set.remove(key) {
                set.insert(key.to_string());
            }
        }
        self.refresh();
    }

    /// Ctrl+A：当前列表全选。
    pub fn select_all_rows(&self) {        {
            let rows = self.rows.lock().unwrap();
            let mut set = self.selected.lock().unwrap();
            set.clear();
            for r in rows.iter() {
                set.insert(r.key.clone());
            }
        }
        self.refresh();
    }

    /// 点空白处 / Esc：清空选中。返回是否真的清掉了东西。
    pub fn clear_selection(&self) -> bool {
        let had = {
            let mut set = self.selected.lock().unwrap();
            let had = !set.is_empty();
            set.clear();
            had
        };
        if had {
            self.refresh();
        }
        had
    }

    /// Shift 连选的锚点：Ctrl+点 / 普通点都会把它挪到当前行。
    pub fn set_anchor(&self, idx: isize) {
        self.anchor.store(idx, Ordering::Relaxed);
    }

    pub fn anchor(&self) -> isize {
        self.anchor.load(Ordering::Relaxed)
    }

    /// Shift+点：把锚点到这一行之间的所有条目选中（替换原有选中）。
    pub fn select_range(&self, from: isize, to: isize) {
        let (lo, hi) = if from <= to { (from, to) } else { (to, from) };
        let keys: Vec<String> = {
            let rows = self.rows.lock().unwrap();
            rows.iter()
                .enumerate()
                .filter(|(i, _)| (*i as isize) >= lo && (*i as isize) <= hi)
                .map(|(_, r)| r.key.clone())
                .collect()
        };
        {
            let mut set = self.selected.lock().unwrap();
            set.clear();
            for k in keys {
                set.insert(k);
            }
        }
        self.refresh();
    }

    /// 删除选中的条目，返回删掉的条数。
    ///
    /// 文本从 store 里摘掉（本来就是我们自己的历史库）；文件和图片不直接删盘，
    /// 挪到 `<数据目录>\trash` 下，误删了还能拖回来。
    pub fn delete_selected(&self) -> usize {
        let keys: std::collections::HashSet<String> =
            std::mem::take(&mut *self.selected.lock().unwrap());
        if keys.is_empty() {
            return 0;
        }
        let mut n = 0usize;
        {
            let rows = self.rows.lock().unwrap();
            for row in rows.iter() {
                if !keys.contains(&row.key) {
                    continue;
                }
                match &row.kind {
                    RowKind::Text { seq, .. } => {
                        // 文本也走回收站：直接 store.remove 就再也找不回来了
                        let p = self.store.item_path(*seq);
                        if self.move_to_trash(&p) {
                            n += 1;
                        }
                    }
                    RowKind::File { path } => {
                        if self.move_to_trash(path) {
                            n += 1;
                        }
                    }
                    RowKind::Image { path } => {
                        if self.move_to_trash(path) {
                            n += 1;
                            self.thumbs.lock().unwrap().remove(path);
                        }
                    }
                    // 失败记录是一行日志，不是文件：Delete 等于「忽略这条」
                    RowKind::Failed { id } => {
                        self.dismiss_fail(*id);
                        n += 1;
                    }
                }
            }
        }
        // store 变了，内存里的文本列表跟着重建，窗口下一帧就是删干净的样子
        if let Ok(all) = self.store.all() {
            *self.items.lock().unwrap() = all
                .into_iter()
                .map(|(seq, text, mtime)| HistoryItem {
                    seq,
                    text,
                    mtime,
                    from: self.store.incoming_from(seq),
                })
                .collect();
        }
        self.refresh();
        n
    }

    /// 挪进 `trash/`，重名就加时间戳，避免覆盖之前删的同名文件。
    fn move_to_trash(&self, path: &Path) -> bool {
        let _ = std::fs::create_dir_all(&self.trash);
        let name = path
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_default();
        let mut dst = self.trash.join(&name);
        if dst.exists() {
            let stamp = crate::queue::now_secs();
            let (stem, ext) = match name.rsplit_once('.') {
                Some((s, e)) if !s.is_empty() => (s.to_string(), format!(".{e}")),
                _ => (name.clone(), String::new()),
            };
            dst = self.trash.join(format!("{stem}-{stamp}{ext}"));
        }
        std::fs::rename(path, &dst).is_ok()
    }

    // ---- 投屏 / 远程控制 ----

    pub fn mirror_state(&self) -> isize {
        self.mirror_state.load(Ordering::Relaxed)
    }

    pub fn mirror_dims(&self) -> Option<(u32, u32)> {
        let (w, h) = *self.mirror_src.lock().unwrap();
        if w > 0 && h > 0 { Some((w, h)) } else { None }
    }

    /// UI 线程告诉解码线程：投屏画面区当前显示多大，后续帧直接缩放到这个尺寸。
    pub fn set_mirror_target(&self, w: u32, h: u32) {
        self.mirror_target_w.store(w, Ordering::Relaxed);
        self.mirror_target_h.store(h, Ordering::Relaxed);
    }

    pub fn mirror_target_size(&self) -> (u32, u32) {
        (
            self.mirror_target_w.load(Ordering::Relaxed),
            self.mirror_target_h.load(Ordering::Relaxed),
        )
    }

    /// 请求手机开始投屏（发送通道不在或手机没连时返回 false）。
    pub fn mirror_request(&self) -> bool {
        let tx = self.sender.lock().unwrap().clone();
        match tx {
            Some(tx) if tx.send(Outgoing::MirrorReq).is_ok() => {
                self.mirror_state.store(1, Ordering::Relaxed);
                self.set_hint("已请手机授权投屏，请在手机通知栏点「电脑请求…」并允许录屏");
                true
            }
            _ => {
                self.set_hint("手机还没连上，连上后再点投屏");
                false
            }
        }
    }

    /// 停止投屏（同时通知手机）；本地立刻回到空闲。
    pub fn mirror_stop(&self) {
        let tx = self.sender.lock().unwrap().clone();
        if let Some(tx) = tx {
            if self.mirror_blackout.load(Ordering::Relaxed) != 0 {
                let _ = tx.send(Outgoing::Blackout(false));
            }
            let _ = tx.send(Outgoing::MirrorStop);
        }
        self.mirror_blackout.store(0, Ordering::Relaxed);
        self.mirror_state.store(0, Ordering::Relaxed);
        self.clear_mirror_frame();
    }

    pub fn mirror_blackout(&self) -> bool {
        self.mirror_blackout.load(Ordering::Relaxed) != 0
    }

    /// 切换手机「伪熄屏」：手机盖一层不可触摸的纯黑全屏悬浮窗并压低亮度，PC 仍能正常看和控制。
    pub fn toggle_mirror_blackout(&self) {
        let on = self.mirror_blackout.load(Ordering::Relaxed) == 0;
        let tx = self.sender.lock().unwrap().clone();
        if let Some(tx) = tx {
            if tx.send(Outgoing::Blackout(on)).is_ok() {
                self.mirror_blackout.store(if on { 1 } else { 0 }, Ordering::Relaxed);
                if on {
                    self.set_hint("已请手机黑屏；首次使用需在手机上允许「显示在其他应用上层」");
                }
            }
        }
    }

    /// 手机端点了黑幕把屏幕点亮：同步 PC 端黑屏按钮状态并停止亮度补偿。
    pub fn set_mirror_blackout_state(&self, on: bool) {
        self.mirror_blackout.store(if on { 1 } else { 0 }, Ordering::Relaxed);
        if !on {
            *self.mirror_gain.lock().unwrap() = 1.0;
        }
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed) as HWND;
        if !hwnd.is_null() {
            unsafe { InvalidateRect(hwnd, ptr::null(), 0) };
        }
    }

    fn clear_mirror_frame(&self) {
        *self.mirror_frame.lock().unwrap() = None;
        let old = self.mirror_dib.lock().unwrap().take();
        if let Some((_, bmp)) = old {
            unsafe { bmp.destroy() };
        }
    }

    pub fn send_input(&self, json: &str) {
        let tx = self.sender.lock().unwrap().clone();
        if let Some(tx) = tx {
            INPUT_SENT.fetch_add(1, Ordering::Relaxed);
            let now = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            let _ = PENDING_INPUT_AT.compare_exchange(0, now, Ordering::Relaxed, Ordering::Relaxed);
            let _ = tx.send(Outgoing::Input(json.to_string()));
        }
    }

    /// 合并投屏刷新通知：同一时刻只允许队列里有一条 WM_APP_MIRROR。
    fn notify_mirror_ui(&self) {
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed) as HWND;
        if hwnd.is_null() {
            return;
        }
        if !self.mirror_notify_pending.swap(true, Ordering::AcqRel) {
            unsafe { PostMessageW(hwnd, WM_APP_MIRROR, 0, 0) };
        }
    }

    /// 手机投屏流开始了（网络线程调用）。`src_w/src_h` 是协商的原始画面尺寸，只用于决定显示区域宽高比。
    pub fn mirror_started(&self, src_w: u32, src_h: u32) {
        self.mirror_state.store(2, Ordering::Relaxed);
        *self.mirror_gain.lock().unwrap() = 1.0;
        *self.mirror_src.lock().unwrap() = (src_w, src_h);
        // 手机屏幕尺寸有了：若当前就在投屏页，让 UI 线程把窗口调成手机屏幕比例
        if src_w > 0 && src_h > 0 {
            self.mirror_fit_pending.store(true, Ordering::Relaxed);
        }
        self.clear_mirror_frame();
        self.notify_mirror_ui();
    }

    /// 新的一帧解码完成（解码线程调用）：只有仍在投屏状态才收。
    ///
    /// 解码线程已把帧缩放到 UI 显示尺寸（w×h），这里只把像素拷进复用的帧槽（不重新分配），
    /// 再通知 UI 线程 1:1 BitBlt 贴图。
    ///
    /// 手机开「手机黑屏」时，部分 ROM（HyperOS 等）会把遮罩或系统 dim 层一起采进画面，
    /// 导致电脑端整体偏暗；这里在开启黑屏期间按画面亮度自动做增益补偿（上限 10 倍、平滑过渡），
    /// 黑屏一关就恢复原样，不影响正常投屏画质。
    pub fn mirror_frame(&self, src_w: u32, src_h: u32, w: u32, h: u32, px: &[u8]) {
        if self.mirror_state() != 2 {
            return;
        }
        {
            let mut src = self.mirror_src.lock().unwrap();
            if *src != (src_w, src_h) {
                *src = (src_w, src_h);
            }
        }
        let n = (w as usize).saturating_mul(h as usize).saturating_mul(4);
        if n == 0 || px.len() < n {
            return;
        }
        let px = &px[..n];
        if self.mirror_blackout.load(Ordering::Relaxed) == 0 {
            *self.mirror_gain.lock().unwrap() = 1.0;
            let mut slot = self.mirror_frame.lock().unwrap();
            match slot.as_mut() {
                Some(f) if f.w == w && f.h == h && f.pixels.len() == n => {
                    f.pixels.copy_from_slice(px)
                }
                _ => *slot = Some(MirrorFrame { w, h, pixels: px.to_vec() }),
            }
            self.mirror_ver.fetch_add(1, Ordering::Relaxed);
        } else {
            // 抽样统计亮度直方图，取 98 分位估计画面亮部水平
            let count = w as usize * h as usize;
            let step = (count / 4000).max(1);
            let mut hist = [0u32; 64];
            let mut i = 0usize;
            while i < count {
                let p = &px[i * 4..i * 4 + 3];
                let l = ((p[0] as u32 * 77 + p[1] as u32 * 150 + p[2] as u32 * 29) >> 8) as usize;
                hist[((l * 63) / 255).min(63)] += 1;
                i += step;
            }
            let total: u32 = hist.iter().sum();
            let mut acc = 0u32;
            let mut bucket = 63usize;
            for (b, cnt) in hist.iter().enumerate() {
                acc += *cnt;
                if (acc as f32) >= total as f32 * 0.98 {
                    bucket = b;
                    break;
                }
            }
            let level = (bucket as f32 + 1.0) * 255.0 / 64.0;
            let desired = (205.0 / level.max(1.0)).clamp(1.0, 10.0);
            let gain = {
                let mut g = self.mirror_gain.lock().unwrap();
                *g = *g * 0.72 + desired * 0.28;
                *g
            };
            let mut slot = self.mirror_frame.lock().unwrap();
            if !matches!(slot.as_ref(), Some(f) if f.w == w && f.h == h && f.pixels.len() == n) {
                *slot = Some(MirrorFrame { w, h, pixels: vec![0u8; n] });
            }
            let f = slot.as_mut().unwrap();
            f.pixels.copy_from_slice(px);
            if gain > 1.03 {
                for p in f.pixels.chunks_exact_mut(4) {
                    for c in &mut p[..3] {
                        let v = (*c as f32 * gain + 0.5) as u32;
                        *c = v.min(255) as u8;
                    }
                }
            }
            self.mirror_ver.fetch_add(1, Ordering::Relaxed);
        }
        // 后台（文件/日志页）时只更新最新帧不刷 UI，避免干扰文件操作；回到投屏页时自然显示最新帧。
        // 通知本身由 mirror_notify_pending 合并，UI 处理时总取最新一帧，这里不需要再限速
        // （限速反而会在两帧间隔略小于阈值时白丢一帧，20fps 看起来一顿一顿的）。
        if self.page() == 2 {
            self.notify_mirror_ui();
        }
    }

    /// 手机侧结束投屏 / 流断开（网络线程调用）。
    pub fn mirror_ended(&self) {
        self.mirror_blackout.store(0, Ordering::Relaxed);
        if self.mirror_state() != 0 {
            self.mirror_state.store(0, Ordering::Relaxed);
            self.set_hint("投屏已结束");
            self.notify_mirror_ui();
        }
    }

    /// 翻到条目页 / 日志页；两页共用一块列表区，只换数据源。
    pub fn set_page(&self, page: isize) {
        // 离开投屏页不停止投屏：允许一边看文件列表/日志一边保持手机画面推流，
        // 再点右上角「投屏中」回来即可；只有「停止投屏」按钮或手机端主动停才断。
        let prev = self.page.load(Ordering::Relaxed);
        self.page.store(page, Ordering::Relaxed);
        self.scroll.store(0, Ordering::Relaxed);
        self.hover.store(-1, Ordering::Relaxed);
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed) as HWND;
        if !hwnd.is_null() {
            unsafe {
                // 进投屏页：窗口自动切到手机屏幕比例；离开时恢复进投屏页前的大小
                if page == 2 && prev != 2 {
                    fit_mirror_window(hwnd, self);
                } else if page != 2 && prev == 2 {
                    restore_window_after_mirror(hwnd, self);
                }
                layout_search(hwnd, self);
                refresh_rows(self, hwnd);
                InvalidateRect(hwnd, ptr::null(), 0);
                if page == 2 {
                    SetFocus(hwnd);
                }
            }
        }
    }

    pub fn page(&self) -> isize {
        self.page.load(Ordering::Relaxed)
    }

    /// 底部浮动提示（复制成功、发送等）。窗口在的话顺手起个 1.2 秒的定时器收尾。
    pub fn set_hint(&self, text: &str) {
        *self.hint.lock().unwrap() = Some(text.to_string());
        let hwnd = self.hist_hwnd.load(Ordering::Relaxed) as HWND;
        if !hwnd.is_null() {
            unsafe {
                InvalidateRect(hwnd, ptr::null(), 0);
                SetTimer(hwnd, TIMER_HINT, 1200, None);
            }
        }
    }

    fn clear_hint(&self) {
        *self.hint.lock().unwrap() = None;
    }

    /// 把文件塞进 outbox，交给 outbox 监视器发出去。
    /// 同一卷优先做硬链接（大文件不复制一份），跨卷才真拷贝。
    pub fn queue_file(&self, src: &Path) -> std::io::Result<PathBuf> {
        let name = src
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_else(|| "file".into());
        let mut dst = self.outbox.join(&name);
        let mut n = 1;
        while dst.exists() {
            let stem = Path::new(&name)
                .file_stem()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_else(|| name.clone());
            let ext = Path::new(&name)
                .extension()
                .map(|s| format!(".{}", s.to_string_lossy()))
                .unwrap_or_default();
            dst = self.outbox.join(format!("{stem}({n}){ext}"));
            n += 1;
        }
        std::fs::create_dir_all(&self.outbox)?;
        if std::fs::hard_link(src, &dst).is_err() {
            std::fs::copy(src, &dst)?;
        }
        // 记下「这份副本是从哪来的」：失败记录要显示原始路径，重发也得回到源头
        if let Some(name) = dst.file_name().map(|s| s.to_string_lossy().to_string()) {
            self.origins.put(&name, src);
        }
        self.refresh();
        Ok(dst)
    }
}

/// 启动托盘 + 热键 + 主窗口，阻塞在消息循环里直到用户退出。
pub fn run(app: Arc<App>) -> Result<()> {
    unsafe {
        let hinst = GetModuleHandleW(ptr::null());
        let class = wide(CLASS_NAME);
        let icon = app_icon(32);

        let mut wc: WNDCLASSEXW = std::mem::zeroed();
        wc.cbSize = std::mem::size_of::<WNDCLASSEXW>() as u32;
        wc.style = CS_HREDRAW | CS_VREDRAW | CS_DBLCLKS;
        wc.lpfnWndProc = Some(wndproc);
        wc.hInstance = hinst;
        wc.hCursor = LoadCursorW(ptr::null_mut(), IDC_ARROW);
        wc.hbrBackground = bg_brush() as _;
        wc.hIcon = icon;
        wc.hIconSm = app_icon(16);
        wc.lpszClassName = class.as_ptr();
        RegisterClassExW(&wc);

        let app_ptr = Arc::as_ptr(&app) as *mut core::ffi::c_void;

        // 消息窗口：只收托盘回调与热键，永远不显示
        let msg = CreateWindowExW(
            0,
            class.as_ptr(),
            wide("ClipBridge").as_ptr(),
            0,
            0,
            0,
            0,
            0,
            HWND_MESSAGE,
            ptr::null_mut(),
            hinst,
            app_ptr,
        );
        if msg.is_null() {
            anyhow::bail!("create message window failed");
        }
        app.msg_hwnd.store(msg as isize, Ordering::Relaxed);

        add_tray(msg, icon);
        RegisterHotKey(msg, HOTKEY_ID, MOD_CONTROL | MOD_ALT, b'H' as u32);

        // 主窗口先建好再隐藏：打开时只 ShowWindow，首次弹出不会卡
        let hist = CreateWindowExW(
            0,
            class.as_ptr(),
            wide("ClipBridge").as_ptr(),
            WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN,
            240,
            120,
            820,
            640,
            ptr::null_mut(),
            ptr::null_mut(),
            hinst,
            app_ptr,
        );
        if hist.is_null() {
            anyhow::bail!("create main window failed");
        }
        app.hist_hwnd.store(hist as isize, Ordering::Relaxed);
        SendMessageW(hist, WM_SETICON, 1, icon as LPARAM);
        SendMessageW(hist, WM_SETICON, 0, app_icon(16) as LPARAM);

        // 搜索框用真正的 EDIT 子控件：中文输入法、光标、选择复制都能正常用；颜色靠 WM_CTLCOLOREDIT 调暗
        let edit_cls = wide("EDIT");
        let edit = CreateWindowExW(
            0,
            edit_cls.as_ptr(),
            ptr::null(),
            WS_CHILD | WS_VISIBLE | ES_AUTOHSCROLL as u32,
            0,
            0,
            10,
            10,
            hist,
            IDC_SEARCH as *mut core::ffi::c_void,
            hinst,
            ptr::null(),
        );
        if !edit.is_null() {
            app.search_hwnd.store(edit as isize, Ordering::Relaxed);
            SendMessageW(edit, WM_SETFONT, ui_font(), 1);
            // 子类化：内容为空时在 WM_PAINT 之后补画占位提示
            let prev = SetWindowLongPtrW(edit, GWLP_WNDPROC, search_edit_proc as *const () as isize);
            EDIT_ORIG_PROC.store(prev, Ordering::Relaxed);
        }

        darken(hist);
        layout(hist);
        DragAcceptFiles(hist, 1);
        SetTimer(hist, TIMER_TICK, 2000, None);
        refresh_rows(&app, hist);

        let mut m: MSG = std::mem::zeroed();
        while GetMessageW(&mut m, ptr::null_mut(), 0, 0) > 0 {
            TranslateMessage(&m);
            DispatchMessageW(&m);
        }
    }
    Ok(())
}

unsafe fn add_tray(hwnd: HWND, icon: HICON) {
    let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
    nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
    nid.hWnd = hwnd;
    nid.uID = TRAY_UID;
    nid.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
    nid.uCallbackMessage = WM_TRAY;
    nid.hIcon = icon;
    let tip = wide("ClipBridge");
    let n = tip.len().min(127);
    nid.szTip[..n].copy_from_slice(&tip[..n]);
    Shell_NotifyIconW(NIM_ADD, &nid);
}

unsafe fn remove_tray(hwnd: HWND) {
    let mut nid: NOTIFYICONDATAW = std::mem::zeroed();
    nid.cbSize = std::mem::size_of::<NOTIFYICONDATAW>() as u32;
    nid.hWnd = hwnd;
    nid.uID = TRAY_UID;
    Shell_NotifyIconW(NIM_DELETE, &nid);
}

unsafe extern "system" fn wndproc(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
    let app = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const App;
    let is_hist = !app.is_null() && (*app).hist_hwnd.load(Ordering::Relaxed) == hwnd as isize;

    match msg {
        WM_CREATE => {
            let cs = lp as *const CREATESTRUCTW;
            SetWindowLongPtrW(hwnd, GWLP_USERDATA, (*cs).lpCreateParams as isize);
            0
        }
        WM_SIZE => {
            if is_hist {
                layout(hwnd);
            }
            0
        }
        WM_TIMER => {
            if !is_hist {
                return 0;
            }
            if wp == TIMER_HINT {
                (*app).clear_hint();
                KillTimer(hwnd, TIMER_HINT);
                InvalidateRect(hwnd, ptr::null(), 0);
            } else if wp == TIMER_TICK {
                let on_mirror = (*app).page() == 2;
                let changed = refresh_rows(&*app, hwnd);
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                // 头部（标题/日志入口/状态徽标/热区）每 2 秒重画一次，
                // 徽标不会因为没失效而一直显示「未连接」。
                // 投屏页不刷：整窗重绘会打断正在进行的画面直贴，造成每 2 秒一次的小卡顿。
                if !on_mirror {
                    let head = RECT {
                        left: 0,
                        top: 0,
                        right: rc.right,
                        bottom: LIST_TOP - 8,
                    };
                    InvalidateRect(hwnd, &head, 0);
                    if changed {
                        let rows_area = RECT {
                            left: 0,
                            top: LIST_TOP - 8,
                            right: rc.right,
                            bottom: rc.bottom,
                        };
                        InvalidateRect(hwnd, &rows_area, 0);
                    }
                }
            } else if wp == TIMER_MIRROR_DRAG {
                // 拖动节拍（SetTimer 8ms，Windows 默认定时器粒度 ~15.6ms ≈ 60Hz）：采样当前光标位置，位置变了或每 120ms 保活发一条 move。
                // 不跟鼠标回报率同步发（高 DPI 鼠标回报率可达 500Hz，会把手机无障碍手势通道刷爆）。
                let active = (*app).mirror_down.lock().unwrap().is_some();
                if (*app).page() == 2 && (*app).mirror_state() == 2 && active {
                    let mut pt: POINT = std::mem::zeroed();
                    if GetCursorPos(&mut pt) != 0 {
                        ScreenToClient(hwnd, &mut pt);
                        let mut rc: RECT = std::mem::zeroed();
                        GetClientRect(hwnd, &mut rc);
                        let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                        let cpt = POINT {
                            x: pt.x.clamp(vid.left, (vid.right - 1).max(vid.left)),
                            y: pt.y.clamp(vid.top, (vid.bottom - 1).max(vid.top)),
                        };
                        let send = {
                            let mut g = (*app).mirror_down.lock().unwrap();
                            match g.as_mut() {
                                Some(d) => {
                                    let moved = d.sent.x != cpt.x || d.sent.y != cpt.y;
                                    if moved || d.at.elapsed().as_millis() >= 120 {
                                        d.sent = cpt;
                                        d.at = Instant::now();
                                        Some(mirror_json_xy("move", &vid, cpt))
                                    } else {
                                        None
                                    }
                                }
                                None => None,
                            }
                        };
                        if let Some(json) = send {
                            (*app).send_input(&json);
                        }
                    }
                } else if !active {
                    KillTimer(hwnd, TIMER_MIRROR_DRAG);
                }
            }
            0
        }
        WM_APP_REFRESH => {
            if is_hist {
                refresh_rows(&*app, hwnd);
                InvalidateRect(hwnd, ptr::null(), 0);
            }
            0
        }
        WM_APP_MIRROR => {
            if is_hist {
                (*app).mirror_notify_pending.store(false, Ordering::Release);
                // 新投屏流开始（或尺寸变了）：先按手机屏幕比例调窗口；这一帧走整窗重绘
                if (*app).mirror_fit_pending.swap(false, Ordering::AcqRel) && (*app).page() == 2 {
                    fit_mirror_window(hwnd, &*app);
                    InvalidateRect(hwnd, ptr::null(), 0);
                    return 0;
                }
                // 投屏页：直接 1:1 BitBlt 最新一帧到画面上，不重画整窗（省掉整窗文字/图形绘制和
                // 每帧新建整窗兼容位图的开销，输入消息也能及时处理）。尺寸没对齐/没帧时退回整窗重绘。
                if (*app).page() == 2 && (*app).mirror_state() == 2 && paint_mirror_frame(hwnd, &*app) {
                    return 0;
                }
                InvalidateRect(hwnd, ptr::null(), 0);
            }
            0
        }
        WM_PAINT => {
            if is_hist {
                paint(hwnd, &*app);
            } else {
                return DefWindowProcW(hwnd, msg, wp, lp);
            }
            0
        }
        WM_ERASEBKGND => 1,
        WM_MOUSEWHEEL => {
            if is_hist {
                let delta = ((wp >> 16) & 0xFFFF) as i16 as i32;
                if (*app).page() == 2 {
                    if (*app).mirror_state() == 2 {
                        let mut rc: RECT = std::mem::zeroed();
                        GetClientRect(hwnd, &mut rc);
                        let mut pt = POINT {
                            x: (((lp & 0xFFFF) as i16) as i32),
                            y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                        };
                        ScreenToClient(hwnd, &mut pt);
                        let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                        let vw = (vid.right - vid.left).max(1) as f32;
                        let vh = (vid.bottom - vid.top).max(1) as f32;
                        let nx = ((pt.x - vid.left) as f32 / vw).clamp(0.0, 1.0);
                        let ny = ((pt.y - vid.top) as f32 / vh).clamp(0.0, 1.0);
                        // 滚轮量累加成「档」（1 档 = 120）：精确触控板的小增量攒够 0.45 档才发一次，
                        // 一次最多 3 档；手机端每档只滚 ~4.5% 屏高且抬手前停住，避免长页面被甩飞
                        let notches = {
                            let mut acc = (*app).wheel_acc.lock().unwrap();
                            let dv = delta as f64 / 120.0;
                            if *acc != 0.0 && acc.signum() != dv.signum() {
                                *acc = 0.0;
                            }
                            *acc += dv;
                            let mag = acc.abs();
                            if mag >= 0.45 {
                                let k = (mag.round() as i32).clamp(1, 3);
                                *acc -= k as f64 * acc.signum();
                                k
                            } else {
                                0
                            }
                        };
                        if notches > 0 {
                            // 滚轮向上 = 内容往上看（dir=up）；向下 = 往下翻
                            let dir = if delta > 0 { "up" } else { "down" };
                            (*app).send_input(&format!(
                                "{{\"op\":\"scroll\",\"x\":{nx:.4},\"y\":{ny:.4},\"dir\":\"{dir}\",\"n\":{notches}}}"
                            ));
                        }
                    }
                    return 0;
                }
                if (*app).preview_open() {
                    // 预览面板开着：滚轮不做别的，免得列表在背后偷偷滚
                } else if (*app).fail_open() {
                    // 失败面板是固定内容，滚轮同样不穿透到列表
                } else if (*app).detail_text().is_some() {
                    // 弹窗开着时滚轮只翻正文，不动列表
                    scroll_detail(&*app, hwnd, -(delta / 120) * 3);
                } else {
                    scroll_by(&*app, hwnd, -(delta / 120) * 3);
                }
            }
            0
        }
        WM_MOUSEMOVE => {
            if is_hist && (*app).page() == 2 {
                // 投屏页：按住拖动时直接跟着鼠标事件发 move（6ms 节流，约 160Hz 上限），
                // 不再等 ~15.6ms 的系统定时器节拍，拖动延迟更小；TIMER_MIRROR_DRAG 只做兜底采样
                if (*app).mirror_state() == 2 {
                    let pt = POINT {
                        x: (((lp & 0xFFFF) as i16) as i32),
                        y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                    };
                    let send = {
                        let mut g = (*app).mirror_down.lock().unwrap();
                        match g.as_mut() {
                            Some(d) => {
                                let dx = (pt.x - d.sent.x) as i64;
                                let dy = (pt.y - d.sent.y) as i64;
                                // 按下 120ms 内 <5px 的抖动当作按住不动（长按），不当作拖动发出去
                                let ox = (pt.x - d.origin.x) as i64;
                                let oy = (pt.y - d.origin.y) as i64;
                                let dead = d.down_at.elapsed().as_millis() < 120
                                    && ox * ox + oy * oy < 25;
                                if !dead && (dx * dx + dy * dy) >= 1 && d.at.elapsed().as_millis() >= 2 {
                                    d.sent = pt;
                                    d.at = Instant::now();
                                    let mut rc: RECT = std::mem::zeroed();
                                    GetClientRect(hwnd, &mut rc);
                                    let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                                    Some(mirror_json_xy("move", &vid, pt))
                                } else {
                                    None
                                }
                            }
                            None => None,
                        }
                    };
                    if let Some(json) = send {
                        (*app).send_input(&json);
                    }
                }
                return 0;
            }
            if is_hist
                && ((*app).detail_text().is_some() || (*app).preview_open() || (*app).fail_open())
            {
                return 0;
            }
            if is_hist {
                let pt = POINT {
                    x: (((lp & 0xFFFF) as i16) as i32),
                    y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                };
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                let idx = row_at(&*app, rc.right, pt);
                let zone = if hit(&zone_rects(rc.right), pt) { 1 } else { 0 };
                let idhot = if hit(&id_chip_rect(rc.right), pt) { 1 } else { 0 };
                let prev = (*app).hover.swap(idx, Ordering::Relaxed);
                let pz = (*app).zone_hover.swap(zone, Ordering::Relaxed);
                let pi = (*app).id_hover.swap(idhot, Ordering::Relaxed);
                if prev != idx || pz != zone || pi != idhot {
                    InvalidateRect(hwnd, ptr::null(), 0);
                }
            }
            0
        }
        WM_DROPFILES => {
            if !app.is_null() {
                let hdrop = wp as *mut core::ffi::c_void;
                let n = DragQueryFileW(hdrop, u32::MAX, ptr::null_mut(), 0);
                for i in 0..n {
                    let len = DragQueryFileW(hdrop, i, ptr::null_mut(), 0);
                    let mut buf = vec![0u16; len as usize + 1];
                    DragQueryFileW(hdrop, i, buf.as_mut_ptr(), len + 1);
                    let path = String::from_utf16_lossy(&buf[..len as usize]);
                    (*app).queue_file(Path::new(&path)).ok();
                }
                DragFinish(hdrop);
                (*app).set_hint("已加入发送队列");
                refresh_rows(&*app, hwnd);
                InvalidateRect(hwnd, ptr::null(), 0);
            }
            0
        }
        WM_HOTKEY => {
            if !app.is_null() {
                show_history(&*app);
            }
            0
        }
        WM_TRAY => {
            if app.is_null() {
                return 0;
            }
            match lp as u32 {
                WM_LBUTTONDBLCLK | WM_LBUTTONUP => show_history(&*app),
                WM_RBUTTONUP => show_tray_menu(hwnd, &*app),
                _ => {}
            }
            0
        }
        WM_LBUTTONDOWN | WM_LBUTTONDBLCLK => {
            if is_hist && (*app).page() == 2 && (*app).mirror_state() == 2 {
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                let pt = POINT {
                    x: (((lp & 0xFFFF) as i16) as i32),
                    y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                };
                let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                if hit(&vid, pt) {
                    // 按下就立刻把 down 发给手机（真手指按下：马上有按压反馈），
                    // 之后的 move 持续续手势、松开再发 up——不再等松开才补一个 tap/drag。
                    *(*app).mirror_down.lock().unwrap() = Some(MirrorDrag {
                        origin: pt,
                        down_at: Instant::now(),
                        sent: pt,
                        at: Instant::now(),
                    });
                    SetCapture(hwnd);
                    SetTimer(hwnd, TIMER_MIRROR_DRAG, 8, None);
                    (*app).send_input(&mirror_json_xy("down", &vid, pt));
                }
            }
            0
        }
        WM_RBUTTONDOWN => {
            if is_hist && (*app).page() == 2 && (*app).mirror_state() == 2 {
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                let pt = POINT {
                    x: (((lp & 0xFFFF) as i16) as i32),
                    y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                };
                let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                *(*app).mirror_rdown.lock().unwrap() =
                    if hit(&vid, pt) { Some((pt, Instant::now())) } else { None };
            }
            0
        }
        WM_RBUTTONUP => {
            if is_hist && (*app).page() == 2 && (*app).mirror_state() == 2 {
                let rdown = (*app).mirror_rdown.lock().unwrap().take();
                let held = rdown.map(|(_, t)| t.elapsed().as_millis() >= 450).unwrap_or(false);
                if held {
                    // 在画面上按住右键 ≥450ms = 长按（手机端打一个 600ms 的按压，触发长按菜单）
                    let mut rc: RECT = std::mem::zeroed();
                    GetClientRect(hwnd, &mut rc);
                    let pt = POINT {
                        x: (((lp & 0xFFFF) as i16) as i32),
                        y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                    };
                    let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                    let cpt = POINT {
                        x: pt.x.clamp(vid.left, (vid.right - 1).max(vid.left)),
                        y: pt.y.clamp(vid.top, (vid.bottom - 1).max(vid.top)),
                    };
                    (*app).send_input(&mirror_json_xy("long", &vid, cpt));
                } else {
                    // 右键短按 = 返回键
                    (*app).send_input("{\"op\":\"key\",\"k\":\"back\"}");
                }
            }
            0
        }
        WM_LBUTTONUP => {
            if is_hist && (*app).page() == 2 {
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                let pt = POINT {
                    x: (((lp & 0xFFFF) as i16) as i32),
                    y: (((lp >> 16) & 0xFFFF) as i16) as i32,
                };
                let state = (*app).mirror_state();
                // 标题栏胶囊：再点「投屏」= 退出回条目页；点「日志」= 退出并进日志页
                if hit(&mirror_chip_rect(rc.right), pt) {
                    let running = state == 2;
                    (*app).set_page(0);
                    if running {
                        (*app).set_hint("投屏保持中 · 点右上角「投屏中」可回到画面");
                    }
                    return 0;
                }
                if hit(&log_chip_rect(rc.right), pt) {
                    (*app).set_page(1);
                    return 0;
                }
                if hit(&id_chip_rect(rc.right), pt) {
                    let id = (*app).self_id();
                    if !id.is_empty() && write_clipboard(&id) {
                        (*app).set_hint(&format!("已复制本机 ID · {}", &id[..8.min(id.len())]));
                    }
                    return 0;
                }
                if state == 2 {
                    // 收尾按住/拖动：松开 = up（tap 就是 down+up，drag 是中间不断续 move）
                    let was_down = (*app).mirror_down.lock().unwrap().take().is_some();
                    if was_down {
                        KillTimer(hwnd, TIMER_MIRROR_DRAG);
                        ReleaseCapture();
                        let vid = mirror_video_rect(&*app, rc.right, rc.bottom);
                        (*app).send_input(&mirror_json_xy("up", &vid, pt));
                        return 0;
                    }
                    if hit(&mirror_blackout_rect(rc.right, rc.bottom), pt) {
                        (*app).toggle_mirror_blackout();
                        InvalidateRect(hwnd, ptr::null(), 0);
                        return 0;
                    }
                    if hit(&mirror_stop_rect(rc.right, rc.bottom), pt) {
                        (*app).mirror_stop();
                        InvalidateRect(hwnd, ptr::null(), 0);
                        return 0;
                    }
                    return 0;
                }
                if hit(&mirror_btn_rect(rc.right, rc.bottom), pt) {
                    if state == 0 {
                        let connected = (*app).link.lock().unwrap().connected;
                        if connected {
                            (*app).mirror_request();
                        } else {
                            (*app).set_hint("手机还没连上，连上后再点开始投屏");
                        }
                    } else if state == 1 {
                        (*app).mirror_stop();
                    }
                    InvalidateRect(hwnd, ptr::null(), 0);
                }
                return 0;
            }
            if is_hist {
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                if (*app).preview_open() {
                    click_preview(&*app, hwnd, rc.right, rc.bottom, lp);
                    return 0;
                }
                if (*app).fail_open() {
                    click_fail(&*app, hwnd, rc.right, rc.bottom, lp);
                    return 0;
                }
                if (*app).detail_text().is_some() {
                    click_detail(&*app, hwnd, rc.right, rc.bottom, lp);
                    return 0;
                }
                let card = zone_rects(rc.right);
                let (x, y) = (((lp & 0xFFFF) as i16) as i32, (((lp >> 16) & 0xFFFF) as i16) as i32);
                let pt = POINT { x, y };
                // 先看「删除 N」那枚胶囊：它在标题行，和列表区不重叠，但顺序放在最前面免得起冲突
                if let Some(cr) = delete_chip_rect(&*app) {
                    if hit(&cr, pt) {
                        delete_rows(&*app, hwnd);
                        return 0;
                    }
                }
                if hit(&id_chip_rect(rc.right), pt) {
                    let id = (*app).self_id();
                    if id.is_empty() {
                        (*app).set_hint("端点还没起来，稍等再点");
                    } else if write_clipboard(&id) {
                        (*app)
                            .set_hint(&format!("已复制本机 ID · {}", &id[..8.min(id.len())]));
                    } else {
                        (*app).set_hint("复制失败，剪贴板被别的程序占用");
                    }
                } else if hit(&card, pt) {
                    pick_file(&*app);
                } else if let Some(sel) = peer_chip_at(&*app, rc.right, pt) {
                    (*app).set_target(sel);
                } else if hit(&log_chip_rect(rc.right), pt) {
                    let next = if (*app).page() == 0 { 1 } else { 0 };
                    (*app).set_page(next);
                } else if hit(&mirror_chip_rect(rc.right), pt) {
                    (*app).set_page(2);
                    let st = (*app).mirror_state();
                    if st == 0 {
                        let connected = (*app).link.lock().unwrap().connected;
                        if connected {
                            (*app).mirror_request();
                        } else {
                            (*app).set_hint("手机还没连上，连上后在投屏页点开始投屏");
                        }
                    }
                    // st == 1（已请求等授权）或 2（已在投屏）：只进投屏页，不重复发请求把状态打回等待授权
                    InvalidateRect(hwnd, ptr::null(), 0);
                } else {
                    let idx = row_at(&*app, rc.right, pt);
                    let ctrl = GetKeyState(VK_CONTROL as i32) < 0;
                    let shift = GetKeyState(VK_SHIFT as i32) < 0;
                    if idx < 0 {
                        // 点空白：取消选中
                        if (*app).clear_selection() {
                            InvalidateRect(hwnd, ptr::null(), 0);
                        }
                    } else if shift && (*app).anchor() >= 0 {
                        // Shift+点：从锚点连选到这一行（和资源管理器一致）
                        (*app).select_range((*app).anchor(), idx);
                        InvalidateRect(hwnd, ptr::null(), 0);
                    } else if ctrl {
                        // Ctrl+点：加进选中 / 移出选中，不触发复制或打开
                        let key = {
                            let rows = (*app).rows.lock().unwrap();
                            rows.get(idx as usize).map(|r| r.key.clone())
                        };
                        if let Some(k) = key {
                            (*app).toggle_selected(&k);
                            (*app).set_anchor(idx);
                            InvalidateRect(hwnd, ptr::null(), 0);
                        }
                    } else {
                        // 普通点：先清掉多选，再做原来的动作（复制 / 打开）
                        (*app).set_anchor(idx);
                        (*app).clear_selection();
                        activate_row(&*app, hwnd, pt);
                    }
                }
            }
            0
        }
        WM_KEYDOWN => {
            if is_hist && !app.is_null() {
                if (*app).page() == 2 {
                    let state = (*app).mirror_state();
                    if wp == VK_ESCAPE as usize {
                        if state == 1 {
                            // 还在等授权：Esc 取消请求
                            (*app).mirror_stop();
                        } else {
                            // 正在投屏：只退回文件列表，不断开投屏
                            (*app).set_page(0);
                            if state == 2 {
                                (*app).set_hint("投屏保持中 · 点右上角「投屏中」可回到画面");
                            }
                        }
                        InvalidateRect(hwnd, ptr::null(), 0);
                    } else if state == 2 {
                        match wp {
                            x if x == VK_RETURN as usize => {
                                (*app).send_input("{\"op\":\"key\",\"k\":\"enter\"}");
                            }
                            x if x == VK_BACK as usize => {
                                (*app).send_input("{\"op\":\"key\",\"k\":\"del\"}");
                            }
                            _ => {}
                        }
                    }
                    return 0;
                }
                let ctrl = GetKeyState(VK_CONTROL as i32) < 0;
                if wp == VK_V as usize && ctrl {
                    // 焦点在哪都行，Ctrl+V 直接发剪贴板里的文本或图片
                    send_clipboard(&*app, hwnd);
                } else if wp == VK_DELETE as usize {
                    delete_rows(&*app, hwnd);
                } else if wp == VK_ESCAPE as usize {
                    if (*app).preview_open() {
                        (*app).close_preview();
                        InvalidateRect(hwnd, ptr::null(), 0);
                    } else if (*app).fail_open() {
                        (*app).close_fail();
                        InvalidateRect(hwnd, ptr::null(), 0);
                    } else if (*app).detail_text().is_some() {
                        (*app).close_detail();
                        InvalidateRect(hwnd, ptr::null(), 0);
                    } else if (*app).clear_selection() {
                        InvalidateRect(hwnd, ptr::null(), 0);
                    }
                } else if wp == VK_A as usize && ctrl {
                    (*app).select_all_rows();
                    InvalidateRect(hwnd, ptr::null(), 0);
                }
            }
            0
        }
        WM_CHAR => {
            if is_hist && !app.is_null() && (*app).page() == 2 {
                if (*app).mirror_state() == 2 {
                    let code = wp as u32;
                    if code >= 0x20 && code != 0x7f {
                        if let Some(ch) = char::from_u32(code) {
                            let json = serde_json::json!({"op": "text", "t": ch.to_string()}).to_string();
                            (*app).send_input(&json);
                        }
                    }
                }
                return 0;
            }
            DefWindowProcW(hwnd, msg, wp, lp)
        }
        WM_CTLCOLOREDIT => {
            // EDIT 子控件（搜索框）的字色/底色跟着暗色主题走
            if is_hist {
                let hdc = wp as HDC;
                SetBkColor(hdc, C_PANEL);
                SetTextColor(hdc, C_INK);
                return panel_brush() as LRESULT;
            }
            DefWindowProcW(hwnd, msg, wp, lp)
        }
        WM_COMMAND => {
            if app.is_null() {
                return 0;
            }
            let id = (wp & 0xFFFF) as usize;
            let code = ((wp >> 16) & 0xFFFF) as u32;
            // 搜索框内容变了：更新筛选条件、回到顶部、重排列表
            if is_hist
                && id == IDC_SEARCH
                && code == EN_CHANGE
                && lp as HWND == (*app).search_hwnd.load(Ordering::Relaxed) as HWND
            {
                let text = search_text(lp as HWND);
                *(*app).search.lock().unwrap() = text;
                (*app).scroll.store(0, Ordering::Relaxed);
                refresh_rows(&*app, hwnd);
                InvalidateRect(hwnd, ptr::null(), 0);
                // 搜索框自己也要重画：从有字变空时要补回占位提示
                InvalidateRect((*app).search_hwnd.load(Ordering::Relaxed) as HWND, ptr::null(), 1);
                return 0;
            }
            let _code = code;
            match id {
                CMD_OPEN => show_history(&*app),
                CMD_AUTOSTART => {
                    let on = !autostart_enabled();
                    set_autostart(on);
                }
                CMD_QUIT => {
                    remove_tray((*app).msg_hwnd.load(Ordering::Relaxed) as HWND);
                    DestroyWindow((*app).msg_hwnd.load(Ordering::Relaxed) as HWND);
                }
                _ => {}
            }
            0
        }
        WM_CLOSE => {
            // 窗口只隐藏；消息窗口才是退出入口
            if is_hist {
                ShowWindow(hwnd, SW_HIDE);
                return 0;
            }
            DestroyWindow(hwnd);
            0
        }
        WM_DESTROY => {
            PostQuitMessage(0);
            0
        }
        _ => DefWindowProcW(hwnd, msg, wp, lp),
    }
}

fn hit(rc: &RECT, pt: POINT) -> bool {
    pt.x >= rc.left && pt.x < rc.right && pt.y >= rc.top && pt.y < rc.bottom
}

/// 删除选中的条目（Delete 键和「删除 N」胶囊共用）。文件不真删，挪进 trash。
unsafe fn delete_rows(app: &App, hwnd: HWND) {
    if app.selection_len() == 0 {
        app.set_hint("先 Ctrl+点选要删的条目");
        return;
    }
    let n = app.delete_selected();
    let trash = app.trash_dir().display().to_string();
    if n == 0 {
        app.set_hint("没删成（文件可能被别的程序占用）");
    } else if app.page() == 1 {
        app.set_hint(&format!("已删除 {n} 条"));
    } else {
        app.set_hint(&format!("已删除 {n} 条（文件挪到了 {trash}）"));
    }
    InvalidateRect(hwnd, ptr::null(), 0);
}

/// 发送目标那一行的胶囊几何：第一枚是「全部」，后面每台手机一枚。
/// 宽度按字符估（ASCII 7px、中文 12px），够用了——不做精确排版。
fn peer_chips(app: &App, width: i32) -> Vec<(Option<String>, String, RECT)> {
    let mut out = Vec::new();
    let peers = app.peer_slots();
    if peers.is_empty() {
        return out;
    }
    let mut x = 84;
    if peers.len() > 1 {
        let label = "全部";
        let w = 16 + chip_text_w(label);
        out.push((
            None,
            label.to_string(),
            RECT {
                left: x,
                top: PEER_TOP,
                right: x + w,
                bottom: PEER_TOP + PEER_H,
            },
        ));
        x += w + 6;
    }
    for p in peers.iter() {
        let name = if p.name.is_empty() {
            format!("{}…", &p.id[..8.min(p.id.len())])
        } else if p.name.chars().count() > 12 {
            format!("{}…", p.name.chars().take(12).collect::<String>())
        } else {
            p.name.clone()
        };
        // 多台时 Capsule 上带自己的延迟，才分得清徽标里那个数字是谁的
        let label = if p.rtt_ms > 0 {
            format!("{name} · {}", fmt_rtt(p.rtt_ms))
        } else {
            name
        };
        let w = 16 + chip_text_w(&label);
        if x + w > width - 16 {
            break;
        }
        out.push((
            Some(p.id.clone()),
            label,
            RECT {
                left: x,
                top: PEER_TOP,
                right: x + w,
                bottom: PEER_TOP + PEER_H,
            },
        ));
        x += w + 6;
    }
    out
}

fn chip_text_w(s: &str) -> i32 {
    s.chars()
        .map(|c| if c.is_ascii() { 7 } else { 12 })
        .sum::<i32>()
        .max(14)
}

/// 「删除 N」那枚胶囊的位置：贴着「全部条目」标题右边，和列表首行齐高。
fn delete_chip_rect(app: &App) -> Option<RECT> {
    let n = app.selection_len();
    if n == 0 {
        return None;
    }
    let label = format!("删除 {n}");
    let wpx = 22 + chip_text_w(&label);
    Some(RECT {
        left: 96,
        top: LIST_TOP - 32,
        right: 96 + wpx,
        bottom: LIST_TOP - 8,
    })
}

/// 点中的是哪一枚：`Some(None)` = 全部，`Some(Some(id))` = 指定手机，`None` = 没点这里。
fn peer_chip_at(app: &App, width: i32, pt: POINT) -> Option<Option<String>> {
    for (id, _, rc) in peer_chips(app, width) {
        if hit(&rc, pt) {
            return Some(id);
        }
    }
    None
}

/// 顶部一整张卡片：点它挑文件，Ctrl+V 直接粘剪贴板里的文本或图片。
fn zone_rects(width: i32) -> RECT {
    let pad = 16;
    let top = 78;
    let h = 68;
    RECT {
        left: pad,
        top,
        right: width - pad,
        bottom: top + h,
    }
}

fn badge_rect(width: i32) -> RECT {
    RECT {
        left: width - 16 - 132,
        top: 18,
        right: width - 16,
        bottom: 46,
    }
}

/// 图片预览面板：几乎铺满窗口，留出边距放标题和按钮。
fn preview_rect(w: i32, h: i32) -> RECT {
    let pw = (w - 64).clamp(360, w);
    let ph = (h - 80).clamp(260, h);
    let left = (w - pw) / 2;
    let top = ((h - ph) / 2).max(24);
    RECT {
        left,
        top,
        right: left + pw,
        bottom: top + ph,
    }
}

/// 预览面板底部三枚按钮：(复制, 打开目录, 关闭)
fn preview_buttons(panel: RECT) -> (RECT, RECT, RECT) {
    let h = 30;
    let top = panel.bottom - 16 - h;
    let copy = RECT {
        left: panel.left + 16,
        top,
        right: panel.left + 16 + 76,
        bottom: panel.bottom - 16,
    };
    let dir = RECT {
        left: copy.right + 8,
        top,
        right: copy.right + 8 + 88,
        bottom: copy.bottom,
    };
    let close = RECT {
        left: panel.right - 16 - 76,
        top,
        right: panel.right - 16,
        bottom: copy.bottom,
    };
    (copy, dir, close)
}

/// 图片显示区：标题下沿到按钮上沿。
fn preview_body(panel: RECT) -> RECT {
    let (copy, _, _) = preview_buttons(panel);
    RECT {
        left: panel.left + 16,
        top: panel.top + 46,
        right: panel.right - 16,
        bottom: copy.top - 12,
    }
}

/// 是不是图片文件（手机发来的文件只要后缀像图片，点开就是预览而不是交给系统）
fn is_image_path(path: &Path) -> bool {
    matches!(
        path.extension()
            .map(|e| e.to_string_lossy().to_ascii_lowercase())
            .unwrap_or_default()
            .as_str(),
        "png" | "jpg" | "jpeg" | "webp" | "bmp" | "gif" | "jfif" | "avif"
    )
}

/// 文本详情面板的几何：居中偏上一点，太靠任务栏会被挡住。
fn detail_rect(w: i32, h: i32) -> RECT {
    let dw = (w - 120).clamp(320, 680);
    let dh = (h - 150).clamp(220, 460);
    let left = (w - dw) / 2;
    let top = ((h - dh) / 2 - 10).max(70);
    RECT {
        left,
        top,
        right: left + dw,
        bottom: top + dh,
    }
}

/// 详情面板底部两枚按钮：(复制, 关闭)
fn detail_buttons(panel: RECT) -> (RECT, RECT) {
    let h = 30;
    let copy = RECT {
        left: panel.left + 16,
        top: panel.bottom - 16 - h,
        right: panel.left + 16 + 76,
        bottom: panel.bottom - 16,
    };
    let close = RECT {
        left: panel.right - 16 - 76,
        top: copy.top,
        right: panel.right - 16,
        bottom: copy.bottom,
    };
    (copy, close)
}

/// 详情正文区：标题一行 + 正文 + 底部按钮
fn detail_body(panel: RECT) -> RECT {
    let (copy, _) = detail_buttons(panel);
    RECT {
        left: panel.left + 16,
        top: panel.top + 46,
        right: panel.right - 16,
        bottom: copy.top - 12,
    }
}

/// 标题行「投屏」胶囊：本机 ID 左边。
fn mirror_chip_rect(width: i32) -> RECT {
    let id = id_chip_rect(width);
    RECT {
        left: id.left - 10 - 56,
        top: 18,
        right: id.left - 10,
        bottom: 46,
    }
}

/// 投屏页内容区（标题行以下到底部）。
/// BGRA 区域平均缩放（解码线程用）：把整帧缩到 UI 显示尺寸，比 HALFTONE StretchBlt 快一个量级。
fn mirror_area(width: i32, height: i32) -> RECT {
    RECT {
        left: 16,
        top: 84,
        right: width - 16,
        bottom: height - 12,
    }
}

/// 投屏页底部那枚主按钮（开始投屏 / 取消请求 / 停止投屏共用同一位置）。
fn mirror_btn_rect(width: i32, height: i32) -> RECT {
    let r = mirror_area(width, height);
    let bw = 124;
    let bh = 36;
    RECT {
        left: r.left + (r.right - r.left - bw) / 2,
        top: r.bottom - 22 - bh,
        right: r.left + (r.right - r.left - bw) / 2 + bw,
        bottom: r.bottom - 22,
    }
}

/// 投屏页「停止」小按钮（投屏中放右下角）。
fn mirror_stop_rect(width: i32, height: i32) -> RECT {
    let r = mirror_area(width, height);
    RECT {
        left: r.right - 16 - 88,
        top: r.bottom - 12 - 28,
        right: r.right - 16,
        bottom: r.bottom - 12,
    }
}

/// 投屏页「手机黑屏 / 点亮屏幕」按钮（停止投屏左边）。
fn mirror_blackout_rect(width: i32, height: i32) -> RECT {
    let stop = mirror_stop_rect(width, height);
    RECT {
        left: stop.left - 8 - 104,
        top: stop.top,
        right: stop.left - 8,
        bottom: stop.bottom,
    }
}

/// 投屏画面在内容区里等比居中的矩形（也是键鼠坐标归一化的参照系）。
fn mirror_video_rect(app: &App, width: i32, height: i32) -> RECT {
    let area = mirror_area(width, height);
    let (fw, fh) = match app.mirror_dims() {
        Some(d) if d.0 > 0 && d.1 > 0 => (d.0 as i64, d.1 as i64),
        _ => return area,
    };
    let aw = (area.right - area.left) as i64;
    let ah = (area.bottom - area.top - 40).max(40) as i64;
    let (dw, dh) = if fw * ah <= fh * aw {
        (fw * ah / fh, ah)
    } else {
        (aw, fh * aw / fw)
    };
    let dx = area.left as i64 + (aw - dw) / 2;
    let dy = area.top as i64 + (ah - dh) / 2;
    RECT {
        left: dx as i32,
        top: dy as i32,
        right: (dx + dw) as i32,
        bottom: (dy + dh) as i32,
    }
}

fn mirror_json_xy(op: &str, vid: &RECT, pt: POINT) -> String {
    let vw = (vid.right - vid.left).max(1) as f32;
    let vh = (vid.bottom - vid.top).max(1) as f32;
    let nx = ((pt.x - vid.left) as f32 / vw).clamp(0.0, 1.0);
    let ny = ((pt.y - vid.top) as f32 / vh).clamp(0.0, 1.0);
    format!("{{\"op\":\"{op}\",\"x\":{nx:.4},\"y\":{ny:.4}}}")
}

/// 标题行最左边那枚「本机 ID」：显示短 id，点击复制完整 64 位。
fn id_chip_rect(width: i32) -> RECT {
    RECT {
        left: width - 16 - 132 - 10 - 62 - 10 - 96,
        top: 18,
        right: width - 16 - 132 - 10 - 62 - 10,
        bottom: 46,
    }
}

fn log_chip_rect(width: i32) -> RECT {
    RECT {
        left: width - 16 - 132 - 10 - 62,
        top: 18,
        right: width - 16 - 132 - 10,
        bottom: 46,
    }
}

/// 第 i 行（已扣掉滚动偏移）在客户区里的矩形。
fn row_rect(width: i32, i: i32, scroll: i32) -> RECT {
    let top = LIST_TOP + (i - scroll) * ROW_STRIDE;
    RECT {
        left: 16,
        top,
        right: width - 16,
        bottom: top + ROW_H,
    }
}

fn visible_rows(height: i32) -> i32 {
    ((height - LIST_TOP - 8) / ROW_STRIDE).max(0)
}

/// 鼠标落在第几行（考虑滚动），不在任何行上返回 -1。
fn row_at(app: &App, width: i32, pt: POINT) -> isize {
    if pt.y < LIST_TOP || pt.x < 16 || pt.x >= width - 16 {
        return -1;
    }
    let scroll = app.scroll.load(Ordering::Relaxed) as i32;
    let slot = (pt.y - LIST_TOP) / ROW_STRIDE;
    let in_gap = (pt.y - LIST_TOP) % ROW_STRIDE >= ROW_H;
    if in_gap {
        return -1;
    }
    let idx = scroll + slot;
    if (idx as usize) < app.rows.lock().unwrap().len() {
        idx as isize
    } else {
        -1
    }
}

/// 暗色化标题栏。
unsafe fn darken(hwnd: HWND) {
    let on: u32 = 1;
    let p = &on as *const u32 as *const core::ffi::c_void;
    if DwmSetWindowAttribute(hwnd, 20, p, 4) != 0 {
        DwmSetWindowAttribute(hwnd, 19, p, 4);
    }
}

/// 搜索框外框（自绘底 + 边框）。
fn search_frame_rect(width: i32) -> RECT {
    RECT {
        left: 16,
        top: SEARCH_TOP,
        right: width - 16,
        bottom: SEARCH_TOP + SEARCH_H,
    }
}

/// 把 EDIT 子控件摆进搜索框外框里（窗口缩放时跟着变）。
unsafe fn layout_search(hwnd: HWND, app: &App) {
    let h = app.search_hwnd.load(Ordering::Relaxed) as HWND;
    if h.is_null() {
        return;
    }
    // 投屏页整块区域都是画面/按钮，搜索框收起来免得盖在上面还抢键盘焦点
    ShowWindow(h, if app.page() == 2 { SW_HIDE } else { SW_SHOW });
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let f = search_frame_rect(rc.right);
    MoveWindow(
        h,
        f.left + 10,
        f.top + 3,
        (f.right - f.left - 20).max(60),
        (f.bottom - f.top - 6).max(12),
        1,
    );
}

/// 布局：夹住滚动位置、摆好搜索框并整窗重绘。
unsafe fn layout(hwnd: HWND) {
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let app = get_app(hwnd);
    if app.is_null() {
        return;
    }
    layout_search(hwnd, &*app);
    let max_scroll = max_scroll_for(&*app, rc.right, rc.bottom);
    let scroll = (*app).scroll.load(Ordering::Relaxed).min(max_scroll as isize);
    (*app).scroll.store(scroll, Ordering::Relaxed);
    InvalidateRect(hwnd, ptr::null(), 0);
}

/// 搜索框 EDIT 的子类过程：原过程画完文字后，若内容为空再叠一行暗色占位提示。
unsafe extern "system" fn search_edit_proc(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
    let orig: WNDPROC = std::mem::transmute(EDIT_ORIG_PROC.load(Ordering::Relaxed));
    let res = CallWindowProcW(orig, hwnd, msg, wp, lp);
    if msg == WM_PAINT && GetWindowTextLengthW(hwnd) == 0 {
        let hdc = GetDC(hwnd);
        if !hdc.is_null() {
            let mut rc: RECT = std::mem::zeroed();
            GetClientRect(hwnd, &mut rc);
            let old = SelectObject(hdc, ui_font() as *mut core::ffi::c_void);
            SetBkMode(hdc, TRANSPARENT as i32);
            SetTextColor(hdc, C_FAINT);
            let w = wide(SEARCH_PLACEHOLDER);
            let mut r = RECT {
                left: rc.left + 2,
                top: rc.top,
                right: rc.right - 2,
                bottom: rc.bottom,
            };
            DrawTextW(
                hdc,
                w.as_ptr(),
                -1,
                &mut r,
                DT_SINGLELINE | DT_VCENTER | DT_NOPREFIX,
            );
            SelectObject(hdc, old);
            ReleaseDC(hwnd, hdc);
        }
    }
    res
}

/// 读搜索框当前文字（EN_CHANGE 时同步进 App.search）。
unsafe fn search_text(h: HWND) -> String {
    let len = GetWindowTextLengthW(h);
    if len <= 0 {
        return String::new();
    }
    let mut buf = vec![0u16; len as usize + 1];
    let n = GetWindowTextW(h, buf.as_mut_ptr(), len + 1);
    String::from_utf16_lossy(&buf[..n.max(0) as usize])
}

unsafe fn get_app(hwnd: HWND) -> *const App {
    GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const App
}

fn max_scroll_for(app: &App, _width: i32, height: i32) -> i32 {
    let n = app.rows.lock().unwrap().len() as i32;
    (n - visible_rows(height)).max(0)
}

unsafe fn scroll_by(app: &App, hwnd: HWND, delta: i32) {
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let max = max_scroll_for(app, rc.right, rc.bottom) as isize;
    let cur = app.scroll.load(Ordering::Relaxed);
    let next = (cur + delta as isize).clamp(0, max);
    app.scroll.store(next, Ordering::Relaxed);
    InvalidateRect(hwnd, ptr::null(), 0);
}


unsafe fn paint(hwnd: HWND, app: &App) {
    let mut ps: PAINTSTRUCT = std::mem::zeroed();
    let hdc = BeginPaint(hwnd, &mut ps);
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let w = rc.right.max(1);
    let h = rc.bottom.max(1);

    // 双缓冲：自绘内容多，直接画到窗口上会闪
    let mem = CreateCompatibleDC(hdc);
    let bmp = CreateCompatibleBitmap(hdc, w, h);
    let old = SelectObject(mem, bmp as _);
    draw_main(mem, app, w, h);
    BitBlt(hdc, 0, 0, w, h, mem, 0, 0, SRCCOPY);
    SelectObject(mem, old);
    DeleteObject(bmp as _);
    DeleteDC(mem);

    EndPaint(hwnd, &ps);
}

unsafe fn draw_main(hdc: HDC, app: &App, w: i32, h: i32) {
    let full = RECT {
        left: 0,
        top: 0,
        right: w,
        bottom: h,
    };
    FillRect(hdc, &full, bg_brush());
    SetBkMode(hdc, TRANSPARENT as i32);

    // 标题
    text_in(
        hdc,
        "ClipBridge",
        RECT {
            left: 16,
            top: 8,
            right: w - 400,
            bottom: 44,
        },
        title_font(),
        C_INK,
        DT_SINGLELINE | DT_VCENTER,
    );

    // 副标题：已连接的设备名（手机报上来的名字；没连就写未连接）
    let (sub_text, sub_color) = {
        let connected = app.link.lock().unwrap().connected;
        if connected {
            // 一行状态写的是「现在有几台在用」，不是发送目标：选定了某一台时，
            // 这一行如果只写一个名字，看着就像「只连上了一台」，所以两台以上报台数。
            let online = app.peer_slots().len();
            let who = if online >= 2 {
                format!("{online} 台在线")
            } else {
                app.peer_label()
            };
            (format!("已连接 · {who}"), C_DIM)
        } else {
            ("未连接（手机连上后自动显示设备名）".to_string(), C_FAINT)
        }
    };
    text_in(
        hdc,
        &sub_text,
        RECT {
            left: 18,
            top: 44,
            right: w - 400,
            bottom: 72,
        },
        small_font(),
        sub_color,
        DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
    );

    // 构建戳贴在副标题同一行的右端：手机上出问题、或者怀疑「改了没生效」时，
    // 第一眼就能看出 PC 上跑的是哪一次构建（CI 是 ts-sha7，本地是 编译时刻-sha7）
    text_in(
        hdc,
        &format!("构建 {BUILD_STAMP}"),
        RECT {
            left: (w - 400 - 240).max(18),
            top: 44,
            right: w - 400,
            bottom: 72,
        },
        small_font(),
        C_FAINT,
        DT_SINGLELINE | DT_VCENTER | DT_RIGHT | DT_END_ELLIPSIS,
    );

    // 本机 ID：手机端配对要粘这一串，所以给个能看能复制的入口（点一下整串进剪贴板）
    let id_rc = id_chip_rect(w);
    let id = app.self_id();
    if !id.is_empty() {
        let hot = app.id_hover.load(Ordering::Relaxed) != 0;
        fill_round(
            hdc,
            id_rc,
            if hot { 0x0018_2A38 } else { C_PANEL },
            if hot { C_TEAL } else { C_BORDER },
            14,
        );
        text_in(
            hdc,
            &format!("ID {}", &id[..8.min(id.len())]),
            id_rc,
            small_font(),
            if hot { C_TEAL } else { C_DIM },
            DT_CENTER | DT_SINGLELINE | DT_VCENTER,
        );
    }

    // 页面切换：条目页 ↔ 日志页，同一个窗口里翻
    let on_log = app.page() == 1;
    let lg = log_chip_rect(w);
    fill_round(hdc, lg, C_PANEL, if on_log { C_TEAL } else { C_BORDER }, 14);
    text_in(
        hdc,
        if on_log { "返回" } else { "日志" },
        lg,
        small_font(),
        if on_log { C_TEAL } else { C_DIM },
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );

    // 状态徽标：单台报「直连/中继 + 延迟」；多台只报汇总（几台、各自走什么），
    // 具体某台的延迟写在「发给」那一行的胶囊上，不然根本分不清这个数字是谁的。
    let link = *app.link.lock().unwrap();
    let (label, fg, bg) = if !link.connected {
        ("未连接".to_string(), 0x0087_9584u32, 0x001E_2C39u32)
    } else if link.peers >= 2 {
        let n = link.peers;
        if link.direct_n == n {
            (format!("{n} 台 · 直连"), 0x00A6_E37Bu32, 0x002B_4314u32)
        } else if link.direct_n == 0 {
            (format!("{n} 台 · 中继"), 0x00B3_A496u32, 0x0023_1B14u32)
        } else {
            (format!("{n} 台 · 混合"), 0x005B_B9F5u32, 0x0012_324Au32)
        }
    } else if link.direct {
        let ms = link.rtt_ms;
        let (fg, bg) = if ms <= 60 {
            (0x00A6_E37Bu32, 0x002B_4314u32)
        } else if ms <= 160 {
            (0x005B_B9F5u32, 0x0012_324Au32)
        } else {
            (0x009A_9AFFu32, 0x001D_1D4Au32)
        };
        (format!("直连 · {}", fmt_rtt(ms)), fg, bg)
    } else {
        (
            format!("中继 · {}", fmt_rtt(link.rtt_ms)),
            0x00B3_A496u32,
            0x0023_1B14u32,
        )
    };
    let chip = badge_rect(w);
    fill_round(hdc, chip, bg, bg, 14);
    text_in(
        hdc,
        &label,
        chip,
        ui_font(),
        fg,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );

    // 投屏入口：点开进入投屏页（手机画面 + 键鼠控制）；投屏中显示琥珀色
    let on_mirror = app.page() == 2;
    let mr = mirror_chip_rect(w);
    fill_round(
        hdc,
        mr,
        if on_mirror { 0x0033_668A } else { C_PANEL },
        if on_mirror { C_AMBER } else { C_BORDER },
        14,
    );
    text_in(
        hdc,
        if app.mirror_state() == 2 { "投屏中" } else { "投屏" },
        mr,
        small_font(),
        if on_mirror { C_AMBER } else { C_DIM },
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );

    // 投屏页独占整块内容区：不画发送卡片 / 设备行 / 搜索 / 列表
    if on_mirror {
        draw_mirror(hdc, app, w, h);
        return;
    }

    // 一整张卡片就是发送入口：点它 = 挑文件，Ctrl+V = 直接粘剪贴板里的文本或图片
    let card = zone_rects(w);
    let hot = app.zone_hover.load(Ordering::Relaxed) != 0;
    fill_round(hdc, card, C_PANEL, if hot { C_AMBER } else { C_BORDER }, 10);
    paint_zone(
        hdc,
        card,
        hot,
        C_AMBER,
        "选择文件",
        "点这里挑文件；Ctrl+V 直接粘贴文本或图片，也能拖文件进来",
    );

    // 发送目标：连着多台手机时给胶囊选择（默认「全部」广播），只连一台就只做说明
    let peers = app.peer_slots();
    let target = app.target_peer();
    text_in(
        hdc,
        "发给",
        RECT {
            left: 18,
            top: PEER_TOP,
            right: 84,
            bottom: PEER_TOP + PEER_H,
        },
        small_font(),
        C_FAINT,
        DT_SINGLELINE | DT_VCENTER,
    );
    if peers.len() <= 1 {
        text_in(
            hdc,
            &format!("{}（{}）", app.peer_label(), if peers.is_empty() { "未连接" } else { "唯一在线设备" }),
            RECT {
                left: 66,
                top: PEER_TOP,
                right: w - 16,
                bottom: PEER_TOP + PEER_H,
            },
            small_font(),
            if peers.is_empty() { C_FAINT } else { C_DIM },
            DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
        );
    } else {
        for (id, label, rc) in peer_chips(app, w) {
            let on = match (&id, &target) {
                (None, None) => true,
                (Some(i), Some(t)) => i == t,
                _ => false,
            };
            fill_round(
                hdc,
                rc,
                if on { 0x002B_4314 } else { C_PANEL },
                if on { C_TEAL } else { C_BORDER },
                PEER_H,
            );
            text_in(
                hdc,
                &label,
                rc,
                small_font(),
                if on { 0x00A6_E37B } else { C_DIM },
                DT_CENTER | DT_SINGLELINE | DT_VCENTER,
            );
        }
        let hint = match &target {
            None => "广播给全部在线设备".to_string(),
            Some(id) => {
                let name = peers
                    .iter()
                    .find(|p| &p.id == id)
                    .map(|p| p.name.clone())
                    .unwrap_or_default();
                if name.is_empty() {
                    format!("只发给 {}", &id[..8.min(id.len())])
                } else {
                    format!("只发给 {name}")
                }
            }
        };
        text_in(
            hdc,
            &hint,
            RECT {
                // 提示跟胶囊同一行、贴右边：不再单占一行，免得和「全部条目」标题挤在一起
                left: w / 2 + 100,
                top: PEER_TOP,
                right: w - 16,
                bottom: PEER_TOP + PEER_H,
            },
            small_font(),
            C_FAINT,
            DT_SINGLELINE | DT_VCENTER | DT_RIGHT | DT_END_ELLIPSIS,
        );
    }

    // 搜索框外框：真正的文字输入在下面的 EDIT 子控件里，这里只画暗色底和 1px 边框
    let sf = search_frame_rect(w);
    fill_round(hdc, sf, C_PANEL, C_BORDER, 6);

    // 列表标题（两页共用同一块列表区）
    let log_page = app.page() == 1;
    let count = app.rows.lock().unwrap().len();
    let searching = !app.search.lock().unwrap().trim().is_empty();
    text_in(
        hdc,
        if log_page { "交换日志" } else { "全部条目" },
        RECT {
            left: 18,
            top: LIST_TOP - 30,
            right: w,
            bottom: LIST_TOP - 8,
        },
        small_font(),
        C_FAINT,
        DT_SINGLELINE,
    );
    let count_label = if searching {
        format!("命中 {count} 条")
    } else if log_page {
        // 日志页顺手报构建戳：排查「改了没生效」时第一眼就能确认手上跑的是哪一版
        format!("共 {count} 条文本 · 构建 {BUILD_STAMP}")
    } else {
        format!("共 {count} 条")
    };
    text_in(
        hdc,
        &count_label,
        RECT {
            left: 18,
            top: LIST_TOP - 30,
            right: w - 18,
            bottom: LIST_TOP - 8,
        },
        small_font(),
        C_FAINT,
        DT_SINGLELINE | DT_RIGHT,
    );

    // 有选中才有这枚「删除 N」：没选中时一个多余控件都不画
    if let Some(cr) = delete_chip_rect(app) {
        let label = format!("删除 {}", app.selection_len());
        fill_round(hdc, cr, C_PANEL, C_AMBER, 6);
        text_in(
            hdc,
            &label,
            RECT {
                left: cr.left,
                top: cr.top,
                right: cr.right,
                bottom: cr.bottom,
            },
            small_font(),
            C_AMBER,
            DT_SINGLELINE | DT_CENTER | DT_VCENTER,
        );
    }

    // 条目
    let scroll = app.scroll.load(Ordering::Relaxed) as i32;
    let hover = app.hover.load(Ordering::Relaxed) as i32;
    let rows = app.rows.lock().unwrap();
    if rows.is_empty() {
        text_in(
            hdc,
            if searching {
                "没有匹配的条目"
            } else if log_page {
                "还没有日志"
            } else {
                "还没有条目"
            },
            RECT {
                left: 16,
                top: LIST_TOP + 40,
                right: w - 16,
                bottom: LIST_TOP + 80,
            },
            ui_font(),
            C_FAINT,
            DT_CENTER | DT_SINGLELINE,
        );
        if !searching {
            text_in(
                hdc,
                "点上方卡片挑文件、按 Ctrl+V 粘文本或图片，或手机上复制 / 发文件",
                RECT {
                    left: 16,
                    top: LIST_TOP + 80,
                    right: w - 16,
                    bottom: LIST_TOP + 110,
                },
                small_font(),
                C_FAINT,
                DT_CENTER | DT_SINGLELINE,
            );
        }
    } else {
        for (i, row) in rows.iter().enumerate().skip(scroll.max(0) as usize) {
            let r = row_rect(w, i as i32, scroll);
            if r.top >= h {
                break;
            }
            let hot = hover == i as i32;
            let sel = app.is_selected(&row.key);
            let is_file = matches!(row.kind, RowKind::File { .. });
            let is_image = matches!(row.kind, RowKind::Image { .. });
            let is_failed = matches!(row.kind, RowKind::Failed { .. });
            // 方向配色和手机端一致：发=琥珀，收=青。静默走暗档、悬浮提亮，边框 1px。
            // 选中行不提亮边框、只换底色 + 保持满色，免得和「悬浮」两套高亮打架。
            let edge = if is_failed {
                if hot || sel { C_FAIL } else { C_FAIL_DIM }
            } else {
                match (row.outgoing, hot || sel) {
                    (true, true) => C_SEND,
                    (true, false) => C_SEND_DIM,
                    (false, true) => C_RECV,
                    (false, false) => C_RECV_DIM,
                }
            };
            let face = if sel {
                C_ROW_SEL
            } else if hot {
                C_ROW_HOVER
            } else {
                C_PANEL
            };
            fill_round(hdc, r, face, edge, 8);

            // 类型图标：文本=复制小方块，文件=文档，图片=缩略图
            let mut text_left = r.left + 40;
            if is_image {
                let path = match &row.kind {
                    RowKind::Image { path, .. } => path.clone(),
                    _ => PathBuf::new(),
                };
                if let Some(thumb) = app.thumb(&path, row.mtime) {
                    let box_ = RECT {
                        left: r.left + 11,
                        top: r.top + 6,
                        right: r.left + 45,
                        bottom: r.top + ROW_H - 6,
                    };
                    clipimg::draw_thumb(hdc, &thumb, box_);
                } else {
                    draw_doc(hdc, r.left + 15, r.top + (ROW_H - 15) / 2, C_DIM);
                }
                text_left = r.left + 54;
            } else {
                let icon_x = r.left + 15;
                let icon_y = r.top + (ROW_H - 15) / 2;
                if is_failed {
                    draw_warn(hdc, icon_x, icon_y, if hot { C_FAIL } else { C_FAIL_DIM });
                } else if is_file {
                    draw_doc(hdc, icon_x, icon_y, if hot { C_TEAL } else { C_DIM });
                } else {
                    draw_copy(hdc, icon_x, icon_y, if hot { C_TEAL } else { C_DIM });
                }
            }

            // 文件/图片行右侧留出「打开所在目录」图标的位置
            let folder_x = r.right - 16 - 18;
            let meta_right = if is_file || is_image { folder_x - 12 } else { r.right - 16 };

            text_in(
                hdc,
                &row.title,
                RECT {
                    left: text_left,
                    top: r.top + 6,
                    right: meta_right - 168,
                    bottom: r.bottom - 6,
                },
                ui_font(),
                if is_failed { C_FAIL } else { C_INK },
                DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
            );
            text_in(
                hdc,
                &row.meta,
                RECT {
                    left: meta_right - 232,
                    top: r.top + 6,
                    right: meta_right,
                    bottom: r.bottom - 6,
                },
                small_font(),
                C_FAINT,
                DT_SINGLELINE | DT_VCENTER | DT_RIGHT,
            );
            if is_file || is_image {
                draw_folder(hdc, folder_x, r.top + (ROW_H - 15) / 2, if hot { C_AMBER } else { C_DIM });
            }
        }
    }

    // 细滚动条：内容超出一屏才画
    let max_scroll = (rows.len() as i32 - visible_rows(h)).max(0);
    if max_scroll > 0 {
        let track = RECT {
            left: w - 8,
            top: LIST_TOP,
            right: w - 5,
            bottom: h - 8,
        };
        let tb = CreateSolidBrush(0x0023_2A31u32);
        FillRect(hdc, &track, tb);
        DeleteObject(tb as _);
        let track_h = track.bottom - track.top;
        let thumb_h = (track_h as f32 * visible_rows(h) as f32 / rows.len() as f32).max(28.0) as i32;
        let pos = (track_h - thumb_h) as f32 * scroll as f32 / max_scroll as f32;
        let thumb = RECT {
            left: track.left,
            top: track.top + pos as i32,
            right: track.right,
            bottom: track.top + pos as i32 + thumb_h,
        };
        let th = CreateSolidBrush(0x0050_3A28u32);
        FillRect(hdc, &thumb, th);
        DeleteObject(th as _);
    }
    drop(rows);

    // 图片预览：铺在列表之上、提示之下
    if let Some(p) = app.preview.lock().unwrap().as_ref() {
        draw_preview(hdc, p, w, h);
    }

    // 文本详情弹窗：铺在列表之上、提示之下
    if let Some(text) = app.detail_text() {
        draw_detail(hdc, app, &text, w, h);
    }

    // 失败详情：放在最后画，保证不会被别的面板压住
    if let Some(id) = *app.fail.lock().unwrap() {
        draw_fail(hdc, app, id, w, h);
    }

    // 浮动提示：复制成功之类，1.2 秒自动消失
    if let Some(text) = app.hint.lock().unwrap().clone() {
        // 药丸宽度跟着文字走，长路径也别撑破
        let tw = (text_natural_w(hdc, &text, small_font()) + 40).clamp(120, w - 80);
        let pill = RECT {
            left: (w - tw) / 2,
            top: h - 52,
            right: (w + tw) / 2,
            bottom: h - 20,
        };
        fill_round(hdc, pill, 0x002B_4314u32, C_TEAL, 16);
        text_in(
            hdc,
            &text,
            pill,
            small_font(),
            C_TEAL,
            DT_CENTER | DT_SINGLELINE | DT_VCENTER,
        );
    }
}

/// 把最新一帧同步进 DIB 缓存（仅 UI 线程调用）：同尺寸帧原地覆盖像素，尺寸变了才重建位图。
/// 返回投屏画面区矩形（也顺手把显示尺寸告诉解码线程，后续帧直接缩放到这个大小）。
unsafe fn mirror_sync_dib(app: &App, w: i32, h: i32) -> RECT {
    let vid = mirror_video_rect(app, w, h);
    app.set_mirror_target(
        (vid.right - vid.left).max(0) as u32,
        (vid.bottom - vid.top).max(0) as u32,
    );
    let ver = app.mirror_ver.load(Ordering::Relaxed);
    let frame = app.mirror_frame.lock().unwrap();
    if let Some(f) = frame.as_ref() {
        let mut cache = app.mirror_dib.lock().unwrap();
        let stale = match cache.as_ref() {
            Some((v, d)) => *v != ver || d.w != f.w as i32 || d.h != f.h as i32,
            None => true,
        };
        if stale {
            if let Some((_, old)) = cache.take() {
                old.destroy();
            }
            if let Some(dib) = clipimg::dib_from_bgra(f.w, f.h, &f.pixels) {
                *cache = Some((ver, dib));
            }
        } else if let Some((v, dib)) = cache.as_mut() {
            if clipimg::update_dib_bgra(dib, &f.pixels) {
                *v = ver;
            }
        }
    }
    vid
}

/// 投屏帧到达时只把画面区 1:1 贴到窗口上（不整窗重绘）。返回 false 表示需要走整窗重绘兜底。
unsafe fn paint_mirror_frame(hwnd: HWND, app: &App) -> bool {
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let vid = mirror_sync_dib(app, rc.right, rc.bottom);
    let vw = vid.right - vid.left;
    let vh = vid.bottom - vid.top;
    if vw <= 0 || vh <= 0 {
        return false;
    }
    let cache = app.mirror_dib.lock().unwrap();
    let Some((_, dib)) = cache.as_ref() else {
        return false;
    };
    if dib.w != vw || dib.h != vh {
        return false;
    }
    let hdc = GetDC(hwnd);
    if hdc.is_null() {
        return false;
    }
    clipimg::blit_thumb_at(hdc, dib, vid.left, vid.top);
    ReleaseDC(hwnd, hdc);
    UI_BLITS.fetch_add(1, Ordering::Relaxed);
    true
}

/// 图片预览：大图铺满面板、等比贴合；底部「复制」「打开目录」「关闭」。
/// 投屏页：空闲时给说明 + 「开始投屏」；等授权时提示去手机点通知；投屏中画画面并接收键鼠。
unsafe fn draw_mirror(hdc: HDC, app: &App, w: i32, h: i32) {
    let area = mirror_area(w, h);
    fill_round(hdc, area, C_PANEL, C_BORDER, 10);
    let state = app.mirror_state();
    let btn = mirror_btn_rect(w, h);

    if state == 2 {
        let vid = mirror_sync_dib(app, w, h);
        let cache = app.mirror_dib.lock().unwrap();
        if let Some((_, dib)) = cache.as_ref() {
            if dib.w == vid.right - vid.left && dib.h == vid.bottom - vid.top {
                clipimg::blit_thumb_at(hdc, dib, vid.left, vid.top);
            } else {
                clipimg::draw_thumb(hdc, dib, vid);
            }
        }
        drop(cache);

        // 底部提示 + 「停止投屏」
        text_in(
            hdc,
            "左键点按/拖动 · 按住左键=长按 · 右键=返回 · 长按右键=长按 · 滚轮=滚动",
            RECT {
                left: area.left + 16,
                top: area.bottom - 40,
                right: area.right - 236,
                bottom: area.bottom - 12,
            },
            small_font(),
            C_FAINT,
            DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
        );
        let stop = mirror_stop_rect(w, h);
        fill_round(hdc, stop, 0x0023_1B14, 0x005B_765A, 6);
        text_in(
            hdc,
            "停止投屏",
            stop,
            small_font(),
            C_AMBER,
            DT_CENTER | DT_SINGLELINE | DT_VCENTER,
        );
        let bo = mirror_blackout_rect(w, h);
        let bo_on = app.mirror_blackout();
        fill_round(
            hdc,
            bo,
            if bo_on { 0x002B_4314 } else { C_PANEL },
            if bo_on { C_TEAL } else { C_BORDER },
            6,
        );
        text_in(
            hdc,
            if bo_on { "点亮屏幕" } else { "手机黑屏" },
            bo,
            small_font(),
            if bo_on { C_TEAL } else { C_DIM },
            DT_CENTER | DT_SINGLELINE | DT_VCENTER,
        );
        return;
    }

    // 空闲 / 等待授权：居中说明 + 主按钮
    let cx = area.left + (area.right - area.left) / 2;
    let title = if state == 1 {
        "等待手机授权投屏…"
    } else {
        "投屏到电脑"
    };
    text_in(
        hdc,
        title,
        RECT {
            left: area.left + 20,
            top: area.top + 70,
            right: area.right - 20,
            bottom: area.top + 112,
        },
        title_font(),
        C_INK,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    let desc = if state == 1 {
        vec![
            "已向手机发出请求：在手机通知栏点「电脑请求查看 / 控制手机屏幕」",
            "并在系统弹框里允许录屏；首次还需要在手机设置里开启 ClipBridge 的无障碍服务",
        ]
    } else {
        vec![
            "点「开始投屏」后，手机会收到通知；在手机上点开并允许录屏即可",
            "电脑端可用键鼠操作：左键点按、拖拽滑动、右键返回、滚轮滚动、键盘输入文字",
            "手机需在「投屏到电脑」入口或通知里授权录屏，并开启无障碍服务用于点击/输入",
        ]
    };
    for (i, line) in desc.iter().enumerate() {
        text_in(
            hdc,
            line,
            RECT {
                left: area.left + 30,
                top: area.top + 128 + i as i32 * 26,
                right: area.right - 30,
                bottom: area.top + 128 + i as i32 * 26 + 24,
            },
            small_font(),
            C_DIM,
            DT_CENTER | DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
        );
    }
    let _ = cx;
    let label = if state == 1 { "取消请求" } else { "开始投屏" };
    let connected = app.link.lock().unwrap().connected;
    let enabled = state == 1 || connected;
    if enabled {
        fill_round(hdc, btn, 0x0033_668A, C_AMBER, 8);
    } else {
        fill_round(hdc, btn, C_SUNK, C_BORDER, 8);
    }
    text_in(
        hdc,
        label,
        btn,
        small_font(),
        if enabled { C_AMBER } else { C_FAINT },
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    if !connected && state == 0 {
        text_in(
            hdc,
            "手机端 ClipBridge 还没连上",
            RECT {
                left: area.left + 20,
                top: btn.bottom + 8,
                right: area.right - 20,
                bottom: btn.bottom + 32,
            },
            small_font(),
            C_FAINT,
            DT_CENTER | DT_SINGLELINE | DT_VCENTER,
        );
    }
}

unsafe fn draw_preview(hdc: HDC, p: &Preview, w: i32, h: i32) {
    let panel = preview_rect(w, h);
    let shadow = RECT {
        left: panel.left + 6,
        top: panel.top + 8,
        right: panel.right + 6,
        bottom: panel.bottom + 8,
    };
    fill_round(hdc, shadow, 0x000A_0F14, 0x000A_0F14, 10);
    fill_round(hdc, panel, C_PANEL, C_BORDER, 10);

    text_in(
        hdc,
        &format!("{} · {}×{}", p.name, p.src_w, p.src_h),
        RECT {
            left: panel.left + 16,
            top: panel.top + 12,
            right: panel.right - 90,
            bottom: panel.top + 42,
        },
        small_font(),
        C_INK,
        DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
    );
    text_in(
        hdc,
        "Esc 关闭",
        RECT {
            left: panel.right - 96,
            top: panel.top + 12,
            right: panel.right - 16,
            bottom: panel.top + 42,
        },
        small_font(),
        C_FAINT,
        DT_SINGLELINE | DT_VCENTER | DT_RIGHT,
    );

    let body = preview_body(panel);
    fill_round(hdc, body, C_SUNK, C_BORDER, 6);
    // 棋盘格就不铺了：深色底 + 居中等比，透明 PNG 的暗边在深色里也看不出来
    let saved = SaveDC(hdc);
    IntersectClipRect(hdc, body.left + 1, body.top + 1, body.right - 1, body.bottom - 1);
    clipimg::draw_thumb(hdc, &p.bmp, body);
    RestoreDC(hdc, saved);

    let (copy, dir, close) = preview_buttons(panel);
    fill_round(hdc, copy, 0x002B_4314, C_TEAL, 6);
    text_in(
        hdc,
        "复制",
        copy,
        small_font(),
        C_TEAL,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    fill_round(hdc, dir, C_PANEL, C_BORDER, 6);
    text_in(
        hdc,
        "打开目录",
        dir,
        small_font(),
        C_DIM,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    fill_round(hdc, close, C_PANEL, C_BORDER, 6);
    text_in(
        hdc,
        "关闭",
        close,
        small_font(),
        C_DIM,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
}

/// 文本详情：标题（行数/字数）+ 可滚动的正文 + 「复制」「关闭」。
unsafe fn draw_detail(hdc: HDC, app: &App, text: &str, w: i32, h: i32) {
    let panel = detail_rect(w, h);
    let lines = text.lines().count().max(1);
    let chars = text.chars().count();

    // 阴影 + 面板：深色底上再压一层更暗的描边，弹窗才「浮」得起来
    let shadow = RECT {
        left: panel.left + 6,
        top: panel.top + 8,
        right: panel.right + 6,
        bottom: panel.bottom + 8,
    };
    fill_round(hdc, shadow, 0x000A_0F14, 0x000A_0F14, 10);
    fill_round(hdc, panel, C_PANEL, C_BORDER, 10);

    text_in(
        hdc,
        &format!("文本 · {lines} 行 · {chars} 字"),
        RECT {
            left: panel.left + 16,
            top: panel.top + 12,
            right: panel.right - 16,
            bottom: panel.top + 42,
        },
        small_font(),
        C_DIM,
        DT_SINGLELINE | DT_VCENTER,
    );

    // 正文：先把整段算一遍高度，再按滚动量裁剪绘制
    let body = detail_body(panel);
    let pad = 12;
    let inner = RECT {
        left: body.left + pad,
        top: body.top + pad,
        right: body.right - pad,
        bottom: body.top + pad,
    };
    let mut measure = inner;
    let wide_text = wide(text);
    SelectObject(hdc, ui_font() as _);
    DrawTextW(
        hdc,
        wide_text.as_ptr(),
        -1,
        &mut measure,
        DT_WORDBREAK | DT_NOPREFIX | DT_CALCRECT,
    );
    let total_h = (measure.bottom - measure.top).max(1);
    let view_h = (body.bottom - body.top - pad * 2).max(1);
    let max_scroll = (total_h - view_h).max(0) as isize;
    app.detail_max.store(max_scroll, Ordering::Relaxed);
    let scroll = app
        .detail_scroll
        .load(Ordering::Relaxed)
        .clamp(-max_scroll, 0);

    fill_round(hdc, body, C_SUNK, C_BORDER, 6);
    let saved = SaveDC(hdc);
    IntersectClipRect(hdc, body.left + 1, body.top + 1, body.right - 1, body.bottom - 1);
    let draw = RECT {
        left: body.left + pad,
        top: body.top + pad + scroll as i32,
        right: body.right - pad,
        bottom: body.top + pad + scroll as i32 + total_h,
    };
    text_in(
        hdc,
        text,
        draw,
        ui_font(),
        C_INK,
        DT_WORDBREAK | DT_NOPREFIX | DT_EXPANDTABS,
    );
    RestoreDC(hdc, saved);

    if max_scroll > 0 {
        // 右侧一条细滚动条：只在内容超出一屏时出现
        let track = RECT {
            left: body.right - 6,
            top: body.top + 6,
            right: body.right - 3,
            bottom: body.bottom - 6,
        };
        fill_round(hdc, track, C_BORDER, C_BORDER, 2);
        let track_h = (track.bottom - track.top).max(1);
        let thumb_h = ((track_h as f32 * view_h as f32 / total_h as f32) as i32).clamp(18, track_h);
        let offset = ((-scroll) as f32 / max_scroll as f32 * (track_h - thumb_h) as f32) as i32;
        let thumb = RECT {
            left: track.left,
            top: track.top + offset.clamp(0, track_h - thumb_h),
            right: track.right,
            bottom: track.top + offset.clamp(0, track_h - thumb_h) + thumb_h,
        };
        fill_round(hdc, thumb, C_FAINT, C_FAINT, 2);
    }

    let (copy, close) = detail_buttons(panel);
    fill_round(hdc, copy, 0x002B_4314, C_TEAL, 6);
    text_in(
        hdc,
        "复制",
        copy,
        small_font(),
        C_TEAL,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    fill_round(hdc, close, C_PANEL, C_BORDER, 6);
    text_in(
        hdc,
        "关闭",
        close,
        small_font(),
        C_DIM,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );

    {
        text_in(
            hdc,
            if max_scroll > 0 {
                "滚轮翻页 · Esc 关闭"
            } else {
                "Esc 关闭"
            },
            RECT {
                left: copy.right + 12,
                top: copy.top,
                right: close.left - 12,
                bottom: copy.bottom,
            },
            small_font(),
            C_FAINT,
            DT_SINGLELINE | DT_VCENTER | DT_CENTER,
        );
    }
}

/// 顶部那张整卡：左侧图标 + 两行文案；悬浮时整卡泛一点底色。
unsafe fn paint_zone(hdc: HDC, rc: RECT, hot: bool, accent: u32, title: &str, hint: &str) {
    if hot {
        // 悬浮高亮：整卡单独铺一层更亮的底色
        let hl = RECT {
            left: rc.left + 2,
            top: rc.top + 2,
            right: rc.right - 2,
            bottom: rc.bottom - 2,
        };
        fill_round(hdc, hl, 0x0023_2A34u32, 0x0023_2A34u32, 9);
    }
    let ix = rc.left + 20;
    let iy = rc.top + 20;
    draw_folder_big(hdc, ix, iy, accent);
    // 右边挂一枚快捷键提示，把这张宽卡片撑起来，也顺手告诉用户 Ctrl+V 能用
    let label = "Ctrl+V";
    let cw = 20 + chip_text_w(label);
    let chip = RECT {
        left: rc.right - 20 - cw,
        top: rc.top + (rc.bottom - rc.top) / 2 - 12,
        right: rc.right - 20,
        bottom: rc.top + (rc.bottom - rc.top) / 2 + 12,
    };
    fill_round(hdc, chip, C_BG, if hot { accent } else { C_BORDER }, 12);
    text_in(
        hdc,
        label,
        chip,
        small_font(),
        if hot { accent } else { C_DIM },
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    text_in(
        hdc,
        title,
        RECT {
            left: ix + 32,
            top: rc.top + 14,
            right: chip.left - 16,
            bottom: rc.top + 44,
        },
        ui_font(),
        C_INK,
        DT_SINGLELINE | DT_VCENTER,
    );
    text_in(
        hdc,
        hint,
        RECT {
            left: ix + 32,
            top: rc.top + 44,
            right: chip.left - 16,
            bottom: rc.top + 65,
        },
        small_font(),
        if hot { accent } else { C_FAINT },
        DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
    );
}


/// 投递记录落盘：每行 `Row::key<TAB>标签`。只是给历史条目留个「当初发给了谁」。
fn save_delivered(path: &Path, map: &std::collections::HashMap<String, String>) {
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let mut out = String::new();
    for (k, v) in map {
        out.push_str(k);
        out.push('\t');
        out.push_str(&v.replace('\t', " "));
        out.push('\n');
    }
    let _ = std::fs::write(path, out);
}

fn load_delivered(path: &Path) -> std::collections::HashMap<String, String> {
    let mut map = std::collections::HashMap::new();
    let Ok(text) = std::fs::read_to_string(path) else {
        return map;
    };
    for line in text.lines() {
        let mut it = line.splitn(2, '\t');
        if let (Some(k), Some(v)) = (it.next(), it.next()) {
            if !k.is_empty() && !v.is_empty() {
                map.insert(k.to_string(), v.to_string());
            }
        }
    }
    map
}

fn fmt_rtt(ms: u64) -> String {
    if ms >= 1000 {
        format!("{:.1} s", ms as f64 / 1000.0)
    } else {
        format!("{ms} ms")
    }
}

// ---------- GDI 自绘小工具 ----------

unsafe fn fill_round(hdc: HDC, rc: RECT, fill: u32, edge: u32, radius: i32) {
    let brush = CreateSolidBrush(fill);
    let pen = CreatePen(PS_SOLID, 1, edge);
    let ob = SelectObject(hdc, brush as _);
    let op = SelectObject(hdc, pen as _);
    RoundRect(hdc, rc.left, rc.top, rc.right, rc.bottom, radius, radius);
    SelectObject(hdc, op);
    SelectObject(hdc, ob);
    DeleteObject(pen as _);
    DeleteObject(brush as _);
}

unsafe fn text_in(hdc: HDC, s: &str, mut rc: RECT, font: WPARAM, color: u32, flags: u32) {
    SelectObject(hdc, font as _);
    SetTextColor(hdc, color);
    let w = wide(s);
    DrawTextW(hdc, w.as_ptr(), -1, &mut rc, flags);
}

/// 文本行图标：两张叠纸（点一下就复制）。
unsafe fn draw_copy(hdc: HDC, x: i32, y: i32, color: u32) {
    let pen = CreatePen(PS_SOLID, 1, color);
    let old_pen = SelectObject(hdc, pen as _);
    SelectObject(hdc, GetStockObject(NULL_BRUSH as i32) as _);
    // 后面那张
    RoundRect(hdc, x + 4, y + 1, x + 15, y + 12, 4, 4);
    // 前面那张
    RoundRect(hdc, x + 1, y + 4, x + 12, y + 15, 4, 4);
    SelectObject(hdc, old_pen);
    DeleteObject(pen as _);
}

/// 文件行图标：一张文档（右上角折角）。
unsafe fn draw_doc(hdc: HDC, x: i32, y: i32, color: u32) {
    let pen = CreatePen(PS_SOLID, 1, color);
    let old_pen = SelectObject(hdc, pen as _);
    SelectObject(hdc, GetStockObject(NULL_BRUSH as i32) as _);
    let mut body = [
        POINT { x, y },
        POINT { x: x + 10, y },
        POINT { x: x + 15, y: y + 5 },
        POINT { x: x + 15, y: y + 15 },
        POINT { x, y: y + 15 },
    ];
    Polygon(hdc, body.as_mut_ptr(), 5);
    MoveToEx(hdc, x + 10, y, ptr::null_mut());
    LineTo(hdc, x + 10, y + 5);
    LineTo(hdc, x + 15, y + 5);
    SelectObject(hdc, old_pen);
    DeleteObject(pen as _);
}

/// 发送失败的警示图标：一个三角 + 中间的竖线，15×15 的框里画。
unsafe fn draw_warn(hdc: HDC, x: i32, y: i32, color: u32) {
    let pen = CreatePen(PS_SOLID, 1, color);
    let old_pen = SelectObject(hdc, pen as _);
    SelectObject(hdc, GetStockObject(NULL_BRUSH as i32) as _);
    let mut tri = [
        POINT { x: x + 7, y },
        POINT { x: x + 15, y: y + 14 },
        POINT { x, y: y + 14 },
    ];
    Polygon(hdc, tri.as_mut_ptr(), 3);
    MoveToEx(hdc, x + 7, y + 5, ptr::null_mut());
    LineTo(hdc, x + 7, y + 9);
    MoveToEx(hdc, x + 7, y + 11, ptr::null_mut());
    LineTo(hdc, x + 7, y + 12);
    SelectObject(hdc, old_pen);
    DeleteObject(pen as _);
}

/// 小文件夹图标（列表行右侧的「打开所在目录」按钮）。
unsafe fn draw_folder(hdc: HDC, x: i32, y: i32, color: u32) {
    let brush = CreateSolidBrush(color);
    let ob = SelectObject(hdc, brush as _);
    SelectObject(hdc, GetStockObject(NULL_PEN as i32) as _);
    let mut pts = [
        POINT { x, y: y + 2 },
        POINT { x: x + 6, y: y + 2 },
        POINT { x: x + 8, y: y + 5 },
        POINT { x: x + 16, y: y + 5 },
        POINT { x: x + 16, y: y + 14 },
        POINT { x, y: y + 14 },
    ];
    Polygon(hdc, pts.as_mut_ptr(), 6);
    SelectObject(hdc, ob);
    DeleteObject(brush as _);
}

/// 热区里的大文件夹图标（20×20）。
unsafe fn draw_folder_big(hdc: HDC, x: i32, y: i32, color: u32) {
    let brush = CreateSolidBrush(color);
    let ob = SelectObject(hdc, brush as _);
    SelectObject(hdc, GetStockObject(NULL_PEN as i32) as _);
    let mut pts = [
        POINT { x, y: y + 3 },
        POINT { x: x + 8, y: y + 3 },
        POINT { x: x + 10, y: y + 7 },
        POINT { x: x + 20, y: y + 7 },
        POINT { x: x + 20, y: y + 19 },
        POINT { x, y: y + 19 },
    ];
    Polygon(hdc, pts.as_mut_ptr(), 6);
    SelectObject(hdc, ob);
    DeleteObject(brush as _);
}

/// 列表数据：条目页 = 文本 + 文件；日志页 = 只有文本。返回是否有变化。
unsafe fn refresh_rows(app: &App, hwnd: HWND) -> bool {
    let log_page = app.page() == 1;
    let peer_in = app.peer_label_in();
    let mut rows: Vec<Row> = Vec::new();

    // 发送失败的置顶：这些是「我以为发出去了、对面其实没有」的，必须第一眼看到
    if !log_page {
        for f in app.fail_list() {
            rows.push(Row {
                key: format!("x{}", f.id),
                kind: RowKind::Failed { id: f.id },
                mtime: f.ts,
                outgoing: true,
                title: f.name.clone(),
                meta: format!("发送失败 · {}", fmt_time(f.ts)),
            });
        }
    }

    for it in app.items.lock().unwrap().iter() {
        let head: String = it
            .text
            .lines()
            .next()
            .unwrap_or("")
            .chars()
            .take(120)
            .collect();
        let key = format!("t{}", it.seq);
        // 收进来的用「来自 谁」，发出去的写「当初发给了谁」；两个都不跟当前选择漂移
        let outgoing = it.from.is_none();
        let meta_head = match &it.from {
            Some(from) => format!("来自 {from}"),
            None => match app.delivered_of(&key) {
                Some(w) => format!("发给 {w}"),
                None => "已发送".to_string(),
            },
        };
        rows.push(Row {
            key,
            kind: RowKind::Text {
                seq: it.seq,
                text: it.text.clone(),
            },
            mtime: it.mtime,
            outgoing,
            title: head.trim().replace('\t', " "),
            meta: {
                // 多行文本在列表里只露一行，补个行数，点开才是全文
                let lines = it.text.lines().count();
                if lines > 1 {
                    format!("{meta_head} · {lines} 行 · {}", fmt_time(it.mtime))
                } else {
                    format!("{meta_head} · {}", fmt_time(it.mtime))
                }
            },
        });
    }

    if !log_page {
        // 发出去的文件会被 watch_outbox 挪到 outbox/sent/，只扫 outbox 的话
        // 列表里一发完就消失，看起来就是「和手机端不同步」。三个目录都要扫。
        let sent_dir = app.outbox.join("sent");
        for (dir, outgoing) in [
            (&app.outbox, true),
            (&sent_dir, true),
            (&app.inbox, false),
        ] {
            let Ok(entries) = std::fs::read_dir(dir) else {
                continue;
            };
            for e in entries.flatten() {
                let path = e.path();
                let Ok(meta) = e.metadata() else { continue };
                if !meta.is_file() {
                    continue;
                }
                // 发送中的临时落盘文件不进列表
                let name = path
                    .file_name()
                    .map(|s| s.to_string_lossy().to_string())
                    .unwrap_or_default();
                if name.ends_with(".part") {
                    continue;
                }
                let mtime = meta
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_secs())
                    .unwrap_or(0);
                let key = format!("f{}", path.display());
                let who = app
                    .delivered_of(&format!("fname:{name}"))
                    .or_else(|| app.delivered_of(&key));
                rows.push(Row {
                    key,
                    kind: RowKind::File { path: path.clone() },
                    mtime,
                    outgoing,
                    title: name,
                    meta: format!(
                        "{} · {}",
                        human_size(meta.len()),
                        if outgoing {
                            match who {
                                Some(w) => format!("发给 {w}"),
                                None => "已发送".to_string(),
                            }
                        } else {
                            format!("来自 {peer_in}")
                        }
                    ),
                });
            }
        }
    }

    // 剪贴板图片：文件名 `out_<ms>_<w>x<h>.png` / `in_...`，方向和尺寸直接从名字读，
    // 不必为了列一行去解码 PNG。
    if let Ok(entries) = std::fs::read_dir(&app.images) {
        for e in entries.flatten() {
            let path = e.path();
            let Ok(meta) = e.metadata() else { continue };
            if !meta.is_file() {
                continue;
            }
            let name = path
                .file_name()
                .map(|s| s.to_string_lossy().to_string())
                .unwrap_or_default();
            if !name.ends_with(".png") {
                continue;
            }
            let outgoing = name.starts_with("out");
            let dims = name
                .trim_end_matches(".png")
                .rsplit('_')
                .next()
                .and_then(|d| d.split_once('x'))
                .and_then(|(w, h)| Some((w.parse::<u32>().ok()?, h.parse::<u32>().ok()?)));
            let mtime = meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_secs())
                .unwrap_or(0);
            let (w, h) = dims.unwrap_or((0, 0));
            let key = format!("i{}", path.display());
            let who = app
                .delivered_of(&format!("fname:{name}"))
                .or_else(|| app.delivered_of(&key));
            rows.push(Row {
                key,
                kind: RowKind::Image { path: path.clone() },
                mtime,
                outgoing,
                title: if w > 0 {
                    format!("图片 {w}×{h}")
                } else {
                    "图片".to_string()
                },
                meta: format!(
                    "{} · {} · {}",
                    human_size(meta.len()),
                    if outgoing {
                        match who {
                            Some(w) => format!("发给 {w}"),
                            None => "已发送".to_string(),
                        }
                    } else {
                        format!("来自 {peer_in}")
                    },
                    fmt_time(mtime)
                ),
            });
        }
    }

    // 失败行永远压在最上面（它们的时间戳可能比最新条目旧，但不能被淹掉）
    rows.sort_by(|a, b| {
        let fa = matches!(a.kind, RowKind::Failed { .. });
        let fb = matches!(b.kind, RowKind::Failed { .. });
        fb.cmp(&fa).then(b.mtime.cmp(&a.mtime))
    });
    // 搜索筛选：标题（文件名/首行）或文本全文包含关键字，忽略大小写；先筛后截断
    let q = app.search.lock().unwrap().trim().to_lowercase();
    if !q.is_empty() {
        rows.retain(|r| {
            if r.title.to_lowercase().contains(&q) {
                return true;
            }
            if let RowKind::Text { text, .. } = &r.kind {
                text.to_lowercase().contains(&q)
            } else {
                false
            }
        });
    }
    rows.truncate(200);
    // 选中集合只保留还存在的行：条目被别人删了/自己发完移走了，选中项不能赖着不走
    {
        let alive: std::collections::HashSet<&str> =
            rows.iter().map(|r| r.key.as_str()).collect();
        let mut set = app.selected.lock().unwrap();
        set.retain(|k| alive.contains(k.as_str()));
    }
    let mut cur = app.rows.lock().unwrap();
    // 条目变化才重排，免得每 2 秒把滚动位置顶掉
    let same = cur.len() == rows.len()
        && cur
            .iter()
            .zip(rows.iter())
            .all(|(a, b)| {
                a.title == b.title
                    && a.mtime == b.mtime
                    && a.meta == b.meta
                    && a.outgoing == b.outgoing
            });
    if same {
        return false;
    }
    *cur = rows;
    drop(cur);
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let max = max_scroll_for(app, rc.right, rc.bottom) as isize;
    let s = app.scroll.load(Ordering::Relaxed).min(max);
    app.scroll.store(s, Ordering::Relaxed);
    true
}

/// 日志窗口：文本条目一行一条（进列表前先清空，日志量不大，重排可接受）。

fn human_size(n: u64) -> String {
    const K: f64 = 1024.0;
    let f = n as f64;
    if f < K {
        format!("{n} B")
    } else if f < K * K {
        format!("{:.1} KB", f / K)
    } else if f < K * K * K {
        format!("{:.1} MB", f / K / K)
    } else {
        format!("{:.2} GB", f / K / K / K)
    }
}


/// 点一行：文本 → 复制到剪贴板；文件 → 点右侧文件夹图标打开所在目录，点其它地方打开文件。
/// 详情弹窗开着时的一次点击：按钮照做，面板外的空白处点一下就关。
unsafe fn click_detail(app: &App, hwnd: HWND, w: i32, h: i32, lp: LPARAM) {
    let pt = POINT {
        x: (((lp & 0xFFFF) as i16) as i32),
        y: (((lp >> 16) & 0xFFFF) as i16) as i32,
    };
    let panel = detail_rect(w, h);
    if !hit(&panel, pt) {
        app.close_detail();
        InvalidateRect(hwnd, ptr::null(), 0);
        return;
    }
    let (copy, close) = detail_buttons(panel);
    if hit(&copy, pt) {
        if let Some(text) = app.detail_text() {
            if write_clipboard(&text) {
                app.set_hint(&format!("已复制 · {} 字", text.chars().count()));
                app.close_detail();
            } else {
                app.set_hint("复制失败，剪贴板被占用");
            }
        }
        InvalidateRect(hwnd, ptr::null(), 0);
    } else if hit(&close, pt) {
        app.close_detail();
        InvalidateRect(hwnd, ptr::null(), 0);
    }
}

/// 详情正文按行滚动（一行约 21px，滚轮一格 3 行）。
unsafe fn scroll_detail(app: &App, hwnd: HWND, lines: i32) {
    let mut rc: RECT = std::mem::zeroed();
    GetClientRect(hwnd, &mut rc);
    let line_h = 21;
    let max_scroll = app.detail_max.load(Ordering::Relaxed).max(0) as isize;
    let cur = app.detail_scroll.load(Ordering::Relaxed);
    let next = (cur + (lines * line_h) as isize).clamp(-max_scroll, 0);
    if next != cur {
        app.detail_scroll.store(next, Ordering::Relaxed);
        InvalidateRect(hwnd, ptr::null(), 0);
    }
}

/// 失败面板底部三枚按钮：(重新发送, 打开位置, 忽略)
fn fail_buttons(panel: RECT) -> (RECT, RECT, RECT) {
    let h = 30;
    let top = panel.bottom - 16 - h;
    let retry = RECT {
        left: panel.left + 16,
        top,
        right: panel.left + 16 + 92,
        bottom: panel.bottom - 16,
    };
    let open = RECT {
        left: retry.right + 8,
        top,
        right: retry.right + 8 + 92,
        bottom: retry.bottom,
    };
    let close = RECT {
        left: panel.right - 16 - 76,
        top,
        right: panel.right - 16,
        bottom: retry.bottom,
    };
    (retry, open, close)
}

/// 一段文本单行排列要多宽（用来按内容定面板宽度）。
unsafe fn text_natural_w(hdc: HDC, s: &str, font: WPARAM) -> i32 {
    let mut rc = RECT {
        left: 0,
        top: 0,
        right: 0,
        bottom: 0,
    };
    let wide_text = wide(s);
    let old = SelectObject(hdc, font as _);
    DrawTextW(
        hdc,
        wide_text.as_ptr(),
        -1,
        &mut rc,
        DT_CALCRECT | DT_SINGLELINE | DT_NOPREFIX,
    );
    SelectObject(hdc, old);
    rc.right - rc.left
}

/// 量一段按宽度折行的文本有多高（画之前先把面板算准）。
unsafe fn text_h(hdc: HDC, s: &str, width: i32, font: WPARAM, flags: u32) -> i32 {
    let mut rc = RECT {
        left: 0,
        top: 0,
        right: width.max(1),
        bottom: 0,
    };
    let wide_text = wide(s);
    let old = SelectObject(hdc, font as _);
    DrawTextW(hdc, wide_text.as_ptr(), -1, &mut rc, flags | DT_CALCRECT);
    SelectObject(hdc, old);
    (rc.bottom - rc.top).max(1)
}

/// 失败详情：原始路径 + 大小/时间/次数/目标 + 原因。面板高度跟着内容走，不留空。
unsafe fn draw_fail(hdc: HDC, app: &App, id: u64, w: i32, h: i32) {
    let Some(f) = app.fail_of(id) else { return };
    let pad = 16;
    let meta = format!(
        "{} · {} · 已尝试 {} 次{}",
        human_size(f.size),
        fmt_time(f.ts),
        f.tries,
        if f.peer.is_empty() {
            String::new()
        } else {
            format!(" · 目标 {}", f.peer)
        }
    );
    let reason = format!("原因：{}", f.reason);
    // 宽度也按内容定：三行里最长的那个一行放下就行，太长的路径才折
    let natural = text_natural_w(hdc, &f.path, small_font())
        .max(text_natural_w(hdc, &meta, small_font()))
        .max(text_natural_w(hdc, &reason, small_font()));
    let pw = (natural + pad * 2 + 24).clamp(360, 620);
    let text_w = pw - pad * 2 - 24;
    let path_h = text_h(hdc, &f.path, text_w, small_font(), DT_WORDBREAK | DT_NOPREFIX).max(16);
    let reason_h = text_h(hdc, &reason, text_w, small_font(), DT_WORDBREAK | DT_NOPREFIX);
    // 标题 12+22 / 间隔 10 / 正文 / 间隔 12 / 按钮 30 / 底 16
    let body_h = 12 + 14 + 4 + path_h + 10 + 16 + 8 + reason_h + 12;
    let ph = (12 + 22 + 10 + body_h + 12 + 30 + 16).min((h - 90).max(220));
    let left = (w - pw) / 2;
    let top = ((h - ph) / 2 - 10).max(64);
    let panel = RECT {
        left,
        top,
        right: left + pw,
        bottom: top + ph,
    };
    *app.fail_box.lock().unwrap() = Some(panel);

    let shadow = RECT {
        left: panel.left + 6,
        top: panel.top + 8,
        right: panel.right + 6,
        bottom: panel.bottom + 8,
    };
    fill_round(hdc, shadow, 0x000A_0F14, 0x000A_0F14, 10);
    fill_round(hdc, panel, C_PANEL, C_BORDER, 10);

    text_in(
        hdc,
        &format!("发送失败 · {}", f.name),
        RECT {
            left: panel.left + pad,
            top: panel.top + 12,
            right: panel.right - pad,
            bottom: panel.top + 34,
        },
        ui_font(),
        C_FAIL,
        DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS,
    );

    let (retry, open, close) = fail_buttons(panel);
    let body = RECT {
        left: panel.left + pad,
        top: panel.top + 44,
        right: panel.right - pad,
        bottom: retry.top - 12,
    };
    fill_round(hdc, body, C_SUNK, C_BORDER, 6);

    let inner_l = body.left + 12;
    let inner_r = body.right - 12;

    text_in(
        hdc,
        "原始路径",
        RECT {
            left: inner_l,
            top: body.top + 12,
            right: inner_r,
            bottom: body.top + 26,
        },
        small_font(),
        C_FAINT,
        DT_SINGLELINE | DT_VCENTER,
    );
    text_in(
        hdc,
        &f.path,
        RECT {
            left: inner_l,
            top: body.top + 30,
            right: inner_r,
            bottom: body.top + 30 + path_h,
        },
        small_font(),
        C_INK,
        DT_WORDBREAK | DT_NOPREFIX,
    );

    let meta_top = body.top + 30 + path_h + 10;
    text_in(
        hdc,
        &meta,
        RECT {
            left: inner_l,
            top: meta_top,
            right: inner_r,
            bottom: meta_top + 16,
        },
        small_font(),
        C_DIM,
        DT_SINGLELINE | DT_END_ELLIPSIS,
    );

    let reason_top = meta_top + 24;
    text_in(
        hdc,
        &reason,
        RECT {
            left: inner_l,
            top: reason_top,
            right: inner_r,
            bottom: reason_top + reason_h,
        },
        small_font(),
        C_AMBER,
        DT_WORDBREAK | DT_NOPREFIX,
    );

    fill_round(hdc, retry, 0x002B_2214, C_FAIL, 6);
    text_in(
        hdc,
        "重新发送",
        retry,
        small_font(),
        C_FAIL,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    fill_round(hdc, open, C_PANEL, C_BORDER, 6);
    text_in(
        hdc,
        "打开位置",
        open,
        small_font(),
        C_DIM,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
    fill_round(hdc, close, C_PANEL, C_BORDER, 6);
    text_in(
        hdc,
        "忽略",
        close,
        small_font(),
        C_DIM,
        DT_CENTER | DT_SINGLELINE | DT_VCENTER,
    );
}
unsafe fn click_fail(app: &App, hwnd: HWND, w: i32, h: i32, lp: LPARAM) {
    let pt = POINT {
        x: (((lp & 0xFFFF) as i16) as i32),
        y: (((lp >> 16) & 0xFFFF) as i16) as i32,
    };
    // 面板高度按内容算，命中范围只能沿用上一帧画出来的几何
    let panel = (*app.fail_box.lock().unwrap()).unwrap_or_else(|| detail_rect(w, h));
    if !hit(&panel, pt) {
        app.close_fail();
        InvalidateRect(hwnd, ptr::null(), 0);
        return;
    }
    let id = *app.fail.lock().unwrap();
    let (retry, open, close) = fail_buttons(panel);
    if hit(&retry, pt) {
        if let Some(id) = id {
            let msg = app.retry_fail(id);
            app.set_hint(&msg);
            app.close_fail();
        }
        InvalidateRect(hwnd, ptr::null(), 0);
    } else if hit(&open, pt) {
        if let Some(f) = id.and_then(|id| app.fail_of(id)) {
            let path = PathBuf::from(&f.path);
            if path.exists() {
                open_in_explorer(hwnd, &path);
            } else {
                app.set_hint("原始文件已经不在了");
            }
        }
        InvalidateRect(hwnd, ptr::null(), 0);
    } else if hit(&close, pt) {
        if let Some(id) = id {
            app.dismiss_fail(id);
        }
        app.close_fail();
        InvalidateRect(hwnd, ptr::null(), 0);
    }
}

/// 在资源管理器里定位到这个文件。
unsafe fn open_in_explorer(hwnd: HWND, path: &Path) {
    let explorer = wide("explorer.exe");
    let args = format!("/select,\"{}\"", path.display());
    ShellExecuteW(
        hwnd,
        ptr::null(),
        explorer.as_ptr(),
        wide(&args).as_ptr(),
        ptr::null(),
        SW_SHOWNORMAL,
    );
}

/// 把图片文件塞进剪贴板（PNG/JPEG/WEBP/GIF 都认）。
unsafe fn copy_image_to_clip(app: &App, path: &Path) -> bool {
    match std::fs::read(path).ok().and_then(|b| clipimg::decode_any(&b)) {
        Some(bmp) => {
            if clipimg::write_clipboard(&bmp) {
                app.set_hint(&format!("已复制图片 {}×{}", bmp.w, bmp.h));
                true
            } else {
                app.set_hint("复制失败，剪贴板被占用");
                false
            }
        }
        None => {
            app.set_hint("这张图读不出来");
            false
        }
    }
}

/// 预览面板开着时的一次点击：按钮照做，面板外点一下就关。
unsafe fn click_preview(app: &App, hwnd: HWND, w: i32, h: i32, lp: LPARAM) {
    let pt = POINT {
        x: (((lp & 0xFFFF) as i16) as i32),
        y: (((lp >> 16) & 0xFFFF) as i16) as i32,
    };
    let panel = preview_rect(w, h);
    if !hit(&panel, pt) {
        app.close_preview();
        InvalidateRect(hwnd, ptr::null(), 0);
        return;
    }
    let (copy, dir, close) = preview_buttons(panel);
    if hit(&copy, pt) {
        let path = app.preview.lock().unwrap().as_ref().map(|p| p.path.clone());
        if let Some(path) = path {
            if copy_image_to_clip(app, &path) {
                app.close_preview();
            }
        }
        InvalidateRect(hwnd, ptr::null(), 0);
    } else if hit(&dir, pt) {
        let path = app.preview.lock().unwrap().as_ref().map(|p| p.path.clone());
        if let Some(path) = path {
            open_in_explorer(hwnd, &path);
        }
        InvalidateRect(hwnd, ptr::null(), 0);
    } else if hit(&close, pt) {
        app.close_preview();
        InvalidateRect(hwnd, ptr::null(), 0);
    }
}

unsafe fn activate_row(app: &App, hwnd: HWND, pt: POINT) {
    let idx = row_at(app, {
        let mut rc: RECT = std::mem::zeroed();
        GetClientRect(hwnd, &mut rc);
        rc.right
    }, pt);
    if idx < 0 {
        return;
    }
    let action = {
        let rows = app.rows.lock().unwrap();
        match rows.get(idx as usize).map(|r| &r.kind) {
            Some(RowKind::Text { text, .. }) => {
                if text.lines().count() > 1 {
                    // 多行文本点开先看，复制交给面板里的按钮 —— 免得一点就把几屏字灌进剪贴板
                    Some(Action::Detail(text.clone()))
                } else {
                    Some(Action::Copy(text.clone()))
                }
            }
            Some(RowKind::Failed { id }) => Some(Action::FailInfo(*id)),
            Some(RowKind::Image { path, .. }) => {
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                let r = row_rect(rc.right, idx as i32, app.scroll.load(Ordering::Relaxed) as i32);
                if pt.x >= r.right - 44 {
                    Some(Action::OpenDir(path.clone()))
                } else {
                    Some(Action::Preview(path.clone()))
                }
            }
            Some(RowKind::File { path, .. }) => {
                let mut rc: RECT = std::mem::zeroed();
                GetClientRect(hwnd, &mut rc);
                let r = row_rect(rc.right, idx as i32, app.scroll.load(Ordering::Relaxed) as i32);
                if pt.x >= r.right - 44 {
                    Some(Action::OpenDir(path.clone()))
                } else if is_image_path(path) {
                    // 后缀是图片的文件（手机发来的 jpg/heic 截图之类）也进预览，不甩给系统看图器
                    Some(Action::Preview(path.clone()))
                } else {
                    Some(Action::OpenFile(path.clone()))
                }
            }
            None => None,
        }
    };
    match action {
        Some(Action::Detail(t)) => {
            app.open_detail(&t);
            InvalidateRect(hwnd, ptr::null(), 0);
        }
        Some(Action::Copy(t)) => {
            if write_clipboard(&t) {
                app.set_hint("已复制到剪贴板");
            } else {
                app.set_hint("复制失败，剪贴板被占用");
            }
        }
        Some(Action::Preview(p)) => {
            app.open_preview(&p);
            InvalidateRect(hwnd, ptr::null(), 0);
            return;
        }
        Some(Action::FailInfo(id)) => {
            app.open_fail(id);
            InvalidateRect(hwnd, ptr::null(), 0);
            return;
        }
        Some(Action::OpenDir(p)) => open_in_explorer(hwnd, &p),
        Some(Action::OpenFile(p)) => {
            ShellExecuteW(
                hwnd,
                wide("open").as_ptr(),
                wide(&p.display().to_string()).as_ptr(),
                ptr::null(),
                ptr::null(),
                SW_SHOWNORMAL,
            );
        }
        None => {}
    }
}

enum Action {
    Copy(String),
    /// 多行文本：弹出详情面板，不直接复制
    Detail(String),
    /// 图片（含图片类型的文件）：弹出预览面板，复制放面板里
    Preview(PathBuf),
    OpenDir(PathBuf),
    OpenFile(PathBuf),
    /// 发送失败的文件：打开失败详情面板
    FailInfo(u64),
}

/// 把剪贴板里的东西发出去（不做后台监听，只有用户明确粘贴才发）。
/// 优先级：有文字发文字；没文字但剪贴板是张图，就转成 PNG 发图。
unsafe fn send_clipboard(app: &App, hwnd: HWND) {
    if let Some(text) = read_clipboard_text() {
        if !text.trim().is_empty() {
            let chars = text.chars().count();
            if app.send_text(text) {
                app.set_hint(&format!("已发送 {chars} 字到手机"));
            } else {
                app.set_hint("发送通道未就绪，稍后再试");
            }
            let _ = hwnd;
            return;
        }
    }
    match clipimg::read_clipboard() {
        Some(bmp) => match clipimg::encode_png(&bmp) {
            Some(png) => {
                let (w, h) = (bmp.w, bmp.h);
                // 协议单帧上限 16MB，留点余量：超了就让用户先缩一下，不要发出去才发现写帧失败
                if png.len() > 12 * 1024 * 1024 {
                    app.set_hint("图片太大（超过 12MB），先压缩再发");
                } else if app.send_image(png, w, h) {
                    app.set_hint(&format!("已发送图片 {w}×{h}"));
                } else {
                    app.set_hint("发送通道未就绪，稍后再试");
                }
            }
            None => app.set_hint("这张图转 PNG 失败"),
        },
        None => {
            // 读不出图时把剪贴板里现有的格式打到日志里，下次一看就知道是谁的格式没吃下
            let fmts = clipimg::describe_formats();
            println!("[clip] 没有可用的图，剪贴板格式: {fmts}");
            if fmts == "剪贴板被占用" {
                app.set_hint("剪贴板被别的程序占用，稍后再试");
            } else {
                app.set_hint("剪贴板里的图片格式不认识，换个方式复制再试");
            }
        }
    }
    let _ = hwnd;
}

pub fn read_clipboard_text() -> Option<String> {
    unsafe {
        if OpenClipboard(ptr::null_mut()) == 0 {
            return None;
        }
        let h = GetClipboardData(CF_UNICODETEXT as u32);
        if h.is_null() {
            CloseClipboard();
            return None;
        }
        let p = GlobalLock(h) as *const u16;
        if p.is_null() {
            CloseClipboard();
            return None;
        }
        let mut len = 0usize;
        while *p.add(len) != 0 {
            len += 1;
        }
        let text = String::from_utf16_lossy(std::slice::from_raw_parts(p, len));
        GlobalUnlock(h);
        CloseClipboard();
        Some(text)
    }
}

/// 选文件 → 塞进 outbox 立即发。
unsafe fn pick_file(app: &App) {
    let mut buf = [0u16; 4096];
    let mut ofn: OPENFILENAMEW = std::mem::zeroed();
    ofn.lStructSize = std::mem::size_of::<OPENFILENAMEW>() as u32;
    ofn.lpstrFile = buf.as_mut_ptr();
    ofn.nMaxFile = buf.len() as u32;
    let filter = "所有文件\0*.*\0\0";
    let filter_buf = wide_embed(filter);
    ofn.lpstrFilter = filter_buf.as_ptr();
    ofn.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;
    if GetOpenFileNameW(&mut ofn) == 0 {
        return;
    }
    let len = buf.iter().position(|c| *c == 0).unwrap_or(0);
    let path = String::from_utf16_lossy(&buf[..len]);
    app.queue_file(Path::new(&path)).ok();
}

/// 带 \0 分隔的字符串常量（lpstrFilter 要求 NUL 分隔，末尾双 NUL）。
fn wide_embed(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

unsafe fn show_tray_menu(hwnd: HWND, _app: &App) {
    let menu = CreatePopupMenu();
    AppendMenuW(menu, MF_STRING, CMD_OPEN, wide("打开窗口 (Ctrl+Alt+H)").as_ptr());
    AppendMenuW(
        menu,
        MF_STRING
            | if autostart_enabled() {
                MF_CHECKED
            } else {
                MF_UNCHECKED
            },
        CMD_AUTOSTART,
        wide("开机自启动").as_ptr(),
    );
    AppendMenuW(menu, MF_SEPARATOR, 0, ptr::null());
    AppendMenuW(menu, MF_STRING, CMD_QUIT, wide("退出").as_ptr());

    let mut pt: POINT = std::mem::zeroed();
    GetCursorPos(&mut pt);
    SetForegroundWindow(hwnd);
    let cmd = TrackPopupMenu(
        menu,
        TPM_LEFTALIGN | TPM_RIGHTBUTTON | TPM_RETURNCMD,
        pt.x,
        pt.y,
        0,
        hwnd,
        ptr::null(),
    );
    DestroyMenu(menu);
    if cmd != 0 {
        PostMessageW(hwnd, WM_COMMAND, cmd as usize, 0);
    }
}

/// 进入投屏页：把窗口调成手机屏幕比例（高取工作区约 88%，宽按手机宽高比换算），
/// 居中放到当前显示器；离开投屏页时恢复原来的窗口矩形（见 restore_window_after_mirror）。
unsafe fn fit_mirror_window(hwnd: HWND, app: &App) {
    let Some((fw, fh)) = app.mirror_dims() else {
        return;
    };
    if fw == 0 || fh == 0 {
        return;
    }
    let mut wr: RECT = std::mem::zeroed();
    if GetWindowRect(hwnd, &mut wr) == 0 {
        return;
    }
    let mut wp: WINDOWPLACEMENT = std::mem::zeroed();
    wp.length = std::mem::size_of::<WINDOWPLACEMENT>() as u32;
    let placed = GetWindowPlacement(hwnd, &mut wp) != 0;
    let was_max = placed && wp.showCmd == SW_SHOWMAXIMIZED as u32;
    let normal = if placed { wp.rcNormalPosition } else { wr };
    {
        let mut saved = app.saved_win.lock().unwrap();
        if saved.is_none() {
            // 只记第一次进投屏页前的正常窗口矩形（投屏中切去别的页再回来不覆盖）
            *saved = Some((normal, was_max));
        }
    }
    if was_max {
        ShowWindow(hwnd, SW_RESTORE);
    }
    let mon = windows_sys::Win32::Graphics::Gdi::MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
    let mut mi: MONITORINFO = std::mem::zeroed();
    mi.cbSize = std::mem::size_of::<MONITORINFO>() as u32;
    let has_mi = windows_sys::Win32::Graphics::Gdi::GetMonitorInfoW(mon, &mut mi) != 0;
    let (work_w, work_h) = if has_mi {
        (mi.rcWork.right - mi.rcWork.left, mi.rcWork.bottom - mi.rcWork.top)
    } else {
        (GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN))
    };
    // 客户区高 = 工作区 88%；视频区高 = 客户区高 - 96（标题 84 + 底部 12），
    // 客户区宽 = 视频宽（按手机宽高比）+ 32（左右各 16 留白），最窄 560 保证标题栏胶囊/底部按钮放得下
    let ch = ((work_h as f64 * 0.88) as i32).clamp(560, (work_h - 48).max(560));
    let video_h = (ch - 96).max(64) as i64;
    let cw = (video_h * fw as i64 / fh as i64 + 32)
        .clamp(560, (work_w as i64 * 60 / 100).max(560)) as i32;
    let mut r = RECT {
        left: 0,
        top: 0,
        right: cw,
        bottom: ch,
    };
    let style = WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN;
    AdjustWindowRectEx(&mut r, style, 0, 0);
    let ww = r.right - r.left;
    let wh = r.bottom - r.top;
    let (wx, wy) = if has_mi {
        (
            mi.rcWork.left + ((work_w - ww) / 2).max(0),
            mi.rcWork.top + ((work_h - wh) / 2).max(0),
        )
    } else {
        (0, 0)
    };
    SetWindowPos(hwnd, ptr::null_mut(), wx, wy, ww, wh, SWP_NOZORDER | SWP_NOACTIVATE);
    layout(hwnd);
}

/// 离开投屏页：恢复进投屏页之前的窗口大小（原来是最大化就重新最大化）。
unsafe fn restore_window_after_mirror(hwnd: HWND, app: &App) {
    let saved = app.saved_win.lock().unwrap().take();
    let Some((rect, was_max)) = saved else {
        return;
    };
    let w = (rect.right - rect.left).max(320);
    let h = (rect.bottom - rect.top).max(240);
    SetWindowPos(
        hwnd,
        ptr::null_mut(),
        rect.left,
        rect.top,
        w,
        h,
        SWP_NOZORDER | SWP_NOACTIVATE,
    );
    if was_max {
        ShowWindow(hwnd, SW_SHOWMAXIMIZED);
    }
    layout(hwnd);
}

unsafe fn show_history(app: &App) {
    let hwnd = app.hist_hwnd.load(Ordering::Relaxed) as HWND;
    if hwnd.is_null() {
        return;
    }
    ShowWindow(hwnd, SW_SHOW);
    ShowWindow(hwnd, SW_RESTORE);
    SetForegroundWindow(hwnd);
    SetFocus(hwnd);
}

/// 写系统剪贴板（双击日志用）。
pub fn write_clipboard(text: &str) -> bool {
    unsafe {
        if OpenClipboard(ptr::null_mut()) == 0 {
            return false;
        }
        EmptyClipboard();
        let data: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
        let bytes = data.len() * 2;
        let h = GlobalAlloc(GHND, bytes);
        if h.is_null() {
            CloseClipboard();
            return false;
        }
        let p = GlobalLock(h) as *mut u16;
        if p.is_null() {
            CloseClipboard();
            return false;
        }
        ptr::copy_nonoverlapping(data.as_ptr(), p, data.len());
        GlobalUnlock(h);
        let ok = SetClipboardData(CF_UNICODETEXT as u32, h) != ptr::null_mut();
        CloseClipboard();
        ok
    }
}

/// 图标资源 id，见 `windows/clipbridge.rc`：多尺寸 ico，16/32/48/256 都有，
/// 比运行时现画的单尺寸位图清晰（任务栏 16px、Alt+Tab 32px 各取所需）。
const APP_ICON_ID: usize = 1;

/// 优先取 exe 里嵌的图标资源；万一没编进去（比如本机没有 rc.exe），退回自绘。
unsafe fn app_icon(size: i32) -> HICON {
    let hinst = GetModuleHandleW(ptr::null());
    let h = LoadImageW(
        hinst,
        APP_ICON_ID as *const u16,
        IMAGE_ICON,
        size,
        size,
        LR_DEFAULTCOLOR,
    );
    if h.is_null() {
        make_icon(size)
    } else {
        h as HICON
    }
}

/// 自绘图标：和手机端 launcher 同款 —— 蓝色圆角方块 + 白色阶梯块。
/// 手机端 vector 用 108 视口，这里按比例缩放，两边看起来是同一个图标。
unsafe fn make_icon(size: i32) -> HICON {
    const BLUE: u32 = 0x00FF_6B2F; // #2F6BFF
    let screen = GetDC(ptr::null_mut());
    let hdc = CreateCompatibleDC(screen);
    let color = CreateCompatibleBitmap(screen, size, size);
    let old = SelectObject(hdc, color as _);

    let rc = RECT {
        left: 0,
        top: 0,
        right: size,
        bottom: size,
    };
    FillRect(hdc, &rc, bg_brush());

    // 蓝色圆角底（矢量里是直角方块，桌面图标按 Windows 习惯收个圆角）
    let bg = CreateSolidBrush(BLUE);
    let pen = CreatePen(PS_SOLID, 1, BLUE);
    let old_brush = SelectObject(hdc, bg as _);
    let old_pen = SelectObject(hdc, pen as _);
    let r = (size * 22 / 108).max(2);
    RoundRect(hdc, 0, 0, size, size, r, r);

    // 白色阶梯块：108 视口下的 (34,38)-(60,38)-(60,48)-(74,48)-(74,70)-(48,70)-(48,60)-(34,60)
    let s = |v: i32| (v * size / 108) as i32;
    let mut shape = [
        POINT { x: s(34), y: s(38) },
        POINT { x: s(60), y: s(38) },
        POINT { x: s(60), y: s(48) },
        POINT { x: s(74), y: s(48) },
        POINT { x: s(74), y: s(70) },
        POINT { x: s(48), y: s(70) },
        POINT { x: s(48), y: s(60) },
        POINT { x: s(34), y: s(60) },
    ];
    let white = CreateSolidBrush(0x00FF_FFFF);
    SelectObject(hdc, white as _);
    SelectObject(hdc, GetStockObject(NULL_PEN as i32) as _);
    Polygon(hdc, shape.as_mut_ptr(), 8);

    SelectObject(hdc, old_pen);
    SelectObject(hdc, old_brush);
    SelectObject(hdc, old);
    DeleteObject(white as _);
    DeleteObject(pen as _);
    DeleteObject(bg as _);

    // 单色掩码全 0 = 整块可见
    let mask_bits = vec![0u8; ((size as usize + 15) / 16) * 2 * size as usize];
    let mask = CreateBitmap(size, size, 1, 1, mask_bits.as_ptr() as *const core::ffi::c_void);
    let mut ii: ICONINFO = std::mem::zeroed();
    ii.fIcon = 1;
    ii.hbmColor = color;
    ii.hbmMask = mask;
    let icon = CreateIconIndirect(&ii);
    DeleteObject(color as _);
    DeleteObject(mask as _);
    DeleteDC(hdc);
    ReleaseDC(ptr::null_mut(), screen);
    icon
}

// ---------- 开机自启（HKCU\...\Run） ----------

const RUN_KEY: &str = "Software\\Microsoft\\Windows\\CurrentVersion\\Run";
const RUN_VALUE: &str = "ClipBridge";

unsafe fn open_run_key(write: bool) -> Option<windows_sys::Win32::System::Registry::HKEY> {
    use windows_sys::Win32::System::Registry::{
        RegOpenKeyExW, HKEY, HKEY_CURRENT_USER, KEY_QUERY_VALUE, KEY_SET_VALUE,
    };
    let sub = wide(RUN_KEY);
    let mut key: HKEY = ptr::null_mut();
    let access = if write { KEY_SET_VALUE } else { KEY_QUERY_VALUE };
    if RegOpenKeyExW(HKEY_CURRENT_USER, sub.as_ptr(), 0, access, &mut key) != 0 {
        return None;
    }
    Some(key)
}

pub fn autostart_enabled() -> bool {
    use windows_sys::Win32::System::Registry::{RegCloseKey, RegQueryValueExW, REG_SZ};
    unsafe {
        let Some(key) = open_run_key(false) else {
            return false;
        };
        let name = wide(RUN_VALUE);
        let mut ty = 0u32;
        let mut size = 0u32;
        let rc = RegQueryValueExW(
            key,
            name.as_ptr(),
            ptr::null(),
            &mut ty,
            ptr::null_mut(),
            &mut size,
        );
        RegCloseKey(key);
        rc == 0 && ty == REG_SZ && size > 0
    }
}

pub fn set_autostart(enable: bool) {
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegDeleteValueW, RegSetValueExW, REG_SZ,
    };
    unsafe {
        let Some(key) = open_run_key(true) else {
            return;
        };
        let name = wide(RUN_VALUE);
        if enable {
            let exe = std::env::current_exe().unwrap_or_default();
            let dir = std::env::var("CLIPBRIDGE_DIR").unwrap_or_else(|_| r"D:\ClipBridge".into());
            let cmd = format!("\"{}\" serve --dir \"{}\"", exe.display(), dir);
            let data = wide(&cmd);
            RegSetValueExW(
                key,
                name.as_ptr(),
                0,
                REG_SZ,
                data.as_ptr() as *const u8,
                (data.len() * 2) as u32,
            );
        } else {
            RegDeleteValueW(key, name.as_ptr());
        }
        RegCloseKey(key);
    }
}

// ---------- 小工具 ----------

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

/// 秒级时间戳 → "MM-DD HH:MM"（按东八区，避免引时区库）。
fn fmt_time(secs: u64) -> String {
    let local = secs + 8 * 3600;
    let days = (local / 86400) as i64;
    let sod = local % 86400;
    let (m, d) = civil_md(days);
    format!("{:02}-{:02} {:02}:{:02}", m, d, sod / 3600, (sod % 3600) / 60)
}

fn civil_md(z: i64) -> (u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (m, d)
}
