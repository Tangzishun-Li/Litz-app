use chrono::{DateTime, Datelike, Local, NaiveDate};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet, HashMap};

pub(super) const MAX_ROWS: usize = 10_000;
pub(super) const MAX_BYTES: usize = 8 * 1024 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
pub(super) enum Origin {
    Github,
    Bili,
    Red,
}

impl Origin {
    pub fn label(self) -> &'static str {
        match self {
            Self::Github => "GitHub",
            Self::Bili => "B 站",
            Self::Red => "小红书",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct Release {
    pub tag: String,
    pub label: String,
    pub day: Option<NaiveDate>,
    pub unseen: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub(super) struct Item {
    pub key: String,
    pub origin: Origin,
    pub title: String,
    pub url: String,
    pub imported: i64,
    pub saved: Option<NaiveDate>,
    pub by: String,
    pub caption: String,
    pub words: Vec<String>,
    pub folders: BTreeSet<String>,
    pub language: String,
    pub stars: Option<u64>,
    pub license: String,
    pub published: Option<NaiveDate>,
    pub updated: Option<NaiveDate>,
    pub external: Option<u64>,
    pub missing: bool,
    pub note: String,
    pub topics: BTreeSet<String>,
    pub watch: bool,
    pub release: Option<Release>,
    pub custom: String,
}

impl Item {
    pub fn link(origin: Origin, key: String, title: String, url: String, imported: i64) -> Self {
        Self {
            origin,
            key,
            title,
            url,
            imported,
            by: String::new(),
            caption: String::new(),
            words: vec![],
            folders: BTreeSet::new(),
            language: String::new(),
            license: String::new(),
            stars: None,
            saved: None,
            published: None,
            updated: None,
            external: None,
            missing: false,
            note: String::new(),
            topics: BTreeSet::new(),
            watch: false,
            release: None,
            custom: String::new(),
        }
    }

    pub fn name(&self) -> &str {
        if self.custom.is_empty() {
            &self.title
        } else {
            &self.custom
        }
    }

    pub fn placeholder(&self) -> bool {
        self.title.is_empty()
            || self.title == self.url
            || self.title.starts_with("小红书笔记 · ")
            || self.title.starts_with("B 站分享 · ")
            || self.key.strip_prefix("b:") == Some(self.title.as_str())
    }

    pub fn matches(&self, needle: &str, theme: &str) -> bool {
        needle.is_empty()
            || [
                self.title.as_str(),
                &self.custom,
                &self.by,
                &self.caption,
                &self.note,
                &self.language,
                &self.license,
                &self.key,
                self.origin.label(),
                theme,
            ]
            .into_iter()
            .chain(
                self.words
                    .iter()
                    .chain(&self.folders)
                    .chain(&self.topics)
                    .map(String::as_str),
            )
            .any(|part| part.to_lowercase().contains(needle))
    }

    pub fn stamp(&self, by_import: bool) -> Option<NaiveDate> {
        if by_import {
            from_ms(self.imported)
        } else {
            self.saved
        }
    }

    pub fn fresh(&self) -> bool {
        self.watch && self.release.as_ref().is_some_and(|e| e.unseen)
    }

    fn identity(&self) -> Option<(Origin, u64)> {
        self.external.map(|id| (self.origin, id))
    }
    fn conflicts(&self, other: &Self) -> bool {
        self.external.is_some() && other.external.is_some() && self.identity() != other.identity()
    }

    fn refresh(&mut self, newer: Self) {
        let prefer_new = if self.origin == Origin::Bili
            && self.key.starts_with("b:BV") != newer.key.starts_with("b:BV")
        {
            newer.key.starts_with("b:BV")
        } else {
            newer.external.is_some() || self.external.is_none()
        };
        let other = if prefer_new {
            std::mem::replace(self, newer)
        } else {
            newer
        };
        if prefer_new {
            self.note = other.note.clone();
            self.custom = other.custom.clone();
            self.topics = other.topics.clone();
            self.watch = other.watch;
            self.release = other.release.clone();
        }
        if (self.placeholder() || (self.missing && self.origin == Origin::Bili))
            && !other.placeholder()
        {
            self.title = other.title;
        }
        if self.by.is_empty() {
            self.by = other.by;
        }
        if self.caption.is_empty() {
            self.caption = other.caption;
        }
        if self.words.is_empty() {
            self.words = other.words;
        }
        if self.language.is_empty() {
            self.language = other.language;
        }
        if self.license.is_empty() {
            self.license = other.license;
        }
        self.stars = self.stars.or(other.stars);
        self.saved = self.saved.into_iter().chain(other.saved).min();
        self.imported = self.imported.min(other.imported);
        self.folders.extend(other.folders);
        self.external = self.external.or(other.external);
        self.published = self.published.or(other.published);
        self.updated = self.updated.or(other.updated);
    }
}

/// Match by platform ID before the path. A reused slug must never inherit another project's notes.
#[derive(Default)]
pub(super) struct Index {
    ids: HashMap<(Origin, u64), String>,
}

pub(super) type Rows = BTreeMap<String, Item>;

impl Index {
    pub fn of(rows: &Rows) -> Self {
        Self {
            ids: rows
                .values()
                .filter_map(|item| Some((item.identity()?, item.key.clone())))
                .collect(),
        }
    }

    pub fn find<'a>(&self, rows: &'a Rows, item: &Item) -> Option<&'a Item> {
        item.identity()
            .and_then(|id| rows.get(self.ids.get(&id)?))
            .or_else(|| rows.get(&item.key).filter(|stored| !stored.conflicts(item)))
    }

    pub fn merge(&mut self, rows: &mut Rows, item: Item) {
        if rows
            .get(&item.key)
            .is_some_and(|owner| owner.conflicts(&item))
        {
            let mut old = rows.remove(&item.key).expect("occupied above");
            old.missing = true;
            old.key = format!("past:{:?}/{}", old.origin, old.external.unwrap_or_default());
            self.insert(rows, old);
        }
        let Some(key) = self.find(rows, &item).map(|row| row.key.clone()) else {
            self.insert(rows, item);
            return;
        };
        let mut prior = rows.remove(&key).expect("index resolved a row");
        prior.refresh(item);
        if let Some(alias) = rows.remove(&prior.key) {
            // An export can resolve a previously separate BV / av pair.
            if !alias.note.is_empty() && alias.note != prior.note {
                if !prior.note.is_empty() {
                    prior.note.push('\n');
                }
                prior.note.push_str(&alias.note);
            }
            if prior.custom.is_empty() {
                prior.custom = alias.custom.clone();
            }
            prior.topics.extend(alias.topics.clone());
            prior.watch |= alias.watch;
            prior.release = prior.release.or_else(|| alias.release.clone());
            prior.refresh(alias);
        }
        self.insert(rows, prior);
    }

    fn insert(&mut self, rows: &mut Rows, item: Item) {
        if let Some(id) = item.identity() {
            self.ids.insert(id, item.key.clone());
        }
        rows.insert(item.key.clone(), item);
    }
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub(super) struct Report {
    pub when: i64,
    pub pages: usize,
    pub total: usize,
    pub skipped: usize,
    pub gap: String,
    pub last_full: Option<i64>,
}

impl Report {
    pub fn partial(&self) -> bool {
        self.skipped > 0 || !self.gap.is_empty()
    }
}

#[derive(Clone, Default, Serialize, Deserialize)]
pub(super) struct Space {
    pub rows: Rows,
    pub reports: BTreeMap<String, Report>,
    pub analysis_off: bool,
    pub hidden: BTreeSet<String>,
    pub checked: Option<i64>,
    pub update_info: String,
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Atlas {
    pub spaces: BTreeMap<String, Space>,
    pub current: String,
}

impl Default for Atlas {
    fn default() -> Self {
        Self {
            spaces: BTreeMap::from([(String::new(), Space::default())]),
            current: String::new(),
        }
    }
}

impl Atlas {
    pub fn active(&self) -> &Space {
        &self.spaces[&self.current]
    }
    pub fn edit(&mut self) -> &mut Space {
        self.spaces.entry(self.current.clone()).or_default()
    }
    pub fn validate(&self) -> Result<(), String> {
        if !self.spaces.contains_key(&self.current) {
            return Err("当前收藏空间缺失，旧档保留".into());
        }
        for space in self.spaces.values() {
            if space.rows.len() > MAX_ROWS {
                return Err("每个空间最多一万条。请减少本次选择".into());
            }
            if space.rows.values().filter(|item| item.watch).count() > 12 {
                return Err("最多跟踪 12 个项目，请先关闭一个项目的跟踪".into());
            }
        }
        Ok(())
    }
}

#[derive(Clone, Default)]
pub(super) struct Batch {
    pub label: String,
    pub user: Option<String>,
    pub rows: Rows,
    pub report: Report,
}

impl Batch {
    pub fn target<'a>(&self, atlas: &'a Atlas) -> Option<&'a Space> {
        match &self.user {
            Some(user) if atlas.spaces.contains_key(user) => atlas.spaces.get(user),
            Some(_) if !atlas.current.is_empty() => None,
            _ => Some(atlas.active()),
        }
    }

    pub fn apply(&self, next: &mut Atlas, selected: &BTreeSet<String>) {
        if let Some(user) = &self.user {
            if next.current.is_empty() && !next.spaces.contains_key(user) {
                let space = next.spaces.remove("").unwrap_or_default();
                next.spaces.insert(user.clone(), space);
            }
            next.current = user.clone();
        }
        let space = next.edit();
        let mut index = Index::of(&space.rows);
        let mut receipt = self.report.clone();
        for key in selected {
            if let Some(item) = self.rows.get(key) {
                index.merge(&mut space.rows, item.clone());
            }
        }
        if selected.len() < self.rows.len() {
            receipt.gap.push_str(&format!(
                " 已选 {} / {} 条",
                selected.len(),
                self.rows.len()
            ));
        }
        if self.user.is_some() && !receipt.partial() {
            let present = Index::of(&self.rows);
            for item in space.rows.values_mut().filter(|item| starred(item)) {
                if present.find(&self.rows, item).is_none() {
                    item.missing = true;
                }
            }
        }
        receipt.last_full = if receipt.partial() {
            space.reports.get(&self.label).and_then(|r| r.last_full)
        } else {
            Some(receipt.when)
        };
        space.reports.insert(self.label.clone(), receipt);
    }
}

pub(super) fn starred(item: &Item) -> bool {
    item.origin == Origin::Github && item.folders.contains("GitHub Stars")
}

pub(super) fn from_ms(time: i64) -> Option<NaiveDate> {
    DateTime::from_timestamp_millis(time).map(|t| t.with_timezone(&Local).date_naive())
}

pub(super) fn date(value: &str) -> Option<NaiveDate> {
    let value = value.trim();
    let d = if let Ok(n) = value.parse::<i64>() {
        from_ms(match value.len() {
            9 | 10 => n.checked_mul(1000)?,
            13 => n,
            _ => return None,
        })?
    } else if let Ok(t) = DateTime::parse_from_rfc3339(value) {
        t.with_timezone(&Local).date_naive()
    } else {
        NaiveDate::parse_from_str(&value.get(..10)?.replace('/', "-"), "%Y-%m-%d").ok()?
    };
    (2000..=2100).contains(&d.year()).then_some(d)
}

pub(super) fn day(d: Option<NaiveDate>) -> String {
    d.map(|d| d.to_string())
        .unwrap_or_else(|| "日期未知".into())
}

pub(super) fn limit(s: &str, n: usize) -> String {
    s.trim().chars().take(n).collect()
}
