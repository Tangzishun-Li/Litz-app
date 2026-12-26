use super::content::{digest, Document};
use super::runtime::hex_id;
use crate::shared::{Change, Store};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, Default, Deserialize, Serialize, PartialEq)]
#[serde(default)]
pub(super) struct Position {
    pub page: usize,
    pub section: String,
    pub percent: u8,
    pub finished: bool,
    pub ratio: f32,
    /// Paragraph and byte within its original UTF-8 text. Local to desktop reflow.
    pub anchor: Option<(usize, usize)>,
    pub at: i64,
    // Imported Android progress has no desktop pixels.
    pub external: bool,
}

impl Position {
    pub fn at_page(id: &str, kind: &str, d: &Document, page: usize, ratio: f32, at: i64) -> Self {
        let page = page.min(d.chapters.len().saturating_sub(1));
        let ratio = ratio.clamp(0., 1.);
        let percent =
            (((page as f32 + ratio) * 100. / d.chapters.len().max(1) as f32) as u8).min(99);
        Position {
            page,
            section: section(id, kind, d, page),
            percent,
            finished: false,
            ratio,
            anchor: None,
            at,
            external: false,
        }
    }
    pub fn resolve(&self, id: &str, kind: &str, d: &Document) -> (usize, f32) {
        let n = d.chapters.len().max(1);
        if self.finished {
            return (n - 1, 1.);
        }
        if !self.external && self.page < n {
            return (self.page, self.ratio.clamp(0., 1.));
        }
        let whole = (self.percent.min(100) as f32 / 100.) * n as f32;
        let near = (whole.floor() as usize).min(n - 1);
        let page = if self.page < n
            && !self.section.is_empty()
            && section(id, kind, d, self.page) == self.section
        {
            self.page
        } else {
            near
        };
        (page, (whole - page as f32).clamp(0., 1.))
    }
}

pub(super) fn safe_section(s: &str) -> bool {
    s.len() <= 1024
        && !s.contains(['\\', ':', '?', '#'])
        && !s.chars().any(char::is_control)
        && !s.starts_with('/')
        && !s.split('/').any(|x| matches!(x, "." | ".."))
}

fn section(id: &str, kind: &str, d: &Document, page: usize) -> String {
    let Some(leaf) = d.chapters.get(page) else {
        return String::new();
    };
    match kind {
        "TXT" => format!(
            "txt-{}",
            &digest(format!("{}|{}|{}|{}", id, d.chapters.len(), page, leaf.title).as_bytes())
                [..32]
        ),
        "EPUB" | "CBZ" | "PDF" if safe_section(&leaf.key) => leaf.key.clone(),
        _ => String::new(),
    }
}

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Bookmark {
    pub position: Position,
    pub title: String,
    pub note: String,
    pub excerpt: String,
    pub color: u8,
}

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Book {
    pub id: String,
    pub hash: String,
    pub ext: String,
    pub title: String,
    pub author: String,
    pub kind: String,
    pub group: String,
    pub extra: super::shelf_ui::Details,
    pub favorite: bool,
    pub pinned: bool,
    pub archived: bool,
    pub hidden: bool,
    pub cover: String,
    #[serde(skip_serializing_if = "super::journal::Activity::empty")]
    pub activity: super::journal::Activity,
    #[serde(skip_serializing_if = "super::reader::illustrated::Options::plain")]
    pub illustrated: super::reader::illustrated::Options,
    #[serde(skip_serializing_if = "super::text::Profile::plain")]
    pub text: super::text::Profile,
    #[serde(skip_serializing_if = "super::reader::chapters::Options::plain")]
    pub chapter_tools: super::reader::chapters::Options,
    pub added: i64,
    pub seconds: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub layout: Option<Style>,
    pub position: Position,
    pub marks: Vec<Bookmark>,
    pub web: Option<super::catalog::Serial>,
    pub track: super::serial::Tracking,
    #[serde(skip_serializing_if = "super::editions::History::empty")]
    pub editions: super::editions::History,
}

