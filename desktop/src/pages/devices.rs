//! Desktop device, quota and traffic panels. None of these modules publish to sync.
mod ai;
mod gateway;
mod insights;
use insights::{Insights, View};
mod meter;
mod monitor;
mod net;
mod nodes;
mod panels;
mod providers;
mod qr;
mod traffic;

// The NAS web session is independent of desktop monitoring credentials.
mod nas;

pub use ai::Ai;
pub use nodes::Nodes;
pub(crate) use panels::matches_panel;

use crate::shared::{now_ms, Context, Store};
use chrono::{DateTime, Local};
use egui::{Color32, RichText, Ui};
use gateway::{Credentials, Mode, Pairing, RemoteQuota, Report, GRANTS};
use meter::Meter;
use net::{Job, Result};
use serde::{de::DeserializeOwned, Serialize};
use sha2::{Digest, Sha256};
use std::time::{Duration, Instant};
use zeroize::Zeroizing;

const READ_KEY: &str = "devices.read.v1";
const AGENT_KEY: &str = "devices.agent.v1";
const ON_OPEN: &str = "devices.refresh.on.open.v1";

pub(crate) struct DesktopRead {
    pub(crate) origin: String,
    pub(crate) token: Zeroizing<String>,
    pub(crate) identity: String,
}

/// The saved desktop monitoring bearer. Agent collectors and unreadable or
/// invalid records never authorize the NetEase endpoint. The gateway checks
/// separate opt-ins for playback and NAS backup on every privileged request.
pub(crate) fn desktop_read(store: &Store) -> Option<DesktopRead> {
    if !store.enabled("devices") || !store.enabled("music") {
        return None;
    }
    let raw = Zeroizing::new(store.secret(READ_KEY)?);
    let keys: Credentials = serde_json::from_str(raw.as_str()).ok()?;
    keys.checked().ok()?;
    let Credentials::Read { origin, token } = keys else {
        return None;
    };
    let mut digest = Sha256::new();
    digest.update(origin.as_bytes());
    digest.update([0u8]);
    digest.update(token.as_bytes());
    let identity = hex::encode(digest.finalize());
    Some(DesktopRead {
        origin,
        token: Zeroizing::new(token),
        identity,
    })
}

/// Address suggestion only. Never expose the dashboard bearer to the sync client.
pub(crate) fn read_origin(store: &Store) -> Option<String> {
    if !store.enabled("devices") {
        return None;
    }
    let raw = Zeroizing::new(store.secret(READ_KEY)?);
    let mut keys: Credentials = serde_json::from_str(raw.as_str()).ok()?;
    let checked = keys.checked().is_ok();
    use zeroize::Zeroize;
    match &mut keys {
        Credentials::Read { origin, token } => {
            token.zeroize();
            checked.then(|| origin.clone())
        }
        Credentials::Agent { token, .. } => {
            token.zeroize();
            None
        }
    }
}

#[cfg(test)]
pub(crate) fn set_read_for_test(store: &mut Store, origin: &str, token: Option<&str>) {
    let raw = token.map(|token| {
        let keys = Credentials::Read {
            origin: origin.into(),
            token: token.into(),
        };
        keys.checked().unwrap();
        serde_json::to_string(&keys).unwrap()
    });
    store.set_secret(READ_KEY, raw.as_deref()).unwrap();
}

pub(crate) fn provision(
    store: &mut Store,
    origin: &str,
    token: &str,
) -> std::result::Result<(), String> {
    if store.secret(READ_KEY).is_some() {
        return Err("这台电脑已连接监控，原授权已保留".into());
    }
    let keys = Credentials::Read {
        origin: origin.into(),
        token: token.into(),
    };
    keys.checked()?;
    store.set_secret(
        READ_KEY,
        Some(&serde_json::to_string(&keys).map_err(|_| SAVE_ERROR)?),
    )?;
    store.put(ON_OPEN, &true)
}
const CODEX_CACHE: &str = "devices.quota.v1";
const SAVE_ERROR: &str = "未能保存，请确认本机加密存储可用后重试";
const READ_ERROR: &str = "无法读取已有资料，已停止写入，请检查版本和加密存储";

fn now() -> i64 {
    now_ms() / 1000
}

fn valid_text(value: &str, max_chars: usize) -> bool {
    !value.trim().is_empty()
        && value.chars().count() <= max_chars
        && !value.chars().any(|c| {
            c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
}

fn valid_time(value: i64) -> bool {
    (1..=253_402_300_799).contains(&value)
}

fn stamp(time: i64) -> String {
    DateTime::from_timestamp(time, 0)
        .map(|time| {
            time.with_timezone(&Local)
                .format("%Y/%m/%d %H:%M")
                .to_string()
        })
        .unwrap_or_else(|| "时间未知".into())
}

fn flow_stamp(time: i64) -> String {
    DateTime::from_timestamp(time + 28800, 0)
        .map(|time| time.format("%m-%d %H:%M:%S").to_string())
        .unwrap_or_else(|| "时间未知".into())
}

fn matched(query: &str, text: &str) -> bool {
    text.to_lowercase().contains(&query.trim().to_lowercase())
}

fn load<T: DeserializeOwned>(store: &Store, key: &str) -> Result<Option<T>> {
    store
        .secret(key)
        .map(|raw| serde_json::from_str::<T>(&raw).map_err(|_| READ_ERROR))
        .transpose()
}

fn save<T: Serialize>(store: &mut Store, key: &str, value: Option<&T>) -> Result<()> {
    let previous = store.secret(key);
    let raw = value
        .map(serde_json::to_string)
        .transpose()
        .map_err(|_| SAVE_ERROR)?;
    if store
        .set_secret(key, raw.as_deref())
        .and_then(|_| store.flush())
        .is_err()
    {
        if store.set_secret(key, previous.as_deref()).is_err() {
            return Err("保存中断，恢复本机记录失败。请重启核对授权");
        }
        return Err(SAVE_ERROR);
    }
    Ok(())
}

fn summary(store: &mut Store, key: &str, heading: String, detail: String) {
    if !store
        .get_summary(key)
        .is_some_and(|(h, d)| h == heading && d == detail)
    {
        store.summary(key, &heading, &detail);
    }
}

fn accent(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(99, 220, 195)
    } else {
        Color32::from_rgb(16, 121, 105)
    }
}

fn tile(ui: &mut Ui, draw: impl FnOnce(&mut Ui)) {
    egui::Frame::new()
        .fill(ui.visuals().window_fill)
        .stroke(ui.visuals().window_stroke)
        .inner_margin(if ui.available_width() < 400. { 12 } else { 15 })
        .corner_radius(10)
        .show(ui, |ui| {
            ui.set_width(ui.available_width().max(1.0));
            ui.spacing_mut().item_spacing.y = 8.0;
            ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Wrap);
            draw(ui);
        });
    ui.add_space(6.);
}

