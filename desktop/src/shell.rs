mod activity;
mod desk;
mod icons;
mod navigation;
mod pages;
mod paint;
mod prefs;
mod provision;
mod settings;
#[cfg(windows)]
mod title_bar;

use crate::shared::{Context, Store};
use activity::Activity;
use navigation::Search;
use pages::{Page, Sessions, MODULES};
use paint::Art;
pub(crate) use paint::{configure, icon};
use prefs::{live, Prefs, DESK};
use settings::Settings;
use std::time::{Duration, Instant};

#[derive(Default, Copy, Clone, PartialEq, Debug)]
enum Exit {
    #[default]
    Running,
    Blocked,
    Saved,
    Discarded,
}

pub struct Shell {
    store: Store,
    sessions: Sessions,
    art: Art,
    current: Page,
    history: Vec<(Page, String)>,
    query: String,
    search: Option<Search>,
    library_filter: String,
    prefs: Prefs,
    settings: Settings,
    #[cfg(windows)]
    icon_links: icons::Links,
    activity: Activity,
    notice: Option<(String, Instant)>,
    save_error: Option<String>,
    last_flush: Instant,
    next_ledger: Instant,
    ledger_preview: Option<(String, String)>,
    quick_ledger: bool,
    #[cfg(windows)]
    custom_frame: bool,
    exit: Exit,
}

impl Shell {
    pub fn new(ctx: &egui::Context, store: Store) -> Self {
        let prefs = Prefs::load(&store);
        prefs.apply(ctx);
        let current = if live(&store, prefs.start) {
            prefs.start
        } else {
            Page::Home
        };
        let activity = Activity::load(&store);
        let art = Art::load(ctx, prefs.icon);
        if prefs.icon != icons::Choice::Paws && !store.is_preview() {
            prefs.icon.apply_runtime(ctx);
        }
        Self {
            store,
            sessions: Sessions::default(),
            art,
            current,
            history: vec![],
            query: String::new(),
            search: None,
            library_filter: String::new(),
            prefs,
            settings: Settings::default(),
            #[cfg(windows)]
            icon_links: Default::default(),
            activity,
            notice: None,
            save_error: None,
            last_flush: Instant::now(),
            next_ledger: Instant::now(),
            ledger_preview: None,
            quick_ledger: false,
            #[cfg(windows)]
            custom_frame: false,
            exit: Exit::Running,
        }
    }

    fn notify(&mut self, msg: impl Into<String>) {
        self.notice = Some((msg.into(), Instant::now() + Duration::from_secs(5)));
    }
    fn stop(&mut self, p: Page) {
        if let Some(msg) = self.sessions.stop(p, &mut self.store) {
            self.notify(msg);
        }
    }

    fn go(&mut self, page: Page) {
        self.open(page, String::new(), true);
    }
    fn open(&mut self, page: Page, query: String, record: bool) {
        if !live(&self.store, page) {
            self.notify("该模块已停用，可在设置中重新开启。");
            return;
        }
        if self.current == page && self.query == query {
            return;
        }
        if self.current == Page::Ledger {
            self.query.clear();
        }
        if record {
            if self.history.len() == 32 {
                self.history.remove(0);
            }
            self.history
                .push((self.current, std::mem::take(&mut self.query)));
        }
        if self.current == Page::Ledger && page != self.current {
            self.stop(Page::Ledger);
        }
        if page != self.current {
            match self.current {
                Page::Devices => {
                    if let Some(devices) = self.sessions.devices.as_mut() {
                        devices.leave_gateway();
                    }
                }
                Page::Books => {
                    if let Some(books) = self.sessions.books.as_mut() {
                        books.leave_page();
                    }
                }
                Page::Feeds => {
                    if let Some(feeds) = self.sessions.feeds.as_mut() {
                        feeds.leave_page();
                    }
                }
                _ => {}
            }
        }
        if self.current == Page::Tools && page != self.current {
            if let Some(tools) = self.sessions.tools.as_mut() {
                tools.leave();
            }
        }
        if self.current != page {
            self.library_filter.clear();
        }
        self.current = page;
        self.query = query;
        self.prefs.visit(page);
        self.search = None;
    }

