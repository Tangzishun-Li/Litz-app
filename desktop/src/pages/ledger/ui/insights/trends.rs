use super::super::{money as rounded, wealth};
use super::*;

fn metric(
    ui: &mut Ui,
    label: &str,
    kind: Option<Kind>,
    series: &Series,
    compare: Option<&Comparison>,
    book: &LocalBook,
    a: &mut Action,
) {
    let amount = series.sum.amount(kind);
    let color = match kind {
        Some(Kind::Income) => ink(ui),
        Some(Kind::Expense) => expense(ui),
        _ => ui.visuals().text_color(),
    };
    ui.horizontal_wrapped(|ui| {
        muted(ui, label);
        if ui
            .link(money(amount, &book.currency))
            .on_hover_text("查看相关流水")
            .clicked()
        {
            *a = Action::Find(counted(series.from, series.to, kind));
        }
    });
    if let Some(prev) = compare {
        let old = prev.sum.amount(kind);
        ui.horizontal_wrapped(|ui| {
            ui.colored_label(color, change(amount, old));
            muted(ui, format!("差额 {}", money(amount - old, &book.currency)));
        });
        muted(ui, format!("对比期 {}", money(old, &book.currency)));
    }
}

pub(super) fn overview(ui: &mut Ui, book: &LocalBook, data: &mut Analysis, a: &mut Action) {
    let s = &data.series;
    let cur = &book.currency;
    let annual = data.mode == 4;
    let days = Amount::from((s.to - s.from).num_days() + 1);
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(
                ui,
                if annual {
                    format!("{} 年度报告", s.from.year())
                } else {
                    "收支分析".to_string()
                },
            );
            muted(
                ui,
                format!("{} 至 {}  ·  {} 笔计入收支", s.from, s.to, s.sum.count),
            );
            if ui.link("查看流水").clicked() {
                *a = Action::Find(counted(s.from, s.to, None));
            }
            if matches!(data.mode, 0 | 4)
                && s.records != 0
                && button(
                    ui,
                    if annual {
                        "生成年度分享卡"
                    } else {
                        "生成月度分享卡"
                    },
                )
            {
                *a = Action::Tool(Run::Poster(annual));
            }
        });
        if data.mode != 9 {
            ui.horizontal_wrapped(|ui| {
                if annual {
                    muted(ui, "对比上年");
                } else {
                    ui.selectable_value(&mut data.compare, 0, "环比");
                    ui.selectable_value(&mut data.compare, 1, "同比");
                }
                let prev = if data.compare == 0 {
                    &data.last
                } else {
                    &data.year
                };
                muted(ui, format!("{} 至 {}", prev.from, prev.to));
                if prev.from.year() >= 2 && ui.link("对比流水").clicked() {
                    *a = Action::Find(counted(prev.from, prev.to, None));
                }
            });
        }
        let compare = (data.mode != 9).then_some(if data.compare == 0 {
            &data.last
        } else {
            &data.year
        });
        let metrics = [
            ("收入", Some(Kind::Income)),
            ("支出", Some(Kind::Expense)),
            ("结余", None),
        ];
        ui.add_space(5.);
        if ui.available_width() >= 640. {
            ui.columns(3, |cols| {
                for (col, (label, kind)) in cols.iter_mut().zip(metrics) {
                    metric(col, label, kind, s, compare, book, a);
                }
            });
        } else {
            for (label, kind) in metrics {
                metric(ui, label, kind, s, compare, book, a);
            }
        }
        ui.separator();
        ui.horizontal_wrapped(|ui| {
            muted(
                ui,
                format!(
                    "日均支出 {}  ·  最大单笔支出 {}",
                    rounded(s.sum.expense / days, cur),
                    money(s.sum.largest, cur)
                ),
            );
            if s.sum.income > 0 {
                muted(
                    ui,
                    format!(
                        "结余率 {:.1}%",
                        (s.sum.income - s.sum.expense) as f64 * 100. / s.sum.income as f64
                    ),
                );
            }
        });
        muted(
            ui,
            format!("按 {days} 个自然日计算。折算采用记账时汇率，收支不含转账与不计入统计的流水。"),
        );
        if s.sum.count == 0 {
            muted(ui, "这段时间没有计入统计的收支。");
        }
    });
}

