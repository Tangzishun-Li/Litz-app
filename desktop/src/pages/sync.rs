//! Native sync settings. No discovery, pairing, file serving or upload on first launch.
#[path = "sync/engine.rs"]
mod engine;
#[path = "sync/lan.rs"]
mod lan;
#[path = "sync/schema.rs"]
mod schema;
#[path = "sync/space.rs"]
mod space;
#[path = "sync/wire.rs"]
mod wire;

use crate::shared::{now_ms, Context, Store};
use engine::{Delivery, Grants, Journal, Plan, Settings};
use std::{
    thread,
    time::{Duration, Instant},
};
use tokio::sync::oneshot;
use wire::{Device, Fault, Remote, Result, Session, Ticket};
use zeroize::{Zeroize, Zeroizing};

const SETTINGS: &str = "sync.settings.v1";
const SECRET: &str = "sync.session.v1";

pub(crate) fn provision(
    store: &mut Store,
    raw: &str,
    running: bool,
) -> std::result::Result<(), String> {
    let s: Session = serde_json::from_str(raw).map_err(|_| "同步授权格式错误")?;
    if !s.valid() || !s.root.starts_with("https://") {
        return Err("同步授权无效".into());
    }
    if store.secret(SECRET).is_some()
        || store
            .get::<serde_json::Value>(SETTINGS)
            .is_some_and(|v| v.get("device").and_then(|d| d.as_str()) != Some(""))
    {
        return Err("同步已配对，原空间不会被替换".into());
    }
    let mut settings = Settings {
        running,
        vault: s.vault.clone(),
        device: s.device.clone(),
        ..Default::default()
    };
    if running {
        for (kind, module, _) in schema::KINDS {
            if let Some(scope) = engine::scope(store, module) {
                settings.grants.insert(kind.to_owned(), scope);
            }
        }
    }
    if store
        .get::<serde_json::Value>(&settings.journal_key())
        .is_some()
    {
        return Err("这台电脑已有对应同步记录，请使用原有恢复流程".into());
    }
    store.set_secret(SECRET, Some(raw))?;
    store.put(SETTINGS, &settings)
}