    fn back(&mut self) {
        if self.search.take().is_some() || self.sessions.back(self.current) {
            return;
        }
        if !self.query.is_empty() {
            self.query.clear();
            return;
        }
        while let Some((page, query)) = self.history.pop() {
            if live(&self.store, page) && (self.current != page || self.query != query) {
                self.open(page, query, false);
                return;
            }
        }
        self.open(Page::Home, String::new(), false);
    }

    fn enable(&mut self, page: Page, active: bool) {
        if !active && page == Page::Blog {
            if let Err(err) = self.prepare_draft() {
                self.notify(err);
                return;
            }
        }
        if let Err(e) = prefs::set_enabled(&mut self.store, page, active) {
            self.save_error = Some(e);
            return;
        }
        if page == Page::Ledger {
            self.prefs.ledger_card = 0;
            self.ledger_preview = None;
            self.next_ledger = Instant::now();
            self.quick_ledger = false;
        }
        if !active {
            self.stop(page);
            self.history.retain(|(p, _)| *p != page);
            if self.current == page {
                self.query.clear();
                self.search = None;
                self.back();
            }
        }
        self.flush();
    }

    fn process(&mut self, request: Option<String>, notice: Option<String>) {
        if let Some(msg) = notice {
            self.notify(msg);
        }
        if let Some(page) = request.as_deref().and_then(Page::parse) {
            if self.current == Page::Interests && page == Page::Blog {
                // Pass only the explicitly chosen name in memory, never via search or history.
                if let Some(entry) = self
                    .sessions
                    .interests
                    .as_mut()
                    .and_then(|p| p.take_topic_entry())
                {
                    if let Some(blog) = self.sessions.blog.as_mut() {
                        if let Err(error) = blog.open_topics(entry) {
                            self.notify(error);
                        }
                    }
                }
            }
            self.go(page);
        }
    }

    fn flush(&mut self) {
        self.last_flush = Instant::now();
        self.save_error = self.store.flush().err();
    }

    fn prepare_draft(&mut self) -> Result<(), String> {
        if let Some(blog) = self.sessions.blog.as_mut() {
            blog.prepare_close(&mut self.store)?;
        }
        Ok(())
    }

    pub fn shutdown(&mut self) -> Result<(), String> {
        if matches!(self.exit, Exit::Saved | Exit::Discarded) {
            return Ok(());
        }
        self.exit = Exit::Blocked;
        self.prepare_draft()?;
        self.activity.save(&mut self.store)?;
        for page in MODULES {
            self.stop(page);
        }
        self.store.flush()?;
        self.exit = Exit::Saved;
        Ok(())
    }

    fn closing(&mut self, ctx: &egui::Context) -> bool {
        let requested = ctx.input(|i| i.viewport().close_requested());
        if matches!(self.exit, Exit::Saved | Exit::Discarded) {
            return true;
        }
        if self.exit == Exit::Running {
            if !requested {
                return false;
            }
            match self.shutdown() {
                Ok(()) => return true,
                Err(e) => self.save_error = Some(e),
            }
        }
        if requested {
            ctx.send_viewport_cmd(egui::ViewportCommand::CancelClose);
        }
        egui::CentralPanel::default().show(ctx, |ui| {
            ui.heading("退出前有更改未保存");
            if let Some(e) = &self.save_error {
                ui.label(e);
            }
            ui.horizontal_wrapped(|ui| {
                if ui.button("重试保存并退出").clicked() {
                    match self.shutdown() {
                        Ok(()) => ctx.send_viewport_cmd(egui::ViewportCommand::Close),
                        Err(e) => self.save_error = Some(e),
                    }
                }
                if ui.button("返回应用").clicked() {
                    self.exit = Exit::Running;
                    self.save_error = None;
                    if self.sessions.blog.is_some() {
                        self.go(Page::Blog);
                    }
                    ctx.request_repaint();
                }
                if ui.button("放弃未保存的更改并退出").clicked() {
                    self.exit = Exit::Discarded;
                    ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                }
            });
        });
        true
    }

