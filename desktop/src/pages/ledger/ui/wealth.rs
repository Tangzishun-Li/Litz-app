//! Account balances are evaluated at the end of each local calendar month.
//! Keep opening balances, transfer legs and current FX separate from income reports.
use super::super::{
    local::{exact_money as money, next_card_date as next_day, Account, ACCOUNT_KINDS},
    workspace::{AccountEdit, Target},
};
use super::{home::go, manager::tint, *};
use chrono::{Datelike, Days, Local};
use egui::{pos2, Stroke};
use std::collections::BTreeMap;

#[derive(Default)]
pub struct Wealth {
    pub focus: String,
    pub(super) fx: super::super::fx::Fx,
    pub currency: String,
    pub hidden: bool,
    months: usize,
    line: usize,
    selected: Option<usize>,
    history: Option<History>,
}

struct History {
    today: NaiveDate,
    points: Vec<Snapshot>,
}
#[derive(Default)]
struct Snapshot {
    assets: Amount,
    debts: Amount,
    inflow: Amount,
    outflow: Amount,
}

impl Snapshot {
    fn value(&self, line: usize) -> Amount {
        match line {
            1 => self.assets,
            2 => self.debts,
            _ => self.assets - self.debts,
        }
    }
}

pub(super) fn account_fields(ui: &mut Ui, x: &mut AccountEdit) {
    ui.separator();
    ui.horizontal_wrapped(|ui| {
        ui.checkbox(&mut x.hidden, "隐藏账户");
        if !x.hidden {
            ui.checkbox(&mut x.default_expense, "默认支出");
            ui.checkbox(&mut x.default_income, "默认收入");
        }
    });
    if x.hidden {
        muted(
            ui,
            "隐藏后保留历史和净资产，取消默认账户，记一笔时不再显示。",
        );
        if x.related > 0 {
            ui.colored_label(
                expense(ui),
                format!(
                    "将暂停关联的 {} 个周期计划。恢复账户后请手动开启计划。",
                    x.related
                ),
            );
        }
    } else if x.default_expense || x.default_income {
        muted(ui, "记一笔将优先选择此账户，原有同类默认设置将取消。");
    }
    ui.collapsing("账户资料与还款日", |ui| {
        input(ui, "开户行", &mut x.bank, "选填", 64);
        input(ui, "卡号后四位", &mut x.last_four, "仅填末四位", 4);
        input(ui, "备注", &mut x.note, "账户用途", 240);
        input(ui, "信用额度", &mut x.credit, "原币金额", 16);
        input(ui, "账单日", &mut x.bill, "1 至 31", 2);
        input(ui, "还款日", &mut x.due, "1 至 31", 2);
        muted(ui, "当月天数不足时取月底。日期只用于提醒，不自动还款。");
    });
}

pub(super) fn info(ui: &mut Ui, item: &Account, amount: Amount) {
    let mut meta = Vec::new();
    if item.default_expense {
        meta.push("默认支出".to_owned());
    }
    if item.default_income {
        meta.push("默认收入".to_owned());
    }
    if !item.bank.is_empty() {
        meta.push(item.bank.clone());
    }
    if !item.last_four.is_empty() {
        meta.push(format!("尾号 {}", item.last_four));
    }
    if item.hidden {
        meta.push("已隐藏".to_owned());
    }
    if !meta.is_empty() {
        muted(ui, meta.join("  ·  "));
    }
    if item.credit_limit > 0 {
        let available = item.credit_limit + amount.min(0);
        muted(
            ui,
            format!(
                "可用额度 {}  /  {}",
                money(available, &item.currency),
                money(item.credit_limit, &item.currency)
            ),
        );
    }
    let today = Local::now().date_naive();
    ui.horizontal_wrapped(|ui| {
        if let Some(bill) = next_day(today, item.billing_day) {
            muted(ui, format!("出账 {bill}"));
        }
        if let Some(due) = next_day(today, item.payment_due_day) {
            let days = (due - today).num_days();
            let label = match days {
                0 => "今天还款".into(),
                1 => "明天还款".into(),
                n => format!("{n} 天后还款"),
            };
            ui.colored_label(
                if days <= 3 {
                    expense(ui)
                } else {
                    ui.visuals().weak_text_color()
                },
                format!("{due}  ·  {label}"),
            );
        }
    });
    if !item.note.is_empty() {
        muted(ui, &item.note);
    }
}