// Shell search takes precedence, so a result opened from the command palette
// cannot be hidden by a previous page-local text search.
fn filters(
    ui: &mut Ui,
    draft: &mut String,
    global: &str,
    hint: &str,
    controls: impl FnOnce(&mut Ui),
) -> String {
    let width = ui.available_width().min(300.);
    ui.horizontal_wrapped(|ui| {
        if global.trim().is_empty() {
            crate::desktop_ui::search(ui, draft, hint, width);
        } else {
            muted(ui, "使用顶部搜索条件");
        }
        controls(ui);
    });
    if global.trim().is_empty() {
        draft.clone()
    } else {
        global.to_owned()
    }
}

#[derive(Clone, Copy)]
enum Column {
    Name,
    Usage,
    Manage,
}

// Wide views align like-for-like fields across rows. The same controls stack
// in the same keyboard order when the content area gets too narrow.
fn records<T>(
    ui: &mut Ui,
    items: &[T],
    identity: impl Fn(&T) -> egui::Id,
    mut draw: impl FnMut(&mut Ui, &T, Column),
) {
    if items.is_empty() {
        return;
    }
    let columns = [Column::Name, Column::Usage, Column::Manage];
    if ui.available_width() >= 836. {
        tile(ui, |ui| {
            for (i, item) in items.iter().enumerate() {
                if i != 0 {
                    ui.separator();
                }
                ui.push_id(identity(item), |ui| {
                    ui.columns(3, |cols| {
                        for (col, section) in cols.iter_mut().zip(columns) {
                            draw(col, item, section);
                        }
                    });
                });
            }
        });
    } else {
        let count = if ui.available_width() >= 702. && items.len() > 1 {
            2
        } else {
            1
        };
        for row in items.chunks(count) {
            ui.columns(count, |cols| {
                for (col, item) in cols.iter_mut().zip(row) {
                    col.push_id(identity(item), |ui| {
                        tile(ui, |ui| {
                            for section in columns {
                                draw(ui, item, section);
                            }
                        });
                    });
                }
            });
        }
    }
}

// A choice stays with its description when the two paths stack on a narrow window.
#[derive(Clone, Copy)]
enum Mark {
    Screen,
    Phone,
    Server,
    Meter,
    Calendar,
    Import,
    Pen,
}

fn mark_icon(ui: &mut Ui, mark: Mark, ink: Color32) {
    let (rect, _) = ui.allocate_exact_size(egui::vec2(36., 36.), egui::Sense::hover());
    let painter = ui.painter_at(rect);
    painter.rect_filled(rect, 10., ink.gamma_multiply(0.12));
    let point = |x: f32, y: f32| rect.center() + egui::vec2(x, y);
    let stroke = egui::Stroke::new(1.7_f32, ink);
    let line = |x1, y1, x2, y2| {
        painter.line_segment([point(x1, y1), point(x2, y2)], stroke);
    };
    let outline = |x1, y1, x2, y2| {
        painter.rect_stroke(
            egui::Rect::from_two_pos(point(x1, y1), point(x2, y2)),
            2.,
            stroke,
            egui::StrokeKind::Middle,
        );
    };
    match mark {
        Mark::Screen => {
            outline(-10., -8., 10., 5.);
            line(-7., -1., -4., -1.);
            line(-4., -1., -2., -4.);
            line(-2., -4., 1., 2.);
            line(1., 2., 3., -1.);
            line(3., -1., 7., -1.);
            line(0., 5., 0., 9.);
            line(-5., 9., 5., 9.);
        }
        Mark::Server => {
            for y in [-9., 1.] {
                outline(-10., y, 10., y + 8.);
                painter.circle_filled(point(-6., y + 4.), 1.4, ink);
            }
        }
        Mark::Phone => {
            outline(-6., -10., 6., 10.);
            line(-2., 7., 2., 7.);
        }
        Mark::Meter => {
            painter.circle_stroke(rect.center(), 10., stroke);
            line(0., 0., 0., -10.);
            line(0., 0., 8., 6.);
        }
        Mark::Calendar => {
            outline(-10., -7., 10., 10.);
            line(-10., -2., 10., -2.);
            for x in [-5., 5.] {
                line(x, -10., x, -5.);
            }
            line(-4., 4., -1., 7.);
            line(-1., 7., 5., 1.);
        }
        Mark::Import => {
            line(0., -10., 0., 4.);
            line(0., 4., -5., -1.);
            line(0., 4., 5., -1.);
            line(-9., 3., -9., 9.);
            line(-9., 9., 9., 9.);
            line(9., 9., 9., 3.);
        }
        Mark::Pen => {
            line(-9., 9., -8., 4.);
            line(-8., 4., 5., -9.);
            line(5., -9., 9., -5.);
            line(9., -5., -4., 8.);
            line(-4., 8., -9., 9.);
            line(0., 9., 10., 9.);
        }
    }
}

fn guide(ui: &mut Ui, mark: Mark, label: &str, explanation: &str) {
    ui.horizontal_wrapped(|ui| {
        mark_icon(ui, mark, accent(ui));
        sub(ui, label);
    });
    ui.label(RichText::new(explanation).size(15.));
    ui.add_space(2.);
}

