//! Opening a chapter stays independent from checking a catalogue or a batch of
//! offline copies. Apply a result only to its original book and source.
mod downloads;
mod ui;
use super::*;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, VecDeque};

const CHECK_EVERY: i64 = 8 * 60 * 60 * 1000;
#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Tracking {
    paused: bool,
    attempted: i64,
    updated: i64,
    added: usize,
    failure: String,
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Options {
    daily: bool,
    muted: BTreeSet<String>,
    work: Option<downloads::Queue>,
}

#[derive(Default)]
pub(super) struct Desk {
    group: String,
    query: String,
    filter: u8,
    picked: BTreeSet<String>,
    next: i64,
    checks: Checks,
    cache: downloads::Desk,
    tab: u8,
    current_page: usize,
}

#[derive(Default)]
struct Checks {
    queue: VecDeque<String>,
    running: Option<(Request, Job<Serial>)>,
    automatic: bool,
    count: usize,
    success: usize,
    errors: usize,
    added: usize,
    skipped: usize,
}
impl Checks {
    fn busy(&self) -> bool {
        self.running.is_some() || !self.queue.is_empty()
    }
}

struct Request {
    id: String,
    added: i64,
    source: Source,
    original: Serial,
}

fn enabled<'a>(b: &Book, rules: &'a [Source]) -> Option<&'a Source> {
    let w = b.web.as_ref()?;
    rules.iter().find(|s| s.base == w.base && s.enabled)
}

fn can_check(s: &Shelf, b: &Book, automatic: bool, now: i64) -> bool {
    if b.web.is_none() || b.archived || enabled(b, &s.rules).is_none() {
        return false;
    }
    if !automatic {
        return true;
    }
    let groups = shelf_ui::groups(b).collect::<Vec<_>>();
    s.serial.daily
        && !b.position.finished
        && !b.hidden
        && !b.track.paused
        && now.saturating_sub(b.track.attempted) >= CHECK_EVERY
        && (groups.is_empty() || groups.iter().any(|g| !s.serial.muted.contains(*g)))
}

fn current(s: &Shelf, req: &Request) -> bool {
    s.book(&req.id).is_some_and(|b| {
        !b.archived
            && b.added == req.added
            && b.web.as_ref() == Some(&req.original)
            && enabled(b, &s.rules) == Some(&req.source)
    })
}

fn accept(
    s: &mut Shelf,
    req: &Request,
    next: Result<Serial, String>,
    now: i64,
) -> Result<usize, &'static str> {
    if !current(s, req) {
        return Err("书目或来源有变动，已保留现有目录");
    }
    let b = s.book_mut(&req.id).unwrap();
    b.track.attempted = now;
    let before = &req.original;
    let next = match next {
        Ok(v)
            if v.base == before.base
                && v.address == before.address
                && v.list.len() >= before.list.len()
                && !v.list.is_empty()
                && before.list.iter().zip(&v.list).all(|(a, b)| a.1 == b.1)
                && v.list.iter().map(|p| &p.1).collect::<BTreeSet<_>>().len() == v.list.len() =>
        {
            v
        }
        Ok(_) => {
            let msg = "目录变短、顺序或来源变化，保留原目录";
            b.track.failure = msg.into();
            return Err(msg);
        }
        Err(_) => {
            let msg = "本次查更未完成，保留原目录，可重试";
            b.track.failure = msg.into();
            return Err(msg);
        }
    };
    let n = next.list.len() - before.list.len();
    b.track.added = b.track.added.saturating_add(n).min(next.list.len());
    b.track.failure.clear();
    b.track.updated = now;
    b.web = Some(next);
    Ok(n)
}

