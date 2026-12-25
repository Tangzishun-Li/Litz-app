//! Owner-scoped BeeCount Cloud tools. All writes pass through the existing encrypted lock.
//! Accepted writes never depend on a successful UI reload. Only reads run on a timer.
mod editor;
mod files;
mod remote;

use super::data::{amount, array, as_number, field, instant, required};
use super::ui::{button, card, input, muted, pair, primary, select, title};
use super::wire::{Session, Tool, Wire};
use super::*;
use chrono::Utc;
use egui::Ui;
use serde_json::{json, Value as V};
use std::time::{Duration, Instant};

use editor::{Editor, KindOfRecord};
use files::{Attachment, UploadForm};
pub(super) use remote::run;

pub(super) fn safe_id(id: &str) -> bool {
    (1..=256).contains(&id.len())
        && !matches!(id, "." | "..")
        && id
            .bytes()
            .all(|v| v.is_ascii_alphanumeric() || b"-_:.~".contains(&v))
}

pub(super) struct Command {
    key: String,
    tool: Tool,
    args: V,
    title: String,
    description: String,
    destructive: bool,
    attachment: Option<Attachment>,
    revision: Option<u64>,
}
impl Command {
    fn new(
        tool: Tool,
        args: V,
        title: impl Into<String>,
        description: String,
        destructive: bool,
    ) -> Self {
        Self {
            key: format!("cloud:{}", uuid::Uuid::new_v4()),
            tool,
            args,
            title: title.into(),
            description,
            destructive,
            attachment: None,
            revision: None,
        }
    }
    fn marker(&self, ctx: &Context) -> Pending {
        Pending {
            key: self.key.clone(),
            id: ctx.book.id.clone(),
            owner: ctx.book.owner.clone(),
            title: format!("{} · {}", ctx.book.name, self.title),
            zone: ctx.zone.name().into(),
            at: Utc::now(),
            amount: 0,
            currency: ctx.book.currency.clone(),
            kind: Kind::Expense,
        }
    }
}

pub(super) enum Request {
    Poll(Option<u64>),
    Entry(String),
    Members(Window),
    Budgets,
    ImportPreview(Box<UploadForm>),
    ImportHistory,
    Plan(String, u64),
    Export,
    Attachment(V),
    Prepare(Box<Command>),
    Submit(Box<Command>),
}
pub(super) enum Outcome {
    Poll(u64, bool),
    Panel(Screen, Option<u64>),
    Export(Vec<u8>, u64),
    Image(egui::ColorImage),
    Prepared(Box<Command>),
    Updated(String, Option<Catalog>),
}

pub(super) enum Screen {
    Home,
    Edit(Box<Editor>),
    Transaction(V),
    Members(Vec<String>),
    Files(Box<UploadForm>),
    Plans(Vec<V>),
    Preview(V, String),
    Image,
}
enum Next {
    Nothing,
    Close,
    Open(Screen),
    Load(Request),
    Review(Box<Command>),
    Send,
    Save,
}

#[derive(Default)]
pub(super) struct State {
    manual: bool,
    next: Option<Instant>,
    book: Option<Book>,
    revision: Option<u64>,
    // The visible page can be older than an individual transaction or import preview.
    displayed_revision: Option<u64>,
    screen: Option<Screen>,
    serial: u64,
    preview: Option<Box<Command>>,
    reviewed: bool,
    export: Option<(Vec<u8>, u64)>,
    receipt: Option<egui::TextureHandle>,
    description: Option<String>,
    busy_poll: bool,
}
impl State {
    pub(super) fn scroll_id(&self) -> u64 {
        self.serial
    }
    pub(super) fn on_view(&mut self, ctx: Option<&Context>) {
        let book = ctx.map(|v| v.book.clone());
        if self.book != book {
            *self = Self {
                book,
                manual: self.manual,
                ..Default::default()
            };
        } else {
            self.close();
            if !self.busy_poll {
                self.revision = None;
                self.displayed_revision = None;
                self.description = None;
            }
        }
        self.next = Some(Instant::now() + Duration::from_secs(60));
        self.busy_poll = false;
    }
    pub(super) fn pause(&mut self) {
        self.next = Some(Instant::now() + Duration::from_secs(60));
        if self.busy_poll {
            self.manual = true;
            self.description = Some("自动更新暂停，请核对连接后重新开启。".into());
            self.busy_poll = false;
        }
    }
    pub(super) fn back(&mut self) -> bool {
        if self.preview.take().is_some() {
            self.serial += 1;
            self.reviewed = false;
            return true;
        }
        if self.screen.is_some() {
            self.close();
            return true;
        }
        false
    }
    fn open(&mut self, screen: Screen) {
        self.close();
        self.screen = Some(screen);
    }
    fn close(&mut self) {
        if self.screen.is_some() || self.preview.is_some() {
            self.serial += 1;
        }
        self.screen = None;
        self.receipt = None;
        self.export = None;
        self.preview = None;
        self.reviewed = false;
    }
}