impl Wealth {
    pub(in crate::pages::ledger) fn invalidate(&mut self) {
        self.history = None;
        self.selected = None;
    }
    pub(in crate::pages::ledger) fn focus(&mut self, name: &str) {
        self.focus = name.to_owned();
        self.currency.clear();
        self.line = 0;
        self.invalidate();
    }
    fn includes(&self, a: &Account) -> bool {
        (self.focus.is_empty() || self.focus == a.name)
            && (self.currency.is_empty() || self.currency == a.currency)
    }
    fn series(&self, book: &LocalBook, today: NaiveDate) -> Result<History> {
        // Opening point + 12 calendar month-end samples. Accumulate each leg once.
        let first = today
            .with_day(1)
            .ok_or(WHEN)?
            .checked_sub_months(Months::new(11))
            .ok_or(WHEN)?;
        let mut amounts: BTreeMap<&str, (&str, [Amount; 13])> = BTreeMap::new();
        let mut points: Vec<_> = (0..13).map(|_| Snapshot::default()).collect();
        for a in book.accounts.iter().filter(|a| self.includes(a)) {
            let mut deltas = [0; 13];
            deltas[0] = a.opening;
            amounts.insert(&a.name, (&a.currency, deltas));
        }
        for row in &book.rows {
            let d = Zone::Local.show(row.at).date();
            if d > today {
                continue;
            }
            let i = ((d.year() - first.year()) * 12 + d.month() as i32 - first.month() as i32 + 1)
                .clamp(0, 12) as usize;
            if let Some((_, deltas)) = amounts.get_mut(row.account.as_str()) {
                if row.kind == Kind::Income {
                    deltas[i] += row.amount;
                    points[i].inflow += row.amount;
                } else {
                    deltas[i] -= row.amount;
                    points[i].outflow += row.amount;
                }
            }
            if row.kind == Kind::Transfer {
                if let Some((_, deltas)) = amounts.get_mut(row.to_account.as_str()) {
                    deltas[i] += row.received();
                    points[i].inflow += row.received();
                }
            }
        }
        for (currency, deltas) in amounts.values() {
            let mut running = 0;
            for (snapshot, delta) in points.iter_mut().zip(deltas) {
                running += *delta;
                let value = if self.currency.is_empty() && self.focus.is_empty() {
                    book.convert(running, currency)?
                } else {
                    running
                };
                if value >= 0 {
                    snapshot.assets += value;
                } else {
                    snapshot.debts -= value;
                }
            }
        }
        Ok(History { today, points })
    }
}

/// A point can be selected by clicking. Hover provides a temporary value without changing filters.
pub(super) fn spark(
    ui: &mut Ui,
    labels: &[String],
    values: &[Amount],
    selected: &mut Option<usize>,
    color: Color32,
) -> usize {
    let count = values.len();
    let (rect, response) =
        ui.allocate_exact_size(vec2(ui.available_width().max(16.), 150.), Sense::click());
    let pad = rect.width().min(100.) * 0.18;
    let plot = egui::Rect::from_min_max(rect.min + vec2(pad, 12.), rect.max - vec2(pad, 26.));
    let painter = ui.painter_at(rect);
    let lo = values.iter().copied().min().unwrap_or(0);
    let hi = values.iter().copied().max().unwrap_or(0);
    let x =
        |i: usize| plot.left() + plot.width() * (i as f32 / count.saturating_sub(1).max(1) as f32);
    let y = |v: Amount| {
        if hi == lo {
            plot.center().y
        } else {
            plot.bottom() - (v - lo) as f32 / (hi - lo) as f32 * plot.height()
        }
    };
    let tick = ui.visuals().weak_text_color();
    for i in 0..=3 {
        let h = plot.top() + plot.height() * i as f32 / 3.;
        painter.hline(
            plot.x_range(),
            h,
            Stroke::new(1.0_f32, tick.gamma_multiply(0.15)),
        );
    }
    if lo < 0 && hi > 0 {
        painter.hline(
            plot.x_range(),
            y(0),
            Stroke::new(1.0_f32, tick.gamma_multiply(0.5)),
        );
    }
    let hover = response.hover_pos().map(|p| {
        (((p.x - plot.left()) / plot.width().max(1.)).clamp(0., 1.) * (count - 1) as f32).round()
            as usize
    });
    if response.clicked() {
        *selected = hover;
    }
    let active = hover.or(*selected).unwrap_or(count - 1).min(count - 1);
    let pts: Vec<_> = values
        .iter()
        .enumerate()
        .map(|(i, n)| pos2(x(i), y(*n)))
        .collect();
    for segment in pts.windows(2) {
        let (a, b) = (segment[0], segment[1]);
        painter.add(egui::Shape::convex_polygon(
            vec![
                a,
                b,
                pos2(b.x, plot.bottom() + 1.),
                pos2(a.x, plot.bottom() + 1.),
            ],
            color.gamma_multiply(0.12),
            Stroke::NONE,
        ));
        painter.line_segment([a, b], Stroke::new(2.6_f32, color));
    }
    for (i, p) in pts.iter().enumerate() {
        if i == active {
            painter.vline(
                p.x,
                plot.y_range(),
                Stroke::new(1.0_f32, color.gamma_multiply(0.4)),
            );
            painter.circle_filled(*p, 9., color.gamma_multiply(0.2));
        }
        painter.circle_filled(*p, if i == active { 4.8 } else { 3.2 }, color);
        if count <= 6 || plot.width() > 420. || i % 2 == 0 || i == active && i == count - 1 {
            painter.text(
                pos2(p.x, rect.bottom() - 10.),
                Align2::CENTER_CENTER,
                &labels[i],
                FontId::proportional(12.),
                if i == active { color } else { tick },
            );
        }
    }
    active
}

