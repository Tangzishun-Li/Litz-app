pub(super) mod chapters;
mod flow;
mod formatting;
pub(super) mod illustrated;
mod notes;
use super::{
    content::Document,
    runtime::{accent, action, surface, tabs, Picture, Pictures},
    state::{Book, Bookmark, Changes, Position, Preferences as Settings, Style as Preferences},
};
use crate::shared::now_ms;
use egui::{Align, Color32, Key, Layout, RichText, Vec2};
use std::{collections::HashMap, time::Duration};

#[derive(Clone, Copy, Default, PartialEq)]
enum Panel {
    #[default]
    Closed,
    Chapters,
    Marks,
    Display,
    Search,
}

pub(super) struct Session {
    pub id: String,
    pub doc: Document,
    pub page: usize,
    pub failed: bool,
    pub retry: bool,
    pub cache_range: usize,
    pub want_editions: bool,
    fraction: f32,
    pending: Option<f32>,
    extent: f32,
    delta: f32,
    panel: Panel,
    pub(super) focus: bool,
    next_turn: i64,
    last_tick: i64,
    notes: notes::Notes,
    flow: flow::Flow,
    images: illustrated::Viewer,
    style: formatting::Editor,
    text_editor: Option<super::text::Editor>,
    chapter_desk: chapters::Desk,
    search_options: formatting::Query,
    jump_byte: usize,
    excerpt: Option<flow::Anchor>,
    deferred_turn: i32,
    reflowed: bool,
    moved: bool,
    body_width: f32,
    body_height: f32,
    jump_chapter: usize,
    query: String,
    focus_find: bool,
    searched: bool,
    hits: Vec<(usize, usize)>,
    find: Option<usize>,
    jump: Option<usize>,
    last_saved: i64,
    toc_filter: String,
    follow_toc: bool,
    shapes: HashMap<String, Vec2>,
    pub speech: super::speech::Speech,
    visible_line: usize,
}

