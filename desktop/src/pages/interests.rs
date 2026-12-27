//! Native interests gallery. Public sources are read only after an explicit request.
mod catalog;
mod history;
mod import;
mod inbox;
mod model;
mod transfer;
mod views;

#[cfg(test)]
mod tests;

use crate::pages::blog::TopicEntry;
use crate::shared::{now_ms, Context, Store};
use chrono::{Datelike, Local, NaiveDate};
use egui::{RichText, Ui};
use history::History;
pub(crate) use import::repo_valid;
use model::*;
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::mpsc,
    time::Duration,
};
use transfer::{MODULE, SCOPE};

const KEY: &str = "interests.atlas.v1";
const RETRIES: &str = "interests.retries.v1";

#[derive(Default, PartialEq, Eq, Clone, Copy, Hash)]
enum Shelf {
    #[default]
    Saved,
    Discover,
    News,
    Time,
}
#[derive(Default, PartialEq, Eq, Clone, Copy, Hash)]
enum View {
    #[default]
    Main,
    Add,
    Preview,
    Sources,
    Edit,
}
#[derive(Default, PartialEq, Eq, Clone, Copy)]
enum Source {
    #[default]
    Local,
    Github,
    Bili,
}

#[derive(Default, PartialEq, Eq, Clone)]
struct Filter {
    query: String,
    origin: Option<Origin>,
    topic: String,
    year: Option<i32>,
    month: Option<u32>,
    imported: bool,
    oldest: bool,
    missing: bool,
    visible_dates: bool,
}

impl Filter {
    fn apply<'a>(&self, space: &'a Space, history: &History, global: &str) -> Vec<&'a Item> {
        let term = self.query.trim().to_lowercase();
        let global = global.trim().to_lowercase();
        let today = Local::now().date_naive();
        let mut matches = space
            .rows
            .values()
            .filter(|row| {
                let theme = history.themes.get(&row.key).map_or("", String::as_str);
                let date = row.stamp(self.imported);
                self.origin.is_none_or(|o| o == row.origin)
                    && (!self.missing || row.missing)
                    && (!self.visible_dates
                        || (!space.hidden.contains(theme) && row.saved.is_some_and(|d| d <= today)))
                    && self.year.is_none_or(|y| date.map_or(0, |d| d.year()) == y)
                    && self
                        .month
                        .is_none_or(|m| date.is_some_and(|d| d.month() == m))
                    && (self.topic.is_empty()
                        || self.topic == theme
                        || (!self.visible_dates
                            && (row.topics.contains(&self.topic)
                                || row.folders.contains(&self.topic))))
                    && row.matches(&term, theme)
                    && row.matches(&global, theme)
            })
            .collect::<Vec<_>>();
        matches.sort_by_cached_key(|item| {
            let stamp = item.stamp(self.imported);
            let key = stamp.map_or(0, |d| d.num_days_from_ce() as i64);
            let sign = if self.oldest { 1 } else { -1 };
            (
                stamp.is_none(),
                key * sign,
                item.imported.saturating_mul(sign),
            )
        });
        matches
    }
}

struct Review {
    batch: Batch,
    existing: BTreeSet<String>,
    selected: BTreeSet<String>,
    missing: usize,
    search: String,
    page: usize,
}

impl Review {
    fn new(batch: Batch, atlas: &Atlas) -> Self {
        let mut existing = BTreeSet::new();
        let mut missing = 0;
        if let Some(space) = batch.target(atlas) {
            let index = Index::of(&space.rows);
            existing = batch
                .rows
                .values()
                .filter(|item| index.find(&space.rows, item).is_some())
                .map(|item| item.key.clone())
                .collect();
            if batch.user.is_some() && !batch.report.partial() {
                let now = Index::of(&batch.rows);
                missing = space
                    .rows
                    .values()
                    .filter(|item| {
                        starred(item) && !item.missing && now.find(&batch.rows, item).is_none()
                    })
                    .count();
            }
        }
        Self {
            existing,
            selected: batch.rows.keys().cloned().collect(),
            missing,
            batch,
            search: String::new(),
            page: 0,
        }
    }
}

