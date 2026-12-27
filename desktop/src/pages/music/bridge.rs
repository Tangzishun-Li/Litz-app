//! Portable queue and catalog messages. Only descriptive metadata is sent.
//! A matching reference never grants access to a local file or NAS account.
use super::library::{fold, hash, Library, List, Mode, Queue, Source, Track, LIMIT, MAX_MS};
use super::work::Outcome;
use crate::shared::{Change, Store};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

const BAD: &str = "忽略了不符合格式的音乐同步内容";
const PRIVATE: &str = "曲目信息含路径、链接或凭据，仅保存在本机";
const BIG: &str = "音乐列表较大，完整列表已保存在本机，未同步。可以拆成多个歌单";
const MAX_BYTES: usize = 48 * 1024 - 320;
const MAX_INBOX: usize = 512;
const NET_ERROR: &str = "请选择含歌单名和歌曲明细的网易云歌单 JSON";
pub(super) fn netease_title(title: &str) -> bool {
    !title.trim().is_empty() && text(title, 96)
}
fn text(s: &str, n: usize) -> bool {
    let a = s.trim().to_ascii_lowercase();
    s.chars().count() <= n
        && !s.chars().any(char::is_control)
        && !a.contains("://")
        && !a.starts_with(['/', '\\'])
        && !a.starts_with("~/")
        && !a.contains(":\\")
        && !a.contains(":/")
        && !a.contains("\\\\")
        && ![
            "token=",
            "password=",
            "passwd=",
            "secret=",
            "apikey=",
            "api_key=",
            "pass=",
            "key=",
            "music_u=",
            "authorization:",
            "bearer ",
            "cookie:",
        ]
        .iter()
        .any(|needle| a.contains(needle))
}
fn hex(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Song {
    kind: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub seconds: u64,
    #[serde(default, rename = "ref", skip_serializing_if = "String::is_empty")]
    reference: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    provider: String,
}
impl Song {
    pub(super) fn station(
        title: String,
        artist: String,
        album: String,
        seconds: u64,
        provider: String,
    ) -> Option<Self> {
        let song = Self {
            kind: "station".into(),
            title,
            artist,
            album,
            seconds,
            reference: String::new(),
            provider,
        };
        song.valid().then_some(song)
    }
    fn from_local(t: &Track) -> Outcome<Self> {
        let (kind, reference) = match &t.source {
            Source::Online => return Err(PRIVATE),
            Source::Local(_) => ("local", String::new()),
            Source::Nas { song, .. } => ("nas", hash(format!("nas|{song}"))[..32].to_string()),
        };
        let short = |s: &str| s.chars().take(160).collect::<String>();
        if ![&t.title, &t.artist, &t.album].iter().all(|s| text(s, 240)) {
            return Err(PRIVATE);
        }
        let s = Self {
            kind: kind.into(),
            title: short(&t.title),
            artist: short(&t.artist),
            album: short(&t.album),
            seconds: t.duration / 1000,
            reference,
            provider: String::new(),
        };
        if s.valid() {
            Ok(s)
        } else {
            Err(PRIVATE)
        }
    }
    fn valid(&self) -> bool {
        if self.title.trim().is_empty()
            || self.seconds > MAX_MS / 1000
            || ![&self.title, &self.artist, &self.album]
                .iter()
                .all(|s| text(s, 160))
        {
            return false;
        }
        match self.kind.as_str() {
            "local" => self.reference.is_empty() && self.provider.is_empty(),
            "nas" => {
                (self.reference.is_empty() || hex(&self.reference, 32)) && self.provider.is_empty()
            }
            "station" => {
                (self.reference.is_empty() || hex(&self.reference, 24))
                    && self.provider.len() <= 32
                    && self
                        .provider
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
            }
            _ => false,
        }
    }
    fn history_id(&self) -> String {
        let id = hash(
            [
                self.kind.as_str(),
                &self.title,
                &self.artist,
                &self.album,
                &self.seconds.to_string(),
                &self.reference,
                &self.provider,
            ]
            .join("\0"),
        );
        format!("history-{}", &id[..32])
    }
}

fn songs(lib: &Library, keys: &[String]) -> Outcome<Vec<Song>> {
    if keys.len() > LIMIT {
        return Err(BIG);
    }
    let mut size = 0;
    keys.iter()
        .map(|key| {
            let s = Song::from_local(lib.tracks.get(key).ok_or(BAD)?)?;
            size += s.title.len() + s.artist.len() + s.album.len() + s.reference.len() + 58;
            if size > MAX_BYTES {
                return Err(BIG);
            }
            Ok(s)
        })
        .collect()
}
fn publish(store: &mut Store, id: &str, value: Option<Value>) -> Outcome<()> {
    if let Some(v) = value.as_ref() {
        if serde_json::to_vec(v).map_err(|_| BAD)?.len() > MAX_BYTES {
            return Err(BIG);
        }
    }
    store
        .publish("music", id, value)
        .map_err(|_| "音乐变更仍在本机，请在同步设置检查待同步项目")
}
// Portable songs intentionally omit the NAS account. On replacement we cannot
// attribute any old NAS snapshot to the new login, including mixed lists.
pub(super) fn detach_nas(store: &mut Store, lib: &Library, export: &mut BTreeSet<String>) {
    store.forget_snapshots("music", |change| {
        let nas = |song: &Value| song["kind"] == "nas";
        nas(&change.value["song"])
            || change.value["songs"]
                .as_array()
                .is_some_and(|songs| songs.iter().any(nas))
    });
    // A pending save must not publish a shortened list or an empty queue
    // after Library::forget_account removes the old tracks.
    let local = |id: &String| {
        lib.tracks
            .get(id)
            .is_some_and(|t| matches!(t.source, Source::Local(_)))
    };
    export.retain(|id| match id.as_str() {
        "queue" => lib.queue.slots.iter().all(|slot| local(&slot.track)),
        "favorites" => lib.hearts.iter().all(local),
        _ => lib
            .playlists
            .get(id)
            .is_none_or(|p| p.songs.iter().all(local)),
    });
}

pub(super) fn publish_queue(store: &mut Store, lib: &Library) -> Outcome<()> {
    let q = &lib.queue;
    if q.slots.is_empty() {
        return publish(store, "queue", None);
    }
    let mut data = json!({"version":1,"index":q.index,"position":q.ms.min(MAX_MS),"mode":q.mode,"songs":songs(lib,&q.ids())?});
    if q.mode == Mode::Random {
        data["shuffle"] = json!(q.shuffle_indices());
    }
    publish(store, "queue", Some(data))
}
pub(super) fn publish_history(store: &mut Store, track: &Track, when: i64) -> Outcome<()> {
    let song = Song::from_local(track)?;
    publish(
        store,
        &song.history_id(),
        Some(json!({"version":1,"playedAt":when,"song":song})),
    )
}
pub(super) fn publish_playlist(store: &mut Store, lib: &Library, id: &str) -> Outcome<()> {
    let data = match lib.playlists.get(id) {
        Some(p) => {
            if !text(&p.title, 80) {
                return Err(PRIVATE);
            }
            Some(json!({"version":1,"title":p.title,"songs":songs(lib,&p.songs)?}))
        }
        None => None,
    };
    publish(store, id, data)
}
pub(super) fn publish_favorites(store: &mut Store, lib: &Library) -> Outcome<()> {
    publish(
        store,
        "favorites",
        Some(json!({"version":1,"songs":songs(lib,&lib.hearts)?})),
    )
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Snapshot {
    pub title: String,
    pub songs: Vec<Song>,
    pub ms: u64,
    pub index: usize,
    pub mode: Mode,
    shuffle: Vec<usize>,
    pub modified: i64,
    pub played: i64,
}
impl Snapshot {
    pub fn is_netease(&self) -> bool {
        !self.songs.is_empty()
            && self
                .songs
                .iter()
                .all(|s| s.kind == "station" && s.provider == "netease")
    }
    // Import one user-selected export. Paths, IDs, cover URLs and any account
    // details in the source document are deliberately not retained.
    pub fn netease(bytes: &[u8], when: i64) -> Outcome<Self> {
        if bytes.len() > 4 * 1024 * 1024 {
            return Err(NET_ERROR);
        }
        let root: Value = serde_json::from_slice(bytes).map_err(|_| NET_ERROR)?;
        let list = root.get("playlist").unwrap_or(&root);
        let title = list["name"]
            .as_str()
            .filter(|v| v.chars().count() <= 80)
            .ok_or(NET_ERROR)?;
        let entries = list
            .get("tracks")
            .or_else(|| list.get("songs"))
            .and_then(Value::as_array)
            .filter(|items| !items.is_empty())
            .ok_or(NET_ERROR)?;
        Self::netease_cloud(title, entries, when)
    }

    /// Read the validated response slice directly rather than serializing a
    /// second JSON tree for up to 3,000 songs. Cloud lists may be empty.
    pub(super) fn netease_cloud(title: &str, entries: &[Value], when: i64) -> Outcome<Self> {
        if !netease_title(title) || entries.len() > LIMIT {
            return Err(NET_ERROR);
        }
        let mut songs = Vec::with_capacity(entries.len());
        for entry in entries {
            let artist = entry
                .get("ar")
                .or_else(|| entry.get("artists"))
                .and_then(Value::as_array)
                .ok_or(NET_ERROR)?
                .iter()
                .filter_map(|a| a["name"].as_str())
                .collect::<Vec<_>>()
                .join("、");
            let album = entry
                .get("al")
                .or_else(|| entry.get("album"))
                .and_then(|a| a["name"].as_str())
                .unwrap_or_default();
            let seconds = entry
                .get("dt")
                .or_else(|| entry.get("duration"))
                .and_then(Value::as_u64)
                .unwrap_or_default()
                / 1000;
            let s = Song {
                kind: "station".into(),
                title: entry["name"].as_str().ok_or(NET_ERROR)?.into(),
                artist,
                album: album.into(),
                seconds,
                reference: String::new(),
                provider: "netease".into(),
            };
            if !s.valid() {
                return Err(NET_ERROR);
            }
            songs.push(s);
        }
        Ok(Self {
            title: title.into(),
            songs,
            ms: 0,
            index: 0,
            mode: Mode::Ordered,
            modified: when,
            played: 0,
            shuffle: Vec::new(),
        })
    }
    pub fn mapping(&self, lib: &Library) -> Matching {
        if self.songs.is_empty() || lib.tracks.is_empty() {
            return Matching {
                slots: vec![None; self.songs.len()],
                playable: Vec::new(),
            };
        }
        Catalog::new(lib).resolve(self)
    }
    pub fn queue(&self, m: &Matching) -> Option<Queue> {
        if self.index >= m.slots.len() || m.playable.is_empty() {
            return None;
        }
        let src = (self.index..m.slots.len())
            .chain(0..self.index)
            .find(|&i| m.slots[i].is_some())?;
        let dest = m.slots[src]?;
        let ms = if src == self.index {
            self.ms.min(MAX_MS)
        } else {
            0
        };
        let shuffle = self
            .shuffle
            .iter()
            .filter_map(|&i| m.slots.get(i).and_then(|x| *x))
            .collect::<Vec<_>>();
        let mut q = Queue::default();
        q.set_mode(self.mode);
        q.replace(m.playable.clone(), dest, ms, &shuffle)
            .then_some(q)
    }
}
pub(super) struct Matching {
    pub slots: Vec<Option<usize>>,
    pub playable: Vec<String>,
}
impl Matching {
    pub fn missing(&self) -> usize {
        self.slots.len() - self.playable.len()
    }
}

struct Catalog<'a> {
    titles: HashMap<(String, String), Vec<&'a Track>>,
}
impl<'a> Catalog<'a> {
    fn new(lib: &'a Library) -> Self {
        let mut titles: HashMap<_, Vec<_>> = HashMap::new();
        for t in lib
            .tracks
            .values()
            .filter(|t| t.accessible(lib.nas_account.as_deref()))
        {
            titles
                .entry((fold(&t.title), fold(&t.artist)))
                .or_default()
                .push(t);
        }
        Self { titles }
    }
    fn unique(&self, s: &Song) -> Option<String> {
        if s.artist.trim().is_empty() || s.seconds == 0 {
            return None;
        }
        let matches = self.titles.get(&(fold(&s.title), fold(&s.artist)))?;
        let album = fold(&s.album);
        let mut choices = matches.iter().filter(|t| {
            let secs = t.duration / 1000;
            secs > 0 && secs.abs_diff(s.seconds) <= 4.max(s.seconds / 50) && fold(&t.album) == album
        });
        let mut chosen = None;
        let mut other = None;
        let mut ambiguous = false;
        for t in &mut choices {
            let preferred = match &t.source {
                Source::Online => false,
                Source::Local(_) => s.kind == "local",
                Source::Nas { song, .. } => {
                    s.kind == "nas"
                        && !s.reference.is_empty()
                        && hash(format!("nas|{song}"))[..32] == s.reference
                }
            };
            if preferred {
                if chosen.is_some() {
                    return None;
                }
                chosen = Some(t.id.clone());
            } else {
                // A NAS ID from another library is never enough to select a recording.
                if s.kind == "nas"
                    && !s.reference.is_empty()
                    && matches!(t.source, Source::Nas { .. })
                {
                    continue;
                }
                if other.is_some() {
                    ambiguous = true;
                }
                other = Some(t.id.clone());
            }
        }
        chosen.or(if ambiguous { None } else { other })
    }
    fn resolve(&self, snapshot: &Snapshot) -> Matching {
        let mut playable = Vec::new();
        let slots = snapshot
            .songs
            .iter()
            .map(|s| {
                self.unique(s).map(|id| {
                    playable.push(id);
                    playable.len() - 1
                })
            })
            .collect();
        Matching { slots, playable }
    }
}

fn read_change(c: &Change) -> Outcome<Snapshot> {
    let v = &c.value;
    let fields = v.as_object().ok_or(BAD)?;
    if c.module != "music"
        || c.modified_ms <= 0
        || v["version"] != 1
        || serde_json::to_vec(v).map_err(|_| BAD)?.len() > 48 * 1024 - 28
    {
        return Err(BAD);
    }
    let mut snap = Snapshot {
        title: String::new(),
        songs: Vec::new(),
        ms: 0,
        index: 0,
        mode: Mode::Ordered,
        shuffle: Vec::new(),
        modified: c.modified_ms,
        played: 0,
    };
    let keys = &mut vec!["version"];
    if c.id.strip_prefix("history-").is_some_and(|r| hex(r, 32)) {
        let s: Song = serde_json::from_value(v["song"].clone()).map_err(|_| BAD)?;
        if !s.valid() || c.id != s.history_id() {
            return Err(BAD);
        }
        snap.title = s.title.clone();
        snap.played = v["playedAt"].as_i64().filter(|t| *t > 0).ok_or(BAD)?;
        snap.songs.push(s);
        keys.extend(["playedAt", "song"]);
    } else {
        keys.push("songs");
        snap.songs = serde_json::from_value(v["songs"].clone()).map_err(|_| BAD)?;
        if snap.songs.len() > LIMIT || !snap.songs.iter().all(Song::valid) {
            return Err(BAD);
        }
        if c.id == "queue" {
            keys.extend(["mode", "position", "index", "shuffle"]);
            snap.mode = serde_json::from_value(v["mode"].clone()).map_err(|_| BAD)?;
            snap.index = v["index"]
                .as_u64()
                .filter(|&i| i < snap.songs.len() as u64)
                .ok_or(BAD)? as usize;
            snap.ms = v["position"].as_u64().filter(|t| *t <= MAX_MS).ok_or(BAD)?;
            if let Some(s) = v.get("shuffle") {
                snap.shuffle = serde_json::from_value(s.clone()).map_err(|_| BAD)?;
                if snap.mode != Mode::Random
                    || snap.shuffle.len() != snap.songs.len()
                    || snap.shuffle.iter().any(|&i| i >= snap.songs.len())
                    || snap.shuffle.iter().collect::<HashSet<_>>().len() != snap.songs.len()
                {
                    return Err(BAD);
                }
            }
            snap.title = "在另一台设备上听".to_string();
        } else if c.id == "favorites" {
            snap.title = "本机收藏".into();
        } else if c.id.strip_prefix("playlist-").is_some_and(|r| hex(r, 32)) {
            keys.push("title");
            snap.title = v["title"]
                .as_str()
                .filter(|s| text(s, 80) && !s.trim().is_empty())
                .ok_or(BAD)?
                .to_owned();
        } else {
            return Err(BAD);
        }
    }
    if fields.keys().any(|k| !keys.contains(&k.as_str())) {
        return Err(BAD);
    }
    Ok(snap)
}

#[derive(Default, Serialize, Deserialize)]
pub(super) struct Inbox {
    pub pending: BTreeMap<String, Snapshot>,
}

impl Inbox {
    pub fn apply(
        &mut self,
        lib: &mut Library,
        changes: Vec<Change>,
    ) -> (bool, Option<&'static str>) {
        if changes.is_empty() {
            return (false, None);
        }
        let index = Catalog::new(lib);
        let mut valid = Vec::new();
        let mut warning = None;
        for c in changes {
            if c.module != "music" {
                continue;
            }
            if c.deleted {
                // A queue tombstone should not stop music on another device.
                self.pending.remove(&c.id);
                valid.push((c.id, None, None));
                continue;
            }
            match read_change(&c) {
                Ok(snapshot) => {
                    let resolved = index.resolve(&snapshot);
                    valid.push((c.id, Some(snapshot), Some(resolved)));
                }
                Err(e) => warning = Some(e),
            }
        }
        drop(index);
        let changed = !valid.is_empty();
        for (id, record, matched) in valid {
            match (record, matched) {
                (Some(s), Some(m)) if id == "queue" || m.missing() > 0 => {
                    if self.pending.len() >= MAX_INBOX && !self.pending.contains_key(&id) {
                        if let Some(old) = self
                            .pending
                            .iter()
                            .filter(|(_, p)| p.played > 0)
                            .min_by_key(|(_, p)| p.played)
                            .map(|(k, _)| k.clone())
                        {
                            self.pending.remove(&old);
                        } else {
                            warning = Some("待匹配曲目较多，请先整理跨设备列表");
                            continue;
                        }
                    }
                    self.pending.insert(id, s);
                }
                (Some(s), Some(m)) => {
                    self.pending.remove(&id);
                    if id == "favorites" {
                        lib.hearts = m.playable;
                    } else if id.starts_with("playlist-") {
                        lib.playlists.insert(
                            id,
                            List {
                                netease: s.is_netease(),
                                title: s.title,
                                songs: m.playable,
                            },
                        );
                    } else if let Some(t) = m.playable.first() {
                        let stat = lib.stats.entry(t.clone()).or_default();
                        stat.last = stat.last.max(s.played);
                    }
                }
                _ => {
                    if id.starts_with("playlist-") {
                        lib.playlists.remove(&id);
                    } else if id == "favorites" {
                        lib.hearts.clear();
                    }
                }
            }
        }
        (changed, warning)
    }
    pub fn rematch(&mut self, lib: &mut Library) {
        if self.pending.is_empty() {
            return;
        }
        let index = Catalog::new(lib);
        let mut ready = Vec::new();
        for (id, s) in self.pending.iter().filter(|(k, _)| k.as_str() != "queue") {
            let m = index.resolve(s);
            if m.missing() == 0 {
                ready.push((id.clone(), m));
            }
        }
        drop(index);
        for (id, m) in ready {
            let Some(s) = self.pending.remove(&id) else {
                continue;
            };
            if id == "favorites" {
                lib.hearts = m.playable;
            } else if id.starts_with("playlist-") {
                lib.playlists.insert(
                    id,
                    List {
                        netease: s.is_netease(),
                        title: s.title,
                        songs: m.playable,
                    },
                );
            } else if let Some(key) = m.playable.first() {
                let stat = lib.stats.entry(key.clone()).or_default();
                stat.last = stat.last.max(s.played);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn exported_playlist_only_carries_recording_fields() {
        let input=serde_json::json!({"playlist":{"name":"我喜欢的音乐","owner":"unneeded","tracks":[{"name":"暖风","ar":[{"name":"乐手"}],"al":{"name":"有声","picUrl":"unneeded"},"dt":191000}]}}).to_string();
        let snapshot = super::Snapshot::netease(input.as_bytes(), 1).unwrap();
        let mut db = super::Library::default();
        db.upsert(super::super::library::fixture("暖风"));
        assert_eq!(snapshot.mapping(&db).playable.len(), 1);
        assert!(!serde_json::to_string(&snapshot)
            .unwrap()
            .contains("unneeded"));
        assert!(super::Snapshot::netease(
            input.replace("暖风", "https://invalid.example/").as_bytes(),
            1
        )
        .is_err());
    }
    use super::super::library::fixture;
    use super::*;
    fn row(key: &str, value: Value) -> Change {
        Change {
            module: "music".into(),
            id: key.into(),
            modified_ms: 1,
            deleted: false,
            value,
        }
    }
    #[test]
    fn handoff_omits_paths_and_requires_unique_recordings() {
        let mut l = Library::default();
        let t = fixture("演奏曲");
        let s = Song::from_local(&t).unwrap();
        let mut duplicate = t.clone();
        duplicate.id = "different".into();
        l.upsert(t.clone());
        let data = json!({"version":1,"mode":"RANDOM","index":1,"position":3500,"songs":[s,s],"shuffle":[1,0]});
        assert!(!data.to_string().contains("fixture"));
        let item = read_change(&row("queue", data)).unwrap();
        let mapped = item.mapping(&l);
        assert_eq!(mapped.missing(), 0);
        let q = item.queue(&mapped).unwrap();
        assert_eq!(q.index, 1);
        assert_eq!(q.ms, 3500);
        assert_eq!(q.shuffle_indices(), vec![1, 0]);
        l.upsert(duplicate);
        assert_eq!(item.mapping(&l).missing(), 2);
        let mut unsafe_title = t;
        unsafe_title.title = "https://example.invalid/song".into();
        assert_eq!(Song::from_local(&unsafe_title).err(), Some(PRIVATE));
    }
    #[test]
    fn received_queue_never_interferes_with_current_playback() {
        let mut l = Library::default();
        let t = fixture("新曲");
        l.upsert(t.clone());
        l.queue.replace(vec![t.id.clone()], 0, 900, &[]);
        let mut i = Inbox::default();
        let c = row(
            "queue",
            json!({"version":1,"mode":"ORDERED","index":0,"position":4000,"songs":[Song::from_local(&t).unwrap()]}),
        );
        i.apply(&mut l, vec![c]);
        assert_eq!(l.queue.ms, 900);
        assert_eq!(i.pending["queue"].ms, 4000);
        let mut altered = json!({"version":1,"mode":"ORDERED","position":4,"index":0,"songs":[]});
        assert!(read_change(&row("queue", altered.clone())).is_err());
        altered["songs"] = json!([Song::from_local(&t).unwrap()]);
        altered["path"] = json!("fixture.wav");
        assert!(read_change(&row("queue", altered)).is_err());
    }
    #[test]
    fn history_and_favorites_wait_for_local_references() {
        let mut l = Library::default();
        let t = fixture("我的歌");
        let s = Song::from_local(&t).unwrap();
        let a = row(
            &s.history_id(),
            json!({"version":1,"song":s,"playedAt":14800}),
        );
        let b = row("favorites", json!({"version":1,"songs":[s]}));
        let mut i = Inbox::default();
        i.apply(&mut l, vec![a, b]);
        assert_eq!(i.pending.len(), 2);
        l.upsert(t.clone());
        i.rematch(&mut l);
        assert!(i.pending.is_empty());
        assert_eq!(l.hearts, vec![t.id.clone()]);
        assert_eq!(l.stats[&t.id].last, 14800);
    }
    #[test]
    fn pending_payload_is_valid_and_has_no_false_play() {
        let mut store = Store::memory();
        let mut library = Library::default();
        let t = fixture("春潮");
        library.upsert(t.clone());
        library.queue.replace(vec![t.id.clone()], 0, 3456, &[]);
        publish_queue(&mut store, &library).unwrap();
        publish_history(&mut store, &t, 3500).unwrap();
        let changes = store.pending();
        assert_eq!(changes.len(), 2);
        assert!(changes.iter().all(|c| read_change(c).is_ok()));
    }
}
