//! The desktop player keeps one queue alive while the user changes pages.
//! Only an explicit transport action opens an audio device.
mod art;
mod backup;
mod bridge;
mod catalog;
mod connections;
mod controls;
pub(in crate::pages) mod delivery;
mod details;
mod files;
mod landing;
mod library;
mod lyrics;
mod nas;
mod netease;
mod netease_cloud;
mod offline;
mod online;
mod play;
mod playlist_preview;
mod playlist_ui;
mod screens;
mod session_cache;
mod songbook;
mod tasks;
#[cfg(test)]
mod tests;
mod views;
mod work;

mod audiobooks;

use crate::shared::{now_ms, Context, Store};
use bridge::{Inbox, Snapshot};
use library::{Library, Mode, Queue, Removed, Source, Track};
use nas::Profile;
use play::Player;
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, BTreeSet, HashMap},
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, Instant},
};
use work::{Job, Outcome};
use zeroize::{Zeroize, Zeroizing};

const KEY: &str = "music.library.v1";
const PROGRESS: &str = "music.resume.v1";

static NEXT_VIEW: AtomicU64 = AtomicU64::new(1);

/// Identity for the current page view. Advancing it resets egui scroll memory
/// for account changes and module restarts without touching the queue.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct ViewSalt(u64);

impl Default for ViewSalt {
    fn default() -> Self {
        Self(NEXT_VIEW.fetch_add(1, Ordering::Relaxed))
    }
}

impl ViewSalt {
    pub(super) fn value(self) -> u64 {
        self.0
    }

    pub(super) fn advance(&mut self) {
        *self = Self::default();
    }
}

fn desktop_identity(store: &Store) -> Option<String> {
    crate::pages::devices::desktop_read(store).map(|auth| auth.identity)
}

fn page_has_search(tab: &Tab) -> bool {
    matches!(
        tab,
        Tab::Local
            | Tab::All
            | Tab::Offline
            | Tab::Recent
            | Tab::Frequent
            | Tab::Hearts
            | Tab::Lists
            | Tab::List(_)
    )
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Hash)]
enum Tab {
    #[default]
    Home,
    Local,
    Listen,
    All,
    Offline,
    Recent,
    Frequent,
    Hearts,
    Lists,
    Cloud,
    List(String),
    Nas,
    Settings,
    Queue,
    Player,
    Handoff,
    Match(String),
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default, deny_unknown_fields)]
struct State {
    db: Library,
    incoming: Inbox,
    imports: BTreeMap<String, Snapshot>,
}

pub(crate) fn provision(
    store: &mut Store,
    address: &str,
    user: &str,
    password: &str,
    gate: &str,
) -> Result<(), String> {
    let mut state = match store.get::<serde_json::Value>(KEY) {
        Some(v) => serde_json::from_value::<State>(v).map_err(|_| "本地曲库无法读取")?,
        None => State::default(),
    };
    if store.secret(nas::SECRET).is_some() || state.db.nas_account.is_some() {
        return Err("已有飞牛连接，原曲库已保留".into());
    }
    let mut p = Profile {
        address: address.into(),
        user: user.into(),
        password: password.into(),
        gate: gate.into(),
        relay: true,
        lan: false,
        account: String::new(),
        connections: Default::default(),
    };
    p.prepare(None)?;
    state.db.nas_account = Some(p.account.clone());
    store.set_secret(
        nas::SECRET,
        Some(&Zeroizing::new(
            serde_json::to_string(&p).map_err(|_| "飞牛配置格式错误")?,
        )),
    )?;
    store.put(KEY, &state)?;
    store.put("music.first.index.v1", &p.account)
}

#[derive(Default)]
enum Timer {
    #[default]
    Off,
    End,
    At(Instant),
}

#[derive(Default)]
struct Remote {
    profile: Option<Profile>,
    edit: Profile,
    verify: Option<Job<Profile>>,
    load: Option<Job<nas::Page>>,
    page: Option<nas::Page>,
    pages: session_cache::History<(String, nas::Query), nas::Page>,
    page_loaded: Option<Instant>,
    remember_load: bool,
    query: nas::Query,
    parent: Option<nas::Query>,
    search: String,
    selected: Option<String>,
    replace: bool,
    disconnect: bool,
}

#[derive(Default, Clone, Copy, PartialEq, Eq)]
enum PlayerPane {
    #[default]
    Lyrics,
    Focus,
    Queue,
}

