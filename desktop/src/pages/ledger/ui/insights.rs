use super::super::local::day;
use super::super::local::exact_money as money;
use super::*;
use chrono::{Datelike, Days, Duration, Local};
use std::collections::BTreeMap;

#[derive(Default)]
pub(super) struct Sum {
    pub income: Amount,
    pub expense: Amount,
    count: usize,
    largest: Amount,
}

impl Sum {
    fn push(&mut self, row: &Row, currency: &str) {
        if row.no_stats || row.kind == Kind::Transfer {
            return;
        }
        let n = row.base(currency);
        self.count += 1;
        if row.kind == Kind::Income {
            self.income += n;
        } else {
            self.expense += n;
            self.largest = self.largest.max(n);
        }
    }
}

pub(super) fn totals(book: &LocalBook, from: NaiveDate, to: NaiveDate) -> Sum {
    let mut sum = Sum::default();
    for row in &book.rows {
        let at = Zone::Local.show(row.at).date();
        if (from..=to).contains(&at) {
            sum.push(row, &book.currency);
        }
    }
    sum
}

pub(super) fn streak(book: &LocalBook, today: NaiveDate) -> (usize, usize) {
    let mut last = None;
    let mut next = today;
    let (mut streak, mut count) = (0, 0);
    for row in &book.rows {
        let date = Zone::Local.show(row.at).date();
        if date > today || last == Some(date) {
            continue;
        }
        last = Some(date);
        count += 1;
        if date == next {
            streak += 1;
            next -= Duration::days(1);
        }
    }
    (streak, count)
}

pub(super) fn by_date(from: NaiveDate, to: NaiveDate) -> Action {
    Action::Find(Filter {
        date_from: from.to_string(),
        date_to: to.to_string(),
        ..Default::default()
    })
}

fn calendar_amount(ui: &Ui, rect: egui::Rect, y: f32, amount: &str, color: Color32) {
    let painter = ui.painter();
    let max = rect.width() - 12.;
    let font = FontId::proportional(14.);
    let measure = painter
        .layout_no_wrap(amount.to_owned(), font.clone(), color)
        .size()
        .x;
    let size = if measure > max {
        (14. * max / measure).max(11.)
    } else {
        14.
    };
    let label = if measure * size / 14. <= max + 0.1 {
        amount
    } else {
        "查看金额"
    };
    painter.text(
        egui::pos2(rect.right() - 7., y),
        Align2::RIGHT_CENTER,
        label,
        FontId::proportional(size),
        color,
    );
}

fn day_cell(
    ui: &mut Ui,
    date: NaiveDate,
    current: bool,
    summary: Option<&(Sum, usize)>,
    currency: &str,
    wide: bool,
    a: &mut Action,
) {
    let height = if wide { 74. } else { 39. };
    let (rect, response) =
        ui.allocate_exact_size(vec2(ui.available_width(), height), Sense::click());
    let response = response.on_hover_cursor(egui::CursorIcon::PointingHand);
    let hovered = response.hovered() || response.has_focus();
    let tint = ink(ui);
    let faint = ui.visuals().weak_text_color();
    let regular = ui.visuals().text_color();
    let bg = if current || hovered {
        tint.gamma_multiply(if ui.visuals().dark_mode { 0.16 } else { 0.10 })
    } else if summary.is_some() {
        if ui.visuals().dark_mode {
            Color32::from_white_alpha(13)
        } else {
            Color32::from_rgb(242, 246, 249)
        }
    } else {
        if ui.visuals().dark_mode {
            Color32::from_white_alpha(5)
        } else {
            Color32::from_rgb(249, 250, 252)
        }
    };
    let p = ui.painter();
    p.rect_filled(rect, 8, bg);
    if current || hovered {
        p.rect_stroke(
            rect,
            8,
            egui::Stroke::new(if current { 1.7_f32 } else { 1.0_f32 }, tint),
            egui::StrokeKind::Inside,
        );
    }
    let (income, spending, count) = summary.map_or((0, 0, 0), |(s, n)| (s.income, s.expense, *n));
    let color = if current {
        tint
    } else if count == 0 {
        faint
    } else {
        regular
    };
    let value = date.day().to_string();
    if wide {
        let day_at = rect.left_top() + vec2(17., 16.);
        if current {
            p.circle_filled(day_at, 12., TEAL);
        }
        p.text(
            day_at,
            Align2::CENTER_CENTER,
            &value,
            FontId::proportional(15.),
            if current { Color32::WHITE } else { color },
        );
        let count_label = if count > 0 {
            format!("{count} 笔")
        } else if current {
            "今天".into()
        } else {
            String::new()
        };
        p.text(
            rect.right_top() + vec2(-8., 16.),
            Align2::RIGHT_CENTER,
            count_label,
            FontId::proportional(12.),
            faint,
        );
        if income > 0 {
            calendar_amount(
                ui,
                rect,
                rect.top() + 39.,
                &format!("+{}", money(income, currency)),
                tint,
            );
        }
        if spending > 0 {
            calendar_amount(
                ui,
                rect,
                rect.top() + 59.,
                &format!("−{}", money(spending, currency)),
                expense(ui),
            );
        }
        if count != 0 && income == 0 && spending == 0 {
            p.text(
                rect.right_bottom() - vec2(7., 14.),
                Align2::RIGHT_CENTER,
                "未计收支",
                FontId::proportional(12.),
                faint,
            );
        }
    } else {
        p.text(
            rect.center(),
            Align2::CENTER_CENTER,
            value,
            FontId::proportional(15.),
            color,
        );
        if count > 0 {
            p.circle_filled(egui::pos2(rect.center().x, rect.bottom() - 6.), 2., tint);
        }
    }
    let tooltip = format!(
        "{date}  ·  {count} 笔\n收入 {}\n支出 {}",
        money(income, currency),
        money(spending, currency)
    );
    if response.on_hover_text(tooltip).clicked() {
        *a = by_date(date, date);
    }
}