struct Detail {
    item: Item,
    prior: Option<Item>,
    topics: String,
    remove: bool,
}

enum Task {
    Paste(String),
    File(std::path::PathBuf),
    Collect(String, bool),
    Discover(String, bool),
    Releases(Vec<Item>),
}

enum Event {
    Preview(Batch),
    Found(Vec<Item>, String),
    Checked(BTreeMap<String, Release>, String),
}

impl Task {
    fn run(
        self,
        mut cancel: tokio::sync::oneshot::Receiver<()>,
        progress: mpsc::Sender<usize>,
    ) -> Result<Event, String> {
        let now = now_ms();
        match self {
            Self::Paste(s) => return import::parse(&s, now).map(Event::Preview),
            Self::File(path) => return import::read_file(&path, now).map(Event::Preview),
            _ => {}
        }
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| "无法启动请求")?;
        let client = catalog::client()?;
        let mut request = 0;
        let mut stopped = false;
        let mut get = |url: &str, stars: bool| {
            if stopped {
                return Err("已取消".into());
            }
            request += 1;
            let _ = progress.send(request);
            runtime.block_on(async {
                tokio::select! {
                    biased;
                    _=&mut cancel=>{stopped=true;Err("已取消".into())},
                    result=catalog::fetch(&client,url,stars)=>result,
                }
            })
        };
        match self {
            Self::Collect(key, github) => {
                catalog::collect(&key, github, now, &mut get).map(Event::Preview)
            }
            Self::Discover(query, recent) => {
                catalog::discover(&query, recent, now, &mut get).map(|rows| {
                    Event::Found(
                        rows,
                        format!(
                            "{} · {}",
                            query.trim(),
                            if recent {
                                "最近推送"
                            } else {
                                "星标最多"
                            }
                        ),
                    )
                })
            }
            Self::Releases(rows) => {
                let (updates, summary) = catalog::releases(&rows, &mut get);
                Ok(Event::Checked(updates, summary))
            }
            _ => unreachable!("local imports returned above"),
        }
    }
}

struct Job {
    rx: mpsc::Receiver<Result<Event, String>>,
    progress: mpsc::Receiver<usize>,
    step: usize,
    // Dropping the sender wakes the network task and discards all late results.
    _cancel: tokio::sync::oneshot::Sender<()>,
}

#[derive(Default)]
pub struct Interests {
    atlas: Atlas,
    history: History,
    board: inbox::Board,
    retries: BTreeMap<String, BTreeMap<String, i64>>,
    today: Option<NaiveDate>,
    loaded: bool,
    preview_mode: bool,
    blocked: bool,
    shelf: Shelf,
    view: View,
    source: Source,
    paste: String,
    user: String,
    folder: String,
    review: Option<Review>,
    detail: Option<Detail>,
    filter: Filter,
    advanced: bool,
    cards: bool,
    page: usize,
    query: String,
    recent: bool,
    found: Option<(Vec<Item>, String)>,
    year: Option<i32>,
    month: Option<(i32, u32)>,
    profile_page: usize,
    message: String,
    job: Option<Job>,
    topic_entry: Option<TopicEntry>,
}

impl Interests {
    pub(crate) fn take_topic_entry(&mut self) -> Option<TopicEntry> {
        self.topic_entry.take()
    }

    fn open_topics(&mut self, cx: &mut Context<'_>, entry: TopicEntry) {
        if cx.store.enabled("blog") {
            self.topic_entry = Some(entry);
            cx.navigate = Some("blog".into());
        } else {
            self.message = "选题工作台使用博客登录，请先在设置中开启博客工作室。".into();
        }
    }

    fn refresh(&mut self, store: &mut Store) {
        let space = self.atlas.active();
        let today = Local::now().date_naive();
        self.today = Some(today);
        self.history = History::of(space, today);
        if space.rows.is_empty() {
            store.summary(MODULE, "添加收藏", "粘贴分享链接或导入公开收藏夹");
            return;
        }
        let updates = space.rows.values().filter(|row| row.fresh()).count();
        let detail = match (self.history.dated, updates) {
            (0, 0) => "浏览项目、视频和笔记".to_owned(),
            (0, n) => format!("{n} 个新版本"),
            (n, 0) => format!("{n} 条已收录到时光"),
            (n, m) => format!("{n} 条有日期  ·  {m} 个新版本"),
        };
        store.summary(MODULE, &format!("{} 条收藏", space.rows.len()), &detail);
    }