/// Owned by the shell, including while a different module is in front.
#[derive(Default)]
pub struct Music {
    db: Library,
    incoming: Inbox,
    imports: BTreeMap<String, Snapshot>,
    loaded: bool,
    unreadable: bool,
    dirty: bool,
    export: BTreeSet<String>,
    checkpoint: Option<Instant>,
    published: Option<Instant>,
    player: Option<Player>,
    online: Option<online::Session>,
    started: bool,
    drag_ms: Option<u64>,
    timer: Timer,
    audio: audiobooks::Rack,
    undo: Option<Removed>,
    remote: Remote,
    tasks: tasks::ImportTasks,
    share: netease::Share,
    cloud: netease_cloud::Cloud,
    art: art::Art,
    offline: offline::Offline,
    panel: Option<details::Panel>,
    panel_history: Vec<details::Panel>,
    related_search: String,
    words: art::Words,
    tab: Tab,
    previous: Vec<Tab>,
    home_lookup: Zeroizing<String>,
    search: String,
    page_queries: HashMap<Tab, String>,
    view: ViewSalt,
    view_auth: Option<Option<String>>,
    cloud_view: Option<u64>,
    list_title: String,
    creating_for: Option<String>,
    matched: Option<bridge::Matching>,
    // A restored queue does not open a player until the user uses it in this run.
    player_session: bool,
    pane: PlayerPane,
    queue_anchor: Option<usize>,
    unmuted_volume: Option<f32>,
    follow: bool,
    notice: Option<String>,
}

impl Music {
    fn restore(&mut self, store: &Store) {
        if self.loaded {
            return;
        }
        self.offline.init(store);
        self.view_auth = Some(desktop_identity(store));
        self.cloud_view = Some(self.cloud.view.value());
        let state = store.get::<State>(KEY);
        if state.is_none() && store.get::<serde_json::Value>(KEY).is_some() {
            // Leave the original record and queued sync messages intact.
            self.loaded = true;
            self.unreadable = true;
            return;
        }
        let State {
            mut db,
            incoming,
            imports,
        } = state.unwrap_or_default();
        db.repair();
        if let Some((uid, ms)) = store.get::<(String, u64)>(PROGRESS) {
            if db.queue.active().is_some_and(|slot| slot.uid == uid) {
                db.queue.ms = ms.min(library::MAX_MS);
            }
        }
        self.remote.profile = store
            .secret(nas::SECRET)
            .map(Zeroizing::new)
            .and_then(|s| Profile::restore(&s, db.nas_account.as_deref()));
        if self.remote.profile.is_none() && db.nas_account.is_some() {
            self.tell("请在飞牛音乐中重新验证当前连接");
        }
        self.db = db;
        self.incoming = incoming;
        self.imports = imports;
        self.loaded = true;
        self.follow = true;
    }

    fn tell(&mut self, message: impl Into<String>) {
        self.notice = Some(message.into());
    }

    fn go(&mut self, dest: Tab) {
        if dest == Tab::Player && self.current_track().is_some() {
            self.player_session = true;
        }
        self.panel_history.clear();
        self.related_search.clear();
        self.panel = None;
        if dest == self.tab {
            return;
        }
        if dest == Tab::Home {
            self.previous.clear();
        } else {
            if self.previous.len() >= 12 {
                self.previous.remove(0);
            }
            self.previous.push(self.tab.clone());
        }
        self.set_page(dest);
    }

    /// Sync the page-session identity without clearing on first observation.
    fn sync_view_auth(&mut self, store: &Store) -> bool {
        let current = desktop_identity(store);
        let previous = self.view_auth.clone();
        match previous {
            None => {
                self.view_auth = Some(current);
                false
            }
            Some(previous) if previous == current => false,
            Some(_) => {
                self.view_auth = Some(current);
                self.clear_local_page_state();
                true
            }
        }
    }

    fn sync_cloud_state(&mut self) -> bool {
        let current = self.cloud.view.value();
        match self.cloud_view {
            None => {
                self.cloud_view = Some(current);
                false
            }
            Some(previous) if previous == current => false,
            Some(_) => {
                self.cloud_view = Some(current);
                self.clear_local_page_state();
                true
            }
        }
    }

