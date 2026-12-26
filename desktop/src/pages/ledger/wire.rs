//! One cancellable MCP operation per user action, no discovery, cookies or redirects.
use super::model::*;
use reqwest::{header, Client, Url};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value as V};
use std::{net::Ipv4Addr, time::Duration};

const MAX_RESPONSE: usize = 3 * 1024 * 1024;
const ENDPOINT: &str = "请填写最终 HTTPS 地址，不含参数、账户、令牌或跳转片段。";
const DIRECT: &str = "请核对 LITZBEE1 连接串、端口与叶证书指纹。";

#[derive(Default, Clone, Serialize, Deserialize)]
pub struct Login {
    pub service: String,
    pub site: String,
    pub token: String,
}
struct Route {
    endpoint: Url,
    private: Option<(Ipv4Addr, [u8; 32])>,
}
fn https(raw: &str, root: bool) -> Result<Url> {
    let raw = raw.trim();
    require(
        (9..=1024).contains(&raw.len())
            && raw.to_ascii_lowercase().starts_with("https://")
            && !raw.to_ascii_lowercase().contains("bcmcp_")
            && raw.as_bytes()[8] != b'/'
            && !raw.contains(['\\', '?', '#', '@', '%', '|'])
            && raw.bytes().all(|b| b.is_ascii_graphic())
            && !raw.split('/').any(|p| p == "." || p == ".."),
        ENDPOINT,
    )?;
    let mut url = Url::parse(raw).map_err(|_| ENDPOINT)?;
    require(
        url.scheme() == "https"
            && url.has_host()
            && url.username().is_empty()
            && url.password().is_none()
            && !url.path().contains('%')
            && url.query().is_none()
            && url.fragment().is_none(),
        ENDPOINT,
    )?;
    if root {
        let path = url.path().trim_end_matches('/');
        let path = path
            .strip_suffix("/api/v1/mcp")
            .unwrap_or(path)
            .trim_end_matches('/');
        url.set_path(&format!("{path}/"));
    }
    Ok(url)
}

impl Login {
    pub fn website(&self) -> Result<Option<Url>> {
        if !self.site.trim().is_empty() {
            https(&self.site, false).map(Some)
        } else if self
            .service
            .trim()
            .to_ascii_lowercase()
            .starts_with("https://")
        {
            https(&self.service, true).map(Some)
        } else {
            Ok(None)
        }
    }
    fn route(&self) -> Result<Route> {
        self.website()?;
        let route = if self.service.contains('|') {
            let parts: Vec<_> = self.service.split('|').collect();
            let ["LITZBEE1", host, "47127", hash] = parts.as_slice() else {
                return Err(DIRECT);
            };
            let ip: Ipv4Addr = host.parse().map_err(|_| DIRECT)?;
            let [a, b, _, _] = ip.octets();
            require(
                a == 100
                    && (64..=127).contains(&b)
                    && ip.to_string() == *host
                    && hash.len() == 64
                    && hash
                        .bytes()
                        .all(|v| v.is_ascii_digit() || (b'a'..=b'f').contains(&v)),
                DIRECT,
            )?;
            let mut bytes = [0; 32];
            for (i, byte) in bytes.iter_mut().enumerate() {
                *byte = u8::from_str_radix(&hash[i * 2..i * 2 + 2], 16).map_err(|_| DIRECT)?;
            }
            let endpoint =
                Url::parse(&format!("https://{ip}:47127/api/v1/mcp")).map_err(|_| DIRECT)?;
            Route {
                endpoint,
                private: Some((ip, bytes)),
            }
        } else {
            let endpoint = https(&self.service, true)?
                .join("api/v1/mcp")
                .map_err(|_| ENDPOINT)?;
            Route {
                endpoint,
                private: None,
            }
        };
        require(
            self.token.starts_with("bcmcp_")
                && (14..=1024).contains(&self.token.len())
                && self.token.bytes().all(|b| b.is_ascii_graphic()),
            "请粘贴 BeeCount 个人令牌原文，检查首尾空格。",
        )?;
        Ok(route)
    }
    pub fn host(&self) -> String {
        self.route()
            .ok()
            .and_then(|r| r.endpoint.host_str().map(str::to_owned))
            .unwrap_or_default()
    }
}

pub struct Http {
    client: Client,
    endpoint: Url,
    token: String,
}
impl Http {
    pub fn new(login: Login) -> Result<Self> {
        let route = login.route()?;
        let mut client = Client::builder()
            .https_only(true)
            .http1_only()
            .no_proxy()
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(30))
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never());
        if let Some((ip, hash)) = route.private {
            client = client.use_preconfigured_tls(crate::pages::tools::pinned(ip, hash)?);
        }
        Ok(Self {
            client: client.build().map_err(|_| NETWORK)?,
            endpoint: route.endpoint,
            token: login.token,
        })
    }
}

