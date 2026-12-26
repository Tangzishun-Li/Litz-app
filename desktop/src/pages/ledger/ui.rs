use super::*;
mod forecast;
mod home;
mod input_form;
mod insights;
mod manager;
mod transactions;
mod wealth;
use egui::{vec2, Align2, Button, Color32, FontId, Frame, RichText, Sense, TextEdit, Ui};
use std::collections::BTreeSet;
pub(super) use wealth::Wealth;

/// Data-only summaries live in the current page session. Never persist them in egui memory.
#[derive(Default)]
pub struct LocalCache {
    overview: Option<home::Overview>,
    analysis: Option<insights::Analysis>,
    calendar: Option<insights::Calendar>,
    forecast: Option<forecast::Forecast>,
    transactions: Option<transactions::Matches>,
}

fn named(icon: &str, name: &str) -> String {
    if icon.is_empty() || name.contains(icon) {
        name.to_owned()
    } else {
        format!("{icon}  {name}")
    }
}

const TEAL: Color32 = Color32::from_rgb(16, 121, 105);
const SEA: Color32 = Color32::from_rgb(99, 217, 185);
const CLAY: Color32 = Color32::from_rgb(190, 94, 44);
const GOLD: Color32 = Color32::from_rgb(248, 180, 108);

fn ink(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        SEA
    } else {
        TEAL
    }
}
fn expense(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        GOLD
    } else {
        CLAY
    }
}
pub(super) fn muted(ui: &mut Ui, text: impl Into<String>) {
    ui.label(RichText::new(text.into()).size(13.).weak());
}
pub(super) fn title(ui: &mut Ui, text: impl Into<String>) {
    ui.label(RichText::new(text.into()).size(18.).strong());
}
pub(super) fn button(ui: &mut Ui, label: &str) -> bool {
    ui.add(Button::new(label).min_size(vec2(0., 30.))).clicked()
}
pub(super) fn primary(ui: &mut Ui, label: &str) -> bool {
    ui.add(
        Button::new(RichText::new(label).strong().color(Color32::WHITE))
            .fill(TEAL)
            .min_size(vec2(0., 34.))
            .corner_radius(10),
    )
    .clicked()
}
pub(super) fn card(ui: &mut Ui, content: impl FnOnce(&mut Ui)) {
    let fill = if ui.visuals().dark_mode {
        ui.visuals().faint_bg_color
    } else {
        Color32::WHITE
    };
    Frame::new()
        .fill(fill)
        .corner_radius(16)
        .inner_margin(16)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            content(ui);
        });
}
// egui retains the undo stack even for password fields. Do not resurrect an old
// token, service address or private draft after switching accounts or pages.
fn private_edit(ui: &mut Ui, edit: TextEdit<'_>) -> egui::Response {
    let mut output = edit.show(ui);
    output.state.clear_undoer();
    output.state.store(ui.ctx(), output.response.id);
    output.response
}
pub(super) fn input(ui: &mut Ui, name: &str, s: &mut String, hint: &str, limit: usize) {
    muted(ui, name);
    private_edit(
        ui,
        TextEdit::singleline(s)
            .hint_text(hint)
            .desired_width(ui.available_width())
            .char_limit(limit),
    );
}
pub(super) fn select(
    ui: &mut Ui,
    name: &str,
    selected: &mut String,
    options: &[(String, String)],
    empty: &str,
) {
    muted(ui, name);
    let label = options
        .iter()
        .find(|(id, _)| id == selected)
        .map_or(empty, |(_, label)| label);
    egui::ComboBox::from_id_salt(name)
        .width(ui.available_width())
        .truncate()
        .selected_text(label)
        .show_ui(ui, |ui| {
            ui.selectable_value(selected, String::new(), empty);
            for (id, label) in options {
                ui.selectable_value(selected, id.clone(), label);
            }
        });
}
pub(super) fn pair(ui: &mut Ui, name: &str, value: &str) {
    ui.horizontal_wrapped(|ui| {
        muted(ui, name);
        ui.label(value);
    });
}

