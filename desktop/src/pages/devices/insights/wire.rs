use super::*;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
pub(super) const HOSTS: [&str; 6] = ["ca", "gz", "seoul", "tw", "west", "nas"];

#[derive(Deserialize, Serialize, Clone)]
pub(super) struct Summary {
    pub v: u8,
    pub now: i64,
    pub state: String,
    pub latest: Option<Check>,
    pub events: Vec<Event>,
    pub cursor: i64,
}
#[derive(Deserialize, Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub(super) struct Check {
    pub checked: i64,
    pub scheduled: bool,
    pub hosts: Vec<Machine>,
    pub backups: Vec<Backup>,
    pub issues: Vec<String>,
    pub backup_at: Option<i64>,
    pub drill_at: Option<i64>,
    pub pg_drill_at: Option<i64>,
}
#[derive(Deserialize, Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub(super) struct Machine {
    pub id: String,
    pub reachable: bool,
    pub issues: Vec<String>,
    pub total: Option<u64>,
    pub free: Option<u64>,
    pub mem: Option<f64>,
    pub avail: Option<f64>,
    pub load: Option<f64>,
    pub logs: Option<f64>,
    pub journal: Option<f64>,
    pub cap: Option<f64>,
    pub checks: Option<u64>,
    pub containers: Option<u64>,
    pub pending: Option<u64>,
    pub rotated: Option<u64>,
    pub verified: Option<u64>,
    pub empty_books: Option<u64>,
    pub maintained_at: Option<i64>,
    pub freed_bytes: Option<u64>,
    pub retained: Option<u64>,
    pub defender: Option<Defender>,
    #[serde(default)]
    pub services: Vec<Service>,
}
#[derive(Deserialize, Serialize, Clone)]
pub(super) struct Service {
    pub id: String,
    pub state: String,
}
#[derive(Deserialize, Serialize, Clone)]
pub(super) struct Defender {
    pub running: bool,
    pub realtime: Option<bool>,
    pub working: Option<f64>,
    pub cpu: Option<f64>,
}
#[derive(Deserialize, Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub(super) struct Backup {
    pub host: String,
    pub group: String,
    pub mode: String,
    pub versions: u32,
    pub pending: u32,
    pub failed: bool,
    pub empty: bool,
    pub collected_at: Option<i64>,
    pub uploaded_at: Option<i64>,
    pub present_at: Option<i64>,
    pub verified_at: Option<i64>,
    pub drill_at: Option<i64>,
    pub days: Option<u32>,
    pub months: Option<u32>,
    pub keep: Option<u32>,
}
#[derive(Deserialize, Serialize, Clone)]
pub(super) struct Event {
    pub seq: i64,
    pub host: String,
    pub code: String,
    pub phase: String,
    pub since: i64,
    pub at: i64,
    pub service: Option<String>,
    pub group: Option<String>,
}
#[derive(Deserialize)]
pub(super) struct Page {
    pub v: u8,
    pub events: Vec<Event>,
    pub more: bool,
}
#[derive(Deserialize, Serialize)]
pub(super) struct History {
    pub v: u8,
    pub id: String,
    pub now: i64,
    pub points: Vec<Point>,
}
#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Point {
    pub checked: i64,
    pub state: String,
    pub load: Option<f64>,
    pub memory_pct: Option<f64>,
    pub disk_pct: Option<f64>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Nas {
    pub now: i64,
    pub name: String,
    pub mode: String,
    pub selected: String,
    pub routes: Vec<Route>,
    pub snapshot: Option<Snapshot>,
    pub stale: bool,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Route {
    pub id: String,
    pub name: String,
    pub online: bool,
    pub rtt_ms: u64,
    pub loss_percent: f64,
    pub last_seen: i64,
    pub local: bool,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Snapshot {
    pub captured_at: i64,
    pub total: u32,
    pub partial: bool,
    pub containers: Vec<Container>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Container {
    pub name: String,
    pub state: String,
    pub health: Option<String>,
    pub started_at: Option<i64>,
    pub restarts: Option<u64>,
    pub memory: Option<u64>,
    pub memory_limit: Option<u64>,
    pub rx: Option<u64>,
    pub tx: Option<u64>,
    pub cpu: Option<f64>,
}
#[derive(Deserialize)]
pub(super) struct Costs {
    pub at: i64,
    pub cached: bool,
    pub total: u32,
    pub skipped: u32,
    pub ms: u32,
    pub rows: Vec<Process>,
}
#[derive(Deserialize)]
pub(super) struct Process {
    pub name: String,
    pub cpu: f64,
    pub ram: u64,
    pub count: u32,
}

pub(super) fn host(id: &str) -> &str {
    match id {
        "ca" => "加州",
        "seoul" => "首尔",
        "gz" => "广州",
        "tw" => "台湾",
        "west" => "美西",
        "nas" => "飞牛 NAS",
        "fleet" => "全部设备",
        _ => id,
    }
}
pub(super) fn issue(code: &str) -> &str {
    match code {
        "offline" => "无法连接",
        "service" => "服务异常",
        "disk" => "磁盘空间",
        "memory" => "内存不足",
        "load" => "负载偏高",
        "log" => "日志异常",
        "backup_failed" => "备份失败",
        "backup_late" => "备份超时",
        "nas" => "NAS 异常",
        "duplicate" => "重复服务",
        "clock" => "时钟异常",
        "defender" => "防护异常",
        "container" => "容器异常",
        "maintenance" => "维护异常",
        "stale" => "数据中断",
        "other" => "其他问题",
        _ => code,
    }
}
pub(super) fn label(key: &str) -> &str {
    match key {
        "web" => "Web",
        "studio" => "创作室",
        "api" => "API",
        "monitor" => "监控",
        "identity" => "身份",
        "relay" => "中继",
        "music" => "音乐",
        "books" => "书库",
        "reader" => "阅读",
        "feeds" => "订阅",
        "database" => "数据库",
        "sync" => "同步",
        "notify" => "通知",
        "auth" => "授权",
        "meter" => "计量",
        "backup" => "备份",
        "containers" => "容器",
        "journal" => "日志",
        "scheduler" => "调度",
        "legacy" => "旧服务",
        "other" => "其他",
        "site" => "站点",
        "release" => "发布",
        "app" => "应用",
        "conf" => "配置",
        "packages" => "软件包",
        "rustdb" => "RustDB",
        "capy" => "Capy",
        "library" => "书库",
        "rss" => "RSS",
        "apps" => "应用数据",
        "account" => "账号",
        "usage" => "用量",
        "daily" => "每日",
        "rights" => "权益",
        "book" => "书库",
        "change" => "按变化",
        "manual" => "手动",
        "up" | "running" => "运行中",
        "down" => "未运行",
        "unknown" => "未知",
        "unexpected" => "异常",
        "healthy" => "健康",
        "starting" => "启动中",
        "unhealthy" => "异常",
        "exited" => "已退出",
        "paused" => "已暂停",
        "dead" => "已停止",
        "restarting" => "重启中",
        "created" => "已创建",
        "removing" => "移除中",
        "auto" => "自动",
        "latency" => "延迟优先",
        "speed" => "速度优先",
        "stable" => "稳定优先",
        _ => key,
    }
}
impl Event {
    pub fn key(&self) -> (String, String, Option<String>, Option<String>) {
        (
            self.host.clone(),
            self.code.clone(),
            self.service.clone(),
            self.group.clone(),
        )
    }
    pub fn active(&self) -> bool {
        self.phase == "open"
    }
    pub fn title(&self) -> String {
        let mut title = format!("{} · {}", host(&self.host), issue(&self.code));
        for part in [&self.service, &self.group].into_iter().flatten() {
            title.push_str(" · ");
            title.push_str(label(part));
        }
        title
    }
    fn valid(&self) -> bool {
        self.seq > 0
            && valid_time(self.since)
            && valid_time(self.at)
            && self.since <= self.at
            && matches!(self.phase.as_str(), "open" | "recovered")
            && (HOSTS.contains(&self.host.as_str()) || self.host == "fleet")
            && valid_text(&self.code, 32)
            && [&self.service, &self.group]
                .into_iter()
                .flatten()
                .all(|s| valid_text(s, 40))
    }
}
impl Machine {
    pub fn available(&self) -> String {
        if !self.reachable || self.services.is_empty() {
            return "未知".into();
        }
        let mut ids: Vec<_> = self
            .services
            .iter()
            .filter(|s| s.state == "up")
            .map(|s| s.id.as_str())
            .collect();
        ids.sort_unstable();
        if ids.is_empty() {
            return "无已确认业务".into();
        }
        ids.into_iter().map(label).collect::<Vec<_>>().join("、")
    }

    pub fn reasons(&self, summary: &Summary) -> Vec<String> {
        let mut reasons = Vec::new();
        if !self.reachable {
            reasons.push("无法连接".to_string())
        }
        reasons.extend(self.issues.iter().map(|v| issue(v).to_string()));
        for s in &self.services {
            if s.state != "up" {
                reasons.push(format!("{} · {}", label(&s.id), label(&s.state)))
            }
        }
        reasons.extend(
            summary
                .events
                .iter()
                .filter(|e| {
                    e.active()
                        && e.host == self.id
                        && !e.service.as_ref().is_some_and(|id| {
                            self.services
                                .iter()
                                .any(|srv| &srv.id == id && srv.state != "up")
                        })
                        && !self.issues.contains(&e.code)
                })
                .map(Event::title),
        );
        reasons.sort();
        reasons.dedup();
        reasons
    }
}
impl Summary {
    pub fn validate(&self) -> Result<()> {
        let mut ids = std::collections::HashSet::new();
        if self.v != 1
            || !valid_time(self.now)
            || self.cursor < 0
            || !matches!(
                self.state.as_str(),
                "ok" | "stale" | "issue" | "waiting" | "unconfigured"
            )
            || self.events.len() > 2048
            || !self
                .events
                .iter()
                .all(|e| e.valid() && e.seq <= self.cursor)
            || self.latest.as_ref().is_some_and(|r| {
                !valid_time(r.checked)
                    || r.checked > self.now + 300
                    || r.hosts.len() > 6
                    || r.backups.len() > 512
                    || r.hosts.iter().any(|h| {
                        !HOSTS.contains(&h.id.as_str())
                            || !ids.insert(h.id.clone())
                            || h.load.is_some_and(|v| v < 0. || h.id == "ca" && v > 100.)
                            || h.mem.is_some_and(|v| v < 0.)
                            || h.avail.is_some_and(|v| v < 0.)
                            || h.services.len() > 32
                            || h.services
                                .iter()
                                .any(|s| !valid_text(&s.id, 40) || !valid_text(&s.state, 20))
                            || h.issues.iter().any(|s| !valid_text(s, 40))
                            || h.free.zip(h.total).is_some_and(|(f, t)| f > t)
                    })
                    || r.backups.iter().any(|b| {
                        !HOSTS.contains(&b.host.as_str())
                            || !valid_text(&b.group, 40)
                            || !valid_text(&b.mode, 40)
                    })
                    || r.issues.iter().any(|i| !valid_text(i, 40))
            })
        {
            return Err(net::INVALID);
        }
        Ok(())
    }
    pub(super) fn resolve_events(&mut self) {
        self.events.sort_by_key(|e| std::cmp::Reverse(e.seq));
        let mut seen = std::collections::HashSet::new();
        self.events.retain(|e| seen.insert(e.key()));
        self.events.reverse();
    }
    pub fn stale(&self, elapsed: i64) -> bool {
        self.state == "stale"
            || self
                .latest
                .as_ref()
                .is_some_and(|r| self.now.saturating_add(elapsed) - r.checked > 5400)
    }
    pub fn status(&self, elapsed: i64) -> &'static str {
        if self.stale(elapsed) {
            return "巡检数据已过期";
        }
        let Some(r) = &self.latest else {
            return match self.state.as_str() {
                "unconfigured" => "尚未配置巡检",
                "issue" => "巡检需关注 · 未采样",
                _ => "等待首次巡检",
            };
        };
        if self.state == "issue"
            || self.events.iter().any(Event::active)
            || !r.issues.is_empty()
            || r.hosts.iter().any(|h| !h.reasons(self).is_empty())
            || r.backups.iter().any(|b| b.failed)
        {
            return "巡检需关注";
        }
        if self.state != "ok"
            || !r.scheduled
            || HOSTS.iter().any(|id| !r.hosts.iter().any(|h| &h.id == id))
        {
            return "等待完整巡检";
        }
        "巡检正常"
    }
}

pub(super) enum Request {
    Summary(Option<i64>),
    History(String),
    Nas,
    Delivery,
    Costs(String),
}
pub(super) enum Response {
    Summary(Summary, Vec<Event>),
    History(History),
    Nas(Nas),
    Delivery(delivery::Snapshot),
    Costs(String, Costs),
}
impl Nas {
    pub fn expired(&self, elapsed: i64) -> bool {
        self.stale
            || !self
                .routes
                .iter()
                .any(|r| r.id == self.selected && r.online)
            || self
                .snapshot
                .as_ref()
                .is_none_or(|s| !(0..=90).contains(&(self.now + elapsed - s.captured_at)))
    }
}

impl Request {
    pub async fn run(self, keys: Credentials) -> Result<Response> {
        match self {
            Self::Summary(cursor) => {
                let mut s: Summary = keys.insight("summary").await?;
                s.validate()?;
                s.resolve_events();
                let mut events = BTreeMap::new();
                // The snapshot is authoritative for open faults. Replay only resolved events
                // through this cursor, so races cannot resurrect a resolved fault.
                if let Some(mut after) = cursor.filter(|v| *v < s.cursor) {
                    for _ in 0..50 {
                        let p: Page = keys.insight(&format!("events/{after}")).await?;
                        if p.v != 1 || p.events.len() > 100 || p.more && p.events.is_empty() {
                            return Err(net::INVALID);
                        }
                        for e in p.events {
                            if !e.valid() || e.seq <= after {
                                return Err(net::INVALID);
                            }
                            after = e.seq;
                            if !e.active() && after <= s.cursor {
                                events.insert(after, e);
                            }
                        }
                        if !p.more || after >= s.cursor {
                            break;
                        }
                    }
                    if after < s.cursor {
                        return Err("事件回放未完成，请重新刷新");
                    }
                }
                Ok(Response::Summary(s, events.into_values().collect()))
            }
            Self::History(id) => {
                if !HOSTS.contains(&id.as_str()) {
                    return Err(net::INVALID);
                }
                let mut h: History = keys.insight(&format!("history/{id}")).await?;
                if h.v != 1
                    || h.id != id
                    || !valid_time(h.now)
                    || h.points.len() > 720
                    || h.points.iter().any(|p| {
                        !valid_time(p.checked)
                            || p.checked > h.now + 300
                            || !valid_text(&p.state, 24)
                            || p.load.is_some_and(|v| v < 0. || id == "ca" && v > 100.)
                            || [p.memory_pct, p.disk_pct]
                                .into_iter()
                                .flatten()
                                .any(|v| !(0.0..=100.).contains(&v))
                    })
                {
                    return Err(net::INVALID);
                }
                h.points.retain(|p| p.checked >= h.now - 2592000);
                // For duplicate timestamps keep the last observation, as on Android.
                h.points.reverse();
                h.points.sort_by_key(|p| p.checked);
                h.points.dedup_by_key(|p| p.checked);
                Ok(Response::History(h))
            }
            Self::Delivery => delivery::read(&keys).await.map(Response::Delivery),
            Self::Nas => {
                let n: Nas = keys.insight("nas").await?;
                if !valid_time(n.now)
                    || !valid_text(&n.name, 48)
                    || n.routes.is_empty()
                    || n.routes.len() > 12
                    || n.routes.iter().any(|r| {
                        !valid_text(&r.name, 48) || !(0.0..=100.).contains(&r.loss_percent)
                    })
                    || n.snapshot.as_ref().is_some_and(|s| {
                        !valid_time(s.captured_at)
                            || s.containers.len() > 256
                            || s.containers.len() > s.total as usize
                            || s.containers
                                .iter()
                                .any(|c| !valid_text(&c.name, 128) || c.cpu.is_some_and(|v| v < 0.))
                    })
                {
                    return Err(net::INVALID);
                }
                Ok(Response::Nas(n))
            }
            Self::Costs(id) => {
                if id != "seoul"
                    && !(id.len() == 17
                        && id.starts_with('n')
                        && id[1..].bytes().all(|b| b.is_ascii_hexdigit()))
                {
                    return Err("此设备不支持进程采样");
                }
                for _ in 0..15 {
                    let value: serde_json::Value = keys.insight(&format!("processes/{id}")).await?;
                    if value["waiting"] == true {
                        tokio::time::sleep(Duration::from_secs(2)).await;
                        continue;
                    }
                    let costs: Costs = serde_json::from_value(value).map_err(|_| net::INVALID)?;
                    if !valid_time(costs.at)
                        || costs.rows.len() > 18
                        || costs
                            .rows
                            .iter()
                            .any(|p| !valid_text(&p.name, 38) || !(0.0..=100.).contains(&p.cpu))
                    {
                        return Err(net::INVALID);
                    }
                    return Ok(Response::Costs(id, costs));
                }
                Err("等待主机采样超时，请核对采集器的进程授权")
            }
        }
    }
}