pub trait Wire {
    async fn send(&mut self, frame: V, version: Option<&str>) -> Result<V>;
}
fn status(code: u16, location: &str) -> Result<()> {
    match code {
        200..=299 => Ok(()),
        300..=399
            if location.contains("cloudflareaccess.com/")
                || location.contains("/cdn-cgi/access/login") =>
        {
            Err("Cloudflare Access 要求网页登录，已拒绝转发令牌。")
        }
        300..=399 => Err("服务要求跳转，已拒绝转发令牌。请核对最终地址。"),
        401 | 403 => Err(DENIED),
        429 => Err("请求过多，请稍后手动刷新。"),
        500..=599 => Err(NETWORK),
        _ => Err(INVALID),
    }
}

impl Wire for Http {
    async fn send(&mut self, frame: V, version: Option<&str>) -> Result<V> {
        let mut request = self
            .client
            .post(self.endpoint.clone())
            .bearer_auth(&self.token)
            .header(header::ACCEPT, "application/json, text/event-stream")
            .header(header::CACHE_CONTROL, "no-store")
            .header(header::CONTENT_TYPE, "application/json")
            .body(frame.to_string());
        if let Some(v) = version {
            request = request.header("MCP-Protocol-Version", v);
        }
        let mut response = request.send().await.map_err(|_| NETWORK)?;
        let get = |key: header::HeaderName| {
            response
                .headers()
                .get(key)
                .and_then(|h| h.to_str().ok())
                .unwrap_or("")
        };
        status(response.status().as_u16(), get(header::LOCATION))?;
        let content = get(header::CONTENT_TYPE)
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        require(
            !content.eq_ignore_ascii_case("text/html"),
            "接口返回网页，请检查访问网关及 MCP 端点。",
        )?;
        if frame.get("id").is_none() {
            return Ok(V::Null);
        }
        require(content.eq_ignore_ascii_case("application/json"), INVALID)?;
        let mut bytes = vec![];
        while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK)? {
            require(
                bytes.len() + chunk.len() <= MAX_RESPONSE,
                "响应超过 3 MiB，请缩小查询范围。",
            )?;
            bytes.extend_from_slice(&chunk);
        }
        serde_json::from_slice(&bytes).map_err(|_| INVALID)
    }
}