fn options(ui: &mut Ui, cards: [(Mark, &str, &str, &str); 2]) -> Option<usize> {
    let mut choice = None;
    let wide = ui.available_width() >= 592.;
    let mut card = |ui: &mut Ui, i: usize| {
        let (mark, title, desc, button) = cards[i];
        ui.push_id(i, |ui| {
            tile(ui, |ui| {
                let top = ui.cursor().top();
                guide(ui, mark, title, desc);
                if wide {
                    ui.add_space((98. - (ui.cursor().top() - top)).max(0.));
                }
                let clicked = if matches!(mark, Mark::Server) {
                    primary(ui, button)
                } else {
                    ui.add(egui::Button::new(button).min_size(egui::vec2(72., 32.)))
                        .clicked()
                };
                if clicked {
                    choice = Some(i);
                }
            })
        });
    };
    if wide {
        ui.columns(2, |cols| {
            card(&mut cols[0], 0);
            card(&mut cols[1], 1);
        });
    } else {
        card(ui, 0);
        card(ui, 1);
    }
    choice
}

fn title(ui: &mut Ui, name: &str) {
    ui.label(RichText::new(name).size(26.).strong());
}

fn sub(ui: &mut Ui, name: impl Into<String>) {
    ui.label(RichText::new(name).size(18.).strong());
}

fn muted(ui: &mut Ui, text: impl Into<String>) {
    ui.label(RichText::new(text).size(13.).weak());
}

fn error(ui: &mut Ui, text: &str) {
    ui.colored_label(ui.visuals().error_fg_color, text);
}

fn primary(ui: &mut Ui, label: &str) -> bool {
    ui.add(
        egui::Button::new(RichText::new(label).color(Color32::WHITE).strong())
            .fill(Color32::from_rgb(16, 121, 105))
            .corner_radius(9)
            .min_size(egui::vec2(72., 32.)),
    )
    .clicked()
}

fn gauge(ui: &mut Ui, name: &str, percent: Option<f64>) {
    let value = percent.map_or_else(|| "未提供".into(), |v| format!("{v:.1}%"));
    ui.horizontal_wrapped(|ui| {
        ui.label(name);
        ui.label(RichText::new(value).strong().color(accent(ui)));
    });
    if let Some(n) = percent {
        ui.add(
            egui::ProgressBar::new((n / 100.) as f32)
                .fill(accent(ui))
                .desired_height(6.),
        );
    }
}

fn field(ui: &mut Ui, value: &mut String, hint: &str, max: usize, password: bool) {
    let widget = crate::desktop_ui::field(value)
        .hint_text(hint)
        .char_limit(max + usize::from(password))
        .desired_width(f32::INFINITY);
    if password {
        private_field(ui, widget);
    } else {
        ui.add(widget);
    }
}

fn private_field(ui: &mut Ui, widget: egui::TextEdit<'_>) {
    let mut output = widget.password(true).show(ui);
    output.state.clear_undoer();
    output.state.store(ui.ctx(), output.response.id);
}

fn json_box(ui: &mut Ui, value: &mut String, hint: &str) {
    let mut out = crate::desktop_ui::editor(value)
        .hint_text(hint)
        .char_limit(262_145)
        .desired_rows(5)
        .desired_width(f32::INFINITY)
        .show(ui);
    out.state.clear_undoer();
    out.state.store(ui.ctx(), out.response.id);
}

fn page(ui: &mut Ui, id: impl std::hash::Hash, draw: impl FnOnce(&mut Ui)) {
    crate::scroll::vertical()
        .id_salt(id)
        .auto_shrink([false, false])
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.spacing_mut().item_spacing = egui::vec2(10., 8.);
            ui.spacing_mut().interact_size.y = 34.;
            draw(ui);
            ui.add_space(16.);
        });
}

struct SuggestedScopes {
    origin: String,
    grants: Vec<String>,
}

struct Form {
    address: String,
    scan: Option<qr::Window>,
    input: String,
    mode: Mode,
    confirm: Option<Pairing>,
    allow_replacement: bool,
    error: Option<&'static str>,
    grants: Vec<String>,
    books_only: bool,
    suggestion: Option<SuggestedScopes>,
}
impl Default for Form {
    fn default() -> Self {
        Self {
            address: String::new(),
            scan: None,
            input: String::new(),
            mode: Mode::default(),
            confirm: None,
            allow_replacement: false,
            error: None,
            grants: Vec::new(),
            books_only: false,
            suggestion: None,
        }
    }
}

impl Form {
    // Called once on explicit replacement, never on refresh or first pairing.
    fn replacement(read: &Credentials, report: Option<&Report>) -> Self {
        let Some(grants) = report.and_then(|r| r.defaults_for(read)) else {
            return Self::default();
        };
        Self {
            address: read.address().to_owned(),
            grants: grants.to_vec(),
            suggestion: Some(SuggestedScopes {
                origin: read.address().to_owned(),
                grants: grants.to_vec(),
            }),
            ..Self::default()
        }
    }

    fn discard_foreign_suggestion(&mut self) {
        let Some(suggestion) = &self.suggestion else {
            return;
        };
        let matches_origin =
            |raw: &str| gateway::origin(raw).is_ok_and(|url| url == suggestion.origin);
        if self.mode == Mode::Pair
            && matches_origin(&self.address)
            && self
                .input
                .trim()
                .split_once('\n')
                .is_none_or(|(line, _)| matches_origin(line))
        {
            return;
        }
        self.suggestion = None;
        self.grants.clear();
        self.books_only = false;
        self.confirm = None;
        self.allow_replacement = false;
    }

