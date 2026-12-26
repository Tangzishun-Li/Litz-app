use super::super::local::exact_money as money;
use super::super::operations::{Run, TaskKind};
use super::super::workspace::Target;
use super::home::go;
use super::*;
use chrono::{Datelike, Days, Local};
use std::collections::BTreeMap;

pub(super) fn dates(ui: &mut Ui, f: &mut Filter) {
    ui.horizontal_wrapped(|ui| {
        if button(ui, "仅本期") {
            f.date_from.clear();
            f.date_to.clear();
            f.all_dates = false;
        }
        if button(ui, "今天") {
            f.date_from = Local::now().date_naive().to_string();
            f.date_to = f.date_from.clone();
            f.all_dates = false;
        }
        let today = Local::now().date_naive();
        for (name, first) in [
            ("近 7 天", today - Days::new(6)),
            ("近 30 天", today - Days::new(29)),
            ("今年", today.with_ordinal(1).unwrap_or(today)),
        ] {
            if button(ui, name) {
                f.date_from = first.to_string();
                f.date_to = today.to_string();
                f.all_dates = false;
            }
        }
        if button(ui, "跨全部账期") {
            f.date_from.clear();
            f.date_to.clear();
            f.all_dates = true;
        }
    });
    ui.columns(2, |cols| {
        input(&mut cols[0], "起始日期", &mut f.date_from, "年-月-日", 10);
        input(&mut cols[1], "结束日期", &mut f.date_to, "年-月-日", 10);
    });
    if f.date_from.is_empty() && f.date_to.is_empty() {
        muted(
            ui,
            if f.all_dates {
                "当前查询全部账期。"
            } else {
                "当前查询本期。"
            },
        );
    } else {
        muted(ui, "包含起止日。只填写一端时，另一端不限。");
    }
}

#[derive(Default)]
pub(super) struct Matches {
    search: String,
    indices: Vec<usize>,
    ids: BTreeSet<String>,
    days: BTreeMap<NaiveDate, (usize, Amount, Amount)>,
    income: Amount,
    expense: Amount,
}

impl Matches {
    fn new(book: &LocalBook, page: &Page, search: &str) -> Self {
        let mut result = Self {
            search: search.to_owned(),
            ..Default::default()
        };
        for (i, r) in page
            .rows
            .iter()
            .enumerate()
            .filter(|(_, row)| row.matches(search))
        {
            result.indices.push(i);
            result.ids.insert(r.id.clone());
            let day = result
                .days
                .entry(Zone::Local.show(r.at).date())
                .or_default();
            day.0 += 1;
            if r.no_stats {
                continue;
            }
            match r.kind {
                Kind::Income => {
                    day.1 += r.base(&book.currency);
                    result.income += r.base(&book.currency);
                }
                Kind::Expense => {
                    day.2 += r.base(&book.currency);
                    result.expense += r.base(&book.currency);
                }
                _ => {}
            }
        }
        result
    }
}