enum Command {
    Pair(String, String, String),
    PairScoped(String, String, String, Vec<String>),
    Invite,
    InviteScoped(Vec<String>),
    Cancel,
    Devices,
    DevicesScoped,
    Revoke(String),
    RevokeScoped(String),
    Round(Plan),
}
enum Output {
    Paired(Session),
    Invite(Ticket),
    Cancelled,
    Devices(Vec<Device>),
    Revoked(String),
    Round(Delivery),
}
async fn execute(session: Option<Session>, cmd: Command) -> Result<Output> {
    let http = wire::client()?;
    if let Command::PairScoped(root, code, secret, grants) = cmd {
        return wire::pair_scoped(&http, root, code, secret, &grants)
            .await
            .map(Output::Paired);
    }
    if let Command::Pair(root, code, secret) = cmd {
        return wire::pair(&http, root, code, secret)
            .await
            .map(Output::Paired);
    }
    let s = session.as_ref().ok_or(Fault::Credentials)?;
    let remote = Remote::new(&http, s)?;
    Ok(match cmd {
        Command::Pair(..) | Command::PairScoped(..) => return Err(Fault::Data),
        Command::Invite => Output::Invite(remote.invite().await?),
        Command::InviteScoped(grants) => Output::Invite(remote.invite_scoped(&grants).await?),
        Command::Cancel => {
            remote.cancel().await?;
            Output::Cancelled
        }
        Command::Devices => Output::Devices(remote.devices().await?),
        Command::DevicesScoped => Output::Devices(remote.devices_scoped().await?),
        Command::Revoke(id) => {
            remote.revoke(&id).await?;
            Output::Revoked(id)
        }
        Command::RevokeScoped(id) => {
            remote.revoke_scoped(&id).await?;
            Output::Revoked(id)
        }
        Command::Round(plan) => Output::Round(engine::exchange(&remote, plan).await?),
    })
}
struct Job {
    grants: Option<Grants>,
    live_books: Vec<String>,
    _cancel: oneshot::Sender<()>,
    result: oneshot::Receiver<Result<Output>>,
}
impl Job {
    fn start(session: Option<Session>, cmd: Command, grants: Grants) -> Result<Self> {
        let live_books = match &cmd {
            Command::Round(plan) => plan.live_books(),
            _ => Vec::new(),
        };
        let grants = matches!(&cmd, Command::Round(_)).then_some(grants);
        let (stop, cancel) = oneshot::channel();
        let (send, result) = oneshot::channel();
        thread::Builder::new()
            .name("litz-sync".into())
            .spawn(move || {
                let output = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|_| Fault::Network)
                    .and_then(|rt| {
                        rt.block_on(async move {
                            tokio::select! { biased;
                                _=cancel=>Err(Fault::Network),
                                result=execute(session,cmd)=>result
                            }
                        })
                    });
                let _ = send.send(output);
            })
            .map_err(|_| Fault::Network)?;
        Ok(Self {
            grants,
            live_books,
            _cancel: stop,
            result,
        })
    }
}
#[derive(Default)]
pub struct SyncPage {
    loaded: bool,
    session: Option<Session>,
    settings: Settings,
    journal: Journal,
    job: Option<Job>,
    next: Option<Instant>,
    retry: u32,
    fault: Option<Fault>,
    note: String,
    held: usize,
    count: usize,
    damaged: std::collections::BTreeSet<String>,
    force: bool,
    staged: Grants,
    active: Grants,
    server_grants: Vec<String>,
    recovery_grants: Vec<String>,
    initial_input: String,
    root: String,
    code: String,
    key: String,
    saved: bool,
    reveal: bool,
    invite: Option<Ticket>,
    devices: Vec<Device>,
    confirm: Option<String>,
    lan: lan::Panel,
    show_lan: bool,
}
impl SyncPage {
    /// Restricts daily-sync selection and drafts to the current device's effective
    /// server grants. None (legacy binding) keeps the documented nine-kind compat;
    /// Some(empty) removes every daily selection without touching local content.
    fn restrict_server_grants(&mut self, store: &mut Store) -> Result<bool> {
        let Some(grants) = self.session.as_ref().and_then(|s| s.grants.as_ref()) else {
            return Ok(false);
        };
        let allowed: std::collections::BTreeSet<String> = grants.iter().cloned().collect();
        let stale = self.settings.grants.keys().any(|k| !allowed.contains(k))
            || self.staged.keys().any(|k| !allowed.contains(k));
        if !stale {
            return Ok(false);
        }
        self.settings.grants.retain(|k, _| allowed.contains(k));
        self.staged.retain(|k, _| allowed.contains(k));
        if self.settings.grants.is_empty() {
            self.settings.running = false;
        }
        self.save(store)?;
        Ok(true)
    }
    fn save_session(&self, store: &mut Store) -> Result<()> {
        let Some(session) = &self.session else {
            return Ok(());
        };
        let raw = Zeroizing::new(serde_json::to_string(session).map_err(|_| Fault::Store)?);
        store
            .set_secret(SECRET, Some(&raw))
            .map_err(|_| Fault::Store)?;
        Ok(())
    }
    pub(crate) fn busy(&self) -> bool {
        self.job.is_some() || self.show_lan
    }
    fn load(&mut self, store: &Store) -> Result<()> {
        self.loaded = true;
        self.settings = store.get(SETTINGS).unwrap_or_default();
        self.staged = self.settings.grants.clone();
        if let Some(raw) = store.secret(SECRET) {
            let s: Session =
                serde_json::from_str(&Zeroizing::new(raw)).map_err(|_| Fault::Store)?;
            if !s.valid() || s.device != self.settings.device || s.vault != self.settings.vault {
                return Err(Fault::Store);
            }
            self.session = Some(s);
            self.journal = store.get(&self.settings.journal_key()).unwrap_or_default();
        } else if !self.settings.device.is_empty() {
            return Err(Fault::Store);
        }
        self.force = true;
        Ok(())
    }
    fn save(&self, store: &mut Store) -> Result<()> {
        store
            .put(SETTINGS, &self.settings)
            .map_err(|_| Fault::Store)?;
        self.journal.save(store, &self.settings.journal_key())
    }
    fn forget(&mut self, store: &mut Store) -> Result<()> {
        self.job = None;
        store.set_secret(SECRET, None).map_err(|_| Fault::Store)?;
        store.remove(SETTINGS);
        store.remove(&self.settings.journal_key());
        self.lan.stop();
        *self = Self::default();
        store.flush().map_err(|_| Fault::Store)?;
        self.note = "此设备已断开，本机书架、收藏和待发送修改仍在。".into();
        Ok(())
    }
    fn start(&mut self, store: &mut Store, cmd: Command) -> Result<()> {
        if store.is_preview() && !cfg!(test) {
            return Err(Fault::Access);
        }
        if self.job.as_ref().is_some_and(|job| job.grants.is_none()) {
            return Err(Fault::Busy);
        }
        self.job = None;
        store.flush().map_err(|_| Fault::Store)?;
        self.job = Some(Job::start(self.session.clone(), cmd, self.active.clone())?);
        self.fault = None;
        Ok(())
    }
    fn fail(&mut self, e: Fault) {
        self.fault = Some(e);
        self.job = None;
        self.retry = (self.retry + 1).min(6);
        self.next = Some(
            Instant::now()
                + Duration::from_secs((1u64 << self.retry).max(if e == Fault::Busy {
                    5
                } else {
                    1
                })),
        );
        self.force = true;
    }
    fn finish(&mut self, store: &mut Store, out: Output) -> Result<()> {
        self.retry = 0;
        self.fault = None;
        self.next = None;
        match out {
            Output::Paired(s) => {
                if let Some(old) = &self.session {
                    if s.vault != old.vault || s.root != old.root || old.secret != s.secret {
                        return Err(Fault::Recovery);
                    }
                    store.remove(&self.settings.journal_key());
                }
                let raw = Zeroizing::new(serde_json::to_string(&s).map_err(|_| Fault::Store)?);
                store
                    .set_secret(SECRET, Some(&raw))
                    .map_err(|_| Fault::Store)?;
                self.settings = Settings {
                    vault: s.vault.clone(),
                    device: s.device.clone(),
                    ..Default::default()
                };
                self.journal = if self.session.is_some() {
                    self.journal.recovered()
                } else {
                    Journal::default()
                };
                self.damaged.clear();
                self.invite = None;
                self.devices.clear();
                self.confirm = None;
                self.active.clear();
                self.staged.clear();
                // Selection drafts never carry over into a new account.
                self.server_grants.clear();
                self.recovery_grants.clear();
                self.session = Some(s);
                self.save(store)?;
                self.initial_input.zeroize();
                self.root.zeroize();
                self.code.zeroize();
                self.key.zeroize();
                self.reveal = false;
                self.saved = false;
                self.note = "配对完成。勾选想在这些设备之间共享的内容后再开启。".into();
            }
            Output::Invite(t) => {
                self.invite = Some(t);
                self.note = "在受信设备输入邀请与同步密钥。请分别传递。".into();
            }
            Output::Cancelled => {
                self.invite = None;
                self.note = "待用邀请已作废。".into();
            }
            Output::Devices(list) => {
                let current = self.session.as_ref().and_then(|s| {
                    list.iter().find(|d| d.device == s.device).map(|d| {
                        let next = if d.legacy {
                            None
                        } else {
                            Some(d.grants.clone().unwrap_or_default())
                        };
                        (s.grants.clone(), next)
                    })
                });
                self.devices = list;
                if let Some((old, next)) = current {
                    if old != next {
                        if let Some(session) = self.session.as_mut() {
                            session.grants = next;
                        }
                        self.save_session(store)?;
                        self.restrict_server_grants(store)?;
                        self.note =
                            "当前设备服务端授权已核对或调整；未获准类别已停用，本机内容保留。"
                                .into();
                    } else {
                        self.note = "已更新授权设备。".into();
                    }
                } else {
                    self.note = "已更新授权设备。".into();
                }
            }
            Output::Revoked(id) => {
                if self.settings.device == id {
                    return self.forget(store);
                }
                self.devices.retain(|d| d.device != id);
                self.note = "已撤销后续访问。对方已经保存的本地资料仍可能存在。".into();
            }
            Output::Round(d) => {
                self.held = d.held;
                self.damaged.extend(d.damaged.iter().cloned());
                let idle = Journal::idle(&d);
                self.force = d.more;
                let active = self.active.clone();
                self.journal.apply(store, &active, d);
                if !idle {
                    self.save(store)?
                }
                self.next =
                    Some(Instant::now() + Duration::from_millis(if self.force { 80 } else { 500 }));
            }
        }
        Ok(())
    }
    fn progress(&mut self, store: &mut Store) -> Result<()> {
        if !self.loaded {
            self.load(store)?
        }
        if self.restrict_server_grants(store)? {
            self.note =
                "当前设备服务端授权已调整；未获准的同步类别已停止并移除，本机内容保留。".into();
        }
        if self.session.is_some() && self.settings.running {
            let allowed = self.settings.active(store);
            if allowed != self.settings.grants {
                self.staged.retain(|k, v| {
                    self.settings.grants.get(k) != Some(v) || allowed.get(k) == Some(v)
                });
                self.settings.grants = allowed;
                self.settings.running = !self.settings.grants.is_empty();
                self.note = "账号或模块已变更。已暂停相关类别，请核对后重新勾选。".into();
                self.save(store)?;
            }
        }
        let mut active = self.settings.active(store);
        active.retain(|k, _| !self.damaged.contains(k));
        if let Some(session) = &self.session {
            active.retain(|kind, _| session.allows(kind));
        }
        if active != self.active {
            self.active = active.clone();
            self.next = None;
            self.force = true;
        }
        if let Some(job) = &mut self.job {
            if job.grants.as_ref().is_some_and(|g| *g != active)
                || !engine::still_public(store, &job.live_books)
            {
                self.force = true;
                self.job = None;
            } else {
                let result = match job.result.try_recv() {
                    Ok(v) => v,
                    Err(oneshot::error::TryRecvError::Empty) => return Ok(()),
                    Err(oneshot::error::TryRecvError::Closed) => Err(Fault::Network),
                };
                self.job = None;
                self.finish(store, result?)?;
                return Ok(());
            }
        }
        if self.session.is_none()
            || active.is_empty()
            || self.next.is_some_and(|when| when > Instant::now())
        {
            return Ok(());
        }
        if self
            .fault
            .is_some_and(|f| !matches!(f, Fault::Busy | Fault::Network))
        {
            return Ok(());
        }
        let plan = self.journal.plan(
            store,
            &active,
            self.force,
            self.session.as_ref().ok_or(Fault::Store)?,
        )?;
        self.count = plan.count();
        if self.count > 0 {
            self.save(store)?
        }
        self.held = plan.held;
        self.start(store, Command::Round(plan))
    }
    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        self.lan.tick(ctx);
        if self
            .invite
            .as_ref()
            .is_some_and(|t| t.expires <= now_ms() / 1000)
        {
            self.invite = None;
        }
        if let Err(e) = self.progress(cx.store) {
            self.fail(e)
        }
        let status = if self.session.is_none() {
            "尚未配对"
        } else if !self.settings.running {
            "同步已暂停"
        } else if self.fault.is_some() {
            "等待重试"
        } else if self.active.is_empty() {
            "等待授权"
        } else {
            "自动同步"
        };
        cx.store.summary(
            "sync",
            status,
            &format!(
                "{} 类内容 · {} 项待核对",
                self.active.len(),
                self.journal.conflicts.len()
            ),
        );
        if self.job.is_some() {
            ctx.request_repaint_after(Duration::from_millis(160));
        } else if let Some(when) = self
            .next
            .filter(|_| self.settings.running && !self.active.is_empty())
        {
            if when > Instant::now() {
                ctx.request_repaint_after(when.saturating_duration_since(Instant::now()))
            }
        }
        if self.invite.is_some() {
            ctx.request_repaint_after(Duration::from_secs(1))
        }
        if self.job.is_none()
            && self.settings.running
            && self.next.is_none()
            && self.fault.is_none()
        {
            ctx.request_repaint_after(Duration::from_millis(100))
        }
    }
    pub fn back(&mut self) -> bool {
        if self.confirm.take().is_some() {
            return true;
        }
        if self.reveal {
            self.reveal = false;
            return true;
        }
        if self.lan.back() {
            return true;
        }
        std::mem::take(&mut self.show_lan)
    }
    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        self.job = None;
        self.lan.stop();
        self.show_lan = false;
        self.initial_input.zeroize();
        self.reveal = false;
        self.invite = None;
        self.code.zeroize();
        self.key.zeroize();
        self.saved = false;
        if cx.store.flush().is_err() {
            cx.notice = Some(Fault::Store.message().into())
        }
    }
    pub fn ui(&mut self, ui: &mut egui::Ui, cx: &mut Context<'_>) {
        ui.horizontal_wrapped(|ui| {
            ui.heading(egui::RichText::new("同步与互传").size(26.0));
            ui.selectable_value(&mut self.show_lan, false, "服务器与内容");
            let label = if self.lan.busy() {
                "局域网互传 · 进行中"
            } else {
                "局域网互传"
            };
            if ui
                .selectable_value(&mut self.show_lan, true, label)
                .clicked()
            {
                self.reveal = false;
                self.invite = None;
            }
        });
        crate::scroll::vertical()
            .id_salt(("sync.scroll", self.show_lan))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let store = &mut *cx.store;
                let preview = store.is_preview() && !cfg!(test);
                if preview {
                    ui.label("预览模式 · 可以切换查看两种方式，连接与文件操作已停用。");
                }
                if self.show_lan {
                    self.lan.ui(ui, preview);
                    return;
                }
                self.server_overview(ui, store, &mut cx.navigate);
                if let Some(e) = self.fault {
                    ui.colored_label(ui.visuals().warn_fg_color, e.message());
                }
                if !self.note.is_empty() {
                    ui.label(&self.note);
                }
                ui.scope(|ui| {
                    let busy = self.job.as_ref().is_some_and(|j| j.grants.is_none());
                    if busy {
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label("正在核对授权…");
                        });
                    }
                    ui.add_enabled_ui(!busy, |ui| {
                        let result = if self.session.is_some() {
                            self.connected(ui, store)
                        } else {
                            self.pair_form(ui, store)
                        };
                        if let Err(e) = result {
                            self.fail(e)
                        }
                    });
                    if self.job.is_some() {
                        ui.ctx().request_repaint_after(Duration::from_millis(150));
                    }
                });
            });
    }
    fn first_device_input(&mut self, ui: &mut egui::Ui) -> Result<()> {
        // RequestPaste raises the same event as Ctrl/Cmd+V only after a user click.
        let field = private_edit(
            ui,
            egui::TextEdit::singleline(&mut self.initial_input)
                .id(egui::Id::new("sync.initial.v1"))
                .char_limit(1024)
                .password(true)
                .desired_width(420.0_f32.min(ui.available_width()))
                .hint_text("首次连接可在这里粘贴地址和 O- 码两行"),
        );
        if ui.button("粘贴首台配对信息").clicked() {
            field.request_focus();
            ui.ctx()
                .send_viewport_cmd(egui::ViewportCommand::RequestPaste);
        }
        if field.changed() && !self.initial_input.is_empty() {
            let parsed = wire::initial_pair(&self.initial_input);
            self.initial_input.zeroize();
            self.saved = false;
            self.reveal = false;
            match parsed {
                Ok((root, code)) => {
                    let generated = wire::new_secret()?;
                    self.code.zeroize();
                    self.key.zeroize();
                    self.root = root;
                    self.code = code;
                    self.key = generated;
                    self.fault = None;
                    self.note =
                        "已在本机生成密钥，尚未联网。请核对下方地址，显示并备份密钥后再确认。"
                            .into();
                }
                Err(_) => {
                    self.note="仅接受两行首台信息，请核对完整 HTTPS 地址与 O- 码。其他设备请使用下方独立输入框。".into();
                }
            }
            ui.ctx().request_repaint();
        }
        Ok(())
    }
    fn scope_choices(ui: &mut egui::Ui, grants: &mut Vec<String>) {
        let columns = (ui.available_width() / 124.).floor().clamp(1., 3.) as usize;
        for row in schema::KINDS.chunks(columns) {
            ui.columns(columns, |cols| {
                for (col, &(kind, _, label)) in cols.iter_mut().zip(row) {
                    let mut checked = grants.iter().any(|g| g.as_str() == kind);
                    if col.checkbox(&mut checked, label).changed() {
                        if checked {
                            grants.push(kind.to_owned());
                            grants.sort();
                        } else {
                            grants.retain(|g| g.as_str() != kind);
                        }
                    }
                }
            });
        }
    }
    fn server_scope(&mut self, ui: &mut egui::Ui) {
        ui.strong("新设备允许同步的内容");
        ui.weak("请按需勾选。旧绑定保留原有九类权限，以下选择只用于新的配对或邀请。");
        Self::scope_choices(ui, &mut self.server_grants);
        if self.server_grants.is_empty() {
            ui.weak("未勾选任何类别，新设备将没有同步读写权限。");
        }
    }
    fn recovery_scope(&mut self, ui: &mut egui::Ui) {
        ui.label("恢复后允许同步的内容需单独勾选。");
        Self::scope_choices(ui, &mut self.recovery_grants);
        if self.recovery_grants.is_empty() {
            ui.weak(
                "尚未勾选类别。请按原邀请核对授权，已有类别的邀请或要求权限的服务端会拒绝空选。",
            );
        }
    }
    fn pair_form(&mut self, ui: &mut egui::Ui, store: &mut Store) -> Result<()> {
        let interactive = !store.is_preview() || cfg!(test);
        if ui.available_width() >= 820. {
            ui.columns(2, |cols| {
                self.pair_address(&mut cols[0], interactive)?;
                self.pair_access(&mut cols[1], store, interactive)
            })
        } else {
            self.pair_address(ui, interactive)?;
            self.pair_access(ui, store, interactive)
        }
    }

    fn pair_address(&mut self, ui: &mut egui::Ui, interactive: bool) -> Result<()> {
        card(ui, "首台设备", |ui| {
            ui.label("粘贴自建服务生成的两行配对信息，核对地址后再连接。已有管理设备可直接填写下方邀请。");
            controls(ui, interactive, |ui| self.first_device_input(ui))
        })?;
        card(ui, "连接自建服务", |ui| {
            ui.label("配对只登记这台电脑。新成员需要一次邀请码和同一份同步密钥。");
            controls(ui, interactive, |ui| -> Result<()> {
                ui.strong("服务地址");
                if private_edit(
                    ui,
                    egui::TextEdit::singleline(&mut self.root)
                        .char_limit(480)
                        .hint_text("https://你的域名/litz-sync/v1/")
                        .desired_width(420.0_f32.min(ui.available_width())),
                )
                .changed()
                {
                    self.saved = false
                }
                ui.strong("配对码或邀请");
                if private_edit(
                    ui,
                    egui::TextEdit::singleline(&mut self.code)
                        .desired_width(420.0_f32.min(ui.available_width()))
                        .char_limit(64)
                        .hint_text("一次配对码")
                        .password(true),
                )
                .changed()
                {
                    self.saved = false
                }
                if self.code.trim().starts_with("O-")
                    && self.key.is_empty()
                    && ui.button("为新空间生成密钥").clicked()
                {
                    self.key = wire::new_secret()?;
                    self.saved = false;
                    self.reveal = true;
                }
                Ok(())
            })
        })
    }

    fn pair_access(
        &mut self,
        ui: &mut egui::Ui,
        store: &mut Store,
        interactive: bool,
    ) -> Result<()> {
        card(ui, "授权与密钥", |ui| {
            self.server_scope(ui);
            ui.separator();
            ui.label("同步密钥仅在设备间传递。请先离线备份，服务无法代为找回。");
            controls(ui, interactive, |ui| -> Result<()> {
                if private_edit(
                    ui,
                    egui::TextEdit::singleline(&mut self.key)
                        .char_limit(128)
                        .hint_text("86 位同步密钥")
                        .password(!self.reveal)
                        .desired_width(520.0_f32.min(ui.available_width())),
                )
                .changed()
                {
                    self.saved = false
                }
                ui.checkbox(&mut self.reveal, "显示密钥");
                ui.checkbox(&mut self.saved, "我信任此服务，已妥善保管同步密钥");
                let can = self.saved
                    && !self.root.trim().is_empty()
                    && !self.key.is_empty()
                    && !self.code.is_empty();
                if controls(ui, can, |ui| ui.button("仅配对此设备").clicked()) {
                    self.start(
                        store,
                        Command::PairScoped(
                            self.root.trim().into(),
                            self.code.trim().into(),
                            self.key.trim().into(),
                            self.server_grants.clone(),
                        ),
                    )?;
                }
                Ok(())
            })
        })
    }
    fn connected(&mut self, ui: &mut egui::Ui, store: &mut Store) -> Result<()> {
        let Some(s) = self.session.clone() else {
            return Ok(());
        };
        if ui.available_width() >= 938. {
            ui.columns(2, |cols| {
                self.sync_scope(&mut cols[0], store, &s)?;
                self.invites(&mut cols[1], store, &s)
            })
        } else {
            self.sync_scope(ui, store, &s)?;
            self.invites(ui, store, &s)
        }
    }

    fn sync_scope(&mut self, ui: &mut egui::Ui, store: &mut Store, s: &Session) -> Result<()> {
        card(ui, "加密同步范围", |ui| -> Result<()> {
            ui.label("应用后，已配对设备会双向同步所选内容和删除记录。切换账号后请重新确认范围。");
            match &s.grants {
                Some(grants) if grants.is_empty() => {
                    ui.weak("当前设备未获任何服务端同步授权；不会自动开启同步，本机内容保留。")
                }
                Some(grants) => ui.weak(format!(
                    "当前设备服务端授权：{}",
                    grants
                        .iter()
                        .map(|k| schema::label(k))
                        .collect::<Vec<_>>()
                        .join("、")
                )),
                None => ui.weak("旧绑定：服务端保留九类兼容；不会自动全选日常同步范围。"),
            };
            self.content_groups(ui, store);
            if self.staged != self.settings.grants {
                ui.weak("范围已修改，应用后生效。");
            }
            if self.settings.running && self.active.len() < self.settings.grants.len() {
                ui.weak("灰色选项需要启用模块并打开对应账号。更换账号后请重新勾选。");
            }
            let caption = if self.settings.running {
                "应用范围并同步"
            } else {
                "开启自动同步"
            };
            let mut changed = false;
            ui.horizontal_wrapped(|ui| {
                let can_apply =
                    !self.staged.is_empty() && self.staged.keys().all(|kind| s.allows(kind));
                if ui
                    .add_enabled(can_apply, egui::Button::new(caption))
                    .clicked()
                {
                    self.staged.retain(|kind, _| s.allows(kind));
                    if !self.staged.is_empty() {
                        self.settings.grants = self.staged.clone();
                        self.settings.running = true;
                        changed = true;
                    }
                }
                if !self.settings.grants.is_empty()
                    && self.staged.is_empty()
                    && ui.button("清空授权并暂停").clicked()
                {
                    self.settings.grants.clear();
                    self.settings.running = false;
                    changed = true;
                }
                if self.settings.running && ui.button("暂停同步").clicked() {
                    self.settings.running = false;
                    changed = true;
                }
                if self.settings.running && ui.button("立即检查").clicked() {
                    changed = true;
                }
            });
            if self.fault == Some(Fault::Recovery)
                && ui.button("重新核对所有版本，保留本机修改").clicked()
            {
                self.journal.reset();
                changed = true;
            }
            if changed {
                self.job = None;
                self.damaged.clear();
                self.fault = None;
                self.force = true;
                self.next = None;
                self.note.clear();
                ui.ctx().request_repaint();
                self.save(store)?;
            }
            let status = if !self.settings.running {
                "已暂停"
            } else if self.active.is_empty() {
                "等待选择内容"
            } else if self.fault.is_some() {
                "等待重试"
            } else {
                "自动同步中"
            };
            ui.label(format!(
                "{status}  ·  上次检查 {}  ·  本批待发 {} 项",
                when(self.journal.last_ms),
                self.count
            ));
            if !self.damaged.is_empty() {
                let kinds = self
                    .damaged
                    .iter()
                    .map(|k| schema::label(k))
                    .collect::<Vec<_>>()
                    .join("、");
                ui.colored_label(
                    ui.visuals().warn_fg_color,
                    format!("{kinds}有无法验证的记录，已单独暂停。核对版本后点「立即检查」。"),
                );
            }
            if self.held != 0 {
                ui.label(format!(
                    "另有 {} 条超出大小或字段范围，完整保留在本机。单项上限为 48 KiB，可手动分成多个较小的歌单分批同步，或缩短播放队列。",
                    self.held
                ));
            }
            Ok(())
        })?;
        self.conflicts(ui, store)
    }

    fn invites(&mut self, ui: &mut egui::Ui, store: &mut Store, s: &Session) -> Result<()> {
        card(ui, "设备与邀请", |ui| {
            ui.label(format!(
                "本机 {}  ·  {}",
                s.device,
                if s.owner { "管理员" } else { "成员" }
            ));
            match &s.grants {
                Some(grants) => ui.label(format!(
                    "本机服务端许可：{}",
                    if grants.is_empty() {
                        "（空）".to_owned()
                    } else {
                        grants.join("、")
                    }
                )),
                None => ui.weak("本机为旧绑定：服务端保留原有九类兼容（不会自动填入下方选择）"),
            };
            if s.owner {
                ui.separator();
                self.server_scope(ui);
            }
            ui.horizontal_wrapped(|ui| {
                if ui.button("查看设备").clicked() {
                    self.start(store, Command::DevicesScoped)?;
                }
                if s.owner && ui.button("生成一次邀请").clicked() {
                    self.start(store, Command::InviteScoped(self.server_grants.clone()))?;
                }
                if s.owner && ui.button("作废邀请").clicked() {
                    self.start(store, Command::Cancel)?;
                }
                Ok::<_, Fault>(())
            })
            .inner?;
            if let Some(t) = &self.invite {
                ui.label(format!(
                    "{} 秒内可使用一次",
                    (t.expires - now_ms() / 1000).max(0)
                ));
                ui.monospace(&t.code);
            }
            ui.checkbox(&mut self.reveal, "显示同步密钥以供离线备份或添加设备");
            if self.reveal {
                ui.add(
                    egui::Label::new(egui::RichText::new(&s.secret).monospace())
                        .wrap()
                        .selectable(true),
                );
            }
            for d in &self.devices {
                if d.device == s.device {
                    continue;
                }
                ui.separator();
                ui.push_id(&d.device, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        ui.monospace(&d.device);
                        ui.weak(if d.owner { "管理员" } else { "成员" });
                        if let Some(grants) = &d.grants {
                            ui.weak(format!("类别：{}", grants.join("、")));
                            if d.legacy {
                                ui.weak("旧绑定（保留九类兼容）");
                            }
                        }
                        if s.owner && !d.owner && ui.button("撤销").clicked() {
                            self.confirm = Some(d.device.clone());
                        }
                    })
                });
            }
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                if ui.button("撤销本机授权").clicked() {
                    self.confirm = Some(s.device.clone())
                }
                if ui.button("仅移除本机连接").clicked() {
                    self.confirm = Some(String::new())
                }
            });
            ui.collapsing("服务恢复后重新配对",|ui|->Result<()>{
                ui.label("只用于原服务恢复或原授权失效。保留本机数据与原密钥，重新核对版本。成功后请重新选择同步范围。");
                private_edit(ui,egui::TextEdit::singleline(&mut self.code).char_limit(64).password(true).hint_text("R- 恢复码或 M- 新邀请"));
                self.recovery_scope(ui);
                let valid=wire::valid_code(self.code.trim()) && !self.code.trim().starts_with("O-");
                if ui.add_enabled(valid,egui::Button::new("使用原密钥重新配对")).clicked(){
                    self.start(store,Command::PairScoped(
                        s.root.clone(),self.code.trim().into(),s.secret.clone(),
                        self.recovery_grants.clone()))?;
                }
                Ok(())
            }).body_returned.transpose()?;
            if let Some(id) = self.confirm.clone() {
                ui.label(if id.is_empty() {
                    "仅移除这台电脑上的凭据与同步记录。服务端仍需单独撤销，本机内容会保留。".into()
                } else {
                    format!(
                        "撤销 {id} 的访问权？不能清除已下载的副本。撤销管理员后须在服务本机恢复。"
                    )
                });
                let mut yes = false;
                ui.horizontal(|ui| {
                    yes = ui.button("确认").clicked();
                    if ui.button("取消").clicked() {
                        self.confirm = None
                    }
                });
                if yes {
                    self.confirm = None;
                    if id.is_empty() {
                        self.forget(store)?
                    } else {
                        self.start(store, Command::RevokeScoped(id))?
                    }
                }
            }
            Ok(())
        })
    }
    fn conflicts(&mut self, ui: &mut egui::Ui, store: &mut Store) -> Result<()> {
        let grants = self.settings.active(store);
        let ids = self.journal.visible(store, &grants);
        if ids.is_empty() {
            return Ok(());
        }
        card(ui, &format!("有 {} 项需要选择", ids.len()), |ui| {
            ui.label("两端都有更改。选择后会保存指定版本，另一份修改会被替换。");
            for id in ids.iter().take(10) {
                let remote = &self.journal.conflicts[id].remote;
                let here = store
                    .snapshot(&remote.module)
                    .into_iter()
                    .find(|c| &c.id == id);
                ui.separator();
                ui.label(format!(
                    "{} · {}",
                    schema::label(schema::kind(remote).unwrap_or_default()),
                    id.chars().take(18).collect::<String>()
                ));
                if let Some(local) = &here {
                    ui.label(format!("本机    {}", describe(local)));
                }
                ui.label(format!("另一端    {}", describe(remote)));
                let chosen = ui
                    .horizontal_wrapped(|ui| {
                        if ui
                            .add_enabled(here.is_some(), egui::Button::new("保留本机"))
                            .clicked()
                        {
                            Some(false)
                        } else if ui.button("采用另一端").clicked() {
                            Some(true)
                        } else {
                            None
                        }
                    })
                    .inner;
                if let Some(use_remote) = chosen {
                    self.job = None;
                    self.journal.resolve(store, &grants, id, use_remote)?;
                    self.save(store)?;
                    self.next = None;
                    self.force = true;
                }
            }
            Ok(())
        })
    }
}