pub(super) fn line(ui: &mut Ui, book: &LocalBook, data: &mut Analysis, a: &mut Action) {
    let spans = &data.series.spans;
    if spans.is_empty() {
        return;
    }
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(ui, "收支趋势");
            for (n, label) in ["支出", "收入", "结余"].into_iter().enumerate() {
                ui.selectable_value(&mut data.line, n, label);
            }
            muted(ui, "悬停看数值，单击固定日期");
        });
        let (kind, color) = match data.line {
            1 => (Some(Kind::Income), ink(ui)),
            2 => (
                None,
                if ui.visuals().dark_mode {
                    Color32::from_rgb(147, 190, 255)
                } else {
                    Color32::from_rgb(38, 97, 170)
                },
            ),
            _ => (Some(Kind::Expense), expense(ui)),
        };
        let values: Vec<_> = spans.iter().map(|b| b.sum.amount(kind)).collect();
        let interval =
            ((spans.len() as f32 * 47. / ui.available_width().max(40.)).ceil() as usize).max(1);
        let labels: Vec<_> = spans
            .iter()
            .enumerate()
            .map(|(i, b)| {
                if i % interval == 0 {
                    b.label.clone()
                } else {
                    String::new()
                }
            })
            .collect();
        let mut active = wealth::spark(ui, &labels, &values, &mut data.point, color);
        ui.horizontal_wrapped(|ui| {
            if ui.add_enabled(active > 0, Button::new("前一段")).clicked() {
                active = active.saturating_sub(1);
                data.point = Some(active);
            }
            if ui
                .add_enabled(active + 1 < spans.len(), Button::new("后一段"))
                .clicked()
            {
                active = (active + 1).min(spans.len() - 1);
                data.point = Some(active);
            }
            let span = &spans[active];
            let label = if span.from == span.to {
                span.from.to_string()
            } else {
                format!("{} 至 {}", span.from, span.to)
            };
            ui.strong(label);
            ui.colored_label(color, money(values[active], &book.currency));
            if ui.link("查看对应流水").clicked() {
                *a = Action::Find(counted(span.from, span.to, kind));
            }
        });
        let summary = &spans[active].sum;
        muted(
            ui,
            format!(
                "收入 {}   支出 {}   结余 {}   共 {} 笔",
                money(summary.income, &book.currency),
                money(summary.expense, &book.currency),
                money(summary.income - summary.expense, &book.currency),
                summary.count
            ),
        );
    });
}

fn drill(
    group: usize,
    name: &str,
    kind: Kind,
    parents: bool,
    first: u32,
    from: NaiveDate,
    to: NaiveDate,
) -> Action {
    let mut f = counted(from, to, Some(kind));
    match group {
        0 => {
            f.category = name.to_owned();
            f.extra.children = parents && !name.is_empty();
            f.extra.no_category = name.is_empty();
        }
        1 => {
            f.account = name.to_owned();
            f.extra.no_account = name.is_empty();
        }
        2 => {
            f.tag = name.to_owned();
            f.extra.no_tag = name.is_empty();
        }
        3 => {
            if let Ok(begin) = NaiveDate::parse_from_str(&format!("{name}-{first:02}"), "%Y-%m-%d")
            {
                f.date_from = begin.max(from).to_string();
                f.date_to = (begin + Months::new(1) - Days::new(1)).min(to).to_string();
            }
        }
        _ => {
            f.date_from = name.to_owned();
            f.date_to = name.to_owned();
        }
    }
    Action::Find(f)
}