pub(super) fn calendar(ui: &mut Ui, book: &LocalBook, w: Window, a: &mut Action) {
    let mut days = BTreeMap::<NaiveDate, (Sum, usize)>::new();
    for r in book.rows.iter().filter(|r| w.contains(r.at)) {
        let entry = days.entry(Zone::Local.show(r.at).date()).or_default();
        entry.0.push(r, &book.currency);
        entry.1 += 1;
    }
    let today = Local::now().date_naive();
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(ui, "记账日历");
            muted(ui, format!("本期记账 {} 天", days.len()));
            let income = days.values().map(|(s, _)| s.income).sum();
            let spending = days.values().map(|(s, _)| s.expense).sum();
            ui.colored_label(ink(ui), format!("收入 {}", money(income, &book.currency)));
            ui.colored_label(
                expense(ui),
                format!("支出 {}", money(spending, &book.currency)),
            );
        });
        let wide = ui.available_width() >= 670.;
        if ui.available_width() >= 238. {
            ui.scope(|ui| {
                let gap = if wide { 6. } else { 3. };
                ui.spacing_mut().item_spacing = vec2(gap, gap);
                ui.columns(7, |cols| {
                    for (col, day) in cols
                        .iter_mut()
                        .zip(["一", "二", "三", "四", "五", "六", "日"])
                    {
                        let (rect, _) = col
                            .allocate_exact_size(vec2(col.available_width(), 22.), Sense::hover());
                        let label = if wide {
                            format!("周{day}")
                        } else {
                            day.to_owned()
                        };
                        col.painter().text(
                            rect.center(),
                            Align2::CENTER_CENTER,
                            label,
                            FontId::proportional(14.),
                            col.visuals().weak_text_color(),
                        );
                    }
                });
                let offset = w.first.weekday().num_days_from_monday() as usize;
                let len = (w.limit - w.first).num_days() as usize;
                for week in 0..(offset + len).div_ceil(7) {
                    ui.columns(7, |cols| {
                        for (n, col) in cols.iter_mut().enumerate() {
                            let cell = week * 7 + n;
                            if !(offset..offset + len).contains(&cell) {
                                continue;
                            }
                            let date = w.first + Days::new((cell - offset) as u64);
                            day_cell(
                                col,
                                date,
                                date == today,
                                days.get(&date),
                                &book.currency,
                                wide,
                                a,
                            );
                        }
                    });
                }
            });
        }
        if days.is_empty() {
            muted(ui, "本期暂无流水。");
            if button(ui, "记一笔") {
                *a = Action::New;
            }
        }
        if !wide {
            for (date, (sum, count)) in days {
                ui.horizontal_wrapped(|ui| {
                    if ui.link(date.to_string()).clicked() {
                        *a = by_date(date, date);
                    }
                    muted(ui, format!("{count} 笔"));
                    ui.colored_label(
                        ink(ui),
                        format!("收入 {}", money(sum.income, &book.currency)),
                    );
                    ui.colored_label(
                        expense(ui),
                        format!("支出 {}", money(sum.expense, &book.currency)),
                    );
                });
            }
        }
        muted(
            ui,
            "点击日期查看流水。笔数含转账，金额排除转账与不计入统计的流水。",
        );
    });
}

