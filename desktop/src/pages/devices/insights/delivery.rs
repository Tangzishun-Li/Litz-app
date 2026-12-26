//! Foreground, read-only NAS telemetry. Never deserialize an endpoint or cache the reply.
use super::*;
use crate::pages::music::delivery as evidence;

const OLDER: &str = "已拒绝迟到或回退的业务清单，请刷新";
pub(super) const DENIED: &str = "业务线路权限或服务已变化，请返回设备刷新授权";
const LIMIT: usize = 64 * 1024;
const MAX_TIME: i64 = 253_402_300_799;

// A downgraded server may send a phone challenge for an unknown path.
// Only the established desktop endpoint can confirm revocation.
fn denial(summary: Result<Report>) -> &'static str {
    match summary {
        Err(net::REVOKED) => net::REVOKED,
        _ => DENIED,
    }
}

pub(super) async fn read(keys: &Credentials) -> Result<Snapshot> {
    let mut response = net::send(keys.delivery_request()?).await?;
    match response.status().as_u16() {
        200 => (),
        204 => return Err("暂无业务线路数据"),
        401 | 403 => return Err(denial(keys.fetch().await)),
        404 | 405 | 501 => return Err("旧网关尚未提供业务线路，可单独查看网关与容器"),
        409 => return Err(OLDER),
        502 | 503 => return Err("业务快照暂不可读，请稍后刷新"),
        _ => return Err(net::INVALID),
    }
    if response.content_length().is_some_and(|n| n > LIMIT as u64) {
        return Err(net::INVALID);
    }
    let mut bytes = Vec::new();
    while let Some(part) = response.chunk().await.map_err(|_| net::INVALID)? {
        if bytes.len() + part.len() > LIMIT {
            return Err(net::INVALID);
        }
        bytes.extend_from_slice(&part);
    }
    let result: Snapshot = serde_json::from_slice(&bytes).map_err(|_| net::INVALID)?;
    result.valid().then_some(result).ok_or(net::INVALID)
}

