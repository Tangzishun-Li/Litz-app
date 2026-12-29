//! A bound playlist is a transient listening session. Never put stream keys,
//! account metadata or its playback position in Library, history or handoff.
use super::play::Lane;
use super::{
    bridge::{Matching, Song},
    views::*,
    work::Stop,
    *,
};
use crate::pages::devices::DesktopRead;
use egui::{Label, RichText, Ui};
use serde_json::json;
use std::sync::Arc;

#[derive(Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(super) enum Route {
    #[default]
    Auto,
    Cloud,
    Library,
}

#[derive(Clone)]
pub(super) struct Access {
    pub auth: Arc<DesktopRead>,
    pub connections: connections::Connections,
    pub catalog: bool,
    pub scope: String,
    pub key: String,
}

#[derive(Clone)]
pub(super) struct Request {
    access: Access,
    track: String,
    ipv4: bool,
}

impl Request {
    fn body(&self, op: &str) -> serde_json::Value {
        let mut body =
            json!({"op":op,"key":self.access.key,"scope":self.access.scope,"track":self.track});
        if self.access.catalog {
            body["catalog"] = json!(true);
        }
        body
    }
    pub fn stream(
        &self,
        stop: &Stop,
        consume: impl FnMut(&[u8], Option<u64>) -> Outcome<()>,
    ) -> Outcome<()> {
        netease_cloud::transfer(
            &self.access.connections,
            &self.access.auth,
            self.body("play"),
            stop,
            self.ipv4,
            consume,
        )
    }
    pub fn words(&self, stop: &Stop) -> Outcome<Vec<lyrics::Line>> {
        let mut bytes = Vec::new();
        netease_cloud::transfer(
            &self.access.connections,
            &self.access.auth,
            self.body("words"),
            stop,
            self.ipv4,
            |chunk, _| {
                if bytes.len().saturating_add(chunk.len()) > lyrics::MAX_TEXT {
                    return Err("在线歌词过长");
                }
                bytes.extend_from_slice(chunk);
                Ok(())
            },
        )?;
        #[derive(Deserialize)]
        struct Response {
            lyric: String,
        }
        let data: Response = serde_json::from_slice(&bytes).map_err(|_| "在线歌词格式异常")?;
        Ok(lyrics::parse(&data.lyric))
    }
}

struct Entry {
    row: usize,
    key: String,
    song: Song,
    local: Option<String>,
    manual: Option<String>,
}

// A playlist mapping can predate library edits. Re-check the current account,
// uniqueness and full version metadata before comparing two audio sources.
fn same_recording(song: &Song, track: &Track, db: &Library) -> bool {
    let labels = [&song.title, &song.artist, &song.album].map(|v| library::fold(v));
    if labels.iter().any(String::is_empty) || song.seconds == 0 {
        return false;
    }
    let matches = |candidate: &Track| {
        candidate.duration > 0
            && candidate
                .duration
                .abs_diff(song.seconds.saturating_mul(1000))
                <= 2000
            && candidate.accessible(db.nas_account.as_deref())
            && library::fold(&candidate.title) == labels[0]
            && library::fold(&candidate.artist) == labels[1]
            && library::fold(&candidate.album) == labels[2]
    };
    matches(track)
        && db.tracks.get(&track.id) == Some(track)
        && !db.tracks.values().any(|t| t.id != track.id && matches(t))
}

pub(super) struct Session {
    access: Access,
    items: Vec<Entry>,
    pub queue: Queue,
    pub track: Track,
    pub offset: i64,
    retried: bool,
}

fn metadata(song: &Song, id: String) -> Track {
    Track {
        id,
        title: song.title.clone(),
        artist: song.artist.clone(),
        album: song.album.clone(),
        duration: song.seconds * 1000,
        source: Source::Online,
    }
}

