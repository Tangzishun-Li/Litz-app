//! Gateway console protocol. Never reuse the desktop bearer or a phone binding.
use super::{net, Result};
use reqwest::{header, Client, Method, RequestBuilder, Url};
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

const COOKIE: &str = "__Secure-litz-gateway";
const ADDRESS: &str = "请输入 HTTPS 面板地址，不含账号、参数或片段";
const LOGIN: &str = "网页登录未成功，请检查地址和访问码";
const INVALID: &str = net::INVALID;

pub(super) fn base(raw: &str) -> Result<Url> {
    let raw = raw.trim();
    let mut url = net::https(raw).ok_or(ADDRESS)?;
    let path = raw[8..].split_once('/').map_or("", |(_, p)| p);
    if url.query().is_some()
        || path.contains("//")
        || !path
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"/_-".contains(&c))
    {
        return Err(ADDRESS);
    }
    if !url.path().ends_with('/') {
        url.set_path(&format!("{}/", url.path()));
    }
    Ok(url)
}

fn session_request(client: &Client, site: &Url, method: Method) -> Result<RequestBuilder> {
    Ok(client
        .request(method, site.join("api/v1/session").map_err(|_| ADDRESS)?)
        .header(header::ORIGIN, site.origin().ascii_serialization())
        .header("X-Litz-Request", "console"))
}

fn read_cookie(headers: &header::HeaderMap, site: &Url) -> Result<Zeroizing<String>> {
    let mut value = None;
    for raw in headers.get_all(header::SET_COOKIE) {
        let mut fields = raw.to_str().map_err(|_| INVALID)?.split(';').map(str::trim);
        let Some((name, token)) = fields.next().and_then(|p| p.split_once('=')) else {
            continue;
        };
        if name != COOKIE {
            continue;
        }
        let attrs: Vec<_> = fields.collect();
        if value.is_some()
            || token.len() != 64
            || !token
                .bytes()
                .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
            || !attrs.iter().any(|a| a.eq_ignore_ascii_case("secure"))
            || !attrs.iter().any(|a| a.eq_ignore_ascii_case("httponly"))
            || !attrs.iter().any(|a| {
                a.split_once('=')
                    .is_some_and(|(k, v)| k.eq_ignore_ascii_case("path") && v == site.path())
            })
            || attrs.iter().any(|a| {
                a.split_once('=')
                    .is_some_and(|(k, _)| k.eq_ignore_ascii_case("domain"))
            })
        {
            return Err(INVALID);
        }
        value = Some(Zeroizing::new(format!("{COOKIE}={token}")));
    }
    value.ok_or(INVALID)
}

#[derive(Clone)]
pub(super) struct Session {
    pub site: Url,
    client: Client,
    cookie: Zeroizing<String>,
}

#[derive(Default, Clone, PartialEq)]
pub(super) enum Mode {
    #[default]
    Auto,
    Latency,
    Stable,
    Manual(String),
}

impl Mode {
    pub fn key(&self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::Latency => "latency",
            Self::Stable => "stable",
            Self::Manual(_) => "manual",
        }
    }
}

impl Session {
    pub async fn login(client: Client, site: Url, code: Zeroizing<String>) -> Result<Self> {
        #[derive(Serialize)]
        struct Login<'a> {
            code: &'a str,
        }
        if code.is_empty() || code.len() > 128 {
            return Err(LOGIN);
        }
        let req = session_request(&client, &site, Method::POST)?.json(&Login { code: &code });
        drop(code);
        let response = net::send(req).await?;
        match response.status().as_u16() {
            204 => Ok(Self {
                cookie: read_cookie(response.headers(), &site)?,
                client,
                site,
            }),
            429 => Err("登录次数过多，请稍后再试"),
            300..=399 => Err("请填写最终 HTTPS 面板地址，已拒绝跳转"),
            _ => Err(LOGIN),
        }
    }
    fn authenticated(&self, req: RequestBuilder) -> Result<RequestBuilder> {
        let mut h = header::HeaderValue::from_str(&self.cookie).map_err(|_| INVALID)?;
        h.set_sensitive(true);
        Ok(req.header(header::COOKIE, h))
    }
    pub async fn logout(&self) -> Result<()> {
        let req = session_request(&self.client, &self.site, Method::DELETE)?;
        match net::send(self.authenticated(req)?).await?.status().as_u16() {
            204 | 401 => Ok(()),
            _ => Err("服务端未确认退出"),
        }
    }
    fn request(&self, mode: &Mode) -> Result<RequestBuilder> {
        let mut url = self.site.join("api/v1/status").map_err(|_| ADDRESS)?;
        url.query_pairs_mut().append_pair("mode", mode.key());
        if let Mode::Manual(id) = mode {
            if !valid_route(id) {
                return Err(INVALID);
            }
            url.query_pairs_mut().append_pair("route", id);
        }
        self.authenticated(self.client.get(url))
    }
    pub async fn status(&self, mode: Mode) -> Result<Status> {
        let data: Status = net::read(self.request(&mode)?, 256 * 1024).await?;
        data.check(&mode)?;
        Ok(data)
    }
}