impl Books {
    pub(super) fn caching_edition(&self, id: &str) -> bool {
        self.shelf
            .serial
            .work
            .as_ref()
            .is_some_and(|q| q.touches(id))
    }
    pub(super) fn reset_tracking(b: &mut Book) {
        b.track = Tracking {
            paused: b.track.paused,
            ..Default::default()
        };
    }
    pub(super) fn select_serial(&mut self, id: &str) {
        self.tab = Tab::Updates;
        self.tracker.tab = 1;
        self.tracker.group.clear();
        self.tracker.query.clear();
        self.tracker.filter = 0;
        self.tracker.picked = BTreeSet::from([id.to_owned()]);
        self.tracker.cache.reset_plan();
        self.tracker.current_page = 0;
    }
    pub(super) fn check_serials(&mut self, ids: Vec<String>, automatic: bool) {
        if self.tracker.checks.busy() {
            self.message = "已有查更任务，请先停止或等待完成".into();
            return;
        }
        let mut seen = BTreeSet::new();
        let queue: VecDeque<_> = ids
            .into_iter()
            .filter(|id| seen.insert(id.clone()))
            .collect();
        self.tracker.checks = Checks {
            count: queue.len(),
            queue,
            automatic,
            ..Default::default()
        };
        if self.tracker.checks.count == 0 && !automatic {
            self.message = "当前没有匹配的连载".into();
        }
    }
    pub(super) fn serial_tick(&mut self, ctx: &egui::Context, preview: bool) {
        if preview {
            self.tracker.checks = Checks::default();
            self.tracker.cache.pause();
            return;
        }
        self.poll_cache(ctx);
        let now = now_ms();
        if self.shelf.serial.daily {
            if self.tracker.next <= now && !self.tracker.checks.busy() {
                self.tracker.next = now.saturating_add(5 * 60_000);
                let ids = self
                    .shelf
                    .books
                    .iter()
                    .filter(|b| can_check(&self.shelf, b, true, now))
                    .map(|b| b.id.clone())
                    .collect::<Vec<_>>();
                if !ids.is_empty() {
                    self.check_serials(ids, true);
                }
            }
            ctx.request_repaint_after(Duration::from_secs(300));
        }
        let task = &mut self.tracker.checks;
        if task.automatic && !self.shelf.serial.daily {
            *task = Checks::default();
            return;
        }
        if let Some((req, job)) = &task.running {
            let valid = current(&self.shelf, req)
                && self
                    .shelf
                    .book(&req.id)
                    .is_some_and(|b| can_check(&self.shelf, b, task.automatic, now));
            if !valid {
                task.skipped += 1;
                task.running = None;
            } else if let Some(result) = job.poll() {
                let (req, _) = task.running.take().unwrap();
                match accept(&mut self.shelf, &req, result, now) {
                    Ok(n) => {
                        task.success += 1;
                        task.added += n;
                        // Existing chapters have identical links. Extend an open book
                        // without losing its loaded text, speech position or annotations.
                        if n > 0 {
                            if let Some(r) = self.reader.as_mut().filter(|r| r.id == req.id) {
                                if let Some(web) =
                                    self.shelf.book(&req.id).and_then(|b| b.web.as_ref())
                                {
                                    let old = r.doc.chapters.len();
                                    r.doc.chapters.extend(web.list.iter().skip(old).map(
                                        |(title, url)| content::Chapter {
                                            title: title.clone(),
                                            key: digest(url.as_bytes()),
                                            ..Default::default()
                                        },
                                    ));
                                }
                            }
                        }
                    }
                    Err(_) => task.errors += 1,
                }
                self.changes.dirty = true;
            }
        }
        if task.running.is_none() {
            while let Some(id) = task.queue.pop_front() {
                let Some(book) = self
                    .shelf
                    .book(&id)
                    .filter(|b| can_check(&self.shelf, b, task.automatic, now))
                else {
                    task.skipped += 1;
                    continue;
                };
                let Some(source) = enabled(book, &self.shelf.rules).cloned() else {
                    task.skipped += 1;
                    continue;
                };
                let original = book.web.clone().unwrap();
                let addr = original.address.clone();
                let s = source.clone();
                let req = Request {
                    id,
                    added: book.added,
                    original,
                    source,
                };
                task.running = Some((
                    req,
                    Job::launch(ctx, move |cancel| s.serial(&addr, &cancel)),
                ));
                break;
            }
            if task.running.is_none() && task.count > 0 && !task.automatic {
                self.message = format!(
                    "查更完成 {} 本，新增 {} 章，失败 {} 本，跳过 {} 本",
                    task.success, task.added, task.errors, task.skipped
                );
                task.count = 0;
            }
        }
        if task.busy() {
            ctx.request_repaint_after(Duration::from_millis(220));
        }
    }
}

#[cfg(test)]
pub(super) fn fixture(n: usize) -> Shelf {
    let src = Source {
        name: "北坡书屋".into(),
        base: "https://read.example.invalid/".into(),
        enabled: true,
        ..Default::default()
    };
    let mut s = Shelf::default();
    s.books.push(Book {
        id: "a".repeat(32),
        kind: "连载".into(),
        title: "遥远的山径".into(),
        added: 13,
        group: "游记".into(),
        web: Some(Serial {
            base: src.base.clone(),
            address: format!("{}book", src.base),
            list: (1..=n)
                .map(|i| (format!("第 {i} 章"), format!("{}part/{i}", src.base)))
                .collect(),
        }),
        ..Default::default()
    });
    s.rules.push(src);
    s
}

