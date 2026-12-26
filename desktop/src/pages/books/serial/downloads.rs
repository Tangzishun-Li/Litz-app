//! A verified chapter is one that can be opened with this profile's key and
//! decoded. Planning does not fetch or modify anything.
use super::*;
const LIMIT: usize = 24000;
const TEXT_LIMIT: usize = 750000;

#[derive(Serialize, Deserialize, Clone, PartialEq)]
struct Item {
    id: String,
    added: i64,
    index: usize,
    key: String,
}

fn key(id: &str, url: &str) -> String {
    digest(format!("{id}\n{url}").as_bytes())
}
impl Item {
    fn target<'a>(&self, s: &'a Shelf) -> Option<(&'a Book, &'a str)> {
        let book = s
            .book(&self.id)
            .filter(|b| b.added == self.added && !b.archived)?;
        let (_, url) = book.chapter_target(self.index)?;
        if self.key != key(&self.id, url) {
            return None;
        }
        Some((book, url))
    }
}

#[derive(Default, Serialize, Deserialize)]
pub(in crate::pages::books) struct Queue {
    pending: VecDeque<Item>,
    failed: Vec<Item>,
    completed: usize,
    clear: bool,
    skipped: usize,
    bytes: u64,
}
impl Queue {
    pub(in crate::pages::books) fn touches(&self, id: &str) -> bool {
        self.pending
            .iter()
            .chain(self.failed.iter())
            .any(|item| item.id == id)
    }
    fn retry(&mut self) {
        self.pending.extend(std::mem::take(&mut self.failed));
    }
    fn total(&self) -> usize {
        self.completed + self.failed.len() + self.pending.len() + self.skipped
    }
    fn record(&mut self, result: Result<(usize, bool), String>) {
        let Some(item) = self.pending.pop_front() else {
            return;
        };
        match result {
            Ok((_, true)) => self.skipped += 1,
            Ok((size, false)) => {
                self.completed += 1;
                self.bytes = self.bytes.saturating_add(size as u64);
            }
            Err(_) => self.failed.push(item),
        }
    }
}

#[derive(Default, Clone, PartialEq)]
pub(super) struct Range {
    mode: u8,
    first: usize,
    last: usize,
}
impl Range {
    fn indices(&self, b: &Book, n: usize) -> std::ops::Range<usize> {
        let at = b.position.page.min(n.saturating_sub(1));
        match self.mode {
            0 => at..(at + 10).min(n),
            1 => at..(at + 50).min(n),
            2 => at..n,
            3 => 0..n,
            _ => self.first.saturating_sub(1).min(n)..self.last.min(n),
        }
    }
}

#[derive(Default)]
struct Report {
    ready: Vec<Item>,
    missing: Vec<Item>,
    bytes: u64,
    books: BTreeMap<String, (usize, usize)>,
}
impl Report {
    fn estimate(&self) -> u64 {
        let average = if self.ready.is_empty() {
            12 * 1024
        } else {
            self.bytes / self.ready.len() as u64
        };
        average.saturating_mul(self.missing.len() as u64)
    }
    fn all(&self) -> impl Iterator<Item = &Item> {
        self.ready.iter().chain(self.missing.iter())
    }
}

struct Inflight {
    entry: Item,
    src: Option<Source>,
    job: Job<(usize, bool)>,
}
#[derive(Default)]
pub(super) struct Desk {
    range: Range,
    scan: Option<Job<Report>>,
    report: Option<Report>,
    run: bool,
    current: Option<Inflight>,
    confirm_clear: bool,
    cancel: bool,
    next: i64,
    scanned: usize,
}
impl Desk {
    pub(super) fn reset_plan(&mut self) {
        self.scan = None;
        self.report = None;
        self.confirm_clear = false;
        self.scanned = 0;
    }
    pub(super) fn pause(&mut self) {
        self.current = None;
        self.run = false;
        self.cancel = false;
    }
    pub(super) fn back(&mut self) -> bool {
        if self.confirm_clear || self.cancel {
            self.confirm_clear = false;
            self.cancel = false;
            true
        } else if self.scan.is_some() || self.report.is_some() {
            self.reset_plan();
            true
        } else {
            false
        }
    }
    pub(super) fn busy(&self) -> bool {
        self.run || self.scan.is_some()
    }
}

