//! Native bookshelf. File bytes stay on this machine, while book metadata
//! and progress have separate sync identities shared with Android.
mod catalog;
mod content;
mod discovery;
mod editions;
mod imports;
pub(crate) mod markup;
mod reader;
mod serial;
mod shelf_ui;
mod sources;
pub(crate) mod speech;
mod subscriptions;
pub(crate) use content::{decode, digest, read_binary};
pub(crate) mod runtime;
mod state;

mod journal;
mod kindle;
mod pdf;
mod receive;
mod text;

use crate::shared::{now_ms, Context};
use catalog::{GroupRule, Hit, Serial, Source};
use content::Document;
use egui::{Align, Color32, Layout, RichText, Ui};
use reader::{trim_title, Session};
use runtime::{accent, action, address, get, surface, tabs, Cache, Cancel, Job, Picture, Pictures};
use state::{Book, Changes, Shelf};
use std::{collections::BTreeSet, path::Path, time::Duration};

#[derive(Default, PartialEq, Clone, Copy)]
enum Tab {
    #[default]
    Shelf,
    Journal,
    Search,
    Sources,
    Lists,
    Updates,
    Audio,
    Imports,
}

enum Event {
    Imports(Vec<Book>, usize),
    Jacket(String, String),
    Folder(shelf_ui::Folder),
    Review(imports::Review),
    LibraryBook(Book),
    Read(String, Document),
    Chapters(String, Vec<(usize, Vec<String>)>),
    Sources(Vec<Source>, usize),
    Inspect(Source, Book),
    TrialSaved,
    EditionSaved,
}

#[derive(Default)]
pub struct Books {
    shelf: Shelf,
    tracker: serial::Desk,
    cache: Option<Cache>,
    initialized: bool,
    invalid: bool,
    receiver: receive::Receiver,
    changes: Changes,
    previous_save: i64,
    journal: journal::Desk,
    reader: Option<Session>,
    job: Option<Job<Event>>,
    loading_page: Option<usize>,
    task: String,
    message: String,
    tab: Tab,
    rack: shelf_ui::Organizer,
    imports: imports::Desk,
    pending_removal: Option<String>,
    pictures: Pictures,
    rule_input: String,
    rule_group: String,
    new_rule: GroupRule,
    source_query: String,
    preview: Vec<Source>,
    selected: BTreeSet<String>,
    search_term: String,
    results: Vec<Hit>,
    discovery: discovery::Desk,
    subs: subscriptions::Desk,
    trial: Option<Book>,
    switching: Option<editions::Desk>,
    source_group: String,
    organizer: sources::Organizer,
    remove_source: Option<String>,
    show_import: bool,
    direct: String,
    source_page: usize,
}

