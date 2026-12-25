//! Authenticated envelope and the transport shared by pairing, administration and sync.
use super::schema::{self, hex, KINDS};
use crate::shared::Change;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD as B64, Engine};
use reqwest::{Client, Url};
use ring::{
    aead, hmac,
    rand::{SecureRandom, SystemRandom},
};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use serde_json::{json, Value};
use std::time::Duration;
use zeroize::Zeroizing;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Fault {
    Address,
    PairCode,
    Credentials,
    Access,
    Capacity,
    Busy,
    Network,
    Data,
    Recovery,
    Grant,
    Scope,
    Store,
    Key,
    TooLarge,
}
impl Fault {
    pub fn message(self) -> &'static str {
        match self {
            Self::Address => "请填写自己的 HTTPS 地址，路径为 /litz-sync/v1/。",
            Self::PairCode => "配对码已使用或已过期，请重新获取。",
            Self::Credentials => "设备授权失效。请保留同步密钥和待同步内容，先不要移除本机连接。如服务刚从备份恢复，请在「设备与邀请」中选择「服务恢复后重新配对」。否则请联系管理员核对设备授权。",
            Self::Access => "权限不足或同步密钥不匹配。请核对密钥与设备。",
            Self::Capacity => "中转空间已满或设备数已达上限。",
            Self::Busy => "请求较多，稍后重试。",
            Self::Network => "连接中断。本地修改已保留，恢复网络后会重试。",
            Self::Data => "收到无法核验的资料，已保留本机内容。请检查两端版本。",
            Self::Recovery => "中转版本已变化。请核对备份并重新检查远端版本。",
            Self::Grant => "所选同步类别超过当前服务端许可范围，请重新核对设备授权。",
            Self::Scope => "服务器不支持按设备选择同步类别，请先更新服务器；不会降级为全量授权。",
            Self::Store => "本机资料未能安全保存，已停止交换。请检查可用空间和系统密钥库。",
            Self::Key => "请检查一次码和 86 位同步密钥。",
            Self::TooLarge => "单项上限为 48 KiB，超限内容完整保留在本机。可手动分成多个较小的歌单分批同步，或缩短播放队列。",
        }
    }
}
pub(super) type Result<T> = std::result::Result<T, Fault>;
pub(super) fn random<const N: usize>() -> Result<[u8; N]> {
    let mut out = [0u8; N];
    SystemRandom::new().fill(&mut out).map_err(|_| Fault::Key)?;
    Ok(out)
}
pub(super) fn endpoint(s: &str) -> Result<String> {
    let mut url = Url::parse(s.trim()).map_err(|_| Fault::Address)?;
    let local_test = cfg!(test) && url.scheme() == "http" && url.host_str() == Some("127.0.0.1");
    if url.port() == Some(0)
        || !(url.scheme() == "https" || local_test)
        || url.host_str().is_none()
        || url.password().is_some()
        || !url.username().is_empty()
        || url.query().is_some()
        || url.fragment().is_some()
        || !matches!(url.path(), "/" | "/litz-sync/v1" | "/litz-sync/v1/")
        || s.len() > 480
        || s.contains(['@', '\\'])
        || s.chars().any(char::is_control)
    {
        return Err(Fault::Address);
    }
    url.set_path("/litz-sync/v1/");
    Ok(url.to_string())
}
/// A short-lived first-owner ticket, never a URL containing a token or a secret.
/// Reject extra lines before any value is allowed to change the pairing form.
pub(super) fn initial_pair(input: &str) -> Result<(String, String)> {
    if input.len() > 512 || !input.is_ascii() {
        return Err(Fault::Key);
    }
    let normalized = input.replace("\r\n", "\n");
    let body = normalized.strip_suffix('\n').unwrap_or(&normalized);
    let (root, code) = body.split_once('\n').ok_or(Fault::Key)?;
    let host = root
        .strip_prefix("https://")
        .and_then(|v| v.strip_suffix("/litz-sync/v1/"))
        .filter(|s| {
            !s.is_empty()
                && !s.ends_with(':')
                && s.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b".-:[]".contains(&b))
        })
        .ok_or(Fault::Address)?;
    let url = Url::parse(root).map_err(|_| Fault::Address)?;
    let authority = format!(
        "{}{}",
        url.host_str().ok_or(Fault::Address)?,
        url.port().map_or(String::new(), |p| format!(":{p}"))
    );
    if url.port() == Some(0)
        || !(host.eq_ignore_ascii_case(&authority)
            || (url.port().is_none() && host.eq_ignore_ascii_case(&format!("{authority}:443"))))
    {
        return Err(Fault::Address);
    }
    if !code.starts_with("O-") || !valid_code(code) {
        return Err(Fault::Key);
    }
    Ok((endpoint(root)?, code.to_owned()))
}