fn composition(ui: &mut Ui, book: &LocalBook, profile: &Profile, state: &mut Wealth) {
    let code = if state.currency.is_empty() {
        &book.currency
    } else {
        &state.currency
    };
    let mut accounts: Vec<_> = book
        .accounts
        .iter()
        .zip(&profile.balances)
        .filter(|(a, _)| state.includes(a))
        .filter_map(|(a, b)| {
            let value = if state.currency.is_empty() {
                book.convert(b.amount, &b.currency).ok()?
            } else {
                b.amount
            };
            Some((a, value))
        })
        .collect();
    accounts.sort_by_key(|(_, v)| std::cmp::Reverse(v.abs()));
    let mut picked = None;
    for debt in [false, true] {
        let group: Vec<_> = accounts
            .iter()
            .filter(|(_, v)| if debt { *v < 0 } else { *v > 0 })
            .collect();
        if group.is_empty() {
            continue;
        }
        let total: Amount = group.iter().map(|(_, v)| v.abs()).sum();
        ui.horizontal_wrapped(|ui| {
            title(ui, if debt { "负债构成" } else { "资产构成" });
            muted(ui, money(total, code));
        });
        let mut private_sum = 0;
        for (item, value) in group {
            if item.hidden && !state.hidden {
                private_sum += value.abs();
                continue;
            }
            let f = value.abs() as f32 / total as f32;
            let color = if debt {
                expense(ui)
            } else {
                tint(ui, item.color)
            };
            ui.horizontal_wrapped(|ui| {
                if ui.link(&item.name).clicked() {
                    picked = Some(item.name.clone());
                }
                muted(ui, format!("{:.1}%  ·  {}", f * 100., money(*value, code)));
            });
            ui.add(egui::ProgressBar::new(f).fill(color).desired_height(5.));
        }
        if private_sum > 0 {
            let f = private_sum as f32 / total as f32;
            muted(ui, format!("隐藏账户合计  ·  {:.1}%", f * 100.));
            ui.add(
                egui::ProgressBar::new(f)
                    .fill(ui.visuals().weak_text_color())
                    .desired_height(5.),
            );
        }
        ui.add_space(6.);
    }
    if accounts.iter().all(|(_, n)| *n == 0) {
        muted(ui, "有余额的账户会在这里显示资产构成。");
    }
    if let Some(key) = picked {
        state.focus(&key);
    }
}