#[derive(Deserialize)]
pub(super) struct Status {
    pub now: i64,
    pub name: String,
    pub mode: String,
    pub selected: String,
    pub routes: Vec<Route>,
    pub stale: bool,
    pub snapshot: Option<Snapshot>,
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
    pub total: u64,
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
    pub cpu: Option<f64>,
    pub memory: Option<u64>,
    pub memory_limit: Option<u64>,
    pub rx: Option<u64>,
    pub tx: Option<u64>,
}

fn valid_route(id: &str) -> bool {
    id.len() <= 32
        && id.as_bytes().first().is_some_and(u8::is_ascii_lowercase)
        && id
            .bytes()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || b"_-".contains(&c))
}

impl Status {
    pub fn check(&self, mode: &Mode) -> Result<()> {
        use super::super::{valid_text, valid_time};
        use std::collections::HashSet;
        let mut seen = HashSet::new();
        if !valid_time(self.now)
            || !valid_text(&self.name, 48)
            || self.mode != mode.key()
            || !(1..=12).contains(&self.routes.len())
            || self.routes.iter().any(|r| {
                !valid_route(&r.id)
                    || !seen.insert(&r.id)
                    || !valid_text(&r.name, 48)
                    || !(0.0..=100.0).contains(&r.loss_percent)
                    || (r.last_seen != 0 && !valid_time(r.last_seen))
            })
            || (!self.selected.is_empty() && !seen.contains(&self.selected))
            || matches!(mode, Mode::Manual(id) if !seen.contains(id) || (!self.selected.is_empty() && id!=&self.selected))
        {
            return Err(INVALID);
        }
        if let Some(snapshot) = &self.snapshot {
            let mut names = HashSet::new();
            if !valid_time(snapshot.captured_at)
                || snapshot.containers.len() > 256
                || snapshot.total < snapshot.containers.len() as u64
                || snapshot.containers.iter().any(|c| {
                    c.name.len() > 128
                        || !c
                            .name
                            .as_bytes()
                            .first()
                            .is_some_and(u8::is_ascii_alphanumeric)
                        || !c
                            .name
                            .bytes()
                            .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
                        || !names.insert(&c.name)
                        || c.cpu.is_some_and(|v| !v.is_finite() || v < 0.)
                        || c.started_at.is_some_and(|v| v != 0 && !valid_time(v))
                })
            {
                return Err(INVALID);
            }
        }
        Ok(())
    }

    pub fn expired(&self, elapsed: u64) -> bool {
        self.stale
            || !self
                .routes
                .iter()
                .any(|r| r.online && r.id == self.selected)
            || self
                .snapshot
                .as_ref()
                .is_none_or(|s| (self.now - s.captured_at).max(0) as u64 + elapsed > 90)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn console_session_stays_at_the_confirmed_site() {
        for invalid in [
            "http://example.org",
            "https://x@y.invalid/",
            "https://example.org/a/../b/",
            "https://example.org/?k=1",
            "https://example.org/x#bad",
        ] {
            assert!(base(invalid).is_err());
        }
        let site = base("https://example.org/panel").unwrap();
        let mut h = header::HeaderMap::new();
        let v = format!(
            "{COOKIE}={}; Path=/panel/; Secure; HttpOnly; SameSite=Strict",
            "a".repeat(64)
        );
        h.append(header::SET_COOKIE, v.parse().unwrap());
        let cookie = read_cookie(&h, &site).unwrap();
        assert!(read_cookie(&h, &base("https://example.org/other/").unwrap()).is_err());
        h.append(header::SET_COOKIE, v.parse().unwrap());
        assert!(read_cookie(&h, &site).is_err());
        let s = Session {
            site,
            cookie,
            client: net::client().unwrap(),
        };
        let req = s
            .request(&Mode::Manual("edge".into()))
            .unwrap()
            .build()
            .unwrap();
        assert_eq!(
            req.url().as_str(),
            "https://example.org/panel/api/v1/status?mode=manual&route=edge"
        );
        assert!(req.headers()[header::COOKIE].is_sensitive());
        assert!(!req.headers().contains_key(header::AUTHORIZATION));
        assert!(s.request(&Mode::Manual("a&mode=auto".into())).is_err());
        let req = session_request(&s.client, &s.site, Method::POST)
            .unwrap()
            .build()
            .unwrap();
        assert_eq!(req.headers()[header::ORIGIN], "https://example.org");
        assert_eq!(req.headers()["X-Litz-Request"], "console");
    }
}
