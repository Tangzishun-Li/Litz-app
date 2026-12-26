//! Account isolation, stable Android identities and offline metadata.
use super::{
    digest,
    runtime::{hex_id, Cache, Cancel},
};
use crate::shared::{Change, Store};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

pub(super) fn scope(a: &str, b: &str, c: &str) -> String {
    digest(format!("{a}\0{b}\0{c}").as_bytes())
}

pub(super) fn article_key(account: &str, id: &str) -> String {
    digest(format!("{account}\0{id}").as_bytes())
}

pub(super) fn local_id(account: &str, url: &str) -> String {
    let key = scope("source", account, url);
    (u64::from_str_radix(&key[..13], 16).expect("sha256") + 1).to_string()
}

#[derive(Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(super) enum Provider {
    #[default]
    Local,
    Fresh,
    Google,
}

impl Provider {
    pub fn label(self) -> &'static str {
        match self {
            Self::Local => "本地订阅",
            Self::Fresh => "FreshRSS",
            Self::Google => "Google Reader",
        }
    }
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct Account {
    pub provider: Provider,
    pub endpoint: String,
    pub user: String,
}

impl Account {
    pub fn local(name: &str) -> Self {
        Self {
            provider: Provider::Local,
            endpoint: "device".to_string(),
            user: name.trim().to_string(),
        }
    }
    pub fn id(&self) -> String {
        let provider = match self.provider {
            Provider::Local => "Local",
            Provider::Fresh => "direct",
            Provider::Google => "Google",
        };
        scope(provider, &self.endpoint, &self.user)
    }
    pub fn secret(&self) -> String {
        format!("feeds.auth.{}", self.id())
    }
    pub fn remote(&self) -> bool {
        self.provider != Provider::Local
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Accounts {
    pub list: Vec<Account>,
    pub current: String,
}
impl Default for Accounts {
    fn default() -> Self {
        let local = Account::local("本地");
        Self {
            current: local.id(),
            list: vec![local],
        }
    }
}

impl Accounts {
    pub fn active(&self) -> Option<&Account> {
        self.list.iter().find(|a| a.id() == self.current)
    }
    pub fn add(&mut self, a: Account) -> Result<(), String> {
        let id = a.id();
        if !self.list.contains(&a) {
            if self.list.len() >= 8 {
                return Err("最多保留 8 个账号，请先移除一项登录".into());
            }
            self.list.push(a);
        }
        self.current = id;
        Ok(())
    }
}

/// Cache bodies and images separately from the main metadata database.
pub(super) fn open_cache(store: &mut Store, account: &str) -> Result<Cache, String> {
    if !hex_id(account, 64) {
        return Err("账号信息无效".into());
    }
    let key = format!("feeds.cache.key.{account}");
    Cache::open(store, store.dir().join("feeds").join(account), &key)
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Source {
    pub id: String,
    pub title: String,
    pub url: String,
    pub group: String,
    pub icon: String,
    pub last: i64,
    pub attempted: i64,
    pub issue: String,
    /// None inherits the account schedule, 0 means manual only.
    pub minutes: Option<u32>,
}

impl Source {
    pub fn local(account: &str, url: &str, title: &str, group: &str) -> Self {
        Self {
            id: local_id(account, url),
            title: title.to_owned(),
            url: url.into(),
            group: group.into(),
            ..Default::default()
        }
    }
    pub fn due_at(&self, default: u32) -> Option<i64> {
        next_check(
            self.last.max(self.attempted),
            self.minutes.unwrap_or(default),
        )
    }
}

pub(super) fn next_check(at: i64, minutes: u32) -> Option<i64> {
    (minutes > 0).then(|| at.saturating_add(60_000 * minutes.clamp(1, 43_200) as i64))
}

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Body {
    pub lines: Vec<String>,
    pub pictures: Vec<(usize, String, String)>,
    pub truncated: bool,
}
impl Body {
    pub fn chars(&self) -> usize {
        self.lines.iter().map(|s| s.chars().count()).sum()
    }
    pub fn summary(&self) -> String {
        self.lines
            .iter()
            .flat_map(|s| s.chars().chain(std::iter::once(' ')))
            .take(220)
            .collect::<String>()
            .trim()
            .to_string()
    }
    pub fn cache(&self, cache: &Cache, cancel: &Cancel) -> Result<String, String> {
        let bytes = serde_json::to_vec(self).map_err(|_| "正文无法保存")?;
        if bytes.len() > 2 << 20 {
            return Err("正文过长".into());
        }
        let hash = digest(&bytes);
        cache.save(&hash, &bytes, cancel)?;
        Ok(hash)
    }
    pub fn load(cache: &Cache, key: &str) -> Result<Self, String> {
        let bytes = cache.read(key, 2 << 20)?;
        if digest(&bytes) != key {
            return Err("缓存内容已变更".into());
        }
        serde_json::from_slice(&bytes).map_err(|_| "保存的文章已损坏".into())
    }
}

#[derive(Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(super) enum Origin {
    /// No local edits, the service can supply the next state.
    #[default]
    Service,
    /// Received from another Litz device. Never submit to third parties.
    Device,
    /// Explicit local action awaiting review before upload.
    Edited,
}

#[derive(Default, Clone, Copy, PartialEq, Eq)]
pub(super) enum Flag {
    #[default]
    Read,
    Star,
}
impl Flag {
    pub fn tag(self) -> &'static str {
        match self {
            Self::Read => "read",
            Self::Star => "starred",
        }
    }
    fn prefix(self) -> &'static str {
        match self {
            Self::Read => "read-",
            Self::Star => "star-",
        }
    }
}

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Entry {
    pub id: String,
    pub key: String,
    pub source: String,
    pub title: String,
    pub author: String,
    pub link: String,
    pub summary: String,
    pub thumbnail: String,
    pub date: i64,
    pub body: String,
    pub full: String,
    pub read: bool,
    pub starred: bool,
    pub read_origin: Origin,
    pub star_origin: Origin,
    pub progress: f32,
}
impl Entry {
    pub fn value(&self, flag: Flag) -> bool {
        match flag {
            Flag::Read => self.read,
            Flag::Star => self.starred,
        }
    }
    pub fn origin(&self, flag: Flag) -> Origin {
        match flag {
            Flag::Read => self.read_origin,
            Flag::Star => self.star_origin,
        }
    }
    pub fn set(&mut self, flag: Flag, value: bool, origin: Origin) {
        match flag {
            Flag::Read => {
                self.read = value;
                self.read_origin = origin;
            }
            Flag::Star => {
                self.starred = value;
                self.star_origin = origin;
            }
        }
    }
    pub fn edited(&self) -> bool {
        self.read_origin == Origin::Edited || self.star_origin == Origin::Edited
    }
    pub fn record(&self, flag: Flag) -> (String, Value) {
        (
            format!("{}{}", flag.prefix(), self.key),
            json!({"version":1,(flag.tag()):self.value(flag)}),
        )
    }
    fn carry(&mut self, old: &Entry) {
        self.progress = old.progress;
        if self.body == old.body && self.link == old.link {
            self.full = old.full.clone();
        }
        for flag in [Flag::Read, Flag::Star] {
            let origin = old.origin(flag);
            if origin != Origin::Service && self.value(flag) != old.value(flag) {
                self.set(flag, old.value(flag), origin);
            }
        }
    }
}