pub(super) fn dashboard(
    ui: &mut Ui,
    book: &LocalBook,
    p: &Profile,
    state: &mut Wealth,
    a: &mut Action,
) {
    if book.accounts.is_empty() {
        return;
    }
    let today = Local::now().date_naive();
    if !state.focus.is_empty()
        && book
            .account(&state.focus)
            .is_none_or(|a| a.hidden && !state.hidden)
    {
        state.focus("");
    }
    let currencies: BTreeSet<_> = book
        .accounts
        .iter()
        .map(|acc| acc.currency.as_str())
        .collect();
    if !state.currency.is_empty() && !currencies.contains(state.currency.as_str()) {
        state.currency.clear();
        state.invalidate();
    }
    if state.months == 0 {
        state.months = 6;
    }
    let has_options = !state.focus.is_empty()
        || currencies.len() > 1
        || !currencies.contains(book.currency.as_str())
        || book.accounts.iter().any(|a| a.hidden);
    if has_options {
        ui.horizontal_wrapped(|ui| {
            if let Some(item) = book.account(&state.focus) {
                if button(ui, "全部账户") {
                    state.focus("");
                }
                let kind = ACCOUNT_KINDS[item.kind as usize];
                let label = if item.name == kind {
                    item.name.clone()
                } else {
                    format!("{}  ·  {kind}", item.name)
                };
                title(ui, label);
                if button(ui, "编辑账户") {
                    if let Some(i) = book.accounts.iter().position(|x| x.name == item.name) {
                        go(a, Command::Start(Target::Account(Some(i))));
                    }
                }
            } else {
                if currencies.len() > 1 || !currencies.contains(book.currency.as_str()) {
                    if ui
                        .selectable_value(&mut state.currency, String::new(), "统一折算")
                        .changed()
                    {
                        state.invalidate();
                    }
                    for code in currencies {
                        if ui
                            .selectable_value(
                                &mut state.currency,
                                code.to_owned(),
                                format!("原币 {code}"),
                            )
                            .changed()
                        {
                            state.invalidate();
                        }
                    }
                }
                let n = book.accounts.iter().filter(|a| a.hidden).count();
                if n > 0 {
                    ui.checkbox(&mut state.hidden, format!("显示 {n} 个隐藏账户"));
                    muted(ui, "隐藏账户计入净资产");
                }
            }
        });
    }
    if state.history.as_ref().is_none_or(|h| h.today != today) {
        match state.series(book, today) {
            Ok(h) => state.history = Some(h),
            Err(e) => {
                muted(ui, e);
                return;
            }
        }
    }
    let chart = |ui: &mut Ui, state: &mut Wealth, a: &mut Action| {
        card(ui, |ui| {
            let Some(history) = &state.history else {
                return;
            };
            let item = book.account(&state.focus);
            let code = item
                .map(|x| x.currency.as_str())
                .unwrap_or(if state.currency.is_empty() {
                    &book.currency
                } else {
                    &state.currency
                });
            ui.horizontal_wrapped(|ui| {
                title(
                    ui,
                    if item.is_some() {
                        "余额走势"
                    } else {
                        "净值走势"
                    },
                );
                for n in [3, 6, 12] {
                    if ui
                        .selectable_value(&mut state.months, n, format!("{n} 个月"))
                        .changed()
                    {
                        state.selected = None;
                    }
                }
            });
            let start = 13 - state.months;
            let samples = &history.points[start..];
            if item.is_none() {
                ui.horizontal_wrapped(|ui| {
                    for (i, label) in ["净资产", "总资产", "总负债"].iter().enumerate() {
                        ui.selectable_value(&mut state.line, i, *label);
                    }
                });
            }
            let first = today.with_day(1).unwrap_or(today);
            let months: Vec<_> = (0..state.months)
                .rev()
                .filter_map(|n| first.checked_sub_months(Months::new(n as u32)))
                .collect();
            let labels: Vec<_> = months.iter().map(|d| format!("{}月", d.month())).collect();
            let values: Vec<_> = samples.iter().map(|p| p.value(state.line)).collect();
            let color = if state.line == 2 {
                expense(ui)
            } else {
                ink(ui)
            };
            let i = spark(ui, &labels, &values, &mut state.selected, color);
            let month = months[i];
            let end = month
                .checked_add_months(Months::new(1))
                .and_then(|d| d.checked_sub_days(Days::new(1)))
                .unwrap_or(today)
                .min(today);
            let diff = values[i] - history.points[start + i - 1].value(state.line);
            ui.horizontal_wrapped(|ui| {
                muted(ui, format!("截至 {end}"));
                ui.strong(money(values[i], code));
                muted(
                    ui,
                    format!(
                        "当月变化  {}{}",
                        if diff > 0 { "+" } else { "" },
                        money(diff, code)
                    ),
                );
            });
            if item.is_some() {
                muted(
                    ui,
                    format!(
                        "入账与转入 {}   支出与转出 {}",
                        money(samples[i].inflow, code),
                        money(samples[i].outflow, code)
                    ),
                );
            }
            if state.currency.is_empty() && button(ui, "查看选中月份流水") {
                *a = Action::Find(Filter {
                    date_from: month.to_string(),
                    date_to: end.to_string(),
                    account: state.focus.clone(),
                    ..Default::default()
                });
            }
            muted(
                ui,
                "各月期末余额按当前期初余额回算。外币按最新设置汇率折算。",
            );
        });
    };
    if state.focus.is_empty() && ui.available_width() >= 775. {
        let width = ui.available_width();
        ui.horizontal_top(|ui| {
            ui.allocate_ui_with_layout(
                vec2(width * 0.60, 0.),
                egui::Layout::top_down(egui::Align::Min),
                |ui| chart(ui, state, a),
            );
            ui.vertical(|ui| card(ui, |ui| composition(ui, book, p, state)));
        });
    } else {
        chart(ui, state, a);
        if state.focus.is_empty() {
            card(ui, |ui| composition(ui, book, p, state));
        }
    }
}

pub(super) fn visible(book: &LocalBook, state: &Wealth) -> Vec<usize> {
    book.accounts
        .iter()
        .enumerate()
        .filter_map(|(i, a)| {
            (state.includes(a) && (!a.hidden || state.hidden || !state.focus.is_empty()))
                .then_some(i)
        })
        .collect()
}
