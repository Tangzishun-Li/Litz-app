use super::{
    accent, error, field, filters,
    gateway::Window,
    json_box, load, matched, muted, now, page, primary,
    providers::{Provider, Reading},
    records, save, stamp, sub, summary, tile, title, valid_text, valid_time, Column, Context, Job,
    RemoteQuota, Result, Store, CODEX_CACHE,
};
use chrono::{Local, NaiveDate};
use egui::{RichText, Ui};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashSet, VecDeque},
    time::{Duration, Instant},
};

const KEY: &str = "ai.accounts.v1";
const INVALID: &str = "请检查 v1 快照的固定 ID、名称、到期日期、采样时间、周期及币种";
const QWEN: &str =
    "https://bailian.console.aliyun.com/cn-beijing/subscription/token-plan/personal/usage-detail";

#[derive(Clone, Default, Serialize, Deserialize)]
struct Account {
    id: String,
    name: String,
    expiry: String,
    note: String,
    reading: Reading,
    hidden: bool,
    direct: Option<(Provider, String)>,
}

impl Account {
    fn valid(&self) -> bool {
        valid_text(&self.name, 80)
            && valid_text(&self.id, 160)
            && self.note.len() <= 4096
            && self.reading.valid()
            && (self.expiry.is_empty() || self.expiry.parse::<NaiveDate>().is_ok())
    }

    fn due(&self) -> bool {
        self.expiry
            .parse::<NaiveDate>()
            .is_ok_and(|d| (d - Local::now().date_naive()).num_days() <= 3)
    }

    fn source(&self) -> &'static str {
        if self.direct.is_some() {
            "官方直连"
        } else if self.id.starts_with("import/") {
            "导入快照"
        } else {
            "手动记录"
        }
    }
}

fn import(raw: &str) -> Result<Vec<Account>> {
    // This import type deliberately cannot carry keys or create network accounts.
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Import {
        id: String,
        name: String,
        #[serde(default)]
        expire_date: String,
        #[serde(default)]
        note: String,
        #[serde(flatten)]
        reading: Reading,
    }
    #[derive(Deserialize)]
    struct Payload {
        version: u32,
        subscriptions: Vec<Import>,
    }
    if raw.len() > 262144 {
        return Err("快照不能超过 256 KiB");
    }
    let payload: Payload = serde_json::from_str(raw).map_err(|_| INVALID)?;
    if payload.version != 1 || !(1..=100).contains(&payload.subscriptions.len()) {
        return Err("需包含 1 至 100 项订阅的 v1 快照");
    }
    let mut ids = HashSet::new();
    let mut accounts = Vec::new();
    for row in payload.subscriptions {
        if !valid_text(row.id.trim(), 128) || !ids.insert(row.id.trim().to_owned()) {
            return Err("服务 ID 无效或重复");
        }
        let account = Account {
            id: format!("import/{}", row.id.trim()),
            name: row.name.trim().into(),
            expiry: row.expire_date.trim().into(),
            note: row.note,
            reading: row.reading,
            ..Default::default()
        };
        if !account.valid() {
            return Err(INVALID);
        }
        accounts.push(account);
    }
    Ok(accounts)
}

fn merge(target: &mut Vec<Account>, records: Vec<Account>) -> Result<()> {
    for mut new in records {
        if let Some(i) = target.iter().position(|a| a.id == new.id) {
            if target[i].id.starts_with("import/")
                && target[i].reading.measured_at > new.reading.measured_at
            {
                return Err("导入中包含更早的读数，未覆盖本地订阅");
            }
            new.hidden = target[i].hidden;
            target[i] = new;
        } else {
            target.push(new);
        }
    }
    if target.len() > 200 {
        return Err("本机最多保存 200 项服务");
    }
    Ok(())
}

#[derive(Clone, Copy, Default, PartialEq)]
enum Tab {
    #[default]
    Direct,
    Manual,
    Import,
}

#[derive(Default)]
struct Editor {
    tab: Tab,
    provider: Provider,
    api_key: String,
    text: String,
    account: Account,
    manual_quota: bool,
}

impl Editor {
    fn manual(&mut self) -> Result<Account> {
        let mut account = self.account.clone();
        if account.id.is_empty() {
            account.id = format!("local/{}", uuid::Uuid::new_v4());
        }
        account.name = account.name.trim().to_string();
        let r = &mut account.reading;
        r.currency = r.currency.trim().to_ascii_uppercase();
        r.balance = r.balance.trim().into();
        if r.balance.is_empty() {
            r.currency.clear();
        }
        if !self.manual_quota {
            r.windows.clear();
        }
        r.measured_at = (!r.windows.is_empty() || !r.balance.is_empty()).then(now);
        if !account.valid() {
            return Err("请检查名称、日期、金额、三位币种及周期名称");
        }
        Ok(account)
    }

