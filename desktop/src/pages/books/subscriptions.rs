//! HTTPS book-rule lists. A source may be linked by many subscriptions but
//! only one can update it, and only while its local definition is unchanged.
mod ui;
use super::*;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use url::Url;

const DAY: i64 = 24 * 60 * 60 * 1000;
#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
struct Subscription {
    id: String,
    name: String,
    url: String,
    daily: bool,
    attempted: i64,
    checked: i64,
    notice: String,
    linked: BTreeSet<String>,
}

#[derive(Serialize, Deserialize, Clone)]
struct Owner {
    id: String,
    revision: String,
}

#[derive(Default, Serialize, Deserialize, Clone)]
#[serde(default)]
pub(super) struct Library {
    feeds: Vec<Subscription>,
    owners: BTreeMap<String, Owner>,
}
#[derive(Default)]
pub(super) struct Desk {
    name: String,
    url: String,
    editing: Option<String>,
    confirm: Option<String>,
    selected: BTreeSet<String>,
    preview: Option<Review>,
    undo: Option<Undo>,
    running: Option<Fetch>,
    latest: BTreeSet<String>,
    latest_feed: String,
    next_check: i64,
}
struct Fetch {
    id: String,
    stamp: String,
    job: Job<Batch>,
    daily: bool,
}
struct Undo {
    rules: Vec<Source>,
    library: Library,
    after: String,
}
struct Batch {
    entries: Vec<Source>,
    skipped: usize,
}

