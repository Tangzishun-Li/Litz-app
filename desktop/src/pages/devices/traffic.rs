//! Android TrafficUsage and OwnedNode wire formats. Subscription bodies are never read.
use super::{
    net::{self, Result},
    valid_text, valid_time,
};
use chrono::DateTime;
use chrono_tz::Asia::Shanghai;
use reqwest::{
    header::{self, HeaderMap},
    Url,
};
use serde::{Deserialize, Serialize};

#[derive(Default, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub(super) enum Agent {
    #[default]
    Clash,
    Standard,
    SingBox,
}

impl Agent {
    fn agent(self) -> &'static str {
        match self {
            Self::Clash => "clash.meta/Litz-5.0 (subscription usage)",
            Self::Standard => "Litz/5.0 (subscription usage)",
            Self::SingBox => "sing-box/Litz-5.0 (subscription usage)",
        }
    }
}

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Usage {
    pub upload: Option<u64>,
    pub download: Option<u64>,
    pub total: Option<u64>,
    pub expire: Option<i64>,
}

impl Usage {
    pub fn used(&self) -> Option<u64> {
        Some(
            self.upload?
                .saturating_add(self.download?)
                .min(i64::MAX as u64),
        )
    }

    pub fn remaining(&self) -> Option<u64> {
        Some(self.total.filter(|t| *t > 0)?.saturating_sub(self.used()?))
    }

    pub fn percent(&self) -> Option<f64> {
        Some(self.remaining()? as f64 / self.total? as f64 * 100.)
    }

    fn parse(headers: &HeaderMap) -> Result<Self> {
        let mut fields: [Option<i64>; 4] = [None; 4];
        for key in [
            "subscription-userinfo",
            "subscription-user-info",
            "x-subscription-userinfo",
        ] {
            for value in headers.get_all(key) {
                let Ok(line) = value.to_str() else {
                    continue;
                };
                if line.len() > 4096 {
                    continue;
                }
                for pair in line.split([';', ',']) {
                    let Some((name, raw)) = pair.split_once('=') else {
                        continue;
                    };
                    let slot = match name.trim().to_ascii_lowercase().as_str() {
                        "upload" => 0usize,
                        "download" => 1,
                        "total" => 2,
                        "expire" => 3,
                        _ => continue,
                    };
                    let raw = raw.trim();
                    let raw = raw
                        .strip_prefix('"')
                        .and_then(|s| s.strip_suffix('"'))
                        .unwrap_or(raw);
                    let raw = match raw.split_once('.') {
                        Some((n, rest)) if !rest.is_empty() && rest.bytes().all(|b| b == b'0') => n,
                        _ => raw,
                    };
                    if raw.len() > 19 || !raw.bytes().all(|b| b.is_ascii_digit()) {
                        continue;
                    }
                    let Ok(mut n) = raw.parse::<i64>() else {
                        continue;
                    };
                    if slot == 3 {
                        if n >= 1_000_000_000_000 {
                            n /= 1000;
                        }
                        if n > 253_402_300_799 {
                            continue;
                        }
                    }
                    if fields[slot].is_some_and(|v| v != n) {
                        return Err("流量响应存在冲突字段，请稍后再试");
                    }
                    fields[slot] = Some(n);
                }
            }
        }
        if fields.iter().all(Option::is_none) {
            return Err("服务商未在响应头提供流量，请切换兼容方式后再试");
        }
        let [upload, download, total, expire] = fields;
        Ok(Self {
            upload: upload.map(|n| n as u64),
            download: download.map(|n| n as u64),
            total: total.map(|n| n as u64),
            expire,
        })
    }
}

fn redirect(origin: &Url, current: &Url, location: &str) -> Option<Url> {
    if location.contains('\\') || location.chars().any(char::is_control) {
        return None;
    }
    let next = current.join(location).ok()?;
    let address = net::https(next.as_str())?;
    (origin.origin() == address.origin()).then_some(address)
}

pub(super) async fn fetch(link: &str, agent: Agent) -> Result<Usage> {
    let base = net::https(link).ok_or("请填写有效的 HTTPS 订阅地址")?;
    let mut url = base.clone();
    let client = net::client()?;
    for _ in 0..3 {
        let response = net::send(
            client
                .get(url.clone())
                .header(header::USER_AGENT, agent.agent())
                .header(header::ACCEPT, "*/*")
                .header(header::CONNECTION, "close"),
        )
        .await?;
        match response.status().as_u16() {
            200..=299 => return Usage::parse(response.headers()),
            301 | 302 | 303 | 307 | 308 => {
                url = response
                    .headers()
                    .get(header::LOCATION)
                    .and_then(|h| h.to_str().ok())
                    .and_then(|next| redirect(&base, &url, next))
                    .ok_or("已拦截跨站跳转，请填写最终订阅地址")?;
            }
            401 => return Err("订阅凭据已失效，请更新订阅地址"),
            403 => return Err("服务商拒绝访问，请检查订阅或切换兼容方式"),
            404 | 410 => return Err("链接不存在或已停用"),
            429 => return Err("查询过于频繁，请稍后再试"),
            _ => return Err("服务暂时不可用，请稍后再试"),
        }
    }
    Err("连续跳转次数过多，请填写最终订阅地址")
}

pub(super) fn volume(value: Option<u64>) -> String {
    let Some(bytes) = value else {
        return "未提供".into();
    };
    if bytes < 1024 {
        return format!("{bytes} B");
    }
    let units = ["KiB", "MiB", "GiB", "TiB", "PiB", "EiB"];
    let mut size = bytes as f64 / 1024.;
    let mut i = 0;
    while size >= 1024. && i < units.len() - 1 {
        size /= 1024.;
        i += 1;
    }
    let n = format!("{size:.2}");
    format!(
        "{} {}",
        n.trim_end_matches('0').trim_end_matches('.'),
        units[i]
    )
}