    fn ui(&mut self, ui: &mut Ui) -> Result<Option<Edit>> {
        let mut confirm = false;
        if self.account.id.is_empty() {
            ui.horizontal_wrapped(|ui| {
                ui.selectable_value(&mut self.tab, Tab::Direct, "连接服务");
                ui.selectable_value(&mut self.tab, Tab::Manual, "手动记录");
                ui.selectable_value(&mut self.tab, Tab::Import, "导入快照");
            });
        }
        match self.tab {
            Tab::Direct => {
                ui.horizontal_wrapped(|ui| {
                    for p in Provider::ALL {
                        if ui
                            .selectable_value(&mut self.provider, p, p.name())
                            .changed()
                        {
                            self.api_key.clear();
                        }
                    }
                });
                muted(
                    ui,
                    "此电脑将直连下方官方地址，验证成功后替换该服务的本机密钥。不会通过手机网关。",
                );
                ui.add(egui::Label::new(self.provider.url()).wrap());
                ui.strong("API Key");
                field(ui, &mut self.api_key, "API Key", 4096, true);
                if primary(ui, "验证并保存") {
                    if self.api_key.trim().is_empty() {
                        return Err("请输入 API Key");
                    }
                    return Ok(Some(Edit::Connect(
                        self.provider,
                        self.api_key.trim().into(),
                    )));
                }
            }
            Tab::Import => {
                muted(ui, "粘贴 v1 subscriptions JSON。同一导入 ID 将更新，不影响直连账户。只需额度记录，请勿粘贴登录资料。");
                json_box(ui, &mut self.text, "粘贴额度快照");
                if primary(ui, "导入到本机") {
                    return Ok(Some(Edit::Local(import(&self.text)?)));
                }
            }
            Tab::Manual => {
                let a = &mut self.account;
                if ui.available_width() >= 630. {
                    ui.columns(2, |cols| {
                        cols[0].strong("服务名称");
                        field(&mut cols[0], &mut a.name, "服务名称", 80, false);
                        cols[1].strong("到期日");
                        field(&mut cols[1], &mut a.expiry, "YYYY-MM-DD，可留空", 10, false);
                    });
                } else {
                    ui.strong("服务名称");
                    field(ui, &mut a.name, "服务名称", 80, false);
                    ui.strong("到期日");
                    field(ui, &mut a.expiry, "YYYY-MM-DD，可留空", 10, false);
                }
                ui.strong("备注");
                field(ui, &mut a.note, "备注", 400, false);
                ui.columns(2, |cols| {
                    cols[0].strong("余额");
                    cols[1].strong("币种");
                    field(
                        &mut cols[0],
                        &mut a.reading.balance,
                        "余额，可留空",
                        38,
                        false,
                    );
                    field(
                        &mut cols[1],
                        &mut a.reading.currency,
                        "币种，如 CNY",
                        3,
                        false,
                    );
                });
                ui.checkbox(&mut self.manual_quota, "记录单个额度周期");
                if self.manual_quota {
                    if a.reading.windows.is_empty() {
                        a.reading.windows.push(Window {
                            label: "本月".into(),
                            remaining: 0.,
                            resets_at: None,
                        });
                    }
                    let w = &mut a.reading.windows[0];
                    field(ui, &mut w.label, "周期", 30, false);
                    ui.add(
                        egui::Slider::new(&mut w.remaining, 0.0..=100.)
                            .text("剩余 %")
                            .fixed_decimals(1),
                    );
                }
                confirm = primary(ui, "保存记录");
            }
        }
        if confirm {
            Ok(Some(Edit::Local(vec![self.manual()?])))
        } else {
            Ok(None)
        }
    }
}

enum Edit {
    Connect(Provider, String),
    Local(Vec<Account>),
}
enum Action {
    Refresh(usize),
    Edit(usize),
    Hidden(usize),
    Remove(usize),
    Delete(usize),
    Cancel,
}

#[derive(Clone, Copy, Default, PartialEq)]
enum Source {
    #[default]
    All,
    Direct,
    Offline,
    Due,
}

impl Source {
    fn includes(self, account: &Account) -> bool {
        match self {
            Self::All => true,
            Self::Direct => account.direct.is_some(),
            Self::Offline => account.direct.is_none(),
            Self::Due => account.due(),
        }
    }
}

#[derive(Default)]
pub struct Ai {
    query: String,
    source: Source,
    initialized: bool,
    blocked: bool,
    items: Vec<Account>,
    edit: Option<Editor>,
    remove: Option<usize>,
    pending: Option<Job<Account>>,
    queue: VecDeque<Account>,
    problem: Option<&'static str>,
    show_hidden: bool,
    auto: bool,
    next: Option<Instant>,
}