    fn scopes(&mut self, ui: &mut Ui) {
        ui.horizontal_wrapped(|ui| {
            ui.label("只读范围");
            if let Some(suggestion) = &self.suggestion {
                if ui
                    .add_enabled(!self.books_only, egui::Button::new("全选"))
                    .clicked()
                {
                    self.grants.clone_from(&suggestion.grants);
                }
            }
            if ui.button("清空").clicked() {
                self.grants.clear();
                self.books_only = false;
            }
            if ui.checkbox(&mut self.books_only, "只申请书籍").changed() {
                self.grants.clear();
            }
        });
        if self.books_only {
            muted(
                ui,
                "需手机生成同类配对码。旧网关不支持时保留原连接。配对后到书房申请一本原书。",
            );
            return;
        }
        if self.suggestion.is_some() {
            muted(
                ui,
                "可改选此网关建议的范围。全选仅包含下列项目，兑换前原授权不变。",
            );
        } else {
            muted(ui, "请按手机所选范围逐项勾选。节点管理没有桌面接口。");
        }
        ui.horizontal_wrapped(|ui| {
            for (key, label) in GRANTS {
                if self
                    .suggestion
                    .as_ref()
                    .is_some_and(|s| !s.grants.iter().any(|g| g == key))
                {
                    continue;
                }
                let enabled =
                    !gateway::requires_monitor(key) || self.grants.iter().any(|g| g == "monitor");
                let mut checked = self.grants.iter().any(|g| g == key);
                if ui
                    .add_enabled(enabled, egui::Checkbox::new(&mut checked, label))
                    .on_disabled_hover_text("请先勾选「设备负载」")
                    .changed()
                {
                    if checked {
                        self.grants.push(key.to_owned());
                        self.grants.sort();
                    } else {
                        self.grants.retain(|g| {
                            g != key && (key != "monitor" || !gateway::requires_monitor(g))
                        });
                    }
                }
            }
        });
    }

    // The legacy gateway rotates its one read-only credential on redemption.
    // A collector registration or validation of an existing token never does.
    fn can_submit(&self) -> bool {
        self.confirm.as_ref().is_some_and(|p| {
            self.mode == p.mode && (p.mode != Mode::Pair || self.allow_replacement)
        })
    }

    fn ui(&mut self, ui: &mut Ui) -> Option<Pairing> {
        let mut submit = false;
        if let Some(pair) = &self.confirm {
            let books_only = pair.books_only();
            sub(ui, "核对授权");
            ui.label(RichText::new(&pair.origin).strong().color(accent(ui)));
            match self.mode {
                Mode::Pair if books_only => {
                    ui.label("只申请书籍。不会获取监控、音乐、书目或阅读进度。每本原书都要在手机另行批准。");
                    ui.checkbox(
                        &mut self.allow_replacement,
                        "确认配对成功后替换本机保存的连接",
                    );
                }
                Mode::Pair => {
                    let labels = pair.grant_labels();
                    if !labels.is_empty() {
                        ui.label(format!("本次申请 · {labels}"));
                    }
                    error(
                        ui,
                        "新服务器按本设备选择的只读范围授权，其他设备互不影响；旧版网关仍只保留一个桌面只读授权，兑换新码后原设备将失效。",
                    );
                    ui.checkbox(&mut self.allow_replacement, "允许替换此网关的旧只读授权");
                    if ui.link("保留旧授权，改用已有只读令牌").clicked() {
                        self.address = pair.origin.clone();
                        self.mode = Mode::Token;
                        self.confirm = None;
                        self.allow_replacement = false;
                        self.discard_foreign_suggestion();
                        return None;
                    }
                }
                Mode::Join => {
                    ui.label("仅登记这台电脑。上报负载需另外开启，未开启时不会上传。");
                }
                Mode::Token => {
                    ui.label("只向此网关查询一次。验证成功后将替换本机保存的只读连接。");
                }
            }
            ui.horizontal_wrapped(|ui| {
                let label = match self.mode {
                    Mode::Token => "验证并保存",
                    Mode::Pair if books_only => "确认只申请书籍",
                    Mode::Pair => "替换授权并兑换",
                    Mode::Join => "确认登记",
                };
                submit = ui
                    .add_enabled_ui(self.can_submit(), |ui| primary(ui, label))
                    .inner;
                if ui.button("重新填写").clicked() {
                    self.confirm = None;
                    self.allow_replacement = false;
                }
            });
        } else {
            ui.horizontal_wrapped(|ui| {
                if self.mode == Mode::Join {
                    sub(ui, "登记这台电脑");
                } else {
                    for (mode, label) in [(Mode::Pair, "手机配对码"), (Mode::Token, "已有只读令牌")]
                    {
                        if ui.selectable_value(&mut self.mode, mode, label).changed() {
                            self.input.clear();
                            self.error = None;
                        }
                    }
                }
            });
            muted(
                ui,
                match self.mode {
                    Mode::Pair => "在手机「连接设备」生成配对码，选择相同权限。15 分钟内有效。",
                    Mode::Token => {
                        "只填写已保存的桌面只读令牌。旧版网关重新签发会让原电脑的授权失效。"
                    }
                    Mode::Join => {
                        "手机设备管理 → 添加监控设备。这里使用主机配对码，与只读码用途不同。"
                    }
                },
            );
            ui.strong("网关地址");
            field(ui, &mut self.address, "https://…  网关地址", 1024, false);
            if self.mode == Mode::Token {
                ui.strong("只读令牌");
                field(ui, &mut self.input, "43 位桌面只读令牌", 128, true);
            } else {
                ui.strong("配对码");
                private_field(
                    ui,
                    crate::desktop_ui::editor(&mut self.input)
                        .hint_text("20 位配对码，或地址与配对码两行")
                        .desired_rows(2)
                        .desired_width(f32::INFINITY)
                        .char_limit(1201),
                );
            }
            self.discard_foreign_suggestion();
            if self.mode == Mode::Pair {
                self.scopes(ui);
            }
            if let Some(msg) = self.error {
                error(ui, msg);
            }
            let can_check = self.mode != Mode::Pair || self.books_only == self.grants.is_empty();
            if !can_check {
                muted(ui, "请选择只读范围，或单独选择「只申请书籍」。");
            }
            if ui
                .add_enabled_ui(can_check, |ui| primary(ui, "核对地址"))
                .inner
            {
                let parsed = if self.mode == Mode::Pair {
                    Pairing::new_scoped(&self.address, &self.input, self.mode, &self.grants)
                } else {
                    Pairing::new(&self.address, &self.input, self.mode)
                };
                match parsed {
                    Ok(pair) => {
                        self.confirm = Some(pair);
                        self.allow_replacement = false;
                        self.input.clear();
                        self.error = None;
                    }
                    Err(msg) => self.error = Some(msg),
                }
            }
        }
        if submit && self.can_submit() {
            self.allow_replacement = false;
            self.confirm.take()
        } else {
            None
        }
    }
}