    fn load(&mut self, store: &mut Store) -> Result<(), String> {
        self.loaded = true;
        self.preview_mode = store.is_preview();
        if let Some(raw) = store.get::<serde_json::Value>(KEY) {
            let atlas: Atlas =
                serde_json::from_value(raw).map_err(|_| "收藏格式不兼容，已保护旧档")?;
            atlas.validate()?;
            self.atlas = atlas;
        }
        self.retries = store.get(RETRIES).unwrap_or_default();
        self.board = inbox::Board::load(store, &self.atlas);
        store.put(SCOPE, &transfer::scope(&self.atlas.current))?;
        self.refresh(store);
        Ok(())
    }

    fn commit(&mut self, store: &mut Store, next: Atlas, local: bool) -> Result<(), String> {
        next.validate()?;
        if serde_json::to_vec(&next).map_err(|_| "无法编码收藏")?.len() > 20 * 1024 * 1024 {
            return Err("已达 20 MiB 容量上限，旧收藏保留".into());
        }
        let switched = next.current != self.atlas.current;
        if switched {
            store.put(SCOPE, &"")?;
        }
        store.put(KEY, &next)?;
        let old = std::mem::replace(&mut self.atlas, next);
        if switched {
            self.board = inbox::Board::load(store, &self.atlas);
            // The first Stars import can replace the anonymous space.
            if !self.atlas.spaces.contains_key(&old.current) {
                inbox::Board::remove_space(store, &old.current)?;
            }
        } else {
            self.board.retarget(self.atlas.active());
        }
        self.refresh(store);
        if switched {
            store.put(SCOPE, &transfer::scope(&self.atlas.current))?;
        }
        if local {
            transfer::publish(store, &old, &self.atlas)?;
        }
        store.flush()
    }

    fn start(&mut self, task: Task) {
        if self.preview_mode && !matches!(task, Task::Paste(_)) {
            self.message = "合成预览只支持粘贴清单".into();
            return;
        }
        if self.job.is_some() {
            return;
        }
        let (tx, rx) = mpsc::channel();
        let (send, progress) = mpsc::channel();
        let (cancel, listener) = tokio::sync::oneshot::channel();
        self.message.clear();
        self.job = Some(Job {
            rx,
            progress,
            step: 0,
            _cancel: cancel,
        });
        std::thread::spawn(move || {
            let _ = tx.send(task.run(listener, send));
        });
    }

    fn finish(&mut self, store: &mut Store, event: Event) -> Result<(), String> {
        match event {
            Event::Preview(batch) => {
                let preview = Review::new(batch, &self.atlas);
                if preview.batch.rows.is_empty() && preview.missing == 0 {
                    return Err(if preview.batch.report.gap.is_empty() {
                        "未找到公开收藏，原有记录保留".into()
                    } else {
                        preview.batch.report.gap
                    });
                }
                self.review = Some(preview);
                self.view = View::Preview;
            }
            Event::Found(rows, label) => self.found = Some((rows, label)),
            Event::Checked(updates, summary) => {
                let mut next = self.atlas.clone();
                let space = next.edit();
                space.update_info = summary;
                space.checked = Some(now_ms());
                for (key, value) in updates {
                    if let Some(item) = space.rows.get_mut(&key) {
                        item.release = Some(value);
                    }
                }
                self.commit(store, next, true)?;
            }
        }
        Ok(())
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.loaded {
            if let Err(e) = self.load(cx.store) {
                self.message = e;
                self.blocked = true;
                cx.store.remove(SCOPE);
            }
        }
        if self.blocked {
            return;
        }
        if self.today != Some(Local::now().date_naive()) {
            self.refresh(cx.store);
        }
        if let Some(job) = &mut self.job {
            if let Some(n) = job.progress.try_iter().last() {
                job.step = n;
            }
            let event = match job.rx.try_recv() {
                Ok(event) => Some(event),
                Err(mpsc::TryRecvError::Empty) => None,
                Err(mpsc::TryRecvError::Disconnected) => Some(Err("读取中断，请重试".into())),
            };
            if let Some(result) = event {
                self.job = None;
                if let Err(e) = result.and_then(|event| self.finish(cx.store, event)) {
                    self.message = e;
                }
            } else {
                ctx.request_repaint_after(Duration::from_millis(100));
            }
        }
        self.board_tick(ctx, cx.store);
        let incoming = cx.store.take_incoming(MODULE);
        if !incoming.is_empty() {
            if let Err(e) = self.receive(cx.store, incoming) {
                self.message = e;
            }
        }
    }

