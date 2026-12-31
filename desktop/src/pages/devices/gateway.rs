//! The desktop bearer and the collector bearer have disjoint endpoints and scopes.
//! A phone signing key, its session, PC1 and the sync service never enter this module.
use super::{
    meter::Sample,
    net::{self, Result, INVALID, REVOKED},
    valid_text, valid_time,
};
use reqwest::{Client, RequestBuilder};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

const BAD_ADDRESS: &str = "请填 HTTPS 域名，可带端口和 /pulse-edge，不能含账号、参数或其他路径";
const BAD_CODE: &str = "请填写手机生成的 20 位配对码，可用空格或短横线分隔";
const LOST: &str = "未收到有效配对结果，配对码可能已使用。请在手机核实后重新生成";
const BAD_TOKEN: &str = "凭据格式有误，桌面只读令牌应为 43 位";
const GATEWAY: &str = "/pulse-edge/desktop";
const COLLECTOR: &str = "/pulse-edge/agent";
const SCOPED_UNSUPPORTED: &str =
    "服务器不支持按设备选择只读范围，请先更新服务器；不会降级为全量授权";
const SCOPED_MISMATCH: &str = "服务器返回的授权范围与所选不一致，未保存连接";
pub(super) const GRANTS: [(&str, &str); 9] = [
    ("monitor", "设备负载"),
    ("usage", "AI 额度"),
    ("unread", "RSS 未读"),
    ("netease", "网易云读取"),
    ("details", "设备资源与趋势"),
    ("flow", "主机今日与累计流量"),
    ("processes", "按需读取进程占用"),
    ("ops", "巡检与备份记录"),
    ("nas", "NAS 线路与容器"),
];

pub(super) fn requires_monitor(key: &str) -> bool {
    matches!(key, "details" | "processes" | "flow")
}

pub(super) fn checked_grants(mut selected: Vec<String>) -> Result<Vec<String>> {
    if selected.len() > GRANTS.len()
        || selected
            .iter()
            .any(|g| !GRANTS.iter().any(|&(key, _)| key == g.as_str()))
        || selected
            .iter()
            .enumerate()
            .any(|(i, g)| selected[..i].contains(g))
    {
        return Err("请选择支持的只读范围（节点管理暂不支持）");
    }
    if selected.iter().any(|g| requires_monitor(g)) && !selected.iter().any(|g| g == "monitor") {
        return Err("查看资源、流量或进程占用时，请同时勾选「设备负载」");
    }
    selected.sort();
    Ok(selected)
}

pub(super) fn origin(text: &str) -> Result<String> {
    let raw = text.trim();
    let parsed = net::https(raw).ok_or(BAD_ADDRESS)?;
    let path = raw[8..].split_once('/').map_or("", |(_, p)| p);
    if raw.len() > 1024
        || parsed.query().is_some()
        || !matches!(path, "" | "pulse-edge" | "pulse-edge/")
    {
        return Err(BAD_ADDRESS);
    }
    Ok(parsed.origin().ascii_serialization())
}

#[derive(Clone, Copy, PartialEq, Eq, Default)]
pub(super) enum Mode {
    #[default]
    Pair,
    Token,
    Join,
}

pub(super) struct Pairing {
    pub origin: String,
    pub mode: Mode,
    code: String,
    scoped: bool,
    grants: Vec<String>,
}

impl Pairing {
    pub fn new(address: &str, raw: &str, mode: Mode) -> Result<Self> {
        Self::parse(address, raw, mode, false, Vec::new())
    }

    pub fn new_scoped(address: &str, raw: &str, mode: Mode, grants: &[String]) -> Result<Self> {
        if mode != Mode::Pair {
            return Self::new(address, raw, mode);
        }
        Self::parse(address, raw, mode, true, checked_grants(grants.to_vec())?)
    }