impl Books {
    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.initialized {
            self.initialized = true;
            match Cache::open(cx.store, cx.store.dir().join("books"), "books.cache.key.v1") {
                Ok(cache) => {
                    cache.reap_received();
                    self.cache = Some(cache);
                }
                Err(e) => {
                    self.invalid = true;
                    self.message = e;
                    return;
                }
            }
            if let Some(data) = cx.store.get::<Shelf>("books.state.v1") {
                self.shelf = data;
                self.discovery.scope = self.shelf.search_scope.clone();
            } else if cx
                .store
                .get::<serde_json::Value>("books.state.v1")
                .is_some()
            {
                self.invalid = true;
                self.message = "当前书房格式无法识别，已保留原资料".into();
            }
            self.changes.dirty = true;
        }
        if self.invalid {
            return;
        }
        self.pictures.tick(ctx);
        self.poll_lists(ctx, cx.store.is_preview());
        self.poll_search(ctx, cx.store.is_preview());
        self.serial_tick(ctx, cx.store.is_preview());
        for change in cx.store.take_incoming("books") {
            let id = change.id.strip_prefix("position-").map(str::to_owned);
            match self.shelf.accept(change) {
                Ok(true) => {
                    self.changes.dirty = true;
                    if let Some((book, reader)) = id
                        .as_ref()
                        .and_then(|id| self.shelf.book(id))
                        .zip(self.reader.as_mut())
                        .filter(|(b, r)| b.id == r.id)
                    {
                        reader.remote(book);
                        self.message = "已接续另一台设备的进度".into();
                    }
                }
                Ok(false) => {}
                Err(msg) => self.message = msg,
            }
        }
        if let Some(done) = self.job.as_ref().and_then(Job::poll) {
            self.job = None;
            let chapter = self.loading_page.take();
            self.task.clear();
            match done {
                Err(e) => {
                    self.message = e;
                    if let Some(reader) = self.reader.as_mut().filter(|r| Some(r.page) == chapter) {
                        reader.failed = true;
                    }
                }
                Ok(event) => self.completed(event),
            }
        }
        self.receive_tick(ctx, cx.store);
        let now = now_ms();
        if self.changes.dirty && now - self.previous_save > 300 {
            self.save(cx);
        } else if self.changes.dirty {
            ctx.request_repaint_after(Duration::from_millis(350));
        }
        if self.job.is_some() {
            ctx.request_repaint_after(Duration::from_millis(180));
        }
    }
    fn save(&mut self, cx: &mut Context<'_>) {
        if self.invalid {
            return;
        }
        self.previous_save = now_ms();
        if let Err(e) = self.changes.save(&self.shelf, cx.store) {
            self.message = e;
        }
    }
    fn start(
        &mut self,
        ctx: &egui::Context,
        name: &str,
        task: impl FnOnce(Cancel) -> Result<Event, String> + Send + 'static,
    ) {
        self.loading_page = None;
        self.job = Some(Job::launch(ctx, task));
        self.task = name.to_owned();
        self.message.clear();
    }
    fn stop(&mut self) {
        self.job = None;
        self.loading_page = None;
        self.task.clear();
    }
    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        self.receiver = Default::default();
        self.journal = Default::default();
        self.stop();
        self.close_book();
        self.pictures.reset();
        self.rack = Default::default();
        self.imports = Default::default();
        self.tracker = Default::default();
        self.subs = Default::default();
        self.discovery = Default::default();
        self.organizer = Default::default();
        self.source_group.clear();
        self.results.clear();
        self.trial = None;
        self.save(cx);
    }
    pub fn focused(&self) -> bool {
        self.reader.as_ref().is_some_and(|r| r.focus)
    }
    pub fn leave_page(&mut self) {
        self.receiver = Default::default();
        self.switching = None;
        if let Some(r) = self.reader.as_mut() {
            r.speech.stop();
        }
    }
    fn close_book(&mut self) {
        self.switching = None;
        if let Some(session) = self.reader.take() {
            self.trial = None;
            if let Some(book) = self.shelf.book(&session.id) {
                session.save_on_leave(book, &mut self.changes);
            }
            self.stop();
            self.pictures.reset();
        }
    }
    pub fn back(&mut self) -> bool {
        if self.receiver.open {
            self.receiver = Default::default();
            return true;
        }
        if self.switching.take().is_some() {
            return true;
        }
        if self.tab == Tab::Shelf && self.rack.edit.is_some() && self.task == "准备封面" {
            self.stop();
        }
        if self.pending_removal.take().is_some()
            || (self.tab == Tab::Shelf && self.reader.is_none() && self.rack.back())
        {
            return true;
        }
        if let Some(r) = self.reader.as_mut() {
            if !r.back() {
                self.close_book();
            }
        } else if self.job.is_some() {
            self.stop();
        } else if self.tab == Tab::Imports {
            self.imports = Default::default();
            self.tab = Tab::Shelf;
        } else if (self.tab == Tab::Updates && self.back_serial())
            || (self.tab == Tab::Lists && self.back_list())
            || (self.tab == Tab::Search && self.back_discovery())
            || (self.tab == Tab::Sources && !self.show_import && self.organizer.back())
        {
            return true;
        } else if self.show_import {
            self.show_import = false;
            self.preview.clear();
        } else if self.tab != Tab::Shelf {
            self.tab = Tab::Shelf;
        } else {
            return false;
        }
        true
    }
    fn consume_import(&mut self, mut item: Book) -> bool {
        if let Some(old) = self.shelf.book_mut(&item.id) {
            if old.local() {
                return false;
            }
            old.hash = item.hash;
            old.ext = item.ext;
            old.kind = item.kind;
            old.cover = item.cover;
            self.changes.dirty = true;
            return true;
        }
        if self.shelf.books.len() >= 4096 {
            return false;
        }
        if let Some(p) = self.shelf.orphans.remove(&item.id) {
            item.position = p;
        }
        self.changes.metadata(&item.id);
        self.shelf.books.push(item);
        true
    }
    fn completed(&mut self, event: Event) {
        match event {
            Event::Folder(listing) => self.rack.folder = Some(listing),
            Event::Review(review) => self.imports.review(review),
            Event::LibraryBook(book) => {
                let known = self.shelf.book(&book.id).is_some_and(Book::local);
                self.message = if self.consume_import(book) {
                    "已保存到书架，可继续选择其他书籍"
                } else if known {
                    "书架上已有相同版本，保留原有进度和笔记"
                } else {
                    "书架已满，整理后重试"
                }
                .into();
            }
            Event::Jacket(id, hash) => {
                if let Some(draft) = self.rack.edit.as_mut().filter(|d| d.id == id) {
                    draft.extra.image = hash;
                    draft.extra.art = 0;
                }
            }
            Event::Imports(items, failed) => {
                let total = items.len();
                let mut added = 0;
                for b in items {
                    if self.consume_import(b) {
                        added += 1;
                    }
                }
                self.tab = Tab::Shelf;
                self.show_import = false;
                self.direct.clear();
                self.rack = Default::default();
                self.imports = Default::default();
                self.tracker = Default::default();
                self.subs = Default::default();
                self.discovery = Default::default();
                self.results.clear();
                self.trial = None;
                self.message = format!(
                    "加入 {added} 本，重复或超出容量 {} 本，失败 {failed} 本",
                    total - added
                );
            }
            Event::Read(id, doc) => {
                if let Some(book) = self.shelf.book(&id) {
                    self.reader = Some(Session::open(book, doc));
                    self.shelf.last = id;
                    self.changes.dirty = true;
                    self.pictures.reset();
                }
            }
            Event::Chapters(id, parts) => {
                if let Some(r) = self.reader.as_mut().filter(|r| r.id == id) {
                    let count = parts.len();
                    for (i, lines) in parts {
                        if let Some(ch) = r.doc.chapters.get_mut(i) {
                            ch.lines = lines;
                        }
                    }
                    if count > 1 {
                        self.message = format!("已缓存 {count} 节");
                    }
                }
            }
            Event::Sources(list, n) => {
                self.message = format!(
                    "兼容 {} 个，跳过 {n} 个重复、不安全或需要脚本的书源",
                    list.len()
                );
                self.selected = list.iter().map(|s| s.base.clone()).collect();
                self.preview = list;
                self.show_import = true;
            }
            Event::Inspect(s, b) => self.inspect_book(s, b),
            Event::TrialSaved => self.message = "已加入书架并保存试读章节".into(),
            Event::EditionSaved => {}
        }
    }
    fn open(&mut self, ctx: &egui::Context, cx: &mut Context<'_>, id: &str) {
        let Some(book) = self.shelf.book(id) else {
            return;
        };
        self.message.clear();
        if let Some(web) = &book.web {
            self.reader = Some(Session::open(book, web.doc()));
            self.shelf.last = id.into();
            self.changes.dirty = true;
        } else if book.has_file() {
            let Some(cache) = self.cache.clone() else {
                return;
            };
            let key = id.to_owned();
            let hash = book.hash.clone();
            let ext = book.ext.clone();
            let profile = book.text.clone();
            self.start(ctx, "打开书籍", move |cancel| {
                let bytes = cache.read(&hash, content::FILE_LIMIT)?;
                cancel.check()?;
                if digest(&bytes) != hash {
                    return Err("原书内容不匹配，请重新导入".into());
                }
                if text::applies(&ext) {
                    let doc = profile.open(bytes, &ext, &cancel)?;
                    return Ok(Event::Read(key, doc));
                }
                let mut document = content::parse(&bytes, &ext)?;
                if document.pdf.is_none()
                    && document.chapters.iter().any(|p| !p.pictures.is_empty())
                {
                    document.archive = Some(std::sync::Arc::new(bytes));
                }
                Ok(Event::Read(key, document))
            });
        } else {
            self.message = "书目和进度已接收。请选择同一份原书，校验后会自动接续。".into();
            self.import_files(ctx, cx, Some(id.into()));
        }
    }
    fn import_files(
        &mut self,
        ctx: &egui::Context,
        _cx: &mut Context<'_>,
        expected: Option<String>,
    ) {
        let Some(paths) = rfd::FileDialog::new()
            .add_filter("书籍", content::EXTENSIONS)
            .pick_files()
        else {
            return;
        };
        if paths.is_empty() {
            return;
        }
        if paths.len() > 40 || expected.is_some() && paths.len() != 1 {
            self.message = "补齐原书请选择一个文件，普通导入一次最多 40 个".into();
            return;
        }
        self.import_paths(ctx, paths, expected);
    }

    fn import_paths(
        &mut self,
        ctx: &egui::Context,
        paths: Vec<std::path::PathBuf>,
        expected: Option<String>,
    ) {
        let Some(dir) = self.cache.clone() else {
            return;
        };
        self.start(ctx, "整理书籍", move |cancel| {
            let mut imported = vec![];
            let total = paths.len();
            for path in paths {
                cancel.check()?;
                let name = path.file_name().unwrap_or_default().to_string_lossy();
                let result = if path
                    .symlink_metadata()
                    .is_ok_and(|m| shelf_ui::regular(&m) && m.is_file())
                {
                    content::read_binary(&path, content::FILE_LIMIT)
                } else {
                    Err("请选择普通书籍文件，链接或移动过的文件请重新选择".into())
                }
                .and_then(|bytes| prepare(&dir, &name, &bytes, expected.as_deref(), &cancel));
                match result {
                    Ok(item) => imported.push(item),
                    Err(e) if total == 1 => return Err(e),
                    Err(_) => {}
                }
            }
            let failed = total - imported.len();
            Ok(Event::Imports(imported, failed))
        });
    }
    fn ensure_chapter(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        let Some(r) = self.reader.as_mut() else {
            return;
        };
        let trial = self.trial.is_some();
        let Some(book) = self.trial.as_ref().or_else(|| self.shelf.book(&r.id)) else {
            return;
        };
        let Some(web) = book.web.as_ref() else {
            return;
        };
        let (idx, id) = (r.page, r.id.clone());
        if self.loading_page.is_some_and(|loading| loading != idx) {
            self.job = None;
            self.loading_page = None;
        }
        if self.job.is_some() || r.failed && !r.retry {
            return;
        }
        let mut cache = std::mem::take(&mut r.cache_range);
        if trial && cache > 0 {
            cache = 0;
            self.message = "请先加入书架，再选择离线缓存".into();
        }
        if !r.retry && cache == 0 && !r.doc.chapters[idx].lines.is_empty() {
            return;
        }
        r.retry = false;
        let list = web
            .list
            .iter()
            .enumerate()
            .skip(idx)
            .take(cache.max(1))
            .filter_map(|(i, _)| {
                let (source, url) = book.chapter_target(i)?;
                let src = self
                    .shelf
                    .rules
                    .iter()
                    .find(|s| s.base == source && s.enabled)
                    .cloned();
                Some((i, url.to_owned(), src))
            })
            .collect::<Vec<_>>();
        let Some(base) = self.cache.as_ref().map(|c| c.child("chapters")) else {
            return;
        };
        let preview = cx.store.is_preview();
        self.start(
            ctx,
            if cache > 1 {
                "缓存后续章节"
            } else {
                "读取章节"
            },
            move |cancel| {
                let mut out = vec![];
                for (i, url, src) in list {
                    cancel.check()?;
                    let file = digest(format!("{}\n{url}", id).as_bytes());
                    let text = match base
                        .read(&file, 750_000)
                        .ok()
                        .and_then(|s| String::from_utf8(s).ok())
                        .filter(|s| !s.trim().is_empty())
                    {
                        Some(text) => text,
                        None => {
                            if preview {
                                return Err("预览中不访问在线书源".into());
                            }
                            let text = src
                                .as_ref()
                                .ok_or("本章尚未缓存，原书源未启用")?
                                .chapter(&url, &cancel)?;
                            if !trial {
                                base.save(&file, text.as_bytes(), &cancel)?;
                            }
                            text
                        }
                    };
                    out.push((i, text.lines().flat_map(content::split_lines).collect()));
                }
                Ok(Event::Chapters(id, out))
            },
        );
        self.loading_page = Some(idx);
    }
    fn book_tabs(&mut self, ui: &mut Ui) {
        tabs(ui).corner_radius(10).show(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing.x = 3.;
                for (tab, name) in [
                    (Tab::Shelf, "我的书架"),
                    (Tab::Journal, "足迹"),
                    (Tab::Search, "找书"),
                    (Tab::Sources, "书源"),
                    (Tab::Lists, "订阅"),
                    (Tab::Updates, "追更与缓存"),
                    (Tab::Audio, "有声书"),
                ] {
                    ui.selectable_value(&mut self.tab, tab, name);
                }
            });
        });
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        self.ui_with_music(ui, cx, None);
    }
    pub(crate) fn ui_with_music(
        &mut self,
        ui: &mut Ui,
        cx: &mut Context<'_>,
        music: Option<&mut crate::pages::music::Music>,
    ) {
        let ctx = ui.ctx().clone();
        if !self.initialized {
            self.tick(&ctx, cx);
        }
        self.follow_journal_mark();
        if self.invalid {
            ui.label(&self.message);
            return;
        }
        if self.receiver.open {
            if let Some(cache) = &self.cache {
                egui::ScrollArea::vertical().show(ui, |ui| {
                    self.receiver.ui(ui, cx.store, cache);
                });
            }
            return;
        }
        if self.job.is_some() {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.weak(&self.task);
                if ui.small_button("取消").clicked() {
                    if self.loading_page.is_some() {
                        if let Some(r) = self.reader.as_mut() {
                            r.failed = true;
                        }
                    }
                    self.stop();
                }
            });
        } else if !self.message.is_empty() {
            ui.horizontal_wrapped(|ui| {
                if ui.small_button("收起").clicked() {
                    self.message.clear();
                }
                ui.weak(&self.message);
            });
        }
        if self.editions_ui(ui, cx.store.is_preview()) {
            return;
        }
        if self.trial.is_some() {
            ui.horizontal_wrapped(|ui| {
                ui.strong("正在试读");
                if ui
                    .add_enabled_ui(self.job.is_none(), |ui| action(ui, "加入并继续阅读"))
                    .inner
                    .clicked()
                {
                    self.keep_trial(&ctx);
                }
                ui.weak("退出试读将放弃临时进度和笔记");
            });
        }
        if let Some(r) = self.reader.as_mut() {
            let Shelf {
                books, preferences, ..
            } = &mut self.shelf;
            let leave = if let Some(b) = self.trial.as_mut() {
                let mut temporary = Changes::default();
                let leave = r.ui(
                    ui,
                    b,
                    preferences,
                    &mut self.pictures,
                    &mut temporary,
                    cx.store.is_preview(),
                );
                self.changes.dirty |= temporary.dirty;
                leave
            } else if let Some(book) = books.iter_mut().find(|v| v.id == r.id) {
                r.ui(
                    ui,
                    book,
                    preferences,
                    &mut self.pictures,
                    &mut self.changes,
                    cx.store.is_preview(),
                )
            } else {
                true
            };
            if leave {
                self.close_book();
            } else {
                self.ensure_chapter(&ctx, cx);
            }
            return;
        }
        let wide = ui.available_width() >= 1060.;
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("书房").size(24.).strong());
            ui.colored_label(accent(ui), format!("{} 本", self.shelf.books.len()));
            if wide {
                self.book_tabs(ui);
            }
            let mut imports = |ui: &mut Ui| {
                if action(ui, "导入书籍").clicked() {
                    self.import_files(&ctx, cx, None);
                }
                if ui
                    .selectable_label(self.tab == Tab::Imports, "更多导入")
                    .clicked()
                {
                    self.tab = Tab::Imports;
                }
                if ui
                    .add_enabled(self.job.is_none(), egui::Button::new("接收手机原书"))
                    .clicked()
                {
                    self.receiver.open = true;
                }
            };
            if wide && ui.available_size_before_wrap().x >= 335. {
                ui.with_layout(Layout::right_to_left(Align::Center), imports);
            } else {
                imports(ui);
            }
        });
        if !wide {
            self.book_tabs(ui);
        }
        ui.add_space(5.);
        match self.tab {
            Tab::Shelf => self.shelf_ui(ui, cx),
            Tab::Journal => self.journal_ui(ui, cx),
            Tab::Search => self.search_ui(ui, cx),
            Tab::Sources => self.source_ui(ui, cx.store.is_preview()),
            Tab::Lists => self.list_ui(ui, cx.store.is_preview()),
            Tab::Updates => self.update_ui(ui, cx),
            Tab::Audio => {
                if let Some(music) = music {
                    music.audiobooks_ui(ui, cx);
                } else {
                    ui.label(
                        "有声书需要同时启用书房和音乐。可在设置中重新启用音乐，续听记录会保留。",
                    );
                }
            }
            Tab::Imports => self.imports_ui(ui, cx),
        }
    }
}

