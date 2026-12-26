//! Change a serial's source without replacing its shelf identity or original cache.
mod ui;
use super::*;
use serde::{Deserialize, Serialize};
use state::Position;
use std::collections::BTreeMap;
pub(super) use ui::Desk;

#[derive(Clone, Serialize, Deserialize)]
struct Replacement {
    base: String,
    url: String,
    title: String,
}

type Parts = BTreeMap<String, Replacement>;

#[derive(Clone, Serialize, Deserialize)]
struct Previous {
    web: Serial,
    position: Position,
    // Preserve exact anchors when a note still has the position we assigned it.
    bookmarks: Vec<(Position, Position)>,
    parts: Parts,
}

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct History {
    parts: Parts,
    previous: Option<Previous>,
}
impl History {
    pub(super) fn empty(&self) -> bool {
        self.parts.is_empty() && self.previous.is_none()
    }
}

impl Book {
    pub(super) fn chapter_target(&self, index: usize) -> Option<(&str, &str)> {
        let web = self.web.as_ref()?;
        let original = &web.list.get(index)?.1;
        if let Some(replacement) = self.editions.parts.get(original) {
            return Some((&replacement.base, &replacement.url));
        }
        Some((&web.base, original))
    }
    pub(super) fn chapter_source<'a>(
        &self,
        index: usize,
        rules: &'a [Source],
    ) -> Option<&'a Source> {
        let (base, _) = self.chapter_target(index)?;
        rules.iter().find(|s| s.base == base && s.enabled)
    }
}
impl Shelf {
    pub(super) fn edition(&self, serial: &Serial) -> Option<&Book> {
        self.books.iter().find(|b| {
            b.web
                .as_ref()
                .is_some_and(|v| v.base == serial.base && v.address == serial.address)
        })
    }

    pub(super) fn version_id(&self, serial: &Serial) -> String {
        let mut value = digest(format!("serial:{}|{}", serial.base, serial.address).as_bytes());
        // An earlier version may have retained its original shelf ID after switching.
        while self.book(&value[..32]).is_some() {
            value = digest(format!("edition:{value}").as_bytes());
        }
        value[..32].to_owned()
    }
}

fn normalized(text: &str) -> String {
    text.chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(char::to_lowercase)
        .collect()
}
fn matches_book(b: &Book, h: &Hit) -> bool {
    !h.title.trim().is_empty()
        && normalized(&h.title) == normalized(&b.title)
        && (b.author.trim().is_empty()
            || h.author.trim().is_empty()
            || normalized(&h.author) == normalized(&b.author))
        && b.web
            .as_ref()
            .is_some_and(|v| v.base != h.source || v.address != h.detail)
}

struct Index {
    unique: BTreeMap<String, Option<usize>>,
    count: usize,
}
impl Index {
    fn new(web: &Serial) -> Self {
        let mut unique = BTreeMap::new();
        for (idx, (title, _)) in web.list.iter().enumerate() {
            let name = normalized(title);
            if !name.is_empty() {
                unique
                    .entry(name)
                    .and_modify(|i| *i = None)
                    .or_insert(Some(idx));
            }
        }
        Self {
            unique,
            count: web.list.len(),
        }
    }
    fn locate(&self, old: &Serial, index: usize) -> Option<usize> {
        let name = normalized(&old.list.get(index)?.0);
        self.unique.get(&name).copied().flatten()
    }
    fn remap(&self, old: &Serial, source: usize, dest: usize, position: &Position) -> Position {
        let page = if position.page == source {
            dest
        } else {
            self.locate(old, position.page)
                .unwrap_or_else(|| position.page.saturating_mul(self.count) / old.list.len().max(1))
        };
        moved(position, page, self.count)
    }
}
fn moved(pos: &Position, index: usize, total: usize) -> Position {
    let page = index.min(total.saturating_sub(1));
    let ratio = pos.ratio.clamp(0., 1.);
    let finished = pos.finished && page + 1 == total;
    let percent = if finished {
        100
    } else {
        (((page as f32 + ratio) * 100. / total.max(1) as f32) as u8).min(99)
    };
    Position {
        page,
        ratio,
        percent,
        finished,
        at: pos.at,
        ..Default::default()
    }
}

fn switch_full(b: &mut Book, source: usize, target: &Serial, dest: usize) -> Result<(), String> {
    let original = b.web.as_ref().ok_or("此书没有连载目录")?;
    if source >= original.list.len() || dest >= target.list.len() {
        return Err("目录已改变，请重新核对".into());
    }
    let map = Index::new(target);
    let mut bookmarks = vec![];
    for mark in &mut b.marks {
        let new = map.remap(original, source, dest, &mark.position);
        bookmarks.push((mark.position.clone(), new.clone()));
        mark.position = new;
    }
    b.editions.previous = Some(Previous {
        web: original.clone(),
        position: b.position.clone(),
        bookmarks,
        parts: std::mem::take(&mut b.editions.parts),
    });
    b.position = moved(&b.position, dest, target.list.len());
    b.position.at = now_ms();
    b.web = Some(target.clone());
    Books::reset_tracking(b);
    Ok(())
}

fn undo(b: &mut Book) -> Result<(), String> {
    let from = b.web.as_ref().ok_or("此书没有连载目录")?;
    let Some(mut old) = b.editions.previous.take() else {
        return Err("没有可撤销的换源记录".into());
    };
    let index = Index::new(&old.web);
    for mark in &mut b.marks {
        if let Some(i) = old
            .bookmarks
            .iter()
            .position(|(_, next)| next == &mark.position)
        {
            mark.position = old.bookmarks.remove(i).0;
        } else {
            // Edits and notes made on the new edition stay with the book.
            mark.position = index.remap(from, usize::MAX, 0, &mark.position);
        }
    }
    b.position = old.position;
    b.editions.parts = old.parts;
    b.web = Some(old.web);
    Books::reset_tracking(b);
    Ok(())
}

fn replace_chapter(
    book: &mut Book,
    index: usize,
    next: Option<(&Serial, usize)>,
) -> Result<(), String> {
    let web = book.web.as_ref().ok_or("此书没有连载目录")?;
    let key = &web.list.get(index).ok_or("所选章节已失效")?.1;
    if let Some((target, n)) = next {
        let (title, url) = target.list.get(n).ok_or("新版本没有此章节")?;
        if web.base == target.base && key == url {
            return Err("已在使用此章节".into());
        }
        if book.editions.parts.len() >= 256 && !book.editions.parts.contains_key(key) {
            return Err("单本最多单独替换 256 章，可改用整本换源".into());
        }
        book.editions.parts.insert(
            key.clone(),
            Replacement {
                base: target.base.clone(),
                url: url.clone(),
                title: title.clone(),
            },
        );
    } else if book.editions.parts.remove(key).is_none() {
        return Err("当前章节未单独替换".into());
    }
    book.position = moved(&book.position, index, web.list.len());
    book.position.at = now_ms();
    Ok(())
}

fn same_paragraph(lines: &[String], hint: Option<&str>) -> Option<usize> {
    let hint = hint?.trim();
    if hint.is_empty() {
        return None;
    }
    let mut found = lines
        .iter()
        .enumerate()
        .filter(|(_, line)| line.trim() == hint);
    let first = found.next()?.0;
    found.next().is_none().then_some(first)
}