fn range(w: Window, mode: usize, start: &str, end: &str) -> Result<(NaiveDate, NaiveDate)> {
    let today = Local::now().date_naive();
    let at = if (w.first..w.limit).contains(&today) {
        today
    } else {
        w.first
    };
    let range = match mode {
        1 => (at, at),
        2 => {
            let from = at - Duration::days(i64::from(at.weekday().num_days_from_monday()));
            (from, from + Duration::days(6))
        }
        3 => {
            let from = w.month.with_month0(w.month.month0() / 3 * 3).ok_or(WHEN)?;
            (from, from + Months::new(3) - Days::new(1))
        }
        4 => {
            let from = w.month.with_month(1).ok_or(WHEN)?;
            (from, from + Months::new(12) - Days::new(1))
        }
        5 => (day(start)?, day(end)?),
        _ => (w.first, w.limit - Days::new(1)),
    };
    require(range.0 <= range.1, "起始日期不能晚于结束日期。")?;
    Ok(range)
}

fn previous(from: NaiveDate, to: NaiveDate, mode: usize) -> (NaiveDate, NaiveDate) {
    let last = from - Days::new(1);
    let first = match mode {
        0 => from - Months::new(1),
        3 => from - Months::new(3),
        4 => from - Months::new(12),
        _ => last - (to - from),
    };
    (first, last)
}

fn change(now: Amount, then: Amount) -> String {
    if then == 0 {
        return if now == 0 {
            "持平".into()
        } else {
            "暂无基数".into()
        };
    }
    format!("{:+.1}%", (now - then) as f64 * 100. / then as f64)
}

pub(super) struct Analysis {
    from: NaiveDate,
    to: NaiveDate,
    mode: usize,
    sum: Sum,
    last: Sum,
    year: Sum,
    net: Vec<(NaiveDate, Amount)>,
    grouped: Option<(usize, Vec<(String, Sum)>)>,
}

impl Analysis {
    fn new(book: &LocalBook, from: NaiveDate, to: NaiveDate, mode: usize) -> Self {
        let sum = totals(book, from, to);
        let (last_start, last_end) = previous(from, to, mode);
        let last = totals(book, last_start, last_end);
        let year = totals(book, from - Months::new(12), to - Months::new(12));
        let mut net = Vec::new();
        if mode == 4 {
            let today = Local::now().date_naive();
            for i in 0..12 {
                let date = from + Months::new(i + 1) - Days::new(1);
                if date.with_day(1).is_some_and(|start| start > today) {
                    break;
                }
                if let Ok((assets, debt)) = book.totals(&book.balances(Some(date.min(today)))) {
                    net.push((date, assets - debt));
                }
            }
        }
        Self {
            from,
            to,
            mode,
            sum,
            last,
            year,
            net,
            grouped: None,
        }
    }

    fn entries(&mut self, book: &LocalBook, group: usize) -> &[(String, Sum)] {
        if self.grouped.as_ref().is_none_or(|(mode, _)| *mode != group) {
            let (from, to, cur) = (self.from, self.to, &book.currency);
            let mut groups = BTreeMap::<String, Sum>::new();
            for r in book
                .rows
                .iter()
                .filter(|r| !r.no_stats && r.kind != Kind::Transfer)
            {
                let d = Zone::Local.show(r.at).date();
                if !(from..=to).contains(&d) {
                    continue;
                }
                let mut add = |s: &str| groups.entry(s.to_owned()).or_default().push(r, cur);
                match group {
                    0 => add(&r.category),
                    1 => add(&r.account),
                    2 if r.tags.is_empty() => add(""),
                    2 => {
                        for t in &r.tags {
                            add(t);
                        }
                    }
                    3 => add(&d.format(MONTH).to_string()),
                    _ => add(&d.to_string()),
                }
            }
            let mut entries: Vec<_> = groups.into_iter().collect();
            if group < 3 {
                entries.sort_by_key(|(_, s)| std::cmp::Reverse(s.expense));
            }
            self.grouped = Some((group, entries));
        }
        &self.grouped.as_ref().unwrap().1
    }
}

