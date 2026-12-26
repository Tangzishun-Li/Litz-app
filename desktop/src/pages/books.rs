//! Native bookshelf. File bytes stay on this machine, while book metadata
//! and progress have separate sync identities shared with Android.
mod catalog;
mod content;
pub(crate) mod markup;
mod reader;
mod sources;
pub(crate) mod speech;
pub(crate) use content::{decode, digest, read_binary};
pub(crate) mod runtime;
mod state;

mod receive;

use crate::shared::{now_ms, Context};
use catalog::{GroupRule, Hit, Serial, Source};
use content::Document;
use egui::{Align, Color32, Layout, RichText, Ui, Vec2};
use reader::{trim_title, Session};
use runtime::{accent, action, address, get, surface, tabs, Cache, Cancel, Job, Picture, Pictures};
use state::{Book, Changes, Shelf};
use std::{collections::BTreeSet, path::Path, time::Duration};

#[derive(Default, PartialEq, Clone, Copy)]
enum Tab {
    #[default]
    Shelf,
    Search,
    Sources,
}

enum Event {
    Imports(Vec<Book>, usize),
    Read(String, Document),
    Chapters(String, Vec<(usize, Vec<String>)>),
    Sources(Vec<Source>, usize),
    Results(Vec<Hit>, usize),
    Follow(Book),
    Updated(String, Serial),
}