fn prepare(
    dir: &Cache,
    name: &str,
    bytes: &[u8],
    expected: Option<&str>,
    cancel: &Cancel,
) -> Result<Book, String> {
    let path = Path::new(name);
    let ext = path
        .extension()
        .unwrap_or_default()
        .to_string_lossy()
        .to_ascii_lowercase();
    let kind = match ext.as_str() {
        "zip" => "CBZ".into(),
        "htm" => "HTML".into(),
        "markdown" => "MD".into(),
        _ => ext.to_uppercase(),
    };
    let hash = digest(bytes);
    let id = &hash[..32];
    if expected.is_some_and(|v| v != id) {
        return Err("文件内容与选中的书不符，请选择完全相同的原书".into());
    }
    let doc = content::parse(bytes, &ext)?;
    cancel.check()?;
    let source = if doc.title.trim().is_empty() {
        path.file_stem()
            .unwrap_or_default()
            .to_string_lossy()
            .into_owned()
    } else {
        doc.title
    };
    let title: String = source
        .trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(220)
        .collect();
    let author: String = doc
        .author
        .chars()
        .filter(|c| !c.is_control())
        .take(180)
        .collect();
    let book = Book {
        id: id.into(),
        hash,
        ext,
        title,
        author,
        kind,
        cover: doc.cover.unwrap_or_default(),
        added: now_ms(),
        ..Default::default()
    };
    dir.save(&book.hash, bytes, cancel)?;
    let cover = if let Some(pages) = doc.pdf {
        pages.cover()
    } else {
        content::picture(bytes, &book.cover)
    };
    if let Ok(cover) = cover {
        dir.child("covers").save(&book.hash, &cover, cancel)?;
    }
    Ok(book)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shared::Store;
    #[test]
    fn import_reader_progress_and_privacy_survive_desktop_reopen() {
        let mut store = Store::memory();
        let mut cx = Context {
            store: &mut store,
            query: "",
            navigate: None,
            notice: None,
        };
        let ctx = egui::Context::default();
        let mut books = Books::default();
        books.tick(&ctx, &mut cx);
        let cache = books.cache.as_ref().unwrap().clone();
        let data = "第一章 新页\n第一段文字\n第二章 重逢\n末尾文字".as_bytes();
        let book = prepare(&cache, "临时合成书.txt", data, None, &Cancel::default()).unwrap();
        let id = book.id.clone();
        let hash = book.hash.clone();
        assert_eq!(cache.read(&hash, content::FILE_LIMIT).unwrap(), data);
        assert_ne!(
            std::fs::read(cx.store.dir().join("books").join(&hash)).unwrap(),
            data
        );
        assert!(prepare(
            &cache,
            "不匹配.txt",
            b"wrong",
            Some(&id),
            &Cancel::default()
        )
        .is_err());
        assert!(books.consume_import(book.clone()));
        assert!(!books.consume_import(book));
        let frame = |books: &mut Books, cx: &mut Context<'_>, w: f32, events| {
            let raw = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::Vec2::new(w, 610.),
                )),
                events,
                ..Default::default()
            };
            let output = ctx.run(raw, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| books.ui(ui, cx));
            });
            assert!(!output.shapes.is_empty());
        };
        for tab in [Tab::Shelf, Tab::Search, Tab::Sources, Tab::Shelf] {
            books.tab = tab;
            frame(&mut books, &mut cx, 520., vec![]);
        }
        let doc = content::parse(data, "txt").unwrap();
        books.completed(Event::Read(id.clone(), doc));
        frame(&mut books, &mut cx, 810., vec![]);
        frame(
            &mut books,
            &mut cx,
            810.,
            vec![egui::Event::Key {
                key: egui::Key::ArrowRight,
                physical_key: None,
                pressed: true,
                repeat: false,
                modifiers: egui::Modifiers::NONE,
            }],
        );
        assert_eq!(books.reader.as_ref().unwrap().page, 1);
        books.deactivate(&mut cx);
        let pending = cx.store.pending();
        assert!(pending
            .iter()
            .any(|r| r.id == format!("position-{id}") && r.value["page"] == 1));
        assert!(!serde_json::to_string(&pending)
            .unwrap()
            .contains("第一段文字"));
        let mut reopened = Books::default();
        reopened.tick(&ctx, &mut cx);
        assert_eq!(reopened.shelf.book(&id).unwrap().position.page, 1);
        reopened.shelf.book_mut(&id).unwrap().hidden = true;
        reopened.changes.metadata(&id);
        reopened.save(&mut cx);
        assert!(cx
            .store
            .get::<Vec<String>>("books.sync.ids.v1")
            .unwrap()
            .is_empty());
    }
}