impl Session {
    pub fn new(
        access: Access,
        rows: &[usize],
        start: usize,
        open: &netease_cloud::CloudOpen,
        keys: &[String],
        mapping: &Matching,
        mode: Mode,
    ) -> Option<Self> {
        let index = rows.iter().position(|&i| i == start)?;
        let mut items = Vec::with_capacity(rows.len());
        for &row in rows {
            let local = mapping
                .slots
                .get(row)?
                .and_then(|pos| mapping.playable.get(pos).cloned());
            items.push(Entry {
                row,
                local,
                manual: None,
                key: keys.get(row)?.clone(),
                song: open.snapshot.songs.get(row)?.clone(),
            });
        }
        Self::from_items(access, items, index, mode)
    }
    // Keep the existing occurrence IDs and shuffle order when another row of
    // exactly this view is selected. A different account, filter, recording,
    // mapping or explicit override must build a new session instead.
    fn reselect(
        &mut self,
        access: &Access,
        rows: &[usize],
        start: usize,
        open: &netease_cloud::CloudOpen,
        keys: &[String],
        mapping: &Matching,
    ) -> bool {
        if self.access.catalog
            || access.catalog
            || self.access.auth.identity != access.auth.identity
            || self.access.scope != access.scope
            || self.access.key != access.key
            || self.items.len() != rows.len()
        {
            return false;
        }
        let Some(index) = rows.iter().position(|&i| i == start) else {
            return false;
        };
        let same = self.items.iter().zip(rows).all(|(item, &row)| {
            item.row == row
                && item.manual.is_none()
                && Some(&item.key) == keys.get(row)
                && Some(&item.song) == open.snapshot.songs.get(row)
                && mapping.slots.get(row).is_some_and(|slot| {
                    item.local.as_ref() == slot.and_then(|i| mapping.playable.get(i))
                })
        });
        if !same || !self.queue.select(index) {
            return false;
        }
        self.access = access.clone();
        true
    }

    pub(super) fn single(access: Access, key: String, song: Song, row: usize) -> Option<Self> {
        if !access.catalog {
            return None;
        }
        let item = Entry {
            row,
            key,
            song,
            local: None,
            manual: None,
        };
        Self::from_items(access, vec![item], 0, Mode::Ordered)
    }
    fn from_items(access: Access, items: Vec<Entry>, index: usize, mode: Mode) -> Option<Self> {
        let mut queue = Queue::default();
        queue.set_mode(mode);
        if !queue.replace(items.iter().map(|e| e.key.clone()).collect(), index, 0, &[]) {
            return None;
        }
        let track = metadata(&items[index].song, queue.active()?.uid.clone());
        Some(Self {
            access,
            items,
            queue,
            track,
            offset: 0,
            retried: false,
        })
    }
    fn item(&self) -> &Entry {
        &self.items[self.queue.index]
    }
    pub fn active_row(&self, key: &str) -> Option<usize> {
        (key == self.access.key).then(|| self.item().row)
    }
    pub fn request(&self, ipv4: bool) -> Request {
        Request {
            access: self.access.clone(),
            track: self.item().key.clone(),
            ipv4,
        }
    }
    fn choose(&mut self, db: &Library, cloud: bool) {
        let id = self
            .item()
            .manual
            .as_ref()
            .or_else(|| self.item().local.as_ref().filter(|_| !cloud));
        self.track = if let Some(t) = id
            .and_then(|id| db.tracks.get(id))
            .filter(|t| t.accessible(db.nas_account.as_deref()))
        {
            t.clone()
        } else {
            metadata(&self.item().song, self.queue.active().unwrap().uid.clone())
        };
    }

    fn auto_relay(&self, db: &Library, profile: Option<&Profile>, input: &Track) -> bool {
        db.music_route == Route::Auto
            && !self.access.catalog
            && self.item().manual.is_none()
            && matches!(input.source, Source::Nas { .. })
            && profile.is_some_and(|p| p.relay)
    }

    fn verified_relay(&self, db: &Library, profile: Option<&Profile>, input: &Track) -> bool {
        self.auto_relay(db, profile, input)
            && profile.is_some_and(|p| p.can_relay(input))
            && netease_cloud::hex(&self.access.scope, 32)
            && netease_cloud::hex(&self.access.key, 24)
            && netease_cloud::hex(&self.item().key, 24)
            && self.item().local.as_ref() == Some(&input.id)
            && same_recording(&self.item().song, input, db)
    }
    pub fn switch_local(&mut self, id: String) {
        self.items[self.queue.index].manual = Some(id);
        self.queue.ms = 0;
    }
    pub fn row_track(&self, i: usize) -> Option<Track> {
        if i == self.queue.index {
            return Some(self.track.clone());
        }
        Some(metadata(
            &self.items.get(i)?.song,
            self.queue.slots.get(i)?.uid.clone(),
        ))
    }
    pub fn song(&self) -> Song {
        self.item().song.clone()
    }
    pub fn matches_title(&self, title: &str) -> bool {
        self.track.title == title
    }
}

