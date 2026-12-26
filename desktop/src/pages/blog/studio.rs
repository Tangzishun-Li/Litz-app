//! Origin-bound Studio protocol. Only interactive password / one-time code login is
//! supported here. A desktop never imports a phone signing key or session.
use super::topics::{Submission, Topic};
use reqwest::{header, redirect::Policy, Client, Method, Url};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::time::Duration;
use uuid::Uuid;
use zeroize::Zeroizing;

const FORMAT: &str = "站点返回的文档格式不兼容，已保留本机草稿";
const SESSION: &str = "登录已过期，请重新登录。草稿保留在本机";
const LIMIT: usize = 16_000_000;

pub(super) fn origin(input: &str) -> Result<String, String> {
    let msg = "请填写 HTTPS 站点首页，不带路径、账号或链接参数";
    let raw = input.trim();
    let url = Url::parse(raw).map_err(|_| msg)?;
    if raw.contains(['@', '\\'])
        || raw.chars().any(char::is_control)
        || raw
            .split_once("://")
            .is_none_or(|(_, host)| host.trim_end_matches('/').contains('/'))
        || url.scheme() != "https"
        || url.host_str().is_none()
        || url.path() != "/"
        || !url.username().is_empty()
        || url.password().is_some()
        || url.fragment().is_some()
        || url.query().is_some()
    {
        return Err(msg.into());
    }
    Ok(url.origin().ascii_serialization())
}

fn valid_id(id: &str) -> bool {
    (1..=100).contains(&id.len())
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
}

#[derive(Clone, PartialEq, Serialize, Deserialize)]
pub(super) struct Article {
    pub local: String,
    pub site: String,
    pub id: String,
    pub version: u64,
    pub title: String,
    pub body: String,
    pub kind: String,
    pub slug: String,
    pub folder: String,
    pub meta: Value,
    pub published: bool,
    pub updated: i64,
}

impl Article {
    pub fn blank(site: &str, kind: &str) -> Self {
        Self {
            local: Uuid::new_v4().to_string(),
            site: site.into(),
            id: String::new(),
            version: 0,
            title: String::new(),
            body: String::new(),
            kind: kind.into(),
            slug: String::new(),
            folder: String::new(),
            meta: json!({}),
            published: false,
            updated: 0,
        }
    }
    pub fn label(&self) -> &'static str {
        if self.kind == "wiki" {
            "知识库"
        } else {
            "文章"
        }
    }
    pub fn name(&self) -> &str {
        if self.title.trim().is_empty() {
            "未命名草稿"
        } else {
            &self.title
        }
    }
    pub fn matches(&self, term: &str) -> bool {
        term.is_empty()
            || [&self.title, &self.folder, &self.slug]
                .into_iter()
                .any(|s| s.to_lowercase().contains(term))
    }
    pub fn check(&self) -> Result<(), String> {
        if (!self.id.is_empty() && (!valid_id(&self.id) || self.site.is_empty()))
            || Uuid::parse_str(&self.local).is_err()
            || !matches!(self.kind.as_str(), "post" | "wiki")
            || !self.meta.is_object()
            || (!self.site.is_empty() && origin(&self.site)? != self.site)
        {
            return Err(FORMAT.into());
        }
        if self.body.len() > LIMIT || serde_json::to_vec(self).map_err(|_| FORMAT)?.len() > LIMIT {
            return Err("单篇文档最多 16 MB，请先拆分草稿".into());
        }
        Ok(())
    }
    fn parse(json: &Value, site: &str, summary: bool) -> Result<Self, String> {
        let mut row = Self::blank(site, "post");
        row.id = match &json["id"] {
            Value::String(s) => s.clone(),
            Value::Number(n) if n.is_u64() => n.to_string(),
            _ => return Err(FORMAT.into()),
        };
        row.kind = json["kind"].as_str().unwrap_or("post").into();
        row.title = json["title"].as_str().ok_or(FORMAT)?.into();
        row.version = json["version"].as_u64().ok_or(FORMAT)?;
        row.slug = json["slug"].as_str().unwrap_or_default().into();
        row.folder = json["folder"].as_str().unwrap_or_default().into();
        row.body = match json["body"].as_str() {
            Some(s) => s.into(),
            None if summary => String::new(),
            _ => return Err(FORMAT.into()),
        };
        row.meta = json
            .get("meta")
            .filter(|m| !m.is_null())
            .cloned()
            .unwrap_or_else(|| json!({}));
        row.published = json["published"].as_bool() == Some(true)
            || json["published"].is_object()
            || json["published"].as_u64() == Some(1);
        if !valid_id(&row.id) {
            return Err(FORMAT.into());
        }
        row.check()?;
        Ok(row)
    }
    pub fn same_document(&self, other: &Self) -> bool {
        self.site == other.site && self.id == other.id && self.document() == other.document()
    }
    fn document(&self) -> Value {
        json!({"kind":self.kind,"slug":self.slug,"folder":self.folder,"title":self.title,
            "body":self.body,"meta":self.meta,"version":self.version})
    }
}

