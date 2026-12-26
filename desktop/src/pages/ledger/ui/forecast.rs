use super::super::local::exact_money as exact;
use super::{home::go, *};
use chrono::{Datelike, Duration, Local};

/// The period may start on any day from 1 through 28. Precompute all six bars in one pass.
pub(super) struct Forecast {
    end: NaiveDate,
    today: NaiveDate,
    spent: [Amount; 6],
    counts: [usize; 6],
    next: Vec<(NaiveDate, String, Amount)>,
    missed: bool,
    selected: Option<usize>,
}
impl Forecast {
    fn new(book: &LocalBook, w: Window, today: NaiveDate) -> Self {
        let mut data = Self {
            end: w.limit,
            today,
            spent: [0; 6],
            counts: [0; 6],
            next: Vec::new(),
            missed: false,
            selected: None,
        };
        for row in book
            .rows
            .iter()
            .filter(|r| r.kind == Kind::Expense && !r.no_budget)
        {
            let date = period(Zone::Local, row.at, book.first);
            let ago =
                (w.month.year() - date.year()) * 12 + w.month.month() as i32 - date.month() as i32;
            if (0..6).contains(&ago) {
                let index = 5 - ago as usize;
                data.spent[index] += row.base(&book.currency);
                data.counts[index] += 1;
            }
        }
        // Estimates never cause a debit or alter a schedule. Show them only for the current window.
        if (w.first..w.limit).contains(&today) {
            for rule in book
                .plans
                .iter()
                .filter(|r| r.enabled && r.template.kind == Kind::Expense && !r.template.no_budget)
            {
                let mut plan = rule.clone();
                if plan.next().is_some_and(|d| d < today) {
                    data.missed = true;
                    continue;
                }
                let Ok(amount) = book.convert(plan.template.amount, &plan.template.currency) else {
                    data.missed = true;
                    continue;
                };
                while let Some(date) = plan.next().filter(|date| *date < w.limit) {
                    data.next
                        .push((date, plan.template.category_label().to_owned(), amount));
                    let Some(i) = plan.index.checked_add(1) else {
                        break;
                    };
                    plan.index = i;
                }
            }
            data.next.sort_by_key(|(d, _, _)| *d);
        }
        data
    }
}

pub(super) fn daily(units: Amount, days: i64, currency: &str) -> String {
    let step = 10_i128.pow(4 - scale(currency) as u32);
    let divisor = Amount::from(days.max(1)) * step;
    super::money(((units + divisor / 2) / divisor) * step, currency)
}

pub(super) fn show(
    ui: &mut Ui,
    book: &LocalBook,
    w: Window,
    cache: &mut LocalCache,
    a: &mut Action,
) {
    if book.rows.is_empty() && book.budget.is_none() && book.plans.is_empty() {
        return;
    }
    let today = Local::now().date_naive();
    if cache
        .forecast
        .as_ref()
        .is_none_or(|c| c.today != today || c.end != w.limit)
    {
        cache.forecast = Some(Forecast::new(book, w, today));
    }
    let Some(data) = cache.forecast.as_mut() else {
        return;
    };
    let currency = &book.currency;
    let fmt = |n| exact(n, currency);
    let left_days = (w.limit - today).num_days();
    let on_time = (w.first..w.limit).contains(&today);
    let history = |ui: &mut Ui, data: &mut Forecast, a: &mut Action| {
        card(ui, |ui| {
            title(ui, "近六期预算支出");
            let dates: Vec<_> = (0..6u32).rev().map(|i| w.first - Months::new(i)).collect();
            let labels: Vec<_> = dates.iter().map(|d| format!("{}月", d.month())).collect();
            let n = wealth::spark(ui, &labels, &data.spent, &mut data.selected, ink(ui));
            let first = dates[n];
            let last = first + Months::new(1) - Duration::days(1);
            ui.horizontal_wrapped(|ui| {
                muted(
                    ui,
                    format!("{}  ·  {} 笔", first.format(MONTH), data.counts[n]),
                );
                ui.strong(fmt(data.spent[n]));
                if ui.link("查看明细").clicked() {
                    let mut f = Filter {
                        kind: Some(Kind::Expense),
                        date_from: first.to_string(),
                        date_to: last.to_string(),
                        ..Default::default()
                    };
                    f.extra.budget = Some(true);
                    *a = Action::Find(f);
                }
            });
        });
    };
    let outlook = |ui: &mut Ui, data: &Forecast, a: &mut Action| {
        card(ui, |ui| {
            title(
                ui,
                if on_time {
                    "本期剩余安排"
                } else {
                    "账期对比"
                },
            );
            let diff = data.spent[5] - data.spent[4];
            pair(ui, "本期已记", &fmt(data.spent[5]));
            pair(ui, "上期合计", &fmt(data.spent[4]));
            pair(
                ui,
                if diff >= 0 {
                    "比上期多"
                } else {
                    "比上期少"
                },
                &fmt(diff.abs()),
            );
            if !on_time {
                muted(ui, "统计按账期起始日划分，仅包含计入预算的支出。");
                return;
            }
            if data.missed {
                muted(
                    ui,
                    "尚有待补记或待核对的周期支出，请处理后重新查看预计可用金额。",
                );
            } else if !data.next.is_empty() {
                let reserved: Amount = data.next.iter().map(|(_, _, amount)| *amount).sum();
                pair(
                    ui,
                    &format!("待记周期支出 · {} 笔", data.next.len()),
                    &fmt(reserved),
                );
                if let Some(cap) = book.budget {
                    let left = cap - data.spent[5] - reserved;
                    if left < 0 {
                        ui.colored_label(expense(ui), format!("预留后超出 {}", fmt(-left)));
                    } else {
                        pair(ui, "预留后日均可用", &daily(left, left_days, currency));
                    }
                }
                ui.collapsing("查看预计支出", |ui| {
                    for (day, category, amount) in &data.next {
                        pair(
                            ui,
                            &format!("{}  {category}", day.format("%m-%d")),
                            &fmt(*amount),
                        );
                    }
                });
                muted(ui, "预留按当前汇率估算，仅供参考，不计入已用预算。");
            } else {
                let days = (w.limit - w.first).num_days();
                let elapsed = (today - w.first).num_days() + 1;
                muted(
                    ui,
                    format!("已过 {elapsed} / {days} 天，本期暂无待记周期支出。"),
                );
            }
            if ui.link("查看周期计划").clicked() {
                go(a, Command::Open(Panel::Plans));
            }
        });
    };
    if ui.available_width() > 780. {
        ui.columns(2, |cols| {
            history(&mut cols[0], data, a);
            outlook(&mut cols[1], data, a);
        });
    } else {
        history(ui, data, a);
        outlook(ui, data, a);
    }
}
