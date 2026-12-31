//! Read-only device drill-down and operations center. No jobs own the UI store.
use super::gateway::Host;
use super::*;
use chrono::Timelike;
use egui::{vec2, Align, Frame, Layout};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
mod wire;
use wire::*;
mod center;
mod delivery;
mod details;
mod plots;
#[cfg(test)]
mod tests;

const KEY: &str = "devices.insights.v1";
const WEEK: i64 = 604800;
#[derive(Clone, Debug, Default, PartialEq, Eq, Hash)]
pub(super) enum View {
    #[default]
    List,
    Device(String),
    Ops,
    Trend,
    Backups,
    Events,
    Settings,
    Nas,
}
#[derive(Serialize, Deserialize, Clone)]
struct Prefs {
    enabled: bool,
    card: bool,
    floating: bool,
    notify: bool,
    important: bool,
    interval: u32,
    repeat: u32,
    windows: [String; 4],
}
impl Default for Prefs {
    fn default() -> Self {
        Self {
            enabled: false,
            card: true,
            floating: false,
            notify: false,
            important: false,
            interval: 30,
            repeat: 360,
            windows: Default::default(),
        }
    }
}
fn minute(text: &str) -> Option<u32> {
    let (h, m) = text.trim().split_once(':')?;
    if h.len() != 2 || m.len() != 2 || !h.bytes().chain(m.bytes()).all(|b| b.is_ascii_digit()) {
        return None;
    }
    let (h, m) = (h.parse::<u32>().ok()?, m.parse::<u32>().ok()?);
    (h < 24 && m < 60).then_some(h * 60 + m)
}
impl Prefs {
    fn valid(&self) -> bool {
        (15..=1440).contains(&self.interval)
            && (self.repeat == 0 || (30..=10080).contains(&self.repeat))
            && self.windows.chunks_exact(2).all(|p| {
                p.iter().all(|s| s.trim().is_empty()) || p.iter().all(|s| minute(s).is_some())
            })
    }
    fn inside(&self, i: usize, t: u32) -> bool {
        let (Some(a), Some(b)) = (minute(&self.windows[i]), minute(&self.windows[i + 1])) else {
            return false;
        };
        if a > b {
            t >= a || t < b
        } else {
            t >= a && t < b
        }
    }
}
#[derive(Default, Serialize, Deserialize)]
struct Cache {
    owner: String,
    #[serde(default)]
    device: Option<String>,
    grants: Vec<String>,
    prefs: Prefs,
    summary: Option<Summary>,
    received: i64,
    recovered: Vec<Event>,
    history: BTreeMap<String, History>,
    samples: BTreeMap<String, Vec<Reading>>,
    limits: BTreeMap<String, [u8; 3]>,
    notified: Vec<i64>,
    last_alert: i64,
    log: Vec<String>,
    #[serde(default)]
    pending_recovery: bool,
}
#[derive(Serialize, Deserialize, Clone, Copy)]
struct Reading {
    at: i64,
    values: [Option<f64>; 5],
}
impl Cache {
    fn record(&mut self, report: &Report) {
        let floor = report.generated_at - WEEK;
        self.samples.retain(|key, points| {
            points.retain(|p| p.at >= floor);
            report.nodes.iter().any(|h| h.id == *key) && !points.is_empty()
        });
        let capacity = (48000 / report.nodes.len().max(1)).min(10081);
        for h in &report.nodes {
            let Some(at) = h
                .measured_at
                .filter(|t| *t >= floor && *t <= report.generated_at)
            else {
                continue;
            };
            let r = &h.resources;
            let mut values = [h.cpu_percent, h.memory_percent, None, None, None];
            if report.allows("details") {
                values[2..].copy_from_slice(&[r.disk, r.rx, r.tx]);
            }
            if values.iter().all(Option::is_none) {
                continue;
            }
            let list = self.samples.entry(h.id.clone()).or_default();
            if list.last().is_some_and(|p| p.at >= at) {
                continue;
            }
            if list.last().is_some_and(|p| p.at / 60 == at / 60) {
                list.pop();
            }
            list.push(Reading { at, values });
            if list.len() > capacity {
                list.drain(..list.len() - capacity);
            }
        }
    }
    fn summary_at(&self, t: i64) -> Option<(&Summary, i64)> {
        self.summary.as_ref().map(|s| {
            (
                s,
                if t < self.received {
                    5401
                } else {
                    t - self.received
                },
            )
        })
    }
    fn note(&mut self, msg: &str) {
        self.log.insert(0, format!("{}  ·  {msg}", stamp(now())));
        self.log.truncate(48);
    }
    fn alert(&mut self, timestamp: i64, local_minute: u32) -> Option<(&'static str, bool)> {
        let p = &self.prefs;
        if !p.enabled || !p.notify {
            return None;
        }
        let summary = self.summary.as_ref()?;
        let mut open: Vec<_> = summary
            .events
            .iter()
            .filter(|e| e.active())
            .map(|e| e.seq)
            .collect();
        if summary.stale(0)
            && !summary
                .events
                .iter()
                .any(|e| e.active() && e.code == "stale")
        {
            open.push(-1)
        }
        let expected = p.inside(2, local_minute);
        let stale = |n: &i64| {
            *n == -1
                || summary
                    .events
                    .iter()
                    .any(|e| e.seq == *n && e.code == "stale")
        };
        let mut audible = open.clone();
        if expected {
            audible.retain(|n| !stale(n));
            self.notified.retain(|n| !stale(n));
        }
        let recovered = audible.is_empty()
            && (self.pending_recovery
                || (open.is_empty()
                    && !self.notified.is_empty()
                    && summary.status(0) == "巡检正常"));
        let due = audible.iter().any(|id| !self.notified.contains(id))
            || (!audible.is_empty()
                && p.repeat > 0
                && timestamp - self.last_alert >= i64::from(p.repeat) * 60);
        if !(due || recovered) {
            if !open.is_empty() && audible.is_empty() {
                self.note("预期离线时段，暂停断报提醒")
            }
            return None;
        }
        if p.inside(0, local_minute) {
            self.note("处于静默时段，未提醒");
            return None;
        }
        let high = p.important && !recovered;
        let msg = if recovered {
            "服务器巡检已恢复"
        } else if high {
            "重要故障 · 服务器巡检发现异常"
        } else {
            "服务器巡检发现异常"
        };
        self.pending_recovery = false;
        self.notified = audible;
        self.last_alert = timestamp;
        self.note(msg);
        Some((msg, high))
    }
}

