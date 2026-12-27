//! Bound NetEase playlists live in memory. Playback and NAS backup each
//! require their own server-side opt-in for the paired desktop.
use super::{
    bridge::Snapshot,
    work::{Job, Stop},
    *,
};
use crate::pages::devices;
use reqwest::header::{ACCEPT, ACCEPT_ENCODING, CACHE_CONTROL, CONTENT_TYPE};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashSet;

const PATH: &str = "/pulse-edge/desktop/netease";
const MAX_RESPONSE: usize = 4 * 1024 * 1024;
const MAX_LISTS: usize = 50;
// The cloud endpoint caps one opened playlist at 3000 tracks. This is stricter
// than the existing library/queue LIMIT (20_000), so reject above the upstream
// limit before reusing the public NetEase converter.
const MAX_TRACKS: usize = 3000;

pub(super) const NO_AUTH: &str =
    "请先启用设备监控，并在设备页连接服务器。已有配对无需再次登录网易云。";
const AUTH_CHANGED: &str = "设备监控配对已变更，已清除旧歌单并重新读取";
const AUTH_REMOVED: &str = "设备监控授权已解除，旧歌单已清除";
const AUTH_FAILED: &str = "请确认设备连接有效，并在服务器为当前桌面开启网易云歌单只读权限";
const ACCOUNT_CHANGED: &str = "网易云账号已更换或解绑，旧歌单已清除，请刷新重试";
const ACCOUNT_UPDATED: &str = "网易云账号已更换，已更新歌单列表并清除旧歌单";
const OLD_SERVER: &str = "服务器为旧版，暂不支持读取网易云歌单";
const PHONE_CHECK: &str = "请先在手机上核对网易云账号绑定，再刷新歌单";
const TIMEOUT: &str = "读取网易云歌单超时，请稍后重试";
const REDIRECT: &str = "已拒绝重定向，请核对 HTTPS 服务地址";
const INVALID: &str = "服务器返回的网易云歌单格式不正确";
const TOO_LARGE: &str = "服务器返回的网易云歌单内容过大";
const UNAVAILABLE: &str = "网易云歌单暂时不可用，请稍后重试";

#[derive(Clone)]
pub(super) struct CloudEntry {
    pub(super) key: String,
    pub(super) name: String,
    pub(super) count: u64,
}

pub(super) struct CloudOpen {
    pub(super) key: String,
    pub(super) snapshot: Snapshot,
    pub(super) songs: songbook::SongView,
}

#[derive(Clone, PartialEq, Eq)]
enum Loading {
    Lists,
    Open(String),
}

enum Reply {
    Lists(ListData),
    Open(OpenData),
}

struct ListData {
    scope: String,
    entries: Vec<CloudEntry>,
}