impl Ai {
    // Exercise a populated quota card in the packaged --smoke captures only.
    pub(crate) fn seed_preview(store: &mut Store) -> std::result::Result<(), String> {
        if !store.is_preview() {
            return Err("额度示例仅供合成预览使用".into());
        }
        let sampled = now() - 300;
        store.put(
            CODEX_CACHE,
            &RemoteQuota {
                id: "codex-local".into(),
                name: "Codex".into(),
                measured_at: sampled,
                clock: None,
                cached: false,
                windows: vec![Window {
                    label: "7d".into(),
                    remaining: 62.5,
                    resets_at: Some(sampled + 99_000),
                }],
            },
        )
    }

    pub(crate) fn renewals(&self) -> Vec<(&'static str, String, Option<NaiveDate>)> {
        self.items
            .iter()
            .filter(|item| !item.hidden)
            .map(|item| ("订阅", item.name.clone(), item.expiry.parse().ok()))
            .collect()
    }

    fn commit(&mut self, store: &mut Store, new: Vec<Account>) -> Result<()> {
        save(store, KEY, Some(&new))?;
        self.items = new;
        Ok(())
    }

    fn add(&mut self, store: &mut Store, records: Vec<Account>) -> Result<()> {
        let mut updated = self.items.clone();
        merge(&mut updated, records)?;
        self.commit(store, updated)?;
        if self.edit.take().is_some() {
            self.query.clear();
            self.source = Source::All;
        }
        Ok(())
    }

    fn start(&mut self, store: &Store, ctx: &egui::Context, mut account: Account) {
        self.pending = Some(Job::network(store, ctx, async move {
            let (provider, key) = account.direct.as_ref().ok_or("尚未连接")?;
            account.reading = provider.fetch(key).await?;
            Ok(account)
        }));
    }

    fn refresh_all(&mut self) {
        self.problem = None;
        self.next = Some(Instant::now() + Duration::from_secs(15 * 60));
        self.queue = self
            .items
            .iter()
            .filter(|i| i.direct.is_some() && !i.hidden)
            .cloned()
            .collect();
    }

    fn busy(&self) -> bool {
        self.pending.is_some() || !self.queue.is_empty()
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.initialized {
            self.initialized = true;
            match load(cx.store, KEY) {
                Ok(items) => self.items = items.unwrap_or_default(),
                Err(e) => {
                    self.problem = Some(e);
                    self.blocked = true;
                }
            }
        }
        if let Some(result) = Job::poll(&mut self.pending) {
            if let Err(e) = result.and_then(|account| self.add(cx.store, vec![account])) {
                self.problem = Some(e);
                self.auto = false;
            }
        }
        if self.auto
            && !self.busy()
            && self.edit.is_none()
            && self.remove.is_none()
            && self.next.is_none_or(|at| at <= Instant::now())
        {
            self.refresh_all();
        }
        if self.pending.is_none() {
            if let Some(item) = self.queue.pop_front() {
                self.start(cx.store, ctx, item);
            }
        }
        let remote = remote(cx.store);
        if let Some(q) = &remote {
            let expires = q.measured_at + 7201 - reference(q, now());
            ctx.request_repaint_after(Duration::from_secs(expires.clamp(1, 60) as u64));
        }
        let visible =
            self.items.iter().filter(|a| !a.hidden).count() + usize::from(remote.is_some());
        let due = self.items.iter().filter(|a| !a.hidden && a.due()).count();
        let detail = if due > 0 {
            format!("{due} 项临近到期或已到期")
        } else if visible == 0 {
            "连接服务或导入快照".into()
        } else {
            "查看余额与重置周期".into()
        };
        let title = if visible > 0 {
            format!("{visible} 项 AI 订阅")
        } else if self.items.is_empty() {
            "添加用量来源".into()
        } else {
            "订阅已隐藏".into()
        };
        summary(cx.store, "ai", title, detail);
        if self.busy() || self.auto || visible > 0 {
            ctx.request_repaint_after(Duration::from_secs(if self.busy() { 1 } else { 60 }));
        }
    }

    pub fn deactivate(&mut self, _: &mut Context<'_>) {
        *self = Self::default();
    }
    pub fn back(&mut self) -> bool {
        if self.edit.take().is_some() {
            self.pending = None;
            self.problem = None;
            true
        } else if self.remove.take().is_some() {
            true
        } else {
            let active = !self.query.is_empty() || self.source != Source::All;
            self.query.clear();
            self.source = Source::All;
            active
        }
    }

    fn act(&mut self, action: Action, ctx: &egui::Context, store: &mut Store) -> Result<()> {
        let mut changed = self.items.clone();
        match action {
            Action::Refresh(i) => self.start(store, ctx, changed[i].clone()),
            Action::Edit(i) => {
                let account = changed[i].clone();
                self.edit = Some(Editor {
                    tab: Tab::Manual,
                    manual_quota: !account.reading.windows.is_empty(),
                    account,
                    ..Editor::default()
                });
            }
            Action::Hidden(i) => {
                changed[i].hidden = !changed[i].hidden;
                self.commit(store, changed)?;
            }
            Action::Remove(i) => self.remove = Some(i),
            Action::Delete(i) => {
                changed.remove(i);
                self.commit(store, changed)?;
                self.remove = None;
            }
            Action::Cancel => self.remove = None,
        }
        Ok(())
    }