#[derive(Deserialize)]
pub(super) struct Snapshot {
    version: u8,
    services: Vec<Service>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Service {
    service: String,
    revision: Option<i64>,
    expires_at: Option<i64>,
    observed_at: i64,
    started_at_ms: i64,
    selected: String,
    last_delivered: Option<String>,
    last_delivered_at: Option<i64>,
    switch_from: String,
    switch_to: String,
    switch_reason: String,
    switched_at: i64,
    routes: Vec<Route>,
    fallback: Option<Route>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Route {
    id: String,
    state: Option<String>,
    expires_at: Option<i64>,
    online: Option<bool>,
    rtt_ms: Option<i64>,
    kbps: Option<i64>,
    reads: i64,
    bytes: i64,
    delivered_bytes: i64,
    busy: bool,
    active_streams: i64,
}
impl Route {
    fn valid(&self, v2: bool, fallback: bool) -> bool {
        if !evidence::valid(&self.id)
            || (self.id == "fallback") != fallback
            || self.reads < 0
            || self.bytes < 0
            || self.delivered_bytes < 0
            || self.active_streams < 0
        {
            return false;
        }
        fallback
            || self.online.is_some()
                && self.rtt_ms.is_some_and(|n| n >= 0)
                && self.kbps.is_some_and(|n| n >= 0)
                && (!v2
                    || matches!(
                        self.state.as_deref(),
                        Some("active" | "testing" | "draining" | "revoked" | "expired")
                    ) && self.expires_at.is_some_and(|t| (0..=MAX_TIME).contains(&t)))
    }
    fn available(&self, at: i64) -> bool {
        self.state.as_deref() == Some("active")
            && self.expires_at.is_some_and(|t| t == 0 || t > at)
            && self.online == Some(true)
            && !self.busy
            && self.active_streams == 0
    }
}
fn reason(code: &str) -> Option<&'static str> {
    Some(match code {
        "initial" => "首次选择",
        "policy" => "策略调整",
        "failover" => "故障切换",
        "unavailable" => "线路不可用",
        "recovered" => "故障恢复",
        _ => return None,
    })
}
impl Service {
    fn valid(&self, v2: bool) -> bool {
        let music = self.service == "music";
        let code = |s: &str| s.is_empty() || evidence::valid(s) && (music || s != "fallback");
        let at = self.observed_at;
        let books = matches!(self.service.as_str(), "books" | "files");
        if !(music || books || v2 && self.service == "covers")
            || !valid_time(at)
            || !(1..=at * 1000 + 999).contains(&self.started_at_ms)
            || self.routes.len() > 12
            || self.routes.iter().enumerate().any(|(i, r)| {
                !r.valid(v2, false) || self.routes[..i].iter().any(|other| other.id == r.id)
            })
            || self
                .fallback
                .as_ref()
                .is_some_and(|r| !music || !r.valid(v2, true))
            || !self.selected.is_empty() && !self.routes.iter().any(|r| r.id == self.selected)
            || !code(&self.switch_from)
            || !code(&self.switch_to)
            || !(0..=at).contains(&self.switched_at)
        {
            return false;
        }
        if v2 {
            let (Some(rev), Some(end), Some(last), Some(t)) = (
                self.revision,
                self.expires_at,
                self.last_delivered.as_deref(),
                self.last_delivered_at,
            ) else {
                return false;
            };
            if rev < 0
                || !(0..=MAX_TIME).contains(&end)
                || (rev == 0) != (end == 0)
                || !code(last)
                || !(0..=at).contains(&t)
                || last.is_empty() != (t == 0)
            {
                return false;
            }
        }
        if self.switched_at == 0 {
            self.switch_from.is_empty()
                && self.switch_to.is_empty()
                && self.switch_reason.is_empty()
        } else {
            reason(&self.switch_reason).is_some()
                && !self.switch_to.is_empty()
                && self.switch_to != self.switch_from
                && (!self.switch_from.is_empty() || self.switch_reason == "initial")
                && (v2 || self.switch_to == self.selected)
        }
    }
    fn status(&self, v2: bool, at: i64) -> Option<&'static str> {
        if !(0..=90).contains(&(at - self.observed_at)) {
            Some("观测过期或时钟异常 · 仅历史")
        } else if !v2 || self.revision.unwrap_or(0) == 0 {
            Some("无授权清单 · 仅历史")
        } else if self.expires_at.unwrap_or(0) <= at {
            Some("清单已过期 · 仅历史")
        } else {
            None
        }
    }
    fn candidates(&self, v2: bool, at: i64) -> Vec<&str> {
        if self.status(v2, at).is_some() {
            return Vec::new();
        }
        self.routes
            .iter()
            .filter(|r| r.available(at))
            .map(|r| r.id.as_str())
            .collect()
    }
}
impl Snapshot {
    fn valid(&self) -> bool {
        matches!(self.version, 1 | 2)
            && (1..=4).contains(&self.services.len())
            && self.services.iter().enumerate().all(|(i, s)| {
                s.valid(self.version == 2)
                    && !self.services[..i]
                        .iter()
                        .any(|other| other.service == s.service)
            })
    }
}

struct Revision {
    revision: i64,
    at: i64,
    end: i64,
    active: BTreeMap<String, i64>,
}