impl Music {
    pub(super) fn play_cloud_rows(&mut self, store: &Store, rows: &[usize], start: usize) {
        if self.select_cloud_rows(store, rows, start).is_some() {
            self.start_online(false);
        } else {
            self.tell("播放授权已变化，请重新打开歌单");
        }
    }

    fn select_cloud_rows(&mut self, store: &Store, rows: &[usize], start: usize) -> Option<()> {
        let access = self.cloud.access(store)?;
        let open = self.cloud.open.as_ref()?;
        // The detail panel can also play cloud rows outside the cloud tab.
        // In that case self.matched might belong to an imported playlist.
        let owned;
        let mapping = match self.matched.as_ref() {
            Some(m) if self.tab == Tab::Cloud => m,
            _ => {
                owned = open.snapshot.mapping(&self.db);
                &owned
            }
        };
        let keys = &self.cloud.streams;
        let mode = self.db.queue.mode;
        if let Some(session) = self.online.as_mut() {
            if session.queue.mode == mode
                && session.reselect(&access, rows, start, open, keys, mapping)
            {
                return Some(());
            }
        }
        self.online = Some(Session::new(
            access, rows, start, open, keys, mapping, mode,
        )?);
        Some(())
    }

    pub(super) fn current_track(&self) -> Option<&Track> {
        self.online
            .as_ref()
            .map(|s| &s.track)
            .or_else(|| self.db.current())
    }
    pub(super) fn active_queue(&self) -> &Queue {
        self.online.as_ref().map_or(&self.db.queue, |s| &s.queue)
    }
    pub(super) fn start_online(&mut self, force_cloud: bool) {
        self.launch_online(force_cloud, None, false);
    }

    fn launch_online(&mut self, force_cloud: bool, retry: Option<Lane>, paused: bool) {
        let Some(s) = &mut self.online else {
            return;
        };
        if self.db.music_route == Route::Library {
            self.cancel_player();
            self.tell("已切换到本机曲库队列");
            return;
        }
        if force_cloud {
            s.items[s.queue.index].manual = None;
        }
        s.choose(&self.db, force_cloud || self.db.music_route == Route::Cloud);
        if s.item().manual.is_some() && matches!(s.track.source, Source::Online) {
            self.player = None;
            self.tell("手选录音已不可用，请重新选择播放来源");
            return;
        }
        let mut input = s.track.clone();
        if !matches!(input.source, Source::Online) {
            if let Some((path, _)) = self.offline.saved(&input) {
                input.source = Source::Local(path);
            }
        }
        let profile = self.remote.profile.as_ref();
        let verified = s.verified_relay(&self.db, profile, &input);
        if retry == Some(Lane::Relay) && !verified {
            self.tell("飞牛连接或录音已变化，请重新核对播放来源");
            return;
        }
        if s.auto_relay(&self.db, profile, &input) && !verified {
            s.choose(&self.db, true);
            input = s.track.clone();
        }
        let race = verified && retry.is_none();
        s.retried = force_cloud || retry.is_some() || race;
        let req =
            (race || matches!(input.source, Source::Online)).then(|| s.request(self.db.music_ipv4));
        let profile = profile
            .filter(|_| matches!(input.source, Source::Nas { .. }))
            .cloned();
        let pos = s.queue.ms;
        s.offset = 0;
        self.player = None;
        self.words = Default::default();
        self.started = false;
        self.follow = true;
        self.drag_ms = None;
        self.begin_playback();
        self.player = Some(Player::launch(
            input,
            profile,
            req,
            pos,
            self.db.volume,
            paused,
        ));
    }