    fn parse(
        address: &str,
        raw: &str,
        mode: Mode,
        scoped: bool,
        grants: Vec<String>,
    ) -> Result<Self> {
        if raw.len() > 1200 {
            return Err(BAD_CODE);
        }
        let (endpoint, code) = if raw.trim().contains('\n') && mode != Mode::Token {
            let (line, code) = raw.trim().split_once('\n').ok_or(BAD_CODE)?;
            let merged = origin(line)?;
            if !address.trim().is_empty() && origin(address)? != merged {
                return Err("两行配对信息与输入的服务器不一致，请清空地址后再核对");
            }
            (merged, code.trim())
        } else {
            (origin(address)?, raw.trim())
        };
        let code = if mode == Mode::Token {
            if !valid_read(code) {
                return Err(BAD_TOKEN);
            }
            code.to_owned()
        } else {
            let clean = code.replace([' ', '-'], "").to_ascii_uppercase();
            if code.len() > 96
                || clean.len() != 20
                || !clean
                    .bytes()
                    .all(|c| c.is_ascii_uppercase() || (b'2'..=b'7').contains(&c))
            {
                return Err(BAD_CODE);
            }
            clean
        };
        Ok(Self {
            origin: endpoint,
            mode,
            code,
            scoped,
            grants,
        })
    }

    pub(super) fn books_only(&self) -> bool {
        self.mode == Mode::Pair && self.scoped && self.grants.is_empty()
    }

    pub(super) fn grant_labels(&self) -> String {
        GRANTS
            .iter()
            .filter_map(|&(key, label)| self.grants.iter().any(|s| s == key).then_some(label))
            .collect::<Vec<_>>()
            .join("、")
    }

    fn verify_book_mode(&self, echoed: Option<bool>, extra_fields: bool) -> Result<()> {
        if echoed != self.books_only().then_some(true) || (self.books_only() && extra_fields) {
            return Err("服务器没有确认只申请书籍，已保留本机原连接");
        }
        Ok(())
    }

    fn request(&self, client: &Client) -> Result<RequestBuilder> {
        let (path, payload) = match self.mode {
            Mode::Pair => (
                format!("{GATEWAY}/pair"),
                if self.books_only() {
                    serde_json::json!({"v": 2, "code": self.code, "grants": [], "booksOnly": true})
                } else if self.scoped {
                    serde_json::json!({"v": 2, "code": self.code, "grants": self.grants})
                } else {
                    serde_json::json!({"code": self.code})
                },
            ),
            Mode::Join => (
                format!("{COLLECTOR}/join"),
                serde_json::json!({"code": self.code, "kind": "node"}),
            ),
            Mode::Token => return Err(BAD_TOKEN),
        };
        Ok(client.post(format!("{}{path}", self.origin)).json(&payload))
    }

    pub async fn redeem(self) -> Result<(Credentials, Option<Report>, Option<Access>)> {
        if self.mode == Mode::Token {
            let keys = Credentials::Read {
                origin: self.origin,
                token: self.code,
            };
            let report = keys.fetch().await?;
            return Ok((keys, Some(report), None));
        }
        #[derive(Deserialize)]
        struct Receipt {
            token: String,
            #[serde(default)]
            v: Option<u32>,
            #[serde(default)]
            device: Option<String>,
            #[serde(default)]
            grants: Option<Vec<String>>,
            #[serde(default, rename = "booksOnly")]
            books_only: Option<bool>,
            // Book-only pairing accepts exactly the v2 receipt and its
            // confirmation. Other modes keep their legacy extension handling.
            #[serde(flatten)]
            extensions: serde_json::Map<String, serde_json::Value>,
        }
        let receipt: Receipt = net::read(self.request(&net::client()?)?, 1024)
            .await
            .map_err(|e| {
                if self.books_only() {
                    "未确认配对，请核对配对码与网关的单本申请支持。原连接未更改"
                } else if e == REVOKED {
                    if self.scoped {
                        "配对码无效或已使用，也可能服务器不支持按设备选择只读范围；请更新服务器"
                    } else {
                        "配对码已失效，或与所选授权类型不符"
                    }
                } else {
                    LOST
                }
            })?;
        self.verify_book_mode(receipt.books_only, !receipt.extensions.is_empty())?;
        if self.scoped {
            if receipt.v != Some(2) || receipt.device.is_none() {
                return Err(SCOPED_UNSUPPORTED);
            }
            let device = receipt.device.as_deref().unwrap_or_default();
            if device.len() != 16
                || !device
                    .bytes()
                    .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
            {
                return Err(SCOPED_MISMATCH);
            }
            let mut returned = receipt.grants.ok_or(SCOPED_MISMATCH)?;
            returned.sort();
            let mut unique = returned.clone();
            unique.dedup();
            if unique != self.grants || returned != unique {
                return Err(SCOPED_MISMATCH);
            }
        } else if receipt.v.is_some() || receipt.device.is_some() || receipt.grants.is_some() {
            return Err(SCOPED_MISMATCH);
        }
        let keys = if self.mode == Mode::Join {
            Credentials::Agent {
                origin: self.origin,
                token: receipt.token,
            }
        } else {
            Credentials::Read {
                origin: self.origin,
                token: receipt.token,
            }
        };
        keys.checked().map_err(|_| LOST)?;
        let access = receipt.device.map(|device| Access {
            device,
            grants: self.grants,
        });
        Ok((keys, None, access))
    }
}

