//! Read-only bound NetEase playlists from the existing desktop monitoring
//! bearer. Lists and opened tracklists live only in memory; saving a local
//! playlist remains an explicit user action.
use super::{
    bridge::Snapshot,
    views::*,
    work::{Job, Stop},
    *,
};
use crate::pages::devices;
use egui::{Label, RichText, ScrollArea, Ui};
use reqwest::{
    header::{ACCEPT, ACCEPT_ENCODING, CACHE_CONTROL, CONTENT_TYPE},
    redirect::Policy,
    Client,
};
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

const NO_AUTH: &str = "请先启用设备监控，并在设备页连接服务器。已有配对无需再次登录网易云。";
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
}

#[derive(Default)]
pub(super) struct Cloud {
    pub(super) entries: Vec<CloudEntry>,
    pub(super) open: Option<CloudOpen>,
    pub(super) message: Option<&'static str>,
    pub(super) filter: CloudFilter,
    pub(super) query: String,
    pub(super) view: ViewSalt,
    identity: Option<String>,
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
            self.open = None;
            true
        } else {
            false
        }
    }
    pub(super) fn leave(&mut self) {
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
        self.identity = Some(auth.identity.clone());
        self.pending_auto = false;
        self.message = None;
        self.loading = Some(Loading::Lists);
        self.job = Some(Job::run(move |stop| {
            fetch_lists(&auth, &stop).map(Reply::Lists)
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
        self.open = None;
        self.message = None;
        self.loading = Some(Loading::Open(key.clone()));
        self.job = Some(Job::run(move |stop| {
            fetch_open(&auth, &scope, &key, now_ms(), &stop).map(Reply::Open)
        }));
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
        self.job = None;
        self.loading = None;
        self.entries.clear();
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
        let auth_changed = self.sync_auth(store);
        let Some(result) = Job::poll(&mut self.job) else {
            return auth_changed;
        };
        let loading = self.loading.take();
        match result {
            Ok(Reply::Lists(data)) => self.apply_lists(data),
            Ok(Reply::Open(data)) => self.apply_open(data),
            Err(error) => self.apply_error(loading, error),
        }
        true
    }

    fn apply_lists(&mut self, data: ListData) {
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
        self.open = Some(CloudOpen {
            key: data.key,
            snapshot: data.snapshot,
        });
    }

    fn apply_error(&mut self, loading: Option<Loading>, error: &'static str) {
        let clear = error == AUTH_FAILED || error == ACCOUNT_CHANGED || error == PHONE_CHECK;
        if clear {
            self.clear_account_state();
        } else if matches!(loading, Some(Loading::Open(_))) {
            self.open = None;
        }
        self.message = Some(error);
    }
}

fn hex(value: &str, len: usize) -> bool {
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
    Ok(OpenData {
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

fn request(auth: &devices::DesktopRead, body: Value, stop: &Stop) -> Outcome<Vec<u8>> {
    let url = endpoint(auth)?;
    let body = serde_json::to_vec(&body).map_err(|_| UNAVAILABLE)?;
    stop.check()?;
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|_| UNAVAILABLE)?;
    runtime.block_on(async {
        let client = Client::builder()
            .no_proxy()
            .retry(reqwest::retry::never())
            .https_only(true)
            .redirect(Policy::none())
            .connect_timeout(Duration::from_secs(6))
            .timeout(Duration::from_secs(12))
            .http1_only()
            .build()
            .map_err(|_| UNAVAILABLE)?;
        let request = client
            .post(url)
            .bearer_auth(auth.token.as_str())
            .header(ACCEPT, "application/json")
            .header(CONTENT_TYPE, "application/json")
            .header(CACHE_CONTROL, "no-store")
            .header(ACCEPT_ENCODING, "identity")
            .body(body);
        let exchange = async {
            let mut response = request.send().await.map_err(net_error)?;
            let status = response.status().as_u16();
            if status != 200 {
                return Err(http_error(status));
            }
            if !response
                .headers()
                .get(CONTENT_TYPE)
                .and_then(|h| h.to_str().ok())
                .and_then(|s| s.split(';').next())
                .is_some_and(|s| s.trim().eq_ignore_ascii_case("application/json"))
            {
                return Err(INVALID);
            }
            if response
                .content_length()
                .is_some_and(|len| len > MAX_RESPONSE as u64)
            {
                return Err(TOO_LARGE);
            }
            let mut bytes = Vec::new();
            while let Some(chunk) = response.chunk().await.map_err(net_error)? {
                if bytes.len().saturating_add(chunk.len()) > MAX_RESPONSE {
                    return Err(TOO_LARGE);
                }
                bytes.extend_from_slice(&chunk);
            }
            Ok(bytes)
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

fn fetch_lists(auth: &devices::DesktopRead, stop: &Stop) -> Outcome<ListData> {
    let bytes = request(auth, json!({"op": "lists"}), stop)?;
    stop.check()?;
    decode_lists(&bytes)
}

fn fetch_open(
    auth: &devices::DesktopRead,
    scope: &str,
    key: &str,
    when: i64,
    stop: &Stop,
) -> Outcome<OpenData> {
    let bytes = request(
        auth,
        json!({"op": "open", "scope": scope, "key": key}),
        stop,
    )?;
    stop.check()?;
    decode_open(&bytes, scope, key, when)
}

impl Music {
    pub(super) fn cloud_open_ui(&mut self, ui: &mut Ui) {
        if self.cloud.open.is_none() {
            return;
        }
        if self.matched.is_none() {
            let mapping = self
                .cloud
                .open
                .as_ref()
                .map(|open| open.snapshot.mapping(&self.db));
            self.matched = mapping;
        }
        let mut play: Option<usize> = None;
        let mut save = false;
        let mut close = false;
        let view = self.cloud.view.value();
        let card_width = detail_width(ui.available_width());
        {
            let Some(open) = self.cloud.open.as_ref() else {
                return;
            };
            let Some(matched) = self.matched.as_ref() else {
                return;
            };
            ui.scope(|ui| {
                ui.set_max_width(card_width);
                ui.set_min_width(card_width);
                ui.add_space(9.);
                ui.add(Label::new(RichText::new(&open.snapshot.title).strong().size(19.)).wrap());
                ui.add_space(4.);
                card(ui).show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    if open.snapshot.songs.is_empty() {
                        ui.label("这个歌单为空，没有曲目。");
                        if link(ui, "关闭").clicked() {
                            close = true;
                        }
                        return;
                    }
                    muted(
                        ui,
                        format!(
                            "共 {} 首 · 可播放 {} 首 · 缺少音频或版本不唯一 {} 首",
                            open.snapshot.songs.len(),
                            matched.playable.len(),
                            matched.missing()
                        ),
                    );
                    if matched.playable.is_empty() {
                        ui.label("没有在本机或飞牛曲库找到可播放的匹配录音。");
                    }
                    ui.horizontal_wrapped(|ui| {
                        if !matched.playable.is_empty() {
                            if primary(ui, "播放已匹配曲目").clicked() {
                                play = Some(0);
                            }
                            if link(ui, "已匹配曲目另存为歌单").clicked() {
                                save = true;
                            }
                        }
                        if link(ui, "关闭").clicked() {
                            close = true;
                        }
                    });
                    ScrollArea::vertical()
                        .id_salt(("music.cloud.open", &open.key, view))
                        .max_height(360.)
                        .auto_shrink([false, false])
                        .show_rows(ui, 49., open.snapshot.songs.len(), |ui, range| {
                            for i in range {
                                let song = &open.snapshot.songs[i];
                                let by = format!("{} · {}", song.artist, song.album);
                                ui.push_id(i, |ui| {
                                    ui.horizontal(|ui| {
                                        if let Some(slot) = matched.slots.get(i).copied().flatten()
                                        {
                                            if link(ui, "播放").clicked() {
                                                play = Some(slot);
                                            }
                                        } else {
                                            muted(ui, "待匹配");
                                        }
                                        ui.vertical(|ui| {
                                            ui.set_max_width((ui.available_width() - 4.).max(60.));
                                            let title = ui
                                                .add(
                                                    Label::new(
                                                        RichText::new(&song.title)
                                                            .strong()
                                                            .color(accent(ui)),
                                                    )
                                                    .truncate()
                                                    .sense(egui::Sense::click()),
                                                )
                                                .on_hover_text(&song.title);
                                            if title.clicked() {
                                                if let Some(slot) =
                                                    matched.slots.get(i).copied().flatten()
                                                {
                                                    play = Some(slot);
                                                }
                                            }
                                            muted(ui, &by);
                                        });
                                    });
                                });
                            }
                        });
                });
            });
        }
        if let Some(index) = play {
            if let Some(matched) = self.matched.as_ref() {
                let ids = matched.playable.clone();
                if !ids.is_empty() {
                    let at = index.min(ids.len() - 1);
                    self.play_list(ids, at);
                }
            }
        } else if save {
            if let Some(matched) = self.matched.as_ref() {
                let ids = matched.playable.clone();
                if !ids.is_empty() {
                    let title = self
                        .cloud
                        .open
                        .as_ref()
                        .map(|open| open.snapshot.title.clone())
                        .unwrap_or_default();
                    self.new_list(title, ids);
                }
            }
        } else if close {
            self.cloud.open = None;
            self.matched = None;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn json_bytes(value: Value) -> Vec<u8> {
        serde_json::to_vec(&value).unwrap()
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
            key: "b".repeat(24),
            snapshot: Snapshot::netease_cloud("第一张", &[], 1).unwrap(),
        });
        cloud.apply_open(OpenData {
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
            store.put("shell.disabled.v1", &[disabled]).unwrap();
            assert!(cloud.tick(&store));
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