#[allow(clippy::too_many_arguments)]
pub(super) fn list(
    ui: &mut Ui,
    page: &Page,
    v: &Loaded,
    book: &LocalBook,
    desk: &mut Desk,
    search: &str,
    shown: usize,
    a: &mut Action,
) {
    let f = &v.query.filter;
    ui.horizontal_wrapped(|ui| {
        if primary(ui, "筛选与搜索")
            || ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F))
        {
            *a = Action::Filter;
        }
        if button(ui, "本期流水") {
            *a = Action::Find(Filter::default());
        }
        if button(ui, "全部日期") {
            *a = Action::Find(Filter {
                all_dates: true,
                ..Default::default()
            });
        }
        if button(ui, "租金流水") {
            *a = Action::Find(Filter {
                rent: true,
                ..Default::default()
            });
        }
        // ComboBox allocates its own frame before a wrapping layout can break the row.
        if ui.available_size_before_wrap().x < 150. {
            ui.end_row();
        }
        let mut order = f.sort;
        let sorts = ["时间倒序", "时间正序", "金额从大到小", "金额从小到大"];
        // A combo box reserves its full width before the wrapping row can move it.
        let order_width = 130.;
        if ui.available_size_before_wrap().x < order_width {
            ui.end_row();
        }
        egui::ComboBox::from_id_salt("local-order")
            .selected_text(sorts[usize::from(order).min(3)])
            .width(order_width)
            .truncate()
            .show_ui(ui, |ui| {
                for (i, label) in sorts.iter().enumerate() {
                    ui.selectable_value(&mut order, i as u8, *label);
                }
            });
        if order != f.sort {
            *a = Action::Find(Filter {
                sort: order,
                ..f.clone()
            });
        }
    });
    let filtered = f.extra != Default::default()
        || f.all_dates
        || f.rent
        || f.kind.is_some()
        || [
            &f.date_from,
            &f.date_to,
            &f.text,
            &f.account,
            &f.category,
            &f.tag,
            &f.low,
            &f.high,
        ]
        .iter()
        .any(|field| !field.is_empty());
    if filtered || !search.trim().is_empty() {
        ui.horizontal_wrapped(|ui| {
            if !f.date_from.is_empty() || !f.date_to.is_empty() {
                let from = if f.date_from.is_empty() {
                    "最早"
                } else {
                    &f.date_from
                };
                let to = if f.date_to.is_empty() {
                    "至今"
                } else {
                    &f.date_to
                };
                muted(
                    ui,
                    format!("指定日期  {from} — {to}  ·  切换月份将回到单期"),
                );
            } else if f.all_dates {
                muted(ui, "全部日期  ·  切换月份将回到单期");
            }
            if f.rent {
                muted(ui, "租金");
            }
            if let Some(kind) = f.kind {
                muted(ui, kind.label());
            }
            for word in [&f.text, &f.account, &f.category, &f.tag] {
                if !word.is_empty() {
                    muted(ui, word);
                }
            }
            if !f.low.is_empty() || !f.high.is_empty() {
                muted(ui, format!("金额 {} — {}", f.low, f.high));
            }
            for label in f.extra.labels() {
                muted(ui, label);
            }
            if !search.trim().is_empty() {
                muted(ui, "已应用顶部搜索条件");
            }
            if filtered && ui.link("清除流水筛选").clicked() {
                *a = Action::Find(Filter::default());
            }
        });
    }
    let slot = &mut desk.cache.transactions;
    if slot.as_ref().is_some_and(|cached| cached.search != search) {
        *slot = None;
    }
    let cached = slot.get_or_insert_with(|| Matches::new(book, page, search));
    desk.selected.retain(|id| cached.ids.contains(id));
    let (inc, out) = (cached.income, cached.expense);
    let matched = &cached.indices;
    ui.horizontal_wrapped(|ui| {
        ui.strong(format!("共 {} 笔", matched.len()));
        ui.colored_label(ink(ui), format!("收入 {}", money(inc, &book.currency)));
        ui.colored_label(expense(ui), format!("支出 {}", money(out, &book.currency)));
        muted(ui, format!("净收支 {}", money(inc - out, &book.currency)));
        if f.rent {
            muted(ui, "按分类、标签、备注匹配");
        }
        if !matched.is_empty() {
            if ui.available_size_before_wrap().x < 200. {
                ui.end_row();
            }
            if button(ui, "选中已展开") {
                desk.selected
                    .extend(matched.iter().take(shown).map(|&i| page.rows[i].id.clone()));
            }
            if matched.len() > shown && button(ui, "全选匹配项") {
                desk.selected.clone_from(&cached.ids);
            }
            if button(ui, "反选已展开") {
                for &index in matched.iter().take(shown) {
                    let key = &page.rows[index].id;
                    if !desk.selected.remove(key) {
                        desk.selected.insert(key.clone());
                    }
                }
            }
        }
    });
    if !desk.selected.is_empty() {
        let total: Amount = matched
            .iter()
            .map(|&i| &page.rows[i])
            .filter(|r| desk.selected.contains(&r.id))
            .map(|r| r.base(&book.currency))
            .sum();
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("已选 {} 笔", desk.selected.len()));
            muted(
                ui,
                format!("金额合计 {} · 含转账", money(total, &book.currency)),
            );
            if primary(ui, "批量修改") {
                *a = Action::Tool(Run::Batch(TaskKind::Edit));
            }
            if button(ui, "批量复制") {
                *a = Action::Tool(Run::Batch(TaskKind::Copy));
            }
            if button(ui, "移动到账本") {
                *a = Action::Tool(Run::Batch(TaskKind::Move));
            }
            if button(ui, "批量删除") {
                go(a, Command::Start(Target::Batch(true)));
            }
            if button(ui, "取消选择") {
                desk.selected.clear();
            }
        });
    }
    if matched.is_empty() {
        card(ui, |ui| {
            title(ui, "没有匹配的流水");
            muted(ui, "可以切换日期或重置筛选条件。");
            if button(ui, "记一笔") {
                *a = Action::New;
            }
        });
        return;
    }
    let wide = ui.available_width() >= 750.;
    let visible = &matched[..shown.min(matched.len())];
    let mut start = 0;
    while start < visible.len() {
        let day = Zone::Local.show(page.rows[visible[start]].at).date();
        let mut end = visible.len();
        if f.sort < 2 {
            end = start + 1;
            while end < visible.len() && Zone::Local.show(page.rows[visible[end]].at).date() == day
            {
                end += 1;
            }
            let (count, income, spending) = cached.days[&day];
            ui.horizontal_wrapped(|ui| {
                ui.strong(day.to_string());
                muted(ui, format!("{count} 笔"));
                if ui
                    .link("选中当天")
                    .on_hover_text("选择该日期全部匹配流水，含未展开项")
                    .clicked()
                {
                    desk.selected.extend(
                        matched
                            .iter()
                            .map(|&i| &page.rows[i])
                            .filter(|row| Zone::Local.show(row.at).date() == day)
                            .map(|row| row.id.clone()),
                    );
                }
                if income > 0 {
                    ui.colored_label(ink(ui), format!("收入 {}", money(income, &book.currency)));
                }
                if spending > 0 {
                    ui.colored_label(
                        expense(ui),
                        format!("支出 {}", money(spending, &book.currency)),
                    );
                }
                if income == 0 && spending == 0 {
                    muted(ui, "无计入统计的收支");
                }
                if count > end - start {
                    muted(ui, "含未展开的匹配流水");
                }
            });
        }
        if wide {
            let fill = if ui.visuals().dark_mode {
                ui.visuals().faint_bg_color
            } else {
                Color32::WHITE
            };
            Frame::new()
                .fill(fill)
                .corner_radius(12)
                .inner_margin(egui::Margin::symmetric(12, 5))
                .show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    ui.spacing_mut().item_spacing = vec2(8., 2.);
                    for (line, &index) in visible[start..end].iter().enumerate() {
                        if line != 0 {
                            ui.separator();
                        }
                        ui.push_id(index, |ui| {
                            compact(ui, &page.rows[index], index, f, book, &mut desk.selected, a);
                        });
                    }
                });
        } else {
            for &index in &visible[start..end] {
                let row = &page.rows[index];
                let when = Zone::Local.show(row.at);
                ui.push_id(index, |ui| {
                    card(ui, |ui| {
                        ui.horizontal_wrapped(|ui| {
                            let mut marked = desk.selected.contains(&row.id);
                            if ui
                                .checkbox(&mut marked, "")
                                .on_hover_text("选择此笔")
                                .changed()
                            {
                                if marked {
                                    desk.selected.insert(row.id.clone());
                                } else {
                                    desk.selected.remove(&row.id);
                                }
                            }
                            let color = match row.kind {
                                Kind::Income => ink(ui),
                                Kind::Expense => expense(ui),
                                Kind::Transfer => ui.visuals().text_color(),
                            };
                            ui.colored_label(
                                color,
                                RichText::new(format!(
                                    "{}  {}",
                                    row.kind.label(),
                                    row.amount_label()
                                ))
                                .strong(),
                            );
                            if row.kind != Kind::Transfer {
                                ui.label(row.category_label());
                            }
                            if let Some(pic) = book.receipts.get(&row.id) {
                                muted(ui, format!("小票 {} 张", pic.count()));
                            }
                            actions(ui, row, index, f, a);
                        });
                        ui.horizontal_wrapped(|ui| {
                            muted(
                                ui,
                                when.format(if f.sort < 2 { "%H:%M" } else { FORMAT })
                                    .to_string(),
                            );
                            if !row.account.is_empty() {
                                muted(ui, row.account_label());
                            }
                            for tag in &row.tags {
                                if ui.link(format!("#{tag}")).clicked() {
                                    *a = Action::Find(Filter {
                                        tag: tag.clone(),
                                        ..f.clone()
                                    });
                                }
                            }
                            if row.no_budget || row.no_stats {
                                muted(ui, exclusions(row));
                            }
                            if f.rent {
                                if let Some(reason) = row.rent() {
                                    ui.colored_label(ink(ui), reason);
                                }
                            }
                        });
                        if !row.note.is_empty() {
                            ui.add(egui::Label::new(&row.note).truncate())
                                .on_hover_text(&row.note);
                        }
                    });
                });
            }
        }
        start = end;
    }
    if matched.len() > shown && button(ui, "展开更多明细") {
        *a = Action::Expand;
    }
}