#[derive(Serialize, Deserialize, Clone)]
#[serde(default)]
pub(super) struct Preferences {
    pub font: f32,
    pub spacing: f32,
    pub width: f32,
    pub fit_width: bool,
    pub minutes: u32,
    pub images: bool,
    pub supplement: bool,
    pub mark: bool,
    pub summaries: bool,
}
impl Default for Preferences {
    fn default() -> Self {
        Self {
            font: 19.,
            spacing: 1.55,
            width: 960.,
            fit_width: false,
            minutes: 0,
            images: true,
            supplement: true,
            mark: false,
            summaries: true,
        }
    }
}

#[derive(Serialize, Deserialize, Default)]
#[serde(default)]
pub(super) struct Library {
    pub entries: Vec<Entry>,
    pub sources: Vec<Source>,
    pub prefs: Preferences,
    pub last: String,
    pub refreshed: i64,
    pub attempted: i64,
}

impl Library {
    pub fn state_key(account: &str) -> String {
        format!("feeds.library.{account}")
    }
    pub fn restore(store: &Store, account: &str) -> Result<Self, String> {
        let k = Self::state_key(account);
        if !hex_id(account, 64) {
            return Err("账号信息不完整".into());
        }
        let current = match store.get::<Self>(&k) {
            Some(lib) => lib,
            None if store.get::<Value>(&k).is_some() => {
                return Err("无法读取此账号的原资料，已保留".into())
            }
            None => return Ok(Self::default()),
        };
        if current
            .entries
            .iter()
            .any(|row| row.key != article_key(account, &row.id))
        {
            return Err("此账号的文章归属不一致，已停止加载".into());
        }
        Ok(current)
    }
    pub fn row(&self, key: &str) -> Option<&Entry> {
        self.entries.iter().find(|e| e.key == key)
    }
    pub fn row_mut(&mut self, key: &str) -> Option<&mut Entry> {
        self.entries.iter_mut().find(|e| e.key == key)
    }
    pub fn unread(&self) -> usize {
        self.entries.iter().filter(|e| !e.read).count()
    }
    pub fn accept(&mut self, change: Change) -> bool {
        if change.module != "feeds"
            || change.deleted
            || change.value["version"] != 1
            || change.value.as_object().is_none_or(|v| v.len() != 2)
        {
            return false;
        }
        for flag in [Flag::Read, Flag::Star] {
            if let Some(id) = change.id.strip_prefix(flag.prefix()) {
                let Some(value) = change.value[flag.tag()].as_bool() else {
                    return false;
                };
                let Some(row) = self.row_mut(id) else {
                    return false;
                };
                row.set(flag, value, Origin::Device);
                return true;
            }
        }
        false
    }
    pub fn add_sources(&mut self, sources: Vec<Source>) -> usize {
        let mut seen: BTreeSet<_> = self.sources.iter().map(|s| s.id.clone()).collect();
        let before = self.sources.len();
        for s in sources {
            if self.sources.len() >= 1200 {
                break;
            }
            if seen.insert(s.id.clone()) {
                self.sources.push(s);
            }
        }
        self.sources.len() - before
    }
    pub fn install_directory(&mut self, sources: Vec<Source>) {
        // Remote subscriptions may have been removed: drop the previous
        // account's view of those rows before exposing refreshed results.
        let allowed: BTreeSet<_> = sources.iter().map(|s| s.id.as_str()).collect();
        self.entries.retain(|e| allowed.contains(e.source.as_str()));
        self.sources = sources;
    }
    pub fn merge(&mut self, rows: Vec<Entry>) {
        let mut all: BTreeMap<_, _> = std::mem::take(&mut self.entries)
            .into_iter()
            .map(|e| (e.key.clone(), e))
            .collect();
        for mut row in rows {
            if let Some(old) = all.get(&row.key) {
                if old.source != row.source {
                    continue;
                }
                row.carry(old);
            }
            all.insert(row.key.clone(), row);
        }
        self.entries = all.into_values().collect();
        self.entries
            .sort_by(|a, b| b.date.cmp(&a.date).then(a.key.cmp(&b.key)));
        let mut recent = 0;
        self.entries.retain(|e| {
            if e.starred || e.edited() || e.key == self.last {
                return true;
            }
            recent += 1;
            recent <= 1200
        });
        if self.row(&self.last).is_none() {
            self.last.clear();
        }
    }
    pub fn save(&self, store: &mut Store, account: &str) -> Result<(), String> {
        store.put(&Self::state_key(account), self)?;
        let ids: Vec<_> = self.entries.iter().map(|row| row.key.as_str()).collect();
        store.put("feeds.sync.scope.v1", &account)?;
        store.put("feeds.sync.ids.v1", &ids)?;
        store.summary(
            "feeds",
            "RSS 阅读",
            &format!("{} 篇未读 · {} 个来源", self.unread(), self.sources.len()),
        );
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cache_round_trips_by_account_only() {
        let mut store = Store::memory();
        let a = Account::local("one").id();
        let b = Account::local("two").id();
        let body = Body {
            lines: vec!["合成文章".into()],
            ..Default::default()
        };
        let cache = open_cache(&mut store, &a).unwrap();
        let id = body.cache(&cache, &Cancel::default()).unwrap();
        assert_eq!(
            Body::load(&open_cache(&mut store, &a).unwrap(), &id)
                .unwrap()
                .lines,
            body.lines
        );
        let wrong = open_cache(&mut store, &b).unwrap();
        assert!(Body::load(&wrong, &id).is_err());
        assert!(Body::load(&cache, "../book").is_err());
    }
    #[test]
    fn incoming_read_is_scoped_and_never_submitted_to_service() {
        let a = Account::local("one").id();
        let b = Account::local("two").id();
        let sample = Entry {
            id: "001".into(),
            key: article_key(&a, "001"),
            source: "feed/123".into(),
            ..Default::default()
        };
        let change = |account| Change {
            module: "feeds".into(),
            id: format!("read-{}", article_key(account, "001")),
            modified_ms: 1,
            deleted: false,
            value: json!({"version":1,"read":true}),
        };
        let mut data = Library::default();
        data.merge(vec![sample.clone()]);
        assert!(!data.accept(change(&b)));
        assert!(data.accept(change(&a)));
        data.merge(vec![sample]);
        assert!(data.entries[0].read && !data.entries[0].edited());
        assert_eq!(
            data.entries[0].record(Flag::Read).1,
            json!({"version":1,"read":true})
        );
        data.install_directory(vec![]);
        assert!(data.entries.is_empty());
    }
}
