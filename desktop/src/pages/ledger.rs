//! Native BeeCount and a separate, offline-only desktop book.
mod attachments;
mod cloud;
mod cloud_ops;
mod data;
mod entry;
mod exchange;
mod fx;
mod habits;
mod local;
mod model;
mod operations;
#[cfg(windows)]
mod privacy;
mod workspace;

pub(crate) use workspace::background;
use workspace::{Command, Desk, Panel};
mod ui;
mod vault;
mod wire;

use crate::shared::{Context as Host, Store};
use chrono::{Months, NaiveDate};
use cloud::{Loaded, Pending, Query, Read, Reply, Tab, Task, View, Worker, Write};
use model::*;
use vault::Saved;
use wire::Login;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
enum Sheet {
    #[default]
    Main,
    Login,
    Forget,
    Choose,
    Settings,
    Tools,
    Manage,
    Exchange,
    Edit,
    Preview,
    Detail,
    Remove,
    Filter,
    Pending,
}
#[derive(Default)]
struct Form {
    tools: operations::Tools,
    login: Login,
    draft: Option<Draft>,
    row: Option<Row>,
    filter: Filter,
    month: String,
    first: u32,
    budget: String,
    checked: bool,
    entry: entry::Entry,
    reminder: Option<u8>,
    card_lead: Option<u8>,
}
#[derive(Default)]
enum Action {
    Tool(operations::Run),
    #[default]
    None,
    Back,
    Login,
    Connect,
    Forget,
    Unlink,
    Cloud,
    Choose(usize),
    Local,
    Refresh,
    Settings,
    Apply,
    Period(i8),
    Jump,
    Tab(Tab),
    Expand,
    More,
    Filter,
    Find(Filter),
    New,
    Edit,
    Preview,
    Confirm,
    Detail(usize),
    Remove,
    Delete,
    Pending,
    Review,
    Acknowledge,
    Cancel,
    LocalCommand(Command),
}

/// Constructed on entry. The host also deactivates this page on navigation.
#[derive(Default)]
pub struct Ledger {
    #[cfg(windows)]
    privacy: privacy::Gate,
    cloud_ops: cloud_ops::State,
    ready: bool,
    locked: bool,
    synthetic: bool,
    shown: usize,
    local: LocalBook,
    library: local::Library,
    exchange: exchange::Exchange,
    attachments: attachments::Panel,
    mirror: exchange::mirror::Panel,
    desk: Desk,
    saved: Option<Saved>,
    loaded: Option<Box<Loaded>>,
    catalog: Catalog,
    sheet: Sheet,
    form: Form,
    worker: Option<Worker>,
    error: Option<&'static str>,
    status: Option<&'static str>,
}
impl Ledger {
    fn pending(&self) -> Option<&Pending> {
        self.saved.as_ref()?.pending.as_ref()
    }
    fn linked(&self) -> Result<&Saved> {
        self.saved.as_ref().ok_or(DENIED)
    }
    fn current(&self) -> Result<&Loaded> {
        self.loaded.as_deref().ok_or(CHANGED)
    }
    fn set_view(&mut self, loaded: Box<Loaded>) {
        self.cloud_ops.on_view(loaded.context.as_ref());
        self.sheet = Sheet::Main;
        self.form = Form {
            month: loaded.window.month.format(MONTH).to_string(),
            ..Default::default()
        };
        self.shown = 100;
        self.desk.close_editor();
        self.desk.selected.clear();
        self.desk.cache = Default::default();
        self.desk.wealth.invalidate();
        self.attachments = Default::default();
        if loaded.context.is_none() {
            if loaded.query.tab == Tab::Flow {
                self.desk.filter = loaded.query.filter.clone();
                self.desk.panel = Panel::Transactions;
            } else if self.desk.panel.tab() != loaded.query.tab {
                self.desk.panel = if loaded.query.tab == Tab::Profile {
                    Panel::Assets
                } else {
                    Panel::Overview
                };
            }
        }
        self.loaded = Some(loaded);
    }
    fn show_local(&mut self, q: Query) -> Result<()> {
        self.set_view(Box::new(Loaded::local(&self.local, q)?));
        Ok(())
    }
    fn load(&mut self, store: &mut Store) -> Result<()> {
        self.ready = true;
        self.synthetic = store.is_preview();
        (self.local, self.library) = vault::load_library(store)?;
        self.saved = vault::connection(store)?;
        self.show_local(Query::default())?;
        store.summary("ledger", "蜜蜂记账", "查看收支或记一笔");
        Ok(())
    }