impl Ledger {
    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Host<'_>) {
        if !self.ready {
            self.tick(ui.ctx(), cx);
        }
        #[cfg(windows)]
        if self.privacy.blocked() {
            self.privacy.ui(ui);
            return;
        }
        let mut action = Action::None;
        let busy = self.worker.is_some();
        let id = (
            self.sheet,
            self.desk.panel,
            self.local.id.clone(),
            self.loaded.as_ref().map(|v| (v.query.tab, v.window.month)),
            self.cloud_ops.scroll_id(),
        );
        crate::scroll::vertical()
            .id_salt(("ledger", id))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing.y = 10.;
                ui.horizontal_wrapped(|ui| {
                    if self.sheet != Sheet::Main && !busy && button(ui, "返回") {
                        action = Action::Back;
                    }
                    ui.label(RichText::new("蜜蜂记账").size(26.).strong());
                    #[cfg(windows)]
                    if self.protected() && !busy && button(ui, "立即锁定") {
                        self.lock_now();
                    }
                    if busy {
                        ui.spinner();
                        if button(ui, "取消请求") {
                            action = Action::Cancel;
                        }
                    }
                });
                #[cfg(windows)]
                if self.privacy.blocked() {
                    ui.ctx().request_repaint();
                    return;
                }
                if let Some(e) = self.error {
                    ui.colored_label(ui.visuals().error_fg_color, e);
                }
                if let Some(info) = self.status {
                    ui.colored_label(ink(ui), info);
                }
                if self.locked {
                    muted(ui, "资料已保留。请检查存储后离开并重新进入。");
                    return;
                }
                if self.sheet == Sheet::Exchange {
                    if !matches!(action, Action::Back) {
                        self.exchange_ui(ui, cx.store);
                        if self.sheet == Sheet::Exchange
                            && !self.synthetic
                            && !self.local.private
                            && self.current().is_ok_and(|v| v.context.is_none())
                        {
                            self.attachments_ui(ui, cx.store);
                        }
                    }
                    return;
                }
                if self.cloud_controls(ui, cx.store) {
                    return;
                }
                let Some(view) = self.loaded.as_deref() else {
                    return;
                };
                let pending = self.saved.as_ref().and_then(|s| s.pending.as_ref());
                ui.add_enabled_ui(!busy, |ui| {
                    if pending.is_some() && self.sheet != Sheet::Pending {
                        ui.horizontal_wrapped(|ui| {
                            if button(ui, "有一笔待核对") {
                                action = Action::Pending;
                            }
                            muted(ui, "核对前暂停云端记账和更换连接。");
                        });
                    }
                    match self.sheet {
                        Sheet::Exchange => {}
                        Sheet::Tools => operations::draw(
                            ui,
                            &mut self.form.tools,
                            &self.local,
                            &self.library,
                            &mut action,
                        ),
                        Sheet::Manage => {
                            manager::editor(ui, &mut self.desk, &self.local, &mut action)
                        }
                        Sheet::Main if view.context.is_none() => {
                            home::workspace(
                                ui,
                                view,
                                &self.local,
                                &self.library,
                                &mut self.desk,
                                &mut self.form,
                                self.saved.as_ref(),
                                pending.is_some(),
                                self.synthetic,
                                cx.query,
                                self.shown,
                                &mut action,
                            );
                        }
                        Sheet::Main => {
                            ui.horizontal_wrapped(|ui| {
                                if view.context.is_some() && button(ui, "回到本机") {
                                    action = Action::Local;
                                }
                                if self.saved.is_some() && button(ui, "选择云账本") {
                                    action = Action::Cloud;
                                }
                                if pending.is_none()
                                    && button(
                                        ui,
                                        if self.saved.is_some() {
                                            "连接设置"
                                        } else {
                                            "连接 BeeCount"
                                        },
                                    )
                                {
                                    action = Action::Login;
                                }
                                if view.context.is_none() && button(ui, "本机设置") {
                                    action = Action::Settings;
                                }
                                if let Some(s) = &self.saved {
                                    website(ui, &s.login, self.synthetic);
                                }
                            });
                            toolbar(
                                ui,
                                view,
                                &mut self.form,
                                &mut action,
                                pending.is_some(),
                                cx.query,
                            );
                            match &view.view {
                                View::Report(r) => report(ui, r, view, &mut action),
                                View::Flow(page) => {
                                    flow(ui, page, view, cx.query, self.shown, &mut action)
                                }
                                View::Profile(profile) => {
                                    profile_ui(ui, profile, view, &self.local, &mut action)
                                }
                            }
                        }
                        Sheet::Login => login(
                            ui,
                            &mut self.form.login,
                            &mut action,
                            self.saved.is_some(),
                            self.synthetic,
                        ),
                        Sheet::Forget => card(ui, |ui| {
                            title(ui, "移除本机连接？");
                            ui.label("此操作会从本机移除服务地址和令牌，保留本机账本和云端记录。");
                            if button(ui, "确认移除连接") {
                                action = Action::Unlink;
                            }
                        }),
                        Sheet::Choose => {
                            choose(ui, &self.catalog, &mut action);
                            if let Some(saved) = &self.saved {
                                cloud_ops::shared_ledger_links(ui, &saved.login, self.synthetic);
                            }
                        }
                        Sheet::Settings => card(ui, |ui| {
                            title(ui, &self.local.name);
                            muted(
                                ui,
                                format!("{} · 系统时区 · 仅保存在这台电脑", self.local.currency),
                            );
                            let mut on = self.form.reminder.is_some();
                            if ui.checkbox(&mut on, "当天未记账时提醒我").changed() {
                                self.form.reminder = on.then_some(20);
                            }
                            if let Some(hour) = &mut self.form.reminder {
                                ui.horizontal_wrapped(|ui| {
                                    muted(ui, "每天");
                                    ui.add(egui::DragValue::new(hour).range(0..=23));
                                    muted(ui, "时后，应用运行期间提醒一次");
                                });
                            }
                            ui.horizontal_wrapped(|ui| {
                                let mut credit = self.form.card_lead.is_some();
                                if ui.checkbox(&mut credit, "信用卡还款提醒").changed() {
                                    self.form.card_lead = credit.then_some(3);
                                }
                                if let Some(n) = &mut self.form.card_lead {
                                    muted(ui, "提前");
                                    ui.add(egui::DragValue::new(n).range(0..=14));
                                    muted(ui, "天起，每天 9 点后在应用运行期间提醒一次");
                                }
                            });
                            muted(
                                ui,
                                "仅提醒设了还款日且有欠款的信用卡。隐藏账户不提醒，不自动还款。",
                            );
                            ui.horizontal_wrapped(|ui| {
                                ui.label("每月开始日");
                                ui.add(egui::DragValue::new(&mut self.form.first).range(1..=28));
                            });
                            input(
                                ui,
                                "每期支出预算",
                                &mut self.form.budget,
                                "留空取消预算",
                                15,
                            );
                            if primary(ui, "保存并回到本期") {
                                action = Action::Apply;
                            }
                            #[cfg(windows)]
                            if !self.synthetic {
                                self.privacy.settings(ui);
                            }
                        }),
                        Sheet::Edit => {
                            if let Some(d) = &mut self.form.draft {
                                if view.context.is_some() {
                                    editor(ui, d, view, &self.local, &mut action);
                                } else {
                                    input_form::edit(
                                        ui,
                                        d,
                                        &mut self.form.entry,
                                        &self.local,
                                        self.synthetic,
                                        &mut action,
                                    );
                                }
                            }
                        }
                        Sheet::Filter => {
                            filters(ui, &mut self.form.filter, view, &self.local, &mut action)
                        }
                        Sheet::Detail | Sheet::Preview | Sheet::Remove
                            if view.context.is_none() =>
                        {
                            if let Some(row) = &self.form.row {
                                input_form::detail(
                                    ui,
                                    row,
                                    &self.form.entry,
                                    &self.local,
                                    self.sheet,
                                    &mut action,
                                );
                            }
                        }
                        Sheet::Detail | Sheet::Preview | Sheet::Remove => {
                            if let Some(row) = &self.form.row {
                                detail(ui, row, view, self.sheet, self.saved.as_ref(), &mut action);
                            }
                        }
                        Sheet::Pending => {
                            if let Some(p) = pending {
                                review(ui, p, &mut self.form.checked, &mut action);
                                if let Some(s) = &self.saved {
                                    website(ui, &s.login, self.synthetic);
                                }
                            }
                        }
                    }
                });
                ui.add_space(16.);
            });
        if let Err(e) = self.act(ui.ctx(), cx.store, action) {
            self.fail(e);
        }
    }
}