fn actions(ui: &mut Ui, row: &Row, index: usize, f: &Filter, a: &mut Action) {
    let detail = ui.button("明细");
    if detail.clicked() {
        *a = Action::Detail(index);
    }
    detail.context_menu(|ui| {
        if ui.button("复制为新交易").clicked() {
            go(a, Command::Duplicate(row.id.clone()));
            ui.close_menu();
        }
        if ui.button("移动到账本").clicked() {
            *a = Action::Tool(Run::MoveOne(row.id.clone()));
            ui.close_menu();
        }
        if ui.button("用这笔创建周期计划").clicked() {
            *a = Action::Tool(Run::Repeat(row.id.clone()));
            ui.close_menu();
        }
        if row.kind != Kind::Transfer
            && !row.category.is_empty()
            && ui.button("查看此类流水").clicked()
        {
            let mut extra = f.extra.clone();
            extra.no_category = false;
            extra.children = false;
            *a = Action::Find(Filter {
                extra,
                category: row.category.clone(),
                kind: Some(row.kind),
                ..f.clone()
            });
            ui.close_menu();
        }
        for tag in &row.tags {
            if ui.button(format!("筛选 #{tag}")).clicked() {
                let mut extra = f.extra.clone();
                extra.no_tag = false;
                extra.tags.clear();
                *a = Action::Find(Filter {
                    extra,
                    tag: tag.clone(),
                    ..f.clone()
                });
                ui.close_menu();
            }
        }
    });
    if button(ui, "复制") {
        go(a, Command::Duplicate(row.id.clone()));
    }
}