    fn providers(&mut self, ui: &mut Ui) {
        tile(ui, |ui| {
            super::guide(
                ui,
                super::Mark::Meter,
                "选择用量来源",
                "查看账户余额或套餐剩余额度。选择服务后，核对官方地址并填写密钥。",
            );
            for provider in Provider::ALL {
                ui.separator();
                ui.push_id(provider.name(), |ui| {
                    ui.horizontal(|ui| {
                        if ui.available_width() >= 295. {
                            provider_mark(ui, provider);
                        }
                        ui.strong(provider.name());
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            let connect = ui.button("连接服务").on_hover_text(provider.url());
                            connect.widget_info(|| {
                                egui::WidgetInfo::labeled(
                                    egui::WidgetType::Button,
                                    ui.is_enabled(),
                                    format!("连接 {}", provider.name()),
                                )
                            });
                            if connect.clicked() {
                                self.edit = Some(Editor {
                                    provider,
                                    ..Editor::default()
                                });
                                self.problem = None;
                            }
                        });
                    });
                });
            }
        });
    }

    fn offline_sources(&mut self, ui: &mut Ui) {
        use super::{options, Mark};
        if let Some(index) = options(
            ui,
            [
                (
                    Mark::Pen,
                    "离线记录",
                    "手动填写余额、额度周期或到期日，无需提供密钥。",
                    "手动添加",
                ),
                (
                    Mark::Import,
                    "已有用量快照",
                    "粘贴 v1 JSON，一次导入多项订阅，只更新同一来源的记录。",
                    "导入快照",
                ),
            ],
        ) {
            self.edit = Some(Editor {
                tab: if index == 0 { Tab::Manual } else { Tab::Import },
                ..Editor::default()
            });
            self.problem = None;
        }
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        page(ui, ("ai", self.edit.is_some()), |ui| {
            let busy = self.busy();
            let quota = remote(cx.store);
            let first = self.items.is_empty() && quota.is_none();
            let can_add = !first && self.edit.is_none() && self.remove.is_none() && !self.blocked;
            header(
                ui,
                |ui| title(ui, "AI 订阅"),
                |ui| {
                    if busy {
                        ui.spinner();
                        if ui.button("停止查询").clicked() {
                            self.pending = None;
                            self.queue.clear();
                            self.auto = false;
                        }
                    } else if can_add && primary(ui, "添加订阅") {
                        self.problem = None;
                        self.edit = Some(Editor::default());
                    }
                },
            );
            if can_add
                && !busy
                && self.edit.is_none()
                && self.items.iter().any(|a| a.direct.is_some() && !a.hidden)
            {
                ui.horizontal_wrapped(|ui| {
                    if ui.button("刷新直连").clicked() {
                        self.refresh_all();
                        ui.ctx().request_repaint();
                    }
                    ui.checkbox(&mut self.auto, "本次每 15 分钟刷新");
                });
            }
            if let Some(message) = self.problem {
                error(ui, message);
            }
            if self.blocked {
                return;
            }
            if self.edit.is_some() {
                tile(ui, |ui| {
                    let result = ui
                        .add_enabled_ui(!busy, |ui| self.edit.as_mut().unwrap().ui(ui))
                        .inner;
                    match result {
                        Ok(Some(Edit::Local(records))) => {
                            self.problem = self.add(cx.store, records).err()
                        }
                        Ok(Some(Edit::Connect(p, k))) => {
                            self.problem = None;
                            self.start(
                                cx.store,
                                ui.ctx(),
                                Account {
                                    id: format!("api/{}", p.name()),
                                    name: p.name().into(),
                                    direct: Some((p, k)),
                                    ..Account::default()
                                },
                            );
                        }
                        Err(e) => self.problem = Some(e),
                        _ => (),
                    }
                    if ui.button("返回").clicked() {
                        self.back();
                    }
                });
                return;
            }
            if first {
                if ui.available_width() >= 776. {
                    ui.columns(2, |cols| {
                        self.providers(&mut cols[0]);
                        self.offline_sources(&mut cols[1]);
                    });
                } else {
                    self.providers(ui);
                    self.offline_sources(ui);
                }
            }
            let query = if first {
                cx.query.to_owned()
            } else {
                ui.add_enabled_ui(self.remove.is_none(), |ui| {
                    filters(
                        ui,
                        &mut self.query,
                        cx.query,
                        "查找服务名称或备注",
                        |ui| {
                            for (kind, label) in [
                                (Source::All, "全部"),
                                (Source::Direct, "官方直连"),
                                (Source::Offline, "手动与导入"),
                                (Source::Due, "临期与到期"),
                            ] {
                                ui.selectable_value(&mut self.source, kind, label);
                            }
                            if self.items.iter().any(|i| i.hidden) {
                                ui.checkbox(&mut self.show_hidden, "显示已隐藏服务");
                            }
                        },
                    )
                })
                .inner
            };
            if quota.is_none()
                && self.source == Source::All
                && cx.store.enabled("devices")
                && matched(&query, "Codex")
                && cx.store.get::<RemoteQuota>(CODEX_CACHE).is_some()
            {
                muted(ui, "Codex 采样已过期或时间异常，请在设备页刷新。");
            }
            let codex = quota
                .as_ref()
                .filter(|r| self.source == Source::All && matched(&query, &r.name));
            if let Some(r) = codex {
                tile(ui, |ui| {
                    header(
                        ui,
                        |ui| {
                            ui.label(RichText::new("Codex").size(21.).strong());
                            let ink = accent(ui);
                            egui::Frame::new()
                                .fill(ink.gamma_multiply(0.10))
                                .inner_margin(egui::Margin::symmetric(9, 4))
                                .corner_radius(8)
                                .show(ui, |ui| {
                                    ui.label(RichText::new("只读网关").size(13.).color(ink));
                                });
                        },
                        |ui| {
                            if ui.button("前往设备刷新").clicked() {
                                cx.navigate = Some("devices".to_string());
                            }
                        },
                    );
                    ui.separator();
                    if r.cached {
                        error(ui, "刷新失败 · 缓存已过期，以下为上次采样");
                    }
                    show_windows(ui, &r.windows, reference(r, now()));
                    muted(ui, format!("最近采样  {}", stamp(r.measured_at)));
                });
            }
            let visible: Vec<_> = self
                .items
                .iter()
                .enumerate()
                .filter(|(i, a)| {
                    (self.show_hidden || !a.hidden)
                        && (self.remove == Some(*i)
                            || (self.source.includes(a)
                                && (matched(&query, &a.name) || matched(&query, &a.note))))
                })
                .collect();
            let mut action = None;
            records(
                ui,
                &visible,
                |(_, a)| egui::Id::new(("subscription", &a.id)),
                |ui, &(i, a), column| match column {
                    Column::Name => {
                        if let Some((provider, _)) = &a.direct {
                            ui.horizontal_wrapped(|ui| {
                                provider_mark(ui, *provider);
                                sub(ui, &a.name);
                            });
                        } else {
                            sub(ui, &a.name);
                        }
                        muted(
                            ui,
                            format!(
                                "{}  ·  {}",
                                a.source(),
                                a.reading.measured_at.map_or_else(|| "无采样".into(), stamp)
                            ),
                        );
                        if a.hidden {
                            muted(ui, "已隐藏 · 不参与自动刷新");
                        }
                        if !a.note.is_empty() {
                            muted(ui, &a.note);
                        }
                    }
                    Column::Usage => {
                        let r = &a.reading;
                        let time = now();
                        let fresh = quota_fresh(&a.id, r.measured_at, time);
                        if !r.balance.is_empty() {
                            let prefix = if fresh { "" } else { "上次余额  " };
                            ui.label(
                                RichText::new(format!("{prefix}{}  {}", r.balance, r.currency))
                                    .size(23.)
                                    .strong()
                                    .color(accent(ui)),
                            );
                        }
                        if !r.windows.is_empty() {
                            if fresh {
                                show_windows(ui, &r.windows, time);
                            } else {
                                muted(ui, "采样已过期或时间未知，请更新读数");
                            }
                        }
                        if !r.detail.is_empty() {
                            ui.label(&r.detail);
                        }
                        if r.balance.is_empty() && r.windows.is_empty() && r.detail.is_empty() {
                            muted(ui, "暂无用量读数");
                        }
                    }
                    Column::Manage => {
                        if !a.expiry.is_empty() {
                            if a.due() {
                                error(ui, &format!("请核对到期日  {}", a.expiry));
                            } else {
                                ui.label(format!("到期  {}", a.expiry));
                            }
                        }
                        if self.remove == Some(i) {
                            ui.label("删除这项订阅和本机保存的密钥？");
                            ui.horizontal_wrapped(|ui| {
                                if ui.button("确认删除").clicked() {
                                    action = Some(Action::Delete(i));
                                }
                                if ui.button("取消").clicked() {
                                    action = Some(Action::Cancel);
                                }
                            });
                        } else if self.remove.is_none() && !busy && self.queue.is_empty() {
                            ui.horizontal_wrapped(|ui| {
                                if a.direct.is_some() && ui.button("刷新").clicked() {
                                    action = Some(Action::Refresh(i));
                                }
                                if a.id.starts_with("local/") && ui.button("编辑").clicked() {
                                    action = Some(Action::Edit(i));
                                }
                                if ui.button(if a.hidden { "显示" } else { "隐藏" }).clicked() {
                                    action = Some(Action::Hidden(i));
                                }
                                if ui.button("删除").clicked() {
                                    action = Some(Action::Remove(i));
                                }
                            });
                        }
                    }
                },
            );
            if !first && codex.is_none() && visible.is_empty() {
                muted(ui, "没有匹配的订阅");
            }
            if let Some(act) = action {
                self.problem = self.act(act, ui.ctx(), cx.store).err();
            }
            ui.horizontal_wrapped(|ui| {
                muted(ui, "其他服务");
                if cx.store.enabled("devices")
                    && quota.is_none()
                    && ui.button("Codex · 设备监控").clicked()
                {
                    cx.navigate = Some("devices".into());
                }
                ui.add_enabled_ui(!cx.store.is_preview(), |ui| {
                    ui.hyperlink_to("Qwen · 百炼控制台", QWEN)
                });
            });
        });
    }
}

