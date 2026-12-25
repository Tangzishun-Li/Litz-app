//! A queue holds occurrences, not file IDs. Reordering one copy of a song
//! must never change which copy owns the current decoder or playhead.
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashSet},
    path::PathBuf,
};
use uuid::Uuid;

pub(super) const LIMIT: usize = 20_000;
pub(super) const MAX_MS: u64 = 604_800_000;
pub(super) fn hash(s: impl AsRef<[u8]>) -> String {
    hex::encode(Sha256::digest(s.as_ref()))
}
pub(super) fn fresh() -> String {
    Uuid::new_v4().simple().to_string()
}
pub(super) fn fold(s: &str) -> String {
    s.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase()
}
pub(super) fn label(s: &str) -> String {
    s.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .filter(|c| !c.is_control())
        .take(240)
        .collect()
}
pub(super) fn clock(ms: u64) -> String {
    let s = ms / 1000;
    if s >= 3600 {
        format!("{}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60)
    } else {
        format!("{}:{:02}", s / 60, s % 60)
    }
}

#[derive(Clone, Serialize, Deserialize, PartialEq)]
pub(super) enum Source {
    Local(PathBuf),
    /// Display metadata for a transient session only. No URL or auth in the library.
    #[serde(skip)]
    Online,
    Nas {
        account: String,
        song: String,
        cover: String,
        album_art: String,
    },
}

#[derive(Clone, Serialize, Deserialize, PartialEq)]
pub(super) struct Track {
    pub id: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub duration: u64,
    pub source: Source,
}
impl Track {
    pub fn byline(&self) -> String {
        let by = if self.artist.is_empty() {
            "未知歌手"
        } else {
            &self.artist
        };
        if self.album.is_empty() {
            by.into()
        } else {
            format!("{by} · {}", self.album)
        }
    }
    pub fn label(&self) -> &'static str {
        match self.source {
            Source::Online => "网易云在线",
            Source::Local(_) => "本地",
            Source::Nas { .. } => "飞牛",
        }
    }
    pub fn matches(&self, query: &str) -> bool {
        query.is_empty()
            || [&self.title, &self.artist, &self.album]
                .iter()
                .any(|v| fold(v).contains(query))
    }
    pub fn accessible(&self, account: Option<&str>) -> bool {
        match &self.source {
            Source::Online => false,
            Source::Local(_) => true,
            Source::Nas { account: a, .. } => Some(a.as_str()) == account,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "UPPERCASE")]
pub(super) enum Mode {
    #[default]
    Ordered,
    All,
    One,
    Random,
}
impl Mode {
    pub const OPTIONS: [Self; 4] = [Self::Ordered, Self::All, Self::One, Self::Random];
    pub fn label(self) -> &'static str {
        match self {
            Self::Ordered => "顺序播放",
            Self::All => "列表循环",
            Self::One => "单曲循环",
            Self::Random => "随机播放",
        }
    }
}
#[derive(Clone, Serialize, Deserialize, PartialEq)]
pub(super) struct Slot {
    pub uid: String,
    pub track: String,
}
impl Slot {
    fn new(track: String) -> Self {
        Self {
            uid: fresh(),
            track,
        }
    }
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Queue {
    pub slots: Vec<Slot>,
    pub index: usize,
    pub ms: u64,
    pub mode: Mode,
    order: Vec<String>,
}

pub(super) struct Removed {
    slot: Slot,
    index: usize,
    shuffle_index: Option<usize>,
}

impl Queue {
    pub fn active(&self) -> Option<&Slot> {
        self.slots.get(self.index)
    }
    pub fn ids(&self) -> Vec<String> {
        self.slots.iter().map(|x| x.track.clone()).collect()
    }
    pub fn shuffle_indices(&self) -> Vec<usize> {
        if self.mode != Mode::Random {
            return Vec::new();
        }
        let indices = self
            .slots
            .iter()
            .enumerate()
            .map(|(i, x)| (&x.uid, i))
            .collect::<BTreeMap<_, _>>();
        self.order
            .iter()
            .filter_map(|k| indices.get(k).copied())
            .collect()
    }
    pub fn set_mode(&mut self, mode: Mode) {
        if self.mode == mode {
            return;
        }
        self.mode = mode;
        self.order.clear();
        self.fix_order();
    }
    fn fix_order(&mut self) {
        if self.mode != Mode::Random {
            self.order.clear();
            return;
        }
        let mut entries: HashSet<_> = self.slots.iter().map(|s| s.uid.as_str()).collect();
        if entries.len() == self.order.len()
            && self.order.iter().all(|s| entries.remove(s.as_str()))
        {
            return;
        }
        // Keep the selected occurrence first, then use one random permutation until the queue changes.
        self.order = self.slots.iter().map(|s| s.uid.clone()).collect();
        if self.order.is_empty() {
            return;
        }
        self.order.swap(0, self.index);
        for end in (2..self.order.len()).rev() {
            let pick = 1 + (Uuid::new_v4().as_u128() % end as u128) as usize;
            self.order.swap(end, pick);
        }
    }
    pub fn check(&mut self, tracks: &BTreeMap<String, Track>) {
        let current = self.active().map(|e| e.uid.clone());
        let mut seen = HashSet::new();
        self.slots.truncate(LIMIT);
        self.slots.retain(|x| {
            tracks.contains_key(&x.track) && !x.uid.is_empty() && seen.insert(x.uid.clone())
        });
        if let Some(i) = self
            .slots
            .iter()
            .position(|x| Some(&x.uid) == current.as_ref())
        {
            self.index = i;
            self.ms = self.ms.min(MAX_MS);
        } else {
            self.index = 0;
            self.ms = 0;
        }
        self.fix_order();
    }
    pub fn replace(&mut self, ids: Vec<String>, index: usize, ms: u64, shuffle: &[usize]) -> bool {
        if ids.len() > LIMIT || index >= ids.len() {
            return false;
        }
        self.slots = ids.into_iter().map(Slot::new).collect();
        self.index = index;
        self.ms = ms.min(MAX_MS);
        self.order = shuffle
            .iter()
            .filter_map(|&i| self.slots.get(i).map(|s| s.uid.clone()))
            .collect();
        self.fix_order();
        true
    }
    pub fn add(&mut self, track: String, next: bool) -> bool {
        if self.slots.len() >= LIMIT {
            return false;
        }
        let at = if next {
            (self.index + 1).min(self.slots.len())
        } else {
            self.slots.len()
        };
        let entry = Slot::new(track);
        if self.mode == Mode::Random {
            let pos = self.current_step();
            let after = if next {
                (pos + 1).min(self.order.len())
            } else {
                self.order.len()
            };
            self.order.insert(after, entry.uid.clone());
        }
        self.slots.insert(at, entry);
        true
    }
    pub fn select(&mut self, index: usize) -> bool {
        if index >= self.slots.len() {
            return false;
        }
        self.index = index;
        self.ms = 0;
        true
    }
    fn current_step(&self) -> usize {
        self.active()
            .and_then(|x| self.order.iter().position(|uid| uid == &x.uid))
            .unwrap_or(self.index)
    }
    pub fn advance(&mut self, back: bool, automatic: bool) -> bool {
        let count = self.slots.len();
        if count == 0 {
            return false;
        }
        let pos = self.current_step();
        if automatic && self.mode == Mode::Ordered && pos + 1 == count {
            return false;
        }
        let step = if automatic && self.mode == Mode::One {
            pos
        } else if back {
            (pos + count - 1) % count
        } else {
            (pos + 1) % count
        };
        let index = if self.mode == Mode::Random {
            let Some(i) = self
                .slots
                .iter()
                .position(|x| Some(&x.uid) == self.order.get(step))
            else {
                return false;
            };
            i
        } else {
            step
        };
        self.select(index)
    }
    pub fn shift(&mut self, from: usize, to: usize) {
        if from >= self.slots.len() || to >= self.slots.len() || from == to {
            return;
        }
        let active = self.slots[self.index].uid.clone();
        let slot = self.slots.remove(from);
        self.slots.insert(to, slot);
        self.index = self
            .slots
            .iter()
            .position(|x| x.uid == active)
            .unwrap_or_default();
    }
    pub fn remove(&mut self, index: usize) -> Option<Removed> {
        if index >= self.slots.len() {
            return None;
        }
        let slot = self.slots.remove(index);
        let shuffle_index = self.order.iter().position(|k| k == &slot.uid);
        if let Some(at) = shuffle_index {
            self.order.remove(at);
        }
        if index == self.index {
            self.index = self.index.min(self.slots.len().saturating_sub(1));
            self.ms = 0;
        } else if index < self.index {
            self.index -= 1;
        }
        Some(Removed {
            slot,
            index,
            shuffle_index,
        })
    }
    pub fn undo(&mut self, r: Removed) -> bool {
        if self.slots.len() >= LIMIT || self.slots.iter().any(|e| e.uid == r.slot.uid) {
            return false;
        }
        let at = r.index.min(self.slots.len());
        if at <= self.index && !self.slots.is_empty() {
            self.index += 1;
        }
        if self.mode == Mode::Random {
            let pos = r
                .shuffle_index
                .unwrap_or(self.order.len())
                .min(self.order.len());
            self.order.insert(pos, r.slot.uid.clone());
        }
        self.slots.insert(at, r.slot);
        true
    }
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Stats {
    pub last: i64,
    pub played: u64,
    pub count: u32,
    pub lyrics_offset: i64,
    pub lyrics_file: Option<PathBuf>,
    pub picture_file: Option<PathBuf>,
}
#[derive(Clone, Default, Serialize, Deserialize)]
pub(super) struct List {
    pub title: String,
    pub songs: Vec<String>,
    #[serde(default)]
    pub netease: bool,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Library {
    pub tracks: BTreeMap<String, Track>,
    pub sort_ids: Vec<String>,
    pub stats: BTreeMap<String, Stats>,
    pub playlists: BTreeMap<String, List>,
    pub hearts: Vec<String>,
    pub queue: Queue,
    pub volume: f32,
    pub hidden: bool,
    pub nas_art: bool,
    pub skip_history: bool,
    pub music_route: super::online::Route,
    pub music_ipv4: bool,
    pub lyric_size: u8,
    pub nas_account: Option<String>,
    pub heart_entry: Option<String>,
}
impl Default for Library {
    fn default() -> Self {
        Self {
            tracks: Default::default(),
            sort_ids: Vec::new(),
            stats: Default::default(),
            playlists: Default::default(),
            hearts: Vec::new(),
            queue: Default::default(),
            volume: 0.65,
            hidden: false,
            nas_art: true,
            skip_history: false,
            music_route: Default::default(),
            music_ipv4: false,
            lyric_size: 21,
            nas_account: None,
            heart_entry: None,
        }
    }
}
impl Library {
    pub fn repair(&mut self) {
        self.volume = self.volume.clamp(0., 1.);
        self.queue.check(&self.tracks);
        self.hearts.retain(|id| self.tracks.contains_key(id));
        let mut seen = HashSet::new();
        self.sort_ids
            .retain(|id| self.tracks.contains_key(id) && seen.insert(id.clone()));
        for id in self.tracks.keys() {
            if seen.insert(id.clone()) {
                self.sort_ids.push(id.clone());
            }
        }
        for p in self.playlists.values_mut() {
            p.songs.retain(|id| self.tracks.contains_key(id));
        }
        self.stats.retain(|id, _| self.tracks.contains_key(id));
    }
    pub fn current(&self) -> Option<&Track> {
        self.queue.active().and_then(|s| self.tracks.get(&s.track))
    }
    pub fn upsert(&mut self, t: Track) -> bool {
        if let Some(known) = self.tracks.get_mut(&t.id) {
            *known = t;
        } else {
            if self.tracks.len() >= LIMIT {
                return false;
            }
            self.sort_ids.push(t.id.clone());
            self.tracks.insert(t.id.clone(), t);
        }
        true
    }
    pub fn remove(&mut self, id: &str) {
        self.tracks.remove(id);
        self.repair();
    }
    pub fn forget_account(&mut self, account: &str) {
        self.tracks
            .retain(|_, t| !matches!(&t.source,Source::Nas{account:a,..} if account==a));
        self.repair();
        self.nas_account = None;
    }
    pub fn like(&mut self, id: &str) {
        if let Some(i) = self.hearts.iter().position(|v| v == id) {
            self.hearts.remove(i);
        } else if self.tracks.contains_key(id) {
            self.hearts.insert(0, id.to_string());
        }
    }
    pub fn recent(&self, frequent: bool) -> Vec<String> {
        let mut seen: Vec<_> = self.stats.iter().filter(|(_, s)| s.last > 0).collect();
        seen.sort_by_key(|(_, s)| std::cmp::Reverse((if frequent { s.played } else { 0 }, s.last)));
        seen.into_iter().map(|(id, _)| id.clone()).collect()
    }
}

#[cfg(test)]
pub(super) fn fixture(title: &str) -> Track {
    Track {
        id: hash(title),
        title: title.to_string(),
        artist: "乐手".to_string(),
        album: "有声".to_string(),
        duration: 191000,
        source: Source::Local(PathBuf::from("fixture.wav")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn queue_occurrences_are_independent() {
        let mut q = Queue::default();
        assert!(q.replace(
            ["A", "B", "A", "B"].map(str::to_owned).to_vec(),
            2,
            32_111,
            &[]
        ));
        let active = q.active().unwrap().uid.clone();
        q.shift(0, 3);
        assert_eq!(q.index, 1);
        assert_eq!(q.active().unwrap().uid, active);
        let removed = q.remove(0).unwrap();
        assert_eq!(q.index, 0);
        assert!(q.undo(removed));
        assert_eq!(q.ms, 32_111);
        assert_eq!(q.active().unwrap().uid, active);
        q.set_mode(Mode::Random);
        q.add("more".into(), true);
        assert!(q.advance(false, true));
        assert_eq!(q.active().unwrap().track, "more");
        assert!(q.advance(true, false));
        assert_eq!(q.active().unwrap().uid, active);
        assert_eq!(q.shuffle_indices().len(), 5);
    }
    #[test]
    fn modes_end_and_repeat() {
        let mut q = Queue::default();
        q.replace(vec!["A".into(), "B".into()], 1, 1000, &[]);
        assert!(!q.advance(false, true));
        q.set_mode(Mode::All);
        assert!(q.advance(false, true));
        assert_eq!(q.index, 0);
        q.set_mode(Mode::One);
        assert!(q.advance(false, true));
        assert_eq!(q.index, 0);
        assert!(q.advance(false, false));
        assert_eq!(q.index, 1);
    }
    #[test]
    fn removing_nas_does_not_touch_local_variants() {
        let mut l = Library::default();
        l.upsert(fixture("one"));
        let mut remote = fixture("two");
        remote.source = Source::Nas {
            account: "a".into(),
            song: "x".into(),
            cover: String::new(),
            album_art: String::new(),
        };
        l.upsert(remote);
        l.like(&hash("two"));
        l.queue
            .replace(vec![hash("two"), hash("one")], 1, 15_000, &[]);
        l.forget_account("a");
        assert!(l.hearts.is_empty());
        assert_eq!(l.current().unwrap().title, "one");
        assert_eq!(l.queue.ms, 15_000);
    }
}