fn toolbar(ui: &mut Ui, v: &Loaded, form: &mut Form, a: &mut Action, pending: bool, query: &str) {
    let w = v.window;
    ui.horizontal_wrapped(|ui| {
        title(ui, v.context.as_ref().map_or("本机账本", |c| &c.book.name));
        if let Some(ctx) = &v.context {
            muted(ui, if ctx.book.shared { "共享" } else { "云端" });
            if button(ui, "刷新") {
                *a = Action::Refresh;
            }
        }
        if v.context
            .as_ref()
            .is_none_or(|c| c.readonly.is_none() && !pending)
            && primary(ui, "＋  记一笔")
        {
            *a = Action::New;
        }
    });
    if let Some(reason) = v.context.as_ref().and_then(|c| c.readonly) {
        muted(ui, reason);
    }
    ui.horizontal_wrapped(|ui| {
        if button(ui, "上期") {
            *a = Action::Period(-1);
        }
        let edit = ui.add(
            TextEdit::singleline(&mut form.month)
                .desired_width(78.)
                .char_limit(7),
        );
        if button(ui, "跳转")
            || (edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)))
        {
            *a = Action::Jump;
        }
        if button(ui, "下期") {
            *a = Action::Period(1);
        }
        if button(ui, "本期") {
            *a = Action::Period(0);
        }
        muted(
            ui,
            format!(
                "{} 至 {}  ·  {}",
                w.first,
                w.limit.pred_opt().unwrap(),
                v.zone().label()
            ),
        );
    });
    ui.horizontal_wrapped(|ui| {
        for (tab, label) in [
            (Tab::Report, "收支"),
            (Tab::Flow, "流水"),
            (Tab::Profile, "账本资料"),
        ] {
            if ui.selectable_label(v.query.tab == tab, label).clicked() {
                *a = Action::Tab(tab);
            }
        }
        if button(ui, "租金流水") {
            *a = Action::Find(Filter {
                rent: true,
                ..Default::default()
            });
        }
        if v.query.tab != Tab::Flow && !query.trim().is_empty() && button(ui, "在本期流水中查找")
        {
            *a = Action::Find(Filter::default());
        }
    });
}