#[derive(Default)]
pub(super) struct Insights {
    pub view: View,
    stack: Vec<View>,
    cache: Cache,
    editing: Option<Prefs>,
    cached: bool,
    task: Option<Job<Response>>,
    task_summary: bool,
    pending: Option<Request>,
    next: Option<Instant>,
    error: Option<&'static str>,
    host: String,
    metric: usize,
    range: usize,
    ops_metric: usize,
    delivery: delivery::Panel,
    selected: Option<i64>,
    by_service: bool,
    backup_issues: bool,
    nas: Option<Nas>,
    nas_received: Option<Instant>,
    costs: Option<(String, Costs)>,
    sort_cpu: bool,
}
fn identity(keys: &Credentials) -> String {
    match keys {
        Credentials::Read { origin, token } => {
            hex::encode(Sha256::digest(format!("{origin}\0{token}")))
        }
        _ => String::new(),
    }
}
impl Insights {
    pub fn restore(&mut self, store: &Store, keys: Option<&Credentials>) {
        let Some(keys) = keys else { return };
        let id = identity(keys);
        self.cache = store
            .get::<Cache>(KEY)
            .filter(|c| c.owner == id && c.prefs.valid())
            .unwrap_or_else(|| Cache {
                owner: id,
                ..Default::default()
            });
        self.cached = self.cache.summary.is_some();
        if self.cache.prefs.enabled && self.allows("ops") {
            self.schedule();
        }
    }
    pub fn clear(&mut self, store: &mut Store) {
        self.reset();
        store.remove(KEY);
    }
    pub fn reset(&mut self) {
        crate::pages::music::delivery::invalidate();
        *self = Self::default();
    }
    fn save(&self, store: &mut Store) {
        if !self.cache.owner.is_empty() {
            if store.put(KEY, &self.cache).is_err() {
                store.remove(KEY);
            }
        }
    }
    fn allows(&self, scope: &str) -> bool {
        self.cache.grants.iter().any(|g| g == scope)
    }
    pub(super) fn panel_grants(&self, keys: &Credentials, required: &[&str]) -> Option<bool> {
        let device = self.cache.device.as_deref()?;
        Some(
            matches!(keys, Credentials::Read { .. })
                && device.len() == 16
                && device
                    .bytes()
                    .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
                && self.cache.owner == identity(keys)
                && required.iter().all(|scope| self.allows(scope)),
        )
    }
    fn schedule(&mut self) {
        self.next =
            Some(Instant::now() + Duration::from_secs(u64::from(self.cache.prefs.interval) * 60));
    }
    // Stage a fresh grant boundary in the same Store::install as the bearer.
    // A restart before the first report must not forget the phone's choices.
    pub fn stage_access(
        store: &mut Store,
        keys: &Credentials,
        access: Option<gateway::Access>,
    ) -> std::result::Result<(), String> {
        if let Some(access) = access {
            let cache = Cache {
                owner: identity(keys),
                device: Some(access.device),
                grants: access.grants,
                ..Default::default()
            };
            store.put(KEY, &cache)
        } else {
            store.remove(KEY);
            Ok(())
        }
    }
    // A token never gains a category. Keep the receipt across restarts and
    // reject a legacy-shaped response after a scoped pairing.
    pub fn accepts(&self, r: &Report) -> bool {
        let device = r.device.as_deref().unwrap_or("legacy");
        if let Some(bound) = &self.cache.device {
            if bound != device {
                return false;
            }
        } else if self.cache.grants.is_empty() {
            return true;
        }
        match &r.grants {
            Some(grants) => grants.iter().all(|g| self.cache.grants.contains(g)),
            None => self.cache.grants.is_empty(),
        }
    }
    pub fn record(&mut self, store: &mut Store, keys: Option<&Credentials>, r: &Report) {
        if let Some(k) = keys {
            if self.cache.owner != identity(k) {
                self.clear(store);
                self.restore(store, Some(k));
            }
        }
        self.cache.device = Some(r.device.clone().unwrap_or_else(|| "legacy".into()));
        let grants = r.grants.clone().unwrap_or_default();
        let live = matches!(keys, Some(Credentials::Read { .. }))
            && r.device.is_some()
            && r.allows("nas")
            && r.gateway_delivery;
        if live && !self.delivery.live {
            crate::pages::music::delivery::authorize();
        } else if self.delivery.live && !live {
            if self.delivery.showing {
                self.cancel();
            }
            crate::pages::music::delivery::invalidate();
        }
        self.delivery.live = live;
        if !self.delivery.live || self.cache.grants != grants {
            self.delivery.close();
        }
        if self.cache.grants != grants {
            self.task = None;
            self.pending = None;
            self.nas = None;
            self.costs = None;
            if !r.allows("ops") {
                self.cache.summary = None;
                self.cache.history.clear();
                self.cache.recovered.clear();
                self.cache.log.clear();
                self.cache.notified.clear();
                self.cache.pending_recovery = false;
                self.cache.prefs.enabled = false;
                self.next = None;
            }
            if !r.allows("details") || !r.allows("monitor") {
                self.cache.samples.clear();
            }
            self.cache.grants = grants;
        }
        if matches!(&self.view, View::Device(id) if !r.nodes.iter().any(|h|h.id==*id)) {
            self.home();
        }
        if !r.allows("monitor") && r.grants.is_some() {
            self.cache.limits.clear();
        }
        self.cache.record(r);
        self.save(store);
    }
    fn cancel(&mut self) {
        self.task = None;
        self.pending = None;
        self.error = None;
    }
    fn home(&mut self) {
        self.delivery.close();
        self.cancel();
        self.view = View::List;
        self.stack.clear();
        self.costs = None;
        self.nas = None;
        self.editing = None;
    }
    pub fn back(&mut self) -> bool {
        if self.view == View::List {
            return false;
        }
        self.cancel();
        self.delivery.close();
        self.view = self.stack.pop().unwrap_or_default();
        self.selected = None;
        self.editing = None;
        if !matches!(self.view, View::Device(_)) {
            self.costs = None;
        }
        if self.view != View::Nas {
            self.nas = None
        }
        true
    }
    fn queue(&mut self, r: Request) {
        if matches!(r, Request::Delivery)
            && !(self.delivery.live && self.allows("nas") && self.view == View::Nas)
        {
            return;
        }
        self.cancel();
        if matches!(r, Request::Delivery) {
            self.delivery.begin();
        } else if matches!(r, Request::Nas) {
            self.delivery.close();
        }
        self.pending = Some(r);
    }
    fn summary_request(&self) -> Request {
        Request::Summary(self.cache.summary.as_ref().map(|s| s.cursor))
    }
    pub fn go(&mut self, view: View) {
        if self.view == view {
            return;
        }
        self.cancel();
        let tab = |v: &View| {
            matches!(
                v,
                View::Ops | View::Trend | View::Events | View::Backups | View::Settings
            )
        };
        if !(tab(&self.view) && tab(&view)) {
            if self.stack.len() >= 24 {
                self.stack.remove(1);
            }
            self.stack.push(self.view.clone());
        }
        self.delivery.close();
        self.view = view;
        self.selected = None;
        self.editing = None;
        self.costs = None;
        self.nas = None;
        match &self.view {
            View::Device(_) => {
                self.metric = 0;
                self.range = 0;
            }
            View::Nas if self.allows("nas") => self.queue(Request::Nas),
            View::Trend if self.cache.prefs.enabled && self.allows("ops") => {
                if self.host.is_empty() {
                    self.host = "seoul".into()
                }
                self.queue(Request::History(self.host.clone()))
            }
            View::Ops | View::Backups | View::Events
                if self.cache.prefs.enabled && self.allows("ops") =>
            {
                self.queue(self.summary_request())
            }
            _ => {}
        }
    }
    pub fn tick(
        &mut self,
        ctx: &egui::Context,
        cx: &mut Context<'_>,
        keys: Option<&Credentials>,
    ) -> Result<()> {
        let Some(keys) = keys else { return Ok(()) };
        if let Some(reply) = Job::poll(&mut self.task) {
            match reply {
                Err(net::REVOKED) => {
                    return Err(net::REVOKED);
                }
                Err(delivery::DENIED) => {
                    self.delivery.close();
                    self.delivery.live = false;
                    crate::pages::music::delivery::invalidate();
                    self.error = Some(delivery::DENIED);
                }
                Err(e) => {
                    self.error = Some(e);
                    if self.task_summary {
                        self.cached = true;
                    }
                    if self.cache.prefs.enabled {
                        self.cache.note(e);
                        self.save(cx.store);
                    }
                }
                Ok(Response::Summary(s, _))
                    if self.cache.summary.as_ref().is_some_and(|old| {
                        s.now < old.now
                            || s.latest
                                .as_ref()
                                .zip(old.latest.as_ref())
                                .is_some_and(|(new, prior)| new.checked < prior.checked)
                    }) =>
                {
                    self.cached = true;
                    self.error = Some("巡检报告早于上次记录，已保留原采样");
                    self.schedule();
                }
                Ok(Response::Summary(s, mut replay)) => {
                    self.cached = false;
                    if self
                        .cache
                        .summary
                        .as_ref()
                        .is_some_and(|old| old.cursor > s.cursor)
                    {
                        self.cache.recovered.clear();
                        self.cache.pending_recovery = false;
                        self.cache.notified.clear();
                    }
                    let local = Local::now();
                    let local_minute = local.hour() * 60 + local.minute();
                    if self.cache.prefs.notify
                        && replay.iter().any(|r| {
                            !(r.code == "stale" && self.cache.prefs.inside(2, local_minute))
                                && !s.events.iter().any(|e| e.active() && e.key() == r.key())
                        })
                    {
                        self.cache.pending_recovery = true;
                    }
                    replay.extend(s.events.iter().filter(|e| !e.active()).cloned());
                    replay.append(&mut self.cache.recovered);
                    replay.retain(|e| e.at >= s.now - 2592000);
                    replay.sort_by_key(|e| std::cmp::Reverse(e.seq));
                    let mut seen = std::collections::HashSet::new();
                    for e in s.events.iter().filter(|e| e.active()) {
                        seen.insert(e.key());
                    }
                    replay.retain(|e| seen.insert(e.key()));
                    replay.truncate(500);
                    self.cache.recovered = replay;
                    // Replaying the same server time must not renew a cached sample.
                    if self
                        .cache
                        .summary
                        .as_ref()
                        .is_none_or(|old| s.now > old.now)
                    {
                        self.cache.received = now();
                    }
                    self.cache.summary = Some(s);
                    if let Some((msg, high)) = self.cache.alert(now(), local_minute) {
                        cx.notice = Some(msg.into());
                        ctx.send_viewport_cmd(egui::ViewportCommand::RequestUserAttention(
                            if high {
                                egui::UserAttentionType::Critical
                            } else {
                                egui::UserAttentionType::Informational
                            },
                        ));
                    }
                    self.schedule();
                    self.save(cx.store);
                }
                Ok(Response::History(h)) => {
                    if self
                        .cache
                        .history
                        .get(&h.id)
                        .is_none_or(|old| h.now >= old.now)
                    {
                        self.cache.history.insert(h.id.clone(), h);
                        self.save(cx.store);
                    } else {
                        self.error = Some("已忽略较早的巡检趋势");
                    }
                }
                Ok(Response::Nas(data)) => {
                    if self.nas.as_ref().is_some_and(|old| {
                        data.now < old.now
                            || data
                                .snapshot
                                .as_ref()
                                .zip(old.snapshot.as_ref())
                                .is_some_and(|(new, prior)| new.captured_at < prior.captured_at)
                    }) {
                        self.error = Some("已忽略较早的 NAS 快照");
                    } else {
                        if self.nas.as_ref().is_none_or(|old| data.now > old.now) {
                            self.nas_received = Some(Instant::now());
                        }
                        self.nas = Some(data);
                    }
                }
                Ok(Response::Costs(id, costs)) => self.costs = Some((id, costs)),
                Ok(Response::Delivery(data)) => {
                    if self.view == View::Nas && self.delivery.live && self.delivery.showing {
                        self.error = self.delivery.receive(data).err();
                    }
                }
            }
        }
        let p = &self.cache.prefs;
        if p.enabled
            && self.allows("ops")
            && (p.notify
                || p.card
                || p.floating
                || matches!(
                    self.view,
                    View::Ops | View::Trend | View::Backups | View::Events
                ))
        {
            ctx.request_repaint_after(Duration::from_secs(30));
            if self.next.is_some_and(|i| Instant::now() >= i)
                && self.task.is_none()
                && self.pending.is_none()
            {
                self.queue(self.summary_request())
            }
        }
        if let Some(req) = self.pending.take() {
            let allowed = match &req {
                Request::Nas => self.allows("nas"),
                Request::Delivery => {
                    self.view == View::Nas
                        && self.delivery.live
                        && self.allows("nas")
                        && self.cache.owner == identity(keys)
                }
                Request::Costs(_) => self.allows("processes") && self.allows("monitor"),
                _ => self.allows("ops") && self.cache.prefs.enabled,
            };
            if allowed {
                self.error = None;
                self.task_summary = matches!(req, Request::Summary(_));
                if self.task_summary {
                    self.schedule()
                }
                let k = keys.clone();
                self.task = Some(Job::network(cx.store, ctx, async move { req.run(k).await }));
            } else {
                self.error = Some("尚未授予对应只读权限")
            }
        }
        Ok(())
    }
    fn status(&self) -> String {
        if !self.cache.prefs.enabled {
            return "未开启".into();
        }
        let Some((s, elapsed)) = self.cache.summary_at(now()) else {
            return "等待同步".into();
        };
        if self.cached && !s.stale(elapsed) {
            return "上次记录 · 待刷新".into();
        }
        s.status(elapsed).into()
    }
    fn loading(&mut self, ui: &mut Ui) {
        if self.task.is_some() || self.pending.is_some() {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label("正在读取…");
                if ui.button("取消").clicked() {
                    self.cancel()
                }
            });
        }
        if let Some(e) = self.error {
            error(ui, e)
        }
    }
    pub fn subpage(&mut self, ui: &mut Ui, cx: &mut Context<'_>, report: Option<&Report>) -> bool {
        match self.view.clone() {
            View::List => {
                if let Some(e) = self.error {
                    error(ui, e)
                }
                false
            }
            View::Device(id) => self.device(
                ui,
                cx,
                report.and_then(|r| r.nodes.iter().find(|h| h.id == id)),
                report.map_or(0, Report::reference),
                report.is_some_and(|r| r.cached),
            ),
            _ => {
                self.center(ui, cx);
                false
            }
        }
    }
    pub fn host_status(&self, id: &str) -> Option<&'static str> {
        if !self.cache.prefs.enabled {
            return None;
        }
        let (s, elapsed) = self.cache.summary_at(now())?;
        let host = s.latest.as_ref()?.hosts.iter().find(|h| h.id == id)?;
        Some(if s.stale(elapsed) {
            "巡检已过期"
        } else if self.cached {
            "巡检待刷新"
        } else if !host.reachable {
            "巡检不可达"
        } else if host.reasons(s).is_empty() {
            "巡检正常"
        } else {
            "巡检需关注"
        })
    }
    pub fn shortcuts(&mut self, ui: &mut Ui) {
        if ui.button("巡检与备份").clicked() {
            self.go(View::Ops)
        }
        if self.cache.prefs.enabled {
            let status = self.status();
            ui.colored_label(
                if status == "巡检正常" {
                    accent(ui)
                } else {
                    warn(ui)
                },
                status,
            );
            if ui.button("备份中心").clicked() {
                self.go(View::Backups)
            }
        }
        if ui.button("飞牛 NAS").clicked() {
            self.go(View::Nas)
        }
        if self.cache.prefs.enabled {
            if let Some(m) = self
                .cache
                .summary
                .as_ref()
                .and_then(|s| s.latest.as_ref())
                .and_then(|r| r.hosts.iter().find(|m| m.id == "nas"))
            {
                quiet(
                    ui,
                    format!(
                        "{}  ·  完整校验 {}",
                        center::capacity(m),
                        center::count(m.verified)
                    ),
                );
            }
        }
    }
}
fn quiet(ui: &mut Ui, text: impl Into<String>) {
    ui.label(
        RichText::new(text)
            .size(14.)
            .color(super::monitor::secondary(ui)),
    );
}
pub(super) fn warn(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(255, 187, 121)
    } else {
        Color32::from_rgb(166, 75, 20)
    }
}
fn time(at: Option<i64>) -> String {
    at.filter(|t| valid_time(*t))
        .map_or_else(|| "未记录".into(), stamp)
}
fn size(n: Option<u64>) -> String {
    let Some(n) = n else {
        return "未记录".into();
    };
    let mut v = n as f64;
    let mut unit = 0;
    while v >= 1024. && unit < 5 {
        unit += 1;
        v /= 1024.
    }
    format!("{v:.1} {}", ["B", "KiB", "MiB", "GiB", "TiB", "PiB"][unit])
}
fn value(n: Option<f64>, unit: &str) -> String {
    n.map_or_else(|| "未记录".into(), |v| format!("{v:.1}{unit}"))
}
fn row(ui: &mut Ui, key: &str, val: impl Into<String>) {
    let val = val.into();
    if ui.available_width() < 320. && key.chars().count() + val.chars().count() > 21 {
        quiet(ui, key);
        ui.label(val);
        return;
    }
    ui.horizontal_wrapped(|ui| {
        quiet(ui, key);
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ui.label(RichText::new(val).size(15.).strong());
        });
    });
}
fn choices(ui: &mut Ui, selected: &mut usize, labels: &[&str]) -> bool {
    let old = *selected;
    ui.horizontal_wrapped(|ui| {
        for (i, label) in labels.iter().enumerate() {
            ui.selectable_value(selected, i, *label);
        }
    });
    old != *selected
}