pub(super) fn ranks(
    ui: &mut Ui,
    book: &LocalBook,
    data: &mut Analysis,
    group: &mut usize,
    expanded: &mut bool,
    a: &mut Action,
) {
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(ui, "构成与排行");
            for kind in [Kind::Expense, Kind::Income] {
                if ui
                    .selectable_value(&mut data.kind, kind, kind.label())
                    .changed()
                {
                    *expanded = false;
                }
            }
        });
        ui.horizontal_wrapped(|ui| {
            for (i, text) in ["分类", "账户", "标签", "账月", "按日"]
                .into_iter()
                .enumerate()
            {
                if ui.selectable_value(group, i, text).changed() {
                    *expanded = false;
                }
            }
            if *group == 0 {
                ui.checkbox(&mut data.parents, "合并子分类");
            }
        });
        let (kind, parents) = (data.kind, data.parents);
        let (from, to) = (data.series.from, data.series.to);
        let total = data.series.sum.amount(Some(kind));
        let color = if kind == Kind::Income {
            ink(ui)
        } else {
            expense(ui)
        };
        let entries = data.entries(book, *group);
        if entries.is_empty() {
            muted(ui, "所选时段没有这类收支。");
            return;
        }
        let limit = if *expanded { usize::MAX } else { 8 };
        if *group == 2 {
            muted(
                ui,
                "多标签流水按每个标签分别统计，各项占比相加可能超过 100%。",
            );
        }
        if *group == 3 && book.first != 1 {
            muted(
                ui,
                format!(
                    "每月 {} 日起计算账期，仅统计与所选日期相交的部分。",
                    book.first
                ),
            );
        }
        for (i, (name, sum)) in entries.iter().take(limit).enumerate() {
            let value = sum.amount(Some(kind));
            let fraction = if total == 0 {
                0.
            } else {
                value as f64 / total as f64
            };
            let label = if name.is_empty() {
                "未指定"
            } else {
                name.as_str()
            };
            let open = || drill(*group, name, kind, parents, book.first, from, to);
            ui.push_id(i, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui.link(format!("{:02}   {label}", i + 1)).clicked() {
                        *a = open();
                    }
                    muted(ui, format!("{} 笔", sum.count));
                    ui.strong(money(value, &book.currency));
                    ui.colored_label(color, format!("{:.1}%", fraction * 100.));
                });
                let (area, response) =
                    ui.allocate_exact_size(vec2(ui.available_width(), 8.), Sense::click());
                ui.painter()
                    .rect_filled(area, 4, color.gamma_multiply(0.10));
                let mut fill = area;
                fill.max.x = area.min.x + area.width() * fraction.clamp(0., 1.) as f32;
                ui.painter().rect_filled(fill, 4, color);
                if response
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .on_hover_text("查看这一组流水")
                    .clicked()
                {
                    *a = open();
                }
            });
        }
        if entries.len() > 8
            && button(
                ui,
                if *expanded {
                    "收起"
                } else {
                    "展开全部排行"
                },
            )
        {
            *expanded = !*expanded;
        }
    });
}

fn moment(ui: &mut Ui, book: &LocalBook, index: usize, label: &str, a: &mut Action) {
    if let Some(row) = book.rows.get(index) {
        ui.horizontal_wrapped(|ui| {
            muted(ui, label);
            if ui
                .link(
                    Zone::Local
                        .show(row.at)
                        .format("%Y-%m-%d %H:%M")
                        .to_string(),
                )
                .clicked()
            {
                *a = Action::LocalCommand(Command::Row(row.id.clone()));
            }
            ui.label(row.category_label());
            ui.strong(row.amount_label());
            if row.kind != Kind::Transfer && row.currency != book.currency {
                muted(
                    ui,
                    format!("折合 {}", money(row.base(&book.currency), &book.currency)),
                );
            }
        });
    }
}