pub(super) fn cache_remote(
    store: &mut Store,
    q: &RemoteQuota,
    time: i64,
    cached: bool,
) -> Result<()> {
    let mut local = q.clone();
    local.clock = Some((time, now()));
    local.cached = cached;
    store
        .put(CODEX_CACHE, &local)
        .map_err(|_| super::SAVE_ERROR)
}

fn reference(q: &RemoteQuota, local: i64) -> i64 {
    match q.clock {
        Some((server, received))
            if valid_time(server) && valid_time(received) && local >= received =>
        {
            server.saturating_add(local - received)
        }
        Some(_) => 0,
        None => local,
    }
}

fn quota_fresh(id: &str, measured: Option<i64>, time: i64) -> bool {
    let age = if matches!(id, "codex-local" | "import/codex-local") {
        7200
    } else {
        86400
    };
    measured.is_some_and(|t| valid_time(t) && (time - age..=time).contains(&t))
}

fn remote(store: &Store) -> Option<RemoteQuota> {
    if !store.enabled("devices") {
        return None;
    }
    let r = store.get::<RemoteQuota>(CODEX_CACHE)?;
    let time = reference(&r, now());
    (r.id == "codex-local" && quota_fresh(&r.id, Some(r.measured_at), time)).then_some(r)
}