#[derive(Default)]
pub(super) struct Panel {
    pub live: bool,
    pub showing: bool,
    data: Option<(Snapshot, i64, Instant)>,
    marks: BTreeMap<String, Revision>,
}
impl Panel {
    pub fn close(&mut self) {
        self.showing = false;
        self.data = None;
    }
    pub fn begin(&mut self) {
        self.showing = self.live;
        self.data = None;
    }
    pub fn receive(&mut self, snapshot: Snapshot) -> Result<()> {
        if !self.live || !self.showing || !snapshot.valid() {
            return Err(net::INVALID);
        }
        let mut next = BTreeMap::new();
        for s in &snapshot.services {
            let v2 = snapshot.version == 2;
            let revision = s.revision.filter(|_| v2).unwrap_or(0);
            let end = s.expires_at.unwrap_or(0);
            let active: BTreeMap<_, _> = s
                .routes
                .iter()
                .filter(|r| r.state.as_deref() == Some("active"))
                .map(|r| (r.id.clone(), r.expires_at.unwrap_or(0)))
                .collect();
            if let Some(old) = self.marks.get(&s.service) {
                let changed = active.iter().any(|(id, t)| old.active.get(id) != Some(t));
                if revision < old.revision || s.observed_at < old.at {
                    return Err(OLDER);
                }
                if revision == old.revision && revision > 0 && (end != old.end || changed) {
                    return Err(OLDER);
                }
            }
            let mark = Revision {
                revision,
                at: s.observed_at,
                end,
                active,
            };
            next.insert(s.service.clone(), mark);
        }
        self.marks.extend(next);
        self.data = Some((snapshot, now(), Instant::now()));
        Ok(())
    }

    pub fn show(&self, ui: &mut Ui, music: bool) {
        let Some((snapshot, received, when)) = &self.data else {
            return;
        };
        if !self.live || !self.showing {
            return;
        }
        ui.ctx().request_repaint_after(Duration::from_secs(1));
        let at = now().max(received + when.elapsed().as_secs() as i64);
        quiet(ui, "最近交付涵盖所有设备。本机仅显示近 90 秒的成功响应。");
        quiet(ui, "测速与业务流量分列，均非账单。");
        let names = [
            ("music", "音乐"),
            ("covers", "封面"),
            ("books", "书房下载"),
            ("files", "书库副本"),
        ];
        for (id, label) in names {
            tile(ui, |ui| {
                sub(ui, label);
                show_local(ui, id, music);
                match snapshot.services.iter().find(|s| s.service == id) {
                    Some(s) => s.show(ui, snapshot.version == 2, at),
                    None => quiet(ui, "网关未单独上报该业务"),
                }
            });
        }
    }
}

fn show_local(ui: &mut Ui, id: &str, music: bool) {
    use evidence::Kind;
    let proof = |kind| {
        if music {
            evidence::actual(kind).unwrap_or_else(|| "未知（无本次证据）".into())
        } else {
            "音乐已停用".into()
        }
    };
    match id {
        "music" => {
            quiet(ui, format!("当前歌曲 · {}", proof(Kind::Audio)));
            quiet(ui, format!("本机最近离线保存 · {}", proof(Kind::Save)));
        }
        "covers" => quiet(ui, format!("本次播放封面 · {}", proof(Kind::Cover))),
        _ => quiet(ui, "本机未观测该业务传输"),
    }
}

impl Service {
    fn show(&self, ui: &mut Ui, v2: bool, at: i64) {
        if let Some(status) = self.status(v2, at) {
            ui.colored_label(warn(ui), status);
        } else {
            let days = remaining(self.expires_at, at);
            quiet(ui, format!("清单 {} · {days}", self.revision.unwrap_or(0)));
        }
        let options = self.candidates(v2, at);
        let choice = if options.contains(&self.selected.as_str()) {
            self.selected.as_str()
        } else {
            "暂无"
        };
        ui.label(format!("下次传输推荐 · {choice}"));
        let last = self
            .last_delivered
            .as_deref()
            .filter(|s| v2 && !s.is_empty());
        if let Some(id) = last {
            let when = time(self.last_delivered_at);
            quiet(ui, format!("最近实际交付 · {id} · {when}"));
        } else {
            quiet(ui, "最近实际交付 · 未观测");
        }
        if let Some(why) = reason(&self.switch_reason) {
            let from = match self.switch_from.as_str() {
                "" => "起始",
                id => id,
            };
            let when = stamp(self.switched_at);
            quiet(ui, format!("{from} → {} · {why} · {when}", self.switch_to));
        } else {
            quiet(ui, "未记录实际切换");
        }
        let start = stamp(self.started_at_ms / 1000);
        let seen = stamp(self.observed_at);
        quiet(ui, format!("统计起点 {start} · 观测于 {seen}"));
        if options.is_empty() {
            quiet(ui, "此业务暂无可确认的替代线路");
        } else {
            quiet(ui, format!("候选与可用替代 · {}", options.join("、")));
        }
        for route in self.routes.iter().chain(&self.fallback) {
            ui.separator();
            route.show(ui, v2, at);
        }
    }
}