enum Outcome {
    Connected(Credentials, Option<Report>, Option<gateway::Access>),
    Updated(Report),
    Uploaded,
}

#[derive(Default)]
pub struct Devices {
    nas: Option<nas::Panel>,
    online: Option<panels::Panel>,
    loaded: bool,
    blocked: bool,
    read: Option<Credentials>,
    agent: Option<Credentials>,
    report: Option<Report>,
    form: Option<Form>,
    forget: Option<bool>,
    work: Option<Job<Outcome>>,
    pairing: bool,
    uploading: bool,
    revoked: bool,
    problem: Option<&'static str>,
    auto_read: bool,
    next_read: Option<Instant>,
    auto_upload: bool,
    share_counters: bool,
    next_upload: Option<Instant>,
    last_upload: Option<i64>,
    meter: Meter,
    insights: Insights,
    host_filters: monitor::Filters,
}

impl Devices {
    pub(crate) fn renewals(&self) -> Vec<(&'static str, String, Option<chrono::NaiveDate>)> {
        self.report
            .iter()
            .flat_map(|r| r.nodes.iter())
            .map(|n| ("设备", n.name.clone(), None))
            .collect()
    }

    pub(crate) fn pairing(&self) -> bool {
        self.pairing || self.scanning()
    }
    fn restore(&mut self, store: &mut Store) -> Result<()> {
        self.loaded = true;
        // The live gateway snapshot never survives restart or a disabled module.
        store.remove(CODEX_CACHE);
        for (key, collector) in [(READ_KEY, false), (AGENT_KEY, true)] {
            if let Some(keys) = load::<Credentials>(store, key)? {
                if matches!(keys, Credentials::Agent { .. }) != collector || keys.checked().is_err()
                {
                    return Err(READ_ERROR);
                }
                if collector {
                    self.agent = Some(keys);
                } else {
                    self.read = Some(keys);
                }
            }
        }
        Ok(())
    }

    fn refresh(&mut self, store: &Store, ctx: &egui::Context) {
        if self.revoked || self.blocked {
            return;
        }
        let Some(keys) = self.read.clone() else {
            return;
        };
        if self.work.is_some() {
            return;
        }
        self.next_read = Some(Instant::now() + Duration::from_secs(30));
        self.problem = None;
        self.uploading = false;
        self.work = Some(Job::network(store, ctx, async move {
            keys.fetch().await.map(Outcome::Updated)
        }));
    }

    fn report_now(&mut self, store: &Store, ctx: &egui::Context) {
        let (Some(keys), Some(sample)) = (self.agent.clone(), self.meter.latest().cloned()) else {
            return;
        };
        if self.work.is_some() {
            return;
        }
        let sample = sample.for_report(self.share_counters);
        self.uploading = true;
        self.next_upload = Some(Instant::now() + Duration::from_secs(10));
        self.problem = None;
        self.work = Some(Job::network(store, ctx, async move {
            keys.upload(&sample).await?;
            Ok(Outcome::Uploaded)
        }));
    }

    fn apply(&mut self, store: &mut Store, mut report: Report) -> Result<()> {
        report.checked()?;
        if self.revoked || !self.insights.accepts(&report) {
            return Err(net::REVOKED);
        }
        report.received = Some(Instant::now());
        if let Some(old) = self.report.as_ref() {
            if old.grants == report.grants {
                if report.generated_at < old.generated_at {
                    return Err("忽略较早的监控报告，保留上次采样");
                }
                if report.generated_at == old.generated_at {
                    report.received = old.received;
                }
                // Never merge across authorization changes, missing hosts or
                // different metric timestamps. An explicit offline event wins.
                for h in &mut report.nodes {
                    if let Some(previous) = old.nodes.iter().find(|p| p.id == h.id) {
                        if h.measured_at.is_some()
                            && h.measured_at < previous.measured_at
                            && h.status.as_deref() != Some("offline")
                        {
                            *h = previous.clone();
                        }
                    }
                }
                for q in &mut report.subscriptions {
                    if let Some(previous) = old.subscriptions.iter().find(|p| p.id == q.id) {
                        if q.measured_at < previous.measured_at {
                            *q = previous.clone();
                        }
                    }
                }
            }
        }
        self.insights.record(store, self.read.as_ref(), &report);
        if let Some(panel) = self
            .online
            .as_mut()
            .filter(|panel| !panel.permitted(&report))
        {
            panel.cancel();
        }
        store.remove(CODEX_CACHE);
        let codex = report
            .subscriptions
            .iter()
            .find(|s| s.id == "codex-local")
            .cloned();
        if let Some(sub) = codex {
            ai::cache_remote(store, &sub, report.reference(), false)?;
        }
        self.report = Some(report);
        Ok(())
    }

    fn revoke_read(&mut self, store: &mut Store) {
        self.online = None;
        self.auto_read = false;
        self.next_read = None;
        if self
            .form
            .as_ref()
            .is_some_and(|form| form.suggestion.is_some() || form.scan.is_some())
        {
            self.form = None;
        }
        if !self.uploading {
            self.work = None;
        }
        self.report = None;
        self.insights.clear(store);
        self.host_filters.reset();
        self.revoked = true;
        self.read = None;
        store.remove(ON_OPEN);
        store.remove(CODEX_CACHE);
        // Forget just this denied bearer. Keep the separate collector binding.
        if store
            .set_secret(READ_KEY, None)
            .and_then(|_| store.flush())
            .is_err()
        {
            self.blocked = true;
        }
    }