impl Book {
    pub fn has_file(&self) -> bool {
        hex_id(&self.hash, 64) && hex_id(&self.id, 32) && self.hash.starts_with(&self.id)
    }
    pub fn local(&self) -> bool {
        self.web.is_some() || !self.hash.is_empty()
    }
    pub fn syncable(&self) -> bool {
        !self.hidden
            && !self.archived
            && self.web.is_none()
            && hex_id(&self.id, 32)
            && !self.title.trim().is_empty()
            && [&self.title, &self.author].iter().all(|s| {
                let text = s.trim().to_ascii_lowercase();
                !text.contains("://")
                    && !text.contains('\\')
                    && !text.starts_with('/')
                    && !["token=", "auth=", "password=", "cookie=", "signature="]
                        .iter()
                        .any(|key| text.contains(key))
            })
    }
    pub fn summary(&self) -> String {
        if self.position.finished {
            return "已读完".into();
        }
        if !self.local() {
            return "待导入原书".into();
        }
        if self.position.at <= 0 {
            return "未读".into();
        }
        format!(
            "读到第 {} 节 · {}%",
            self.position.page + 1,
            self.position.percent
        )
    }
    fn sync_value(&self) -> serde_json::Value {
        json!({"version":1,"title":self.title,"author":self.author,"kind":self.kind,"favorite":self.favorite})
    }
    fn sync_position(&self) -> serde_json::Value {
        let p = &self.position;
        json!({"version":1,"page":p.page,"section":p.section,"offset":0,"percent":p.percent,"finished":p.finished})
    }
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Preferences {
    // Keep the original preference keys at their existing level in books.state.v1.
    #[serde(flatten)]
    pub common: Style,
    pub formats: BTreeMap<String, Style>,
    pub presets: BTreeMap<String, Style>,
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Debug)]
#[serde(default)]
pub(super) struct Style {
    pub font: f32,
    pub leading: f32,
    pub width: f32,
    pub paper: u8,
    pub keys: bool,
    pub auto_turn: u64,
    pub indent: bool,
    pub mode: u8,
    pub margin: f32,
    pub paragraph: f32,
    pub tracking: f32,
    pub justify: bool,
    pub wheel: bool,
    pub independent: bool,
    pub right: f32,
    pub above: f32,
    pub below: f32,
    pub title_size: f32,
    pub title_gap: f32,
    pub header: u8,
    pub page_number: bool,
    pub clock: bool,
    pub progress: bool,
    pub ruler: bool,
    pub ruler_lines: u8,
}

impl Default for Style {
    fn default() -> Self {
        Self {
            font: 21.,
            leading: 1.65,
            width: 710.,
            paper: 0,
            keys: true,
            auto_turn: 0,
            indent: false,
            mode: 0,
            margin: 30.,
            paragraph: 0.60,
            tracking: 0.,
            justify: false,
            wheel: true,
            independent: false,
            right: 30.,
            above: 16.,
            below: 9.,
            title_size: 17.,
            title_gap: 16.,
            header: 0,
            page_number: true,
            clock: false,
            progress: false,
            ruler: false,
            ruler_lines: 1,
        }
    }
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Shelf {
    pub books: Vec<Book>,
    pub layout: super::shelf_ui::Layouts,
    pub preferences: Preferences,
    pub last: String,
    pub rules: Vec<super::catalog::Source>,
    pub library: super::subscriptions::Library,
    pub serial: super::serial::Options,
    pub search_scope: super::discovery::Scope,
    pub groups: Vec<super::catalog::GroupRule>,
    pub orphans: BTreeMap<String, Position>,
}

impl Shelf {
    pub fn book(&self, id: &str) -> Option<&Book> {
        self.books.iter().find(|v| v.id == id)
    }
    pub fn book_mut(&mut self, id: &str) -> Option<&mut Book> {
        self.books.iter_mut().find(|v| v.id == id)
    }