impl Route {
    fn show(&self, ui: &mut Ui, v2: bool, at: i64) {
        if self.id == "fallback" {
            ui.label("fallback · 旧音乐入口");
        } else {
            let end = self.expires_at.filter(|_| v2);
            let title = match self.state.as_deref().filter(|_| v2) {
                Some("revoked") => "授权已撤销",
                Some("expired") => "已失效",
                Some("draining") => "停止接单",
                Some("testing") => "新线路测试中",
                Some("active") if end.is_some_and(|t| t > 0 && t <= at) => "已失效",
                Some("active") => "已启用",
                _ => "历史观测",
            };
            let connection = match self.online {
                Some(true) => "在线",
                _ => "暂时离线",
            };
            let days = remaining(end, at);
            ui.label(format!("{} · {title} · {connection} · {days}", self.id));
            let delay = measure(self.rtt_ms, "ms");
            let rate = measure(self.kbps, "kbps");
            quiet(ui, format!("最近测速 {delay} · 吞吐 {rate}"));
        }
        let reads = self.reads;
        let bytes = self.bytes;
        let delivered = self.delivered_bytes;
        let streams = self.active_streams;
        let busy = if self.busy { " · 占用" } else { "" };
        quiet(ui, format!("读取 {reads} 次 · 读取量 {bytes} B"));
        quiet(
            ui,
            format!("业务交付 {delivered} B · {streams} 路在传{busy}"),
        );
    }
}

fn measure(value: Option<i64>, unit: &str) -> String {
    match value {
        Some(n) if n > 0 => format!("{n} {unit}"),
        _ => "未测".into(),
    }
}