#[derive(Serialize, Deserialize, Clone)]
#[serde(rename_all = "camelCase")]
pub(super) struct Owned {
    pub id: String,
    pub label: String,
    pub at: i64,
    day: String,
    pub upload: u64,
    pub download: u64,
    pub month_upload: Option<u64>,
    pub month_download: Option<u64>,
    pub rx: Option<u64>,
    pub tx: Option<u64>,
    pub users: Option<u64>,
}

fn business_day(at: i64) -> Option<String> {
    Some(
        DateTime::from_timestamp(at, 0)?
            .with_timezone(&Shanghai)
            .date_naive()
            .to_string(),
    )
}

impl Owned {
    fn valid(&self, time: i64) -> bool {
        valid_time(self.at)
            && self.at <= time
            && business_day(self.at).as_ref() == Some(&self.day)
            && (1..=32).contains(&self.id.len())
            && self
                .id
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
            && valid_text(&self.label, 40)
            && self
                .label
                .chars()
                .all(|c| c.is_alphanumeric() || " ·_()（）-–—".contains(c))
            && [
                Some(self.upload),
                Some(self.download),
                self.month_upload,
                self.month_download,
                self.rx,
                self.tx,
                self.users,
            ]
            .iter()
            .flatten()
            .all(|n| *n <= i64::MAX as u64)
    }

    pub fn total(&self) -> u64 {
        self.upload
            .saturating_add(self.download)
            .min(i64::MAX as u64)
    }

    pub fn fresh(&self, time: i64) -> bool {
        (0..=300).contains(&(time - self.at)) && business_day(time).as_ref() == Some(&self.day)
    }

    pub fn import(raw: &str, time: i64) -> Result<Vec<Self>> {
        #[derive(Deserialize)]
        struct List {
            version: u8,
            nodes: Vec<serde_json::Value>,
        }
        if raw.len() > 32 * 1024 {
            return Err("自有节点快照不能超过 32 KiB");
        }
        let data: List = serde_json::from_str(raw).map_err(|_| "请粘贴 v1 nodes 快照")?;
        if data.version != 1 || data.nodes.len() > 8 {
            return Err("只支持 v1 快照，每份最多 8 个节点");
        }
        let mut rows = Vec::new();
        for row in data.nodes {
            let node: Owned = serde_json::from_value(row).map_err(|_| "节点字段缺失或类型错误")?;
            if !node.valid(time) || rows.iter().any(|r: &Owned| r.id == node.id) {
                return Err("请核对节点标识、别名、采样日期及用量，未覆盖上次记录");
            }
            rows.push(node);
        }
        Ok(rows)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn sparse_zero_duplicate_overflow_and_billing_units() {
        let mut headers = HeaderMap::new();
        headers.append(
            "Subscription-Userinfo",
            "total=0;expire=0;upload=19.00".parse().unwrap(),
        );
        let u = Usage::parse(&headers).unwrap();
        assert_eq!(
            (u.total, u.expire, u.used(), u.percent()),
            (Some(0), Some(0), None, None)
        );
        headers.append(
            "x-subscription-userinfo",
            "Download=3,upload=20".parse().unwrap(),
        );
        assert!(Usage::parse(&headers).is_err());
        headers.clear();
        headers.append(
            "subscription-user-info",
            "upload=10; download=15; total=\"100\";expire=1893456000000"
                .parse()
                .unwrap(),
        );
        let u = Usage::parse(&headers).unwrap();
        assert_eq!(
            (u.expire, u.percent(), u.remaining()),
            (Some(1893456000), Some(75.), Some(75))
        );
        headers.insert(
            "subscription-user-info",
            "upload=9223372036854775807;download=1;total=10"
                .parse()
                .unwrap(),
        );
        let u = Usage::parse(&headers).unwrap();
        assert_eq!((u.used(), u.remaining()), (Some(i64::MAX as u64), Some(0)));
        assert_eq!(volume(Some(1536)), "1.5 KiB");
    }

    #[test]
    fn subscriptions_cannot_switch_origin_or_send_credentials_to_another_port() {
        let base = net::https("https://fixture.invalid/a").unwrap();
        assert_eq!(redirect(&base, &base, "b").unwrap().path(), "/b");
        for location in [
            "http://fixture.invalid/",
            "//other.invalid/",
            "//fixture.invalid:123/",
            "https://id@fixture.invalid/",
            "#fragment",
        ] {
            assert!(redirect(&base, &base, location).is_none());
        }
    }

    #[test]
    fn owned_rows_expire_at_midnight_in_shanghai_or_after_five_minutes() {
        let at = 1893456000_i64;
        let row =
            json!({"id":"a","label":"自有甲","at":at,"day":"2030-01-01","upload":0,"download":12});
        let list = |nodes: serde_json::Value| json!({"version":1,"nodes":nodes}).to_string();
        let nodes = Owned::import(&list(json!([row])), at).unwrap();
        assert_eq!(nodes[0].total(), 12);
        assert!(nodes[0].fresh(at + 300));
        assert!(!nodes[0].fresh(at + 301));
        assert!(Owned::import(&list(json!([row, row])), at).is_err());
        assert!(Owned::import(&list(json!([row])), at - 1).is_err());
        let mut node = nodes.into_iter().next().unwrap();
        node.at += 16 * 3600 - 1;
        assert!(node.fresh(node.at));
        assert!(!node.fresh(node.at + 1));
    }
}
