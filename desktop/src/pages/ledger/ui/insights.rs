use super::super::local::day;
use super::super::local::exact_money as money;
use super::super::operations::Run;
use super::*;
use chrono::{Datelike, Days, Duration, Local};
use std::collections::BTreeMap;
mod trends;

use super::super::operations::report::{annual_start, Highlights, Series};
pub(super) use super::super::operations::report::{totals, Sum};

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
    selected: bool,
    summary: Option<&Day>,
    currency: &str,
    wide: bool,
    a: &mut Action,
) -> bool {
    let height = if wide { 74. } else { 39. };
    let (rect, response) =
        ui.allocate_exact_size(vec2(ui.available_width(), height), Sense::click());
    let response = response.on_hover_cursor(egui::CursorIcon::PointingHand);
    let hovered = response.hovered() || response.has_focus();
    let tint = ink(ui);
    let faint = ui.visuals().weak_text_color();
    let regular = ui.visuals().text_color();
    let bg = if selected {
        tint.gamma_multiply(if ui.visuals().dark_mode { 0.29 } else { 0.18 })
    } else if current || hovered {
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
    if selected || hovered {
        p.rect_stroke(
            rect,
            8,
            egui::Stroke::new(if selected { 1.8_f32 } else { 1.0_f32 }, tint),
            egui::StrokeKind::Inside,
        );
    }
    let (income, spending, count) =
        summary.map_or((0, 0, 0), |d| (d.sum.income, d.sum.expense, d.rows.len()));
    let color = if current {
        tint
    } else if count == 0 {
        faint
    } else {
        regular
    };
    let pending = summary.map_or(0, |d| d.due.len());
    if pending != 0 {
        p.circle_filled(rect.left_bottom() + vec2(7., -7.), 2.6, expense(ui));
    }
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
        "{date}  ·  {count} 笔  ·  待记 {pending} 笔\n收入 {}\n支出 {}",
        money(income, currency),
        money(spending, currency)
    );
    let response = response.on_hover_text(tooltip);
    if response.double_clicked() {
        *a = by_date(date, date);
    }
    response.clicked()
}

#[derive(Default)]
struct Day {
    sum: Sum,
    rows: Vec<usize>,
    due: Vec<usize>,
}

pub(super) struct Calendar {
    from: NaiveDate,
    days: BTreeMap<NaiveDate, Day>,
    selected: NaiveDate,
    expanded: bool,
    sunday: bool,
}

impl Calendar {
    fn new(book: &LocalBook, w: Window, today: NaiveDate) -> Self {
        let mut days = BTreeMap::<NaiveDate, Day>::new();
        for (index, row) in book
            .rows
            .iter()
            .enumerate()
            .filter(|(_, r)| w.contains(r.at))
        {
            let entry = days.entry(Zone::Local.show(row.at).date()).or_default();
            entry.sum.push(row, &book.currency);
            entry.rows.push(index);
        }
        for (i, p) in book
            .plans
            .iter()
            .enumerate()
            .filter(|(_, p)| p.enabled && p.interval > 0)
        {
            // Seek close to the period before enumerating. This also handles a long posting backlog.
            let mut plan = p.clone();
            let delta = (w.first - p.anchor).num_days().max(0) as u32;
            let months = (12 * (w.first.year() - p.anchor.year()) + w.first.month() as i32
                - p.anchor.month() as i32)
                .max(0) as u32;
            let units = match p.cycle {
                0 => delta,
                1 => delta / 7,
                2 => months,
                _ => months / 12,
            };
            plan.index = p.index.max(units / p.interval.max(1));
            while let Some(d) = plan.next() {
                if d >= w.limit {
                    break;
                }
                if d >= w.first {
                    days.entry(d).or_default().due.push(i);
                }
                let Some(next) = plan.index.checked_add(1) else {
                    break;
                };
                plan.index = next;
            }
        }
        let selected = if (w.first..w.limit).contains(&today) {
            today
        } else {
            days.keys().next_back().copied().unwrap_or(w.first)
        };
        Self {
            from: w.first,
            days,
            selected,
            expanded: false,
            sunday: false,
        }
    }
}