    /// Clear local page queries and scroll memory while retaining the queue,
    /// playback and saved library records.
    fn clear_local_page_state(&mut self) {
        self.discard_navigation_cache();
        if self.online.is_some() {
            self.cancel_player();
        }
        self.panel_history.clear();
        self.related_search.clear();
        self.panel = None;
        self.search.zeroize();
        self.search.clear();
        self.home_lookup.zeroize();
        for query in self.page_queries.values_mut() {
            query.zeroize();
        }
        self.page_queries.clear();
        self.list_title.zeroize();
        self.list_title.clear();
        self.matched = None;
        self.creating_for = None;
        self.share = Default::default();
        self.view.advance();
    }

    fn set_page(&mut self, dest: Tab) {
        if self.tab == Tab::Cloud && dest != Tab::Cloud {
            self.share = Default::default();
            self.cloud.leave();
        }
        if dest != Tab::Home {
            self.home_lookup.zeroize();
        }
        if self.tab == Tab::Nas && dest != Tab::Nas {
            self.remote.selected = None;
        }
        if self.tab != dest {
            if page_has_search(&self.tab) {
                let previous = std::mem::take(&mut self.search);
                if previous.is_empty() {
                    self.page_queries.remove(&self.tab);
                } else {
                    self.page_queries.insert(self.tab.clone(), previous);
                }
            } else {
                self.search.clear();
            }
            self.search = if page_has_search(&dest) {
                self.page_queries.remove(&dest).unwrap_or_default()
            } else {
                String::new()
            };
        }
        self.matched = None;
        self.creating_for = None;
        if matches!(dest, Tab::Offline | Tab::Local) {
            self.offline.refresh();
        }
        self.tab = dest;
        self.pane = PlayerPane::Lyrics;
        self.drag_ms = None;
        self.follow = true;
        self.list_title.clear();
        if self.tab != Tab::Settings {
            self.remote.edit = Profile::default();
            self.remote.disconnect = false;
            self.remote.replace = false;
            self.remote.verify = None;
        }
    }
    pub fn back(&mut self) -> bool {
        if self.panel.take().is_some() {
            self.panel = self.panel_history.pop();
            self.related_search.clear();
            return true;
        }
        if self.pane != PlayerPane::Lyrics {
            self.pane = PlayerPane::Lyrics;
            return true;
        }
        if self.tab == Tab::Cloud {
            if let Some(panel) = self.cloud.catalog.take() {
                if !panel.from_home {
                    return true;
                }
                if let Some(page) = self.previous.pop() {
                    self.set_page(page);
                    return true;
                }
            }
            if self.cloud.backup.take().is_some() {
                return true;
            }
            if self.cloud.close() {
                self.matched = None;
                return true;
            }
        }
        if self.tab == Tab::Nas && self.remote.selected.take().is_some() {
            return true;
        }
        if self.tab == Tab::Nas && self.remote.parent.is_some() {
            if matches!(self.remote.query.section, nas::Section::Search(_)) {
                self.remote.search.clear();
            }
            if let Some(q) = self.remote.parent.take() {
                self.browse(q);
            }
            return true;
        }
        if self.tab == Tab::Home {
            return false;
        }
        let next = self.previous.pop().unwrap_or_default();
        self.set_page(next);
        true
    }

    fn changed(&mut self, key: &str) {
        self.dirty = true;
        // A new queue from the phone waits for explicit adoption. Local
        // ticks must never overwrite it while the decision is pending.
        if !self.incoming.pending.contains_key(key) {
            self.export.insert(key.to_string());
        }
    }