#[cfg(test)]
mod tests {
    use super::*;
    fn request(s: &Shelf) -> Request {
        let b = &s.books[0];
        Request {
            id: b.id.clone(),
            added: b.added,
            source: s.rules[0].clone(),
            original: b.web.clone().unwrap(),
        }
    }

    #[test]
    fn pinned_identity_and_order_protect_the_original_directory() {
        let mut s = fixture(3);
        let req = request(&s);
        let mut next = req.original.clone();
        next.list.swap(0, 1);
        assert!(accept(&mut s, &req, Ok(next), 100).is_err());
        assert!(s.books[0].web.as_ref() == Some(&req.original));
        let mut shorter = req.original.clone();
        shorter.list.pop();
        assert!(accept(&mut s, &req, Ok(shorter), 140).is_err());
        let mut other = req.original.clone();
        other.base = "https://other.example.invalid/".into();
        assert!(accept(&mut s, &req, Ok(other), 150).is_err());
        let longer = fixture(6).books.pop().unwrap().web.unwrap();
        assert_eq!(accept(&mut s, &req, Ok(longer), 200), Ok(3));
        assert_eq!(s.books[0].track.added, 3);
        assert!(s.books[0].track.failure.is_empty());
        assert!(accept(&mut s, &req, Ok(req.original.clone()), 250).is_err());
        let next = request(&s);
        s.rules[0].enabled = false;
        assert!(accept(&mut s, &next, Ok(next.original.clone()), 300).is_err());
        s.rules[0].enabled = true;
        s.books[0].added = 22;
        assert!(!current(&s, &next));
        assert_eq!(s.books[0].web.as_ref().unwrap().list.len(), 6);
    }

    #[test]
    fn checks_respect_opt_in_pause_archive_and_duplicate_membership() {
        let mut b = Books {
            shelf: fixture(4),
            ..Default::default()
        };
        let allowed = |s: &Shelf| can_check(s, &s.books[0], true, CHECK_EVERY + 10);
        assert!(!allowed(&b.shelf));
        b.shelf.serial.daily = true;
        assert!(allowed(&b.shelf));
        b.shelf.serial.muted.insert("游记".into());
        assert!(!allowed(&b.shelf));
        b.shelf.serial.muted.clear();
        b.shelf.books[0].track.paused = true;
        assert!(!allowed(&b.shelf));
        b.shelf.books[0].track.paused = false;
        b.shelf.books[0].hidden = true;
        assert!(!allowed(&b.shelf));
        b.shelf.books[0].hidden = false;
        b.shelf.books[0].position.finished = true;
        assert!(!allowed(&b.shelf));
        b.shelf.books[0].position.finished = false;
        b.shelf.books[0].track.attempted = 12;
        assert!(!allowed(&b.shelf));
        let id = b.shelf.books[0].id.clone();
        b.check_serials(vec![id.clone(), id], false);
        assert_eq!(b.tracker.checks.count, 1);
        b.shelf.books[0].archived = true;
        b.serial_tick(&egui::Context::default(), false);
        assert_eq!(b.tracker.checks.skipped, 1);
        assert!(b.tracker.checks.running.is_none());
    }
    #[test]
    fn books_and_cache_tabs_reflow_on_narrow_desktops() {
        let ctx = egui::Context::default();
        let mut store = crate::shared::Store::memory();
        let mut cx = Context {
            store: &mut store,
            query: "",
            navigate: None,
            notice: None,
        };
        let mut b = Books::default();
        b.tick(&ctx, &mut cx);
        b.shelf = fixture(43);
        b.tab = Tab::Updates;
        for width in [412., 720., 1460.] {
            for tab in 0..2 {
                b.tracker.tab = tab;
                let raw = egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(width, 780.),
                    )),
                    ..Default::default()
                };
                let _ = ctx.run(raw, |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        b.ui(ui, &mut cx);
                        assert!(
                            ui.min_rect().right() <= width + 1.,
                            "tab {tab}, width {width} {:?}",
                            ui.min_rect()
                        );
                    });
                });
            }
        }
    }
}