#[derive(Clone)]
pub(super) struct Session {
    pub site: String,
    cookie: Zeroizing<String>,
    #[cfg(test)]
    root: Option<reqwest::Certificate>,
}

#[derive(Debug)]
pub(super) struct Failure {
    pub message: String,
    pub expired: bool,
    pub topics_denied: bool,
}

impl From<String> for Failure {
    fn from(message: String) -> Self {
        Self {
            message,
            expired: false,
            topics_denied: false,
        }
    }
}

impl From<&str> for Failure {
    fn from(message: &str) -> Self {
        message.to_string().into()
    }
}

type Reply<T> = Result<T, Failure>;
pub(super) type Revisions = Vec<(u64, u64)>;

fn session_cookie(headers: &header::HeaderMap) -> Reply<Zeroizing<String>> {
    let mut pair = None;
    for val in headers.get_all(header::SET_COOKIE).iter() {
        let Some(cookie) = val.to_str().ok().and_then(|v| v.split(';').next()) else {
            continue;
        };
        let Some(s) = cookie.trim().strip_prefix("studio_session=") else {
            continue;
        };
        if pair.is_some()
            || s.is_empty()
            || s.len() > 4096
            || !s
                .bytes()
                .all(|b| b.is_ascii_graphic() && !b",;\"\\".contains(&b))
        {
            return Err("工作室会话无效，请核对站点".into());
        }
        pair = Some(Zeroizing::new(format!("studio_session={s}")));
    }
    pair.ok_or_else(|| "站点未返回工作室会话".into())
}

impl Session {
    #[cfg(test)]
    pub(super) fn synthetic() -> Self {
        Self {
            site: "https://example.invalid".into(),
            cookie: Zeroizing::default(),
            root: None,
        }
    }

    pub async fn login(
        site: String,
        password: Zeroizing<String>,
        code: Zeroizing<String>,
    ) -> Reply<Self> {
        let site = origin(&site)?;
        let mut session = Self {
            site,
            cookie: Zeroizing::new(String::new()),
            #[cfg(test)]
            root: None,
        };
        session.authenticate(password, code).await?;
        Ok(session)
    }

    async fn authenticate(
        &mut self,
        password: Zeroizing<String>,
        code: Zeroizing<String>,
    ) -> Reply<()> {
        let payload = json!({"password":password.as_str(),"code":code.as_str()});
        let (_, cookie) = self.request(Method::POST, "/login", Some(payload)).await?;
        self.cookie = cookie.ok_or("工作室会话无效")?;
        Ok(())
    }