fn report(ui: &mut Ui, r: &Report, v: &Loaded, a: &mut Action) {
    let currency = v.currency();
    let dark = ui.visuals().dark_mode;
    let fill = if dark {
        Color32::from_rgb(18, 74, 72)
    } else {
        TEAL
    };
    Frame::new()
        .fill(fill)
        .corner_radius(16)
        .inner_margin(18)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let cells = [
                ("本期结余", r.balance),
                ("收入", r.income),
                ("支出", r.expense),
            ];
            let draw = |ui: &mut Ui, i: usize| {
                let (name, value) = cells[i];
                let val = money(value, currency);
                let font = (ui.available_width() / val.chars().count() as f32 * 1.55)
                    .clamp(14., if i == 0 { 28. } else { 23. });
                ui.label(
                    RichText::new(name)
                        .size(14.)
                        .color(Color32::from_rgb(195, 235, 224)),
                );
                ui.label(RichText::new(val).size(font).color(Color32::WHITE).strong());
            };
            if ui.available_width() > 530. {
                ui.columns(3, |cols| {
                    for (i, col) in cols.iter_mut().enumerate() {
                        draw(col, i);
                    }
                });
            } else {
                draw(ui, 0);
                ui.columns(2, |cols| {
                    draw(&mut cols[0], 1);
                    draw(&mut cols[1], 2);
                });
            }
        });
    if let Some(c) = &v.context {
        let (start, limit, _) = v.window.report(c.zone);
        if start != v.window.from || limit != v.window.until {
            ui.label("本期时差有变化。云端月报按期初偏移计算，边界请以流水为准。");
        }
    }
    if r.count == 0 && r.expense == 0 && r.income == 0 {
        card(ui, |ui| {
            title(ui, "本期还没有计入统计的收支");
            muted(ui, "选择其他月份，或到流水查看转账和未计入统计的条目。");
            if button(ui, "查看流水") {
                *a = Action::Tab(Tab::Flow);
            }
        });
        return;
    }
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(ui, "每日收支");
            muted(ui, format!("{} 笔", r.count));
            ui.colored_label(ink(ui), "收入");
            ui.colored_label(expense(ui), "支出");
        });
        chart(ui, r, currency);
    });
    card(ui, |ui| {
        title(ui, "支出分类");
        let max = r
            .ranks
            .iter()
            .map(|(_, n)| n.abs())
            .max()
            .unwrap_or(0)
            .max(1);
        for (name, total) in &r.ranks {
            let target = if let Some(c) = &v.context {
                let mut matches = c
                    .categories
                    .iter()
                    .filter(|(k, choice)| *k == Kind::Expense && choice.name == *name);
                matches
                    .next()
                    .filter(|_| matches.next().is_none())
                    .map(|(_, x)| x.id.clone())
            } else {
                Some(name.clone())
            };
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add_enabled(target.is_some(), Button::new(name))
                    .clicked()
                {
                    *a = Action::Find(Filter {
                        kind: Some(Kind::Expense),
                        category: target.unwrap_or_default(),
                        ..Default::default()
                    });
                }
                ui.label(money(*total, currency));
            });
            ui.add(
                egui::ProgressBar::new(total.abs() as f32 / max as f32)
                    .fill(expense(ui))
                    .desired_height(5.),
            );
        }
        if r.ranks.is_empty() {
            muted(ui, "没有支出分类。");
        }
    });
}

fn chart(ui: &mut Ui, r: &Report, currency: &str) {
    if r.series.is_empty() {
        muted(ui, "本期没有每日汇总。");
        return;
    }
    let (area, response) = ui.allocate_exact_size(vec2(ui.available_width(), 146.), Sense::hover());
    let peak = r
        .series
        .iter()
        .map(|(_, i, e)| i.abs().max(e.abs()))
        .max()
        .unwrap_or(0)
        .max(1) as f32;
    let bar = area.width() / r.series.len() as f32;
    let bottom = area.bottom() - 22.;
    let painter = ui.painter_at(area);
    let hover = response.hover_pos();
    for j in 0..=3 {
        painter.hline(
            area.x_range(),
            bottom - j as f32 * 38.,
            ui.visuals().widgets.noninteractive.bg_stroke,
        );
    }
    let mut selected = None;
    for (i, (day, income, cost)) in r.series.iter().enumerate() {
        let left = area.left() + i as f32 * bar;
        if hover.is_some_and(|p| p.x >= left && p.x < left + bar) {
            selected = Some((day, *income, *cost));
            painter.rect_filled(
                egui::Rect::from_min_size(egui::pos2(left, area.top()), vec2(bar, area.height())),
                3,
                ink(ui).gamma_multiply(0.09),
            );
        }
        for (offset, amount, color) in [(0.12, *income, ink(ui)), (0.52, *cost, expense(ui))] {
            if amount == 0 {
                continue;
            }
            let height = (amount.abs() as f32 / peak * 114.).max(1.);
            painter.rect_filled(
                egui::Rect::from_min_size(
                    egui::pos2(left + bar * offset, bottom - height),
                    vec2((bar * 0.34).max(1.), height),
                ),
                2,
                color,
            );
        }
        let stride = (38. / bar.max(1.)).ceil() as usize;
        if i % stride == 0 {
            let short = day.rsplit('-').next().unwrap_or(day);
            painter.text(
                egui::pos2(
                    (left + bar / 2.)
                        .clamp(area.left() + 8., area.right().max(area.left() + 16.) - 8.),
                    bottom + 5.,
                ),
                Align2::CENTER_TOP,
                short.chars().take(2).collect::<String>(),
                FontId::proportional(12.),
                ui.visuals().weak_text_color(),
            );
        }
    }
    if let Some((day, income, cost)) = selected {
        response.on_hover_text(format!(
            "{day}\n收入  {}\n支出  {}",
            money(income, currency),
            money(cost, currency)
        ));
    }
    ui.collapsing("每日明细", |ui| {
        for (day, income, cost) in &r.series {
            pair(
                ui,
                day,
                &format!(
                    "收入  {}    支出  {}",
                    money(*income, currency),
                    money(*cost, currency)
                ),
            );
        }
    });
}