fn cell(ui: &mut Ui, width: f32, text: RichText, right: bool) -> egui::Response {
    let layout = if right {
        egui::Layout::right_to_left(egui::Align::Center)
    } else {
        egui::Layout::left_to_right(egui::Align::Center)
    };
    let size = vec2(width, 31.);
    ui.allocate_ui_with_layout(size, layout, |ui| {
        ui.set_min_size(size);
        ui.add(egui::Label::new(text).truncate().sense(Sense::click()))
            .on_hover_cursor(egui::CursorIcon::PointingHand)
    })
    .inner
}

fn compact(
    ui: &mut Ui,
    row: &Row,
    index: usize,
    f: &Filter,
    book: &LocalBook,
    selected: &mut BTreeSet<String>,
    a: &mut Action,
) {
    let width = ui.available_width();
    let time = if f.sort < 2 { 49. } else { 145. };
    let amount = (width * 0.21).clamp(150., 260.);
    // Reserve a checkbox, inter-column gaps, and two action buttons before distributing text space.
    let free = (width - time - amount - 210.).max(180.);
    let category = (free * 0.23).clamp(66., 145.);
    let account = (free * 0.31).clamp(84., 220.);
    let note_width = free - category - account;
    let when = Zone::Local
        .show(row.at)
        .format(if f.sort < 2 { "%H:%M" } else { FORMAT })
        .to_string();
    let account_name = if row.account.is_empty() {
        "—".into()
    } else {
        row.account_label()
    };
    let mut details = Vec::new();
    if !row.note.is_empty() {
        details.push(row.note.replace(['\r', '\n'], " "));
    }
    details.extend(row.tags.iter().map(|t| format!("#{t}")));
    if let Some(pic) = book.receipts.get(&row.id) {
        details.push(format!("小票 {} 张", pic.count()));
    }
    if row.kind != Kind::Transfer && (row.no_stats || row.no_budget) {
        details.push(exclusions(row).to_owned());
    }
    if f.rent {
        if let Some(reason) = row.rent() {
            details.push(reason);
        }
    }
    let memo = if details.is_empty() {
        "—".to_owned()
    } else {
        details.join("  ·  ")
    };
    let color = match row.kind {
        Kind::Income => ink(ui),
        Kind::Expense => expense(ui),
        Kind::Transfer => ui.visuals().text_color(),
    };
    let sign = match row.kind {
        Kind::Income => "+",
        Kind::Expense => "−",
        Kind::Transfer => "",
    };
    let value = format!("{sign}{}", row.amount_label());
    ui.horizontal(|ui| {
        let mut marked = selected.contains(&row.id);
        if ui
            .checkbox(&mut marked, "")
            .on_hover_text("选择此笔")
            .changed()
        {
            if marked {
                selected.insert(row.id.clone());
            } else {
                selected.remove(&row.id);
            }
        }
        let mut open = cell(ui, time, RichText::new(when).size(13.).weak(), false).clicked();
        open |= cell(
            ui,
            category,
            RichText::new(row.category_label()).strong(),
            false,
        )
        .on_hover_text(row.category_label())
        .clicked();
        open |= cell(ui, account, RichText::new(&account_name).weak(), false)
            .on_hover_text(&account_name)
            .clicked();
        open |= cell(ui, note_width, RichText::new(&memo).size(14.), false)
            .on_hover_text(&memo)
            .clicked();
        open |= cell(
            ui,
            amount,
            RichText::new(&value).color(color).strong(),
            true,
        )
        .on_hover_text(format!("{}  {value}", row.kind.label()))
        .clicked();
        if open {
            *a = Action::Detail(index);
        }
        actions(ui, row, index, f, a);
    });
}