    fn integrated_title(&self) -> bool {
        cfg!(windows) && !self.prefs.native_title
    }

    pub fn show(&mut self, ctx: &egui::Context) {
        #[cfg(windows)]
        if self.icon_links.failed() {
            self.notify("窗口图标已更新，部分本机快捷方式未能更新。");
        }
        if self.current != Page::Settings || self.settings.section != settings::Section::General {
            self.settings.setup = Default::default();
        }
        if self.closing(ctx) {
            return;
        }
        let before = self.prefs.clone();
        let previous = self.current;
        let ledger_was_blocked = self.ledger_search_blocked();
        self.shortcuts(ctx);
        #[cfg(windows)]
        self.windows_header(ctx);
        self.sidebar(ctx);
        if !self.integrated_title() {
            self.top(ctx);
        }
        self.messages(ctx);
        if self.current != Page::Ledger
            && live(&self.store, Page::Ledger)
            && !self.store.is_preview()
        {
            if self.next_ledger <= Instant::now() {
                self.next_ledger = Instant::now() + Duration::from_secs(300);
                match crate::pages::ledger::background(&mut self.store) {
                    Ok(Some(msg)) => self.notify(msg),
                    Ok(None) => (),
                    Err(_) => self.notify("本机账本未能更新，请打开蜜蜂记账核对。"),
                }
                self.ledger_preview =
                    crate::pages::ledger::Ledger::widget(&self.store, self.prefs.ledger_card);
            }
            ctx.request_repaint_after(self.next_ledger.saturating_duration_since(Instant::now()));
        }
        let mut cx = Context {
            store: &mut self.store,
            query: &self.query,
            navigate: None,
            notice: None,
        };
        self.sessions.prepare(ctx, &mut cx, self.current);
        if let Some(ledger) = self.sessions.ledger.as_mut() {
            self.next_ledger = Instant::now();
            if std::mem::take(&mut self.quick_ledger) {
                ledger.quick_entry(ctx, cx.store);
            }
            if ledger.needs_renewals() {
                let sources = self
                    .sessions
                    .devices
                    .as_deref()
                    .into_iter()
                    .flat_map(|x| x.renewals())
                    .chain(
                        self.sessions
                            .ai
                            .as_deref()
                            .into_iter()
                            .flat_map(|x| x.renewals()),
                    )
                    .chain(
                        self.sessions
                            .nodes
                            .as_deref()
                            .into_iter()
                            .flat_map(|x| x.renewals()),
                    );
                ledger.renewals(sources.collect());
            }
            // Hide previously rendered totals while changing the book or its privacy settings.
            self.ledger_preview = None;
        }
        if let Some(player) = self.sessions.music.as_mut() {
            player.mini(ctx, &mut cx, self.current == Page::Music);
        }
        let (route, notice) = (cx.navigate, cx.notice);
        self.process(route, notice);
        let ledger = self.current == Page::Ledger;
        let tight = ctx.screen_rect().width() < 820.;
        let (gap, y) = if ledger {
            (if tight { 14 } else { 24 }, 14)
        } else if tight {
            (12, 12)
        } else {
            (20, 16)
        };
        let surface = if ledger {
            ctx.style().visuals.panel_fill
        } else {
            crate::desktop_ui::canvas(ctx.style().visuals.dark_mode)
        };
        egui::CentralPanel::default()
            .frame(
                egui::Frame::new()
                    .fill(surface)
                    .inner_margin(egui::Margin::symmetric(gap, y)),
            )
            .show(ctx, |ui| {
                // Keep the ledger's input geometry, typography and theme local to the ledger.
                if !ledger {
                    crate::desktop_ui::theme(ui);
                }
                ui.push_id(self.current.id(), |ui| match self.current {
                    Page::Home | Page::Library => self.desk(ui),
                    Page::Settings => self.settings_ui(ui),
                    page => {
                        // The palette paints after this page. Block the underlying
                        // RSS controls even on the opening pass, before egui has
                        // a modal layer, and leave all input for the palette.
                        if page == Page::Feeds && self.search.is_some() {
                            ui.disable();
                        }
                        let mut cx = Context {
                            store: &mut self.store,
                            query: &self.query,
                            navigate: None,
                            notice: None,
                        };
                        self.sessions.ui(page, ui, &mut cx);
                        let (route, notice) = (cx.navigate, cx.notice);
                        self.process(route, notice);
                    }
                });
            });
        // A timeout is detected in prepare(), while immediate lock is a page
        // action. Repaint the header without the prior query before presenting it.
        if self.scrub_ledger_search(ledger_was_blocked, self.ledger_search_blocked()) {
            ctx.request_discard("ledger search cleared on lock");
        }
        self.palette(ctx);
        self.widgets(ctx);
        if self.prefs.focus_time && !self.store.is_preview() {
            self.activity.update(ctx, self.current);
        } else {
            self.activity.pause();
        }
        if before != self.prefs {
            if before.zoom != self.prefs.zoom || before.theme != self.prefs.theme {
                self.prefs.apply(ctx);
            }
            if let Err(e) = self.store.put(DESK, &self.prefs) {
                self.prefs.icon = before.icon;
                self.save_error = Some(e);
            } else if self.prefs.icon != before.icon {
                self.apply_icon(ctx);
            }
            ctx.request_repaint();
        }
        if previous != self.current {
            ctx.request_repaint();
        }
        if self.store.dirty() || self.activity.needs_save() {
            let due = Duration::from_millis(750).saturating_sub(self.last_flush.elapsed());
            if self.save_error.is_none() && due.is_zero() {
                if let Err(e) = self.activity.save(&mut self.store) {
                    self.save_error = Some(e);
                } else {
                    self.flush();
                }
            } else if self.save_error.is_none() {
                ctx.request_repaint_after(due);
            }
        }
    }