fn remaining(value: Option<i64>, at: i64) -> String {
    match value {
        None | Some(0) => "到期日未知".into(),
        Some(end) if end <= at => "已到期".into(),
        Some(end) => format!("剩余 {} 天", (end - at + 86399) / 86400),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> Snapshot {
        serde_json::from_str(r#"{"version":2,"services":[{
            "service":"music","revision":12,"expiresAt":4600,"observedAt":1000,"startedAtMs":901000,
            "selected":"north","lastDelivered":"east","lastDeliveredAt":980,
            "switchFrom":"north","switchTo":"east","switchReason":"failover","switchedAt":970,
            "routes":[{"id":"north","state":"active","expiresAt":0,"online":true,"rttMs":28,
                "kbps":6400,"reads":6,"bytes":1024,"deliveredBytes":4000,"busy":false,"activeStreams":0},
                {"id":"east","state":"draining","expiresAt":7200,"online":true,"rttMs":40,
                "kbps":2300,"reads":1,"bytes":1024,"deliveredBytes":2048,"busy":true,"activeStreams":1}]
        }]}"#).unwrap()
    }

    #[test]
    fn actual_is_not_next_and_v1_is_only_history() {
        let mut data = sample();
        assert!(data.valid());
        let s = &mut data.services[0];
        assert_eq!(s.candidates(true, 1090), ["north"]);
        assert_eq!(s.last_delivered.as_deref(), Some("east"));
        assert_eq!(s.routes[0].delivered_bytes, 4000);
        assert!(s.candidates(true, 1091).is_empty());
        assert!(s.candidates(false, 1000).is_empty());
        s.routes[0].online = Some(false);
        assert!(s.candidates(true, 1000).is_empty());
        s.routes[0].online = Some(true);
        s.routes[0].expires_at = Some(1000);
        assert!(s.candidates(true, 1000).is_empty());
        s.routes[0].state = Some("other".into());
        assert!(!data.valid());
    }

    #[test]
    fn fresh_grant_only_and_rollback_cannot_revive_a_route() {
        let mut panel = Panel::default();
        panel.begin();
        assert!(!panel.showing);
        assert!(panel.receive(sample()).is_err());
        panel.live = true;
        panel.begin();
        let mut data = sample();
        data.services[0].routes[0].state = Some("revoked".into());
        panel.receive(data).unwrap();
        panel.close();
        assert!(panel.data.is_none());
        panel.begin();
        assert_eq!(panel.receive(sample()), Err(OLDER));
        let mut old = sample();
        old.services[0].revision = Some(11);
        assert_eq!(panel.receive(old), Err(OLDER));
        let mut fresh = sample();
        fresh.services[0].revision = Some(13);
        panel.receive(fresh).unwrap();
        panel.live = false;
        panel.close();
        assert!(panel.receive(sample()).is_err());
    }

    #[test]
    fn old_nas_grant_never_probes_delivery_or_loses_monitor_credentials() {
        let mut store = Store::memory();
        set_read_for_test(&mut store, "https://north.invalid", Some(&"r".repeat(43)));
        let mut devices = Devices::default();
        devices.restore(&mut store).unwrap();
        let mut summary = serde_json::json!({
            "version": 1, "generatedAt": now(), "device": "a".repeat(16),
            "grants": ["monitor", "nas"]
        });
        let report: Report = serde_json::from_value(summary.clone()).unwrap();
        report.checked().unwrap();
        assert!(!report.gateway_delivery);
        assert_eq!(denial(Ok(report.clone())), DENIED);
        assert_eq!(denial(Err(net::INVALID)), DENIED);
        assert_eq!(denial(Err(net::REVOKED)), net::REVOKED);
        devices.apply(&mut store, report).unwrap();
        devices.insights.go(View::Nas);
        devices.insights.queue(Request::Delivery);
        assert!(matches!(devices.insights.pending, Some(Request::Nas)));
        assert!(!devices.insights.delivery.live);
        assert!(!devices.revoked && devices.read.is_some());
        assert!(store.secret(READ_KEY).is_some());

        summary["gatewayDelivery"] = serde_json::json!(true);
        let mut report: Report = serde_json::from_value(summary).unwrap();
        devices.apply(&mut store, report.clone()).unwrap();
        devices.insights.queue(Request::Delivery);
        assert!(matches!(devices.insights.pending, Some(Request::Delivery)));
        let cached: Report =
            serde_json::from_value(serde_json::to_value(&report).unwrap()).unwrap();
        assert!(!cached.gateway_delivery);
        devices.apply(&mut store, cached).unwrap();
        assert!(devices.insights.pending.is_none());
        assert!(!devices.insights.delivery.showing);
        assert!(store.secret(READ_KEY).is_some());

        report.grants = Some(vec!["monitor".into()]);
        devices.apply(&mut store, report).unwrap();
        devices.insights.queue(Request::Delivery);
        assert!(devices.insights.pending.is_none());
        assert!(!devices.insights.delivery.live);
    }

    #[test]
    fn only_read_credentials_build_the_fixed_delivery_request() {
        let origin = "https://north.invalid".to_owned();
        let read = Credentials::Read {
            origin: origin.clone(),
            token: "a".repeat(43),
        };
        let req = read.delivery_request().unwrap().build().unwrap();
        assert_eq!(
            req.url().as_str(),
            "https://north.invalid/pulse-edge/gateway/delivery"
        );
        assert_eq!(req.method().as_str(), "GET");
        assert!(req.headers().contains_key("authorization"));
        let agent = Credentials::Agent {
            origin,
            token: "a".repeat(64),
        };
        assert!(agent.delivery_request().is_err());
    }
}