fn flow(ui: &mut Ui, page: &Page, v: &Loaded, search: &str, shown: usize, a: &mut Action) {
    let f = &v.query.filter;
    ui.horizontal_wrapped(|ui| {
        if f.minute.is_some() {
            muted(ui, "正在核对交易当分钟。查无记录也不能排除已入账。");
            if button(ui, "查看整期流水") {
                *a = Action::Find(Filter::default());
            }
        } else {
            if button(ui, "筛选与搜索") {
                *a = Action::Filter;
            }
            if button(ui, "全部流水") {
                *a = Action::Find(Filter::default());
            }
            if let Some(kind) = f.kind {
                muted(ui, kind.label());
            }
            if !f.text.is_empty() {
                muted(ui, format!("搜索 · {}", f.text));
            }
            for (label, enabled) in [
                ("账户", !f.account.is_empty()),
                ("分类", !f.category.is_empty()),
                ("标签", !f.tag.is_empty()),
                ("金额", !f.low.is_empty() || !f.high.is_empty()),
            ] {
                if enabled {
                    muted(ui, label);
                }
            }
        }
    });
    let rows: Vec<_> = page
        .rows
        .iter()
        .enumerate()
        .filter(|(_, r)| (!f.rent || r.rent().is_some()) && r.matches(search))
        .collect();
    let currency = v.currency();
    if f.rent {
        let total = rows.iter().try_fold((0, 0), |(income, cost), (_, r)| {
            let n = if r.currency == currency {
                r.amount.abs()
            } else {
                r.native?.abs()
            };
            Some(if r.kind == Kind::Income {
                (income + n, cost)
            } else {
                (income, cost + n)
            })
        });
        card(ui, |ui| {
            title(
                ui,
                if page.cursor.is_some() {
                    "租金流水 · 部分结果"
                } else {
                    "租金流水"
                },
            );
            if let Some((income, cost)) = total {
                pair(
                    ui,
                    "匹配小计",
                    &format!(
                        "收入  {}   支出  {}",
                        money(income, currency),
                        money(cost, currency)
                    ),
                );
            } else {
                muted(ui, "缺少外币折算金额，暂不合计。");
            }
            muted(
                ui,
                "按分类、标签、备注匹配，可能误判。小计只涵盖已加载的匹配记录。",
            );
        });
    }
    if !search.trim().is_empty() {
        muted(ui, "全局搜索只筛选已加载流水，未向服务发送全局搜索词。");
    }
    muted(
        ui,
        format!(
            "匹配 {} 笔   ·   已加载 {} / {} 笔",
            rows.len(),
            page.rows.len(),
            page.total
        ),
    );
    for &(index, row) in rows.iter().take(shown) {
        ui.push_id(index, |ui| {
            card(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    let color = match row.kind {
                        Kind::Expense => expense(ui),
                        Kind::Income => ink(ui),
                        Kind::Transfer => ui.visuals().text_color(),
                    };
                    ui.label(
                        RichText::new(format!(
                            "{}  {}",
                            row.kind.label(),
                            money(row.amount.abs(), &row.currency)
                        ))
                        .size(18.)
                        .color(color)
                        .strong(),
                    );
                    if !row.category.is_empty() {
                        ui.label(&row.category);
                    }
                    if button(ui, "明细") {
                        *a = Action::Detail(index);
                    }
                });
                let at = v.zone().show(row.at).format(FORMAT).to_string();
                let words = [&at, &row.account, &row.tags.join("、")]
                    .into_iter()
                    .map(|s| s.as_str())
                    .filter(|s| !s.is_empty())
                    .collect::<Vec<_>>()
                    .join("    ");
                muted(ui, words);
                if !row.note.is_empty() {
                    ui.add(egui::Label::new(&row.note).truncate())
                        .on_hover_text(&row.note);
                }
                if f.rent {
                    if let Some(reason) = row.rent() {
                        ui.colored_label(ink(ui), reason);
                    }
                }
                if row.no_stats || row.no_budget {
                    muted(ui, exclusions(row));
                }
            });
        });
    }
    if rows.is_empty() {
        muted(ui, "已加载的流水中暂无匹配条目。");
    }
    if rows.len() > shown {
        if button(ui, "展开更多明细") {
            *a = Action::Expand;
        }
    } else if page.cursor.is_some()
        && button(
            ui,
            if f.rent {
                "继续查找租金"
            } else {
                "加载下一页"
            },
        )
    {
        *a = Action::More;
    }
}

#[derive(Default)]
struct Options {
    categories: Vec<(String, String)>,
    accounts: Vec<(String, String)>,
    tags: Vec<(String, String)>,
}
fn options(v: &Loaded, local: &LocalBook, draft_kind: Option<Kind>) -> Options {
    if let Some(c) = &v.context {
        let pair = |x: &Choice| (x.id.clone(), x.label.clone());
        Options {
            categories: c
                .categories
                .iter()
                .filter(|(k, _)| draft_kind.is_none_or(|want| want == *k))
                .map(|(_, x)| pair(x))
                .collect(),
            accounts: c
                .accounts
                .iter()
                .filter(|(currency, _)| draft_kind.is_none() || currency == v.currency())
                .map(|(_, x)| pair(x))
                .collect(),
            tags: c
                .tags
                .iter()
                .filter(|x| draft_kind.is_none() || c.valid_tag(x))
                .map(pair)
                .collect(),
        }
    } else {
        let list = |items: BTreeSet<&String>| {
            items
                .into_iter()
                .filter(|x| !x.is_empty())
                .map(|x| (x.clone(), x.clone()))
                .collect()
        };
        Options {
            categories: list(
                local
                    .rows
                    .iter()
                    .filter(|r| draft_kind.is_none_or(|k| r.kind == k))
                    .map(|r| &r.category)
                    .collect(),
            ),
            accounts: list(local.accounts.iter().map(|r| &r.name).collect()),
            tags: list(local.rows.iter().flat_map(|r| &r.tags).collect()),
        }
    }
}