    async fn request(
        &self,
        method: Method,
        path: &str,
        payload: Option<Value>,
    ) -> Reply<(Value, Option<Zeroizing<String>>)> {
        let login = path == "/login";
        let topics = path == "/repo-topics" || path.starts_with("/repo-topics/");
        let url = format!("{}/api/studio{path}", self.site);
        // No ambient cookies, redirects, repeated writes or cross-site login fallbacks.
        let builder = Client::builder()
            .redirect(Policy::none())
            .timeout(Duration::from_secs(22))
            .connect_timeout(Duration::from_secs(8))
            .retry(reqwest::retry::never());
        let builder = builder.https_only(true);
        #[cfg(test)]
        let builder = if let Some(root) = self.root.as_ref() {
            builder.add_root_certificate(root.clone()).no_proxy()
        } else {
            builder
        };
        let client = builder.build().map_err(|_| "无法启动工作室连接")?;
        let mut req = client
            .request(method, url)
            .header(header::ORIGIN, &self.site)
            .header("X-Studio", "1")
            .header(header::ACCEPT, "application/json")
            .header(header::CACHE_CONTROL, "no-store");
        if !login {
            if self.cookie.is_empty() {
                return Err(SESSION.into());
            }
            let mut value =
                header::HeaderValue::from_str(&self.cookie).map_err(|_| "工作室会话格式无效")?;
            value.set_sensitive(true);
            req = req.header(header::COOKIE, value);
        }
        if let Some(payload) = payload {
            req = req.json(&payload);
        }
        let mut response = req
            .send()
            .await
            .map_err(|_| "站点未确认请求，请先核对站点文档和网络")?;
        match response.status().as_u16() {
            200..=299 => {}
            400 | 422 if topics => return Err("请检查仓库名、评分、标签和链接格式。".into()),
            status @ (401 | 403) if topics => {
                return Err(Failure {
                    expired: status == 401,
                    topics_denied: true,
                    message: if status == 401 {
                        "登录已过期，已清除站点选题。请重新登录原工作室。"
                    } else {
                        "当前授权无法访问选题，已清除站点选题。请恢复权限后刷新，站点文档仍可用。"
                    }
                    .into(),
                })
            }
            404 if topics => return Err("未找到选题或站点尚未支持选题工作台。".into()),
            409 if topics => return Err("仓库重复或版本冲突。请刷新选题，核对后再保存。".into()),
            400 => return Err("请检查标题、链接名和目录。发布后的链接不能修改".into()),
            401 if login => return Err("密码或动态码不正确".into()),
            401 => {
                return Err(Failure {
                    message: SESSION.into(),
                    expired: true,
                    topics_denied: false,
                })
            }
            403 => return Err("网站不接受此来源，请核对站点和登录设置".into()),
            409 => {
                return Err(
                    "站点已有新版本或链接名冲突。已保留本机草稿，请重新读取站点版本后对照".into(),
                )
            }
            429 => return Err("操作过于频繁，请稍后再试".into()),
            code => return Err(format!("工作室未完成请求（HTTP {code}）").into()),
        }
        let cookie = if login {
            Some(session_cookie(response.headers())?)
        } else {
            None
        };
        let mut body = vec![];
        while let Some(chunk) = response
            .chunk()
            .await
            .map_err(|_| "响应中断，请核对站点状态")?
        {
            if body.len() + chunk.len() > LIMIT {
                return Err("站点返回内容过大".into());
            }
            body.extend_from_slice(&chunk);
        }
        if path == "/logout" && body.is_empty() {
            return Ok((json!({}), None));
        }
        let invalid = if topics {
            "无法读取站点返回的选题，请核对工作室版本。"
        } else {
            FORMAT
        };
        let data: Value = serde_json::from_slice(&body).map_err(|_| invalid)?;
        if !data.is_object() {
            return Err(invalid.into());
        }
        Ok((data, cookie))
    }

    pub async fn topics(&self) -> Reply<Vec<Topic>> {
        let (data, _) = self.request(Method::GET, "/repo-topics", None).await?;
        Ok(Topic::list(data)?)
    }

    pub async fn save_topic(&self, change: Submission) -> Reply<Topic> {
        let (method, path) = match change.target() {
            Some(id) => (Method::PUT, format!("/repo-topics/{id}")),
            None => (Method::POST, "/repo-topics".into()),
        };
        let (data, _) = self
            .request(method, &path, Some(change.body.clone()))
            .await?;
        Ok(change.accepted(data)?)
    }