pub(super) fn calendar(
    ui: &mut Ui,
    book: &LocalBook,
    w: Window,
    cache: &mut LocalCache,
    a: &mut Action,
) {
    let today = Local::now().date_naive();
    if cache.calendar.as_ref().is_some_and(|c| c.from != w.first) {
        cache.calendar = None;
    }
    let cal = cache
        .calendar
        .get_or_insert_with(|| Calendar::new(book, w, today));
    let days = &cal.days;
    let mut pick = cal.selected;
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(ui, "记账日历");
            let active = days.values().filter(|d| !d.rows.is_empty()).count();
            let pending = days.values().map(|d| d.due.len()).sum::<usize>();
            muted(ui, format!("本期记账 {active} 天"));
            if pending > 0 {
                ui.colored_label(expense(ui), format!("橙点 · 待记 {pending} 笔"));
            }
            if (w.first..w.limit).contains(&today) && ui.link("选中今天").clicked() {
                pick = today;
            }
            ui.checkbox(&mut cal.sunday, "周日开始");
            if w.first <= today && active > 0 && button(ui, "月度分享卡") {
                *a = Action::Tool(Run::Poster(false));
            }
        });
        ui.horizontal_wrapped(|ui| {
            let income: Amount = days.values().map(|d| d.sum.income).sum();
            let spending: Amount = days.values().map(|d| d.sum.expense).sum();
            ui.colored_label(ink(ui), format!("收入 {}", money(income, &book.currency)));
            ui.colored_label(
                expense(ui),
                format!("支出 {}", money(spending, &book.currency)),
            );
            ui.strong(format!("结余 {}", money(income - spending, &book.currency)));
        });
        let wide = ui.available_width() >= 670.;
        if ui.available_width() >= 200. {
            ui.scope(|ui| {
                let gap = if wide { 6. } else { 3. };
                ui.spacing_mut().item_spacing = vec2(gap, gap);
                ui.columns(7, |cols| {
                    for (col, day) in cols.iter_mut().zip(if cal.sunday {
                        ["日", "一", "二", "三", "四", "五", "六"]
                    } else {
                        ["一", "二", "三", "四", "五", "六", "日"]
                    }) {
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
                let offset = (if cal.sunday {
                    w.first.weekday().num_days_from_sunday()
                } else {
                    w.first.weekday().num_days_from_monday()
                }) as usize;
                let len = (w.limit - w.first).num_days() as usize;
                for week in 0..(offset + len).div_ceil(7) {
                    ui.columns(7, |cols| {
                        for (n, col) in cols.iter_mut().enumerate() {
                            let cell = week * 7 + n;
                            if !(offset..offset + len).contains(&cell) {
                                continue;
                            }
                            let date = w.first + Days::new((cell - offset) as u64);
                            if day_cell(
                                col,
                                date,
                                date == today,
                                date == cal.selected,
                                days.get(&date),
                                &book.currency,
                                wide,
                                a,
                            ) {
                                pick = date;
                            }
                        }
                    });
                }
            });
        }
        muted(ui, "单击日期展开明细，双击打开当天流水。待记计划、转账和不计统计的流水不计入收支。分享卡截至今天。");
    });
    if pick != cal.selected {
        cal.expanded = false;
        cal.selected = pick;
    }
    card(ui, |ui| {
        let data = days.get(&pick);
        ui.horizontal_wrapped(|ui| {
            title(
                ui,
                format!("{pick} {}", if pick == today { "· 今天" } else { "" }),
            );
            if let Some(d) = data {
                muted(
                    ui,
                    format!(
                        "{} 笔  ·  收入 {}  ·  支出 {}",
                        d.rows.len(),
                        money(d.sum.income, &book.currency),
                        money(d.sum.expense, &book.currency)
                    ),
                );
            }
            if primary(ui, "＋  记在这天") {
                *a = Action::Tool(Run::Dated(pick));
            }
            if data.is_some_and(|d| !d.rows.is_empty()) && button(ui, "管理当天流水") {
                *a = by_date(pick, pick);
            }
        });
        let Some(d) = data else {
            muted(ui, "当天没有流水或待记计划。");
            return;
        };
        for &index in &d.due {
            let Some(p) = book.plans.get(index) else {
                continue;
            };
            ui.horizontal_wrapped(|ui| {
                ui.colored_label(expense(ui), format!("待记  {}", p.clock));
                ui.label(format!(
                    "{}   {}",
                    p.template.category_label(),
                    p.template.amount_label()
                ));
                if ui.link("编辑周期计划").clicked() {
                    *a = Action::LocalCommand(Command::EditPlan(index));
                }
            });
        }
        for &index in d
            .rows
            .iter()
            .take(if cal.expanded { usize::MAX } else { 8 })
        {
            let Some(row) = book.rows.get(index) else {
                continue;
            };
            ui.push_id(index, |ui| {
                ui.horizontal_wrapped(|ui| {
                    muted(ui, Zone::Local.show(row.at).format("%H:%M").to_string());
                    if ui.link(row.category_label()).clicked() {
                        *a = Action::LocalCommand(Command::Row(row.id.clone()));
                    }
                    ui.strong(row.amount_label());
                    muted(ui, row.account_label());
                    if row.no_stats && row.kind != Kind::Transfer {
                        muted(ui, "不计收支");
                    }
                    if !row.note.is_empty() {
                        ui.add(egui::Label::new(&row.note).truncate());
                    }
                })
            });
        }
        if d.rows.len() > 8
            && button(
                ui,
                if cal.expanded {
                    "收起"
                } else {
                    "展开当天全部流水"
                },
            )
        {
            cal.expanded = !cal.expanded;
        }
    });
}