fn profile_ui(ui: &mut Ui, p: &Profile, v: &Loaded, local: &LocalBook, a: &mut Action) {
    let opt = options(v, local, None);
    card(ui, |ui| {
        title(ui, "账户余额");
        muted(
            ui,
            if v.context.is_some() {
                "仅当前账本，按账户币种列示。"
            } else {
                "本机全部流水汇总，按账户分别计算。"
            },
        );
        if p.balances.is_empty() {
            muted(ui, "暂无账户。");
        }
        for b in &p.balances {
            ui.horizontal_wrapped(|ui| {
                let enabled = opt.accounts.iter().any(|(id, _)| id == &b.id);
                if ui
                    .add_enabled(
                        enabled,
                        Button::new(if b.label.is_empty() {
                            "未命名账户"
                        } else {
                            &b.label
                        }),
                    )
                    .clicked()
                {
                    *a = Action::Find(Filter {
                        account: b.id.clone(),
                        ..Default::default()
                    });
                }
                ui.strong(money(b.amount, &b.currency));
                if b.hidden {
                    muted(ui, "已隐藏");
                }
                muted(
                    ui,
                    format!(
                        "收入 {}   支出 {}",
                        money(b.income, &b.currency),
                        money(b.expense, &b.currency)
                    ),
                );
            });
        }
    });
    card(ui, |ui| {
        title(ui, "预算");
        if v.context.is_some() {
            muted(ui, "云端显示服务当前周期预算，不随所查月份回溯。");
        }
        if p.budgets.is_empty() {
            muted(ui, "尚未设置预算。");
        }
        for b in &p.budgets {
            ui.horizontal_wrapped(|ui| {
                ui.strong(&b.name);
                muted(ui, &b.period);
                if !b.enabled {
                    muted(ui, "已停用");
                }
                ui.label(format!(
                    "{} / {}",
                    money(b.spent, v.currency()),
                    money(b.amount, v.currency())
                ));
            });
            if b.amount > 0 {
                let over = b.spent > b.amount;
                ui.add(
                    egui::ProgressBar::new(b.spent as f32 / b.amount as f32)
                        .fill(if over { expense(ui) } else { ink(ui) })
                        .desired_height(8.),
                );
                if over {
                    muted(
                        ui,
                        format!("超出 {}", money(b.spent - b.amount, v.currency())),
                    );
                }
            }
        }
        if v.context.is_none() && button(ui, "设置月预算") {
            *a = Action::Settings;
        }
    });
    card(ui, |ui| {
        for (label, list) in [("分类", opt.categories), ("标签", opt.tags)] {
            title(ui, label);
            if list.is_empty() {
                muted(ui, "暂无条目。");
            }
            ui.horizontal_wrapped(|ui| {
                for (id, name) in list {
                    if button(ui, &name) {
                        let mut f = Filter::default();
                        if label == "分类" {
                            f.category = id;
                        } else {
                            f.tag = id;
                        }
                        *a = Action::Find(f);
                    }
                }
            });
        }
    });
}

fn filters(ui: &mut Ui, f: &mut Filter, v: &Loaded, local: &LocalBook, a: &mut Action) {
    if v.context.is_none() {
        return transactions::advanced(ui, f, local, a);
    }
    let opt = options(v, local, None);
    card(ui, |ui| {
        title(ui, "筛选流水");
        input(ui, "关键词", &mut f.text, "备注、分类、账户、标签", 150);
        ui.horizontal_wrapped(|ui| {
            ui.selectable_value(&mut f.kind, None, "全部");
            for k in [Kind::Expense, Kind::Income, Kind::Transfer] {
                ui.selectable_value(&mut f.kind, Some(k), k.label());
            }
        });
        ui.checkbox(&mut f.rent, "只看租金流水");
        select(ui, "分类", &mut f.category, &opt.categories, "全部分类");
        select(ui, "账户", &mut f.account, &opt.accounts, "全部账户");
        select(ui, "标签", &mut f.tag, &opt.tags, "全部标签");
        ui.columns(2, |cols| {
            input(&mut cols[0], "最低金额", &mut f.low, "不限", 15);
            input(&mut cols[1], "最高金额", &mut f.high, "不限", 15);
        });
        muted(ui, "原币金额绝对值，含上下限。");
        if v.context.is_some() {
            muted(ui, "点击查询将向账本服务发送关键词及筛选条件。");
        } else {
            transactions::dates(ui, f);
        }
        ui.horizontal_wrapped(|ui| {
            if primary(ui, "查询流水") {
                *a = Action::Find(f.clone());
            }
            if button(ui, "重置条件") {
                *f = Filter::default();
            }
        });
    });
}

