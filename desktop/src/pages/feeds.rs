//! Native RSS with a local account, direct Google Reader API accounts and
//! isolated offline article caches. No browser engine or background service.
mod parser;
mod state;
use super::books::{decode, digest, markup, read_binary, runtime};

mod article;
mod controls;
mod direct;

pub(crate) fn provision(
    store: &mut Store,
    endpoint: &str,
    user: &str,
    auth: &str,
) -> Result<(), String> {
    if auth.trim() != auth
        || auth.is_empty()
        || auth.len() > 8192
        || !auth.bytes().all(|b| b.is_ascii_graphic())
    {
        return Err("订阅授权格式错误".into());
    }
    let mut accounts = match store.get::<serde_json::Value>("feeds.accounts.v1") {
        Some(v) => serde_json::from_value::<Accounts>(v).map_err(|_| "原有订阅账号无法读取")?,
        None => Accounts::default(),
    };
    let a = direct::account(Provider::Fresh, endpoint, user)?;
    if a.endpoint != endpoint
        || accounts.list.iter().any(Account::remote)
        || store.secret(&a.secret()).is_some()
    {
        return Err("已有订阅连接或地址不符，原订阅已保留".into());
    }
    let secret = a.secret();
    accounts.add(a)?;
    let lib = Library::restore(store, &accounts.current)?;
    store.set_secret(&secret, Some(auth))?;
    lib.save(store, &accounts.current)?;
    store.put("feeds.accounts.v1", &accounts)?;
    store.put("feeds.first.refresh.v1", &accounts.current)
}

use crate::shared::{now_ms, Context, Store};
use egui::{Color32, RichText, Ui, Vec2};
use runtime::{
    accent, action, address, get, media, surface, tabs, time_label, Cache, Cancel, Job, Picture,
    Pictures,
};
use state::{Account, Accounts, Body, Entry, Flag, Library, Origin, Provider, Source};
use std::{
    collections::{BTreeSet, VecDeque},
    time::Duration,
};

#[derive(PartialEq, Default)]
enum Panel {
    #[default]
    Articles,
    Subscriptions,
    Settings,
}

#[derive(PartialEq, Default, Clone, Copy)]
enum Filter {
    #[default]
    All,
    Unread,
    Stars,
}

#[derive(Default)]
struct Connect {
    kind: Provider,
    url: String,
    name: String,
    password: String,
}
impl Drop for Connect {
    fn drop(&mut self) {
        use zeroize::Zeroize;
        self.password.zeroize();
        self.url.zeroize();
    }
}

enum Update {
    NewAccount(Account, direct::Auth, Vec<Source>),
    Remote(direct::Batch, bool),
    Local(Source, Vec<Entry>),
    Preview(Vec<Source>, usize),
    Export(usize, usize),
    Pushed(Vec<direct::Target>),
}

#[derive(Default)]
pub struct Feeds {
    accounts: Accounts,
    data: Library,
    ready: bool,
    invalid: bool,
    cache: Option<Cache>,
    dirty: bool,
    panel: Panel,
    filter: Filter,
    from: String,
    group: String,
    query: String,
    workspace_query: String,
    jobs: Option<Job<Update>>,
    task: String,
    message: String,
    queue: VecDeque<String>,
    loading: Option<String>,
    failed: usize,
    added: usize,
    cursor: String,
    star_cursor: String,
    pending: Option<Vec<direct::Target>>,
    last_check: i64,
    connect: Connect,
    confirm_login: Option<String>,
    edit: Option<Source>,
    remove: Option<String>,
    url: String,
    source_filter: String,
    nav_query: String,
    collapsed_groups: BTreeSet<String>,
    hide_queue: bool,
    source_group: String,
    preview: Vec<Source>,
    selected: BTreeSet<String>,
    pictures: Pictures,
    reader: Option<article::Reader>,
    shown: usize,
}