fn provider_mark(ui: &mut Ui, provider: Provider) {
    let (letters, color) = match provider {
        Provider::DeepSeek => ("DS", egui::Color32::from_rgb(47, 99, 161)),
        Provider::Go => ("Go", egui::Color32::from_rgb(23, 105, 100)),
        Provider::Glm => ("GL", egui::Color32::from_rgb(81, 88, 154)),
        Provider::MiniMax => ("MM", egui::Color32::from_rgb(166, 69, 59)),
        Provider::Mimo => ("Mi", egui::Color32::from_rgb(160, 87, 24)),
    };
    let ink = if ui.visuals().dark_mode {
        color.lerp_to_gamma(egui::Color32::WHITE, 0.5)
    } else {
        color
    };
    let (rect, _) = ui.allocate_exact_size(egui::vec2(31., 31.), egui::Sense::hover());
    let painter = ui.painter_at(rect);
    painter.rect_filled(rect, 9, ink.gamma_multiply(0.13));
    painter.text(
        rect.center(),
        egui::Align2::CENTER_CENTER,
        letters,
        egui::FontId::proportional(14.),
        ink,
    );
}

fn header(ui: &mut Ui, heading: impl FnOnce(&mut Ui), action: impl FnOnce(&mut Ui)) {
    let wide = ui.available_width() >= 340.;
    ui.horizontal_wrapped(|ui| {
        heading(ui);
        if wide {
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), action);
        } else {
            action(ui);
        }
    });
}

fn current_windows(windows: &[Window], now: i64) -> Vec<&Window> {
    windows
        .iter()
        .filter(|w| w.valid() && w.resets_at.is_none_or(|t| t > now))
        .collect()
}

fn show_windows(ui: &mut Ui, windows: &[Window], now: i64) {
    let windows = current_windows(windows, now);
    if windows.is_empty() {
        muted(ui, "暂无有效读数，请刷新确认新周期");
        return;
    }
    if let Some(reset) = windows.iter().filter_map(|w| w.resets_at).min() {
        ui.ctx()
            .request_repaint_after(Duration::from_secs((reset - now).clamp(1, 60) as u64));
    }
    if windows.len() > 1 && ui.available_width() >= 600. {
        for pair in windows.chunks(2) {
            ui.columns(2, |cols| {
                for (col, window) in cols.iter_mut().zip(pair) {
                    quota_window(col, window, now);
                }
            });
        }
    } else {
        for window in windows {
            quota_window(ui, window, now);
        }
    }
}