fn collect(s: &Shelf, picked: &BTreeSet<String>, range: &Range) -> Result<Vec<Item>, String> {
    if range.mode == 4 && (range.first == 0 || range.first > range.last) {
        return Err("请按从小到大的顺序填写章节范围".into());
    }
    let mut out = Vec::new();
    for id in picked {
        let Some(b) = s.book(id).filter(|v| !v.archived) else {
            return Err("书籍已变化，请重新选择".into());
        };
        let Some(web) = b.web.as_ref() else {
            continue;
        };
        let bounds = range.indices(b, web.list.len());
        if bounds.len() + out.len() > LIMIT {
            return Err(format!("本次最多核对 {LIMIT} 章，请缩小范围"));
        }
        for index in bounds {
            out.push(Item {
                id: id.clone(),
                added: b.added,
                index,
                key: key(
                    id,
                    b.chapter_target(index).ok_or("章节已变化，请重新核对")?.1,
                ),
            });
        }
    }
    if out.is_empty() {
        return Err("该范围没有可处理的章节".into());
    }
    Ok(out)
}

fn readable(base: &Cache, id: &str) -> Option<usize> {
    let data = base.read(id, TEXT_LIMIT).ok()?;
    (!std::str::from_utf8(&data).ok()?.trim().is_empty()).then_some(data.len())
}
fn scan(base: &Cache, items: Vec<Item>, cancel: &Cancel) -> Result<Report, String> {
    let mut report = Report::default();
    for item in items {
        cancel.check()?;
        let totals = report.books.entry(item.id.clone()).or_default();
        totals.1 += 1;
        if let Some(bytes) = readable(base, &item.key) {
            report.bytes += bytes as u64;
            totals.0 += 1;
            report.ready.push(item);
        } else {
            report.missing.push(item);
        }
    }
    Ok(report)
}

fn work(
    base: &Cache,
    entry: &Item,
    clear: bool,
    fetch: impl FnOnce() -> Result<String, String>,
    cancel: &Cancel,
) -> Result<(usize, bool), String> {
    cancel.check()?;
    if let Some(size) = readable(base, &entry.key) {
        if clear {
            base.discard_chapter(&entry.key, cancel)?;
            return Ok((size, false));
        }
        return Ok((0, true));
    }
    if clear {
        return Err("缓存已发生变化，未移除".into());
    }
    let text = fetch()?;
    cancel.check()?;
    if text.trim().is_empty() || text.len() > TEXT_LIMIT {
        return Err("正文无效".into());
    }
    base.save(&entry.key, text.as_bytes(), cancel)?;
    cancel.check()?;
    if readable(base, &entry.key) != Some(text.len()) {
        return Err("未能验证保存的章节".into());
    }
    Ok((text.len(), false))
}