    pub(super) fn advance_online(&mut self, back: bool, automatic: bool) {
        if let Some(session) = &mut self.online {
            if session.queue.advance(back, automatic) {
                self.start_online(false);
            } else if automatic {
                session.queue.ms = 0;
                self.player = None;
            }
        }
    }

    pub(super) fn online_pulse(&mut self) {
        let (Some(s), Some(p)) = (&mut self.online, &self.player) else {
            return;
        };
        s.queue.ms = p.position().min(library::MAX_MS);
        self.started |= p.ready();
        let result = p.ended();
        if p.lane() == Some(Lane::Cloud) && !matches!(s.track.source, Source::Online) {
            s.choose(&self.db, true);
            self.words = Default::default();
        }
        let Some(result) = result else {
            return;
        };
        let initial_library =
            !self.started && !s.retried && !matches!(s.track.source, Source::Online);
        let alternate = result
            .err()
            .filter(|_| self.db.music_route == Route::Auto && s.item().manual.is_none())
            .and_then(|error| p.fallback(error, initial_library));
        self.player = None;
        if let Some((lane, paused)) = alternate {
            self.launch_online(lane == Lane::Cloud, Some(lane), paused);
            if self.player.is_some() {
                self.tell(format!("当前线路中断，正在切换至{}", lane.label()));
            }
            return;
        }
        match result {
            Err(error) => self.tell(format!("播放中断 · {error}。可以重试或切换播放来源。")),
            Ok(()) if matches!(self.timer, Timer::End) => {
                self.timer = Timer::Off;
                s.queue.ms = 0;
                self.tell("本曲已播完，已停止");
            }
            Ok(()) => self.advance_online(false, true),
        }
    }

    pub(super) fn session_queue(&mut self, ui: &mut Ui) {
        let Some(s) = self.online.as_ref() else {
            return;
        };
        let mut select = None;
        let mut exit = false;
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("在线播放队列").strong().size(20.));
            muted(ui, format!("{} 首 · 本次会话", s.items.len()));
            exit = link(ui, "结束并返回本机队列").clicked();
        });
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.spacing_mut().item_spacing.y = 0.;
            if ui.available_width() >= 425. {
                songbook::heading(ui);
            }
            crate::scroll::vertical()
                .id_salt(("online.queue", &s.access.key))
                .show_rows(ui, songbook::HEIGHT, s.items.len(), |ui, range| {
                    for i in range {
                        let item = &s.items[i];
                        ui.push_id(i, |ui| {
                            match songbook::song_row(
                                ui,
                                i,
                                &item.song,
                                None,
                                true,
                                i == s.queue.index,
                            ) {
                                Some(songbook::SongAction::Play) => select = Some(i),
                                Some(songbook::SongAction::Details) => {
                                    self.panel = Some(details::Panel::Stream(item.song.clone()));
                                }
                                None => {}
                            }
                        });
                    }
                });
        });
        if exit {
            self.cancel_player();
        } else if let Some(i) = select {
            self.online.as_mut().unwrap().queue.select(i);
            self.start_online(false);
        }
    }

    pub(super) fn routes(&mut self, ui: &mut Ui) {
        ui.label(RichText::new("在线播放来源").strong().size(18.));
        if route_picker(ui, &mut self.db.music_route) {
            if self.db.music_route == Route::Library && self.online.is_some() {
                self.cancel_player();
            }
            self.dirty = true;
        }
        ui.add(
            Label::new(
                "自动模式保留本地、离线和飞牛直连优先。已核实同一录音时，比较网易云与飞牛中转的首段，选用先就绪的线路。优先在线和仅曲库均关闭比较。",
            )
            .wrap(),
        );
        ui.horizontal_wrapped(|ui| {
            ui.label("在线线路");
            for (v, name) in [(false, "自动"), (true, "仅 IPv4")] {
                if tab(ui, name, self.db.music_ipv4 == v).clicked() {
                    self.db.music_ipv4 = v;
                    self.dirty = true;
                }
            }
        });
        if self.online.is_some() {
            if primary(ui, "按当前设置重新播放").clicked() {
                self.start_online(self.db.music_route == Route::Cloud);
            }
        } else {
            muted(
                ui,
                "在线功能需服务器单独授权。多平台搜歌和飞牛入库分别开启。",
            );
        }
    }
}