    fn save(&mut self, cx: &mut Context<'_>) {
        if !self.loaded || self.unreadable {
            return;
        }
        let full = self.dirty;
        if full {
            #[derive(Serialize)]
            struct View<'a> {
                db: &'a Library,
                incoming: &'a Inbox,
                imports: &'a BTreeMap<String, Snapshot>,
            }
            if let Err(e) = cx.store.put(
                KEY,
                &View {
                    db: &self.db,
                    incoming: &self.incoming,
                    imports: &self.imports,
                },
            ) {
                cx.notice = Some(e);
                return;
            }
            self.dirty = false;
            let title = self.db.current().map_or("音乐", |s| s.title.as_str());
            cx.store.summary(
                "music",
                title,
                &format!(
                    "{} 首音乐 · {} 张歌单",
                    self.db.tracks.len(),
                    self.db.playlists.len()
                ),
            );
        }
        if full
            || self.player.is_some() && self.checkpoint.is_none_or(|t| t.elapsed().as_secs() >= 3)
        {
            if let Some(active) = self.db.queue.active() {
                if let Err(e) = cx.store.put(PROGRESS, &(&active.uid, self.db.queue.ms)) {
                    cx.notice = Some(e);
                    return;
                }
            } else {
                cx.store.remove(PROGRESS);
            }
            self.checkpoint = Some(Instant::now());
        }
        for key in std::mem::take(&mut self.export) {
            if self.incoming.pending.contains_key(&key) {
                continue;
            }
            let outcome = match key.as_str() {
                "queue" => {
                    self.published = Some(Instant::now());
                    bridge::publish_queue(cx.store, &self.db)
                }
                "favorites" => bridge::publish_favorites(cx.store, &self.db),
                _ => bridge::publish_playlist(cx.store, &self.db, &key),
            };
            if let Err(e) = outcome {
                self.tell(e);
            }
        }
        if self.notice.is_some() && cx.notice.is_none() {
            cx.notice = self.notice.take();
        }
    }

    fn running(&self) -> bool {
        self.player.as_ref().is_some_and(|p| !p.paused())
    }
    fn begin_playback(&mut self) {
        // Respect Hide across automatic advances, decoder retries and new tracks.
        if !self.player_session && self.db.hidden {
            self.db.hidden = false;
            self.dirty = true;
        }
        self.player_session = true;
    }
    fn cancel_player(&mut self) {
        self.player_session = false;
        self.release_player();
    }
    fn release_player(&mut self) {
        if self.online.take().is_some() {
            self.words = Default::default();
        }
        self.player = None;
        self.drag_ms = None;
        self.started = false;
    }
    fn start(&mut self) {
        self.release_player();
        let Some(t) = self.db.current().cloned() else {
            return;
        };
        let profile = if matches!(&t.source, Source::Nas { .. }) {
            if !t.accessible(self.remote.profile.as_ref().map(Profile::scope)) {
                self.tell("请先连接这首歌所属的飞牛曲库");
                return;
            }
            self.remote.profile.clone()
        } else {
            None
        };
        if self.db.queue.ms >= t.duration && t.duration > 0 {
            self.db.queue.ms = 0;
        }
        // Swap only the decoder input. The queue, exports and history keep the original ID and source.
        let input = self.decoder_input(t);
        let profile = profile.filter(|_| matches!(input.source, Source::Nas { .. }));
        self.player = Some(Player::start(
            input,
            profile,
            self.db.queue.ms,
            self.db.volume,
        ));
        self.begin_playback();
        self.follow = true;
        self.dirty = true;
    }
    fn toggle(&mut self) {
        if let Some(p) = self.player.as_ref() {
            let pause = !p.paused();
            p.pause(pause);
            if self.online.is_none() {
                self.changed("queue");
            }
        } else if self.online.is_some() {
            self.start_online(false);
        } else {
            self.start()
        }
    }
    fn advance(&mut self, back: bool, automatic: bool) {
        if self.online.is_some() {
            self.advance_online(back, automatic);
            return;
        }
        if self.db.queue.advance(back, automatic) {
            self.start();
            self.changed("queue");
        } else if automatic {
            self.release_player();
            self.db.queue.ms = 0;
            self.audiobook_finished();
            self.changed("queue");
        }
    }
    fn play_list(&mut self, ids: Vec<String>, index: usize) {
        if self.db.queue.replace(ids, index, 0, &[]) {
            self.undo = None;
            self.start();
            self.changed("queue");
        } else {
            self.tell("当前列表没有可播放的曲目，或已超过队列上限");
        }
    }
    fn seek(&mut self, ms: u64) {
        if let Some(s) = &mut self.online {
            let end = if s.track.duration > 0 {
                s.track.duration
            } else {
                library::MAX_MS
            };
            s.queue.ms = ms.min(end);
            if let Some(p) = &self.player {
                p.seek(s.queue.ms);
            }
            self.follow = true;
            return;
        }
        let Some(t) = self.db.current() else { return };
        let stop = if t.duration == 0 {
            library::MAX_MS
        } else {
            t.duration
        };
        self.db.queue.ms = ms.min(stop);
        if let Some(p) = &self.player {
            p.seek(self.db.queue.ms);
        }
        self.follow = true;
        self.changed("queue");
    }
    fn clear(&mut self) {
        let session = self.online.is_some();
        self.cancel_player();
        if session {
            self.pane = PlayerPane::Lyrics;
            self.timer = Timer::Off;
            return;
        }
        self.timer = Timer::Off;
        self.undo = None;
        self.db.queue = Queue::default();
        self.pane = PlayerPane::Lyrics;
        self.changed("queue");
    }
    fn remove_slot(&mut self, index: usize) {
        let active = self.db.queue.index == index;
        let playing = self.running();
        let Some(item) = self.db.queue.remove(index) else {
            return;
        };
        self.undo = Some(item);
        if active {
            if self.db.current().is_none() {
                self.cancel_player();
            } else if playing {
                self.start();
            } else {
                self.release_player();
            }
        }
        self.changed("queue");
    }

    fn pulse(&mut self, store: &mut Store) {
        if matches!(self.timer,Timer::At(t) if Instant::now()>=t) {
            self.timer = Timer::Off;
            if self.running() {
                self.toggle();
            }
            self.tell("定时结束，已保留队列进度");
        }
        if self.online.is_some() {
            self.online_pulse();
            return;
        }
        let Some(p) = self.player.as_ref() else {
            return;
        };
        let pos = p.position();
        let delta = pos.saturating_sub(self.db.queue.ms);
        self.db.queue.ms = pos.min(library::MAX_MS);
        let ready = p.ready() && !p.paused();
        let ended = p.ended();
        if ready {
            if let Some(track) = self.db.current().cloned() {
                if !self.started {
                    self.started = true;
                    if !self.db.skip_history {
                        let stat = self.db.stats.entry(track.id.clone()).or_default();
                        stat.last = now_ms();
                        stat.count = stat.count.saturating_add(1);
                        if let Err(e) = bridge::publish_history(store, &track, stat.last) {
                            self.tell(e);
                        }
                    }
                    self.changed("queue");
                } else {
                    if delta < 5000 && !self.db.skip_history {
                        let stat = self.db.stats.entry(track.id.clone()).or_default();
                        stat.played = stat.played.saturating_add(delta);
                    }
                    if self.published.is_none_or(|t| t.elapsed().as_secs() >= 15)
                        && !self.incoming.pending.contains_key("queue")
                    {
                        self.export.insert("queue".into());
                    }
                }
            }
        }
        if let Some(end) = ended {
            self.release_player();
            self.changed("queue");
            match end {
                Err(e) => self.tell(e),
                Ok(()) if matches!(self.timer, Timer::End) => {
                    self.timer = Timer::Off;
                    self.db.queue.ms = 0;
                    self.tell("本曲已播完，已停止");
                }
                Ok(()) => self.advance(false, true),
            }
        }
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        self.restore(cx.store);
        if let Some(account) = cx.store.get::<String>("music.first.index.v1") {
            cx.store.remove("music.first.index.v1");
            if !cx.store.is_preview()
                && self
                    .remote
                    .profile
                    .as_ref()
                    .is_some_and(|p| p.scope() == account)
            {
                self.browse(nas::Query {
                    section: nas::Section::Songs,
                    index: 0,
                });
            }
        }
        if self.unreadable {
            return;
        }
        if self.sync_view_auth(cx.store) {
            self.close_audiobooks(cx);
        }
        let (changed, warning) = self
            .incoming
            .apply(&mut self.db, cx.store.take_incoming("music"));
        if changed {
            self.matched = None;
        }
        self.dirty |= changed;
        if let Some(e) = warning {
            self.tell(e);
        }
        if self.cloud.tick(cx.store) {
            self.matched = None;
        }
        self.sync_cloud_state();
        self.remote.pages.expire(Instant::now());
        self.poll_tasks(cx.store);
        self.poll_offline();
        self.poll_share();
        self.pulse(cx.store);
        self.audiobook_tick(cx);
        let drawing = self.art.poll(ctx) | self.words.poll();
        if drawing
            || self.offline.busy()
            || self.tasks.busy()
            || self.share.busy()
            || self.cloud.busy()
            || self.remote.load.is_some()
            || self.remote.verify.is_some()
        {
            ctx.request_repaint_after(Duration::from_millis(75));
        } else if self.running() {
            ctx.request_repaint_after(Duration::from_millis(170));
        } else if matches!(self.timer, Timer::At(_)) {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
        self.save(cx);
    }

    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        self.close_audiobooks(cx);
        if self.loaded && !self.unreadable {
            self.cancel_player();
            self.dirty = true;
            self.save(cx);
        }
        *self = Self::default();
    }
}