impl Books {
    fn plan(&mut self, ctx: &egui::Context) {
        let Some(base) = self.cache.as_ref().map(|c| c.child("chapters")) else {
            return;
        };
        let d = &mut self.tracker.cache;
        d.reset_plan();
        match collect(&self.shelf, &self.tracker.picked, &d.range) {
            Err(e) => self.message = e,
            Ok(items) => {
                d.scanned = items.len();
                d.scan = Some(Job::launch(ctx, move |cancel| scan(&base, items, &cancel)));
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }
    }
    fn confirm_cache(&mut self, clear: bool) {
        let d = &mut self.tracker.cache;
        let Some(report) = d.report.as_ref() else {
            return;
        };
        if clear && !d.confirm_clear {
            return;
        }
        if self
            .shelf
            .serial
            .work
            .as_ref()
            .is_some_and(|q| !q.pending.is_empty() || !q.failed.is_empty())
        {
            self.message = "请先处理或取消前一次任务".into();
            return;
        }
        if report.all().any(|i| i.target(&self.shelf).is_none()) {
            self.message = "书架或目录已经变化，请重新核对".into();
            d.reset_plan();
            return;
        }
        let plan = d.report.take().unwrap();
        let pending = if clear { plan.ready } else { plan.missing };
        if pending.is_empty() {
            return;
        }
        self.shelf.serial.work = Some(Queue {
            pending: pending.into(),
            clear,
            ..Default::default()
        });
        d.run = true;
        d.confirm_clear = false;
        d.next = 0;
        self.changes.dirty = true;
    }
    pub(super) fn poll_cache(&mut self, ctx: &egui::Context) {
        let d = &mut self.tracker.cache;
        if let Some(job) = &d.scan {
            if let Some(result) = job.poll() {
                d.scan = None;
                match result {
                    Ok(report) => d.report = Some(report),
                    Err(e) => self.message = e,
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(180));
            }
        }
        if !d.run {
            return;
        }
        let Some(base) = self.cache.as_ref().map(|c| c.child("chapters")) else {
            d.pause();
            return;
        };
        let now = now_ms();
        if let Some(fetch) = &d.current {
            let valid = fetch.entry.target(&self.shelf).is_some_and(|(b, _)| {
                fetch.src.is_none()
                    || b.chapter_source(fetch.entry.index, &self.shelf.rules) == fetch.src.as_ref()
            });
            let result = if valid {
                fetch.job.poll()
            } else {
                Some(Err("目标或来源已经变化".into()))
            };
            if let Some(result) = result {
                let task = d.current.take().unwrap();
                if let Some(q) = self
                    .shelf
                    .serial
                    .work
                    .as_mut()
                    .filter(|q| q.pending.front() == Some(&task.entry))
                {
                    q.record(result);
                    self.changes.dirty = true;
                }
                d.next = now.saturating_add(if task.src.is_some() { 225 } else { 12 });
            } else {
                ctx.request_repaint_after(Duration::from_millis(150));
                return;
            }
        }
        let Some(q) = self.shelf.serial.work.as_ref() else {
            d.pause();
            return;
        };
        let Some(next) = q.pending.front().cloned() else {
            self.message = format!(
                "{}完成 {} 章，跳过 {} 章，失败 {} 章",
                if q.clear { "清理" } else { "缓存" },
                q.completed,
                q.skipped,
                q.failed.len()
            );
            d.pause();
            return;
        };
        if now < d.next {
            ctx.request_repaint_after(Duration::from_millis((d.next - now).min(300) as u64));
            return;
        }
        let clear = q.clear;
        let target = next.target(&self.shelf).and_then(|(b, url)| {
            let src = if clear {
                None
            } else {
                Some(b.chapter_source(next.index, &self.shelf.rules)?.clone())
            };
            Some((src, url.to_string()))
        });
        if let Some((src, url)) = target {
            let entry = next.clone();
            let source = src.clone();
            let job = Job::launch(ctx, move |cancel| {
                work(
                    &base,
                    &entry,
                    clear,
                    || source.as_ref().ok_or("书源已停用")?.chapter(&url, &cancel),
                    &cancel,
                )
            });
            d.current = Some(Inflight {
                entry: next,
                src,
                job,
            });
        } else if let Some(q) = self.shelf.serial.work.as_mut() {
            // Entries of a book are contiguous. Suspend all its remaining
            // chapters together when the source disappears mid-batch.
            while q.pending.front().is_some_and(|entry| entry.id == next.id) {
                q.record(Err("书籍或来源已变化".into()));
            }
            self.changes.dirty = true;
        }
        ctx.request_repaint_after(Duration::from_millis(24));
    }
}

fn size(bytes: u64) -> String {
    if bytes < 1048576 {
        format!("{:.1} KiB", bytes as f64 / 1024.)
    } else {
        format!("{:.1} MiB", bytes as f64 / 1048576.)
    }
}
impl Books {
    pub(super) fn cache_controls(&mut self, ui: &mut Ui, preview: bool) {
        let d = &mut self.tracker.cache;
        let mut forget = false;
        let mut plan = false;
        let mut commit = None;
        if let Some(q) = self.shelf.serial.work.as_mut() {
            let pending = q.pending.len();
            let total = q.total().max(1);
            let progress = total - pending;
            let title = if q.clear {
                "清理缓存"
            } else {
                "离线缓存"
            };
            surface(ui).show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    ui.strong(format!("{title}  {progress} / {total} 章"));
                    ui.weak(format!(
                        "成功 {} 章  ·  跳过 {} 章  ·  失败 {} 章  ·  {}",
                        q.completed,
                        q.skipped,
                        q.failed.len(),
                        size(q.bytes)
                    ));
                    if pending > 0 {
                        if d.run {
                            if ui.button("暂停").clicked() {
                                d.pause();
                            }
                        } else if ui
                            .add_enabled(!preview, egui::Button::new("继续"))
                            .clicked()
                        {
                            d.run = true;
                            d.next = 0;
                        }
                    }
                    if !d.run
                        && !q.failed.is_empty()
                        && ui
                            .add_enabled(!preview, egui::Button::new("重试失败项"))
                            .clicked()
                    {
                        q.retry();
                        d.run = true;
                        d.next = 0;
                        self.changes.dirty = true;
                    }
                    if pending == 0 && q.failed.is_empty() {
                        if ui.button("收起结果").clicked() {
                            forget = true;
                        }
                    } else if ui.button("取消任务").clicked() {
                        d.pause();
                        d.cancel = true;
                    }
                });
                ui.add(
                    egui::ProgressBar::new(progress as f32 / total as f32)
                        .fill(accent(ui))
                        .desired_height(7.),
                );
                if let Some(item) = q.pending.front() {
                    let name = self
                        .shelf
                        .books
                        .iter()
                        .find(|b| b.id == item.id)
                        .map_or("已移除书目", |b| b.title.as_str());
                    ui.weak(format!(
                        "{}  ·  {}  ·  第 {} 章",
                        if d.run { "处理中" } else { "已暂停" },
                        name,
                        item.index + 1
                    ));
                }
                if !q.failed.is_empty() {
                    ui.collapsing("未完成章节", |ui| {
                        ui.weak("检查书源、网络和磁盘空间后可重试。目录变化请重新核对。");
                        let mut by_book: BTreeMap<&str, Vec<usize>> = BTreeMap::new();
                        for i in &q.failed {
                            by_book.entry(&i.id).or_default().push(i.index + 1);
                        }
                        for (id, list) in by_book {
                            let name = self
                                .shelf
                                .books
                                .iter()
                                .find(|b| b.id == id)
                                .map_or("已移除书目", |b| b.title.as_str());
                            ui.label(format!("{} · {} 章 · {}", name, list.len(), spans(list)));
                        }
                    });
                }
                if d.cancel {
                    ui.horizontal_wrapped(|ui| {
                        ui.label("取消剩余任务，已完成的操作会保留。");
                        if ui.button("确认取消").clicked() {
                            forget = true;
                        }
                        if ui.button("保留队列").clicked() {
                            d.cancel = false;
                        }
                    });
                }
            });
            ui.add_space(8.);
        }
        if forget {
            d.pause();
            self.shelf.serial.work = None;
            self.changes.dirty = true;
        }
        let blocked = self
            .shelf
            .serial
            .work
            .as_ref()
            .is_some_and(|q| !q.pending.is_empty() || !q.failed.is_empty());
        if blocked {
            return;
        }
        surface(ui).show(ui,|ui|{
            ui.set_min_width(ui.available_width());
            let before=d.range.clone();
            ui.horizontal_wrapped(|ui|{
                ui.strong(format!("已选 {} 本",self.tracker.picked.len()));
                for (i,label) in ["从当前章起 10 章","从当前章起 50 章","当前到末尾","整本","指定章节"].iter().enumerate(){
                    ui.selectable_value(&mut d.range.mode,i as u8,*label);
                }
            });
            ui.horizontal_wrapped(|ui|{
                if d.range.mode==4{
                    if d.range.first==0{d.range.first=1;d.range.last=20;}
                    ui.label("从");ui.add(egui::DragValue::new(&mut d.range.first).range(1..=6000).suffix(" 章"));
                    ui.label("至");ui.add(egui::DragValue::new(&mut d.range.last).range(1..=6000).suffix(" 章"));
                }
                if ui.add_enabled(!self.tracker.picked.is_empty()&&d.scan.is_none(),egui::Button::new("核对本机缓存")).clicked(){plan=true;}
                if d.scan.is_some(){ui.spinner();ui.weak(format!("正在核对 {} 章",d.scanned));if ui.button("停止核对").clicked(){d.reset_plan();}}
                else {ui.weak("先核对可读副本和空间，再决定是否缓存。");}
            });
            if before!=d.range{d.reset_plan();}
            if let Some(report)=d.report.as_ref(){
                ui.separator();
                ui.horizontal_wrapped(|ui|{
                    ui.colored_label(accent(ui),format!("可离线读 {} 章  ·  {}",report.ready.len(),size(report.bytes)));
                    ui.label(format!("缺 {} 章  ·  预计再用 {}",report.missing.len(),size(report.estimate())));
                    if !report.missing.is_empty()&&ui.add_enabled(!preview,egui::Button::new("只缓存缺少的章节")).clicked(){commit=Some(false);}
                    if !report.ready.is_empty()&&ui.add_enabled(!preview,egui::Button::new("清理已选范围…")).clicked(){d.confirm_clear=true;}
                });
                ui.weak("空间按已有章节均值估算，没有样本时按每章 12 KiB 预估。只保存有权离线阅读的内容。");
                for (id,(count,total)) in &report.books{
                    if let Some(b)=self.shelf.book(id){
                        ui.label(format!("{}  ·  已有 {count} / {total} 章",b.title));
                    }
                }
                if d.confirm_clear{
                    ui.horizontal_wrapped(|ui|{
                        ui.label(format!("将移除所选范围内 {} 章的本机正文。书目、目录、进度、笔记和原文件都会保留。",report.ready.len()));
                        if ui.button("保留").clicked(){d.confirm_clear=false;}
                        if ui.button("确认清理").clicked(){commit=Some(true);}
                    });
                }
            }
        });
        if plan {
            self.plan(ui.ctx());
        }
        if let Some(clear) = commit {
            self.confirm_cache(clear);
            ui.ctx().request_repaint();
        }
    }
}