#[derive(Default)]
pub struct Books {
    shelf: Shelf,
    cache: Option<Cache>,
    initialized: bool,
    invalid: bool,
    receiver: receive::Receiver,
    changes: Changes,
    previous_save: i64,
    reader: Option<Session>,
    job: Option<Job<Event>>,
    loading_page: Option<usize>,
    task: String,
    message: String,
    tab: Tab,
    search: String,
    group: String,
    favorites: bool,
    archive: bool,
    pending_removal: Option<String>,
    editing: Option<(String, String, String, String)>,
    pictures: Pictures,
    rule_input: String,
    rule_group: String,
    new_rule: GroupRule,
    source_query: String,
    preview: Vec<Source>,
    selected: BTreeSet<String>,
    search_term: String,
    results: Vec<Hit>,
    search_group: String,
    source_group: String,
    remove_source: Option<String>,
    all_sources: bool,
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
        self.stop();
        self.close_book();
        self.pictures.reset();
        self.save(cx);
    }
    pub fn leave_page(&mut self) {
        self.receiver = Default::default();
        if let Some(r) = self.reader.as_mut() {
            r.speech.stop();
        }
    }
    fn close_book(&mut self) {
        if let Some(session) = self.reader.take() {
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
        if self.pending_removal.take().is_some() || self.editing.take().is_some() {
            return true;
        }
        if let Some(r) = self.reader.as_mut() {
            if !r.back() {
                self.close_book();
            }
        } else if self.job.is_some() {
            self.stop();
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
                self.group.clear();
                self.favorites = false;
                self.archive = false;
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
            Event::Results(list, n) => {
                self.message = format!("找到 {} 本，{n} 个书源未能完成搜索", list.len());
                self.results = list;
            }
            Event::Follow(book) => {
                let id = book.id.clone();
                self.consume_import(book);
                if let Some(v) = self.shelf.book(&id) {
                    if let Some(web) = &v.web {
                        self.reader = Some(Session::open(v, web.doc()));
                        self.shelf.last = id;
                        self.tab = Tab::Shelf;
                        self.changes.dirty = true;
                    }
                }
            }
            Event::Updated(id, list) => {
                if let Some(book) = self.shelf.book_mut(&id) {
                    let old = book.web.as_ref().map_or(0, |w| w.list.len());
                    if book
                        .web
                        .as_ref()
                        .is_some_and(|w| w.list.iter().zip(&list.list).all(|(l, r)| l.1 == r.1))
                        && list.list.len() >= old
                    {
                        self.message = format!("目录已更新，新增 {} 节", list.list.len() - old);
                        book.web = Some(list);
                        self.changes.dirty = true;
                    } else {
                        self.message = "章节顺序或来源发生变化，保留现有目录".into();
                    }
                }
            }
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
            self.start(ctx, "打开书籍", move |cancel| {
                let bytes = cache.read(&hash, content::FILE_LIMIT)?;
                cancel.check()?;
                if digest(&bytes) != hash {
                    return Err("原书内容不匹配，请重新导入".into());
                }
                let mut document = content::parse(&bytes, &ext)?;
                if document.chapters.iter().any(|p| !p.pictures.is_empty()) {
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
        let Some(dir) = self.cache.clone() else {
            return;
        };
        self.start(ctx, "整理书籍", move |cancel| {
            let mut imported = vec![];
            let total = paths.len();
            for path in paths {
                cancel.check()?;
                let name = path.file_name().unwrap_or_default().to_string_lossy();
                let result = content::read_binary(&path, content::FILE_LIMIT)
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
        let Some(web) = self.shelf.book(&r.id).and_then(|v| v.web.as_ref()) else {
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
        let cache = std::mem::take(&mut r.cache_range);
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
            .map(|(i, row)| (i, row.1.clone()))
            .collect::<Vec<_>>();
        let src = self
            .shelf
            .rules
            .iter()
            .find(|s| s.base == web.base && s.enabled)
            .cloned();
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
                for (i, url) in list {
                    cancel.check()?;
                    let file = digest(format!("{}\n{url}", id).as_bytes());
                    let text = match base
                        .read(&file, 750_000)
                        .ok()
                        .and_then(|s| String::from_utf8(s).ok())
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
                            base.save(&file, text.as_bytes(), &cancel)?;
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
    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let ctx = ui.ctx().clone();
        if !self.initialized {
            self.tick(&ctx, cx);
        }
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
        if let Some(r) = self.reader.as_mut() {
            let Shelf {
                books, preferences, ..
            } = &mut self.shelf;
            let leave = if let Some(book) = books.iter_mut().find(|v| v.id == r.id) {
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
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("书房").size(26.).strong());
            ui.label(
                RichText::new(format!("{} 本", self.shelf.books.len()))
                    .color(accent(ui))
                    .size(14.),
            );
            ui.add_space(10.);
            tabs(ui).show(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.selectable_value(&mut self.tab, Tab::Shelf, "我的书架");
                    ui.selectable_value(&mut self.tab, Tab::Search, "找书");
                    ui.selectable_value(&mut self.tab, Tab::Sources, "书源");
                });
            });
            if action(ui, "导入书籍").clicked() {
                self.import_files(&ctx, cx, None);
            }
            if ui
                .add_enabled(self.job.is_none(), egui::Button::new("接收手机原书"))
                .clicked()
            {
                self.receiver.open = true;
            }
        });
        ui.add_space(12.);
        match self.tab {
            Tab::Shelf => self.shelf_ui(ui, cx),
            Tab::Search => self.search_ui(ui, cx),
            Tab::Sources => self.source_ui(ui, cx.store.is_preview()),
        }
    }

    fn shelf_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let ctx = ui.ctx().clone();
        let mut open = None;
        if let Some((id, title, author, group)) = &mut self.editing {
            let mut cancel = false;
            surface(ui).show(ui, |ui| {
                ui.heading("编辑书目");
                for (label, value) in [
                    ("书名", title as &mut String),
                    ("作者", author as &mut String),
                    ("分组", group as &mut String),
                ] {
                    ui.horizontal(|ui| {
                        ui.label(label);
                        ui.add(egui::TextEdit::singleline(value).char_limit(180));
                    });
                }
                ui.horizontal(|ui| {
                    if ui.button("取消").clicked() {
                        cancel = true;
                    }
                    if action(ui, "保存").clicked() && !title.trim().is_empty() {
                        if let Some(v) = self.shelf.book_mut(id) {
                            v.title = title.trim().into();
                            v.author = author.trim().into();
                            v.group = group.trim().into();
                            self.changes.metadata(id);
                        }
                        cancel = true;
                    }
                });
            });
            if cancel {
                self.editing = None;
            }
            return;
        }
        if let Some(id) = self.pending_removal.clone() {
            let name = self
                .shelf
                .book(&id)
                .map(|b| b.title.clone())
                .unwrap_or_default();
            surface(ui).show(ui,|ui|{
                ui.label(format!("从这台电脑移除《{name}》？原文件和其他设备保持不变，本机书签与笔记会一并移除。"));
                ui.horizontal(|ui|{
                    if ui.button("保留").clicked(){self.pending_removal=None;}
                    if ui.button("确认移除").clicked(){
                        self.shelf.books.retain(|v|v.id!=id);
                        self.changes.dirty=true;self.pending_removal=None;
                    }
                });
            });
            return;
        }
        let groups = self
            .shelf
            .books
            .iter()
            .filter_map(|v| (!v.group.is_empty()).then_some(v.group.clone()))
            .collect::<BTreeSet<_>>();
        ui.horizontal_wrapped(|ui| {
            ui.add(
                egui::TextEdit::singleline(&mut self.search)
                    .desired_width(168.)
                    .hint_text("搜书名、作者或分组"),
            );
            ui.toggle_value(&mut self.favorites, "收藏");
            ui.toggle_value(&mut self.archive, "归档");
            if !groups.is_empty() {
                egui::ComboBox::from_id_salt("shelf_group")
                    .selected_text(if self.group.is_empty() {
                        "全部分组"
                    } else {
                        &self.group
                    })
                    .show_ui(ui, |ui| {
                        ui.selectable_value(&mut self.group, String::new(), "全部分组");
                        for g in groups {
                            ui.selectable_value(&mut self.group, g.clone(), g);
                        }
                    });
            }
        });
        ui.add_space(10.);
        let q = self.search.trim().to_lowercase();
        let global = cx.query.trim().to_lowercase();
        let mut index: Vec<_> = self
            .shelf
            .books
            .iter()
            .enumerate()
            .filter_map(|(i, v)| {
                let hay = format!("{}\n{}\n{}", v.title, v.author, v.group).to_lowercase();
                (v.archived == self.archive
                    && (!self.favorites || v.favorite)
                    && (self.group.is_empty() || v.group == self.group)
                    && hay.contains(&q)
                    && hay.contains(&global))
                .then_some(i)
            })
            .collect();
        index.sort_by_key(|&i| {
            let b = &self.shelf.books[i];
            std::cmp::Reverse((b.pinned, b.position.at, b.added))
        });
        let Some(dir) = self.cache.clone() else {
            return;
        };
        crate::scroll::vertical().id_salt("shelf-grid").auto_shrink([false,false]).show(ui,|ui|{
            if self.shelf.books.is_empty() {
                surface(ui).show(ui,|ui|{
                    ui.set_min_width((ui.available_width()-4.).max(100.));
                    ui.add_space(12.);
                    ui.label(RichText::new("从一本书开始").size(22.).strong());
                    ui.label("导入 EPUB、TXT、Markdown、网页、FB2 或漫画压缩包。书籍副本保存在本机。");
                    ui.add_space(10.);
                    ui.horizontal_wrapped(|ui|{
                        if action(ui,"选择文件").clicked(){self.import_files(&ctx,cx,None);}
                        if ui.button("从手机接续").clicked(){cx.navigate=Some("sync".into());}
                    });
                    ui.add_space(12.);
                });
                return;
            }
            if index.is_empty(){ui.weak("没有符合筛选条件的书籍");return;}
            if let Some(book)=self.shelf.book(&self.shelf.last).filter(|b|!b.archived&&q.is_empty()&&!self.archive&&self.group.is_empty()&&global.is_empty()&&!self.favorites){
                egui::Frame::default().fill(Color32::from_rgb(25,42,64)).inner_margin(16).corner_radius(16).show(ui,|ui|{
                    ui.set_min_width(ui.available_width());
                    ui.horizontal_wrapped(|ui|{
                        ui.label(RichText::new(trim_title(&book.title,32)).strong().size(19.).color(Color32::WHITE));
                        ui.label(RichText::new(book.summary()).color(Color32::from_rgb(185,210,215)));
                        if action(ui,"继续阅读").clicked(){open=Some(book.id.clone());}
                    });
                });
                ui.add_space(14.);
            }
            let cols=((ui.available_width()+14.)/187.).floor().max(1.) as usize;
            let width=((ui.available_width()-ui.spacing().item_spacing.x*(cols-1) as f32)/cols as f32).max(130.);
            for row in index.chunks(cols){
                ui.horizontal_top(|ui|{
                    for &idx in row{
                        let b=&mut self.shelf.books[idx];
                        ui.push_id(&b.id.clone(),|ui|{
                            ui.allocate_ui_with_layout(Vec2::new(width,250.),Layout::top_down(Align::Min),|ui|{
                                ui.set_width(width);
                                if cover(ui,b,&mut self.pictures,&dir,width).clicked(){open=Some(b.id.clone());}
                                ui.horizontal(|ui|{
                                    ui.menu_button("⋯",|ui|{
                                        ui.label(format!("累计阅读 {} 分钟",b.seconds/60));
                                        if ui.button(if b.favorite{"取消收藏"}else{"加入收藏"}).clicked(){
                                            b.favorite=!b.favorite;self.changes.metadata(&b.id);ui.close_menu();
                                        }
                                        if ui.button(if b.pinned{"取消置顶"}else{"置顶"}).clicked(){b.pinned=!b.pinned;self.changes.dirty=true;ui.close_menu();}
                                        if ui.button("编辑书目").clicked(){self.editing=Some((b.id.clone(),b.title.clone(),b.author.clone(),b.group.clone()));ui.close_menu();}
                                        if ui.button(if b.archived{"取消归档"}else{"移到归档"}).clicked(){b.archived=!b.archived;self.changes.metadata(&b.id);ui.close_menu();}
                                        if b.web.is_none()&&ui.button(if b.hidden{"允许同步此书"}else{"仅在本机保留后续更改"}).clicked(){
                                            b.hidden=!b.hidden;self.changes.metadata(&b.id);
                                            if !b.hidden&&b.position.at>0{self.changes.location(&b.id);}
                                            ui.close_menu();
                                        }
                                        if let Some(w)=&b.web{
                                            if ui.add_enabled(!cx.store.is_preview(),egui::Button::new("更新目录")).clicked(){
                                                if let Some(s)=self.shelf.rules.iter().find(|s|s.base==w.base&&s.enabled).cloned(){
                                                    let addr=w.address.clone();let id=b.id.clone();
                                                    self.job=Some(Job::launch(&ctx,move|cancel| Ok(Event::Updated(id,s.serial(&addr,&cancel)?))));
                                                    self.task="更新目录".into();
                                                }else{self.message="书源已停用".into();}
                                                ui.close_menu();
                                            }
                                        }
                                        if ui.button("从本机移除").clicked(){self.pending_removal=Some(b.id.clone());ui.close_menu();}
                                    });
                                    let title=egui::Label::new(RichText::new(&b.title).size(16.).strong()).truncate().sense(egui::Sense::click());
                                    if ui.add(title).on_hover_text(&b.title).clicked(){open=Some(b.id.clone());}
                                });
                                ui.add(egui::Label::new(RichText::new(format!("{}  ·  {}",b.kind,if b.author.is_empty(){"作者未标注"}else{&b.author})).weak().size(13.)).truncate());
                                ui.label(RichText::new(b.summary()).size(13.).color(accent(ui)));
                                ui.add(egui::ProgressBar::new(f32::from(b.position.percent)/100.).desired_height(4.).fill(accent(ui)));
                            });
                        });
                    }
                });
                ui.add_space(16.);
            }
        });
        if let Some(id) = open {
            self.open(&ctx, cx, &id);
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
    if let Ok(cover) = content::picture(bytes, &book.cover) {
        dir.child("covers").save(&book.hash, &cover, cancel)?;
    }
    Ok(book)
}

fn cover(ui: &mut Ui, book: &Book, pics: &mut Pictures, dir: &Cache, width: f32) -> egui::Response {
    let height = (width * 1.20).clamp(180., 272.);
    let (rect, r) = ui.allocate_exact_size(Vec2::new(width, height), egui::Sense::click());
    if ui.is_rect_visible(rect) {
        let colors = [
            (22, 69, 69),
            (44, 66, 96),
            (115, 71, 53),
            (80, 65, 94),
            (34, 74, 83),
        ];
        let (a, b, c) = colors[usize::from(book.id.bytes().next().unwrap_or(0)) % colors.len()];
        let fill = Color32::from_rgb(a, b, c);
        let p = ui.painter();
        p.rect_filled(rect, 14, fill);
        let cover = if book.has_file() && !book.cover.is_empty() {
            pics.load(
                ui.ctx(),
                &format!("cover:{}", book.id),
                false,
                Picture::Cover(dir.child("covers"), book.hash.clone()),
            )
        } else {
            None
        };
        if let Some(texture) = cover {
            let size = texture.size_vec2();
            let scale = (width / size.x).min(height / size.y);
            let place = egui::Rect::from_center_size(rect.center(), size * scale);
            p.image(
                texture.id(),
                place,
                egui::Rect::from_min_max(egui::pos2(0., 0.), egui::pos2(1., 1.)),
                Color32::WHITE,
            );
        } else {
            let tint = Color32::from_white_alpha(45);
            for i in 0..4 {
                p.with_clip_rect(rect.shrink(4.)).circle_stroke(
                    rect.right_bottom() - Vec2::new(14., 12.),
                    28. + i as f32 * 12.,
                    egui::Stroke::new(1.2_f32, tint),
                );
            }
            let title = RichText::new(trim_title(&book.title, 21))
                .size(22.)
                .strong()
                .color(Color32::WHITE);
            let galley = egui::WidgetText::from(title).into_galley(
                ui,
                Some(egui::TextWrapMode::Wrap),
                width - 32.,
                egui::TextStyle::Heading,
            );
            let clip = egui::Rect::from_min_max(
                rect.min + Vec2::splat(12.),
                rect.max - Vec2::new(12., 48.),
            );
            p.with_clip_rect(clip)
                .galley(clip.min + Vec2::splat(3.), galley, Color32::WHITE);
            p.text(
                rect.left_bottom() + Vec2::new(14., -16.),
                egui::Align2::LEFT_BOTTOM,
                trim_title(&book.author, 11),
                egui::FontId::proportional(14.),
                Color32::from_white_alpha(185),
            );
        }
    }
    r.on_hover_text(&book.title)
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
                    Vec2::new(w, 610.),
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