    pub fn tick(&mut self, _ctx: &egui::Context, cx: &mut Host<'_>) {
        #[cfg(windows)]
        if self.privacy_tick(_ctx, cx.store) {
            return;
        }
        self.poll_cloud(_ctx);
        if !self.ready {
            if let Err(e) = self.load(cx.store) {
                self.locked = true;
                self.error = Some(e);
            }
        }
        #[cfg(windows)]
        if self.pending_entry() {
            self.quick_entry(_ctx, cx.store);
        }
        self.clock(cx, _ctx);
        self.mirror_tick(_ctx, cx.store);
        if let Some(worker) = self.worker.as_mut() {
            let result = match worker.reply.try_recv() {
                Ok(r) => r,
                Err(tokio::sync::oneshot::error::TryRecvError::Empty) => return,
                Err(tokio::sync::oneshot::error::TryRecvError::Closed) => Err(NETWORK),
            };
            self.worker = None;
            if let Err(e) = result.and_then(|r| self.receive(_ctx, cx.store, r)) {
                self.fail(e);
            }
        }
    }
    pub fn deactivate(&mut self, _cx: &mut Host<'_>) {
        // Drop the worker first. A request already received by the service is never replayed.
        self.worker = None;
        *self = Self::default();
    }
    pub fn back(&mut self) -> bool {
        #[cfg(windows)]
        if self.privacy.blocked() {
            return false;
        }
        if self.worker.is_some() {
            self.cancel();
            return true;
        }
        if self.sheet == Sheet::Tools && self.tools_back() {
            self.error = None;
            return true;
        }
        if self.cloud_ops.back() {
            return true;
        }
        if self.sheet == Sheet::Main
            && self.desk.panel == Panel::Assets
            && !self.desk.wealth.focus.is_empty()
            && self.loaded.as_ref().is_some_and(|v| v.context.is_none())
        {
            self.desk.wealth.focus("");
            return true;
        }
        match self.sheet {
            Sheet::Main
                if self.loaded.as_ref().is_some_and(|v| v.context.is_none())
                    && self.desk.panel != Panel::Overview =>
            {
                self.desk.panel = Panel::Overview;
                if let Err(e) = self.show_local(Query::default()) {
                    self.error = Some(e);
                }
                return true;
            }
            Sheet::Main => return false,
            Sheet::Preview => {
                self.form.row = None;
                self.sheet = Sheet::Edit;
            }
            Sheet::Remove => self.sheet = Sheet::Detail,
            Sheet::Forget => self.sheet = Sheet::Login,
            _ => {
                self.desk.close_editor();
                if self.sheet == Sheet::Exchange {
                    self.exchange = Default::default();
                    self.attachments = Default::default();
                }
                self.sheet = Sheet::Main;
                self.form = Form {
                    month: self.form.month.clone(),
                    ..Default::default()
                };
                self.catalog = Catalog::default();
            }
        }
        self.error = None;
        true
    }
    fn cancel(&mut self) {
        self.worker = None;
        self.cloud_ops.pause();
        self.status = Some(if self.pending().is_some() {
            "已停止等待，服务可能已收到写入。请核对流水。"
        } else {
            "请求已取消。"
        });
    }
    fn fail(&mut self, e: &'static str) {
        self.cloud_ops.pause();
        self.error = Some(e);
        if matches!(e, DENIED | OWNER | CHANGED) && self.sheet != Sheet::Login {
            self.catalog = Catalog::default();
            if self.loaded.as_ref().is_some_and(|v| v.context.is_some())
                || self.sheet == Sheet::Choose
            {
                self.loaded = None;
                self.form = Form::default();
                self.sheet = Sheet::Main;
                if self.show_local(Query::default()).is_err() {
                    self.locked = true;
                }
            }
        }
        if self.pending().is_some() && self.status.is_none() {
            self.status = Some("提交结果尚待核对，请勿重复记账。");
        }
    }
    fn start(&mut self, ctx: &egui::Context, task: Task) -> Result<()> {
        require(!self.synthetic, "合成预览不会连接账本服务。")?;
        let login = if self.sheet == Sheet::Login {
            self.form.login.clone()
        } else {
            self.linked()?.login.clone()
        };
        require(self.worker.is_none(), LOCK)?;
        self.worker = Some(Worker::start(login, task, ctx.clone())?);
        Ok(())
    }
    fn receive(&mut self, ctx: &egui::Context, store: &mut Store, reply: Reply) -> Result<()> {
        match reply {
            Reply::Operations(outcome) => self.operations_result(ctx, store, *outcome)?,
            Reply::Catalog(catalog) => {
                if self.sheet == Sheet::Login {
                    let candidate = Saved {
                        login: self.form.login.clone(),
                        pending: None,
                    };
                    vault::change(store, Some(&candidate))?;
                    self.saved = Some(candidate);
                    self.form = Form::default();
                }
                // A chooser never retains data fetched from an old account.
                self.show_local(Query::default())?;
                self.sheet = Sheet::Choose;
                self.catalog = catalog;
            }
            Reply::Loaded(loaded) => {
                self.catalog = Catalog::default();
                self.set_view(loaded);
            }
            Reply::Checked(write, marker) => {
                require(
                    self.sheet == Sheet::Preview && self.pending().is_none(),
                    LOCK,
                )?;
                let mut saved = self.linked()?.clone();
                saved.pending = Some(marker.clone());
                vault::change(store, Some(&saved))?;
                self.saved = Some(saved);
                self.form.draft = None;
                self.form.row = None;
                self.sheet = Sheet::Main;
                self.start(ctx, Task::Post(write, marker))?;
            }
            Reply::Posted => {
                let marker = self.pending().ok_or(LOCK)?.clone();
                self.saved = Some(vault::resolve(store, &marker.key)?);
                self.status = Some("已记入账本。报表若未更新，请仅刷新，勿重复提交。");
                let c = self.current()?.context.as_ref().ok_or(OWNER)?;
                let month = period(Zone::Service(c.zone), marker.at, c.book.first);
                self.query(
                    ctx,
                    Query {
                        month: Some(month),
                        ..Default::default()
                    },
                    false,
                )?;
            }
        }
        Ok(())
    }
    fn query(&mut self, ctx: &egui::Context, query: Query, more: bool) -> Result<()> {
        let loaded = self.current()?;
        if let Some(c) = &loaded.context {
            let previous = if more {
                let View::Flow(page) = &loaded.view else {
                    return Err(CHANGED);
                };
                Some((c.clone(), page.clone()))
            } else {
                None
            };
            let task = Task::Read(Box::new(Read {
                book: c.book.clone(),
                query,
                previous,
            }));
            self.start(ctx, task)
        } else {
            self.show_local(query)
        }
    }
    fn preview(&mut self) -> Result<()> {
        let context = self.current()?.context.as_ref();
        require(context.is_none() || self.pending().is_none(), LOCK)?;
        let draft = self.form.draft.as_ref().ok_or(CHANGED)?;
        let r = if context.is_some() {
            draft.preview(context, uuid::Uuid::new_v4().to_string())?
        } else {
            self.form.entry.preview(draft, &self.local)?
        };
        self.form.row = Some(r);
        self.sheet = Sheet::Preview;
        Ok(())
    }
    fn confirm(&mut self, ctx: &egui::Context, store: &mut Store) -> Result<()> {
        require(self.sheet == Sheet::Preview && self.worker.is_none(), LOCK)?;
        let r = self.form.row.as_ref().ok_or(CHANGED)?;
        let draft = self.form.draft.as_ref().ok_or(CHANGED)?;
        if let Some(c) = &self.current()?.context {
            require(self.pending().is_none(), LOCK)?;
            let write = Write {
                expected: c.clone(),
                draft: draft.clone(),
                key: r.id.clone(),
            };
            self.start(ctx, Task::Check(Box::new(write)))
        } else {
            self.post_local(store, r.clone())
        }
    }
    fn save_local(&mut self, store: &mut Store, mut local: LocalBook, q: Query) -> Result<()> {
        require(self.current()?.context.is_none(), DENIED)?;
        require(local.id == self.local.id, CHANGED)?;
        local.adopt_labels()?;
        let next = Loaded::local(&local, q)?;
        vault::save_library(store, &local, &self.library)?;
        self.exchange = Default::default();
        self.local = local;
        self.set_view(Box::new(next));
        Ok(())
    }