fn quota_window(ui: &mut Ui, w: &Window, now: i64) {
    let label = match w.label.as_str() {
        "7d" => "每周额度（7 天）".to_owned(),
        "月度" => "每月额度".to_owned(),
        "周期" => "本期积分".to_owned(),
        other => [("min", "分钟"), ("h", "小时"), ("d", "天"), ("w", "周")]
            .into_iter()
            .find_map(|(suffix, unit)| {
                let n = other.strip_suffix(suffix)?.parse::<u32>().ok()?;
                Some(format!("{n} {unit}额度"))
            })
            .unwrap_or_else(|| other.to_owned()),
    };
    let ink = accent(ui);
    let remaining = |ui: &mut Ui| {
        let text = |ui: &mut Ui| {
            ui.label(
                RichText::new(format!("{:.1}%", w.remaining))
                    .size(29.)
                    .strong()
                    .color(ink),
            );
            ui.add(egui::Label::new(format!("{label} 剩余")).wrap());
        };
        if ui.available_width() < 220. {
            text(ui);
            return;
        }
        ui.horizontal(|ui| {
            let (rect, _) = ui.allocate_exact_size(egui::Vec2::splat(66.), egui::Sense::hover());
            let painter = ui.painter_at(rect);
            let point = |fraction: f32| {
                rect.center() + egui::Vec2::angled(std::f32::consts::TAU * (fraction - 0.25)) * 26.
            };
            painter.circle_stroke(rect.center(), 26., (7., ink.gamma_multiply(0.15)));
            if w.remaining > 0. {
                let f = (w.remaining / 100.) as f32;
                let segments = (72. * f).ceil().max(1.) as usize;
                let points = (0..=segments)
                    .map(|i| point(f * i as f32 / segments as f32))
                    .collect();
                painter.add(egui::Shape::line(points, (7., ink)));
                painter.circle_filled(point(f), 3.5, ink);
                painter.circle_filled(point(f), 1.6, ui.visuals().window_fill);
            }
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 2.;
                text(ui);
            });
        });
    };
    let Some(at) = w.resets_at else {
        remaining(ui);
        muted(ui, "重置时间未知");
        return;
    };
    let reset = |ui: &mut Ui| {
        if at <= now {
            error(ui, "已到重置时间，请刷新");
        } else {
            ui.label(
                RichText::new(format!("约 {}后重置", time_left(at - now)))
                    .size(18.)
                    .strong(),
            );
        }
        muted(ui, format!("预计重置  {} · 本地时间", stamp(at)));
    };
    if ui.available_width() >= 560. {
        ui.columns(2, |cols| {
            remaining(&mut cols[0]);
            cols[1].horizontal(|ui| {
                ui.add_space(16.);
                ui.vertical(reset);
            });
        });
    } else {
        remaining(ui);
        reset(ui);
    }
}

fn time_left(seconds: i64) -> String {
    let minutes = seconds / 60 + i64::from(seconds % 60 != 0);
    let (value, unit, rest, suffix) = match minutes {
        0..60 => return format!("{minutes} 分钟"),
        60..1440 => (minutes / 60, "小时", minutes % 60, "分钟"),
        _ => (minutes / 1440, "天", minutes / 60 % 24, "小时"),
    };
    if rest == 0 {
        format!("{value} {unit}")
    } else {
        format!("{value} {unit} {rest} {suffix}")
    }
}

#[cfg(test)]
mod tests {
    use super::super::tests::{context, layout, ui_context};
    use super::*;
    use serde_json::json;