impl Feeds {
    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.ready {
            self.ready = true;
            match self.initialize(cx.store) {
                Ok(()) => {}
                Err(e) => {
                    self.message = e;
                    self.invalid = true;
                    cx.store.remove("feeds.sync.scope.v1");
                    cx.store.remove("feeds.sync.ids.v1");
                }
            }
        }
        if self.invalid {
            return;
        }
        if let Some(account) = cx.store.get::<String>("feeds.first.refresh.v1") {
            cx.store.remove("feeds.first.refresh.v1");
            if self.remote() && account == self.accounts.current && self.jobs.is_none() {
                self.refresh(ctx, cx.store, false, false);
            }
        }
        for change in cx.store.take_incoming("feeds") {
            if self.data.accept(change) {
                self.dirty = true;
                self.pending = None;
            }
        }
        self.pictures.tick(ctx);
        if let Some(outcome) = self.jobs.as_ref().and_then(Job::poll) {
            self.jobs = None;
            let local = self.loading.take();
            if let Err(e) = outcome.and_then(|u| self.receive(u, cx.store)) {
                self.message = e;
                if let Some(id) = local.as_ref() {
                    if let Some(s) = self.data.sources.iter_mut().find(|s| s.id == *id) {
                        s.issue = self.message.clone();
                        self.dirty = true;
                    }
                    self.failed += 1;
                }
            }
            if local.is_some() && self.queue.is_empty() {
                self.message = if self.failed == 0 {
                    format!("已更新，新增 {} 篇", self.added)
                } else {
                    format!(
                        "新增 {} 篇，{} 个来源未能更新。请在订阅源中查看详情",
                        self.added, self.failed
                    )
                };
            }
        }
        self.article_tick(ctx, cx.store);
        if self.jobs.is_none() && !cx.store.is_preview() {
            if !self.queue.is_empty() {
                self.next_local(ctx);
            } else {
                let now = now_ms();
                if now.saturating_sub(self.last_check) >= 30_000 {
                    self.last_check = now;
                    self.automatic(ctx, cx.store, now);
                }
                if self.data.prefs.minutes > 0
                    || self
                        .data
                        .sources
                        .iter()
                        .any(|s| s.minutes.is_some_and(|m| m > 0))
                {
                    ctx.request_repaint_after(Duration::from_secs(30));
                }
            }
        }
        if let Err(e) = self.save(cx.store) {
            cx.notice = Some(e);
        }
    }
    fn initialize(&mut self, store: &mut Store) -> Result<(), String> {
        let accounts = match store.get::<Accounts>("feeds.accounts.v1") {
            Some(v) => v,
            None if store
                .get::<serde_json::Value>("feeds.accounts.v1")
                .is_some() =>
            {
                return Err("无法读取原有 RSS 账号，已保留原资料".into())
            }
            None => Accounts::default(),
        };
        self.load(accounts, store, None, None)
    }
    fn save(&mut self, store: &mut Store) -> Result<(), String> {
        if self.dirty && self.ready && !self.invalid {
            self.data.save(store, &self.accounts.current)?;
            self.dirty = false;
        }
        Ok(())
    }
    fn load(
        &mut self,
        accounts: Accounts,
        store: &mut Store,
        auth: Option<direct::Auth>,
        directory: Option<Vec<Source>>,
    ) -> Result<(), String> {
        self.save(store)?;
        let selected = accounts.active().ok_or("找不到原阅读账号")?;
        if direct::account(selected.provider, &selected.endpoint, &selected.user)? != *selected {
            return Err("原阅读账号地址无法确认".into());
        }
        let scope = &accounts.current;
        let mut data = Library::restore(store, scope)?;
        if let Some(sources) = directory {
            data.install_directory(sources);
        }
        let cache = state::open_cache(store, scope)?;
        if let Some(token) = auth {
            store.set_secret(&selected.secret(), Some(token.as_str()))?;
        }
        store.put("feeds.accounts.v1", &accounts)?;
        data.save(store, scope)?;
        // All jobs, image requests, delayed actions, searches and selections
        // belong to the previous account. Dropping their receivers invalidates them.
        *self = Self {
            accounts,
            data,
            cache: Some(cache),
            ready: true,
            shown: 40,
            ..Default::default()
        };
        Ok(())
    }
    fn remote(&self) -> bool {
        self.accounts.active().is_some_and(Account::remote)
    }
    fn auth(&self, store: &Store) -> Result<(Account, direct::Auth), String> {
        let a = self
            .accounts
            .active()
            .filter(|a| a.remote())
            .ok_or("请先连接阅读账号")?;
        let auth = store.secret(&a.secret()).ok_or("登录已移除，请重新连接")?;
        Ok((a.clone(), zeroize::Zeroizing::new(auth)))
    }
    fn receive(&mut self, event: Update, store: &mut Store) -> Result<(), String> {
        match event {
            Update::NewAccount(account, secret, dir) => {
                let mut accounts = self.accounts.clone();
                accounts.add(account)?;
                self.load(accounts, store, Some(secret), Some(dir))?;
                self.message = "连接成功，可刷新最新文章".into();
            }
            Update::Local(source, rows) => {
                if let Some(old) = self.data.sources.iter_mut().find(|v| v.id == source.id) {
                    self.added += rows
                        .iter()
                        .filter(|item| self.data.entries.iter().all(|r| r.key != item.key))
                        .count();
                    old.last = source.last;
                    old.icon = source.icon;
                    old.issue.clear();
                    if old.title.is_empty()
                        || address(&old.url, None)
                            .is_some_and(|u| parser::site_title(&u) == old.title)
                    {
                        old.title = source.title;
                    }
                    self.data.merge(rows);
                    self.data.refreshed = now_ms();
                    self.dirty = true;
                }
            }
            Update::Remote(batch, stars) => {
                if stars {
                    self.star_cursor = batch.cursor;
                } else {
                    self.cursor = batch.cursor;
                }
                self.message = format!("已从服务器取得 {} 篇", batch.rows.len());
                self.data.install_directory(batch.directory);
                self.data.merge(batch.rows);
                if self
                    .reader
                    .as_ref()
                    .is_some_and(|r| self.data.row(&r.id).is_none())
                {
                    self.reader = None;
                }
                self.data.refreshed = now_ms();
                self.dirty = true;
            }
            Update::Preview(sources, n) => {
                let seen: BTreeSet<_> = self.data.sources.iter().map(|s| s.id.as_str()).collect();
                self.selected = sources
                    .iter()
                    .filter(|s| !seen.contains(s.id.as_str()))
                    .map(|s| s.id.clone())
                    .collect();
                self.message = format!(
                    "可导入 {} 个新来源，跳过 {} 个重复或不兼容的链接",
                    self.selected.len(),
                    sources.len() - self.selected.len() + n
                );
                self.preview = sources;
            }
            Update::Export(written, skipped) => {
                self.message =
                    format!("已导出 {written} 个订阅，另有 {skipped} 个缺少公开地址或带查询参数")
            }
            Update::Pushed(targets) => {
                for t in &targets {
                    if let Some(e) = self.data.row_mut(&t.key) {
                        if e.origin(t.flag) == Origin::Edited && e.value(t.flag) == t.value {
                            e.set(t.flag, t.value, Origin::Service);
                        }
                    }
                }
                self.dirty = true;
                self.message = format!("服务已确认 {} 条标记", targets.len());
            }
        }
        Ok(())
    }
    fn start(
        &mut self,
        ctx: &egui::Context,
        name: &str,
        task: impl FnOnce(Cancel) -> Result<Update, String> + Send + 'static,
    ) {
        if self.jobs.is_some() {
            self.message = "请等待当前操作结束，或先取消".into();
            return;
        }
        self.task = name.into();
        self.message.clear();
        self.jobs = Some(Job::launch(ctx, task));
    }
    fn cancel(&mut self) {
        self.jobs = None;
        self.loading = None;
        self.queue.clear();
        self.message = if self.task == "提交标记" {
            "已停止等待。服务可能已收到修改，请先刷新核对".into()
        } else {
            "已取消".into()
        };
        self.task.clear();
    }
    pub fn leave_page(&mut self) {
        if let Some(r) = self.reader.as_mut() {
            r.speech.stop();
        }
    }
    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        self.cancel();
        self.leave_article();
        self.pictures.reset();
        self.connect = Connect::default();
        self.url.clear();
        if let Err(e) = self.save(cx.store) {
            cx.notice = Some(e);
        }
    }
    pub fn back(&mut self) -> bool {
        if let Some(r) = self.reader.as_mut() {
            if !r.back() {
                self.leave_article();
            }
        } else if self.pending.take().is_some()
            || self.edit.take().is_some()
            || self.remove.take().is_some()
            || self.confirm_login.take().is_some()
        {
        } else if !self.preview.is_empty() {
            self.preview.clear();
            self.selected.clear();
        } else if self.jobs.is_some() {
            self.cancel();
        } else if self.panel != Panel::Articles {
            self.connect = Connect::default();
            self.panel = Panel::Articles;
        } else if !self.from.is_empty() || !self.group.is_empty() {
            self.from.clear();
            self.group.clear();
        } else {
            return false;
        }
        true
    }

    fn start_local(&mut self, ctx: &egui::Context, ids: Vec<String>) {
        if self.jobs.is_some() {
            return;
        }
        self.failed = 0;
        self.added = 0;
        self.queue = ids.into();
        if self.queue.is_empty() {
            self.message = "请先添加订阅源".into();
        } else {
            self.next_local(ctx);
        }
    }
    fn next_local(&mut self, ctx: &egui::Context) {
        let Some(cache) = self.cache.clone() else {
            return;
        };
        while let Some(id) = self.queue.pop_front() {
            let Some(row) = self.data.sources.iter_mut().find(|s| s.id == id) else {
                continue;
            };
            row.attempted = now_ms();
            let mut source = row.clone();
            self.dirty = true;
            self.loading = Some(id);
            let scope = self.accounts.current.clone();
            self.start(
                ctx,
                &format!("正在更新 · 还剩 {} 个来源", self.queue.len() + 1),
                move |cancel| {
                    let link = address(&source.url, None).ok_or("原订阅地址无效")?;
                    let (_, bytes) = get(&link, parser::FEED_LIMIT, &cancel)?;
                    let doc = parser::parse(&decode(&bytes)?, &scope, &source)?;
                    let mut entries = Vec::new();
                    for (mut row, body) in doc.rows {
                        cancel.check()?;
                        row.body = body.cache(&cache, &cancel)?;
                        entries.push(row);
                    }
                    cache.prune();
                    if !doc.title.is_empty() {
                        source.title = doc.title;
                    }
                    source.icon = if doc.icon.is_empty() {
                        parser::icon("", link.as_str(), &link)
                    } else {
                        doc.icon
                    };
                    source.last = now_ms();
                    Ok(Update::Local(source, entries))
                },
            );
            break;
        }
    }
    fn automatic(&mut self, ctx: &egui::Context, store: &Store, now: i64) {
        if self.remote() {
            if state::next_check(
                self.data.refreshed.max(self.data.attempted),
                self.data.prefs.minutes,
            )
            .is_some_and(|t| t <= now)
            {
                self.refresh(ctx, store, false, false);
            }
        } else {
            let ids = self
                .data
                .sources
                .iter()
                .filter(|s| s.due_at(self.data.prefs.minutes).is_some_and(|t| t <= now))
                .map(|s| s.id.clone())
                .collect::<Vec<_>>();
            if !ids.is_empty() {
                self.start_local(ctx, ids);
            }
        }
    }
    fn refresh(&mut self, ctx: &egui::Context, store: &Store, more: bool, stars: bool) {
        if store.is_preview() {
            self.message = "预览中不连接外部服务".into();
            return;
        }
        if !self.remote() {
            self.start_local(
                ctx,
                self.data
                    .sources
                    .iter()
                    .filter(|s| self.from.is_empty() || self.from == s.id)
                    .filter(|s| self.group.is_empty() || self.group == s.group)
                    .map(|s| s.id.clone())
                    .collect(),
            );
        } else if let Some(cache) = self.cache.clone() {
            let (account, auth) = match self.auth(store) {
                Ok(v) => v,
                Err(e) => {
                    self.message = e;
                    return;
                }
            };
            let cursor = if !more {
                String::new()
            } else if stars {
                self.star_cursor.clone()
            } else {
                self.cursor.clone()
            };
            self.data.attempted = now_ms();
            self.dirty = true;
            self.start(ctx, "更新订阅", move |cancel| {
                let batch =
                    direct::Session::new(&account, &auth, &cancel)?.load(&cursor, stars, &cache)?;
                cache.prune();
                Ok(Update::Remote(batch, stars))
            });
        }
    }
    fn mark(&mut self, store: &mut Store, id: &str, flag: Flag, value: bool) {
        let remote = self.remote();
        if let Some(row) = self.data.row_mut(id) {
            row.set(
                flag,
                value,
                if remote {
                    Origin::Edited
                } else {
                    Origin::Device
                },
            );
            let (id, json) = row.record(flag);
            self.dirty = true;
            self.pending = None;
            if let Err(e) = store.publish("feeds", &id, Some(json)) {
                self.message = e;
            }
        }
    }
    fn submit(&mut self, ctx: &egui::Context, store: &mut Store) {
        let Some(targets) = self.pending.take() else {
            return;
        };
        if store.is_preview() {
            self.message = "预览中不写回服务器".into();
            return;
        }
        let (account, auth) = match self.auth(store) {
            Ok(v) => v,
            Err(e) => {
                self.message = e;
                return;
            }
        };
        if let Err(e) = self.save(store).and_then(|_| store.flush()) {
            self.message = e;
            return;
        }
        self.start(ctx, "提交标记", move |cancel| {
            direct::Session::new(&account, &auth, &cancel)?.submit(&targets)?;
            Ok(Update::Pushed(targets))
        });
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let ctx = ui.ctx().clone();
        if !self.ready {
            self.tick(&ctx, cx);
        }
        if self.invalid {
            ui.label(&self.message);
            return;
        }
        if self.workspace_query != cx.query {
            self.leave_article();
            self.workspace_query = cx.query.to_owned();
            self.shown = 40;
        }
        if self.jobs.is_some() {
            ui.horizontal_wrapped(|ui| {
                ui.spinner();
                ui.weak(&self.task);
                if ui.small_button("取消").clicked() {
                    self.cancel();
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
        if self.reader.is_some() && (self.hide_queue || !article::can_split(ui.available_size())) {
            self.article_workspace(ui, cx);
            return;
        }
        let wide = ui.available_width() >= 730.;
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().button_padding = egui::vec2(9., 4.);
            ui.spacing_mut().interact_size.y = 28.;
            ui.spacing_mut().item_spacing = egui::vec2(6., 4.);
            ui.label(RichText::new("RSS 阅读").size(21.).strong());
            if !wide && ui.available_size_before_wrap().x < 266. {
                ui.end_row();
            }
            tabs(ui).corner_radius(9).inner_margin(3).show(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .selectable_value(&mut self.panel, Panel::Articles, "最新文章")
                        .clicked()
                    {
                        self.leave_article();
                    }
                    ui.selectable_value(&mut self.panel, Panel::Subscriptions, "订阅源");
                    ui.selectable_value(&mut self.panel, Panel::Settings, "设置");
                });
            });
            let label = if self.accounts.list.len() > 1 || self.remote() {
                self.accounts
                    .active()
                    .map(|a| a.user.clone())
                    .unwrap_or_default()
            } else {
                "本地".to_string()
            };
            let mut controls = |ui: &mut Ui| {
                if self.panel != Panel::Settings
                    && self.jobs.is_none()
                    && action(ui, "刷新")
                        .on_hover_text(format!("上次更新 · {}", time_label(self.data.refreshed)))
                        .clicked()
                {
                    self.refresh(
                        &ctx,
                        cx.store,
                        false,
                        self.filter == Filter::Stars && self.panel == Panel::Articles,
                    );
                }
                if ui
                    .button(format!("账号 · {}", parser::clean(&label, 10)))
                    .on_hover_text("选择账号")
                    .clicked()
                {
                    self.panel = Panel::Settings;
                }
            };
            if wide {
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), controls);
            } else {
                controls(ui);
            }
        });
        if self.panel != Panel::Articles {
            self.leave_article();
        }
        if self.panel != Panel::Settings {
            self.connect = Connect::default();
        }
        match self.panel {
            Panel::Articles => self.article_workspace(ui, cx),
            Panel::Subscriptions => self.subscriptions_ui(ui, cx),
            Panel::Settings => self.settings_ui(ui, cx),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn native_tabs_account_switch_drops_old_article_and_sync_authority() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut cx = Context {
            store: &mut store,
            notice: None,
            navigate: None,
            query: "",
        };
        let mut feeds = Feeds::default();
        feeds.tick(&ctx, &mut cx);
        let account = feeds.accounts.current.clone();
        let source = Source::local(&account, "https://example.org/rss", "测试来源", "组一");
        let input="<rss><channel><item><guid>id-1</guid><title>合成文章</title><description>短正文</description></item></channel></rss>";
        let (mut entry, body) = parser::parse(input, &account, &source)
            .unwrap()
            .rows
            .pop()
            .unwrap();
        entry.body = body
            .cache(feeds.cache.as_ref().unwrap(), &Cancel::default())
            .unwrap();
        let key = entry.key.clone();
        feeds.data.sources.push(source.clone());
        feeds
            .receive(Update::Local(source, vec![entry]), cx.store)
            .unwrap();
        feeds.mark(cx.store, &key, Flag::Star, true);
        feeds.save(cx.store).unwrap();
        assert_eq!(
            cx.store.get::<String>("feeds.sync.scope.v1").unwrap(),
            account
        );
        assert_eq!(
            cx.store.get::<Vec<String>>("feeds.sync.ids.v1").unwrap(),
            [key.clone()]
        );
        let pending = cx.store.pending();
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].value, json!({"version":1,"starred":true}));
        let frame = |page: &mut Feeds, cx: &mut Context<'_>, width: f32| {
            let raw = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    Vec2::new(width, 600.),
                )),
                ..Default::default()
            };
            let output = ctx.run(raw, |ctx| {
                page.tick(ctx, cx);
                egui::CentralPanel::default().show(ctx, |ui| page.ui(ui, cx));
            });
            assert!(!output.shapes.is_empty());
            output
        };
        for panel in [
            Panel::Articles,
            Panel::Subscriptions,
            Panel::Settings,
            Panel::Articles,
        ] {
            feeds.panel = panel;
            frame(&mut feeds, &mut cx, 520.);
        }
        feeds.panel = Panel::Articles;
        let out = frame(&mut feeds, &mut cx, 520.);
        assert!(out.shapes.iter().any(|item| match &item.shape {
            egui::Shape::Text(text) => text.galley.text() == "当前 1 篇 · 未读 1 篇",
            _ => false,
        }));
        feeds.nav_query = "测试来源".into();
        feeds.collapsed_groups.insert("组一".into());
        frame(&mut feeds, &mut cx, 1280.);
        feeds.open_article(&ctx, cx.store, &key, vec![key.clone()]);
        frame(&mut feeds, &mut cx, 860.);
        assert!(feeds.reader.is_some());
        let orig = feeds.accounts.clone();
        let mut next = orig.clone();
        next.add(Account::local("其他账号")).unwrap();
        feeds.load(next, cx.store, None, None).unwrap();
        assert!(feeds.reader.is_none() && feeds.data.entries.is_empty() && feeds.jobs.is_none());
        assert!(feeds.nav_query.is_empty());
        assert!(feeds.collapsed_groups.is_empty());
        assert!(cx
            .store
            .get::<Vec<String>>("feeds.sync.ids.v1")
            .unwrap()
            .is_empty());
        assert_ne!(
            cx.store.get::<String>("feeds.sync.scope.v1").unwrap(),
            account
        );
        feeds.load(orig, cx.store, None, None).unwrap();
        assert!(feeds.data.entries[0].starred);
        assert_eq!(cx.store.pending(), pending);
    }
    #[test]
    fn per_feed_scheduler_honors_manual_and_custom_values() {
        let mut s = Source {
            last: 10_000,
            attempted: 20_000,
            ..Default::default()
        };
        assert_eq!(s.due_at(0), None);
        assert_eq!(s.due_at(47), Some(20_000 + 47 * 60_000));
        s.minutes = Some(0);
        assert_eq!(s.due_at(47), None);
        s.minutes = Some(11);
        assert_eq!(s.due_at(0), Some(20_000 + 11 * 60_000));
    }
}