pub(super) fn annual(ui: &mut Ui, book: &LocalBook, data: &mut Analysis, a: &mut Action) {
    let s = &data.series;
    let h = &data.highlights;
    let cur = &book.currency;
    if s.records > 0 {
        card(ui, |ui| {
            title(ui, "我的记账习惯");
            ui.horizontal_wrapped(|ui| {
                ui.strong(format!("记账 {} 天  ·  {} 笔", s.active, s.records));
                muted(
                    ui,
                    format!("最长连续 {} 天  ·  截至期末连续 {} 天", s.longest, s.tail),
                );
                if ui.link("年度全部流水").clicked() {
                    *a = by_date(s.from, s.to);
                }
            });
            let week = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"];
            let busiest = s
                .weekdays
                .iter()
                .enumerate()
                .max_by_key(|(_, n)| **n)
                .map_or(0, |(i, _)| i);
            let hour = s
                .hours
                .iter()
                .enumerate()
                .max_by_key(|(_, n)| **n)
                .map_or(0, |(i, _)| i);
            ui.horizontal_wrapped(|ui| {
                muted(
                    ui,
                    format!("最常记账 {}  ·  最多发生在 {hour:02} 时段", week[busiest]),
                );
                if let Some((date, n)) = h.peak_day {
                    if ui.link(format!("最忙一天 {date} · {n} 笔")).clicked() {
                        *a = by_date(date, date);
                    }
                }
            });
            muted(ui, "习惯按流水发生时间统计，包含不计收支和转账。");
            let positive = s
                .spans
                .iter()
                .filter(|b| b.sum.income > b.sum.expense)
                .count();
            let months = s.spans.iter().filter(|b| b.sum.count != 0).count();
            let mut awards = Vec::new();
            if let Some(threshold) = [365, 180, 100, 60, 30, 14, 7, 3]
                .into_iter()
                .find(|&d| s.longest >= d)
            {
                awards.push(format!("连续记账 {threshold} 天"));
            }
            if months == 12 {
                awards.push("十二个账月都有收支".into());
            }
            if positive > 0 {
                awards.push(format!("{positive} 个账月收支有余"));
            }
            if s.active >= 100 {
                awards.push("累计记账百日".into());
            }
            if awards.is_empty() {
                awards.push("留下本年度第一笔记录".into());
            }
            ui.horizontal_wrapped(|ui| {
                title(ui, "年度成就");
                for award in awards {
                    ui.colored_label(ink(ui), award);
                }
            });
            if let Some(first) = h.first {
                moment(ui, book, first, "第一笔", a);
            }
        });
    }
    if s.sum.count != 0 {
        card(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                title(ui, "各月收支");
                let n = s.spans.len().max(1) as Amount;
                muted(
                    ui,
                    format!(
                        "月均收入 {}  ·  月均支出 {}",
                        rounded(s.sum.income / n, cur),
                        rounded(s.sum.expense / n, cur)
                    ),
                );
            });
            for block in &s.spans {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .link(&block.label)
                        .on_hover_text(format!("{} 至 {}", block.from, block.to))
                        .clicked()
                    {
                        *a = Action::Find(counted(block.from, block.to, None));
                    }
                    ui.colored_label(ink(ui), format!("收入 {}", money(block.sum.income, cur)));
                    ui.colored_label(
                        expense(ui),
                        format!("支出 {}", money(block.sum.expense, cur)),
                    );
                    ui.strong(format!(
                        "结余 {}",
                        money(block.sum.income - block.sum.expense, cur)
                    ));
                    muted(ui, format!("{} 笔", block.sum.count));
                });
            }
        });
        card(ui, |ui| {
            title(ui, "年度大额收支");
            muted(
                ui,
                "按交易发生时的本位币金额各取前三笔。点击日期查看原始流水。",
            );
            for (label, list) in [("支出", &h.expenses), ("收入", &h.incomes)] {
                for (n, &index) in list.iter().enumerate() {
                    moment(ui, book, index, &format!("{label}  {}", n + 1), a);
                }
            }
        });
    }
    if !data.net.is_empty() && !book.accounts.is_empty() {
        card(ui, |ui| {
            title(ui, "月末净资产");
            muted(
                ui,
                "按账户期初余额、期末前的流水和当前汇率估算。当前账月截至今天。",
            );
            let labels: Vec<_> = data
                .net
                .iter()
                .map(|(d, _)| {
                    let month = if d.day() < book.first {
                        *d - Months::new(1)
                    } else {
                        *d
                    };
                    format!("{}月", month.month())
                })
                .collect();
            let values: Vec<_> = data.net.iter().map(|(_, amount)| *amount).collect();
            let color = ink(ui);
            let active = wealth::spark(ui, &labels, &values, &mut data.net_point, color);
            let (date, value) = data.net[active];
            ui.horizontal_wrapped(|ui| {
                muted(ui, format!("截至 {date}"));
                ui.strong(money(value, cur));
                if active > 0 {
                    muted(
                        ui,
                        format!("较上期变化 {}", money(value - values[active - 1], cur)),
                    );
                }
            });
        });
    }
}