struct OpenData {
    streams: Vec<String>,
    scope: String,
    key: String,
    snapshot: Snapshot,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ListsReply {
    scope: String,
    items: Vec<ListItemReply>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ListItemReply {
    key: String,
    name: String,
    count: u64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct OpenReply {
    scope: String,
    name: String,
    tracks: Vec<Value>,
    #[serde(default)]
    streams: Vec<String>,
}

#[derive(Default)]
pub(super) struct Cloud {
    pub(super) entries: Vec<CloudEntry>,
    // Only presentation metadata survives Back. Never remember stream handles,
    // wire responses, credentials or search terms in navigation history.
    pub(super) history: session_cache::History<(String, String, String), Snapshot>,
    opened_at: Option<Instant>,
    pub(super) connections: connections::Connections,
    pub(super) open: Option<CloudOpen>,
    pub(super) backup: Option<backup::Panel>,
    pub(super) catalog: Option<catalog::Panel>,
    pub(super) message: Option<&'static str>,
    pub(super) filter: CloudFilter,
    pub(super) query: String,
    pub(super) view: ViewSalt,
    identity: Option<String>,
    pub(super) streams: Vec<String>,
    scope: Option<String>,
    entered: bool,
    pending_auto: bool,
    loading: Option<Loading>,
    job: Option<Job<Reply>>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub(super) enum CloudFilter {
    #[default]
    All,
    Bound,
    Local,
}

impl CloudFilter {
    pub(super) fn label(self) -> &'static str {
        match self {
            Self::All => "全部",
            Self::Bound => "已绑定",
            Self::Local => "本机与导入",
        }
    }
}

impl Cloud {
    pub(super) fn access(&self, store: &Store) -> Option<super::online::Access> {
        let auth = devices::desktop_read(store)?;
        if self.identity.as_ref() != Some(&auth.identity) || self.streams.is_empty() {
            return None;
        }
        Some(super::online::Access {
            auth: std::sync::Arc::new(auth),
            connections: self.connections.clone(),
            catalog: false,
            scope: self.scope.clone()?,
            key: self.open.as_ref()?.key.clone(),
        })
    }

    pub(super) fn catalog_auth(&self, store: &Store) -> Option<(devices::DesktopRead, String)> {
        let auth = devices::desktop_read(store)?;
        if self.identity.as_ref() != Some(&auth.identity) || self.job.is_some() {
            return None;
        }
        Some((auth, self.scope.clone()?))
    }

    pub(super) fn backup_page(&mut self, ui: &mut egui::Ui, store: &Store) -> bool {
        let Some(panel) = self.backup.as_mut() else {
            return false;
        };
        if let (Some(identity), Some(scope), Some(open)) = (&self.identity, &self.scope, &self.open)
        {
            if panel.show(ui, store, identity, scope, &open.key, &open.snapshot.title) {
                return true;
            }
        }
        self.backup = None;
        false
    }

    pub(super) fn busy(&self) -> bool {
        self.job.is_some()
    }
    pub(super) fn has_identity(&self) -> bool {
        self.identity.is_some()
    }
    pub(super) fn loading_lists(&self) -> bool {
        matches!(self.loading.as_ref(), Some(Loading::Lists))
    }
    pub(super) fn loading_open(&self, key: &str) -> bool {
        matches!(self.loading.as_ref(), Some(Loading::Open(open)) if open.as_str() == key)
    }
    pub(super) fn cancel_open(&mut self) -> bool {
        if matches!(self.loading.as_ref(), Some(Loading::Open(_))) {
            self.job = None;
            self.loading = None;
            self.streams.clear();
            self.open = None;
            true
        } else {
            false
        }
    }
    pub(super) fn clear_history(&mut self) {
        self.history.clear();
        self.opened_at = None;
    }

    pub(super) fn close(&mut self) -> bool {
        if self.cancel_open() {
            return true;
        }
        let Some(open) = self.open.take() else {
            return false;
        };
        self.streams.clear();
        if let (Some(identity), Some(scope), Some(loaded)) =
            (&self.identity, &self.scope, self.opened_at.take())
        {
            let rows = open.snapshot.songs.len();
            self.history.remember(
                (identity.clone(), scope.clone(), open.key),
                open.snapshot,
                rows,
                loaded,
            );
        }
        true
    }

    pub(super) fn leave(&mut self) {
        self.cancel_open();
        self.catalog = None;
        self.backup = None;
        let resume =
            matches!(self.loading.as_ref(), Some(Loading::Lists)) && self.identity.is_some();
        self.job = None;
        self.loading = None;
        if resume {
            self.pending_auto = true;
        }
    }

    pub(super) fn enter(&mut self, store: &Store) {
        if !self.entered {
            self.entered = true;
            let auth = devices::desktop_read(store);
            self.identity = auth.as_ref().map(|auth| auth.identity.clone());
            if let Some(auth) = auth {
                self.start_lists(auth);
            } else {
                self.message = Some(NO_AUTH);
            }
            return;
        }
        if self.pending_auto {
            self.pending_auto = false;
            match devices::desktop_read(store) {
                Some(auth) => self.start_lists(auth),
                None => {
                    self.identity = None;
                    self.clear_account_state();
                    self.message = Some(NO_AUTH);
                }
            }
        }
    }

    pub(super) fn refresh(&mut self, store: &Store) {
        self.entered = true;
        self.sync_auth(store);
        self.pending_auto = false;
        if self.job.is_some() {
            return;
        }
        match devices::desktop_read(store) {
            Some(auth) => self.start_lists(auth),
            None => {
                self.identity = None;
                self.message = Some(NO_AUTH);
            }
        }
    }

    fn start_lists(&mut self, auth: devices::DesktopRead) {
        self.clear_history();
        self.backup = None;
        self.identity = Some(auth.identity.clone());
        self.pending_auto = false;
        self.message = None;
        self.loading = Some(Loading::Lists);
        let connections = self.connections.clone();
        self.job = Some(Job::run(move |stop| {
            fetch_lists(&connections, &auth, &stop).map(Reply::Lists)
        }));
    }

    pub(super) fn open(&mut self, store: &Store, key: &str) {
        if self.job.is_some() {
            return;
        }
        if self.sync_auth(store) {
            return;
        }
        let Some(scope) = self.scope.clone() else {
            return;
        };
        if !hex(key, 24) || !self.entries.iter().any(|entry| entry.key.as_str() == key) {
            return;
        }
        let Some(auth) = devices::desktop_read(store) else {
            return;
        };
        let key = key.to_owned();
        self.preview(&auth.identity, &scope, &key);
        let connections = self.connections.clone();
        self.job = Some(Job::run(move |stop| {
            fetch_open(&connections, &auth, &scope, &key, now_ms(), &stop).map(Reply::Open)
        }));
    }

    fn preview(&mut self, identity: &str, scope: &str, key: &str) {
        self.backup = None;
        self.streams.clear();
        self.opened_at = None;
        self.message = None;
        self.loading = Some(Loading::Open(key.to_owned()));
        let page = (identity.to_owned(), scope.to_owned(), key.to_owned());
        self.open = self
            .history
            .take(&page, Instant::now())
            .map(|(snapshot, _)| CloudOpen {
                key: key.to_owned(),
                songs: Default::default(),
                snapshot,
            });
    }

    /// Detect an unlinked or replaced monitoring credential before polling a
    /// job, so a late response for the previous account can never be applied.
    pub(super) fn sync_auth(&mut self, store: &Store) -> bool {
        if !self.entered {
            return false;
        }
        let current = devices::desktop_read(store).map(|auth| auth.identity);
        if current == self.identity {
            return false;
        }
        self.clear_account_state();
        self.identity = current;
        self.pending_auto = self.identity.is_some();
        self.message = Some(if self.pending_auto {
            AUTH_CHANGED
        } else {
            AUTH_REMOVED
        });
        true
    }

    fn clear_account_state(&mut self) {
        self.clear_history();
        self.connections = Default::default();
        self.catalog = None;
        self.backup = None;
        self.job = None;
        self.loading = None;
        self.entries.clear();
        self.streams.clear();
        self.open = None;
        self.scope = None;
        self.query.zeroize();
        self.query.clear();
        self.filter = CloudFilter::All;
        self.pending_auto = false;
        self.view.advance();
    }

    /// Forget page state on an explicit music-account switch while keeping
    /// the monitoring identity ready to refetch when Cloud is opened again.
    pub(super) fn forget_page_state(&mut self) {
        let identity = self.identity.is_some();
        self.clear_account_state();
        self.pending_auto = identity;
        self.message = if identity { None } else { Some(NO_AUTH) };
    }

    /// Returns true when visible data changed and cached matching must be
    /// rebuilt by the owning Music page.
    pub(super) fn tick(&mut self, store: &Store) -> bool {
        self.history.expire(Instant::now());
        let auth_changed = self.sync_auth(store);
        let Some(result) = Job::poll(&mut self.job) else {
            return auth_changed;
        };
        let loading = self.loading.take();
        match result {
            Ok(Reply::Lists(data)) => self.apply_lists(data),
            Ok(Reply::Open(data)) => {
                // A preview already built the mapping. Reuse it only when the
                // independently validated, ordered track list is unchanged.
                let unchanged = self.scope.as_ref() == Some(&data.scope)
                    && self.open.as_ref().is_some_and(|open| {
                        open.key == data.key && open.snapshot.songs == data.snapshot.songs
                    });
                self.apply_open(data);
                return !unchanged;
            }
            Err(error) => self.apply_error(loading, error),
        }
        true
    }

    fn apply_lists(&mut self, data: ListData) {
        self.clear_history();
        let changed = self
            .scope
            .as_deref()
            .is_some_and(|old| old != data.scope.as_str());
        if changed {
            self.clear_account_state();
            self.scope = Some(data.scope);
            self.entries = data.entries;
            self.message = Some(ACCOUNT_UPDATED);
            return;
        }
        self.message = None;
        // A manual refresh can remove a playlist even when the account is unchanged.
        self.streams.clear();
        self.open = None;
        self.scope = Some(data.scope);
        self.entries = data.entries;
    }

    fn apply_open(&mut self, data: OpenData) {
        if self.scope.as_deref() != Some(data.scope.as_str()) {
            self.clear_account_state();
            self.message = Some(ACCOUNT_CHANGED);
            return;
        }
        self.message = None;
        self.opened_at = Some(Instant::now());
        self.streams = data.streams;
        self.open = Some(CloudOpen {
            songs: Default::default(),
            key: data.key,
            snapshot: data.snapshot,
        });
    }

    fn apply_error(&mut self, loading: Option<Loading>, error: &'static str) {
        let clear = error == AUTH_FAILED || error == ACCOUNT_CHANGED || error == PHONE_CHECK;
        if clear {
            self.clear_account_state();
        } else if matches!(loading, Some(Loading::Open(_))) {
            self.streams.clear();
            self.open = None;
        }
        self.message = Some(error);
    }
}

pub(super) fn hex(value: &str, len: usize) -> bool {
    value.len() == len
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn http_error(status: u16) -> &'static str {
    match status {
        401 | 403 => AUTH_FAILED,
        404 => OLD_SERVER,
        409 => ACCOUNT_CHANGED,
        503 => PHONE_CHECK,
        300..=399 => REDIRECT,
        _ => UNAVAILABLE,
    }
}

fn decode_lists(bytes: &[u8]) -> Outcome<ListData> {
    if bytes.len() > MAX_RESPONSE {
        return Err(TOO_LARGE);
    }
    let reply: ListsReply = serde_json::from_slice(bytes).map_err(|_| INVALID)?;
    if !hex(&reply.scope, 32) || reply.items.len() > MAX_LISTS {
        return Err(INVALID);
    }
    let mut seen = HashSet::new();
    let mut entries = Vec::with_capacity(reply.items.len());
    for item in reply.items {
        if !hex(&item.key, 24)
            || !bridge::netease_title(&item.name)
            || !seen.insert(item.key.clone())
        {
            return Err(INVALID);
        }
        entries.push(CloudEntry {
            key: item.key,
            name: item.name,
            count: item.count,
        });
    }
    Ok(ListData {
        scope: reply.scope,
        entries,
    })
}

fn decode_open(bytes: &[u8], scope: &str, key: &str, when: i64) -> Outcome<OpenData> {
    if bytes.len() > MAX_RESPONSE {
        return Err(TOO_LARGE);
    }
    let reply: OpenReply = serde_json::from_slice(bytes).map_err(|_| INVALID)?;
    if !hex(&reply.scope, 32) {
        return Err(INVALID);
    }
    if reply.scope.as_str() != scope {
        return Err(ACCOUNT_CHANGED);
    }
    if reply.tracks.len() > MAX_TRACKS {
        return Err(INVALID);
    }
    let snapshot =
        Snapshot::netease_cloud(&reply.name, &reply.tracks, when).map_err(|_| INVALID)?;
    if !reply.streams.is_empty()
        && (reply.streams.len() != snapshot.songs.len()
            || reply.streams.iter().any(|v| !hex(v, 24)))
    {
        return Err(INVALID);
    }
    Ok(OpenData {
        streams: reply.streams,
        scope: reply.scope,
        key: key.to_owned(),
        snapshot,
    })
}

fn endpoint(auth: &devices::DesktopRead) -> Outcome<reqwest::Url> {
    let url = reqwest::Url::parse(&format!("{}{PATH}", auth.origin)).map_err(|_| UNAVAILABLE)?;
    if url.scheme() != "https"
        || url.origin().ascii_serialization() != auth.origin
        || url.path() != PATH
        || url.query().is_some()
        || url.fragment().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return Err(UNAVAILABLE);
    }
    Ok(url)
}

fn net_error(error: reqwest::Error) -> &'static str {
    if error.is_timeout() {
        TIMEOUT
    } else {
        UNAVAILABLE
    }
}

pub(super) fn request(auth: &devices::DesktopRead, body: Value, stop: &Stop) -> Outcome<Vec<u8>> {
    // Catalog operations and backups retain independent timeout policies.
    metadata(&connections::Connections::default(), auth, body, stop)
}

fn metadata(
    connections: &connections::Connections,
    auth: &devices::DesktopRead,
    body: Value,
    stop: &Stop,
) -> Outcome<Vec<u8>> {
    let mut bytes = Vec::new();
    transfer(connections, auth, body, stop, false, |chunk, _| {
        bytes.extend_from_slice(chunk);
        Ok(())
    })?;
    Ok(bytes)
}

pub(super) fn transfer(
    connections: &connections::Connections,
    auth: &devices::DesktopRead,
    body: Value,
    stop: &Stop,
    ipv4: bool,
    mut consume: impl FnMut(&[u8], Option<u64>) -> Outcome<()>,
) -> Outcome<()> {
    let audio = body["op"] == "play";
    let media = audio || body["op"] == "words";
    let backup = body["op"] == "backup";
    let catalog = body["op"] == "lookup" || body["catalog"] == true;
    let delivery = matches!(body["action"].as_str(), Some("status" | "queue"));
    let limit = if audio {
        32 * 1024 * 1024
    } else {
        MAX_RESPONSE
    };
    let url = endpoint(auth)?;
    let body = serde_json::to_vec(&body).map_err(|_| UNAVAILABLE)?;
    stop.check()?;
    let (runtime, client) = connections
        .get(ipv4, |mut builder| {
            if ipv4 {
                builder =
                    builder.local_address(std::net::IpAddr::V4(std::net::Ipv4Addr::UNSPECIFIED));
            }
            builder
                .https_only(true)
                .connect_timeout(Duration::from_secs(6))
                .read_timeout(Duration::from_secs(if backup { 45 } else { 18 }))
                .http1_only()
        })
        .map_err(|_| UNAVAILABLE)?;
    runtime.block_on(async {
        let request = client
            .post(url)
            .timeout(Duration::from_secs(if audio { 180 } else if backup { 48 } else if catalog { 24 } else { 12 }))
            .bearer_auth(auth.token.as_str())
            .header("X-Litz-Playback", "1")
            .header(ACCEPT, if audio { "audio/*" } else { "application/json" })
            .header(CONTENT_TYPE, "application/json")
            .header(CACHE_CONTROL, "no-store")
            .header(ACCEPT_ENCODING, "identity")
            .body(body);
        let exchange = async {
            let mut response = request.send().await.map_err(net_error)?;
            let status = response.status().as_u16();
            if status != 200 {
                if catalog {
                    return Err(catalog::http_error(status, media, delivery));
                }
                if backup {
                    return Err(match status {
                        400 | 404 => "当前网关未支持电脑版飞牛备份，请更新音乐服务。",
                        401 => "电脑连接已失效，请在设备页核对连接。",
                        403 => "请先在手机绑定网易云和飞牛，确认本机有 v2 歌单权限，再在网关用 desktop-nas-on 为这台电脑和当前接收端单独授权。",
                        409 => "歌单或任务已变化，或队列已满、暂停或繁忙。请刷新并重新核对。",
                        429 => "音乐服务忙，请稍后再试。",
                        300..=399 => REDIRECT,
                        _ => "暂时无法读取飞牛备份状态，请稍后刷新核对。",
                    });
                }
                if media {
                    return Err(match status {
                        401 | 403 => "请确认服务器已为当前设备开启在线播放",
                        409 => "歌单或账号已变化，请刷新后重试",
                        413 => "音频超过在线大小限制",
                        429 => "音乐服务忙，请稍后重试",
                        404 => "服务器尚未支持在线播放",
                        300..=399 => REDIRECT,
                        _ => "网易云暂时无法提供这首歌的音频或歌词",
                    });
                }
                return Err(http_error(status));
            }
            let mime = response
                .headers()
                .get(CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .unwrap_or_default()
                .split(';')
                .next()
                .unwrap_or_default()
                .trim()
                .to_ascii_lowercase();
            if audio {
                if !(mime.starts_with("audio/")
                    || matches!(mime.as_str(), "application/octet-stream" | "video/mp4"))
                {
                    return Err("服务器没有返回可播放的音频");
                }
            } else if mime != "application/json" {
                return Err(INVALID);
            }
            let total = response.content_length();
            if total.is_some_and(|len| len > limit as u64) {
                return Err(TOO_LARGE);
            }
            let mut size = 0usize;
            while let Some(chunk) = response.chunk().await.map_err(net_error)? {
                stop.check()?;
                size = size.saturating_add(chunk.len());
                if size > limit {
                    return Err(TOO_LARGE);
                }
                consume(&chunk, total)?;
            }
            if size == 0 || total.is_some_and(|n| n != size as u64) {
                return Err(UNAVAILABLE);
            }
            Ok(())
        };
        let cancel = async {
            loop {
                tokio::time::sleep(Duration::from_millis(75)).await;
                if let Err(error) = stop.check() {
                    break Err(error);
                }
            }
        };
        tokio::select! {answer = exchange => answer, answer = cancel => answer}
    })
}

fn fetch_lists(
    connections: &connections::Connections,
    auth: &devices::DesktopRead,
    stop: &Stop,
) -> Outcome<ListData> {
    let bytes = metadata(connections, auth, json!({"op": "lists"}), stop)?;
    stop.check()?;
    decode_lists(&bytes)
}

fn fetch_open(
    connections: &connections::Connections,
    auth: &devices::DesktopRead,
    scope: &str,
    key: &str,
    when: i64,
    stop: &Stop,
) -> Outcome<OpenData> {
    let bytes = metadata(
        connections,
        auth,
        json!({"op": "open", "scope": scope, "key": key}),
        stop,
    )?;
    stop.check()?;
    decode_open(&bytes, scope, key, when)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn json_bytes(value: Value) -> Vec<u8> {
        serde_json::to_vec(&value).unwrap()
    }

    #[test]
    fn short_bound_playlist_keeps_tools_and_last_song_reachable() {
        use egui::{pos2, vec2, Event, RawInput, Rect, UiBuilder};

        let ctx = egui::Context::default();
        crate::shell::configure(&ctx);
        let store = Store::memory();
        let mut app = Music::default();
        assert!(app.seed_playlist_preview(&store, true));
        app.cloud.identity = Some("fixture".into());
        app.cloud.streams = vec!["c".repeat(24); 8];
        // Space left between the two navigation rows and the mini player.
        let window = Rect::from_min_size(egui::Pos2::ZERO, vec2(680., 490.));
        let body = Rect::from_min_size(pos2(90., 196.), vec2(558., 194.));
        let mut frame = |wheel: f32| {
            let input = RawInput {
                screen_rect: Some(window),
                events: vec![Event::PointerMoved(body.center())],
                ..Default::default()
            };
            ctx.run(input, |ctx| {
                ctx.input_mut(|input| input.smooth_scroll_delta.y = wheel);
                egui::CentralPanel::default().show(ctx, |ui| {
                    let mut pane = ui.new_child(UiBuilder::new().max_rect(body));
                    pane.shrink_clip_rect(body);
                    app.cloud_open_ui(&mut pane, &store);
                });
            })
        };
        let visible = |out: &egui::FullOutput, label: &str| {
            out.shapes.iter().any(|shape| {
                matches!(&shape.shape,
                    egui::Shape::Text(t) if t.galley.text().contains(label)
                        && shape.clip_rect.contains(t.visual_bounding_rect().center())
                        && body.contains(t.visual_bounding_rect().center())
                )
            })
        };
        let top = frame(0.);
        for label in [
            "飞牛备份",
            "优先在线",
            "歌曲、歌手、专辑",
            "播放 8 首",
            "出发前的蓝色",
        ] {
            assert!(visible(&top, label), "missing {label} at the top");
        }
        let _ = frame(-1200.);
        assert!(visible(&frame(0.), "漫游终点"));
        assert!(!app.art.busy() && !app.cloud.busy() && app.player.is_none());
    }

    #[test]
    fn streams_are_optional_but_must_match_exactly() {
        let scope = "a".repeat(32);
        let key = "b".repeat(24);
        let mut body = json!({"scope":scope,"name":"Playlist","tracks":[{"name":"Song","ar":[],"dt":42000}],"streams":["c".repeat(24)]});
        assert_eq!(
            decode_open(&json_bytes(body.clone()), &scope, &key, 1)
                .unwrap()
                .streams
                .len(),
            1
        );
        body["streams"] = json!(["c".repeat(24), "d".repeat(24)]);
        assert!(decode_open(&json_bytes(body.clone()), &scope, &key, 1).is_err());
        body["streams"] = json!(["https://invalid.example"]);
        assert!(decode_open(&json_bytes(body), &scope, &key, 1).is_err());
    }

    #[test]
    fn lists_shape_scope_key_and_limits_are_strict() {
        let scope = "a".repeat(32);
        let good = json!({
            "scope": scope.clone(),
            "items": [{"key": "b".repeat(24), "name": "我喜欢的音乐", "count": 0}]
        });
        let data = decode_lists(&json_bytes(good)).unwrap();
        assert_eq!(data.scope, scope);
        assert_eq!(data.entries.len(), 1);
        assert_eq!(data.entries[0].key, "b".repeat(24));
        assert_eq!(data.entries[0].count, 0);

        let mut items = Vec::new();
        for i in 0..MAX_LISTS {
            items.push(json!({
                "key": format!("{i:024x}"),
                "name": format!("歌单 {i}"),
                "count": i,
            }));
        }
        let full = json!({"scope": scope.clone(), "items": items});
        assert_eq!(
            decode_lists(&json_bytes(full)).unwrap().entries.len(),
            MAX_LISTS
        );

        let bad = [
            json!({"scope": "A".repeat(32), "items": []}),
            json!({"scope": "a".repeat(31), "items": []}),
            json!({"scope": scope.clone(), "items": [{"key": "B".repeat(24), "name": "ok", "count": 0}]}),
            json!({"scope": scope.clone(), "items": [{"key": "b".repeat(23), "name": "ok", "count": 0}]}),
            json!({"scope": scope.clone(), "items": [{"key": "b".repeat(24), "name": "https://example.invalid", "count": 0}]}),
            json!({"scope": scope.clone(), "items": [{"key": "b".repeat(24), "name": "ok", "count": -1}]}),
            json!({"scope": scope.clone(), "items": [{"key": "b".repeat(24), "name": "ok", "count": 0, "url": "https://example.invalid"}]}),
            json!({"scope": scope.clone(), "items": [{"key": "b".repeat(24), "name": "ok", "count": 0}, {"key": "b".repeat(24), "name": "重复", "count": 0}]}),
            json!({"scope": scope.clone(), "items": [], "url": "https://example.invalid"}),
        ];
        for value in bad {
            assert_eq!(decode_lists(&json_bytes(value)).err(), Some(INVALID));
        }
        let mut too_many = Vec::new();
        for i in 0..=MAX_LISTS {
            too_many.push(json!({"key": format!("{i:024x}"), "name": "歌单", "count": 0}));
        }
        assert_eq!(
            decode_lists(&json_bytes(
                json!({"scope": scope.clone(), "items": too_many})
            ))
            .err(),
            Some(INVALID)
        );
    }

    #[test]
    fn open_uses_public_conversion_and_empty_is_explicit() {
        let scope = "c".repeat(32);
        let key = "b".repeat(24);
        let empty = json!({"scope": scope.clone(), "name": "空歌单", "tracks": []});
        let data = decode_open(&json_bytes(empty), &scope, &key, 10).unwrap();
        assert_eq!(data.scope, scope);
        assert_eq!(data.key, key);
        assert_eq!(data.snapshot.title, "空歌单");
        let long = "名".repeat(96);
        assert!(bridge::netease_title(&long));
        assert!(Snapshot::netease_cloud(&long, &[], 42).is_ok());
        assert!(!bridge::netease_title(&"名".repeat(97)));
        assert!(data.snapshot.songs.is_empty());

        let tracks = vec![json!({
            "name": "海风",
            "ar": [{"name": "乐手"}],
            "al": {"name": "有声"},
            "dt": 191000,
            "cover": "https://example.invalid/unused"
        })];
        let one = json!({"scope": scope.clone(), "name": "我喜欢的音乐", "tracks": tracks});
        let data = decode_open(&json_bytes(one), &scope, &key, 11).unwrap();
        assert_eq!(data.snapshot.songs.len(), 1);
        let song = &data.snapshot.songs[0];
        assert_eq!(song.title, "海风");
        assert_eq!(song.artist, "乐手");
        assert_eq!(song.album, "有声");
        assert_eq!(song.seconds, 191);
        assert!(!serde_json::to_string(&data.snapshot)
            .unwrap()
            .contains("example.invalid"));
        let mut db = super::super::library::Library::default();
        db.upsert(super::super::library::fixture("海风"));
        assert_eq!(data.snapshot.mapping(&db).playable.len(), 1);

        assert_eq!(
            decode_open(
                &json_bytes(json!({"scope": "d".repeat(32), "name": "换号", "tracks": []})),
                &scope,
                &key,
                12
            )
            .err(),
            Some(ACCOUNT_CHANGED)
        );
        assert_eq!(
            decode_open(
                &json_bytes(
                    json!({"scope": scope.clone(), "name": "https://example.invalid", "tracks": []})
                ),
                &scope,
                &key,
                12
            )
            .err(),
            Some(INVALID)
        );
        let at_limit = vec![
            json!({"name": "歌", "ar": [{"name": "手"}], "al": {"name": "辑"}, "dt": 1000});
            MAX_TRACKS
        ];
        let bounded = decode_open(
            &json_bytes(json!({"scope": scope.clone(), "name": "上限内", "tracks": at_limit})),
            &scope,
            &key,
            12,
        )
        .unwrap();
        assert!(MAX_TRACKS < super::super::library::LIMIT);
        assert_eq!(bounded.snapshot.songs.len(), MAX_TRACKS);
        let too_many = vec![
            json!({"name": "歌", "ar": [{"name": "手"}], "al": {"name": "辑"}, "dt": 1000});
            MAX_TRACKS + 1
        ];
        assert_eq!(
            decode_open(
                &json_bytes(json!({"scope": scope.clone(), "name": "超限", "tracks": too_many})),
                &scope,
                &key,
                12
            )
            .err(),
            Some(INVALID)
        );
        assert_eq!(decode_open(b"{", &scope, &key, 12).err(), Some(INVALID));
        assert_eq!(
            decode_open(&vec![b' '; MAX_RESPONSE + 1], &scope, &key, 12).err(),
            Some(TOO_LARGE)
        );
    }

    #[test]
    fn preview_is_immediate_but_cannot_restore_streams_or_cross_accounts() {
        let mut cloud = Cloud::default();
        let scope = "a".repeat(32);
        let key = "b".repeat(24);
        cloud.identity = Some("one".into());
        cloud.scope = Some(scope.clone());
        let populate = |cloud: &mut Cloud| {
            let body = json_bytes(json!({
                "scope": scope,
                "name": "Playlist",
                "tracks": [{"name":"Song","ar":[],"dt":42000}],
                "streams": ["c".repeat(24)]
            }));
            cloud.apply_open(decode_open(&body, &scope, &key, 1).unwrap());
            assert_eq!(cloud.streams.len(), 1);
            assert!(cloud.close());
            assert!(cloud.streams.is_empty());
        };
        populate(&mut cloud);
        for (id, other_scope, other_key) in [
            ("two", scope.clone(), key.clone()),
            ("one", "d".repeat(32), key.clone()),
            ("one", scope.clone(), "e".repeat(24)),
        ] {
            cloud.preview(id, &other_scope, &other_key);
            assert!(cloud.open.is_none());
            assert!(cloud.close());
        }
        cloud.preview("one", &scope, &key);
        assert_eq!(cloud.open.as_ref().unwrap().snapshot.songs[0].title, "Song");
        assert!(cloud.loading_open(&key));
        assert!(cloud.streams.is_empty());
        cloud.leave();
        assert!(cloud.open.is_none());
        assert!(!cloud.loading_open(&key));

        populate(&mut cloud);
        cloud.apply_lists(ListData {
            scope: scope.clone(),
            entries: Vec::new(),
        });
        cloud.preview("one", &scope, &key);
        assert!(cloud.open.is_none());
        assert!(cloud.close());
        populate(&mut cloud);
        cloud.forget_page_state();
        cloud.preview("one", &scope, &key);
        assert!(cloud.open.is_none());
    }

    #[test]
    fn http_status_messages_are_explicit() {
        assert_eq!(http_error(401), AUTH_FAILED);
        assert_eq!(http_error(403), AUTH_FAILED);
        assert_eq!(http_error(404), OLD_SERVER);
        assert_eq!(http_error(409), ACCOUNT_CHANGED);
        assert_eq!(http_error(503), PHONE_CHECK);
        assert_eq!(http_error(302), REDIRECT);
        assert_eq!(http_error(500), UNAVAILABLE);
        assert!(http_error(404).contains("不支持"));
        assert!(http_error(401).contains("权限"));
        assert!(http_error(409).contains("账号已更换"));
        assert!(http_error(503).contains("手机"));
        assert!(TIMEOUT.contains("超时"));
    }

    #[test]
    fn cloud_lists_are_outside_the_persisted_music_state() {
        let saved = serde_json::to_value(super::super::State::default()).unwrap();
        assert!(saved.get("cloud").is_none());
        assert!(saved.get("scope").is_none());
        assert!(saved.get("tracks").is_none());
    }

    #[test]
    fn only_desktop_read_credentials_authorize_cloud() {
        let mut store = Store::memory();
        let raw = serde_json::to_string(&json!({
            "Agent": {
                "origin": "https://example.invalid",
                "token": "a".repeat(64)
            }
        }))
        .unwrap();
        store
            .set_secret("devices.read.v1", Some(raw.as_str()))
            .unwrap();
        assert!(crate::pages::devices::desktop_read(&store).is_none());
    }

    #[test]
    fn scope_changes_and_errors_clear_only_the_affected_cloud_state() {
        let scope = "a".repeat(32);
        let mut cloud = Cloud::default();
        cloud.entered = true;
        cloud.identity = Some("identity".into());
        cloud.scope = Some(scope.clone());
        cloud.entries = vec![CloudEntry {
            key: "b".repeat(24),
            name: "第一张".into(),
            count: 1,
        }];
        cloud.open = Some(CloudOpen {
            songs: Default::default(),
            key: "b".repeat(24),
            snapshot: Snapshot::netease_cloud("第一张", &[], 1).unwrap(),
        });
        cloud.apply_open(OpenData {
            streams: vec![],
            scope: scope.clone(),
            key: "c".repeat(24),
            snapshot: Snapshot::netease_cloud("第二张", &[], 2).unwrap(),
        });
        assert_eq!(cloud.open.as_ref().unwrap().key, "c".repeat(24));
        cloud.apply_lists(ListData {
            scope: "d".repeat(32),
            entries: Vec::new(),
        });
        assert!(cloud.open.is_none());
        assert!(cloud.entries.is_empty());
        assert_eq!(cloud.scope, Some("d".repeat(32)));
        assert_eq!(cloud.message, Some(ACCOUNT_UPDATED));

        cloud.entries.push(CloudEntry {
            key: "e".repeat(24),
            name: "第三张".into(),
            count: 0,
        });
        cloud.open = Some(CloudOpen {
            songs: Default::default(),
            key: "e".repeat(24),
            snapshot: Snapshot::netease_cloud("第三张", &[], 3).unwrap(),
        });
        cloud.apply_error(Some(Loading::Open("e".repeat(24))), PHONE_CHECK);
        assert!(cloud.open.is_none());
        assert!(cloud.entries.is_empty());
        assert_eq!(cloud.message, Some(PHONE_CHECK));

        cloud.apply_error(Some(Loading::Lists), AUTH_FAILED);
        assert!(cloud.entries.is_empty());
        assert_eq!(cloud.scope, None);
        assert_eq!(cloud.message, Some(AUTH_FAILED));
    }

    #[test]
    fn disabling_either_module_hides_lists_without_losing_the_saved_pairing() {
        let mut store = Store::memory();
        crate::pages::devices::set_read_for_test(
            &mut store,
            "https://example.invalid",
            Some(&"a".repeat(43)),
        );
        for disabled in ["devices", "music"] {
            let mut cloud = Cloud::default();
            cloud.entered = true;
            cloud.identity = Some(devices::desktop_read(&store).unwrap().identity);
            cloud.entries.push(CloudEntry {
                key: "e".repeat(24),
                name: "合成歌单".into(),
                count: 3,
            });
            cloud.backup = Some(Default::default());
            store.put("shell.disabled.v1", &[disabled]).unwrap();
            assert!(cloud.tick(&store));
            assert!(cloud.backup.is_none());
            assert!(cloud.entries.is_empty());
            assert!(devices::desktop_read(&store).is_none());
            cloud.refresh(&store);
            assert!(!cloud.busy());
            store.remove("shell.disabled.v1");
            assert!(devices::desktop_read(&store).is_some());
        }
    }

    #[test]
    fn credential_change_or_removal_cancels_and_clears_cloud_memory() {
        let mut store = Store::memory();
        let token = "a".repeat(43);
        crate::pages::devices::set_read_for_test(
            &mut store,
            "https://example.invalid",
            Some(&token),
        );
        let mut cloud = Cloud::default();
        cloud.entered = true;
        cloud.identity = crate::pages::devices::desktop_read(&store).map(|auth| auth.identity);
        cloud.scope = Some("e".repeat(32));
        cloud.entries = vec![CloudEntry {
            key: "f".repeat(24),
            name: "旧歌单".into(),
            count: 1,
        }];
        cloud.open = Some(CloudOpen {
            songs: Default::default(),
            key: "f".repeat(24),
            snapshot: Snapshot::netease_cloud("旧歌单", &[], 1).unwrap(),
        });
        let job = Job::<Reply>::run(|stop| {
            while stop.check().is_ok() {
                std::thread::sleep(Duration::from_millis(5));
            }
            Err("已取消")
        });
        let stop = job.stop.clone();
        cloud.job = Some(job);
        cloud.loading = Some(Loading::Lists);

        crate::pages::devices::set_read_for_test(
            &mut store,
            "https://example.invalid",
            Some(&"b".repeat(43)),
        );
        assert!(cloud.tick(&store));
        assert!(cloud.entries.is_empty());
        assert!(cloud.open.is_none());
        assert_eq!(cloud.scope, None);
        assert!(cloud.job.is_none());
        assert!(cloud.pending_auto);
        assert_eq!(cloud.message, Some(AUTH_CHANGED));
        assert!(stop.check().is_err());
        assert!(store.pending().is_empty());

        crate::pages::devices::set_read_for_test(&mut store, "https://example.invalid", None);
        assert!(cloud.tick(&store));
        assert_eq!(cloud.identity, None);
        assert_eq!(cloud.message, Some(AUTH_REMOVED));
        assert!(!cloud.pending_auto);

        let mut fresh = Cloud::default();
        fresh.enter(&store);
        assert_eq!(fresh.message, Some(NO_AUTH));
        assert!(fresh.entries.is_empty());
        assert!(!fresh.busy());
        assert!(store.pending().is_empty());
    }

    #[test]
    fn leaving_cloud_keeps_wall_state_and_auth_or_error_recovery_clears_it() {
        let scope = "a".repeat(32);
        let key = "b".repeat(24);
        let mut store = Store::memory();
        let token = "c".repeat(43);
        crate::pages::devices::set_read_for_test(
            &mut store,
            "https://example.invalid",
            Some(&token),
        );
        let mut cloud = Cloud::default();
        cloud.entered = true;
        cloud.identity = Some("old".into());
        cloud.scope = Some(scope.clone());
        cloud.entries = vec![CloudEntry {
            key: key.clone(),
            name: "合成长歌单".into(),
            count: 2,
        }];
        cloud.open = Some(CloudOpen {
            songs: Default::default(),
            key: key.clone(),
            snapshot: Snapshot::netease_cloud("合成长歌单", &[], 1).unwrap(),
        });
        cloud.query = "筛选查询".into();
        cloud.filter = CloudFilter::Local;
        let view = cloud.view.value();
        let job = Job::<Reply>::run(|stop| {
            while stop.check().is_ok() {
                std::thread::sleep(Duration::from_millis(5));
            }
            Err("已取消")
        });
        let stop = job.stop.clone();
        cloud.job = Some(job);
        cloud.loading = Some(Loading::Lists);

        cloud.leave();
        assert!(stop.check().is_err());
        assert!(cloud.job.is_none());
        assert!(cloud.loading.is_none());
        assert!(cloud.pending_auto);
        assert_eq!(cloud.query, "筛选查询");
        assert_eq!(cloud.filter, CloudFilter::Local);
        assert_eq!(cloud.entries.len(), 1);
        assert!(cloud.open.is_some());
        assert_eq!(cloud.scope, Some(scope.clone()));
        assert_eq!(cloud.view.value(), view);

        cloud.pending_auto = false;
        cloud.open = None;
        cloud.loading = Some(Loading::Open(key.clone()));
        assert!(cloud.cancel_open());
        assert!(cloud.loading.is_none());
        assert!(cloud.open.is_none());
        assert_eq!(cloud.query, "筛选查询");
        assert_eq!(cloud.filter, CloudFilter::Local);
        assert_eq!(cloud.view.value(), view);

        // A new monitoring credential must discard the old account's wall state.
        assert!(cloud.sync_auth(&store));
        assert!(cloud.query.is_empty());
        assert_eq!(cloud.filter, CloudFilter::All);
        assert!(cloud.entries.is_empty());
        assert!(cloud.open.is_none());
        assert!(cloud.scope.is_none());
        assert!(cloud.pending_auto);
        assert_eq!(cloud.message, Some(AUTH_CHANGED));
        assert_ne!(cloud.view.value(), view);

        cloud.entries = vec![CloudEntry {
            key: key.clone(),
            name: "新账号歌单".into(),
            count: 1,
        }];
        cloud.scope = Some(scope.clone());
        cloud.open = Some(CloudOpen {
            songs: Default::default(),
            key: key.clone(),
            snapshot: Snapshot::netease_cloud("新账号歌单", &[], 2).unwrap(),
        });
        cloud.query = "旧查询".into();
        cloud.filter = CloudFilter::Bound;
        let before_scope = cloud.view.value();
        cloud.apply_lists(ListData {
            scope: "d".repeat(32),
            entries: vec![CloudEntry {
                key: "e".repeat(24),
                name: "换号后的歌单".into(),
                count: 0,
            }],
        });
        assert!(cloud.query.is_empty());
        assert_eq!(cloud.filter, CloudFilter::All);
        assert!(cloud.open.is_none());
        assert_eq!(cloud.entries.len(), 1);
        assert_eq!(cloud.scope, Some("d".repeat(32)));
        assert_eq!(cloud.message, Some(ACCOUNT_UPDATED));
        assert_ne!(cloud.view.value(), before_scope);

        cloud.query = "保留查询".into();
        cloud.filter = CloudFilter::Bound;
        let before_error = cloud.view.value();
        cloud.apply_error(Some(Loading::Open("e".repeat(24))), UNAVAILABLE);
        assert_eq!(cloud.query, "保留查询");
        assert_eq!(cloud.filter, CloudFilter::Bound);
        assert_eq!(cloud.entries.len(), 1);
        assert_eq!(cloud.view.value(), before_error);
        assert_eq!(cloud.message, Some(UNAVAILABLE));
        cloud.apply_error(Some(Loading::Lists), AUTH_FAILED);
        assert!(cloud.query.is_empty());
        assert_eq!(cloud.filter, CloudFilter::All);
        assert!(cloud.entries.is_empty());
        assert_eq!(cloud.message, Some(AUTH_FAILED));
        assert_ne!(cloud.view.value(), before_error);

        cloud.entries = vec![CloudEntry {
            key: key.clone(),
            name: "切号前歌单".into(),
            count: 1,
        }];
        cloud.query = "切号前查询".into();
        cloud.filter = CloudFilter::Local;
        let before_forget = cloud.view.value();
        cloud.forget_page_state();
        assert!(cloud.query.is_empty());
        assert_eq!(cloud.filter, CloudFilter::All);
        assert!(cloud.entries.is_empty());
        assert!(cloud.identity.is_some());
        assert!(cloud.pending_auto);
        assert_eq!(cloud.message, None);
        assert_ne!(cloud.view.value(), before_forget);
    }
}