// Password display alone leaves egui's undo data attached to a reusable widget ID.
fn private_edit(ui: &mut egui::Ui, edit: egui::TextEdit<'_>) -> egui::Response {
    let mut field = edit.show(ui);
    field.state.clear_undoer();
    field.state.store(ui.ctx(), field.response.id);
    field.response
}

fn describe(c: &crate::shared::Change) -> String {
    let detail = if c.deleted {
        "已删除".into()
    } else {
        let v = &c.value;
        let text = v["title"]
            .as_str()
            .or(v["song"]["title"].as_str())
            .unwrap_or("");
        match schema::kind(c) {
            Some("read") => if v["read"] == true {
                "已读"
            } else {
                "未读"
            }
            .into(),
            Some("star") => if v["starred"] == true {
                "已加星"
            } else {
                "未加星"
            }
            .into(),
            Some("position") => format!(
                "第 {} 节 · {}%",
                v["page"].as_u64().unwrap_or(0) + 1,
                v["percent"]
            ),
            Some("queue" | "favorites" | "playlist") => {
                format!("{text} · {} 首", v["songs"].as_array().map_or(0, Vec::len))
            }
            _ => text.chars().take(60).collect(),
        }
    };
    format!("{}  {detail}", when(c.modified_ms))
}
fn when(ms: i64) -> String {
    if ms <= 0 {
        return "尚无记录".into();
    }
    chrono::DateTime::from_timestamp_millis(ms)
        .map(|t| {
            t.with_timezone(&chrono::Local)
                .format("%m-%d %H:%M:%S")
                .to_string()
        })
        .unwrap_or_else(|| "时间未知".into())
}
// Keep explanatory text at full contrast. Only inactive controls are tinted.
fn controls<R>(ui: &mut egui::Ui, enabled: bool, draw: impl FnOnce(&mut egui::Ui) -> R) -> R {
    ui.scope(|ui| {
        if !enabled && ui.is_enabled() {
            let v = ui.visuals_mut();
            let (fg, tint) = if v.dark_mode {
                (egui::Color32::WHITE, egui::Color32::from_rgb(60, 77, 85))
            } else {
                (egui::Color32::BLACK, egui::Color32::from_rgb(163, 178, 190))
            };
            v.override_text_color = Some(fg);
            v.widgets.noninteractive.weak_bg_fill = tint;
            ui.disable();
        }
        draw(ui)
    })
    .inner
}
fn card<R>(ui: &mut egui::Ui, title: &str, draw: impl FnOnce(&mut egui::Ui) -> R) -> R {
    let response = egui::Frame::new()
        .fill(ui.visuals().window_fill)
        .stroke(ui.visuals().window_stroke)
        .corner_radius(10)
        .inner_margin(if ui.available_width() < 400. { 12 } else { 16 })
        .show(ui, |ui| {
            ui.set_width(ui.available_width().max(1.));
            ui.spacing_mut().item_spacing.y = 8.0;
            ui.label(
                egui::RichText::new(title)
                    .size(18.)
                    .strong()
                    .color(ui.visuals().hyperlink_color),
            );
            draw(ui)
        });
    ui.add_space(3.);
    response.inner
}
#[cfg(test)]
#[path = "sync/tests.rs"]
mod tests;
