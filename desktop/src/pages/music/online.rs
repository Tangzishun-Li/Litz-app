//! A bound playlist is a transient listening session. Never put stream keys,
//! account metadata or its playback position in Library, history or handoff.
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
        let session = self.cloud.access(store).and_then(|access| {
            let open = self.cloud.open.as_ref()?;
            let mapping = open.snapshot.mapping(&self.db);
            Session::new(
                access,
                rows,
                start,
                open,
                &self.cloud.streams,
                &mapping,
                self.db.queue.mode,
            )
        });
        if let Some(session) = session {
            self.online = Some(session);
            self.start_online(false);
        } else {
            self.tell("播放授权已变化，请重新打开歌单");
        }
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
        let Some(s) = &mut self.online else {
            return;
        };
        if self.db.music_route == Route::Library {
            self.cancel_player();
            self.tell("已切换到本机曲库队列");
            return;
        }
        s.retried = force_cloud;
        if force_cloud {
            s.items[s.queue.index].manual = None;
        }
        s.choose(&self.db, force_cloud || self.db.music_route == Route::Cloud);
        let input = s.track.clone();
        let online = matches!(input.source, Source::Online);
        let req = online.then(|| s.request(self.db.music_ipv4));
        let pos = s.queue.ms;
        s.offset = 0;
        self.player = None;
        self.words = Default::default();
        self.started = false;
        self.follow = true;
        self.drag_ms = None;
        self.db.hidden = false;
        let profile = self
            .remote
            .profile
            .clone()
            .filter(|_| matches!(input.source, Source::Nas { .. }));
        let input = if online {
            input
        } else {
            self.decoder_input(input)
        };
        self.player = Some(Player::launch(input, profile, req, pos, self.db.volume));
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
        let Some(result) = p.ended() else {
            return;
        };
        self.player = None;
        match result {
            Err(_)
                if !self.started
                    && !s.retried
                    && self.db.music_route == Route::Auto
                    && !matches!(s.track.source, Source::Online) =>
            {
                self.start_online(true);
                self.tell("曲库录音不可用，正在切换至网易云在线");
            }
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
                "自动模式先用已匹配的曲库录音，缺少音频时尝试在线。仅曲库模式不会新建在线队列。",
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
fn sessions_preserve_occurrences_and_never_replace_the_saved_queue() {
    let mut app = Music::default();
    let local = library::fixture("Library");
    app.index_tracks(vec![local.clone()]);
    app.db.queue.replace(vec![local.id.clone()], 0, 8900, &[]);
    let access = Access {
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