fn suggestion(ui: &mut Ui, name: &str, value: &mut String, hint: &str, items: &[(String, String)]) {
    input(ui, name, value, hint, 60);
    ui.horizontal_wrapped(|ui| {
        for (_, s) in items.iter().take(8) {
            if ui.selectable_label(value == s, s).clicked() {
                *value = s.clone();
            }
        }
    });
}
fn editor(ui: &mut Ui, d: &mut Draft, v: &Loaded, local: &LocalBook, a: &mut Action) {
    card(ui, |ui| {
        title(
            ui,
            if d.editing.is_some() {
                "修改本机记录"
            } else if v.context.is_some() {
                "记入云账本"
            } else {
                "记入本机账本"
            },
        );
        ui.horizontal_wrapped(|ui| {
            for k in [Kind::Expense, Kind::Income] {
                if ui.selectable_value(&mut d.kind, k, k.label()).changed() {
                    d.category.clear();
                }
            }
        });
        input(
            ui,
            &format!("金额 · {}", v.currency()),
            &mut d.amount,
            "0.00",
            15,
        );
        let opt = options(v, local, Some(d.kind));
        if v.context.is_some() {
            select(ui, "分类", &mut d.category, &opt.categories, "请选择");
            select(ui, "同币种账户", &mut d.account, &opt.accounts, "不指定");
            select(ui, "标签", &mut d.tag, &opt.tags, "不指定");
        } else {
            suggestion(ui, "分类", &mut d.category, "必填，如餐饮", &opt.categories);
            suggestion(ui, "账户", &mut d.account, "可选", &opt.accounts);
            suggestion(ui, "标签", &mut d.tag, "可选", &opt.tags);
        }
        input(
            ui,
            &format!("交易时间 · {}", v.zone().label()),
            &mut d.at,
            "年-月-日 时:分",
            16,
        );
        input(ui, "备注", &mut d.note, "选填，最多 300 字", 300);
        ui.horizontal_wrapped(|ui| {
            ui.checkbox(&mut d.no_stats, "不计入统计");
            ui.checkbox(&mut d.no_budget, "不计入预算");
        });
        if primary(ui, "预览这一笔") {
            *a = Action::Preview;
        }
    });
}

fn exclusions(r: &Row) -> &'static str {
    match (r.no_stats, r.no_budget) {
        (true, true) => "不计入统计和预算",
        (true, false) => "不计入统计，计入预算",
        (false, true) => "计入统计，不计入预算",
        (false, false) => "计入统计和预算",
    }
}
fn detail(ui: &mut Ui, r: &Row, v: &Loaded, sheet: Sheet, saved: Option<&Saved>, a: &mut Action) {
    card(ui, |ui| {
        title(
            ui,
            match sheet {
                Sheet::Preview => "核对这一笔",
                Sheet::Remove => "删除这笔本机记录？",
                _ => "流水明细",
            },
        );
        if let Some(c) = &v.context {
            if let Some(saved) = saved {
                pair(ui, "服务", &saved.login.host());
            }
            pair(ui, "账本", &c.book.name);
        } else {
            pair(ui, "账本", "本机账本");
        }
        ui.colored_label(
            if r.kind == Kind::Expense {
                expense(ui)
            } else {
                ink(ui)
            },
            RichText::new(format!(
                "{}   {}",
                r.kind.label(),
                money(r.amount.abs(), &r.currency)
            ))
            .size(24.)
            .strong(),
        );
        pair(
            ui,
            "发生时间",
            &format!(
                "{}  {}",
                v.zone().show(r.at).format(FORMAT),
                v.zone().label()
            ),
        );
        if let Some(native) = r.native.filter(|_| r.currency != v.currency()) {
            pair(ui, "本位币", &money(native, v.currency()));
        }
        for (label, s) in [
            ("分类", &r.category),
            ("账户", &r.account),
            ("标签", &r.tags.join("、")),
            ("备注", &r.note),
        ] {
            if !s.is_empty() {
                pair(ui, label, s);
            }
        }
        muted(ui, exclusions(r));
        ui.horizontal_wrapped(|ui| match sheet {
            Sheet::Preview => {
                if primary(
                    ui,
                    if v.context.is_some() {
                        "确认记入云账本"
                    } else {
                        "确认保存到本机"
                    },
                ) {
                    *a = Action::Confirm;
                }
                if button(ui, "返回修改") {
                    *a = Action::Back;
                }
            }
            Sheet::Remove => {
                if button(ui, "确认删除，无法撤销") {
                    *a = Action::Delete;
                }
            }
            _ if v.context.is_none() => {
                if button(ui, "修改") {
                    *a = Action::Edit;
                }
                if button(ui, "删除") {
                    *a = Action::Remove;
                }
            }
            _ => muted(ui, "可在上方查看云端最新记录与附件。"),
        });
    });
}
fn choose(ui: &mut Ui, c: &Catalog, a: &mut Action) {
    card(ui, |ui| {
        title(ui, "选择云账本");
        if c.conflicts > 0 {
            muted(ui, format!("{} 个账本编号冲突，已暂停访问。", c.conflicts));
        }
        if c.books.is_empty() {
            muted(ui, "暂无可访问的账本。");
        }
        for (index, b) in c.books.iter().enumerate() {
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add_enabled(!b.owner.is_empty(), Button::new(&b.name))
                    .clicked()
                {
                    *a = Action::Choose(index);
                }
                muted(ui, format!("{}   ·   每月 {} 日起", b.currency, b.first));
                if b.owner.is_empty() {
                    muted(ui, "无法确认归属");
                } else if b.shared {
                    muted(ui, "共享 · 只读");
                }
            });
        }
    });
}
fn website(ui: &mut Ui, login: &Login, synthetic: bool) {
    if let Ok(Some(site)) = login.website() {
        if ui
            .add_enabled(!synthetic, Button::new("原版网页"))
            .on_hover_text(site.as_str())
            .clicked()
        {
            ui.ctx().open_url(egui::OpenUrl::new_tab(site.as_str()));
        }
    }
}
fn login(ui: &mut Ui, login: &mut Login, a: &mut Action, linked: bool, synthetic: bool) {
    card(ui, |ui| {
        title(ui, "连接 BeeCount Cloud");
        muted(ui, "仅使用你信任的服务。云账本与本机账本分开保存。");
        muted(ui, "服务地址");
        if private_edit(
            ui,
            TextEdit::singleline(&mut login.service)
                .hint_text("HTTPS 首页、MCP 端点或 LITZBEE1 连接串")
                .desired_width(ui.available_width())
                .char_limit(1024),
        )
        .changed()
        {
            login.site.clear();
            login.token.clear();
        }
        muted(ui, "原版网页 · 选填");
        if private_edit(
            ui,
            TextEdit::singleline(&mut login.site)
                .hint_text("手动在浏览器打开的 HTTPS 网页")
                .desired_width(ui.available_width())
                .char_limit(1024),
        )
        .changed()
        {
            login.token.clear();
        }
        muted(ui, "个人访问令牌");
        private_edit(
            ui,
            TextEdit::singleline(&mut login.token)
                .password(true)
                .hint_text("令牌原文，不含 Bearer")
                .desired_width(ui.available_width())
                .char_limit(1024),
        );
        ui.horizontal_wrapped(|ui| {
            if primary(ui, "验证并连接") {
                *a = Action::Connect;
            }
            website(ui, login, synthetic);
            if linked && button(ui, "移除本机连接") {
                *a = Action::Forget;
            }
        });
        ui.collapsing("如何获取令牌与私有连接串",|ui|{
            ui.label("在 BeeCount Cloud 的设置 → 开发者中为本机新建令牌。查账只需 mcp:read。个人账本管理另需 mcp:write，可修改或删除记录。共享账本只读。");
            ui.label("私有直连仅接受 LITZBEE1|IPv4|47127|叶证书 SHA-256 小写十六进制指纹。请先从可信渠道核对 IP 和指纹。");
            ui.label("更换目标后请重新输入令牌。验证通过才保存，浏览器不会收到令牌。");
        });
    });
}