pub(super) fn route_picker(ui: &mut Ui, route: &mut Route) -> bool {
    let before = *route;
    ui.horizontal_wrapped(|ui| {
        for (r, label) in [
            (Route::Auto, "自动"),
            (Route::Cloud, "优先在线"),
            (Route::Library, "仅曲库"),
        ] {
            if tab(ui, label, *route == r).clicked() {
                *route = r;
            }
        }
    });
    before != *route
}

#[test]
fn only_a_single_verified_relay_recording_can_compete_for_the_current_row() {
    let mut db = Library::default();
    let mut profile = Profile::default();
    profile.account = "d".repeat(32);
    profile.address = "https://relay.example.invalid".into();
    profile.password = "fixture".into();
    profile.gate = "e".repeat(32);
    profile.relay = true;
    let track = Track {
        id: library::hash(format!("nas|{}|song", profile.scope())),
        title: "  Version A".into(),
        artist: "Artist".into(),
        album: "Studio".into(),
        duration: 62000,
        source: Source::Nas {
            account: profile.account.clone(),
            song: "song".into(),
            cover: String::new(),
            album_art: String::new(),
        },
    };
    db.nas_account = Some(profile.account.clone());
    db.tracks.insert(track.id.clone(), track.clone());
    let access = Access {
        connections: Default::default(),
        catalog: false,
        auth: Arc::new(DesktopRead {
            origin: "https://example.invalid".into(),
            token: Zeroizing::new("fixture".into()),
            identity: "fixture".into(),
        }),
        scope: "a".repeat(32),
        key: "b".repeat(24),
    };
    let song = Song::station(
        "version a".into(),
        "Artist".into(),
        "Studio".into(),
        60,
        "netease".into(),
    )
    .unwrap();
    let row = Entry {
        row: 0,
        key: "c".repeat(24),
        song,
        local: Some(track.id.clone()),
        manual: None,
    };
    let mut session = Session::from_items(access, vec![row], 0, Mode::default()).unwrap();
    session.choose(&db, false);
    assert!(session.verified_relay(&db, Some(&profile), &track));
    assert_eq!(
        session.request(false).body("play"),
        json!({
            "op":"play", "scope":"a".repeat(32),"key":"b".repeat(24),"track":"c".repeat(24)
        })
    );
    for route in [Route::Cloud, Route::Library] {
        db.music_route = route;
        assert!(!session.verified_relay(&db, Some(&profile), &track));
    }
    db.music_route = Route::Auto;
    let mut cached = track.clone();
    cached.source = Source::Local("fixture".into());
    assert!(!session.verified_relay(&db, Some(&profile), &cached));
    assert!(!session.verified_relay(&db, None, &track));
    profile.relay = false;
    assert!(!session.verified_relay(&db, Some(&profile), &track));
    profile.relay = true;
    profile.account = "f".repeat(32);
    assert!(!session.verified_relay(&db, Some(&profile), &track));
    profile.account = db.nas_account.clone().unwrap();
    session.access.catalog = true;
    assert!(!session.verified_relay(&db, Some(&profile), &track));
    session.access.catalog = false;
    for album in ["", "Live"] {
        session.items[0].song.album = album.into();
        assert!(!session.verified_relay(&db, Some(&profile), &track));
    }
    session.items[0].song.album = "Studio".into();
    session.items[0].song.seconds = 59;
    assert!(!session.verified_relay(&db, Some(&profile), &track));
    session.items[0].song.seconds = 60;
    let mut duplicate = track.clone();
    duplicate.id = "another".into();
    db.tracks.insert(duplicate.id.clone(), duplicate);
    assert!(!session.verified_relay(&db, Some(&profile), &track));
    db.tracks.remove("another");
    assert!(session.verified_relay(&db, Some(&profile), &track));
    session.switch_local(track.id.clone());
    assert!(!session.verified_relay(&db, Some(&profile), &track));
}