fn choice(ui: &mut Ui, value: &mut Option<bool>, labels: [&str; 3]) {
    ui.horizontal_wrapped(|ui| {
        ui.label(labels[0]);
        ui.selectable_value(value, None, "全部");
        ui.selectable_value(value, Some(true), labels[1]);
        ui.selectable_value(value, Some(false), labels[2]);
    });
}

fn criteria_general(ui: &mut Ui, f: &mut Filter, book: &LocalBook) {
    input(
        ui,
        "关键词",
        &mut f.text,
        "备注、分类、账户、标签或完整流水编号",
        150,
    );
    ui.horizontal_wrapped(|ui| {
        ui.checkbox(&mut f.extra.note_only, "只搜备注");
        ui.checkbox(&mut f.extra.words, "空格分词，全部满足");
        ui.checkbox(&mut f.rent, "只看租金");
    });
    ui.horizontal_wrapped(|ui| {
        ui.selectable_value(&mut f.kind, None, "全部");
        for kind in [Kind::Expense, Kind::Income, Kind::Transfer] {
            if ui
                .selectable_value(&mut f.kind, Some(kind), kind.label())
                .changed()
            {
                f.category.clear();
                f.extra.children = false;
                f.extra.no_category = false;
            }
        }
    });
    let codes: Vec<_> = std::iter::once(&book.currency)
        .chain(book.rates.keys())
        .map(|s| (s.clone(), s.clone()))
        .collect();
    if codes.len() > 1 {
        select(ui, "原币", &mut f.extra.currency, &codes, "全部币种");
    }
    ui.horizontal_wrapped(|ui| {
        ui.label("金额范围");
        ui.selectable_value(&mut f.extra.native, false, "按原币");
        ui.selectable_value(
            &mut f.extra.native,
            true,
            format!("按本位币 {}", book.currency),
        );
    });
    ui.columns(2, |cols| {
        input(&mut cols[0], "最低金额 · 含", &mut f.low, "不限", 15);
        input(&mut cols[1], "最高金额 · 含", &mut f.high, "不限", 15);
    });
    dates(ui, f);
}