fn valid_read(token: &str) -> bool {
    token.len() == 43
        && token
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

pub(super) struct Access {
    pub device: String,
    pub grants: Vec<String>,
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) enum Credentials {
    Read { origin: String, token: String },
    Agent { origin: String, token: String },
}

impl Credentials {
    pub fn checked(&self) -> Result<()> {
        match self {
            Self::Read { origin: url, token } if origin(url)? == *url && valid_read(token) => {
                Ok(())
            }
            Self::Agent { origin: url, token }
                if origin(url)? == *url
                    && token.len() == 64
                    && token
                        .bytes()
                        .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase()) =>
            {
                Ok(())
            }
            _ => Err(BAD_TOKEN),
        }
    }

    pub fn address(&self) -> &str {
        match self {
            Self::Read { origin, .. } | Self::Agent { origin, .. } => origin,
        }
    }

    fn read_request(&self, client: &Client) -> Result<RequestBuilder> {
        self.checked()?;
        let Self::Read { origin, token } = self else {
            return Err(BAD_TOKEN);
        };
        // Older desktops reject unknown snapshot fields. Only opt in on this GET.
        Ok(client
            .get(format!("{origin}{GATEWAY}"))
            .header("X-Litz-Pair-Defaults", "1")
            .bearer_auth(token))
    }

    pub(super) fn delivery_request(&self) -> Result<RequestBuilder> {
        self.checked()?;
        let Self::Read { origin, token } = self else {
            return Err(BAD_TOKEN);
        };
        Ok(net::client()?
            .get(format!("{origin}/pulse-edge/gateway/delivery"))
            .bearer_auth(token))
    }

    pub(super) async fn insight<T: serde::de::DeserializeOwned>(&self, path: &str) -> Result<T> {
        self.checked()?;
        let Self::Read { origin, token } = self else {
            return Err(BAD_TOKEN);
        };
        let request = net::client()?
            .get(format!("{origin}{GATEWAY}/insights/{path}"))
            .bearer_auth(token);
        net::read(request, 512 * 1024).await
    }

    pub async fn fetch(&self) -> Result<Report> {
        let mut report: Report = net::read(self.read_request(&net::client()?)?, 256 * 1024).await?;
        report.checked()?;
        report.authenticated_origin = Some(self.address().to_owned());
        Ok(report)
    }

    fn upload_request(&self, client: &Client, sample: &Sample) -> Result<RequestBuilder> {
        self.checked()?;
        let Self::Agent { origin, token } = self else {
            return Err(BAD_TOKEN);
        };
        if !sample.complete() {
            return Err("读数不完整，未上报。请检查本机采样权限");
        }
        Ok(client
            .post(format!("{origin}{COLLECTOR}/report"))
            .bearer_auth(token)
            .json(sample))
    }

    pub async fn upload(&self, sample: &Sample) -> Result<()> {
        #[derive(Deserialize)]
        struct Reply {
            ok: bool,
        }
        let reply: Reply = net::read(self.upload_request(&net::client()?, sample)?, 4096).await?;
        reply.ok.then_some(()).ok_or("服务器未确认上报")
    }
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Host {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub online: bool,
    pub status: Option<String>,
    pub measured_at: Option<i64>,
    pub cpu_percent: Option<f64>,
    pub memory_percent: Option<f64>,
    pub traffic: Option<Traffic>,
    #[serde(flatten)]
    pub resources: Resources,
}

#[derive(Clone, Default, Serialize, Deserialize)]
pub(super) struct Resources {
    pub cores: Option<u32>,
    pub memory_gb: Option<f64>,
    pub disk: Option<f64>,
    pub disk_gb: Option<f64>,
    pub rx: Option<f64>,
    pub tx: Option<f64>,
    pub uptime: Option<u64>,
    #[serde(default)]
    pub history: Vec<(i64, f64)>,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Traffic {
    pub rx_bytes: Option<u64>,
    pub tx_bytes: Option<u64>,
    pub since: Option<i64>,
    pub rx_today: Option<u64>,
    pub tx_today: Option<u64>,
}

impl Traffic {
    pub fn current(&self, at: i64, now: i64) -> bool {
        self.since.is_some_and(|start| {
            valid_time(start)
                && start < at
                && at <= now
                && (start + 28800) / 86400 == (now + 28800) / 86400
        })
    }

    fn valid(&self, at: i64, now: i64) -> bool {
        [self.rx_bytes, self.tx_bytes]
            .into_iter()
            .flatten()
            .all(|n| n <= i64::MAX as u64)
            && self
                .rx_today
                .is_none_or(|v| self.rx_bytes.is_some_and(|total| v <= total))
            && self
                .tx_today
                .is_none_or(|v| self.tx_bytes.is_some_and(|total| v <= total))
            && (self.rx_today.is_none() && self.tx_today.is_none() || self.current(at, now))
    }
}

impl Host {
    // Legacy "online": false also meant stale or incomplete. Only an explicit
    // offline status is evidence that a host is down.
    pub fn state(&self, now: i64, cached: bool) -> &'static str {
        if cached {
            return "缓存已过期";
        }
        if self.status.as_deref() == Some("offline") {
            return "已离线";
        }
        let Some(at) = self.measured_at else {
            return "未知";
        };
        if self.status.as_deref() == Some("missing")
            || self.cpu_percent.is_none() && self.memory_percent.is_none()
            || at > now
        {
            "未知"
        } else if now - at > 35 || self.status.as_deref() == Some("stale") {
            "已过期"
        } else if self.online {
            "在线"
        } else {
            "未知"
        }
    }

    pub fn live(&self, now: i64) -> bool {
        self.state(now, false) == "在线"
    }
}

#[derive(Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub(super) struct Window {
    pub label: String,
    pub remaining: f64,
    pub resets_at: Option<i64>,
}