    fn messages(&mut self, ctx: &egui::Context) {
        if let Some(e) = self.save_error.clone() {
            egui::TopBottomPanel::top("save-error").show(ctx, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(ui.visuals().error_fg_color, e);
                    if ui.button("重试保存").clicked() {
                        self.flush();
                    }
                });
            });
        }
        if let Some((msg, until)) = &self.notice {
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() {
                self.notice = None;
                return;
            }
            ctx.request_repaint_after(left);
            let mut dismiss = false;
            egui::TopBottomPanel::top("notice").show(ctx, |ui| {
                ui.horizontal(|ui| {
                    dismiss = ui.small_button("关闭").clicked();
                    ui.add(egui::Label::new(msg).truncate()).on_hover_text(msg);
                });
            });
            if dismiss {
                self.notice = None;
            }
        }
    }

    pub fn smoke_step(&mut self, id: &str) -> bool {
        if id == "search" {
            if !self.store.is_preview() {
                return false;
            }
            if self.search.is_none() {
                self.start_search();
            }
            return true;
        }
        let playlist = matches!(id, "music-wall" | "music-playlist");
        let Some(page) = Page::parse(if playlist { "music" } else { id }) else {
            return false;
        };
        if !self.store.is_preview() || !live(&self.store, page) {
            return false;
        }
        if playlist {
            let music = self.sessions.music.get_or_insert_with(Box::default);
            if !music.seed_playlist_preview(&self.store, id == "music-playlist") {
                return false;
            }
        }
        if page == Page::Ai
            && self.current != page
            && crate::pages::devices::Ai::seed_preview(&mut self.store).is_err()
        {
            return false;
        }
        self.go(page);
        self.current == page
    }
}

#[cfg(test)]
mod tests;