fn range(
    book: &LocalBook,
    w: Window,
    mode: usize,
    start: &str,
    end: &str,
) -> Result<(NaiveDate, NaiveDate, NaiveDate)> {
    let today = Local::now().date_naive();
    let at = if (w.first..w.limit).contains(&today) {
        today
    } else {
        w.first
    };
    let (from, limit) = match mode {
        1 => (at, at),
        2 => {
            let from = at - Duration::days(i64::from(at.weekday().num_days_from_monday()));
            (from, from + Duration::days(6))
        }
        3 => {
            let from = w.first.with_month0(w.first.month0() / 3 * 3).ok_or(WHEN)?;
            (from, from + Months::new(3) - Days::new(1))
        }
        4 => {
            let from = annual_start(w);
            (from, from + Months::new(12) - Days::new(1))
        }
        5 => (day(start)?, day(end)?),
        6 => (today - Days::new(6), today),
        7 => (today - Days::new(29), today),
        8 => (today - Days::new(89), today),
        9 => (
            book.rows
                .last()
                .map_or(today, |r| Zone::Local.show(r.at).date().min(today)),
            today,
        ),
        10 => (today, today),
        11 => (today - Days::new(1), today - Days::new(1)),
        _ => (w.first, w.limit - Days::new(1)),
    };
    require(from <= limit, "起始日期不能晚于结束日期。")?;
    require(
        from <= today,
        "还没有到这个日期。未来计划与流水可在记账日历中查看。",
    )?;
    Ok((from, limit.min(today), limit))
}

fn change(now: Amount, then: Amount) -> String {
    if then == 0 {
        return if now == 0 {
            "持平".into()
        } else {
            "无基数".into()
        };
    }
    format!("{:+.1}%", (now - then) as f64 * 100. / (then as f64).abs())
}

fn counted(from: NaiveDate, to: NaiveDate, kind: Option<Kind>) -> Filter {
    let mut filter = Filter {
        date_from: from.to_string(),
        date_to: to.to_string(),
        kind,
        ..Default::default()
    };
    filter.extra.stats = Some(true);
    filter
}

struct Comparison {
    from: NaiveDate,
    to: NaiveDate,
    sum: Sum,
}

impl Comparison {
    fn new(
        book: &LocalBook,
        from: NaiveDate,
        to: NaiveDate,
        whole_period: bool,
        months: u32,
    ) -> Self {
        let (start, last) = if months > 0 {
            let end = if whole_period {
                to + Days::new(1) - Months::new(months) - Days::new(1)
            } else {
                to - Months::new(months)
            };
            (
                from - Months::new(months),
                end.max(from - Months::new(months)),
            )
        } else {
            (from - (to - from) - Days::new(1), from - Days::new(1))
        };
        Self {
            from: start,
            to: last,
            sum: totals(book, start, last),
        }
    }
}

type Ranking = ((usize, Kind, bool), Vec<(String, Sum)>);

pub(super) struct Analysis {
    series: Series,
    highlights: Highlights,
    mode: usize,
    last: Comparison,
    year: Comparison,
    compare: usize,
    net: Vec<(NaiveDate, Amount)>,
    net_point: Option<usize>,
    line: usize,
    point: Option<usize>,
    kind: Kind,
    parents: bool,
    grouped: Option<Ranking>,
}

impl Analysis {
    fn new(
        book: &LocalBook,
        from: NaiveDate,
        to: NaiveDate,
        limit: NaiveDate,
        mode: usize,
    ) -> Self {
        let (series, highlights) = Series::collect(book, from, to, mode);
        let months = match mode {
            0 => 1,
            3 => 3,
            4 => 12,
            _ => 0,
        };
        let whole_period = months > 0 && limit == to;
        let last = Comparison::new(book, from, to, whole_period, months);
        let year = Comparison::new(book, from, to, whole_period, 12);
        let mut net = Vec::new();
        if mode == 4 {
            for span in &series.spans {
                if let Ok((assets, debt)) = book.totals(&book.balances(Some(span.to))) {
                    net.push((span.to, assets - debt));
                }
            }
        }
        let kind = if series.sum.expense == 0 && series.sum.income != 0 {
            Kind::Income
        } else {
            Kind::Expense
        };
        Self {
            series,
            highlights,
            mode,
            last,
            year,
            compare: 0,
            net,
            net_point: None,
            line: usize::from(kind == Kind::Income),
            point: None,
            kind,
            parents: true,
            grouped: None,
        }
    }