#[derive(Serialize, Deserialize, Clone)]
pub(super) struct Session {
    pub root: String,
    pub token: String,
    pub vault: String,
    pub device: String,
    pub owner: bool,
    pub secret: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub grants: Option<Vec<String>>,
}
impl Drop for Session {
    fn drop(&mut self) {
        zeroize::Zeroize::zeroize(&mut self.secret);
        zeroize::Zeroize::zeroize(&mut self.token);
    }
}
impl Session {
    pub fn allows(&self, kind: &str) -> bool {
        self.grants.as_ref().is_none_or(|g| g.iter().any(|k| k.as_str() == kind))
    }
    pub fn valid(&self) -> bool {
        endpoint(&self.root).as_ref() == Ok(&self.root)
            && hex(&self.device, 16)
            && hex(&self.vault, 32)
            && self.token.len() == 43
            && B64.decode(&self.token).is_ok()
            && Keys::parse(&self.secret).is_ok()
            && self.grants.as_ref().is_none_or(|g| valid_grants(g))
    }
}
#[derive(Deserialize, Clone)]
pub(super) struct Device {
    pub device: String,
    pub owner: bool,
    #[serde(default)]
    pub grants: Option<Vec<String>>,
    #[serde(default)]
    pub legacy: bool,
}
#[derive(Deserialize)]
pub(super) struct Ticket {
    pub code: String,
    pub expires: i64,
    #[serde(default)]
    pub v: Option<u32>,
    #[serde(default)]
    pub grants: Option<Vec<String>>,
}

pub(super) fn valid_grants(list: &[String]) -> bool {
    list.len() <= KINDS.len()
        && list.iter().all(|g| KINDS.iter().any(|&(k, _, _)| k == g.as_str()))
        && list.iter().enumerate().all(|(i, g)| !list[..i].contains(g))
}

pub(super) fn normalize_grants(input: &[String]) -> Result<Vec<String>> {
    let mut out = input.to_vec();
    if !valid_grants(&out) {
        return Err(Fault::Data);
    }
    out.sort();
    Ok(out)
}

