//! Native BeeCount and a separate, offline-only desktop book.
mod cloud;
mod data;
mod model;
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
    Edit,
    Preview,
    Detail,
    Remove,
    Filter,
    Pending,
}
#[derive(Default)]
struct Form {
    login: Login,
    draft: Option<Draft>,
    row: Option<Row>,
    filter: Filter,
    month: String,
    first: u32,
    budget: String,
    checked: bool,
}
#[derive(Default)]
enum Action {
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
}

/// Constructed on entry. The host also deactivates this page on navigation.
#[derive(Default)]
pub struct Ledger {
    ready: bool,
    locked: bool,
    synthetic: bool,
    shown: usize,
    local: LocalBook,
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
        self.sheet = Sheet::Main;
        self.form = Form {
            month: loaded.window.month.format(MONTH).to_string(),
            ..Default::default()
        };
        self.shown = 100;
        self.loaded = Some(loaded);
    }
    fn show_local(&mut self, q: Query) -> Result<()> {
        self.set_view(Box::new(Loaded::local(&self.local, q)?));
        Ok(())
    }
    fn load(&mut self, store: &mut Store) -> Result<()> {
        self.ready = true;
        self.synthetic = store.is_preview();
        self.local = vault::load(store)?;
        self.saved = vault::connection(store)?;
        self.show_local(Query::default())?;
        store.summary("ledger", "蜜蜂记账", "查看收支或记一笔");
        Ok(())
    }

    pub fn tick(&mut self, _ctx: &egui::Context, cx: &mut Host<'_>) {
        if !self.ready {
            if let Err(e) = self.load(cx.store) {
                self.locked = true;
                self.error = Some(e);
            }
        }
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
        if self.worker.is_some() {
            self.cancel();
            return true;
        }
        match self.sheet {
            Sheet::Main => return false,
            Sheet::Preview => {
                self.form.row = None;
                self.sheet = Sheet::Edit;
            }
            Sheet::Remove => self.sheet = Sheet::Detail,
            Sheet::Forget => self.sheet = Sheet::Login,
            _ => {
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
        self.status = Some(if self.pending().is_some() {
            "已停止等待，服务可能已收到写入。请核对流水。"
        } else {
            "请求已取消。"
        });
    }
    fn fail(&mut self, e: &'static str) {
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
        let r = draft.preview(context, uuid::Uuid::new_v4().to_string())?;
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
            let mut local = self.local.clone();
            let month = period(Zone::Local, r.at, local.first);
            local.save(r.clone(), draft.editing.is_some())?;
            self.save_local(
                store,
                local,
                Query {
                    month: Some(month),
                    ..Default::default()
                },
            )?;
            self.status = Some("已保存到本机账本。");
            Ok(())
        }
    }
    fn save_local(&mut self, store: &mut Store, local: LocalBook, q: Query) -> Result<()> {
        require(self.current()?.context.is_none(), DENIED)?;
        let next = Loaded::local(&local, q)?;
        vault::save(store, &local)?;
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
            Action::Local => self.show_local(Query::default())?,
            Action::Expand => self.shown += 100,
            Action::Refresh | Action::More => self.query(
                ctx,
                self.current()?.query.clone(),
                matches!(action, Action::More),
            )?,
            Action::Settings => {
                self.form.first = self.local.first;
                self.form.budget = self.local.budget.map(|v| number(v, 2)).unwrap_or_default();
                self.sheet = Sheet::Settings;
            }
            Action::Apply => {
                let mut changed = self.local.clone();
                changed.first = self.form.first;
                let budget = self.form.budget.trim();
                changed.budget = if budget.is_empty() {
                    None
                } else {
                    let v =
                        decimal(budget, 2, 10).map_err(|_| "月预算请填写正数，最多两位小数。")?;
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
                self.query(ctx, q, false)?;
            }
            Action::Tab(tab) => {
                let mut q = self.current()?.query.clone();
                q.tab = tab;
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
                self.form.draft = Some(Draft::new(v.zone()));
                self.sheet = Sheet::Edit;
            }
            Action::Edit => {
                require(self.current()?.context.is_none(), DENIED)?;
                self.form.draft = Some(Draft::edit(self.form.row.as_ref().ok_or(CHANGED)?));
                self.sheet = Sheet::Edit;
            }
            Action::Preview => self.preview()?,
            Action::Confirm => self.confirm(ctx, store)?,
            Action::Detail(index) => {
                let View::Flow(page) = &self.current()?.view else {
                    return Err(CHANGED);
                };
                self.form.row = Some(page.rows.get(index).ok_or(CHANGED)?.clone());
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