    fn path(&self, article: &Article) -> Reply<String> {
        if article.site != self.site || !valid_id(&article.id) {
            return Err("文档不属于当前站点".into());
        }
        Ok(format!("/documents/{}", article.id))
    }
    pub async fn logout(&self) -> Reply<()> {
        self.request(Method::POST, "/logout", Some(json!({})))
            .await?;
        Ok(())
    }
    pub async fn list(&self) -> Reply<Vec<Article>> {
        let (data, _) = self.request(Method::GET, "/documents", None).await?;
        let items = data["items"].as_array().ok_or(FORMAT)?;
        items
            .iter()
            .filter(|item| {
                item["deleted"].as_bool() != Some(true)
                    && item["deleted"].as_u64().unwrap_or(0) == 0
            })
            .map(|item| Article::parse(item, &self.site, true).map_err(Failure::from))
            .collect()
    }
    pub async fn read(&self, article: &Article) -> Reply<Article> {
        let (data, _) = self
            .request(Method::GET, &self.path(article)?, None)
            .await?;
        let fresh = Article::parse(&data, &self.site, false)?;
        if fresh.id != article.id {
            return Err(FORMAT.into());
        }
        Ok(fresh)
    }
    pub async fn history(&self, article: &Article) -> Reply<Revisions> {
        let path = format!("{}/revisions", self.path(article)?);
        let (data, _) = self.request(Method::GET, &path, None).await?;
        data["items"]
            .as_array()
            .ok_or(FORMAT)?
            .iter()
            .map(|row| {
                Ok((
                    row["id"].as_u64().ok_or(FORMAT)?,
                    row["version"].as_u64().ok_or(FORMAT)?,
                ))
            })
            .collect()
    }
    pub async fn revision(&self, article: &Article, id: u64) -> Reply<Article> {
        let path = format!("{}/revisions/{id}", self.path(article)?);
        let (data, _) = self.request(Method::GET, &path, None).await?;
        let mut copy = article.clone();
        copy.local = Uuid::new_v4().to_string();
        copy.title = data["title"].as_str().ok_or(FORMAT)?.into();
        copy.body = data["body"].as_str().ok_or(FORMAT)?.into();
        if let Some(meta) = data.get("meta").filter(|m| !m.is_null()) {
            copy.meta = meta.clone();
        }
        copy.check()?;
        Ok(copy)
    }
    pub async fn submit(&self, article: &Article, publish: bool) -> Reply<Article> {
        article.check()?;
        if article.title.trim().is_empty()
            || !(article.site.is_empty() || self.site == article.site)
        {
            return Err("请核对标题和站点".into());
        }
        let (path, method) = if article.id.is_empty() {
            ("/documents".into(), Method::POST)
        } else {
            (self.path(article)?, Method::PUT)
        };
        let mut payload = article.document();
        payload["action"] = json!(if publish { "publish" } else { "save" });
        let (data, _) = self.request(method, &path, Some(payload)).await?;
        let mut saved = Article::parse(&data, &self.site, false)?;
        if (!article.id.is_empty() && saved.id != article.id)
            || saved.version < article.version
            || (publish && !saved.published)
        {
            return Err("站点未确认此版本，请先刷新站点文档".into());
        }
        saved.local = article.local.clone();
        Ok(saved)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pages::blog::topics::tests as fixture;
    use rustls::{pki_types::PrivatePkcs8KeyDer, ServerConfig, ServerConnection, StreamOwned};
    use std::{
        io::{BufRead, BufReader, Read, Write},
        net::TcpListener,
        sync::Arc,
    };

    #[test]
    fn rejects_duplicate_sessions_and_invalid_document_ids() {
        let mut headers = header::HeaderMap::new();
        headers.append(header::SET_COOKIE, "studio_session=one".parse().unwrap());
        headers.append(header::SET_COOKIE, "studio_session=two".parse().unwrap());
        assert!(session_cookie(&headers).is_err());
        for id in ["../archive", "a?x=1", "a/b", ""] {
            assert!(Article::parse(
                &json!({"id":id,"title":"合成","version":1,"body":"合成"}),
                "https://example.invalid",
                false
            )
            .is_err());
        }
    }

    #[test]
    fn synthetic_tls_studio_roundtrip_login_documents_publish_conflict_history_logout() {
        let socket = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let site = format!("https://{}", socket.local_addr().unwrap());
        let cert = rcgen::generate_simple_self_signed(vec!["127.0.0.1".into()]).unwrap();
        let root = reqwest::Certificate::from_der(cert.cert.der().as_ref()).unwrap();
        let key = PrivatePkcs8KeyDer::from(cert.key_pair.serialize_der());
        let config = Arc::new(
            ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_no_client_auth()
                .with_single_cert(vec![cert.cert.der().clone()], key.into())
                .unwrap(),
        );
        let server_site = site.clone();
        let worker = std::thread::spawn(move || {
            let mut article = json!({"id":"demo-7","kind":"wiki","title":"山河","body":"初版","slug":"demo","folder":"papers",
                "meta":{"tag":"safe"},"version":1,"published":false});
            for (n, (method, path)) in [
                ("POST", "/login"),
                ("POST", "/documents"),
                ("GET", "/documents"),
                ("GET", "/documents/demo-7"),
                ("PUT", "/documents/demo-7"),
                ("GET", "/documents/demo-7/revisions"),
                ("GET", "/documents/demo-7/revisions/17"),
                ("PUT", "/documents/demo-7"),
                ("GET", "/documents"),
                ("GET", "/documents"),
                ("POST", "/repo-topics"),
                ("GET", "/repo-topics"),
                ("PUT", "/repo-topics/00112233-4455-4677-8899-aabbccddeeff"),
                ("PUT", "/repo-topics/00112233-4455-4677-8899-aabbccddeeff"),
                ("POST", "/repo-topics"),
                ("GET", "/repo-topics"),
                ("PUT", "/repo-topics/00112233-4455-4677-8899-aabbccddeeff"),
                ("GET", "/repo-topics"),
                ("GET", "/documents"),
                ("POST", "/logout"),
            ]
            .into_iter()
            .enumerate()
            {
                let (stream, peer) = socket.accept().unwrap();
                assert!(peer.ip().is_loopback());
                stream
                    .set_read_timeout(Some(Duration::from_secs(5)))
                    .unwrap();
                stream
                    .set_write_timeout(Some(Duration::from_secs(5)))
                    .unwrap();
                let tls = ServerConnection::new(config.clone()).unwrap();
                let mut reader = BufReader::new(StreamOwned::new(tls, stream));
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                assert_eq!(line.trim(), format!("{method} /api/studio{path} HTTP/1.1"));
                let mut headers = std::collections::HashMap::new();
                loop {
                    line.clear();
                    assert!(reader.read_line(&mut line).unwrap() > 0);
                    if line.trim().is_empty() {
                        break;
                    }
                    let (k, v) = line.trim().split_once(':').unwrap();
                    headers.insert(k.to_ascii_lowercase(), v.trim().to_string());
                }
                assert_eq!(headers["origin"], server_site);
                assert_eq!(headers["x-studio"], "1");
                if n == 0 {
                    assert!(!headers.contains_key("cookie"));
                } else {
                    assert_eq!(headers["cookie"], "studio_session=synthetic");
                }
                let bytes = headers
                    .get("content-length")
                    .and_then(|v| v.parse::<usize>().ok())
                    .unwrap_or_default();
                let mut payload = vec![0u8; bytes];
                reader.read_exact(&mut payload).unwrap();
                let data = if bytes > 0 {
                    serde_json::from_slice::<Value>(&payload).unwrap()
                } else {
                    Value::Null
                };
                let mut code = "200 OK";
                let mut extra = "";
                let response = match n {
                    0 => {
                        assert_eq!(data, json!({"password":"demo","code":"000000"}));
                        extra = "Set-Cookie: studio_session=synthetic; HttpOnly; Secure\r\n";
                        json!({})
                    }
                    1 => {
                        assert_eq!(data["action"], "save");
                        assert_eq!(data["version"], 0);
                        assert!(data.get("site").is_none() && data.get("local").is_none());
                        article.clone()
                    }
                    2 => json!({"items":[article,{"deleted":1}]}),
                    3 => article.clone(),
                    4 => {
                        assert_eq!(data["action"], "publish");
                        assert_eq!(data["version"], 1);
                        assert_eq!(data["meta"], json!({"tag":"safe"}));
                        article["version"] = json!(2);
                        article["published"] = json!({"at":"today"});
                        article.clone()
                    }
                    5 => json!({"items":[{"id":17,"version":1}]}),
                    6 => json!({"title":"原稿","body":"更早的正文","slug":"obsolete","version":1}),
                    7 => {
                        code = "409 Conflict";
                        json!({"error":"sensitive"})
                    }
                    8 => {
                        code = "401 Unauthorized";
                        json!({})
                    }
                    9 => {
                        code = "302 Found";
                        extra = "Location: /should-not-follow\r\n";
                        json!({})
                    }
                    10 => {
                        assert_eq!(data, json!({"repo":"Demo/Example","source":"stars"}));
                        fixture::created()
                    }
                    11 => {
                        assert!(data.is_null());
                        json!({"schema":1,"items":[fixture::item(1)]})
                    }
                    12 => {
                        assert_eq!(data, json!({"version":1,"selected":true}));
                        let mut reply = fixture::item(2);
                        reply["selected"] = json!(true);
                        reply
                    }
                    13 | 14 => {
                        code = "409 Conflict";
                        json!({"error":"private value"})
                    }
                    15 | 16 => {
                        code = if n == 15 {
                            "403 Forbidden"
                        } else {
                            "401 Unauthorized"
                        };
                        json!({"error":"private value"})
                    }
                    17 => json!({"schema":1,"items":[]}),
                    18 => json!({"items":[article]}),
                    _ => json!({}),
                }
                .to_string();
                write!(reader.get_mut(),"HTTP/1.1 {code}\r\n{extra}Content-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{response}",response.len()).unwrap();
                reader.get_mut().flush().unwrap();
            }
        });
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        runtime.block_on(async {
            let mut session = Session {
                site,
                cookie: Zeroizing::default(),
                root: Some(root),
            };
            session
                .authenticate(
                    Zeroizing::new("demo".into()),
                    Zeroizing::new("000000".into()),
                )
                .await
                .unwrap();
            let mut post = Article::blank("", "wiki");
            post.title = "山河".into();
            post.body = "初版".into();
            let saved = session.submit(&post, false).await.unwrap();
            assert_eq!(saved.local, post.local);
            let list = session.list().await.unwrap();
            assert_eq!(list.len(), 1);
            let read = session.read(&list[0]).await.unwrap();
            let published = session.submit(&read, true).await.unwrap();
            assert!(published.published && published.version == 2);
            assert_eq!(session.history(&published).await.unwrap(), vec![(17, 1)]);
            let restored = session.revision(&published, 17).await.unwrap();
            assert_ne!(restored.local, published.local);
            assert_eq!(restored.title, "原稿");
            assert_eq!(restored.slug, "demo");
            assert_eq!(restored.version, 2);
            let err = session.submit(&read, false).await.err().unwrap();
            assert!(err.message.contains("冲突") && !err.message.contains("sensitive"));
            assert!(session.list().await.err().unwrap().expired);
            assert!(session.list().await.err().unwrap().message.contains("302"));
            let mut other = read;
            other.site = "https://example.invalid".into();
            assert!(session.submit(&other, true).await.is_err());
            assert!(session.read(&other).await.is_err());
            let created = session.save_topic(fixture::create()).await.unwrap();
            let mut list = session.topics().await.unwrap();
            assert_eq!(list.len(), 1);
            let selected = session
                .save_topic(fixture::select(list.remove(0)))
                .await
                .unwrap();
            assert_eq!(selected.version, 2);
            for request in [fixture::select(created), fixture::create()] {
                let conflict = session.save_topic(request).await.err().unwrap();
                assert!(
                    conflict.message.contains("冲突")
                        && !conflict.message.contains("private value")
                );
            }
            let denied = session.topics().await.err().unwrap();
            assert!(
                denied.topics_denied
                    && !denied.expired
                    && !denied.message.contains("private value")
            );
            let expired = session
                .save_topic(fixture::select(selected))
                .await
                .err()
                .unwrap();
            assert!(
                expired.topics_denied
                    && expired.expired
                    && !expired.message.contains("private value")
            );

            // A Studio login from the workbench reads topics first. Upon
            // returning to the shelf the same session must read its documents.
            use crate::pages::blog::{Blog, Done};
            let mut blog = Blog::default();
            let mut store = crate::shared::Store::memory();
            blog.topics.open = true;
            blog.finish(&mut store, Done::Login(session.clone()))
                .unwrap();
            let receive = |blog: &mut Blog| {
                let pending = blog.pending.take().unwrap();
                pending
                    .rx
                    .recv_timeout(Duration::from_secs(6))
                    .unwrap()
                    .unwrap()
            };
            let topics = receive(&mut blog);
            assert!(matches!(topics, Done::Topics(_)));
            blog.finish(&mut store, topics).unwrap();
            assert!(!blog.documents_loaded && blog.back());
            let documents = receive(&mut blog);
            assert!(matches!(documents, Done::List(_)));
            blog.finish(&mut store, documents).unwrap();
            assert!(blog.documents_loaded && blog.remote.len() == 1);
            session.logout().await.unwrap();
        });
        worker.join().unwrap();
    }
}