fn scoped_error(e: Fault) -> Fault {
    if e == Fault::Data {
        Fault::Scope
    } else {
        e
    }
}
#[derive(Serialize, Deserialize, Clone)]
pub(super) struct Row {
    pub kind: String,
    pub key: String,
    pub op: String,
    pub base: u64,
    #[serde(rename = "box")]
    pub body: String,
    #[serde(default, skip_serializing_if = "is_zero")]
    pub rev: u64,
}
fn is_zero(n: &u64) -> bool {
    *n == 0
}
impl Row {
    fn aad(&self, vault: &str) -> Vec<u8> {
        format!(
            "litz-sync-v1\n{vault}\n{}\n{}\n{}\n{}",
            self.kind, self.key, self.base, self.op
        )
        .into_bytes()
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Plain {
    id: String,
    modified_ms: i64,
    deleted: bool,
    value: Value,
}
pub(super) struct Keys(Zeroizing<Vec<u8>>);
impl Keys {
    pub fn parse(s: &str) -> Result<Self> {
        let key = Zeroizing::new(B64.decode(s).map_err(|_| Fault::Key)?);
        if key.len() != 64 {
            return Err(Fault::Key);
        }
        Ok(Self(key))
    }
    fn aes(&self) -> Result<aead::LessSafeKey> {
        Ok(aead::LessSafeKey::new(
            aead::UnboundKey::new(&aead::AES_256_GCM, &self.0[..32]).map_err(|_| Fault::Key)?,
        ))
    }
    fn sign(&self, s: &[u8]) -> String {
        let key = hmac::Key::new(hmac::HMAC_SHA256, &self.0[32..]);
        ::hex::encode(hmac::sign(&key, s).as_ref())
    }
    pub fn check(&self) -> String {
        let mut buf = Zeroizing::new(b"litz-sync-key-v1\n".to_vec());
        buf.extend_from_slice(&self.0[..32]);
        self.sign(&buf)
    }
    pub fn seal(&self, vault: &str, c: &Change, base: u64) -> Result<Row> {
        let kind = schema::kind(c)
            .filter(|_| schema::valid(c))
            .ok_or(Fault::Data)?;
        let key = self.sign(format!("{kind}\n{}", c.id).as_bytes());
        let mut row = Row {
            kind: kind.into(),
            key,
            op: ::hex::encode(random::<16>()?),
            base,
            body: String::new(),
            rev: 0,
        };
        let iv = random::<12>()?;
        let mut plain = serde_json::to_vec(
            &json!({"id":c.id,"modified_ms":c.modified_ms,"deleted":c.deleted,"value":c.value}),
        )
        .map_err(|_| Fault::Data)?;
        if plain.len() > 49152 - 28 {
            return Err(Fault::TooLarge);
        }
        self.aes()?
            .seal_in_place_append_tag(
                aead::Nonce::assume_unique_for_key(iv),
                aead::Aad::from(row.aad(vault)),
                &mut plain,
            )
            .map_err(|_| Fault::Key)?;
        row.body = B64.encode([&iv[..], &plain].concat());
        Ok(row)
    }
    pub fn open(&self, vault: &str, k: &str, row: &Row) -> Result<Change> {
        if k != row.kind
            || row.rev <= row.base
            || row.rev > i64::MAX as u64
            || !hex(&row.key, 64)
            || !hex(&row.op, 32)
            || !(39..=65536).contains(&row.body.len())
        {
            return Err(Fault::Data);
        }
        let mut bytes = Zeroizing::new(B64.decode(&row.body).map_err(|_| Fault::Data)?);
        let (iv, body) = bytes.split_at_mut(12);
        let nonce = aead::Nonce::try_assume_unique_for_key(iv).map_err(|_| Fault::Data)?;
        let clear = self
            .aes()?
            .open_in_place(nonce, aead::Aad::from(row.aad(vault)), body)
            .map_err(|_| Fault::Data)?;
        let data: Plain = serde_json::from_slice(clear).map_err(|_| Fault::Data)?;
        let module = KINDS
            .iter()
            .find(|&&(n, _, _)| n == k)
            .ok_or(Fault::Data)?
            .1
            .into();
        let c = Change {
            module,
            id: data.id,
            modified_ms: data.modified_ms,
            deleted: data.deleted,
            value: data.value,
        };
        if self.sign(format!("{k}\n{}", c.id).as_bytes()) != row.key
            || schema::kind(&c) != Some(k)
            || !schema::valid(&c)
        {
            return Err(Fault::Data);
        }
        Ok(c)
    }
}
pub(super) fn valid_code(s: &str) -> bool {
    s.len() == 28
        && matches!(s.as_bytes()[0], b'O' | b'R' | b'M')
        && s.as_bytes()[1] == b'-'
        && s.as_bytes()[2..]
            .iter()
            .all(|b| b.is_ascii_uppercase() || (b'2'..=b'7').contains(b))
}
pub(super) fn new_secret() -> Result<String> {
    Ok(B64.encode(random::<64>()?))
}
pub(super) struct Remote<'a> {
    http: &'a Client,
    session: &'a Session,
    keys: Keys,
}
pub(super) fn client() -> Result<Client> {
    Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .no_proxy()
        .timeout(Duration::from_secs(16))
        .connect_timeout(Duration::from_secs(6))
        .build()
        .map_err(|_| Fault::Network)
}
async fn post(
    http: &Client,
    root: &str,
    token: Option<&str>,
    route: &str,
    body: impl Serialize,
) -> Result<(u16, Value)> {
    let mut req = http.post(format!("{}{route}", endpoint(root)?)).json(&body);
    if let Some(t) = token {
        req = req.bearer_auth(t)
    }
    let mut resp = req.send().await.map_err(|_| Fault::Network)?;
    let status = resp.status().as_u16();
    match status {
        200 => (),
        401 if route == "pair" => return Err(Fault::PairCode),
        401 => return Err(Fault::Credentials),
        403 => return Err(Fault::Access),
        409 if route == "push" => (),
        409 if matches!(route, "invite" | "pair") => return Err(Fault::Capacity),
        409 => return Err(Fault::Recovery),
        413 => return Err(Fault::Capacity),
        429 => return Err(Fault::Busy),
        500..=599 => return Err(Fault::Network),
        _ => return Err(Fault::Data),
    }
    let limit = if route == "pull" { 1_100_000 } else { 70_000 };
    let mut buf = Vec::new();
    while let Some(bytes) = resp.chunk().await.map_err(|_| Fault::Network)? {
        if buf.len() + bytes.len() > limit {
            return Err(Fault::Data);
        }
        buf.extend_from_slice(&bytes);
    }
    Ok((
        status,
        serde_json::from_slice(&buf).map_err(|_| Fault::Data)?,
    ))
}
fn decode<T: DeserializeOwned>(v: Value) -> Result<T> {
    serde_json::from_value(v).map_err(|_| Fault::Data)
}
pub(super) async fn pair(
    http: &Client,
    root: String,
    code: String,
    secret: String,
) -> Result<Session> {
    if !valid_code(&code) {
        return Err(Fault::Key);
    }
    let root = endpoint(&root)?;
    let keys = Keys::parse(&secret)?;
    let (_, v) = post(
        http,
        &root,
        None,
        "pair",
        json!({"code":code,"check":keys.check()}),
    )
    .await?;
    let s = Session {
        root,
        secret,
        token: decode(v["token"].clone())?,
        owner: decode(v["owner"].clone())?,
        vault: decode(v["vault"].clone())?,
        device: decode(v["device"].clone())?,
        grants: None,
    };
    if !s.valid() || s.owner == code.starts_with("M-") {
        return Err(Fault::Data);
    }
    Ok(s)
}

pub(super) async fn pair_scoped(
    http: &Client,
    root: String,
    code: String,
    secret: String,
    grants: &[String],
) -> Result<Session> {
    if !valid_code(&code) {
        return Err(Fault::Key);
    }
    let root = endpoint(&root)?;
    let keys = Keys::parse(&secret)?;
    let list = normalize_grants(grants)?;
    let (_, v) = post(
        http,
        &root,
        None,
        "pair",
        json!({"v": 2, "code": code, "check": keys.check(), "grants": list}),
    )
    .await
    .map_err(scoped_error)?;
    if v.get("v").and_then(Value::as_u64) != Some(2) {
        return Err(Fault::Scope);
    }
    let returned: Vec<String> = decode(v["grants"].clone())?;
    if returned != list {
        return Err(Fault::Data);
    }
    let s = Session {
        root,
        secret,
        token: decode(v["token"].clone())?,
        owner: decode(v["owner"].clone())?,
        vault: decode(v["vault"].clone())?,
        device: decode(v["device"].clone())?,
        grants: Some(list),
    };
    if !s.valid() || s.owner == code.starts_with("M-") {
        return Err(Fault::Data);
    }
    Ok(s)
}

pub(super) enum Receipt {
    Sent(u64),
    Collision(u64, Change, String),
}
pub(super) struct Batch {
    pub changes: Vec<(u64, Change)>,
    pub more: bool,
}
impl<'a> Remote<'a> {
    pub fn new(http: &'a Client, s: &'a Session) -> Result<Self> {
        if !s.valid() {
            return Err(Fault::Store);
        }
        Ok(Self {
            http,
            session: s,
            keys: Keys::parse(&s.secret)?,
        })
    }
    async fn call(&self, route: &str, body: Value) -> Result<Value> {
        Ok(post(
            self.http,
            &self.session.root,
            Some(&self.session.token),
            route,
            body,
        )
        .await?
        .1)
    }
    pub async fn invite(&self) -> Result<Ticket> {
        let ticket: Ticket = decode(self.call("invite", json!({})).await?)?;
        if !(valid_code(&ticket.code)
            && ticket.code.starts_with("M-")
            && (1..=253402300799).contains(&ticket.expires))
        {
            return Err(Fault::Data);
        }
        Ok(ticket)
    }
    pub async fn invite_scoped(&self, grants: &[String]) -> Result<Ticket> {
        let list = normalize_grants(grants)?;
        let data = self
            .call("invite", json!({"v": 2, "grants": list}))
            .await
            .map_err(scoped_error)?;
        if data.get("v").and_then(Value::as_u64) != Some(2) {
            return Err(Fault::Scope);
        }
        let ticket: Ticket = decode(data)?;
        if ticket.v != Some(2)
            || ticket.grants.as_deref() != Some(list.as_slice())
            || !valid_code(&ticket.code)
            || !ticket.code.starts_with("M-")
            || !(1..=253402300799).contains(&ticket.expires)
        {
            return Err(Fault::Data);
        }
        Ok(ticket)
    }
    pub async fn devices(&self) -> Result<Vec<Device>> {
        let mut data = self.call("devices", json!({})).await?;
        let list: Vec<Device> = decode(data["devices"].take())?;
        if list.len() > 16
            || list.iter().any(|d| !hex(&d.device, 16))
            || !list.iter().any(|d| d.device == self.session.device)
        {
            return Err(Fault::Data);
        }
        Ok(list)
    }
    pub async fn devices_scoped(&self) -> Result<Vec<Device>> {
        let mut data = self
            .call("devices", json!({"v": 2}))
            .await
            .map_err(scoped_error)?;
        if data.get("v").and_then(Value::as_u64) != Some(2) {
            return Err(Fault::Scope);
        }
        let list: Vec<Device> = decode(data["devices"].take())?;
        if list.len() > 16
            || list.iter().any(|d| {
                !hex(&d.device, 16)
                    || d.grants
                        .as_ref()
                        .is_some_and(|g| !valid_grants(g))
            })
            || !list.iter().any(|d| d.device == self.session.device)
        {
            return Err(Fault::Data);
        }
        Ok(list)
    }
    pub async fn revoke(&self, id: &str) -> Result<()> {
        self.call("revoke", json!({"device":id})).await.map(|_| ())
    }
    pub async fn revoke_scoped(&self, id: &str) -> Result<()> {
        let data = self
            .call("revoke", json!({"v": 2, "device": id}))
            .await
            .map_err(scoped_error)?;
        if data.get("v").and_then(Value::as_u64) != Some(2)
            || !data.get("revoked").is_some_and(|v| v.is_boolean())
        {
            return Err(Fault::Data);
        }
        Ok(())
    }
    pub async fn cancel(&self) -> Result<()> {
        self.call("cancel", json!({})).await.map(|_| ())
    }
    pub async fn wait(
        &self,
        cursors: &std::collections::BTreeMap<String, u64>,
        seconds: u8,
    ) -> Result<bool> {
        if !cursors.keys().all(|k| self.session.allows(k)) {
            return Err(Fault::Grant);
        }
        decode(
            self.call("wait", json!({"cursors":cursors,"wait":seconds}))
                .await?["changed"]
                .take(),
        )
    }
    pub async fn push(&self, row: &Row) -> Result<Receipt> {
        if !self.session.allows(&row.kind) {
            return Err(Fault::Grant);
        }
        let base = row.base;
        let (code, mut result) = post(
            self.http,
            &self.session.root,
            Some(&self.session.token),
            "push",
            &row,
        )
        .await?;
        if code == 409 {
            if !result["current"].is_object() {
                return Err(Fault::Recovery);
            }
            let other: Row = decode(result["current"].take())?;
            if other.key != row.key || other.rev <= base {
                return Err(Fault::Recovery);
            }
            let remote = self.keys.open(&self.session.vault, &row.kind, &other)?;
            return Ok(Receipt::Collision(other.rev, remote, other.op));
        }
        let rev = result["rev"]
            .as_u64()
            .filter(|&v| v > base && v <= i64::MAX as u64)
            .ok_or(Fault::Data)?;
        Ok(Receipt::Sent(rev))
    }
    pub async fn pull(&self, k: &str, after: u64) -> Result<Batch> {
        if !self.session.allows(k) {
            return Err(Fault::Grant);
        }
        #[derive(Deserialize)]
        struct Page {
            rows: Vec<Row>,
            cursor: u64,
            more: bool,
        }
        let page: Page = decode(
            self.call("pull", json!({"kind":k,"after":after,"wait":0}))
                .await?,
        )?;
        if page.rows.len() > 16 || (page.more && page.rows.is_empty()) {
            return Err(Fault::Data);
        }
        let mut cursor = after;
        let mut changes = Vec::new();
        for row in page.rows {
            if row.rev <= cursor {
                return Err(Fault::Data);
            }
            cursor = row.rev;
            changes.push((cursor, self.keys.open(&self.session.vault, k, &row)?));
        }
        if cursor != page.cursor {
            return Err(Fault::Data);
        }
        Ok(Batch {
            changes,
            more: page.more,
        })
    }
}
