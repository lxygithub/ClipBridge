//! 发送失败记录：谁、什么时候、哪个文件、为什么没发出去。
//!
//! 之前发送失败只有一行 `eprintln!`，写在 `serve.log` 里，界面上完全看不出来：
//! 手机掉线、Wi-Fi 断了、对端存储满了，用户只会觉得「发了但对面没有」。
//! 这里把失败落盘（`failed.json`），列表里单独一块置顶显示，点开能看原始路径、
//! 在资源管理器里定位、重新排队发送。
//!
//! 另外记一份 `origins.json`：outbox 里的副本是按名字去重的，失败时得知道
//! 它当初是从哪份文件拷过来的，否则「重新发送」只能对着一个临时副本发呆。

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use serde::{Deserialize, Serialize};

use crate::queue::now_secs;

/// 一条发送失败记录。
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Failed {
    /// 单调递增，界面上按它定位
    pub id: u64,
    /// 原始文件路径（用户选的那份；不是 outbox 里的副本）
    pub path: String,
    /// 文件名，和 outbox 里那份保持一致，成功发送时按它清记录
    pub name: String,
    pub size: u64,
    /// 最近一次失败的时间（重复失败只更新时间，不堆一串重复行）
    pub ts: u64,
    /// 失败原因，一行短句
    pub reason: String,
    /// 当时的目标设备名（多台时才知道是发给谁的）
    pub peer: String,
    pub tries: u32,
}

pub struct FailedStore {
    file: PathBuf,
    items: Mutex<Vec<Failed>>,
}

impl FailedStore {
    pub fn open(root: &Path) -> Self {
        let file = root.join("failed.json");
        let items: Vec<Failed> = std::fs::read_to_string(&file)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        Self {
            file,
            items: Mutex::new(items),
        }
    }

    pub fn list(&self) -> Vec<Failed> {
        self.items.lock().unwrap().clone()
    }

    pub fn get(&self, id: u64) -> Option<Failed> {
        self.items
            .lock()
            .unwrap()
            .iter()
            .find(|f| f.id == id)
            .cloned()
    }

    /// 记一次失败。同一个文件重复失败就更新原因/时间并把次数 +1。
    pub fn record(&self, path: &Path, name: &str, size: u64, reason: &str, peer: &str) -> u64 {
        let path_s = path.to_string_lossy().to_string();
        let mut items = self.items.lock().unwrap();
        let id = if let Some(old) = items.iter_mut().find(|f| f.path == path_s && f.name == name) {
            old.ts = now_secs();
            old.reason = reason.to_string();
            old.peer = peer.to_string();
            old.tries += 1;
            old.id
        } else {
            let id = items.iter().map(|f| f.id).max().unwrap_or(0) + 1;
            items.push(Failed {
                id,
                path: path_s,
                name: name.to_string(),
                size,
                ts: now_secs(),
                reason: reason.to_string(),
                peer: peer.to_string(),
                tries: 1,
            });
            id
        };
        // 只留最近 200 条：这是给人看的，不是流水账
        if items.len() > 200 {
            let drop_n = items.len() - 200;
            items.drain(0..drop_n);
        }
        self.save(&items);
        id
    }

    pub fn remove(&self, id: u64) -> Option<Failed> {
        let mut items = self.items.lock().unwrap();
        let idx = items.iter().position(|f| f.id == id)?;
        let gone = items.remove(idx);
        self.save(&items);
        Some(gone)
    }

    /// 文件最终发成功了：把它的失败记录清掉。
    pub fn remove_by_name(&self, name: &str) {
        let mut items = self.items.lock().unwrap();
        let before = items.len();
        items.retain(|f| f.name != name);
        if items.len() != before {
            self.save(&items);
        }
    }

    fn save(&self, items: &[Failed]) {
        if let Ok(s) = serde_json::to_string_pretty(items) {
            let tmp = self.file.with_extension("json.tmp");
            if std::fs::write(&tmp, s).is_ok() {
                let _ = std::fs::rename(&tmp, &self.file);
            }
        }
    }
}

/// outbox 副本名 → 原始路径。`queue_file` 时写入，失败记录靠它还原「这份是从哪来的」。
pub struct Origins {
    file: PathBuf,
    map: Mutex<HashMap<String, String>>,
}

impl Origins {
    pub fn open(root: &Path) -> Self {
        let file = root.join("origins.json");
        let map: HashMap<String, String> = std::fs::read_to_string(&file)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        Self {
            file,
            map: Mutex::new(map),
        }
    }

    pub fn put(&self, name: &str, src: &Path) {
        let mut map = self.map.lock().unwrap();
        map.insert(name.to_string(), src.to_string_lossy().to_string());
        // 只留最近的一批：够把近期失败记录的路径还原出来就行，别让它无限涨
        while map.len() > 500 {
            let Some(k) = map.keys().next().cloned() else { break };
            map.remove(&k);
        }
        if let Ok(s) = serde_json::to_string(&*map) {
            let _ = std::fs::write(&self.file, s);
        }
    }

    pub fn get(&self, name: &str) -> Option<PathBuf> {
        self.map.lock().unwrap().get(name).map(PathBuf::from)
    }

    pub fn forget(&self, name: &str) {
        let mut map = self.map.lock().unwrap();
        if map.remove(name).is_some() {
            if let Ok(s) = serde_json::to_string(&*map) {
                let _ = std::fs::write(&self.file, s);
            }
        }
    }
}
