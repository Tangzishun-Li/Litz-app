//! The paired HTTPS request and the direct tailnet GET never share a client.
use super::{net, Credentials, Kind};
use crate::pages::devices::{now, valid_text, valid_time};
use net::{Result, INVALID};
use reqwest::{header, Client, RequestBuilder};
use serde::{de::DeserializeOwned, Deserialize, Deserializer};
use std::{
    collections::HashSet,
    net::Ipv4Addr,
    time::{Duration, Instant},
};

#[cfg(test)]
mod tests;

pub(super) enum Snapshot {
    Fleet(Fleet),
    Logan(Tailnet, Box<Nas>),
}

pub(super) fn gateway_request(keys: &Credentials, kind: Kind) -> Result<RequestBuilder> {
    keys.checked()?;
    let Credentials::Read { origin, token } = keys else {
        return Err(net::REVOKED);
    };
    let route = match kind {
        Kind::Fleet => "/pulse-edge/gateway/panels/fleet",
        Kind::Logan => "/pulse-edge/gateway/panels/logan",
    };
    Ok(net::client()?
        .get(format!("{origin}{route}"))
        .bearer_auth(token))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Directory {
    version: u8,
    origin: String,
}

pub(super) struct Tailnet(Ipv4Addr);

impl Tailnet {
    fn parse(directory: Directory) -> Result<Self> {
        let address = directory
            .origin
            .strip_prefix("http://")
            .and_then(|s| s.strip_suffix(":8092"))
            .and_then(|s| s.parse::<Ipv4Addr>().ok())
            .ok_or(INVALID)?;
        let [first, second, ..] = address.octets();
        let site = Self(address);
        if directory.version != 1
            || first != 100
            || !(64..128).contains(&second)
            || site.origin() != directory.origin
        {
            return Err(INVALID);
        }
        Ok(site)
    }

    fn origin(&self) -> String {
        format!("http://{}:8092", self.0)
    }

    pub(super) fn root(&self) -> String {
        format!("{}/", self.origin())
    }

    fn summary(&self) -> Result<RequestBuilder> {
        let client = Client::builder()
            .no_proxy()
            .retry(reqwest::retry::never())
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(10))
            .http1_only()
            .build()
            .map_err(|_| "无法建立飞牛连接")?;
        Ok(client.get(format!("{}api/nas?period=1h", self.root())))
    }
}

fn transport(error: reqwest::Error, direct: bool) -> &'static str {
    match (direct, error.is_timeout()) {
        (true, true) => "连接 LoganOS 超时，请检查 Tailscale",
        (true, false) => "无法连接 LoganOS，请检查 Tailscale",
        (false, true) => "读取面板超时，请稍后刷新",
        (false, false) => "无法连接已配对的网关",
    }
}

async fn read<T: DeserializeOwned>(
    request: RequestBuilder,
    limit: usize,
    direct: bool,
) -> Result<T> {
    let mut response = request
        .header(header::CACHE_CONTROL, "no-store")
        .header(header::ACCEPT_ENCODING, "identity")
        .header(header::ACCEPT, "application/json")
        .send()
        .await
        .map_err(|e| transport(e, direct))?;
    match response.status().as_u16() {
        200 => (),
        300..=399 => return Err("面板地址发生重定向，已停止读取"),
        401 | 403 if direct => return Err("LoganOS 未授权这台电脑"),
        401 | 403 => return Err("当前设备未获面板授权，请检查配对范围"),
        404 | 405 if !direct => return Err("网关尚未配置此面板"),
        429 => return Err("刷新过于频繁，请稍后再试"),
        502 if !direct => return Err("网关无法读取监控源"),
        503 if !direct => return Err("面板配置不可用或服务正忙"),
        _ => return Err("面板暂时不可用，请稍后刷新"),
    }
    if response.content_length().is_some_and(|n| n > limit as u64) {
        return Err(INVALID);
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|e| transport(e, direct))? {
        if chunk.len() > limit - bytes.len() {
            return Err(INVALID);
        }
        bytes.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&bytes).map_err(|_| INVALID)
}

pub(super) async fn load(kind: Kind, request: RequestBuilder) -> Result<Snapshot> {
    match kind {
        Kind::Fleet => {
            let fleet: Fleet = read(request, 512 * 1024, false).await?;
            fleet.check()?;
            Ok(Snapshot::Fleet(fleet))
        }
        Kind::Logan => {
            let site = Tailnet::parse(read(request, 1024, false).await?)?;
            let nas: Nas = read(site.summary()?, 1024 * 1024, true).await?;
            nas.check()?;
            Ok(Snapshot::Logan(site, Box::new(nas)))
        }
    }
}