    fn act(&mut self, ctx: &egui::Context, store: &mut Store, action: Action) -> Result<()> {
        if matches!(action, Action::None) {
            return Ok(());
        }
        if matches!(action, Action::Cancel) {
            self.cancel();
            return Ok(());
        }
        require(!self.locked && self.worker.is_none(), LOCK)?;
        self.error = None;
        self.status = None;
        match action {
            Action::None | Action::Cancel => (),
            Action::Tool(op) => self.flow_tool(ctx, store, op)?,
            Action::LocalCommand(cmd) => self.command(ctx, store, cmd)?,
            Action::Back => {
                self.back();
            }
            Action::Login => {
                require(self.pending().is_none(), LOCK)?;
                self.form.login = self
                    .saved
                    .as_ref()
                    .map(|s| Login {
                        token: String::new(),
                        service: s.login.service.clone(),
                        site: s.login.site.clone(),
                    })
                    .unwrap_or_default();
                self.sheet = Sheet::Login;
            }
            Action::Connect => {
                require(self.sheet == Sheet::Login && self.pending().is_none(), LOCK)?;
                self.start(ctx, Task::List)?;
            }
            Action::Forget => {
                require(self.pending().is_none(), LOCK)?;
                self.sheet = Sheet::Forget;
            }
            Action::Unlink => {
                require(
                    self.sheet == Sheet::Forget && self.pending().is_none(),
                    LOCK,
                )?;
                vault::change(store, None)?;
                self.saved = None;
                self.show_local(Query::default())?;
                self.status = Some("本机连接已移除。原版令牌仍需在服务端撤销。");
            }
            Action::Cloud => self.start(ctx, Task::List)?,
            Action::Choose(index) => {
                let book = self.catalog.books.get(index).ok_or(OWNER)?.clone();
                self.start(
                    ctx,
                    Task::Read(Box::new(Read {
                        book,
                        query: Query::default(),
                        previous: None,
                    })),
                )?;
            }
            Action::Local => {
                self.desk.panel = Panel::Overview;
                self.show_local(Query::default())?;
            }
            Action::Expand => self.shown += 100,
            Action::Refresh | Action::More => self.query(
                ctx,
                self.current()?.query.clone(),
                matches!(action, Action::More),
            )?,
            Action::Settings => {
                self.form.first = self.local.first;
                self.form.reminder = self.local.remind_at;
                self.form.card_lead = self.local.card_lead;
                self.form.budget = self
                    .local
                    .budget
                    .map(|v| number(v, local::places(v, &self.local.currency)))
                    .unwrap_or_default();
                self.sheet = Sheet::Settings;
            }
            Action::Apply => {
                let mut changed = self.local.clone();
                changed.first = self.form.first;
                changed.remind_at = self.form.reminder;
                changed.card_lead = self.form.card_lead;
                let budget = self.form.budget.trim();
                changed.budget = if budget.is_empty() {
                    None
                } else {
                    let v =
                        decimal(budget, 4, 10).map_err(|_| "月预算请填写正数，最多四位小数。")?;
                    require(v > 0, "月预算应大于零，留空可取消。")?;
                    Some(v)
                };
                self.save_local(store, changed, Query::default())?;
            }
            Action::Period(_) | Action::Jump => {
                let mut q = self.current()?.query.clone();
                let m = self.current()?.window.month;
                q.month = match action {
                    Action::Period(-1) => Some(m - Months::new(1)),
                    Action::Period(1) => Some(m + Months::new(1)),
                    Action::Period(_) => None,
                    _ => Some(
                        NaiveDate::parse_from_str(
                            &format!("{}-01", self.form.month.trim()),
                            "%Y-%m-%d",
                        )
                        .map_err(|_| "月份请按 2026-04 的格式填写。")?,
                    ),
                };
                if q.filter.minute.is_some() {
                    q.filter = Filter::default();
                }
                if self.current()?.context.is_none() {
                    q.filter.date_from.clear();
                    q.filter.date_to.clear();
                    q.filter.all_dates = false;
                }
                self.query(ctx, q, false)?;
            }
            Action::Tab(tab) => {
                let mut q = self.current()?.query.clone();
                q.tab = tab;
                if self.current()?.context.is_none() {
                    self.desk.panel = match tab {
                        Tab::Report => Panel::Overview,
                        Tab::Flow => Panel::Transactions,
                        Tab::Profile => Panel::Assets,
                    };
                }
                if q.filter.minute.is_some() {
                    q.filter = Filter::default();
                }
                self.query(ctx, q, false)?;
            }
            Action::Filter => {
                self.form.filter = self.current()?.query.filter.clone();
                self.sheet = Sheet::Filter;
            }
            Action::Find(filter) => {
                filter.bounds()?;
                let query = Query {
                    tab: Tab::Flow,
                    month: Some(self.current()?.window.month),
                    filter,
                };
                self.query(ctx, query, false)?;
            }
            Action::New => {
                let v = self.current()?;
                require(
                    v.context
                        .as_ref()
                        .is_none_or(|c| c.readonly.is_none() && self.pending().is_none()),
                    DENIED,
                )?;
                let mut draft = Draft::new(v.zone());
                let local = v.context.is_none();
                self.form.entry = entry::Entry::new(&self.local);
                if local {
                    self.form.entry.apply_default(&mut draft, &self.local);
                }
                self.form.draft = Some(draft);
                self.sheet = Sheet::Edit;
            }
            Action::Edit => {
                require(self.current()?.context.is_none(), DENIED)?;
                let (draft, extra) =
                    entry::Entry::edit(&self.local, self.form.row.as_ref().ok_or(CHANGED)?, false);
                self.form.entry = extra;
                self.form.draft = Some(draft);
                self.sheet = Sheet::Edit;
            }
            Action::Preview => self.preview()?,
            Action::Confirm => self.confirm(ctx, store)?,
            Action::Detail(index) => {
                let View::Flow(page) = &self.current()?.view else {
                    return Err(CHANGED);
                };
                self.form.row = Some(page.rows.get(index).ok_or(CHANGED)?.clone());
                self.form.entry = entry::Entry::default();
                self.sheet = Sheet::Detail;
            }
            Action::Remove => {
                require(self.current()?.context.is_none(), DENIED)?;
                self.sheet = Sheet::Remove;
            }
            Action::Delete => {
                require(
                    self.sheet == Sheet::Remove && self.current()?.context.is_none(),
                    DENIED,
                )?;
                let id = &self.form.row.as_ref().ok_or(CHANGED)?.id;
                let mut local = self.local.clone();
                local.rows.retain(|r| &r.id != id);
                local.receipts.remove(id);
                require(local.rows.len() + 1 == self.local.rows.len(), CHANGED)?;
                self.save_local(store, local, self.current()?.query.clone())?;
            }
            Action::Pending => {
                self.form.checked = false;
                self.sheet = Sheet::Pending;
            }
            Action::Review => self.start(ctx, Task::Review(self.pending().ok_or(LOCK)?.clone()))?,
            Action::Acknowledge => {
                require(self.sheet == Sheet::Pending && self.form.checked, LOCK)?;
                self.saved = Some(vault::resolve(store, &self.pending().ok_or(LOCK)?.key)?);
                self.show_local(Query::default())?;
                self.status = Some("已解除待核对，未再次提交。");
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests;