    #[test]
    fn shared_windows_expire_individually_on_the_server_clock() {
        let input: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../app/src/androidTest/assets/monitor-sample.json"
        ))
        .unwrap();
        let mut quota: RemoteQuota = serde_json::from_value(input["quota"].clone()).unwrap();
        let t = input["phone"]["now"].as_i64().unwrap();
        assert!(quota_fresh("import/codex-local", Some(t), t + 7200));
        assert!(!quota_fresh("codex-local", Some(t), t + 7201));
        assert!(quota_fresh("other", Some(t), t + 86400));
        assert!(!quota_fresh("other", Some(t), t + 86401));
        assert!(!quota_fresh("other", None, t));
        assert!(!quota_fresh("other", Some(t + 1), t));
        quota.clock = Some((t, 1000));
        assert_eq!(reference(&quota, 999), 0);
        let windows = current_windows(&quota.windows, reference(&quota, 1000));
        assert_eq!(windows.len(), 2);
        assert_eq!(windows[0].remaining, 0.);
        assert_eq!(windows[1].remaining, 75.5);
        assert_eq!(
            current_windows(&quota.windows, reference(&quota, 1060))[0].label,
            "7d"
        );
        assert!(current_windows(&quota.windows, t + 86400).is_empty());
    }

    #[test]
    fn quota_cards_fit_empty_single_and_multiple_windows() {
        assert_eq!(time_left(1), "1 分钟");
        assert_eq!(time_left(3600), "1 小时");
        assert_eq!(time_left(90_000), "1 天 1 小时");
        let ctx = ui_context();
        let mut store = Store::memory();
        let mut cx = context(&mut store);
        let mut ai = Ai::default();
        ai.tick(&ctx, &mut cx);
        layout(&ctx, 330., |ui| ai.ui(ui, &mut cx));
        Ai::seed_preview(cx.store).unwrap();
        let mut quota = remote(cx.store).unwrap();
        for width in [330., 680., 1024.] {
            layout(&ctx, width, |ui| ai.ui(ui, &mut cx));
        }
        quota.windows.push(Window {
            label: "5h".into(),
            remaining: 0.,
            resets_at: Some(now() - 1),
        });
        cx.store.put(CODEX_CACHE, &quota).unwrap();
        for width in [330., 680., 1024.] {
            layout(&ctx, width, |ui| ai.ui(ui, &mut cx));
        }
    }

    #[test]
    fn snapshots_cannot_create_connections_or_overwrite_newer_readings() {
        let item = json!({"id":"api/GLM","name":"示例账单","expireDate":"2030-05-12",
            "measuredAt":200, "windows":[{"label":"5h","remaining":34.5}],
            "direct":["Glm","fixture"],"api_key":"ignored"});
        let doc = |rows| json!({"version":1, "subscriptions":rows}).to_string();
        let mut rows = import(&doc(json!([item]))).unwrap();
        assert_eq!(rows[0].reading.windows[0].remaining, 34.5);
        assert!(rows[0].direct.is_none());
        assert!(rows[0].id.starts_with("import/"));
        assert!(import(&doc(json!([item, item]))).is_err());
        let mut older = item.clone();
        older["measuredAt"] = json!(100);
        assert!(merge(&mut rows, import(&doc(json!([older]))).unwrap()).is_err());
        assert_eq!(rows[0].reading.measured_at, Some(200));
        for bad in [
            json!({"name":"A"}),
            json!({"name":"B","id":"b","expireDate":"2031-02-29"}),
            json!({"name":"C","id":"c","balance":"2","currency":"EUR"}),
            json!({"name":"D","id":"d","measuredAt":1,"windows":[{"label":"5h","remaining":105}]}),
        ] {
            assert!(import(&doc(json!([bad]))).is_err());
        }
    }

    #[test]
    fn records_survive_disabling_and_removing_a_key_is_local() {
        let mut store = Store::memory();
        let ctx = egui::Context::default();
        let mut cx = context(&mut store);
        let mut page = Ai::default();
        page.tick(&ctx, &mut cx);
        let mut editor = Editor::default();
        editor.account.name = "离线服务".into();
        editor.account.reading.balance = "0.30".into();
        editor.account.reading.currency = "cny".into();
        let local = editor.manual().unwrap();
        assert_eq!(local.reading.currency, "CNY");
        page.add(
            cx.store,
            vec![
                local,
                Account {
                    name: "GLM".into(),
                    id: "api/GLM".into(),
                    direct: Some((Provider::Glm, "fixture".into())),
                    ..Account::default()
                },
            ],
        )
        .unwrap();
        page.act(Action::Hidden(1), &ctx, cx.store).unwrap();
        page.refresh_all();
        assert!(page.queue.is_empty());
        page.deactivate(&mut cx);
        page.tick(&ctx, &mut cx);
        assert_eq!(page.items.len(), 2);
        assert!(page.items[1].hidden);
        page.act(Action::Delete(1), &ctx, cx.store).unwrap();
        assert!(!cx.store.secret(KEY).unwrap().contains("fixture"));
        assert!(cx.store.pending().is_empty());
    }

    #[test]
    fn populated_cards_and_editors_fit() {
        let mut store = Store::memory();
        let mut cx = context(&mut store);
        let ctx = ui_context();
        let mut ai = Ai::default();
        ai.tick(&ctx, &mut cx);
        ai.add(cx.store, import(&json!({"version":1,"subscriptions":[
            {"name":"一段较长的服务名称与混合符号 Example Test 123","id":"alpha","balance":"500.13","currency":"CNY","measuredAt":123},
            {"name":"测试额度","id":"beta","windows":[{"label":"5h","remaining":20.5}],"measuredAt":123}
        ]}).to_string()).unwrap()).unwrap();
        for width in [330., 1120.] {
            layout(&ctx, width, |ui| ai.ui(ui, &mut cx));
            for tab in [Tab::Direct, Tab::Manual, Tab::Import] {
                ai.edit = Some(Editor {
                    tab,
                    ..Editor::default()
                });
                layout(&ctx, width, |ui| ai.ui(ui, &mut cx));
                assert!(ai.back());
            }
        }
    }
}