    fn complete(
        &mut self,
        ctx: &egui::Context,
        cx: &mut Context<'_>,
        outcome: Result<Outcome>,
    ) -> Result<()> {
        let pairing = std::mem::take(&mut self.pairing);
        let uploading = std::mem::take(&mut self.uploading);
        let result = match outcome {
            Ok(Outcome::Updated(report)) => {
                if self.revoked || !self.loaded || self.read.is_none() {
                    return Err(net::REVOKED);
                }
                self.apply(cx.store, report)
            }
            Err(error) => Err(error),
            Ok(Outcome::Uploaded) => {
                self.last_upload = Some(now());
                Ok(())
            }
            Ok(Outcome::Connected(keys, report, access)) => {
                let agent = matches!(keys, Credentials::Agent { .. });
                keys.checked()?;
                let raw = Zeroizing::new(serde_json::to_string(&keys).map_err(|_| SAVE_ERROR)?);
                cx.store
                    .install(|draft| {
                        draft.set_secret(
                            if agent { AGENT_KEY } else { READ_KEY },
                            Some(raw.as_str()),
                        )?;
                        if !agent {
                            draft.remove(CODEX_CACHE);
                            Insights::stage_access(draft, &keys, access)?;
                        }
                        Ok(())
                    })
                    .map_err(|_| {
                        "未能保存授权，请先在手机核对登记状态。已兑换的配对码不能再次使用"
                    })?;
                self.form = None;
                if agent {
                    self.agent = Some(keys);
                    self.share_counters = false;
                    self.auto_upload = false;
                    self.last_upload = None;
                    cx.notice = Some("已登记，尚未上传本机负载".into());
                } else {
                    // Replace visible data only after secure storage succeeds.
                    self.online = None;
                    self.report = None;
                    self.auto_read = false;
                    self.insights.reset();
                    self.host_filters.reset();
                    self.read = Some(keys);
                    self.insights.restore(cx.store, self.read.as_ref());
                    self.revoked = false;
                    cx.notice = Some("只读连接已保存".into());
                    if let Some(report) = report {
                        self.apply(cx.store, report)?;
                    } else {
                        self.refresh(cx.store, ctx);
                    }
                }
                Ok(())
            }
        };
        if let Err(error) = result {
            if !pairing {
                if uploading {
                    self.auto_upload = false;
                } else if error == net::REVOKED {
                    self.revoke_read(cx.store);
                } else {
                    self.auto_read = false;
                    if let Some(r) = &mut self.report {
                        r.cached = true;
                        if let Some(q) = r.subscriptions.iter().find(|q| q.id == "codex-local") {
                            ai::cache_remote(cx.store, q, r.reference(), true)?;
                        }
                    }
                }
            }
        }
        result
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.loaded {
            self.problem = self.restore(cx.store).err();
            self.blocked = self.problem.is_some();
            self.insights.restore(cx.store, self.read.as_ref());
            if !self.blocked && self.read.is_some() && cx.store.get::<bool>(ON_OPEN) == Some(true) {
                self.refresh(cx.store, ctx);
            }
        }
        self.meter.tick(ctx);
        if let Some(done) = Job::poll(&mut self.work) {
            if let Some(panel) = &mut self.online {
                panel.verifying = false;
            }
            self.problem = self.complete(ctx, cx, done).err();
        }
        if !self.blocked && !self.revoked && !self.pairing() {
            if let Err(e) = self.insights.tick(ctx, cx, self.read.as_ref()) {
                if !self.uploading {
                    self.work = None;
                }
                self.revoke_read(cx.store);
                self.problem = Some(e);
            }
        }
        if !self.meter.running() {
            self.share_counters = false;
            self.auto_upload = false;
        }
        if self.work.is_none() && self.form.is_none() && self.forget.is_none() {
            let due = |when: Option<Instant>| when.is_none_or(|at| Instant::now() >= at);
            if self.auto_read && due(self.next_read) {
                self.refresh(cx.store, ctx);
            }
            if self.auto_upload && due(self.next_upload) {
                self.report_now(cx.store, ctx);
            }
        }
        if self.auto_read || self.auto_upload || self.work.is_some() {
            ctx.request_repaint_after(Duration::from_secs(1));
        }
        let (heading, detail) = if let Some(report) = &self.report {
            let time = report.reference();
            let count = report.nodes.iter().filter(|n| n.live(time)).count();
            if count > 0 {
                ctx.request_repaint_after(Duration::from_secs(2));
            }
            (
                if report.cached {
                    "上次采样 · 缓存已过期".into()
                } else if report.nodes.is_empty() {
                    "网关已连接".into()
                } else {
                    format!("{count} / {} 台在线", report.nodes.len())
                },
                format!("只读采样 · {}", stamp(report.generated_at)),
            )
        } else if let Some(sample) = self.meter.latest() {
            (
                format!("本机 CPU  {:.0}%", sample.cpu),
                format!("内存 {:.0}%", sample.memory),
            )
        } else if self.read.is_some() || self.revoked {
            (
                "只读监控".into(),
                if self.revoked {
                    "需重新授权"
                } else {
                    "打开后手动查询"
                }
                .into(),
            )
        } else {
            ("查看本机负载".into(), "也可连接手机网关".into())
        };
        summary(cx.store, "devices", heading, detail);
    }

    pub(crate) fn leave_gateway(&mut self) {
        self.nas = None;
        self.leave_online();
        if self.scanning() {
            self.form = None;
        }
    }

    pub fn back(&mut self) -> bool {
        if self.leave_online() {
            return true;
        }
        if let Some(panel) = &mut self.nas {
            if !panel.back() {
                self.leave_gateway();
            }
            return true;
        }
        if self.pairing {
            return false;
        }
        self.form.take().is_some()
            || self.forget.take().is_some()
            || self.insights.back()
            || self.host_filters.reset()
    }

    pub fn deactivate(&mut self, cx: &mut Context<'_>) {
        crate::pages::music::delivery::invalidate();
        if self.pairing {
            cx.notice = Some("配对已中止，服务器可能已兑换配对码，请在手机核对".into());
        }
        cx.store.remove(CODEX_CACHE);
        *self = Self::default();
    }

    fn disconnect(&mut self, store: &mut Store, agent: bool) -> Result<()> {
        if !agent {
            self.online = None;
            if !self.uploading {
                self.work = None;
            }
            self.next_read = None;
            store.remove(CODEX_CACHE);
            store.remove(ON_OPEN);
        }
        save::<Credentials>(store, if agent { AGENT_KEY } else { READ_KEY }, None)?;
        self.forget = None;
        if agent {
            self.agent = None;
            self.share_counters = false;
            self.last_upload = None;
            self.auto_upload = false;
        } else {
            self.auto_read = false;
            self.read = None;
            self.insights.clear(store);
            self.host_filters.reset();
            self.report = None;
            self.revoked = false;
        }
        Ok(())
    }