struct Review {
    id: String,
    stamp: String,
    batch: Batch,
    selected: BTreeSet<String>,
    q: String,
    policy: Policy,
    category: u8,
    page: usize,
}
#[derive(Default)]
struct Policy {
    takeover: bool,
    keep_name: bool,
    keep_groups: bool,
    keep_enabled: bool,
    group: String,
}
impl Policy {
    fn preserve() -> Self {
        Self {
            keep_name: true,
            keep_groups: true,
            keep_enabled: true,
            ..Default::default()
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum State {
    New,
    Owned,
    Edited,
    Link,
    Unowned,
}
impl State {
    fn label(self) -> &'static str {
        match self {
            Self::New => "新书源",
            Self::Owned => "可更新",
            Self::Edited => "本机已改",
            Self::Link => "其他订阅负责",
            Self::Unowned => "已有书源",
        }
    }
}
fn id_for(text: &str) -> String {
    digest(text.as_bytes())[..32].into()
}
fn hash<T: Serialize>(value: &T) -> String {
    digest(&serde_json::to_vec(value).expect("serializable book rules"))
}
fn stamp(s: &Shelf) -> String {
    hash(&(&s.rules, &s.groups, &s.library))
}
fn parse_link(text: &str) -> Option<Url> {
    let t = text.trim();
    if let Some(raw) = t.strip_prefix("legado://import/bookSource?") {
        let (_, src) = url::form_urlencoded::parse(raw.as_bytes()).find(|(k, _)| k == "src")?;
        address(src.as_ref(), None)
    } else {
        address(t, None)
    }
}

impl Library {
    fn subscription(&self, id: &str) -> Option<&Subscription> {
        self.feeds.iter().find(|s| s.id == id)
    }
    fn edit(&mut self, id: &str) -> Option<&mut Subscription> {
        self.feeds.iter_mut().find(|s| s.id == id)
    }
    pub(super) fn domains(&self) -> impl Iterator<Item = (&str, &str)> {
        self.feeds.iter().map(|s| (s.id.as_str(), s.name.as_str()))
    }
    pub(super) fn matches(&self, ids: &BTreeSet<String>, base: &str) -> bool {
        let key = id_for(base);
        self.feeds
            .iter()
            .any(|s| ids.contains(&s.id) && s.linked.contains(&key))
    }
    fn add(&mut self, text: &str, name: &str) -> Result<String, String> {
        let link = parse_link(text).ok_or("请填写公开 HTTPS 清单地址，或阅读书源导入链接")?;
        let id = id_for(link.as_str());
        if self.subscription(&id).is_some() {
            return Err("这份订阅已保存，可以直接预览或搜书".into());
        }
        if self.feeds.len() >= 64 {
            return Err("已保存 64 份订阅，请先整理".into());
        }
        let name = name.trim();
        let title = if name.is_empty() {
            link.host_str().unwrap_or("书源订阅")
        } else {
            name
        };
        self.feeds.push(Subscription {
            id: id.clone(),
            url: link.to_string(),
            name: title.chars().take(80).collect(),
            ..Default::default()
        });
        Ok(id)
    }
    fn remove(&mut self, id: &str) {
        self.feeds.retain(|s| s.id != id);
        self.owners.retain(|_, o| o.id != id);
    }
    pub(super) fn unlink(&mut self, base: &str) {
        let key = id_for(base);
        for feed in &mut self.feeds {
            feed.linked.remove(&key);
        }
        self.owners.remove(&key);
    }
    fn state(&self, id: &str, old: Option<&Source>, key: &str) -> State {
        let Some(old) = old else {
            return State::New;
        };
        match self.owners.get(key) {
            Some(o) if o.id != id => State::Link,
            Some(o) if o.revision != hash(old) => State::Edited,
            Some(_) => State::Owned,
            None => State::Unowned,
        }
    }
}

fn merged(mut next: Source, old: Option<&Source>, policy: &Policy) -> Source {
    if let Some(old) = old {
        next.score = old.score;
        if policy.keep_name {
            next.name = old.name.clone();
        }
        if policy.keep_enabled {
            next.enabled = old.enabled;
        }
        if policy.keep_groups {
            let mut labels: Vec<&str> = Vec::new();
            for g in old
                .group
                .split([',', '，'])
                .chain(next.group.split([',', '，']))
                .map(str::trim)
                .filter(|v| !v.is_empty())
            {
                if !labels.contains(&g) {
                    labels.push(g);
                }
            }
            next.group = labels.join("，");
        }
    }
    next
}

impl Review {
    fn new(s: &Shelf, id: String, batch: Batch) -> Self {
        let selected = batch
            .entries
            .iter()
            .filter(|v| {
                let key = id_for(&v.base);
                !matches!(
                    s.library
                        .state(&id, s.rules.iter().find(|r| r.base == v.base), &key),
                    State::Edited
                )
            })
            .map(|v| v.base.clone())
            .collect();
        Self {
            id,
            stamp: stamp(s),
            batch,
            selected,
            q: String::new(),
            policy: Policy::preserve(),
            category: 0,
            page: 0,
        }
    }
    fn apply(&self, s: &mut Shelf, daily: bool) -> Result<(BTreeSet<String>, String), String> {
        if s.library.subscription(&self.id).is_none() || self.stamp != stamp(s) {
            return Err("本机书源或订阅已变化，请重新预览".into());
        }
        let mut rules = s.rules.clone();
        let mut library = s.library.clone();
        let mut index: BTreeMap<String, usize> = rules
            .iter()
            .enumerate()
            .map(|(i, v)| (v.base.clone(), i))
            .collect();
        let mut batch = self.batch.entries.clone();
        catalog::apply_groups(&mut batch, &s.groups, &self.policy.group);
        let mut installed = BTreeSet::new();
        let mut links = 0;
        let mut changed = 0;
        let mut needs = 0;
        let mut remaining = library.subscription(&self.id).unwrap().linked.clone();
        for row in batch {
            let key = id_for(&row.base);
            remaining.remove(&key);
            let idx = index.get(&row.base).copied();
            let old = idx.map(|i| &rules[i]);
            let state = library.state(&self.id, old, &key);
            if daily && state != State::Owned {
                if state != State::Link {
                    needs += 1;
                }
                continue;
            }
            if !self.selected.contains(&row.base) {
                continue;
            }
            installed.insert(row.base.clone());
            if !daily {
                library.edit(&self.id).unwrap().linked.insert(key.clone());
            }
            if matches!(state, State::Link | State::Unowned) && !self.policy.takeover {
                links += 1;
                continue;
            }
            let mut row = merged(row, old, &self.policy);
            if daily {
                row.group = old.unwrap().group.clone();
            }
            let revision = hash(&row);
            if let Some(i) = idx {
                if hash(&rules[i]) != revision {
                    changed += 1;
                    rules[i] = row;
                }
            } else {
                if rules.len() >= 2048 {
                    return Err("超过 2048 个书源上限，请减少选择后重试。原书源已保留".into());
                }
                changed += 1;
                index.insert(row.base.clone(), rules.len());
                rules.push(row);
            }
            library.owners.insert(
                key,
                Owner {
                    id: self.id.clone(),
                    revision,
                },
            );
        }
        let feed = library.edit(&self.id).unwrap();
        feed.checked = now_ms();
        feed.attempted = feed.checked;
        let notice = format!(
            "变更 {changed} 个，关联 {links} 个，待核对 {} 个，不兼容或重复 {} 个",
            needs + remaining.len(),
            self.batch.skipped
        );
        feed.notice = notice.clone();
        s.rules = rules;
        s.library = library;
        Ok((installed, notice))
    }
}
impl Books {
    fn request_list(&mut self, ctx: &egui::Context, id: &str, daily: bool, preview: bool) {
        if preview {
            self.message = "预览中不连接在线订阅，可改用本机清单".into();
            return;
        }
        if self.subs.running.is_some() {
            self.message = "已有一份清单正在读取".into();
            return;
        }
        let Some(feed) = self.shelf.library.edit(id) else {
            return;
        };
        let Some(link) = parse_link(&feed.url) else {
            self.message = "订阅地址不可用，请重新添加".into();
            return;
        };
        if id_for(link.as_str()) != id {
            self.message = "地址已变化，请重新添加订阅".into();
            return;
        }
        feed.attempted = now_ms();
        self.changes.dirty = true;
        self.subs.running = Some(Fetch {
            id: id.into(),
            stamp: stamp(&self.shelf),
            daily,
            job: Job::launch(ctx, move |cancel| {
                let (_, bytes) = get(&link, 6 << 20, &cancel)?;
                cancel.check()?;
                let (entries, skipped) = catalog::parse_sources(&decode(&bytes)?)?;
                cancel.check()?;
                Ok(Batch { entries, skipped })
            }),
        });
    }
    pub(super) fn poll_lists(&mut self, ctx: &egui::Context, preview: bool) {
        if preview {
            self.subs.running = None;
            return;
        }
        if let Some(fetch) = &self.subs.running {
            let Some(feed) = self.shelf.library.subscription(&fetch.id) else {
                self.subs.running = None;
                return;
            };
            if fetch.daily && !feed.daily {
                self.subs.running = None;
                return;
            }
            if let Some(res) = fetch.job.poll() {
                let job = self.subs.running.take().unwrap();
                if stamp(&self.shelf) != job.stamp {
                    if !job.daily {
                        self.message = "清单读取期间本机有改动，请重新预览".into();
                    }
                    return;
                }
                let result = res.and_then(|batch| {
                    if batch.entries.is_empty() {
                        return Err("清单中没有兼容项，已保留原书源".to_string());
                    }
                    let review = Review::new(&self.shelf, job.id.clone(), batch);
                    if job.daily {
                        review.apply(&mut self.shelf, true)?;
                        self.changes.dirty = true;
                    } else {
                        self.subs.preview = Some(review);
                    }
                    Ok(())
                });
                if let Err(e) = result {
                    let text = if e.contains("没有兼容项") {
                        e
                    } else {
                        "本次读取未完成，书源已保留。可手动重试".into()
                    };
                    if let Some(feed) = self.shelf.library.edit(&job.id) {
                        feed.notice = text.clone();
                    }
                    self.changes.dirty = true;
                    if !job.daily {
                        self.message = text;
                    }
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(250));
            }
            return;
        }
        let now = now_ms();
        if now >= self.subs.next_check
            && self.subs.preview.is_none()
            && self.job.is_none()
            && !self.show_import
        {
            self.subs.next_check = now.saturating_add(60000);
            let due = self
                .shelf
                .library
                .feeds
                .iter()
                .filter(|f| f.daily && now.saturating_sub(f.attempted) >= DAY)
                .min_by_key(|f| f.attempted)
                .map(|f| f.id.clone());
            if let Some(id) = due {
                self.request_list(ctx, &id, true, false);
                ctx.request_repaint_after(Duration::from_millis(200));
            }
        }
        if self.shelf.library.feeds.iter().any(|s| s.daily) {
            ctx.request_repaint_after(Duration::from_secs(60));
        }
    }

    fn confirm_list(&mut self) {
        let Some(review) = self.subs.preview.as_ref() else {
            return;
        };
        if review.selected.is_empty() {
            return;
        }
        let old = (self.shelf.rules.clone(), self.shelf.library.clone());
        match review.apply(&mut self.shelf, false) {
            Err(e) => {
                self.message = e;
            }
            Ok((batch, summary)) => {
                self.subs.latest = batch;
                self.subs.latest_feed = review.id.clone();
                self.subs.undo = Some(Undo {
                    rules: old.0,
                    library: old.1,
                    after: stamp(&self.shelf),
                });
                self.subs.preview = None;
                self.changes.dirty = true;
                self.message = summary;
                self.source_page = 0;
            }
        }
    }

    fn undo_list(&mut self) {
        let Some(undo) = self.subs.undo.as_ref() else {
            return;
        };
        if undo.after != stamp(&self.shelf) {
            self.message = "导入后书源或订阅有改动，未撤销。请重新核对".into();
            return;
        }
        let undo = self.subs.undo.take().unwrap();
        self.shelf.library = undo.library;
        self.shelf.rules = undo.rules;
        self.subs.latest.clear();
        self.changes.dirty = true;
        self.message = "已撤销本次导入，已加入书架的书仍在".into();
    }
    pub(super) fn back_list(&mut self) -> bool {
        if self.subs.preview.take().is_some() || self.subs.confirm.take().is_some() {
            return true;
        }
        if self.subs.running.as_ref().is_some_and(|j| !j.daily) {
            self.subs.running = None;
            return true;
        }
        if self.subs.editing.take().is_some() {
            self.subs.name.clear();
            self.subs.url.clear();
            return true;
        }
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn source(n: usize) -> Source {
        Source {
            base: format!("https://books-{n}.example.invalid/"),
            name: format!("书源 {n}"),
            enabled: true,
            search: "/find?q={{key}}".into(),
            ..Default::default()
        }
    }
    fn batch(nums: &[usize]) -> Batch {
        Batch {
            entries: nums.iter().map(|n| source(*n)).collect(),
            skipped: 0,
        }
    }
    fn add(s: &mut Shelf, n: usize) -> String {
        s.library
            .add(
                &format!("https://lists.example.invalid/{n}"),
                &format!("列表 {n}"),
            )
            .unwrap()
    }
    #[test]
    fn overlapping_lists_have_one_owner_and_keep_user_choices() {
        let mut b = Books::default();
        let a = add(&mut b.shelf, 1);
        let z = add(&mut b.shelf, 2);
        let mut review = Review::new(&b.shelf, a.clone(), batch(&[1, 2]));
        review.policy.group = "晨读".into();
        review.apply(&mut b.shelf, false).unwrap();
        let mut other = Review::new(&b.shelf, z.clone(), batch(&[2, 3]));
        other.batch.entries[0].name = "新名字".into();
        other.batch.entries[0].search = "/changed".into();
        other.apply(&mut b.shelf, false).unwrap();
        assert_eq!(b.shelf.rules.len(), 3);
        let key = id_for(&source(2).base);
        assert_eq!(b.shelf.library.owners[&key].id, a);
        assert_eq!(b.shelf.rules[1].search, source(2).search);
        b.shelf.rules[2].enabled = false;
        b.discover_lists(BTreeSet::from([a.clone(), z.clone()]));
        assert_eq!(b.discovery.scope.eligible(&b.shelf).len(), 2);
        let mut manual = Review::new(&b.shelf, z.clone(), batch(&[2]));
        manual.policy.takeover = true;
        manual.batch.entries[0].search = "/changed".into();
        manual.apply(&mut b.shelf, false).unwrap();
        assert_eq!(b.shelf.library.owners[&key].id, z);
        assert_eq!(b.shelf.rules[1].group, "晨读");
        assert_eq!(b.shelf.rules[1].search, "/changed");
        b.shelf.library.remove(&z);
        assert_eq!(b.shelf.rules.len(), 3);
        assert!(!b.shelf.library.owners.contains_key(&key));
        assert!(b
            .shelf
            .library
            .subscription(&a)
            .unwrap()
            .linked
            .contains(&key));
    }
    #[test]
    fn daily_refresh_cannot_replace_local_edits_add_sources_or_remove_missing_ones() {
        let mut s = Shelf::default();
        let id = add(&mut s, 1);
        Review::new(&s, id.clone(), batch(&[1, 2, 3]))
            .apply(&mut s, false)
            .unwrap();
        s.rules[1].group = "我自己的分组".into();
        s.rules[1].enabled = false;
        let mut check = Review::new(&s, id.clone(), batch(&[1, 2, 4]));
        check.batch.entries[0].search = "/new".into();
        check.batch.entries[1].search = "/new".into();
        check.apply(&mut s, true).unwrap();
        assert_eq!(s.rules[0].search, "/new");
        assert_eq!(s.rules.len(), 3);
        assert_eq!(s.rules[2].base, source(3).base);
        assert!(!s.rules[1].enabled);
        assert_eq!(s.rules[1].group, "我自己的分组");
        assert_eq!(s.rules[1].search, source(2).search);
        let newer = Review::new(&s, id.clone(), batch(&[1, 2]));
        s.rules[0].score = 1;
        assert!(newer.apply(&mut s, false).is_err());
        s.library.remove(&id);
        assert!(newer.apply(&mut s, true).is_err());
    }
    #[test]
    fn last_import_undo_is_conditional_and_links_are_local() {
        let mut b = Books::default();
        let id = add(&mut b.shelf, 1);
        b.subs.preview = Some(Review::new(&b.shelf, id.clone(), batch(&[1, 2])));
        b.confirm_list();
        assert_eq!(b.shelf.rules.len(), 2);
        assert!(b.changes.meta.is_empty() && b.changes.position.is_empty());
        b.undo_list();
        assert!(b.shelf.rules.is_empty());
        b.subs.preview = Some(Review::new(&b.shelf, id, batch(&[1])));
        b.confirm_list();
        b.shelf.rules[0].score = 1;
        b.undo_list();
        assert_eq!(b.shelf.rules[0].score, 1);
        let restored: Shelf =
            serde_json::from_slice(&serde_json::to_vec(&b.shelf).unwrap()).unwrap();
        assert_eq!(restored.library.feeds[0].linked.len(), 1);
        assert!(parse_link(
            "legado://import/bookSource?src=https%3A%2F%2Flist.example.invalid%2Fa"
        )
        .is_some());
        for bad in [
            "http://list.example.invalid/list",
            "https://127.0.0.1/list",
            "legado://import/bookSource?src=file%3A%2F%2Flocal",
        ] {
            assert!(parse_link(bad).is_none());
        }
    }

    #[test]
    fn list_search_and_review_fit_small_and_wide_windows() {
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
        let id = add(&mut b.shelf, 1);
        Review::new(&b.shelf, id.clone(), batch(&[1, 2, 3]))
            .apply(&mut b.shelf, false)
            .unwrap();
        for w in [410., 1000.] {
            for mode in 0..4 {
                b.subs.editing = if mode == 0 { Some(String::new()) } else { None };
                b.tab = Tab::Lists;
                if mode == 2 {
                    b.subs.preview = Some(Review::new(&b.shelf, id.clone(), batch(&[2, 4])));
                }
                if mode == 3 {
                    b.subs.preview = None;
                    b.discover_lists(BTreeSet::from([id.clone()]));
                }
                let raw = egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(w, 750.),
                    )),
                    ..Default::default()
                };
                let _ = ctx.run(raw, |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        b.ui(ui, &mut cx);
                        assert!(
                            ui.min_rect().right() <= w + 1.,
                            "mode {mode}, {w} {:?}",
                            ui.min_rect()
                        );
                    });
                });
            }
        }
    }
}