    fn entries(&mut self, book: &LocalBook, group: usize) -> &[(String, Sum)] {
        let key = (group, self.kind, self.parents);
        if self.grouped.as_ref().is_none_or(|(old, _)| *old != key) {
            let mut groups = BTreeMap::<String, Sum>::new();
            for r in book
                .rows
                .iter()
                .filter(|r| !r.no_stats && r.kind == self.kind)
            {
                let date = Zone::Local.show(r.at).date();
                if !(self.series.from..=self.series.to).contains(&date) {
                    continue;
                }
                let mut add = |s: &str| {
                    groups
                        .entry(s.to_owned())
                        .or_default()
                        .push(r, &book.currency)
                };
                match group {
                    0 if self.parents => add(book
                        .category(r.kind, &r.category)
                        .filter(|c| !c.parent.is_empty())
                        .map_or(r.category.as_str(), |c| c.parent.as_str())),
                    0 => add(&r.category),
                    1 => add(&r.account),
                    2 if r.tags.is_empty() => add(""),
                    2 => {
                        for tag in &r.tags {
                            add(tag);
                        }
                    }
                    3 => add(&period(Zone::Local, r.at, book.first)
                        .format(MONTH)
                        .to_string()),
                    _ => add(&date.to_string()),
                }
            }
            let mut entries: Vec<_> = groups.into_iter().collect();
            entries.sort_by_key(|(_, s)| std::cmp::Reverse(s.amount(Some(self.kind))));
            self.grouped = Some((key, entries));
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
    ui.horizontal_wrapped(|ui| {
        for (i, label) in [
            "账期",
            "日",
            "周",
            "季度",
            "年度报告",
            "自定义",
            "近7天",
            "近30天",
            "近90天",
            "全部",
            "今天",
            "昨天",
        ]
        .into_iter()
        .enumerate()
        {
            if ui.selectable_value(&mut desk.stats, i, label).clicked()
                && i == 5
                && desk.start.is_empty()
            {
                desk.start = w.first.to_string();
                desk.end = (w.limit - Days::new(1))
                    .min(Local::now().date_naive())
                    .to_string();
            }
        }
    });
    if matches!(desk.stats, 3 | 4) {
        let (months, prev, next) = if desk.stats == 4 {
            (12, "上一年", "下一年")
        } else {
            (3, "上一季度", "下一季度")
        };
        ui.horizontal_wrapped(|ui| {
            if button(ui, prev) {
                *a = Action::Tool(Run::ReportMonth(w.month - Months::new(months)));
            }
            let today = period(Zone::Local, chrono::Utc::now(), book.first);
            let target = w.month + Months::new(months);
            let can_advance = if desk.stats == 4 {
                target.year() <= today.year()
            } else {
                (target.year(), target.month0() / 3) <= (today.year(), today.month0() / 3)
            };
            if ui.add_enabled(can_advance, Button::new(next)).clicked() {
                *a = Action::Tool(Run::ReportMonth(target));
            }
            if ui
                .link(if desk.stats == 4 {
                    "本年度"
                } else {
                    "本季度"
                })
                .clicked()
            {
                *a = Action::Tool(Run::ReportMonth(today));
            }
        });
    }
    if desk.stats == 5 {
        ui.columns(2, |cols| {
            input(&mut cols[0], "起始日", &mut desk.start, "年-月-日", 10);
            input(&mut cols[1], "结束日", &mut desk.end, "年-月-日", 10);
        });
        ui.horizontal_wrapped(|ui| {
            for (name, delta) in [("前一段", -1), ("后一段", 1)] {
                if button(ui, name) {
                    if let (Ok(from), Ok(to)) = (day(&desk.start), day(&desk.end)) {
                        let step = Duration::days(((to - from).num_days() + 1).max(1) * delta);
                        desk.start = (from + step).to_string();
                        desk.end = (to + step).to_string();
                    }
                }
            }
            if ui.link("本账期").clicked() {
                desk.start = w.first.to_string();
                desk.end = (w.limit - Days::new(1)).to_string();
            }
        });
    }
    let mode = desk.stats;
    let (from, to, limit) = match range(book, w, mode, &desk.start, &desk.end) {
        Ok(pair) => pair,
        Err(e) => {
            muted(ui, e);
            return;
        }
    };
    if desk
        .cache
        .analysis
        .as_ref()
        .is_some_and(|old| (old.series.from, old.series.to, old.mode) != (from, to, mode))
    {
        desk.cache.analysis = None;
        desk.expanded = false;
    }
    let analysis = desk
        .cache
        .analysis
        .get_or_insert_with(|| Analysis::new(book, from, to, limit, mode));
    trends::overview(ui, book, analysis, a);
    if analysis.series.sum.count != 0 {
        trends::line(ui, book, analysis, a);
        trends::ranks(ui, book, analysis, &mut desk.group, &mut desk.expanded, a);
    }
    if mode == 4 {
        trends::annual(ui, book, analysis, a);
    }
}