// Missing samples are explicit nulls in the versioned gateway contract.
fn nullable<'de, D: Deserializer<'de>, T: Deserialize<'de>>(
    d: D,
) -> std::result::Result<Option<T>, D::Error> {
    Option::deserialize(d)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Fleet {
    version: u8,
    pub servers: Vec<Host>,
    pub at: i64,
    #[serde(skip, default = "now")]
    fetched_at: i64,
    #[serde(skip, default = "Instant::now")]
    received: Instant,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Host {
    pub id: i64,
    pub name: String,
    pub online: bool,
    #[serde(deserialize_with = "nullable")]
    pub last_seen: Option<i64>,
    #[serde(deserialize_with = "nullable")]
    pub os: Option<String>,
    #[serde(deserialize_with = "nullable")]
    pub uptime: Option<i64>,
    #[serde(deserialize_with = "nullable")]
    pub cpu: Option<f64>,
    #[serde(deserialize_with = "nullable")]
    pub memory_used: Option<i64>,
    #[serde(deserialize_with = "nullable")]
    pub memory_total: Option<i64>,
    #[serde(deserialize_with = "nullable")]
    pub disk_used: Option<i64>,
    #[serde(deserialize_with = "nullable")]
    pub disk_total: Option<i64>,
    #[serde(deserialize_with = "nullable")]
    pub sent: Option<f64>,
    #[serde(deserialize_with = "nullable")]
    pub received: Option<f64>,
}

fn capacity(used: Option<i64>, total: Option<i64>) -> bool {
    used.is_none_or(|n| n >= 0)
        && total.is_none_or(|n| n >= 0)
        && used.zip(total).is_none_or(|(n, t)| n <= t)
}

impl Fleet {
    pub(super) fn reference(&self) -> i64 {
        now().max(self.fetched_at + self.received.elapsed().as_secs() as i64)
    }

    // Never reset a cached sample's lifetime on manual refresh. Both the fleet
    // snapshot and the host's last heartbeat must still be current.
    pub(super) fn sample_age(&self, host: &Host, clock: i64) -> Option<i64> {
        let seen = host.last_seen?;
        if !host.online || self.at.max(seen) > self.fetched_at + 30 {
            return None;
        }
        let age = (clock - self.at.min(seen)).max(0);
        (age <= 120).then_some(age)
    }

    fn check(&self) -> Result<()> {
        let mut ids = HashSet::new();
        if self.version != 1 || !valid_time(self.at) || self.servers.len() > 128 {
            return Err(INVALID);
        }
        for host in &self.servers {
            if host.id <= 0
                || !ids.insert(host.id)
                || !valid_text(&host.name, 80)
                || host.name.encode_utf16().count() > 80
                || host
                    .os
                    .as_ref()
                    .is_some_and(|s| !valid_text(s, 100) || s.encode_utf16().count() > 100)
                || host
                    .last_seen
                    .is_some_and(|t| !valid_time(t) || t > self.at + 30)
                || host.online && host.last_seen.is_none_or(|t| t < self.at - 120)
                || host.uptime.is_some_and(|t| t < 0)
                || host.cpu.is_some_and(|v| !(0.0..=100.0).contains(&v))
                || !capacity(host.memory_used, host.memory_total)
                || !capacity(host.disk_used, host.disk_total)
                || [host.sent, host.received]
                    .into_iter()
                    .flatten()
                    .any(|n| !n.is_finite() || n < 0.)
            {
                return Err(INVALID);
            }
        }
        Ok(())
    }
}

// Project only the current metrics. In particular do not retain shortcut URLs,
// device pairing data, container names, history or server-provided markup.
#[derive(Deserialize)]
pub(super) struct Nas {
    pub now: i64,
    pub at: Option<i64>,
    pub uptime: Option<i64>,
    pub ram: Option<Ram>,
    pub disks: Option<Vec<Disk>>,
    pub docker: Option<Containers>,
    #[serde(default, deserialize_with = "metrics")]
    pub reading: [Option<f64>; 5],
    #[serde(skip, default = "Instant::now")]
    pub received: Instant,
}

fn metrics<'de, D: Deserializer<'de>>(d: D) -> std::result::Result<[Option<f64>; 5], D::Error> {
    let raw = Option::<Vec<serde_json::Value>>::deserialize(d)?.unwrap_or_default();
    Ok([1usize, 2, 3, 5, 6].map(|i| raw.get(i).and_then(|n| n.as_f64())))
}

#[derive(Deserialize)]
pub(super) struct Ram {
    pub usada: Option<i64>,
    pub total: Option<i64>,
}

#[derive(Deserialize)]
pub(super) struct Disk {
    pub ponto: String,
    pub presente: bool,
    pub usado: Option<i64>,
    pub total: Option<i64>,
    pub ro: Option<bool>,
}

#[derive(Deserialize)]
pub(super) struct Containers {
    pub at: i64,
    pub partial: bool,
    pub items: Vec<Container>,
}

#[derive(Deserialize)]
pub(super) struct Container {
    pub state: String,
    pub hot: bool,
}

impl Nas {
    fn check(&self) -> Result<()> {
        let [cpu, memory, temperature, rx, tx] = self.reading;
        if !valid_time(self.now)
            || self.at.is_some_and(|t| !valid_time(t) || t > self.now + 15)
            || self.uptime.is_some_and(|n| n < 0)
            || self
                .ram
                .as_ref()
                .is_some_and(|r| !capacity(r.usada, r.total))
            || self.disks.as_ref().is_some_and(|disks| {
                disks.len() > 3
                    || disks.iter().any(|d| {
                        !matches!(d.ponto.as_str(), "/" | "/vol1" | "/vol2")
                            || !capacity(d.usado, d.total)
                    })
            })
            || self.docker.as_ref().is_some_and(|d| {
                !valid_time(d.at)
                    || d.at > self.now + 15
                    || d.items.len() > 500
                    || d.items.iter().any(|row| {
                        !matches!(
                            row.state.as_str(),
                            "running"
                                | "paused"
                                | "created"
                                | "restarting"
                                | "removing"
                                | "exited"
                                | "dead"
                                | "unknown"
                        )
                    })
            })
            || [cpu, memory]
                .into_iter()
                .flatten()
                .any(|v| !(0.0..=100.0).contains(&v))
            || temperature.is_some_and(|t| !t.is_finite())
            || [rx, tx]
                .into_iter()
                .flatten()
                .any(|n| !n.is_finite() || n < 0.)
        {
            return Err(INVALID);
        }
        Ok(())
    }
}