fn remote_failure(v: &V) -> &'static str {
    let message = v.to_string().to_lowercase();
    if [
        "ledger not found",
        "ledger_not_found",
        "ambiguous ledger identifier",
    ]
    .iter()
    .any(|s| message.contains(s))
    {
        OWNER
    } else if message.contains("cursor_invalidated") || message.contains("revision_conflict") {
        CHANGED
    } else if [
        "required scope",
        "insufficient ledger role",
        "permission denied",
    ]
    .iter()
    .any(|s| message.contains(s))
    {
        DENIED
    } else {
        INVALID
    }
}
fn payload(mut v: V) -> Result<V> {
    if v["isError"] == true {
        return Err(remote_failure(&v));
    }
    if v["structuredContent"].is_object() {
        let mut s = v["structuredContent"].take();
        return Ok(
            if s.as_object()
                .is_some_and(|m| m.len() == 1 && m.contains_key("result"))
            {
                s["result"].take()
            } else {
                s
            },
        );
    }
    let mut out = Vec::new();
    for item in v["content"].as_array().ok_or(INVALID)? {
        require(item["type"] == "text", INVALID)?;
        let data: V =
            serde_json::from_str(item["text"].as_str().ok_or(INVALID)?).map_err(|_| INVALID)?;
        require(data.is_array() || data.is_object(), INVALID)?;
        out.push(data);
    }
    match out.len() {
        0 => Err(INVALID),
        1 => Ok(out.pop().unwrap()),
        _ => Ok(V::Array(out)),
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Tool {
    Context,
    Month,
    Entries,
    Balances,
    Budgets,
    Create,
    Entry,
    Update,
    Delete,
    Account,
    Category,
    Tag,
    Budget,
    Ledger,
    Members,
    Analyze,
    Upload,
    Plan,
    PlanFile,
    History,
    Record,
    Import,
    Undo,
    Export,
}
impl Tool {
    fn name(self) -> &'static str {
        match self {
            Self::Context => "get_bookkeeping_context",
            Self::Month => "get_analytics_summary",
            Self::Entries => "list_transactions",
            Self::Balances => "get_account_balances",
            Self::Budgets => "list_budgets",
            Self::Create => "create_transaction",
            Self::Entry => "get_transaction",
            Self::Update => "update_transaction",
            Self::Delete => "delete_transaction",
            Self::Account => "manage_account",
            Self::Category => "manage_category",
            Self::Tag => "manage_tag",
            Self::Budget => "manage_budget",
            Self::Ledger => "manage_ledger",
            Self::Members => "list_ledger_members",
            Self::Analyze => "analyze_transactions",
            Self::Upload => "upload_attachment",
            Self::Plan => "preview_import",
            Self::PlanFile => "preview_import_file",
            Self::History => "list_workflow_records",
            Self::Record => "get_workflow_record",
            Self::Import => "execute_import_plan",
            Self::Undo => "undo_import_plan",
            Self::Export => "export_transactions",
        }
    }
}
pub struct Session<W> {
    wire: W,
    version: Option<String>,
    id: u64,
}
impl<W: Wire> Session<W> {
    pub async fn open(wire: W) -> Result<Self> {
        let mut s = Self {
            wire,
            version: None,
            id: 0,
        };
        let data=s.rpc("initialize",json!({"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"Litz","version":"1"}})).await?;
        let v = data["protocolVersion"].as_str().ok_or(INVALID)?;
        require(
            matches!(v, "2025-03-26" | "2025-06-18" | "2025-11-25")
                && data["capabilities"]["tools"].is_object(),
            INVALID,
        )?;
        s.wire
            .send(
                json!({"jsonrpc":"2.0","method":"notifications/initialized"}),
                Some(v),
            )
            .await?;
        s.version = Some(v.into());
        Ok(s)
    }
    async fn rpc(&mut self, method: &str, params: V) -> Result<V> {
        self.id += 1;
        let frame = json!({"jsonrpc":"2.0","id":self.id,"method":method,"params":params});
        let mut reply = self.wire.send(frame, self.version.as_deref()).await?;
        require(reply["jsonrpc"] == "2.0" && reply["id"] == self.id, INVALID)?;
        if reply.get("error").is_some() {
            return Err(remote_failure(&reply["error"]));
        }
        require(reply["result"].is_object(), INVALID)?;
        Ok(reply["result"].take())
    }
    pub async fn resource(&mut self, group: &str, id: &str) -> Result<V> {
        require(
            matches!(group, "attachments" | "exports") && super::cloud_ops::safe_id(id),
            INVALID,
        )?;
        let uri = format!("beecount://{group}/{id}");
        let mut reply = self.rpc("resources/read", json!({"uri":uri})).await?;
        require(
            reply["contents"].as_array().is_some_and(|v| v.len() == 1)
                && reply["contents"][0]["uri"] == uri,
            INVALID,
        )?;
        Ok(reply["contents"][0].take())
    }
    pub async fn call(&mut self, tool: Tool, args: V) -> Result<V> {
        payload(
            self.rpc("tools/call", json!({"name":tool.name(),"arguments":args}))
                .await?,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn final_endpoint_only() {
        let mut form = Login {
            service: "https://ledger.example.invalid/prefix/api/v1/mcp/".into(),
            token: "bcmcp_synthetic_only".into(),
            ..Default::default()
        };
        assert_eq!(
            form.route().unwrap().endpoint.as_str(),
            "https://ledger.example.invalid/prefix/api/v1/mcp"
        );
        assert_eq!(
            form.website().unwrap().unwrap().as_str(),
            "https://ledger.example.invalid/prefix/"
        );
        for bad in [
            "http://example.invalid",
            "https:///example.invalid",
            "https://user@example.invalid",
            "https://example.invalid/a/../",
            "https://example.invalid/%2f",
            "https://example.invalid/#",
            "https://example.invalid/?q",
            "https://example.invalid/bcmcp_fake",
        ] {
            form.service = bad.into();
            assert!(form.route().is_err());
        }
        form.service = format!("LITZBEE1|100.64.0.5|47127|{}", "a".repeat(64));
        assert!(form.route().unwrap().private.is_some());
        assert!(form.website().unwrap().is_none());
        for host in [
            "100.63.0.1",
            "100.128.0.1",
            "100.064.0.1",
            "example.invalid",
        ] {
            form.service = format!("LITZBEE1|{host}|47127|{}", "a".repeat(64));
            assert!(form.route().is_err());
        }
        assert_eq!(status(401, ""), Err(DENIED));
        assert!(status(307, "https://example.invalid").is_err());
        assert!(status(302, "/cdn-cgi/access/login")
            .unwrap_err()
            .contains("Cloudflare"));
    }
    #[test]
    fn only_valid_content_and_fixed_messages() {
        assert_eq!(
            payload(json!({"structuredContent":{"result":[1]}})),
            Ok(json!([1]))
        );
        assert_eq!(
            payload(json!({"content":[{"type":"text","text":"{\"a\":2}"}]})),
            Ok(json!({"a":2}))
        );
        assert_eq!(
            payload(
                json!({"isError":true,"content":[{"text":"CURSOR_INVALIDATED synthetic private message"}]})
            ),
            Err(CHANGED)
        );
        assert!(payload(json!({"content":[{"type":"image"}]})).is_err());
    }
}