#[test]
fn second_selection_keeps_a_large_queue_only_while_all_rows_match() {
    let auth = |identity: &str| {
        Arc::new(DesktopRead {
            origin: "https://example.invalid".into(),
            token: Zeroizing::new("fixture".into()),
            identity: identity.into(),
        })
    };
    let mut access = Access {
        connections: Default::default(),
        catalog: false,
        auth: auth("one"),
        scope: "a".repeat(32),
        key: "b".repeat(24),
    };
    let tracks = vec![json!({"name":"Synthetic","ar":[],"dt":60000}); 3_000];
    let mut open = netease_cloud::CloudOpen {
        key: access.key.clone(),
        snapshot: Snapshot::netease_cloud("Playlist", &tracks, 1).unwrap(),
        songs: Default::default(),
    };
    let mut mapping = Matching {
        slots: vec![None; tracks.len()],
        playable: vec!["local".into()],
    };
    let rows: Vec<_> = (0..tracks.len()).collect();
    let mut keys: Vec<_> = rows.iter().map(|i| format!("{i:024x}")).collect();
    let mut current = Session::new(
        access.clone(),
        &rows,
        0,
        &open,
        &keys,
        &mapping,
        Mode::Ordered,
    )
    .unwrap();
    let last = current.queue.slots.last().unwrap().uid.clone();
    current.queue.ms = 1234;
    assert!(current.reselect(&access, &rows, 2_999, &open, &keys, &mapping));
    assert_eq!(current.queue.ms, 0);
    assert_eq!(current.queue.active().unwrap().uid, last);
    assert!(!current.reselect(&access, &rows[1..], 1, &open, &keys, &mapping));
    access.auth = auth("two");
    assert!(!current.reselect(&access, &rows, 1, &open, &keys, &mapping));
    access.auth = auth("one");
    keys.swap(0, 1);
    assert!(!current.reselect(&access, &rows, 1, &open, &keys, &mapping));
    keys.swap(0, 1);
    mapping.slots[0] = Some(0);
    assert!(!current.reselect(&access, &rows, 1, &open, &keys, &mapping));
    mapping.slots[0] = None;
    open.snapshot.songs[0].title = "Other recording".into();
    assert!(!current.reselect(&access, &rows, 1, &open, &keys, &mapping));
    assert_eq!(current.queue.index, 2_999);
}

#[test]
fn sessions_preserve_occurrences_and_never_replace_the_saved_queue() {
    let mut app = Music::default();
    let local = library::fixture("Library");
    app.index_tracks(vec![local.clone()]);
    app.db.queue.replace(vec![local.id.clone()], 0, 8900, &[]);
    let access = Access {
        connections: Default::default(),
        catalog: false,
        auth: Arc::new(DesktopRead {
            origin: "https://example.invalid".into(),
            token: Zeroizing::new("fixture".into()),
            identity: "fixture".into(),
        }),
        scope: "a".repeat(32),
        key: "b".repeat(24),
    };
    let rows = vec![json!({"name":"Stream","ar":[],"dt":60000}); 3];
    let open = netease_cloud::CloudOpen {
        key: access.key.clone(),
        snapshot: Snapshot::netease_cloud("Playlist", &rows, 1).unwrap(),
        songs: Default::default(),
    };
    let keys = vec!["c".repeat(24); 3];
    let mapping = Matching {
        slots: vec![Some(0), None, None],
        playable: vec![local.id.clone()],
    };
    let mut s = Session::new(access, &[0, 2], 2, &open, &keys, &mapping, Mode::default()).unwrap();
    assert_eq!(s.active_row(&open.key), Some(2));
    s.choose(&app.db, false);
    assert!(matches!(s.track.source, Source::Online));
    assert!(serde_json::to_string(&s.track).is_err());
    s.switch_local(local.id.clone());
    s.choose(&app.db, true);
    assert_eq!(s.track.id, local.id);
    s.queue.select(0);
    s.choose(&app.db, false);
    assert_eq!(s.track.id, local.id);
    s.choose(&app.db, true);
    assert!(matches!(s.track.source, Source::Online));
    app.online = Some(s);
    app.seek(13000);
    assert_eq!(app.active_queue().ms, 13000);
    app.clear_local_page_state();
    assert!(app.online.is_none());
    assert_eq!(app.active_queue().ms, 8900);
    assert_eq!(app.current_track().unwrap().id, local.id);
}