    // Store keeps the latest row for each id. Record only its version, so a retry
    // cannot overwrite edits made after this failed delivery.
    fn receive(
        &mut self,
        store: &mut Store,
        incoming: Vec<crate::shared::Change>,
    ) -> Result<(), String> {
        let user = self.atlas.current.clone();
        let mut waiting = self.retries.remove(&user).unwrap_or_default();
        for c in &incoming {
            waiting.remove(&c.id);
        }
        let mut next = self.atlas.clone();
        let applied = transfer::apply(&mut next, &incoming, now_ms());
        if applied > 0 {
            self.message = match self.commit(store, next, false) {
                Ok(()) => format!("已接收 {applied} 条收藏变更"),
                Err(error) => {
                    for c in incoming {
                        waiting.insert(c.id, c.modified_ms);
                    }
                    format!("同步收藏写入失败 · {error}")
                }
            };
            if let Some(previous) = self.review.take() {
                let mut updated = Review::new(previous.batch, &self.atlas);
                updated.selected = previous.selected;
                updated.search = previous.search;
                updated.page = previous.page;
                self.review = Some(updated);
            }
        }
        if !waiting.is_empty() {
            self.retries.insert(user, waiting);
        }
        if self.retries.is_empty() {
            store.remove(RETRIES);
        } else {
            store.put(RETRIES, &self.retries)?;
        }
        store.flush()
    }

    fn retry(&mut self, store: &mut Store) -> Result<(), String> {
        let Some(waiting) = self.retries.remove(&self.atlas.current) else {
            return Ok(());
        };
        let incoming = store
            .snapshot(MODULE)
            .into_iter()
            .filter(|c| waiting.get(&c.id) == Some(&c.modified_ms))
            .collect::<Vec<_>>();
        if incoming.is_empty() {
            self.message = "已跳过被新版本替代的记录".into();
        }
        self.receive(store, incoming)
    }