fn criteria_labels(ui: &mut Ui, f: &mut Filter, book: &LocalBook) {
    if f.kind != Some(Kind::Transfer) {
        let items: Vec<_> = book
            .categories
            .iter()
            .filter(|c| f.kind.is_none_or(|k| k == c.kind))
            .map(|c| (c.name.clone(), c.label()))
            .collect::<BTreeMap<_, _>>()
            .into_iter()
            .collect();
        select(ui, "分类", &mut f.category, &items, "全部分类");
        ui.horizontal_wrapped(|ui| {
            if !f.category.is_empty() {
                f.extra.no_category = false;
                ui.checkbox(&mut f.extra.children, "包含子分类");
            } else {
                f.extra.children = false;
                ui.checkbox(&mut f.extra.no_category, "仅未分类");
            }
        });
    }
    let accounts: Vec<_> = book
        .accounts
        .iter()
        .map(|account| {
            (
                account.name.clone(),
                format!(
                    "{} · {}{}",
                    account.name,
                    account.currency,
                    if account.hidden { " · 已隐藏" } else { "" }
                ),
            )
        })
        .collect();
    select(
        ui,
        "账户 · 含转入和转出",
        &mut f.account,
        &accounts,
        "全部账户",
    );
    if f.account.is_empty() {
        ui.checkbox(&mut f.extra.no_account, "仅无账户");
    } else {
        f.extra.no_account = false;
    }
    if !f.tag.is_empty() {
        f.extra.tags.insert(std::mem::take(&mut f.tag));
    }
    ui.horizontal_wrapped(|ui| {
        ui.label("标签");
        if f.extra.tags.len() > 1 {
            ui.selectable_value(&mut f.extra.all_tags, false, "任一");
            ui.selectable_value(&mut f.extra.all_tags, true, "同时包含");
        }
        if ui.checkbox(&mut f.extra.no_tag, "仅无标签").changed() {
            f.extra.tags.clear();
        }
    });
    ui.horizontal_wrapped(|ui| {
        for t in &book.tags {
            let selected = f.extra.tags.contains(&t.name);
            if ui
                .selectable_label(selected, format!("#{}", t.name))
                .clicked()
            {
                if selected {
                    f.extra.tags.remove(&t.name);
                } else {
                    f.extra.tags.insert(t.name.clone());
                    f.extra.no_tag = false;
                }
            }
        }
    });
    choice(ui, &mut f.extra.receipt, ["小票", "有", "无"]);
    choice(ui, &mut f.extra.stats, ["统计", "计入", "未计入"]);
    choice(ui, &mut f.extra.budget, ["预算", "计入", "未计入"]);
    muted(ui, "转账不计收支与预算。预算仅统计未排除的支出。");
}

pub(super) fn advanced(ui: &mut Ui, f: &mut Filter, book: &LocalBook, a: &mut Action) {
    card(ui, |ui| {
        title(ui, "筛选流水");
        if ui.available_width() >= 780. {
            ui.columns(2, |cols| {
                criteria_general(&mut cols[0], f, book);
                criteria_labels(&mut cols[1], f, book);
            });
        } else {
            criteria_general(ui, f, book);
            criteria_labels(ui, f, book);
        }
        ui.horizontal_wrapped(|ui| {
            if primary(ui, "查询流水")
                || ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::Enter))
            {
                *a = Action::Find(f.clone());
            }
            if button(ui, "重置条件") {
                *f = Filter::default();
            }
            muted(ui, "Ctrl + Enter 查询");
        });
    });
}