fn spans(mut indices: Vec<usize>) -> String {
    indices.sort_unstable();
    let mut labels = Vec::new();
    let mut at = 0;
    while let Some(&start) = indices.get(at) {
        let mut last = start;
        at += 1;
        while indices.get(at) == Some(&(last + 1)) {
            last += 1;
            at += 1;
        }
        labels.push(if last == start {
            start.to_string()
        } else {
            format!("{start}–{last}")
        });
    }
    labels.join("、")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shared::Store;
    #[test]
    fn verified_offline_inventory_skips_valid_chapters_and_retries_missing_and_corrupt() {
        let mut store = Store::memory();
        let dir = store.dir().join("books");
        let base = Cache::open(&mut store, dir, "books.cache.key.v1")
            .unwrap()
            .child("chapters");
        let mut s = super::super::fixture(6);
        let ids = BTreeSet::from([s.books[0].id.clone()]);
        let cancel = Cancel::default();
        let items = collect(
            &s,
            &ids,
            &Range {
                mode: 3,
                ..Default::default()
            },
        )
        .unwrap();
        base.save(&items[0].key, b"existing", &cancel).unwrap();
        base.save(&items[1].key, b"   ", &cancel).unwrap();
        base.save(&items[2].key, &[0xff, 0xfe], &cancel).unwrap();
        let report = scan(&base, items.clone(), &cancel).unwrap();
        assert_eq!((report.ready.len(), report.missing.len()), (1, 5));
        assert_eq!(report.estimate(), 40);
        assert!(
            work(
                &base,
                &items[0],
                false,
                || panic!("already on disk"),
                &cancel
            )
            .unwrap()
            .1
        );
        let mut q = Queue {
            pending: report.missing.into(),
            ..Default::default()
        };
        let first = q.pending[0].clone();
        q.record(work(
            &base,
            &first,
            false,
            || Err("offline".into()),
            &cancel,
        ));
        while let Some(item) = q.pending.front().cloned() {
            q.record(work(
                &base,
                &item,
                false,
                || Ok("本地合成正文".into()),
                &cancel,
            ));
        }
        assert_eq!(q.completed, 4);
        assert_eq!(q.failed.len(), 1);
        q.retry();
        assert_eq!(q.pending.len(), 1);
        s.serial.work = Some(q);
        let mut restored: Shelf = serde_json::from_slice(&serde_json::to_vec(&s).unwrap()).unwrap();
        let q = restored.serial.work.as_mut().unwrap();
        assert_eq!(q.pending.len(), 1);
        q.record(work(&base, &first, false, || Ok("正文".into()), &cancel));
        let complete = scan(&base, items.clone(), &cancel).unwrap();
        assert_eq!((complete.ready.len(), complete.missing.len()), (6, 0));
        s.rules[0].enabled = false;
        assert!(readable(&base, &items[5].key).is_some());
        assert!(work(
            &base,
            &items[4],
            true,
            || panic!("cleanup must stay offline"),
            &cancel
        )
        .is_ok());
        assert_eq!(scan(&base, items.clone(), &cancel).unwrap().ready.len(), 5);
        assert_eq!(base.read(&items[0].key, 100).unwrap(), b"existing");
        assert!(base
            .child("covers")
            .discard_chapter(&items[0].key, &cancel)
            .is_err());
        assert!(base.discard_chapter("invalid", &cancel).is_err());
        assert_eq!(s.books[0].web.as_ref().unwrap().list.len(), 6);
    }

    #[test]
    fn scope_is_inclusive_and_stale_plans_cannot_clear_another_copy() {
        let mut s = super::super::fixture(18);
        s.books[0].position.page = 13;
        let ids = BTreeSet::from([s.books[0].id.clone()]);
        let r = Range {
            mode: 4,
            first: 5,
            last: 8,
        };
        let items = collect(&s, &ids, &r).unwrap();
        assert_eq!(
            items.iter().map(|i| i.index).collect::<Vec<_>>(),
            vec![4, 5, 6, 7]
        );
        assert_eq!(collect(&s, &ids, &Range::default()).unwrap().len(), 5);
        assert_eq!(spans(vec![2, 3, 5, 6, 7, 9]), "2–3、5–7、9");
        let mut b = Books {
            shelf: s,
            ..Default::default()
        };
        b.tracker.cache.report = Some(Report {
            ready: items.clone(),
            ..Default::default()
        });
        b.confirm_cache(true);
        assert!(b.shelf.serial.work.is_none());
        b.tracker.cache.confirm_clear = true;
        b.shelf.books[0].web.as_mut().unwrap().list.swap(4, 8);
        b.confirm_cache(true);
        assert!(b.shelf.serial.work.is_none());
        assert!(b.tracker.cache.report.is_none());
        let mut d = Desk {
            run: true,
            ..Default::default()
        };
        d.pause();
        assert!(!d.busy());
    }
}