fn review(ui: &mut Ui, p: &Pending, checked: &mut bool, a: &mut Action) {
    card(ui, |ui| {
        let operation = p.key.starts_with("cloud:");
        title(
            ui,
            if operation {
                "核对云端操作"
            } else {
                "核对云账本流水"
            },
        );
        pair(ui, "账本", &p.title);
        if !operation {
            pair(ui, p.kind.label(), &money(p.amount, &p.currency));
        }
        let at = p
            .zone
            .parse()
            .map(Zone::Service)
            .map(|z| format!("{}  {}", z.show(p.at).format(FORMAT), p.zone))
            .unwrap_or_else(|_| p.at.to_rfc3339());
        pair(
            ui,
            if operation {
                "提交时间"
            } else {
                "发生时间"
            },
            &at,
        );
        ui.label(if operation {
            "请核对原账本的流水或管理项。附件可能已上传，导入可能部分完成。请勿直接重复操作。"
        } else {
            "提交结果未确认。请核对原始流水，查无记录不代表未入账。"
        });
        if !operation && button(ui, "查看交易当分钟的流水") {
            *a = Action::Review;
        }
        ui.checkbox(checked, "我已核对原账本并确认结果");
        if ui
            .add_enabled(*checked, Button::new("解除待核对，不再提交"))
            .clicked()
        {
            *a = Action::Acknowledge;
        }
    });
}

#[test]
fn token_cannot_be_restored_from_the_previous_service_undo_stack() {
    let ctx = egui::Context::default();
    let id = egui::Id::new("synthetic-password");
    let mut text = String::from("bcmcp_synthetic_fixture_only");
    let mut state = egui::text_edit::TextEditState::default();
    let empty = (egui::text::CCursorRange::default(), String::new());
    let mut history = state.undoer();
    history.feed_state(0.0, &(empty.0, text.clone()));
    state.set_undoer(history);
    state.store(&ctx, id);
    let _ = ctx.run(egui::RawInput::default(), |ctx| {
        egui::CentralPanel::default().show(ctx, |ui| {
            private_edit(ui, TextEdit::singleline(&mut text).id(id).password(true));
        });
    });
    let history = egui::text_edit::TextEditState::load(&ctx, id)
        .unwrap()
        .undoer();
    assert!(!history.has_undo(&empty) && !history.has_redo(&empty) && !history.is_in_flux());
}
