//! 构建戳：让「手上这个 exe 是哪一版」一眼可见。
//!
//! - CI：workflow 里注入 `CLIPBRIDGE_BUILD=<ts>-<sha7>`，原样透传给 rustc；
//! - 本地：没注入就现场按「编译这一刻（北京时间）」生成 `yyyyMMdd-HHmm-<sha7>`，
//!   工作区有未提交改动再补 `-dirty`。
//!
//! 之前本地构建只有 "dev"，出问题时根本分不清跑的是哪天的二进制。

use std::process::Command;
use std::time::{SystemTime, UNIX_EPOCH};

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=src");
    println!("cargo:rerun-if-env-changed=CLIPBRIDGE_BUILD");

    if let Ok(v) = std::env::var("CLIPBRIDGE_BUILD") {
        let v = v.trim();
        if !v.is_empty() {
            println!("cargo:rustc-env=CLIPBRIDGE_BUILD={v}");
            return;
        }
    }

    let mut stamp = beijing_stamp();
    if let Some(sha) = git_short_sha() {
        stamp.push('-');
        stamp.push_str(&sha);
        if worktree_dirty() {
            stamp.push_str("-dirty");
        }
    } else {
        stamp.push_str("-dev");
    }
    println!("cargo:rustc-env=CLIPBRIDGE_BUILD={stamp}");
}

/// 现在这一刻的北京时间，格式和 CI 的 `stamp` job 对齐：`yyyyMMdd-HHmm`。
fn beijing_stamp() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
        + 8 * 3600; // UTC+8，不引 chrono，省一个依赖
    let days = secs.div_euclid(86_400);
    let sod = secs.rem_euclid(86_400);
    let (y, m, d) = civil_from_days(days);
    format!(
        "{:04}{:02}{:02}-{:02}{:02}",
        y,
        m,
        d,
        sod / 3600,
        (sod % 3600) / 60
    )
}

/// 天数（1970-01-01 起）→ (年, 月, 日)，Howard Hinnant 的算法，避开时区/日期库。
fn civil_from_days(z: i64) -> (i64, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097; // [0, 146096]
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365; // [0, 399]
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100); // [0, 365]
    let mp = (5 * doy + 2) / 153; // [0, 11]
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32; // [1, 31]
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32; // [1, 12]
    (if m <= 2 { y + 1 } else { y }, m, d)
}

fn git_short_sha() -> Option<String> {
    let out = Command::new("git")
        .args(["rev-parse", "--short=7", "HEAD"])
        .current_dir(env!("CARGO_MANIFEST_DIR"))
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let sha = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if sha.is_empty() {
        None
    } else {
        Some(sha)
    }
}

/// 有未提交的已跟踪改动就标 -dirty：这种二进制最容易被误当成正式版。
fn worktree_dirty() -> bool {
    Command::new("git")
        .args(["status", "--porcelain", "--untracked-files=no"])
        .current_dir(env!("CARGO_MANIFEST_DIR"))
        .output()
        .map(|o| !String::from_utf8_lossy(&o.stdout).trim().is_empty())
        .unwrap_or(false)
}