pub(super) fn statistics(
    ui: &mut Ui,
    book: &LocalBook,
    w: Window,
    desk: &mut Desk,
    a: &mut Action,
) {
    let mode = &mut desk.stats;
    ui.horizontal_wrapped(|ui| {
        for (i, label) in ["账期", "日", "周", "季度", "年度", "自定义"]
            .into_iter()
            .enumerate()
        {
            if ui.selectable_value(mode, i, label).clicked() && i == 5 && desk.start.is_empty() {
                desk.start = w.first.to_string();
                desk.end = (w.limit - Days::new(1)).to_string();
            }
        }
    });
    if *mode == 5 {
        ui.columns(2, |cols| {
            input(&mut cols[0], "起始日", &mut desk.start, "年-月-日", 10);
            input(&mut cols[1], "结束日", &mut desk.end, "年-月-日", 10);
        });
    }
    let (from, to) = match range(w, *mode, &desk.start, &desk.end) {
        Ok(pair) => pair,
        Err(e) => {
            muted(ui, e);
            return;
        }
    };
    let cur = &book.currency;
    let today = Local::now().date_naive();
    let elapsed_end = if (from..=to).contains(&today) {
        today
    } else {
        to
    };
    let days = (elapsed_end - from).num_days() as i128 + 1;
    if desk
        .cache
        .analysis
        .as_ref()
        .is_some_and(|old| (old.from, old.to, old.mode) != (from, to, *mode))
    {
        desk.cache.analysis = None;
    }
    let analysis = desk
        .cache
        .analysis
        .get_or_insert_with(|| Analysis::new(book, from, to, *mode));
    let (sum, last, year) = (&analysis.sum, &analysis.last, &analysis.year);
    let expenses = sum.expense;
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(
                ui,
                if *mode == 4 {
                    "年度收支报告"
                } else {
                    "收支分析"
                },
            );
            muted(ui, format!("{from} 至 {to}  ·  {} 笔", sum.count));
            if ui.link("查看流水").clicked() {
                *a = by_date(from, to);
            }
        });
        for (label, n, prev, prior) in [
            ("收入", sum.income, last.income, year.income),
            ("支出", sum.expense, last.expense, year.expense),
        ] {
            ui.horizontal_wrapped(|ui| {
                muted(ui, label);
                ui.strong(money(n, cur));
                muted(
                    ui,
                    format!("环比 {}   同比 {}", change(n, prev), change(n, prior)),
                );
            });
        }
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("结余 {}", money(sum.income - sum.expense, cur)));
            muted(
                ui,
                format!(
                    "日均支出 {}  ·  最大单笔支出 {}",
                    super::money(sum.expense / days, cur),
                    money(sum.largest, cur)
                ),
            );
        });
        muted(
            ui,
            format!("日均按 {days} 个自然日计算，当前区间截至今天。按交易当时折算金额统计，排除转账和不计入统计的流水。"),
        );
    });
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            for (i, text) in ["分类", "账户", "标签", "按月", "按日"]
                .into_iter()
                .enumerate()
            {
                ui.selectable_value(&mut desk.group, i, text);
            }
        });
        let entries = analysis.entries(book, desk.group);
        if entries.is_empty() {
            muted(ui, "所选时间内暂无收支。");
        }
        let limit = if desk.expanded { usize::MAX } else { 50 };
        for (name, acc) in entries.iter().take(limit) {
            ui.horizontal_wrapped(|ui| {
                if name.is_empty() {
                    muted(ui, "未指定");
                } else if ui.link(name).clicked() {
                    let mut f = Filter {
                        date_from: from.to_string(),
                        date_to: to.to_string(),
                        ..Default::default()
                    };
                    match desk.group {
                        0 => f.category.clone_from(name),
                        1 => f.account.clone_from(name),
                        2 => f.tag.clone_from(name),
                        3 => {
                            if let Ok(month) = day(&format!("{name}-01")) {
                                f.date_from = month.max(from).to_string();
                                f.date_to =
                                    (month + Months::new(1) - Days::new(1)).min(to).to_string();
                            }
                        }
                        _ => {
                            f.date_from.clone_from(name);
                            f.date_to.clone_from(name);
                        }
                    }
                    *a = Action::Find(f);
                }
                muted(ui, format!("{} 笔", acc.count));
                ui.label(format!(
                    "收入 {}   支出 {}",
                    money(acc.income, cur),
                    money(acc.expense, cur)
                ));
                if expenses != 0 {
                    muted(
                        ui,
                        format!(
                            "支出占比 {:.1}%",
                            acc.expense as f64 * 100. / expenses as f64
                        ),
                    );
                }
            });
        }
        if entries.len() > 50
            && button(
                ui,
                if desk.expanded {
                    "收起"
                } else {
                    "展开全部分组"
                },
            )
        {
            desk.expanded = !desk.expanded;
        }
        if desk.group == 2 {
            muted(ui, "多标签流水会分别计入各标签，分组合计可能超过总额。");
        }
    });
    if *mode == 4 {
        card(ui, |ui| {
            title(ui, "月末净资产");
            muted(
                ui,
                "按现有账户的期初余额与所选月末前流水，使用当前汇率估算。",
            );
            for (date, n) in &analysis.net {
                pair(ui, &date.format(MONTH).to_string(), &money(*n, cur));
            }
        });
    }
}