impl Window {
    pub fn valid(&self) -> bool {
        valid_text(&self.label, 64)
            && (0.0..=100.0).contains(&self.remaining)
            && self.resets_at.is_none_or(valid_time)
    }
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RemoteQuota {
    pub id: String,
    pub name: String,
    pub measured_at: i64,
    pub windows: Vec<Window>,
    // Set locally on receipt, never trust a clock or cache flag from the wire.
    #[serde(default)]
    pub clock: Option<(i64, i64)>,
    #[serde(default)]
    pub cached: bool,
}

// Reject a malformed suggestion as a whole. It never changes the validity of
// the actual report, and an empty list is not a request for book-only pairing.
fn pair_defaults<'de, D: serde::Deserializer<'de>>(
    deserializer: D,
) -> std::result::Result<Option<Vec<String>>, D::Error> {
    let value = serde_json::Value::deserialize(deserializer)?;
    Ok(serde_json::from_value::<Vec<String>>(value)
        .ok()
        .filter(|grants| !grants.is_empty())
        .and_then(|grants| checked_grants(grants).ok()))
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Report {
    #[serde(skip)]
    pub received: Option<std::time::Instant>,
    #[serde(skip)]
    pub cached: bool,
    version: u32,
    pub generated_at: i64,
    #[serde(default)]
    pub nodes: Vec<Host>,
    #[serde(default)]
    pub subscriptions: Vec<RemoteQuota>,
    #[serde(default)]
    pub rss_unread: Option<i32>,
    #[serde(default)]
    pub device: Option<String>,
    #[serde(default)]
    pub grants: Option<Vec<String>>,
    // Live server feature, never a grant or a persisted pairing receipt.
    #[serde(default, skip_serializing)]
    pub gateway_delivery: bool,
    #[serde(skip)]
    pub(super) authenticated_origin: Option<String>,
    #[serde(default, skip_serializing, deserialize_with = "pair_defaults")]
    pair_defaults: Option<Vec<String>>,
}

impl Report {
    pub(super) fn defaults_for(&self, read: &Credentials) -> Option<&[String]> {
        let Credentials::Read { origin, .. } = read else {
            return None;
        };
        if self.cached
            || self.received?.elapsed().as_secs() >= 15 * 60
            || self.authenticated_origin.as_deref() != Some(origin.as_str())
            || self.checked().is_err()
        {
            return None;
        }
        self.pair_defaults.as_deref()
    }

    pub fn reference(&self) -> i64 {
        self.generated_at + self.received.map_or(0, |at| at.elapsed().as_secs() as i64)
    }

    pub fn allows(&self, scope: &str) -> bool {
        self.grants
            .as_ref()
            .is_some_and(|g| g.iter().any(|s| s == scope))
    }
    pub fn checked(&self) -> Result<()> {
        if self.device.is_some() != self.grants.is_some()
            || self.grants.is_some()
                && ((!self.allows("monitor")
                    && (!self.nodes.is_empty()
                        || self.allows("details")
                        || self.allows("processes")
                        || self.allows("flow")))
                    || !self.allows("usage") && !self.subscriptions.is_empty()
                    || !self.allows("unread") && self.rss_unread.is_some())
        {
            return Err(REVOKED);
        }
        if self.version != 1
            || !valid_time(self.generated_at)
            || self.nodes.len() > 256
            || self.subscriptions.len() > 128
            || self.rss_unread.is_some_and(|n| n < 0)
            || self.device.as_deref().is_some_and(|d| {
                d.len() != 16
                    || !d
                        .bytes()
                        .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
            })
            || self.grants.as_ref().is_some_and(|g| {
                g.len() > GRANTS.len()
                    || g.iter()
                        .any(|k| !GRANTS.iter().any(|&(name, _)| name == k.as_str()))
                    || g.iter().enumerate().any(|(i, k)| g[..i].contains(k))
            })
        {
            return Err(INVALID);
        }
        let mut ids = HashSet::new();
        for node in &self.nodes {
            let r = &node.resources;
            if node.traffic.is_some() && !self.allows("flow")
                || !self.allows("details")
                    && (r.cores.is_some()
                        || r.memory_gb.is_some()
                        || r.disk.is_some()
                        || r.disk_gb.is_some()
                        || r.rx.is_some()
                        || r.tx.is_some()
                        || r.uptime.is_some()
                        || !r.history.is_empty())
            {
                return Err(REVOKED);
            }
            if !node.measured_at.is_none_or(valid_time)
                || node
                    .status
                    .as_deref()
                    .is_some_and(|v| !matches!(v, "valid" | "stale" | "missing" | "offline"))
                || node.traffic.as_ref().is_some_and(|c| {
                    !node
                        .measured_at
                        .is_some_and(|at| c.valid(at, self.generated_at))
                })
                || r.history.len() > 72
                || r.history.iter().any(|(t, p)| {
                    !valid_time(*t)
                        || !(0.0..=100.).contains(p)
                        || !node
                            .measured_at
                            .is_some_and(|at| (at - 900..=at).contains(t))
                })
                || r.disk.is_some_and(|p| !(0.0..=100.).contains(&p))
                || r.cores.is_some_and(|v| v > 100000)
                || r.uptime.is_some_and(|v| v > 1_000_000_000_000)
                || r.memory_gb.is_some_and(|v| v > 1e7)
                || r.disk_gb.is_some_and(|v| v > 1e10)
                || [r.memory_gb, r.disk_gb, r.rx, r.tx]
                    .into_iter()
                    .flatten()
                    .any(|v| !(0.0..=1e12).contains(&v))
                || !valid_text(&node.id, 128)
                || !valid_text(&node.name, 128)
                || !ids.insert(&node.id)
                || [node.cpu_percent, node.memory_percent]
                    .into_iter()
                    .flatten()
                    .any(|v| !(0.0..=100.0).contains(&v))
            {
                return Err(INVALID);
            }
        }
        ids.clear();
        for sub in &self.subscriptions {
            if !valid_text(&sub.id, 128)
                || !valid_text(&sub.name, 128)
                || !ids.insert(&sub.id)
                || !valid_time(sub.measured_at)
                || sub.windows.len() > 32
                || !sub.windows.iter().all(Window::valid)
            {
                return Err(INVALID);
            }
        }
        Ok(())
    }
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;
    use serde_json::{json, Value};
    use std::{
        io::{Read, Write},
        net::TcpListener,
        time::{Duration, Instant},
    };

    #[test]
    fn book_only_requires_an_explicit_receipt_and_never_sends_a_read_grant() {
        let address = "https://device.example.invalid";
        let code = "A".repeat(20);
        let books = Pairing::new_scoped(address, &code, Mode::Pair, &[]).unwrap();
        assert!(books.books_only());
        let request = books
            .request(&net::client().unwrap())
            .unwrap()
            .build()
            .unwrap();
        let data: Value =
            serde_json::from_slice(request.body().unwrap().as_bytes().unwrap()).unwrap();
        assert_eq!(
            data,
            json!({"v":2, "code":code, "grants":[], "booksOnly":true})
        );
        assert!(books.verify_book_mode(None, false).is_err());
        assert!(books.verify_book_mode(Some(false), false).is_err());
        assert!(books.verify_book_mode(Some(true), true).is_err());
        assert!(books.verify_book_mode(Some(true), false).is_ok());
        let legacy = Pairing::new(address, &code, Mode::Pair).unwrap();
        let regular = Pairing::new_scoped(address, &code, Mode::Pair, &["monitor".into()]).unwrap();
        for other in [legacy, regular] {
            assert!(!other.books_only());
            assert!(other.verify_book_mode(Some(true), false).is_err());
            assert!(other.verify_book_mode(None, false).is_ok());
            assert!(other.verify_book_mode(None, true).is_ok());
        }
        assert!(Pairing::new_scoped(address, &code, Mode::Pair, &["booksOnly".into()]).is_err());
    }

    #[test]
    fn secure_paste_and_fixed_desktop_origin() {
        let good = "abcde-fghij-klmno pqrst";
        let p = Pairing::new(
            "",
            &format!("https://FIXTURE.invalid:8443/pulse-edge/\r\n{good}"),
            Mode::Pair,
        )
        .unwrap();
        assert_eq!(p.origin, "https://fixture.invalid:8443");
        assert_eq!(p.code, "ABCDEFGHIJKLMNOPQRST");
        for bad in [
            "http://fixture.invalid",
            "https://",
            "https://fixture.invalid?a",
            "https://x@y.invalid",
            "https://@fixture.invalid/",
            "https://x#",
            "https://fixture.invalid/%2e%2e/pulse-edge",
            "https://x.invalid:0",
            "https://x.invalid/..",
            "https://x.invalid/pulse-edge/desktop",
            "https://x.invalid\\other",
            "https://%78.invalid",
            "https://fixture.invalid//",
            "https://a b/",
        ] {
            assert!(origin(bad).is_err(), "{bad}");
        }
        assert!(Pairing::new(
            "https://one.invalid",
            &format!("https://two.invalid\n{good}"),
            Mode::Pair
        )
        .is_err());
        assert!(Pairing::new("https://one.invalid", "11111111111111111111", Mode::Join).is_err());
        assert!(Pairing::new("https://one.invalid", &"a".repeat(64), Mode::Token).is_err());
    }

    fn sample() -> Sample {
        Sample {
            cpu: 5.,
            cores: 2,
            memory: 50.,
            memory_gb: 8.,
            disk: Some(10.),
            disk_gb: Some(100.),
            rx: Some(1.),
            tx: Some(2.),
            rx_bytes: None,
            tx_bytes: None,
            uptime: 3,
        }
    }

    #[test]
    fn read_and_upload_are_not_interchangeable() {
        let client = net::client().unwrap();
        let url = "https://unit.invalid";
        let read = Credentials::Read {
            origin: url.into(),
            token: "r".repeat(43),
        };
        let agent = Credentials::Agent {
            origin: url.into(),
            token: "f".repeat(64),
        };
        assert!(read.upload_request(&client, &sample()).is_err());
        assert!(agent.read_request(&client).is_err());
        let snapshot = read.read_request(&client).unwrap().build().unwrap();
        assert_eq!(snapshot.method(), &reqwest::Method::GET);
        assert_eq!(snapshot.url().path(), "/pulse-edge/desktop");
        assert_eq!(snapshot.headers()["X-Litz-Pair-Defaults"], "1");
        let mut counters = sample();
        counters.rx_bytes = Some(500);
        counters.tx_bytes = Some(0);
        let basic = serde_json::to_value(counters.clone().for_report(false)).unwrap();
        assert!(basic.get("rx_bytes").is_none() && basic.get("tx_bytes").is_none());
        assert_eq!(
            serde_json::to_value(counters.for_report(true)).unwrap()["tx_bytes"],
            0
        );
        let mut sparse = sample();
        sparse.rx = None;
        assert!(agent.upload_request(&client, &sparse).is_err());
        let item = Pairing::new(url, &"g".repeat(20), Mode::Join)
            .unwrap()
            .request(&client)
            .unwrap()
            .build()
            .unwrap();
        assert_eq!(item.url().path(), "/pulse-edge/agent/join");
        assert!(!item.headers().contains_key("X-Litz-Pair-Defaults"));
        let data =
            serde_json::from_slice::<Value>(item.body().unwrap().as_bytes().unwrap()).unwrap();
        assert_eq!(data, json!({"code":"G".repeat(20),"kind":"node"}));
        assert!(!item.headers().contains_key("authorization"));
        let manual = Pairing::new(url, &"r".repeat(43), Mode::Token).unwrap();
        assert!(manual.request(&client).is_err());
    }

    // The sole live network fixture listens on loopback with a one-test CA.
    // The normal client remains strict and never sees this trust root.
    pub(in super::super) fn loopback<const N: usize>(
        replies: [(&'static str, String); N],
    ) -> (
        String,
        Client,
        std::thread::JoinHandle<Vec<(String, String)>>,
    ) {
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let url = format!("https://{}", listener.local_addr().unwrap());
        let ca = rcgen::generate_simple_self_signed(vec!["127.0.0.1".into()]).unwrap();
        let client = net::builder()
            .add_root_certificate(reqwest::Certificate::from_der(ca.cert.der()).unwrap())
            .build()
            .unwrap();
        let config = rustls::ServerConfig::builder_with_provider(
            rustls::crypto::ring::default_provider().into(),
        )
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![ca.cert.der().clone()],
            rustls::pki_types::PrivatePkcs8KeyDer::from(ca.key_pair.serialize_der()).into(),
        )
        .unwrap();
        let config = std::sync::Arc::new(config);
        let server = std::thread::spawn(move || {
            let mut requests = Vec::new();
            for (status, body) in replies {
                let until = Instant::now() + Duration::from_secs(8);
                let stream = loop {
                    if let Ok((stream, _)) = listener.accept() {
                        break stream;
                    }
                    assert!(Instant::now() < until, "fixture timeout");
                    std::thread::sleep(Duration::from_millis(5));
                };
                stream.set_nonblocking(false).unwrap();
                stream
                    .set_read_timeout(Some(Duration::from_secs(4)))
                    .unwrap();
                stream
                    .set_write_timeout(Some(Duration::from_secs(4)))
                    .unwrap();
                let mut socket = rustls::StreamOwned::new(
                    rustls::ServerConnection::new(config.clone()).unwrap(),
                    stream,
                );
                let mut request = Vec::new();
                loop {
                    let mut bytes = [0; 1024];
                    let n = socket.read(&mut bytes).unwrap();
                    assert!(n > 0 && request.len() < 8192);
                    request.extend_from_slice(&bytes[..n]);
                    let plain = std::str::from_utf8(&request).unwrap();
                    if let Some((fields, body)) = plain.split_once("\r\n\r\n") {
                        let fields = fields.to_ascii_lowercase();
                        let expected = fields
                            .lines()
                            .find_map(|s| s.strip_prefix("content-length: "))
                            .unwrap_or("0")
                            .parse::<usize>()
                            .unwrap();
                        if body.len() == expected {
                            requests.push((fields, body.to_string()));
                            break;
                        }
                    }
                }
                write!(&mut socket, "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\nLocation: /elsewhere\r\n\r\n{}", body.len(), body).unwrap();
                socket.flush().unwrap();
            }
            requests
        });
        (url, client, server)
    }

    #[tokio::test(flavor = "current_thread")]
    async fn loopback_tls_checks_paths_payloads_no_redirects_and_bounded_reads() {
        let (url, client, server) = loopback([
            ("200 OK", json!({"token": "r".repeat(43)}).to_string()),
            (
                "200 OK",
                json!({"version":1,"generatedAt":1,"nodes":[],"subscriptions":[],"rssUnread":0})
                    .to_string(),
            ),
            ("200 OK", json!({"ok":true}).to_string()),
            ("302 Found", String::new()),
            ("401 Unauthorized", String::new()),
            ("200 OK", "x".repeat(1100)),
        ]);
        let pair = Pairing::new(&url, &"q".repeat(20), Mode::Pair).unwrap();
        let receipt: Value = net::read(pair.request(&client).unwrap(), 1024)
            .await
            .unwrap();
        let read = Credentials::Read {
            origin: url.clone(),
            token: receipt["token"].as_str().unwrap().into(),
        };
        let view: Report = net::read(read.read_request(&client).unwrap(), 256 * 1024)
            .await
            .unwrap();
        assert!(view.checked().is_ok());
        let agent = Credentials::Agent {
            origin: url,
            token: "f".repeat(64),
        };
        let receipt: Value = net::read(agent.upload_request(&client, &sample()).unwrap(), 4096)
            .await
            .unwrap();
        assert_eq!(receipt["ok"], true);
        for error in ["已拒绝重定向，请使用最终 HTTPS 地址", REVOKED, INVALID] {
            assert_eq!(
                net::read::<Value>(read.read_request(&client).unwrap(), 1024)
                    .await
                    .unwrap_err(),
                error
            );
        }
        let requests = server.join().unwrap();
        assert!(requests[0]
            .0
            .starts_with("post /pulse-edge/desktop/pair http/1.1"));
        assert!(!requests[0].0.contains("authorization"));
        assert_eq!(
            serde_json::from_str::<Value>(&requests[0].1).unwrap(),
            json!({"code":"Q".repeat(20)})
        );
        assert!(requests[1]
            .0
            .starts_with("get /pulse-edge/desktop http/1.1"));
        assert!(requests[1]
            .0
            .contains(&format!("authorization: bearer {}", "r".repeat(43))));
        assert!(requests[1].1.is_empty());
        assert!(requests[2]
            .0
            .starts_with("post /pulse-edge/agent/report http/1.1"));
        assert!(requests[2]
            .0
            .contains(&format!("authorization: bearer {}", "f".repeat(64))));
        let report: Value = serde_json::from_str(&requests[2].1).unwrap();
        assert_eq!(report.as_object().unwrap().len(), 9);
        assert!(report.get("manualProcesses").is_none());
        assert!(report.get("name").is_none());
    }
}