    fn connections(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if let Some(form) = &mut self.form {
            if let Some(pair) = form.ui(ui) {
                if cx.store.flush().is_err() {
                    self.problem = Some(SAVE_ERROR);
                    form.confirm = Some(pair);
                } else {
                    self.pairing = true;
                    self.problem = None;
                    self.work = Some(Job::network(cx.store, ui.ctx(), async move {
                        let (keys, report, access) = pair.redeem().await?;
                        Ok(Outcome::Connected(keys, report, access))
                    }));
                }
            }
            if !self.pairing {
                let mut cancel = false;
                ui.horizontal_wrapped(|ui| {
                    if form.mode != Mode::Join
                        && form.confirm.is_none()
                        && ui.link("改用扫码").clicked()
                    {
                        form.switch_to_scan();
                    }
                    cancel = ui.button("取消").clicked();
                });
                if cancel {
                    self.form = None;
                }
            }
            return;
        }
        if let Some(agent) = self.forget {
            sub(
                ui,
                if agent {
                    "忘记本机上报授权？"
                } else {
                    "忘记只读连接？"
                },
            );
            ui.label("只删除本地保存的凭据。请在手机上另行撤销服务器授权。");
            ui.horizontal_wrapped(|ui| {
                if ui.button("确认忘记").clicked() {
                    self.problem = self.disconnect(cx.store, agent).err();
                }
                if ui.button("取消").clicked() {
                    self.forget = None;
                }
            });
            return;
        }
        if ui.available_width() >= 776. {
            ui.columns(2, |cols| {
                self.read_connection(&mut cols[0], cx);
                self.report_connection(&mut cols[1], cx);
            });
        } else {
            self.read_connection(ui, cx);
            ui.separator();
            self.report_connection(ui, cx);
        }
    }

    fn read_connection(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        ui.horizontal_wrapped(|ui| {
            sub(ui, "服务器只读监控");
            if self.read.is_some() {
                if self.report.is_none() && primary(ui, "刷新") {
                    self.refresh(cx.store, ui.ctx());
                }
                ui.checkbox(&mut self.auto_read, "本次每 30 秒刷新");
                let mut on_open = cx.store.get::<bool>(ON_OPEN).unwrap_or_default();
                if ui.checkbox(&mut on_open, "启动时查询").changed() {
                    if let Err(e) = cx.store.put(ON_OPEN, &on_open) {
                        cx.notice = Some(e);
                    }
                }
            } else if primary(ui, "连接设备") {
                self.form = Some(Form::connect(None, self.agent.as_ref(), None));
            }
        });
        if let Some(keys) = &self.read {
            ui.label(keys.address());
            ui.horizontal_wrapped(|ui| {
                if ui.button("更换授权").clicked() {
                    self.form = Some(Form::connect(Some(keys), None, self.report.as_ref()));
                }
                if ui.button("忘记只读连接").clicked() {
                    self.forget = Some(false);
                }
            });
            muted(ui, "更换授权时，在手机上重新选择权限。");
        } else {
            muted(ui, "用手机扫码确认，也可以输入配对码。");
        }
    }

    fn report_connection(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        ui.horizontal_wrapped(|ui| {
            sub(ui, "向手机上报");
            if self.agent.is_none() && ui.button("登记这台电脑").clicked() {
                self.form = Some(Form {
                    mode: Mode::Join,
                    ..Form::default()
                });
            }
        });
        if let Some(keys) = &self.agent {
            ui.label(keys.address());
            muted(
                ui,
                "默认只上报 CPU、核心数、内存和磁盘用量、收发速率与运行时间。不会传送文件或程序名称。",
            );
            let ready = self.meter.latest().is_some_and(meter::Sample::complete);
            ui.add_enabled_ui(ready && !self.uploading, |ui| {
                ui.checkbox(
                    &mut self.share_counters,
                    "本次上报附带累计收发字节，用于计算今日流量",
                );
            });
            if !ready {
                muted(ui, "请先开始本地采样，等待读数齐全。");
            }
            ui.horizontal_wrapped(|ui| {
                ui.add_enabled_ui(ready, |ui| {
                    if ui.button("上报一次").clicked() {
                        self.report_now(cx.store, ui.ctx());
                    }
                    ui.checkbox(&mut self.auto_upload, "本次每 10 秒上报");
                });
                if ui.button("忘记上报授权").clicked() {
                    self.forget = Some(true);
                }
            });
            if let Some(time) = self.last_upload {
                muted(ui, format!("上次确认  {}", stamp(time)));
            }
        } else {
            muted(ui, "用「添加监控设备」的主机码单独授权，不影响已有 Mac。");
        }
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if self.scanning() {
            self.scan_ui(ui, cx);
            return;
        }
        if self.online.is_some() {
            self.online_ui(ui, cx.store, cx.query);
            return;
        }
        if let Some(panel) = &mut self.nas {
            if panel.show(ui, cx.store) {
                self.leave_gateway();
            }
            return;
        }
        page(
            ui,
            (
                "devices",
                self.form.is_some() || self.forget.is_some(),
                self.insights.view.clone(),
            ),
            |ui| {
                let show_dashboard = self.form.is_none() && self.forget.is_none();
                if show_dashboard && self.insights.view != View::List {
                    if self.insights.subpage(ui, cx, self.report.as_ref())
                        && self.work.is_none()
                        && !self.blocked
                    {
                        self.refresh(cx.store, ui.ctx())
                    }
                    if let Some(e) = self.problem {
                        error(ui, e)
                    }
                    return;
                }
                if let Some(report) = self.report.as_ref().filter(|_| show_dashboard) {
                    let enabled = self.read.is_some() && self.work.is_none() && !self.blocked;
                    if monitor::heading(ui, report.generated_at, enabled) {
                        self.refresh(cx.store, ui.ctx());
                    }
                } else {
                    title(ui, "设备监控");
                }
                if let Some(message) = self.problem {
                    error(ui, message);
                }
                if self.form.is_none() && self.forget.is_none() {
                    ui.horizontal_wrapped(|ui| {
                        self.insights.shortcuts(ui);
                        if ui
                            .button("飞牛网关")
                            .on_hover_text("独立登录，查看线路与 Docker 容器")
                            .clicked()
                        {
                            self.nas = Some(nas::Panel::new(read_origin(cx.store)));
                        }
                    });
                    self.panel_links(ui, "", false);
                }
                if self.work.is_some() {
                    ui.horizontal_wrapped(|ui| {
                        ui.spinner();
                        if self.pairing {
                            ui.label("正在验证授权，请勿退出…");
                        } else {
                            ui.label(if self.uploading {
                                "正在上报…"
                            } else {
                                "正在刷新…"
                            });
                            if ui.button("停止").clicked() {
                                self.auto_read = false;
                                self.auto_upload = false;
                                self.work = None;
                                if self.uploading {
                                    self.problem = Some("上报可能已经送达，未收到确认");
                                }
                                self.uploading = false;
                            }
                        }
                    });
                }
                if show_dashboard {
                    self.insights.subpage(ui, cx, self.report.as_ref());
                    ui.add_enabled_ui(!self.uploading, |ui| {
                        let unpaired =
                            self.read.is_none() && self.agent.is_none() && self.report.is_none();
                        self.meter
                            .ui(ui, cx.store.dir(), cx.store.is_preview(), unpaired)
                    });
                    if let Some(report) = &self.report {
                        if let Some(id) = monitor::dashboard(
                            ui,
                            cx,
                            report,
                            &self.insights,
                            &mut self.host_filters,
                        ) {
                            self.insights.go(View::Device(id));
                        }
                    }
                }
                if self.form.is_none()
                    && self.forget.is_none()
                    && self.read.is_none()
                    && self.agent.is_none()
                    && self.report.is_none()
                    && !self.blocked
                    && self.work.is_none()
                {
                    if let Some(index) = options(
                        ui,
                        [
                            (
                                Mark::Server,
                                "查看其他设备",
                                "用手机扫码，选择这台电脑可查看的内容。",
                                "连接设备",
                            ),
                            (
                                Mark::Phone,
                                "在手机上查看本机",
                                "在手机选择「添加监控设备」获取主机码。登记后可单独开启上报。",
                                "登记这台电脑",
                            ),
                        ],
                    ) {
                        self.form = Some(if index == 0 {
                            Form::connect(None, None, None)
                        } else {
                            Form {
                                mode: Mode::Join,
                                ..Form::default()
                            }
                        });
                    }
                    return;
                }
                tile(ui, |ui| {
                    ui.add_enabled_ui(self.work.is_none() && !self.blocked, |ui| {
                        self.connections(ui, cx)
                    });
                });
            },
        );
    }
}