impl Devices {
    fn ops_entry(&mut self, view: View) -> bool {
        if self.pairing || self.form.is_some() || self.forget.is_some() {
            return false;
        }
        self.insights.home();
        self.insights.go(view);
        true
    }
    pub(crate) fn ops_settings(&mut self) {
        self.ops_entry(View::Settings);
    }
    pub(crate) fn ops_summary(&mut self, ui: &mut Ui) -> bool {
        let s = &self.insights;
        if !s.cache.prefs.enabled || !s.cache.prefs.card || !s.allows("ops") {
            return false;
        }
        ui.add_space(6.);
        let mut open = false;
        tile(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                mark_icon(ui, Mark::Server, accent(ui));
                sub(ui, "巡检与备份");
                quiet(ui, s.status());
                if let Some(summary) = &s.cache.summary {
                    let active = summary.events.iter().filter(|e| e.active()).count();
                    quiet(
                        ui,
                        format!(
                            "{active} 个活动事件  ·  {}",
                            time(summary.latest.as_ref().map(|r| r.checked))
                        ),
                    );
                }
                open = ui.button("查看巡检").clicked();
            });
        });
        open && self.ops_entry(View::Ops)
    }
    pub(crate) fn ops_widget(&mut self, ctx: &egui::Context, store: &mut Store) -> bool {
        let s = &mut self.insights;
        if !s.cache.prefs.enabled || !s.cache.prefs.floating || !s.allows("ops") {
            return false;
        }
        let mut open = false;
        let mut close = false;
        let mut refresh = false;
        ctx.show_viewport_immediate(
            egui::ViewportId::from_hash_of("litz-ops-widget"),
            egui::ViewportBuilder::default()
                .with_title("Litz · 巡检与备份")
                .with_inner_size([325., 150.])
                .with_min_inner_size([265., 135.])
                .with_always_on_top(),
            |widget, class| {
                if class == egui::ViewportClass::Embedded {
                    return;
                }
                close = widget.input(|i| i.viewport().close_requested());
                egui::CentralPanel::default().show(widget, |ui| {
                    sub(ui, s.status());
                    if let Some(summary) = &s.cache.summary {
                        let active = summary.events.iter().filter(|e| e.active()).count();
                        quiet(
                            ui,
                            format!(
                                "活动事件 {active}  ·  {}",
                                time(summary.latest.as_ref().map(|r| r.checked))
                            ),
                        );
                    }
                    ui.horizontal(|ui| {
                        open = ui.button("巡检与备份").clicked();
                        refresh = ui
                            .add_enabled(s.task.is_none(), egui::Button::new("刷新"))
                            .clicked();
                    });
                });
            },
        );
        if close {
            s.cache.prefs.floating = false;
            if let Some(p) = &mut s.editing {
                p.floating = false
            };
            s.save(store);
        }
        if refresh {
            s.queue(s.summary_request());
            ctx.request_repaint();
        }
        open && self.ops_entry(View::Ops)
    }
}