    pub fn back(&mut self) -> bool {
        if self.job.take().is_some() {
            self.message = "已取消".into();
            return true;
        }
        self.message.clear();
        if let Some(edit) = self.detail.as_mut().filter(|e| e.remove) {
            edit.remove = false;
            return true;
        }
        match self.view {
            View::Main if self.shelf != Shelf::Saved => self.shelf = Shelf::Saved,
            View::Main => return self.board.back(),
            View::Preview => {
                self.review = None;
                self.view = View::Add;
            }
            _ => {
                self.detail = None;
                self.view = View::Main;
            }
        }
        true
    }

    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        *self = Self::default();
        cx.store.remove(SCOPE);
    }

    fn reset_browser(&mut self) {
        self.shelf = Shelf::Saved;
        self.view = View::Main;
        self.filter = Filter::default();
        self.advanced = false;
        self.page = 0;
        self.profile_page = 0;
        self.year = None;
        self.month = None;
        self.review = None;
        self.detail = None;
        self.found = None;
        self.query.clear();
        self.user.clear();
        self.folder.clear();
        self.paste.clear();
    }

    fn save_review(&mut self, store: &mut Store) -> Result<(), String> {
        let review = self.review.as_ref().ok_or("请重新预览")?;
        let count = review.selected.len();
        if count == 0 && (!review.batch.rows.is_empty() || review.missing == 0) {
            return Err("请至少选择一项".into());
        }
        let mut next = self.atlas.clone();
        let matched = review.selected.intersection(&review.existing).count();
        review.batch.apply(&mut next, &review.selected);
        self.commit(store, next, true)?;
        self.reset_browser();
        self.message = format!(
            "新增 {} 条  ·  合并 {matched} 条  ·  保留原有备注和专题",
            count - matched
        );
        Ok(())
    }

    fn edit(&mut self, item: Item) {
        let prior = Index::of(&self.atlas.active().rows)
            .find(&self.atlas.active().rows, &item)
            .cloned();
        let item = prior.clone().unwrap_or(item);
        self.detail = Some(Detail {
            topics: item.topics.iter().cloned().collect::<Vec<_>>().join("，"),
            prior,
            item,
            remove: false,
        });
        self.view = View::Edit;
        self.message.clear();
    }

    fn save_item(&mut self, store: &mut Store, remove: bool) -> Result<(), String> {
        let detail = self.detail.as_ref().ok_or("请重新打开条目")?;
        let mut next = self.atlas.clone();
        let rows = &mut next.edit().rows;
        let mut item = detail.item.clone();
        let mut index = Index::of(rows);
        if detail.prior.as_ref() != index.find(rows, &item) {
            return Err("收藏已在其他设备更新，请返回后重新打开".into());
        }
        if remove {
            rows.remove(&item.key);
        } else {
            item.topics = detail
                .topics
                .split([',', '，'])
                .map(|s| limit(s, 80))
                .filter(|s| !s.is_empty())
                .take(60)
                .collect();
            item.custom = limit(&item.custom, 180);
            if detail.prior.is_some() {
                rows.insert(item.key.clone(), item);
            } else {
                item.saved = Some(Local::now().date_naive());
                item.imported = now_ms();
                index.merge(rows, item);
            }
        }
        self.commit(store, next, true)?;
        self.detail = None;
        self.view = View::Main;
        self.message = if remove {
            "已从收藏移除，原平台不变"
        } else {
            "已保存到本机"
        }
        .into();
        Ok(())
    }

    fn shelf_tabs(&mut self, ui: &mut Ui) {
        egui::Frame::new()
            .fill(ui.visuals().window_fill())
            .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
            .inner_margin(4)
            .corner_radius(10)
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing.x = 3.;
                ui.horizontal_wrapped(|ui| {
                    for (shelf, label) in [
                        (Shelf::Saved, "收藏"),
                        (Shelf::Discover, "发现"),
                        (Shelf::News, "动态"),
                        (Shelf::Time, "时光"),
                    ] {
                        if ui.selectable_value(&mut self.shelf, shelf, label).changed() {
                            self.message.clear();
                        }
                    }
                });
            });
    }

    fn saved_columns(&mut self, ui: &mut Ui, cx: &mut Context<'_>) -> Result<(), String> {
        let size = ui.available_size();
        let width = (size.x * 0.40).clamp(396., 630.);
        ui.horizontal_top(|ui| {
            ui.spacing_mut().item_spacing.x = 12.;
            let layout = egui::Layout::top_down(egui::Align::Min);
            ui.allocate_ui_with_layout(egui::vec2(width, size.y), layout, |ui| {
                ui.set_width(width);
                crate::scroll::vertical()
                    .id_salt(("interest-github", &self.atlas.current))
                    .auto_shrink([false, false])
                    .show(ui, |ui| self.github_panel(ui, cx.store))
                    .inner
            })
            .inner?;
            let remaining = ui.available_size();
            ui.allocate_ui_with_layout(remaining, layout, |ui| {
                ui.set_width(remaining.x);
                crate::scroll::vertical()
                    .id_salt(("interest", self.shelf, self.view))
                    .auto_shrink([false, false])
                    .show(ui, |ui| self.saved(ui, cx.query, cx.store))
                    .inner
            })
            .inner
        })
        .inner
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let wide = ui.available_width() >= 835.;
        ui.horizontal_wrapped(|ui| {
            if self.view != View::Main && ui.button("返回").clicked() {
                self.back();
            }
            let title = match self.view {
                View::Main => "兴趣馆",
                View::Sources => "来源与空间",
                View::Add => "存入收藏",
                View::Preview => "预览清单",
                View::Edit => "收藏详情",
            };
            ui.label(RichText::new(title).size(24.).strong());
            if wide && !self.blocked && self.view == View::Main {
                ui.add_enabled_ui(self.job.is_none(), |ui| self.shelf_tabs(ui));
            }
            if !self.blocked && self.view == View::Main && self.job.is_none() {
                ui.add_space(8.0);
                if (self.shelf != Shelf::Saved || !self.atlas.active().rows.is_empty())
                    && views::action(ui, "＋ 添加收藏", true)
                {
                    self.open_add(Source::Local);
                }
                if ui.button("来源与空间").clicked() {
                    self.view = View::Sources;
                }
                if self.shelf == Shelf::Saved && ui.button("选题工作台").clicked() {
                    self.open_topics(cx, TopicEntry::Board);
                }
            }
            if self.view == View::Edit && self.job.is_none() {
                if let Some(detail) = self.detail.as_ref().filter(|d| {
                    !d.remove
                        && d.prior.is_some()
                        && d.item.origin == Origin::Github
                        && !d.item.missing
                        && repo_valid(&d.item.title)
                        && d.item.url == format!("https://github.com/{}", d.item.title)
                }) {
                    if ui
                        .button("带到选题工作台")
                        .on_hover_text("仅带入此仓库名。收藏、专题和本机备注不会上传。")
                        .clicked()
                    {
                        let repo = detail.item.title.clone();
                        self.open_topics(cx, TopicEntry::Star(repo));
                    }
                }
            }
        });
        ui.add_space(10.0);
        if !self.message.is_empty() {
            ui.label(&self.message);
            ui.add_space(6.0);
        }
        if self.blocked {
            if ui.button("重新读取").clicked() {
                *self = Self::default();
            }
            return;
        }
        if self.job.is_none()
            && self.retries.contains_key(&self.atlas.current)
            && ui.button("重试未写入的收藏").clicked()
        {
            if let Err(e) = self.retry(cx.store) {
                self.message = e;
            }
        }
        if let Some(job) = &self.job {
            let n = job.step;
            ui.horizontal_wrapped(|ui| {
                ui.spinner();
                ui.label(if n == 0 {
                    "正在读取".into()
                } else {
                    format!("正在读取第 {n} 项")
                });
                if ui.button("停止").clicked() {
                    self.back();
                }
            });
        }
        let busy = self.job.is_some();
        ui.add_enabled_ui(!busy, |ui| {
            if !wide && self.view == View::Main {
                self.shelf_tabs(ui);
                ui.add_space(5.);
            }
            if self.view == View::Main
                && self.shelf == Shelf::Saved
                && self.board.expanded()
                && ui.available_width() >= 1010.
                && !self.atlas.active().rows.is_empty()
            {
                if let Err(error) = self.saved_columns(ui, cx) {
                    self.message = error;
                }
                return;
            }
            crate::scroll::vertical()
                .auto_shrink([false, false])
                .id_salt(("interest", self.shelf, self.view))
                .show(ui, |ui| {
                    ui.spacing_mut().item_spacing.y = 8.0;
                    let result = match self.view {
                        View::Add => self.add(ui),
                        View::Preview => self.preview(ui, cx.store),
                        View::Sources => self.sources(ui, cx.store),
                        View::Edit => self.detail(ui, cx.store),
                        View::Main => match self.shelf {
                            Shelf::Saved => self
                                .github_panel(ui, cx.store)
                                .and_then(|_| self.saved(ui, cx.query, cx.store)),
                            Shelf::Discover => self.discover(ui),
                            Shelf::News => self.news(ui, cx.store),
                            Shelf::Time => self.time(ui, cx.store),
                        },
                    };
                    if let Err(e) = result {
                        self.message = e;
                    }
                    ui.add_space(16.0);
                });
        });
        if self.shelf != Shelf::Saved || self.view != View::Main {
            self.board.leave();
        }
        if self.job.is_some() {
            ui.ctx().request_repaint_after(Duration::from_millis(60));
        }
    }
}