impl Ledger {
    fn start_operations(&mut self, ui: &egui::Context, request: Request) -> Result<()> {
        let ctx = self.current()?.context.as_ref().ok_or(OWNER)?.clone();
        require(!ctx.book.owner.is_empty() && safe_id(&ctx.book.id), OWNER)?;
        self.start(ui, Task::Operations(Box::new((ctx, request))))
    }

    pub(super) fn poll_cloud(&mut self, ui: &egui::Context) {
        if !self.ready
            || self.synthetic
            || self.locked
            || self.worker.is_some()
            || self.error.is_some()
            || self.sheet != Sheet::Main
            || self.cloud_ops.manual
            || self.cloud_ops.screen.is_some()
            || self.pending().is_some()
            || ui.memory(|memory| memory.focused().is_some())
        {
            return;
        }
        let Some(view) = self.loaded.as_ref() else {
            return;
        };
        if view.context.is_none()
            || view.query.filter.minute.is_some()
            || self.form.month != view.window.month.format(MONTH).to_string()
        {
            return;
        }
        let Some(next) = self.cloud_ops.next else {
            return;
        };
        let remaining = next.saturating_duration_since(Instant::now());
        if !remaining.is_zero() {
            ui.request_repaint_after(remaining);
            return;
        }
        let known = match &view.view {
            View::Flow(page) => Some(page.revision),
            _ => self.cloud_ops.displayed_revision,
        };
        self.cloud_ops.busy_poll = true;
        self.cloud_ops.next = Some(Instant::now() + Duration::from_secs(60));
        if let Err(err) = self.start_operations(ui, Request::Poll(known)) {
            self.fail(err);
        }
    }

    pub(super) fn operations_result(
        &mut self,
        ui: &egui::Context,
        store: &mut Store,
        outcome: Outcome,
    ) -> Result<()> {
        match outcome {
            Outcome::Poll(revision, changed) => {
                let current = self.current()?;
                let extended = matches!(&current.view, View::Flow(p) if p.rows.len() > 50);
                let query = current.query.clone();
                self.cloud_ops.busy_poll = false;
                self.cloud_ops.next = Some(Instant::now() + Duration::from_secs(60));
                if changed && extended {
                    self.cloud_ops.description =
                        Some("云端有更新。手动刷新后会回到第一页。".into());
                } else {
                    self.cloud_ops.revision = Some(revision);
                    self.cloud_ops.displayed_revision = Some(revision);
                    if changed {
                        self.cloud_ops.busy_poll = true;
                        self.query(ui, query, false)?;
                    }
                    self.cloud_ops.description =
                        Some(format!("上次检查 {}", chrono::Local::now().format("%H:%M")));
                }
            }
            Outcome::Panel(page, revision) => {
                self.cloud_ops.open(page);
                self.cloud_ops.revision = revision;
            }
            Outcome::Image(color) => {
                self.cloud_ops.open(Screen::Image);
                self.cloud_ops.receipt =
                    Some(ui.load_texture("bee-receipt", color, egui::TextureOptions::LINEAR));
            }
            Outcome::Export(bytes, count) => {
                self.cloud_ops.export = Some((bytes, count));
            }
            Outcome::Prepared(cmd) => {
                require(
                    self.pending().is_none() && self.cloud_ops.screen.is_some(),
                    LOCK,
                )?;
                let mut saved = self.linked()?.clone();
                saved.pending = Some(cmd.marker(self.current()?.context.as_ref().ok_or(OWNER)?));
                vault::change(store, Some(&saved))?;
                self.saved = Some(saved);
                self.cloud_ops.close();
                self.sheet = Sheet::Main;
                self.form.row = None;
                self.start_operations(ui, Request::Submit(cmd))?;
            }
            Outcome::Updated(key, catalog) => {
                require(self.pending().is_some_and(|m| m.key == key), LOCK)?;
                self.saved = Some(vault::resolve(store, &key)?);
                self.status = Some("云端操作已完成。如内容未更新，请手动刷新，勿重复提交。");
                if let Some(list) = catalog {
                    self.show_local(Query::default())?;
                    self.sheet = Sheet::Choose;
                    self.catalog = list;
                } else {
                    let query = self.current()?.query.clone();
                    self.query(ui, query, false)?;
                }
            }
        }
        Ok(())
    }