impl Session {
    pub fn open(book: &Book, mut doc: Document) -> Self {
        let (page, frac) = book.position.resolve(&book.id, &book.kind, &doc);
        let chapter_desk = chapters::Desk::open(book, &mut doc, page);
        Self {
            chapter_desk,
            id: book.id.clone(),
            doc,
            page,
            failed: false,
            retry: false,
            cache_range: 0,
            want_editions: false,
            fraction: frac,
            pending: Some(frac),
            delta: 0.,
            extent: 0.,
            panel: Panel::Closed,
            focus: false,
            next_turn: 0,
            last_tick: now_ms(),
            notes: Default::default(),
            flow: Default::default(),
            images: Default::default(),
            style: Default::default(),
            text_editor: None,
            search_options: Default::default(),
            jump_byte: book.position.anchor.map_or(0, |a| a.1),
            excerpt: None,
            deferred_turn: 0,
            reflowed: false,
            moved: false,
            body_width: 0.,
            body_height: 0.,
            jump_chapter: page + 1,
            query: String::new(),
            focus_find: false,
            searched: false,
            hits: vec![],
            find: None,
            jump: if book.position.finished {
                None
            } else {
                book.position.anchor.map(|a| a.0)
            },
            last_saved: 0,
            toc_filter: String::new(),
            follow_toc: true,
            shapes: HashMap::new(),
            speech: Default::default(),
            visible_line: 0,
        }
    }
    pub(super) fn current_paragraph(&self) -> Option<&str> {
        self.doc
            .chapters
            .get(self.page)?
            .lines
            .get(self.visible_line)
            .map(String::as_str)
    }
    pub(super) fn locate_paragraph(&mut self, line: usize) {
        self.jump = Some(line);
    }
    pub fn remote(&mut self, book: &Book) {
        let (page, fraction) = book.position.resolve(&book.id, &book.kind, &self.doc);
        self.chapter_desk.limit = self.chapter_desk.limit.max(page + 1);
        self.show_page(page, fraction);
        self.moved = false;
        self.last_saved = 0;
    }
    pub fn back(&mut self) -> bool {
        if self.chapter_desk.dismiss() || self.text_editor.take().is_some() {
            return true;
        }
        if self.style.preview {
            self.style.preview = false;
            return true;
        }
        self.style.cancel();
        if self.panel != Panel::Closed {
            self.panel = Panel::Closed;
            true
        } else if self.focus {
            self.focus = false;
            true
        } else {
            false
        }
    }
    fn toggle(&mut self, p: Panel) {
        self.panel = if self.panel == p { Panel::Closed } else { p };
        self.focus_find = self.panel == Panel::Search;
        self.follow_toc = true;
    }
    fn show_page(&mut self, page: usize, fraction: f32) {
        if page >= self.doc.chapters.len() {
            return;
        }
        if page >= self.chapter_desk.limit {
            self.chapter_desk.notice = "此节暂未开放，可在目录中调整模拟阅读。";
            return;
        }
        if self.search_options.here && self.page != page {
            self.find = None;
            self.hits.clear();
            self.searched = false;
        }
        self.speech.stop();
        self.images.ready = false;
        self.visible_line = 0;
        self.jump_byte = 0;
        self.flow.reset();
        self.moved = true;
        self.jump_chapter = page + 1;
        self.deferred_turn = 0;
        self.page = page;
        self.fraction = fraction;
        self.extent = 0.;
        self.pending = Some(fraction);
        self.jump = None;
        self.delta = 0.;
        self.failed = false;
        self.follow_toc = true;
    }
    fn turn(&mut self, dir: i32, h: f32) -> bool {
        if self.images.enabled
            && (self.extent <= 1.
                || dir > 0 && self.fraction >= 0.999
                || dir < 0 && self.fraction <= 0.001)
        {
            return self.flip_images(dir);
        }
        if self.flow.active() {
            if self.flow.advance(dir) {
                self.moved = true;
                return true;
            }
            if dir > 0 && self.page + 1 < self.chapter_desk.limit {
                self.show_page(self.page + 1, 0.);
            } else if dir < 0 && self.page > 0 {
                self.show_page(self.page - 1, 1.);
            } else {
                return false;
            }
            return true;
        }
        if dir > 0 && (self.fraction >= 0.999 || self.extent <= 1.) {
            if self.page + 1 >= self.chapter_desk.limit {
                return false;
            }
            self.show_page(self.page + 1, 0.);
        } else if dir < 0 && self.fraction <= 0.001 {
            if self.page == 0 {
                return false;
            }
            self.show_page(self.page - 1, 1.);
        } else {
            self.delta = dir as f32 * h * 0.91;
        }
        true
    }
    fn find(&mut self, n: usize) {
        if let Some(&(page, line)) = self.hits.get(n) {
            self.find = Some(n);
            self.show_page(page, 0.);
            self.jump = Some(line);
        }
    }
    fn search(&mut self) {
        self.searched = true;
        self.hits.clear();
        self.find = None;
        let Some(needle) = self.search_options.compile(&self.query) else {
            return;
        };
        'chapters: for (n, chapter) in self
            .doc
            .chapters
            .iter()
            .take(self.chapter_desk.limit)
            .enumerate()
        {
            if self.search_options.here && self.page != n {
                continue;
            }
            for (k, line) in chapter.lines.iter().enumerate() {
                if needle.is_match(line) {
                    self.hits.push((n, k));
                }
                if self.hits.len() >= 2000 {
                    break 'chapters;
                }
            }
        }
        self.find(0);
    }
    fn side_panel(
        &mut self,
        ui: &mut egui::Ui,
        book: &mut Book,
        prefs: &mut Preferences,
        settings: &mut Settings,
        changes: &mut Changes,
    ) {
        ui.horizontal(|ui| {
            let title = match self.panel {
                Panel::Chapters => "目录",
                Panel::Marks => "书签与笔记",
                Panel::Display => "阅读偏好",
                Panel::Search => "找内容",
                Panel::Closed => return,
            };
            ui.label(RichText::new(title).size(18.).strong());
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui.small_button("收起").clicked() {
                    self.panel = Panel::Closed;
                }
            });
        });
        ui.add_space(6.);
        match self.panel {
            Panel::Closed => {}
            Panel::Chapters => {
                if !illustrated::applies(book) {
                    self.chapter_actions(ui, book);
                }
                let width = ui.available_width();
                let field = ui
                    .push_id(("chapter-search", &book.id), |ui| {
                        crate::desktop_ui::search_limited(
                            ui,
                            &mut self.toc_filter,
                            "按章节名或序号查找",
                            width,
                            128,
                        )
                    })
                    .inner;
                if self.focus_find {
                    field.request_focus();
                    self.focus_find = false;
                }
                ui.add_space(6.);
                let mut page = None;
                let filter = self.toc_filter.trim().to_lowercase();
                let number = filter.parse::<usize>().ok();
                let rows: Vec<_> = self
                    .doc
                    .chapters
                    .iter()
                    .take(self.chapter_desk.limit)
                    .enumerate()
                    .filter(|(i, c)| {
                        filter.is_empty()
                            || number == Some(*i + 1)
                            || c.title.to_lowercase().contains(&filter)
                    })
                    .collect();
                let mut scroll = crate::scroll::vertical()
                    .id_salt("toc")
                    .auto_shrink([false, false]);
                let height = ui.spacing().interact_size.y.max(30.);
                if self.follow_toc && self.toc_filter.is_empty() {
                    self.follow_toc = false;
                    scroll = scroll.vertical_scroll_offset(
                        (height + ui.spacing().item_spacing.y) * self.page.saturating_sub(3) as f32,
                    );
                }
                scroll.show_rows(ui, height, rows.len(), |ui, range| {
                    for i in range {
                        let (idx, c) = rows[i];
                        let label = format!("{}  {}", idx + 1, c.title);
                        if ui
                            .add_sized(
                                [ui.available_width(), height],
                                egui::SelectableLabel::new(
                                    idx == self.page,
                                    egui::RichText::new(trim_title(&label, 24)).size(14.),
                                ),
                            )
                            .on_hover_text(&c.title)
                            .clicked()
                        {
                            page = Some(idx);
                        }
                    }
                });
                if let Some(idx) = page {
                    self.show_page(idx, 0.);
                    if ui.ctx().screen_rect().width() < 780. {
                        self.panel = Panel::Closed;
                    }
                }
            }
            Panel::Marks => self.marks(ui, book, changes),
            Panel::Display if illustrated::applies(book) => {
                illustrated::panel(ui, book, prefs, changes)
            }
            Panel::Display => {
                let old = prefs.clone();
                crate::scroll::vertical()
                    .id_salt("book_preferences")
                    .show(ui, |ui| {
                        self.style.controls(ui, book, prefs, settings);
                        self.style.presets(ui, prefs, settings, changes);
                        ui.strong("阅读方式");
                        ui.horizontal_wrapped(|ui| {
                            for (i, name) in ["自动", "滚动", "单页", "双页"].iter().enumerate()
                            {
                                ui.selectable_value(&mut prefs.mode, i as u8, *name);
                            }
                        });
                        ui.weak("自动在宽屏上左右连读。图文混排、超长章或窄小窗口保留滚动。");
                        ui.checkbox(&mut prefs.wheel, "分页时用滚轮翻页");
                        ui.label("字号");
                        ui.add(egui::Slider::new(&mut prefs.font, 14.0..=38.0).step_by(1.));
                        ui.label("行距");
                        ui.add(egui::Slider::new(&mut prefs.leading, 1.1..=2.4).step_by(0.05));
                        ui.label("行宽");
                        ui.add(egui::Slider::new(&mut prefs.width, 360.0..=1160.0).step_by(10.));
                        prefs.page_controls(ui);
                        ui.label("段距");
                        ui.add(egui::Slider::new(&mut prefs.paragraph, 0.0..=2.4).step_by(0.1));
                        ui.label("字距");
                        ui.add(egui::Slider::new(&mut prefs.tracking, 0.0..=4.).step_by(0.25));
                        ui.checkbox(&mut prefs.justify, "两端对齐");
                        ui.label("纸色");
                        tabs(ui).show(ui, |ui| {
                            ui.horizontal_wrapped(|ui| {
                                for (i, name) in ["跟随", "纸白", "暖黄", "深夜", "松绿", "雾蓝"]
                                    .into_iter()
                                    .enumerate()
                                {
                                    ui.selectable_value(&mut prefs.paper, i as u8, name);
                                }
                            });
                        });
                        ui.checkbox(&mut prefs.indent, "首行缩进");
                        ui.checkbox(&mut prefs.keys, "键盘翻页");
                        ui.weak("空格、方向键或 Page Up / Down");
                        ui.label("自动翻页");
                        ui.add(
                            egui::Slider::new(&mut prefs.auto_turn, 0..=120)
                                .step_by(5.)
                                .suffix(" 秒"),
                        );
                        ui.weak("设为 0 暂停自动翻页");
                        if ui.button("恢复默认").clicked() {
                            *prefs = Preferences::default();
                        }
                    });
                if *prefs != old {
                    if !self.flow.active() && self.pending.is_none() && self.fraction > 0. {
                        self.jump = Some(self.visible_line);
                    }
                    self.pending = Some(self.fraction);
                    self.extent = 0.;
                    self.next_turn = 0;
                    ui.ctx().request_repaint();
                }
            }
            Panel::Search => {
                let width = ui.available_width();
                let field = ui
                    .push_id(("reader-search", &book.id), |ui| {
                        crate::desktop_ui::search_limited(
                            ui,
                            &mut self.query,
                            "查找本书",
                            width,
                            128,
                        )
                    })
                    .inner;
                if self.focus_find {
                    field.request_focus();
                    self.focus_find = false;
                }
                if self.search_options.controls(ui) || field.changed() {
                    self.search_options.problem = None;
                    self.hits.clear();
                    self.find = None;
                    self.searched = false;
                }
                let next = field.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter));
                if next {
                    field.request_focus();
                }
                if ui.button("查找").clicked() || next && self.hits.is_empty() {
                    self.search();
                } else if next {
                    self.find((self.find.unwrap_or(0) + 1) % self.hits.len());
                }
                if book.web.is_some() {
                    ui.weak("仅查找已打开的章节");
                }
                if !self.hits.is_empty() {
                    ui.horizontal(|ui| {
                        ui.weak(format!(
                            "{} / {}",
                            self.find.unwrap_or(0) + 1,
                            self.hits.len()
                        ));
                        if ui.small_button("上一处").clicked() {
                            self.find(
                                (self.find.unwrap_or(0) + self.hits.len() - 1) % self.hits.len(),
                            );
                        }
                        if ui.small_button("下一处").clicked() {
                            self.find((self.find.unwrap_or(0) + 1) % self.hits.len());
                        }
                    });
                } else if let Some(error) = self.search_options.problem {
                    ui.colored_label(ui.visuals().error_fg_color, error);
                } else if self.searched && !self.query.trim().is_empty() {
                    ui.weak("没有查到结果");
                }
                if self.hits.len() >= 2000 {
                    ui.weak("仅检索前 2000 处，请缩小搜索范围。");
                }
                let mut jump = None;
                crate::scroll::vertical()
                    .id_salt("search-results")
                    .show(ui, |ui| {
                        for (i, &(p, l)) in self.hits.iter().enumerate().take(100) {
                            if let Some(t) = self.doc.chapters.get(p).and_then(|c| c.lines.get(l)) {
                                if ui
                                    .selectable_label(
                                        self.find == Some(i),
                                        format!("{} · {}", p + 1, trim_title(t, 42)),
                                    )
                                    .clicked()
                                {
                                    jump = Some(i);
                                }
                            }
                        }
                    });
                if let Some(n) = jump {
                    self.find(n);
                }
            }
        }
    }

    pub fn ui(
        &mut self,
        ui: &mut egui::Ui,
        book: &mut Book,
        settings: &mut Settings,
        pictures: &mut Pictures,
        changes: &mut Changes,
        preview: bool,
    ) -> bool {
        self.refresh_limit(book);
        if self.chapter_editor(ui, book, changes) {
            self.last_tick = now_ms();
            return false;
        }
        if let Some(editor) = &mut self.text_editor {
            self.last_tick = now_ms();
            match editor.ui(ui, book, &self.doc, preview) {
                super::text::Action::Stay => {}
                super::text::Action::Leave => self.text_editor = None,
                super::text::Action::Apply(doc) => {
                    self.save_on_leave(book, changes);
                    let doc = self
                        .text_editor
                        .take()
                        .unwrap()
                        .apply(book, &self.doc, *doc);
                    *self = Self::open(book, doc);
                    changes.dirty = true;
                }
            }
            return false;
        }
        let mut current = self.style.active(book, settings).clone();
        let prefs = &mut current;
        let now = now_ms();
        let initial = (self.page, self.fraction);
        let drawing = illustrated::applies(book);
        self.images.enabled = drawing;
        self.reflowed = false;
        if self.deferred_turn != 0 {
            let dir = std::mem::take(&mut self.deferred_turn);
            self.turn(dir, ui.available_height() - 112.);
        }
        if !ui.ctx().wants_keyboard_input() && !ui.ctx().memory(|m| m.any_popup_open()) {
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::NONE, Key::F8)) {
                prefs.ruler = !prefs.ruler;
            }
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::NONE, Key::F11)) {
                self.focus = !self.focus;
                self.panel = Panel::Closed;
            }
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, Key::D)) {
                self.quick_mark(book, changes);
            }
        }
        let mut leave = false;
        let n = self.chapter_desk.limit;
        ui.horizontal_wrapped(|ui| {
            if ui.button("返回书房").clicked() {
                leave = true;
            }
            if !self.focus {
                let max_title = ((ui.available_width() - 684.) / 18.).clamp(9., 32.) as usize;
                ui.label(
                    RichText::new(trim_title(&book.title, max_title))
                        .size(18.)
                        .strong(),
                )
                .on_hover_text(&book.title);
                for (p, title) in [
                    (Panel::Chapters, "目录"),
                    (Panel::Search, "查找"),
                    (Panel::Marks, "书签"),
                    (Panel::Display, "排版"),
                ] {
                    if drawing && p == Panel::Search {
                        continue;
                    }
                    let title = if drawing && p == Panel::Display {
                        "看图设置"
                    } else {
                        title
                    };
                    if ui.selectable_label(self.panel == p, title).clicked() {
                        self.toggle(p);
                    }
                }
            }
            if ui
                .selectable_label(self.focus, if self.focus { "退出专注" } else { "专注" })
                .on_hover_text("F11 切换专注视图")
                .clicked()
            {
                self.focus = !self.focus;
                self.panel = Panel::Closed;
            }
            if !self.focus
                && self.doc.text.raw.is_some()
                && ui
                    .add_enabled(
                        self.notes.draft.is_none() && !self.style.preview,
                        egui::Button::new("文字工具"),
                    )
                    .on_disabled_hover_text("请先处理正在编辑的笔记或排版预览")
                    .clicked()
            {
                self.speech.stop();
                self.panel = Panel::Closed;
                self.next_turn = 0;
                self.text_editor = Some(super::text::Editor::new(book, &self.doc));
            }
            if !self.focus && drawing {
                illustrated::toolbar(ui, book, changes);
            }
            if !self.focus && !drawing {
                if ui.available_size_before_wrap().x < 100. {
                    ui.end_row();
                }
                egui::ComboBox::from_id_salt("reading_mode")
                    .width(86.)
                    .selected_text(
                        ["自动排版", "滚动", "单页", "双页"]
                            .get(prefs.mode as usize)
                            .copied()
                            .unwrap_or("自动排版"),
                    )
                    .show_ui(ui, |ui| {
                        for (i, name) in ["自动排版", "滚动", "单页", "双页"].iter().enumerate()
                        {
                            ui.selectable_value(&mut prefs.mode, i as u8, *name);
                        }
                    });
            }
            if book.web.is_some() && ui.button("离线缓存").clicked() {
                self.cache_range = 10;
            }
            if book.web.is_some() && ui.button("换源").clicked() {
                self.want_editions = true;
                ui.ctx().request_repaint();
            }
            if book.kind != "CBZ" {
                if book.kind == "PDF" {
                    ui.weak("PDF");
                } else {
                    if ui.available_size_before_wrap().x < 145. {
                        ui.end_row();
                    }
                    self.speech.toolbar(
                        ui,
                        &self.doc.chapters[self.page].lines,
                        self.visible_line,
                        preview,
                    );
                }
            }
            if prefs.auto_turn > 0 && ui.button("暂停翻页").clicked() {
                prefs.auto_turn = 0;
            }
        });
        if self.style.preview && self.panel == Panel::Display {
            self.style.preview_bar(ui);
        }
        self.speech.feedback(ui);
        if !self.chapter_desk.notice.is_empty() {
            ui.horizontal_wrapped(|ui| {
                if ui.small_button("收起").clicked() {
                    self.chapter_desk.notice = "";
                }
                ui.weak(self.chapter_desk.notice);
            });
        }
        ui.add_space(8.);
        if ui.input(|i| i.modifiers.command && i.key_pressed(Key::F)) {
            self.panel = if drawing {
                Panel::Chapters
            } else {
                Panel::Search
            };
            self.focus = false;
            self.focus_find = true;
        }
        if prefs.keys
            && !ui.ctx().wants_keyboard_input()
            && !ui.ctx().memory(|m| m.any_popup_open())
        {
            let dir = ui.input(|i| {
                let reverse = drawing && book.illustrated.rtl;
                if i.key_pressed(Key::PageDown)
                    || i.key_pressed(if reverse {
                        Key::ArrowLeft
                    } else {
                        Key::ArrowRight
                    })
                    || i.key_pressed(Key::Space) && !i.modifiers.shift
                {
                    1
                } else if i.key_pressed(Key::PageUp)
                    || i.key_pressed(if reverse {
                        Key::ArrowRight
                    } else {
                        Key::ArrowLeft
                    })
                    || i.key_pressed(Key::Space) && i.modifiers.shift
                {
                    -1
                } else {
                    0
                }
            });
            if dir != 0 {
                self.turn(dir, ui.available_height() - 96.);
            }
        }
        if prefs.auto_turn > 0
            && (!drawing || self.images.ready)
            && self.panel == Panel::Closed
            && !ui.ctx().wants_keyboard_input()
            && !ui.ctx().memory(|m| m.any_popup_open())
            && self.speech.paragraph().is_none()
            && !self.failed
            && ui.input(|i| i.focused)
        {
            if self.next_turn == 0 {
                self.next_turn = now + prefs.auto_turn as i64 * 1000;
            }
            if self.next_turn <= now
                && (book.web.is_none() || !self.doc.chapters[self.page].lines.is_empty())
            {
                if !self.turn(1, ui.available_height() - 96.) {
                    prefs.auto_turn = 0;
                }
                self.next_turn = 0;
            }
            ui.ctx().request_repaint_after(Duration::from_millis(300));
        } else {
            self.next_turn = 0;
        }
        let height = (ui.available_height()
            - if ui.available_width() < 680. {
                91.
            } else {
                54.
            })
        .max(100.);
        let narrow = ui.available_width() < 620.;
        let panel_open = self.panel != Panel::Closed && !self.style.preview;
        ui.horizontal_top(|ui| {
            if panel_open {
                let width = if narrow {
                    ui.available_width()
                } else {
                    (ui.available_width() * 0.26).clamp(278., 376.)
                };
                ui.allocate_ui_with_layout(
                    Vec2::new(width, height),
                    Layout::top_down(Align::Min),
                    |ui| {
                        surface(ui).show(ui, |ui| {
                            ui.set_width((width - 28.).max(120.));
                            ui.set_max_height(height - 28.);
                            self.side_panel(ui, book, prefs, settings, changes);
                        });
                    },
                );
            }
            if !panel_open || !narrow {
                let w = ui.available_width();
                ui.allocate_ui_with_layout(
                    Vec2::new(w, height),
                    Layout::top_down(Align::Min),
                    |ui| {
                        ui.set_width(w);
                        self.notes.index(self.page, book);
                        self.paper(ui, prefs, book, pictures, height);
                    },
                );
            }
        });
        ui.add_space(4.);
        if let Some(anchor) = self.excerpt.take() {
            self.start_excerpt(book, anchor);
            ui.ctx().request_repaint();
        }
        if self.deferred_turn != 0 {
            ui.ctx().request_repaint();
        }
        let shown = Position::at_page(
            &book.id,
            &book.kind,
            &self.doc,
            self.page,
            self.fraction,
            now,
        );
        let mut toggle = false;
        ui.horizontal_wrapped(|ui| {
            if drawing {
                self.image_footer(ui, book, &shown, &mut toggle);
                return;
            }
            if ui
                .add_enabled(self.page > 0, egui::Button::new("上一节"))
                .clicked()
            {
                self.show_page(self.page - 1, 0.);
            }
            let percent = if book.position.finished {
                100
            } else {
                shown.percent
            };
            ui.label(
                RichText::new(format!(
                    "第 {} / {} 节  ·  {}%",
                    self.page + 1,
                    self.doc.chapters.len(),
                    percent
                ))
                .size(14.)
                .color(accent(ui)),
            );
            if self.page + 1 < n {
                if ui.button("下一节").clicked() {
                    self.show_page(self.page + 1, 0.);
                }
            } else if n < self.doc.chapters.len() {
                if ui.button("已到今日进度 · 调整").clicked() {
                    self.open_pace(book);
                }
            } else if ui
                .button(if book.position.finished {
                    "重读"
                } else {
                    "标记读完"
                })
                .clicked()
            {
                toggle = true;
            }
            if self.flow.active() && (!panel_open || !narrow) {
                if ui.available_size_before_wrap().x < 272. {
                    ui.end_row();
                }
                if ui
                    .add_enabled(
                        self.page > 0 || self.fraction > 0.,
                        egui::Button::new("上一页"),
                    )
                    .clicked()
                {
                    self.deferred_turn = -1;
                    ui.ctx().request_repaint();
                }
                ui.label(RichText::new(self.flow.label()).size(14.));
                if ui
                    .add_enabled(
                        self.page + 1 < n || self.flow.has_next(),
                        egui::Button::new("下一页"),
                    )
                    .clicked()
                {
                    self.deferred_turn = 1;
                    ui.ctx().request_repaint();
                }
            }
            if !self.focus && ui.available_size_before_wrap().x > 164. && n > 1 {
                ui.label("跳到");
                ui.add(
                    egui::DragValue::new(&mut self.jump_chapter)
                        .range(1..=n)
                        .suffix(" 节"),
                );
                if ui.button("前往").clicked() {
                    self.show_page(self.jump_chapter - 1, 0.);
                }
            }
        });
        if toggle && book.position.finished {
            self.show_page(0, 0.);
        }
        if toggle
            || initial.0 != self.page
            || self.moved
            || (!self.reflowed && (initial.1 - self.fraction).abs() > 0.0001)
            || (book.position.at == 0 && self.pending.is_none())
        {
            let finished = toggle && !book.position.finished;
            book.position = Position::at_page(
                &book.id,
                &book.kind,
                &self.doc,
                self.page,
                self.fraction,
                now,
            );
            book.position.anchor = self.flow.anchor();
            if finished {
                book.position.anchor = None;
                book.position.finished = true;
                book.position.percent = 100;
            }
            self.last_saved = now;
            changes.dirty = true;
            self.next_turn = 0;
        }
        self.moved = false;
        if self.last_saved > 0
            && self.last_saved == book.position.at
            && !book.position.external
            && (leave || now - self.last_saved >= 550)
        {
            changes.location(&book.id);
            self.last_saved = 0;
        } else if self.last_saved > 0 && !book.position.external {
            ui.ctx().request_repaint_after(Duration::from_millis(600));
        }
        let elapsed = now - self.last_tick;
        if elapsed >= 1000 {
            if elapsed <= 10_000
                && ui.input(|i| i.focused)
                && (!panel_open || !narrow)
                && (book.web.is_none() || !self.doc.chapters[self.page].lines.is_empty())
                && (!drawing || self.images.ready)
                && book.record_time(now, elapsed / 1000)
            {
                changes.dirty = true;
                self.last_tick += (elapsed / 1000) * 1000;
            } else {
                self.last_tick = now;
            }
        }
        if self.style.finish(
            book,
            settings,
            current,
            self.panel == Panel::Display && !leave,
            changes,
        ) {
            self.next_turn = 0;
            self.pending = Some(self.fraction);
            ui.ctx().request_repaint();
        }
        ui.ctx().request_repaint_after(Duration::from_secs(2));
        leave
    }

    fn paper(
        &mut self,
        ui: &mut egui::Ui,
        prefs: &Preferences,
        book: &Book,
        pictures: &mut Pictures,
        height: f32,
    ) {
        let dark = prefs.paper == 3 || prefs.paper == 0 && ui.visuals().dark_mode;
        let fill = if dark {
            Color32::from_rgb(30, 38, 52)
        } else if prefs.paper == 4 {
            Color32::from_rgb(223, 237, 223)
        } else if prefs.paper == 5 {
            Color32::from_rgb(229, 239, 247)
        } else if prefs.paper == 2 {
            Color32::from_rgb(250, 241, 218)
        } else {
            Color32::WHITE
        };
        let ink = if dark {
            Color32::from_rgb(225, 232, 244)
        } else {
            Color32::from_rgb(34, 45, 61)
        };
        if illustrated::applies(book) {
            self.draw_images(ui, book, prefs, pictures, height, fill);
            return;
        }
        if self.paged(ui, book, prefs, height, fill, ink, dark) {
            return;
        }
        let w = ui.available_width();
        let (left, right) = prefs.sides();
        let measure = (w - left - right).max(80.).min(prefs.width);
        if self.body_width != measure || self.body_height != height {
            if self.pending.is_none() && self.jump.is_none() && self.fraction > 0. {
                self.jump = Some(self.visible_line);
            }
            self.body_width = measure;
            self.body_height = height;
            self.pending = Some(self.fraction);
        }
        self.reflowed = self.pending.is_some();
        let page = &self.doc.chapters[self.page];
        let pending = self.pending;
        let mut first = None;
        let jumping = self.speech.jump();
        let scroll = egui::Frame::default()
            .fill(fill)
            .inner_margin(14)
            .corner_radius(16)
            .show(ui, |ui| {
                let mut scroll = crate::scroll::vertical()
                    .id_salt(("book-paper", &self.id, self.page))
                    .auto_shrink([false, false])
                    .max_height((height - 28.).max(72.));
                if let Some(frac) = pending {
                    scroll = scroll.vertical_scroll_offset(frac * self.extent);
                }
                scroll.show(ui, |ui| {
                    ui.set_width((w - 38.).max(80.));
                    if self.delta != 0. {
                        ui.scroll_with_delta(Vec2::new(0., -self.delta));
                    }
                    let width = measure.min(ui.available_width());
                    let space = ui.available_width() - width;
                    let offset = ((space + left - right) * 0.5).clamp(0., space.max(0.));
                    let region = egui::Rect::from_min_size(
                        ui.cursor().min + egui::vec2(offset, 0.),
                        egui::vec2(width, ui.available_height()),
                    );
                    ui.scope_builder(
                        egui::UiBuilder::new()
                            .max_rect(region)
                            .layout(Layout::top_down(Align::Center)),
                        |ui| {
                            ui.set_width(width);
                            ui.add_space(prefs.above);
                            if book.kind != "CBZ" {
                                ui.label(
                                    RichText::new(&page.title)
                                        .size((prefs.font + prefs.title_size - 11.).max(14.))
                                        .color(ink)
                                        .strong(),
                                );
                            }
                            ui.add_space(prefs.title_gap);
                            ui.with_layout(Layout::top_down(Align::Min), |ui| {
                                ui.spacing_mut().item_spacing.y = 0.;
                                let mut figures = page.pictures.iter().peekable();
                                for (i, line) in page
                                    .lines
                                    .iter()
                                    .map(Some)
                                    .chain(std::iter::once(None))
                                    .enumerate()
                                {
                                    while figures.peek().is_some_and(|p| p.0 == i) {
                                        let (_, key, alt) = figures.next().unwrap();
                                        if let Some(archive) = self.doc.archive.as_ref() {
                                            let width = ui.available_width().max(1.);
                                            let former = self
                                                .shapes
                                                .get(key)
                                                .copied()
                                                .unwrap_or(Vec2::new(width, 202.));
                                            let measured =
                                                former * (width / former.x.max(1.)).min(1.);
                                            let visible = ui.clip_rect().expand(100.).intersects(
                                                egui::Rect::from_min_size(
                                                    ui.next_widget_position(),
                                                    measured,
                                                ),
                                            );
                                            let tex = if visible {
                                                pictures.load(
                                                    ui.ctx(),
                                                    &format!("{}:{key}", book.id),
                                                    true,
                                                    Picture::Archive(archive.clone(), key.clone()),
                                                )
                                            } else {
                                                None
                                            };
                                            if let Some(tex) = tex {
                                                let size = tex.size_vec2();
                                                self.shapes.insert(key.clone(), size);
                                                let scale = (ui.available_width() / size.x).min(1.);
                                                ui.image((tex.id(), size * scale));
                                            } else {
                                                ui.add_sized(
                                                    measured,
                                                    egui::Label::new(if alt.is_empty() {
                                                        "插图"
                                                    } else {
                                                        alt.as_str()
                                                    }),
                                                );
                                            }
                                        }
                                    }
                                    let Some(line) = line else {
                                        break;
                                    };
                                    let mark = self.notes.marker(
                                        i,
                                        self.speech.paragraph() == Some(i)
                                            || self.find.and_then(|n| self.hits.get(n))
                                                == Some(&(self.page, i)),
                                        dark,
                                    );
                                    let job = flow::measure(
                                        ui,
                                        line,
                                        prefs,
                                        ui.available_width(),
                                        ink,
                                        mark,
                                    );
                                    let r = ui.add(egui::Label::new(job).wrap().selectable(true));
                                    if notes::paragraph_menu(&r, line) {
                                        self.excerpt = Some((i, 0));
                                    }
                                    if first.is_none() && ui.is_rect_visible(r.rect) {
                                        first = Some(i);
                                    }
                                    if self.jump == Some(i) || jumping == Some(i) {
                                        r.scroll_to_me(Some(Align::Center));
                                    }
                                    ui.add_space(prefs.font * prefs.paragraph);
                                }
                                if book.web.is_some() && page.lines.is_empty() {
                                    if self.failed {
                                        ui.weak("这一节暂时无法读取。已有缓存仍可用。");
                                        if ui.button("重新读取").clicked() {
                                            self.failed = false;
                                            self.retry = true;
                                        }
                                    } else {
                                        ui.spinner();
                                        ui.weak("正在读取正文");
                                    }
                                }
                            });
                            ui.add_space(prefs.below + 14.);
                        },
                    );
                })
            })
            .inner;
        prefs.ruler_at(ui, scroll.inner_rect, dark);
        self.delta = 0.;
        if let Some(i) = first {
            self.visible_line = i;
        }
        if book.web.is_some() && page.lines.is_empty() {
            return;
        }
        let extent = (scroll.content_size.y - scroll.inner_rect.height()).max(0.);
        if pending.is_some() && self.extent != extent && self.jump.is_none() {
            self.extent = extent;
            ui.ctx().request_repaint();
            return;
        }
        self.jump = None;
        self.pending = None;
        self.extent = extent;
        self.fraction = if extent > 0. {
            (scroll.state.offset.y / extent).clamp(0., 1.)
        } else {
            0.
        };
    }

    pub fn save_on_leave(&self, book: &Book, changes: &mut Changes) {
        if self.last_saved > 0 && !book.position.external {
            changes.location(&book.id);
        }
    }
}

pub(super) fn trim_title(value: &str, n: usize) -> String {
    let mut result: String = value.chars().take(n).collect();
    if result.len() < value.len() {
        result.push('…');
    }
    result
}

#[cfg(test)]
mod tests {
    use super::super::content::Chapter;
    use super::*;

    #[test]
    fn capped_search_still_navigates_and_input_takes_focus() {
        let doc = Document {
            chapters: vec![
                Chapter {
                    lines: vec!["起点".into()],
                    ..Default::default()
                },
                Chapter {
                    lines: vec!["两处 Match".into(); 2100],
                    ..Default::default()
                },
            ],
            ..Default::default()
        };
        let mut reader = Session::open(&Book::default(), doc);
        reader.toggle(Panel::Search);
        assert!(reader.focus_find);
        reader.query = "match".into();
        reader.search();
        assert_eq!(reader.hits.len(), 2000);
        assert_eq!(
            (reader.page, reader.jump, reader.find),
            (1, Some(0), Some(0))
        );
        reader.find(1999);
        assert_eq!(reader.jump, Some(1999));
        reader.query = "起点".into();
        reader.search();
        assert_eq!(
            (reader.page, reader.jump, reader.hits.len()),
            (0, Some(0), 1)
        );
    }
}