#[cfg(test)]
mod tests;

#[test]
fn first_launch_guides_fit_both_shell_widths_and_hide_empty_totals() {
    let ctx = tests::ui_context();
    let mut store = Store::memory();
    let mut cx = tests::context(&mut store);
    let mut devices = Devices::default();
    let mut ai = Ai::default();
    let mut nodes = Nodes::default();
    devices.tick(&ctx, &mut cx);
    ai.tick(&ctx, &mut cx);
    nodes.tick(&ctx, &mut cx);
    for module in ["devices", "ai", "nodes"] {
        assert!(!cx.store.get_summary(module).unwrap().0.starts_with('0'));
    }
    for width in [330., 610., 660., 1008.] {
        tests::layout(&ctx, width, |ui| devices.ui(ui, &mut cx));
        tests::layout(&ctx, width, |ui| ai.ui(ui, &mut cx));
        tests::layout(&ctx, width, |ui| nodes.ui(ui, &mut cx));
    }
    assert!(cx.store.pending().is_empty() && devices.work.is_none());
}

#[test]
fn replacing_legacy_read_access_is_optional_and_specific_to_one_exchange() {
    let ctx = tests::ui_context();
    let mut form = Form::default();
    assert!(
        form.grants.is_empty(),
        "new read-only issuance must default to no grants"
    );
    assert!(!form.books_only);
    let pair =
        |mode| Pairing::new("https://device.example.invalid", &"A".repeat(20), mode).unwrap();
    form.confirm = Some(pair(Mode::Pair));
    assert!(!form.can_submit());
    for width in [330., 660., 1008.] {
        tests::layout(&ctx, width, |ui| assert!(form.ui(ui).is_none()));
        assert!(!form.allow_replacement && !form.can_submit());
    }
    let click = click_form(&ctx);
    click(&mut form, "替换授权并兑换");
    assert!(form.confirm.is_some() && !form.can_submit());
    click(&mut form, "允许替换此网关的旧只读授权");
    assert!(form.can_submit());
    click(&mut form, "保留旧授权，改用已有只读令牌");
    assert!(form.confirm.is_none() && !form.allow_replacement && !form.can_submit());
    assert!(form.mode == Mode::Token && form.input.is_empty());
    assert_eq!(form.address, "https://device.example.invalid");
    form.confirm = Some(
        Pairing::new(
            "https://device.example.invalid",
            &"A".repeat(43),
            Mode::Token,
        )
        .unwrap(),
    );
    assert!(form.can_submit());
    form.mode = Mode::Join;
    form.confirm = Some(pair(Mode::Join));
    assert!(form.can_submit());
}

// Drive the form itself. No HTTP client or session is involved.
#[cfg(test)]
fn click_form(ctx: &egui::Context) -> impl Fn(&mut Form, &str) + '_ {
    move |form, label| {
        let frame = |form: &mut Form, events| {
            ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(660., 600.),
                    )),
                    events,
                    focused: true,
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| assert!(form.ui(ui).is_none()));
                },
            )
        };
        let pos = frame(form, vec![])
            .shapes
            .into_iter()
            .find_map(|shape| match shape.shape {
                egui::Shape::Text(text) if text.galley.text() == label => {
                    Some(text.visual_bounding_rect().center())
                }
                _ => None,
            })
            .unwrap();
        for pressed in [true, false] {
            frame(
                form,
                vec![
                    egui::Event::PointerMoved(pos),
                    egui::Event::PointerButton {
                        pos,
                        pressed,
                        button: egui::PointerButton::Primary,
                        modifiers: egui::Modifiers::NONE,
                    },
                ],
            );
        }
    }
}