    pub(super) fn cloud_controls(&mut self, ui: &mut Ui, _store: &mut Store) -> bool {
        let Some(view) = self.loaded.as_deref() else {
            return false;
        };
        let Some(ctx) = &view.context else {
            return false;
        };
        if !matches!(self.sheet, Sheet::Main | Sheet::Detail) {
            return false;
        }
        let pending = self.pending().is_some();
        let write = !pending && ctx.readonly.is_none();
        let active = self.cloud_ops.screen.is_some();
        let state = &mut self.cloud_ops;
        let mut next = Next::Nothing;
        ui.add_enabled_ui(self.worker.is_none(), |ui| {
            if !active {
                ui.horizontal_wrapped(|ui| {
                    if self.sheet == Sheet::Detail {
                        if let Some(row) = self.form.row.as_ref() {
                            if button(ui, if write { "编辑、删除与小票" } else { "查看云端详情与小票" }) {
                                next = Next::Load(Request::Entry(row.id.clone()));
                            }
                        }
                    } else {
                        if button(ui, "云账本工具") { next = Next::Open(Screen::Home); }
                        if write && button(ui, "转账与完整记账") {
                            next = Next::Open(Screen::Edit(Box::new(Editor::new(ctx, KindOfRecord::Entry))));
                        }
                        let mut enabled = !state.manual;
                        if ui.checkbox(&mut enabled, "每分钟检查更新").changed() {
                            state.manual = !enabled;
                            state.next = Some(Instant::now());
                            state.description = None;
                        }
                        if let Some(text) = &state.description { muted(ui, text); }
                    }
                });
                return;
            }
            ui.horizontal_wrapped(|ui| {
                if button(ui, "返回账本") { next = Next::Close; }
                if state.preview.is_none() && button(ui, "云账本工具") { next = Next::Open(Screen::Home); }
                title(ui, &ctx.book.name);
                if let Some(saved) = &self.saved { muted(ui, saved.login.host()); }
            });
            if let Some(command) = &state.preview {
                card(ui, |ui| {
                    title(ui, &command.title);
                    ui.label(&command.description);
                    if command.destructive { ui.checkbox(&mut state.reviewed, "我已核对影响范围"); }
                    ui.horizontal_wrapped(|ui| {
                        if button(ui, "返回修改") { next = Next::Close; }
                        if write && (!command.destructive || state.reviewed)
                            && primary(ui, &format!("确认{}", command.title)) {
                            next = Next::Send;
                        }
                    });
                });
                return;
            }
            let Some(screen) = state.screen.as_mut() else { return };
            match screen {
                Screen::Home => {
                    if write {
                        card(ui, |ui| {
                            title(ui, "云端记账与资料");
                            ui.horizontal_wrapped(|ui| {
                                for kind in KindOfRecord::ALL {
                                    if button(ui, kind.label()) {
                                        next = if kind == KindOfRecord::Budget {
                                            Next::Load(Request::Budgets)
                                        } else {
                                            Next::Open(Screen::Edit(Box::new(Editor::new(ctx, kind))))
                                        };
                                    }
                                }
                            });
                            muted(ui, "从流水明细修改或删除交易。账户、分类和标签由同一所有者的多个账本共用。");
                        });
                    } else { muted(ui, ctx.readonly.unwrap_or(LOCK)); }
                    card(ui, |ui| {
                        ui.horizontal_wrapped(|ui| {
                            if button(ui, "成员与本期收支") { next = Next::Load(Request::Members(view.window)); }
                            if button(ui, "导入、导出与迁移") {
                                next = Next::Open(Screen::Files(Box::default()));
                            }
                        });
                        if let Some(link) = &self.saved { shared_ledger_links(ui, &link.login, self.synthetic); }
                    });
                }
                Screen::Edit(form) => {
                    if write { form.show(ui, ctx, &mut next); }
                }
                Screen::Transaction(item) => editor::detail(ui, ctx, item, write, &mut next),
                Screen::Members(lines) => {
                    title(ui, "账本成员");
                    for line in lines { ui.label(line.as_str()); }
                    if let Some(link) = &self.saved { shared_ledger_links(ui, &link.login, self.synthetic); }
                }
                Screen::Files(form) => form.show(ui, write, state.export.as_ref().map(|v| v.1), &mut next),
                Screen::Plans(items) => files::history(ui, items, &mut next),
                Screen::Preview(plan, caption) => files::review(ui, plan, caption, write, &mut next),
                Screen::Image => {
                    if let Some(image) = &state.receipt {
                        let size = image.size_vec2();
                        let scale = (ui.available_width() / size.x.max(1.0)).min(1.0);
                        ui.image((image.id(), size * scale));
                    }
                }
            }
        });
        let result = match next {
            Next::Nothing => return active,
            Next::Close => {
                self.cloud_ops.back();
                Ok(())
            }
            Next::Open(screen) => {
                self.cloud_ops.open(screen);
                Ok(())
            }
            Next::Load(request) => self.start_operations(ui.ctx(), request),
            Next::Review(mut command) => {
                command.revision = self.cloud_ops.revision;
                self.cloud_ops.preview = Some(command);
                self.cloud_ops.reviewed = false;
                self.cloud_ops.serial += 1;
                Ok(())
            }
            Next::Send => match self.cloud_ops.preview.take() {
                Some(command) if write => {
                    self.start_operations(ui.ctx(), Request::Prepare(command))
                }
                _ => Err(LOCK),
            },
            Next::Save => {
                if let Some((bytes, _)) = &self.cloud_ops.export {
                    match files::save(bytes) {
                        Ok(true) => {
                            self.status = Some("CSV 已保存到所选位置。");
                            self.cloud_ops.export = None;
                            return true;
                        }
                        Ok(false) => return true,
                        Err(e) => Err(e),
                    }
                } else {
                    Err(INVALID)
                }
            }
        };
        self.error = None;
        self.status = None;
        if let Err(error) = result {
            self.fail(error);
        }
        true
    }
}

pub(super) fn shared_ledger_links(ui: &mut Ui, login: &Login, synthetic: bool) {
    muted(ui, "原版账本页可选择「加入共享账本」。所有者可在目标账本的「成员/邀请」生成或撤销邀请码、移除成员。浏览器需单独登录。");
    let Ok(Some(mut url)) = login.website() else {
        muted(ui, "请先在连接设置填写原版 HTTPS 网页。");
        return;
    };
    let path = url.path().trim_end_matches('/');
    let root = path.split_once("/app/").map(|v| v.0).unwrap_or_else(|| {
        path.strip_suffix("/app")
            .or_else(|| path.strip_suffix("/login"))
            .unwrap_or(path)
    });
    let target = format!("{root}/app/ledgers");
    url.set_path(&target);
    if ui
        .add_enabled(!synthetic, egui::Button::new("加入共享账本或管理邀请"))
        .on_hover_text(url.as_str())
        .clicked()
    {
        ui.ctx().open_url(egui::OpenUrl::new_tab(url.as_str()));
    }
}