    pub fn accept(&mut self, c: Change) -> Result<bool, String> {
        let Some((kind, id)) = c.id.split_once('-') else {
            return Ok(false);
        };
        if c.module != "books" || !hex_id(id, 32) || !matches!(kind, "book" | "position") {
            return Ok(false);
        }
        if self.book(id).is_some_and(|b| !b.syncable()) {
            return Ok(false);
        }
        if c.deleted {
            self.orphans.remove(id);
            // File removals are always local and explicit. Keep any downloaded copy.
            if kind == "book" {
                self.books
                    .retain(|b| b.id != id || b.local() || !b.marks.is_empty());
            }
            return Ok(true);
        }
        let v = &c.value;
        let invalid = "另一台设备的书籍记录无法识别，已保留本地版本";
        if v["version"].as_u64() != Some(1) {
            return Err(invalid.into());
        }
        if kind == "book" {
            let valid = |s: &&str| s.chars().count() <= 256 && !s.chars().any(char::is_control);
            let title = v["title"]
                .as_str()
                .filter(valid)
                .filter(|s| !s.trim().is_empty())
                .ok_or(invalid)?;
            let author = v["author"].as_str().filter(valid).ok_or(invalid)?;
            let file_kind = v["kind"]
                .as_str()
                .filter(|s| {
                    !s.is_empty() && s.len() <= 20 && s.chars().all(|c| c.is_ascii_alphanumeric())
                })
                .ok_or(invalid)?;
            let favorite = v["favorite"].as_bool().ok_or(invalid)?;
            if self.book(id).is_none() {
                if self.books.len() >= 4096 {
                    return Err("书房已满".into());
                }
                let pos = self.orphans.remove(id).unwrap_or_default();
                self.books.push(Book {
                    id: id.into(),
                    kind: file_kind.into(),
                    position: pos,
                    added: c.modified_ms,
                    ..Default::default()
                });
            }
            let b = self.book_mut(id).unwrap();
            b.title = title.into();
            b.author = author.into();
            b.favorite = favorite;
        } else {
            let pos = Position {
                page: v["page"]
                    .as_u64()
                    .filter(|p| *p < 1_000_000)
                    .ok_or(invalid)? as usize,
                section: v["section"]
                    .as_str()
                    .filter(|s| safe_section(s))
                    .ok_or(invalid)?
                    .to_owned(),
                percent: v["percent"]
                    .as_i64()
                    .filter(|n| (-1..=100).contains(n))
                    .ok_or(invalid)?
                    .max(0) as u8,
                finished: v["finished"].as_bool().ok_or(invalid)?,
                at: c.modified_ms,
                external: true,
                ratio: 0.,
                anchor: None,
            };
            if let Some(b) = self.book_mut(id) {
                b.position = pos;
            } else if self.orphans.len() < 4096 {
                self.orphans.insert(id.to_owned(), pos);
            }
        }
        Ok(true)
    }
}

#[derive(Default)]
pub(super) struct Changes {
    pub dirty: bool,
    pub meta: BTreeSet<String>,
    pub position: BTreeSet<String>,
}

impl Changes {
    pub fn metadata(&mut self, id: &str) {
        self.dirty = true;
        self.meta.insert(id.to_owned());
    }
    pub fn location(&mut self, id: &str) {
        self.dirty = true;
        self.position.insert(id.to_owned());
    }
    pub fn save(&mut self, shelf: &Shelf, store: &mut Store) -> Result<(), String> {
        if !self.dirty {
            return Ok(());
        }
        store.put("books.state.v1", shelf)?;
        let ids: Vec<_> = shelf
            .books
            .iter()
            .filter(|b| b.syncable())
            .map(|b| b.id.as_str())
            .collect();
        store.put("books.sync.ids.v1", &ids)?;
        let active = shelf.books.iter().filter(|b| !b.archived).count();
        let done = shelf
            .books
            .iter()
            .filter(|b| !b.archived && b.position.finished)
            .count();
        store.summary(
            "books",
            "书房",
            &format!("{active} 本藏书 · 读完 {done} 本"),
        );
        for id in &self.meta {
            if let Some(b) = shelf.book(id).filter(|b| b.syncable()) {
                store.publish("books", &format!("book-{id}"), Some(b.sync_value()))?;
            }
        }
        for id in &self.position {
            if let Some(b) = shelf.book(id).filter(|b| b.syncable() && b.local()) {
                store.publish("books", &format!("position-{id}"), Some(b.sync_position()))?;
            }
        }
        *self = Self::default();
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::super::content;
    use super::*;
    fn payload(p: &str, value: serde_json::Value) -> Change {
        Change {
            module: "books".into(),
            id: format!("{p}-{}", "a".repeat(32)),
            modified_ms: 2000,
            deleted: false,
            value,
        }
    }
    #[test]
    fn incoming_position_before_original_keeps_local_files() {
        let mut shelf = Shelf::default();
        let mut book = Book {
            id: "a".repeat(32),
            title: "今天".to_owned(),
            kind: "EPUB".into(),
            ..Default::default()
        };
        book.position.page = 4;
        book.position.percent = 30;
        shelf
            .accept(payload("position", book.sync_position()))
            .unwrap();
        shelf.accept(payload("book", book.sync_value())).unwrap();
        assert_eq!(shelf.books[0].position.percent, 30);
        assert!(!shelf.books[0].local());
        shelf.books[0].hash = "a".repeat(64);
        let mut gone = payload("book", serde_json::Value::Null);
        gone.deleted = true;
        shelf.accept(gone).unwrap();
        assert!(shelf.books[0].local());
        assert_eq!(shelf.books[0].position.page, 4);
    }
    #[test]
    fn imported_coordinates_respect_division_and_never_echo_on_load() {
        let d = content::parse(b"chapter 1\na\nchapter 2\nb", "txt").unwrap();
        let p = Position {
            page: 240,
            section: "missing".into(),
            percent: 75,
            external: true,
            ..Default::default()
        };
        assert_eq!(p.resolve("id", "TXT", &d), (1, 0.5));
        assert!(!safe_section("C:/temp/file"));
        assert!(!safe_section("../book"));
        assert!(safe_section("OPS/Chapter 1.xhtml"));
    }
}
