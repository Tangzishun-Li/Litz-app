use super::super::local::exact_money as money;
use super::super::{
    local::{Library, HOME},
    workspace::Target,
};
use super::*;
use chrono::{Datelike, Duration, Local};

pub(super) fn go(a: &mut Action, cmd: Command) {
    *a = Action::LocalCommand(cmd);
}

fn link(ui: &mut Ui, label: &str, panel: Panel, a: &mut Action) {
    if ui.link(label).clicked() {
        go(a, Command::Open(panel));
    }
}

fn cycle(ui: &mut Ui, v: &Loaded, form: &mut Form, a: &mut Action) {
    ui.horizontal_wrapped(|ui| {
        if button(ui, "上期") {
            *a = Action::Period(-1);
        }
        let edit = private_edit(
            ui,
            TextEdit::singleline(&mut form.month)
                .desired_width(74.)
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
                "{} 至 {}  ·  系统时区",
                v.window.first,
                v.window.limit.pred_opt().unwrap()
            ),
        );
    });
}

#[allow(clippy::too_many_arguments)]
pub(super) fn workspace(
    ui: &mut Ui,
    v: &Loaded,
    book: &LocalBook,
    shelf: &Library,
    desk: &mut Desk,
    form: &mut Form,
    saved: Option<&Saved>,
    pending: bool,
    synthetic: bool,
    query: &str,
    shown: usize,
    a: &mut Action,
) {
    ui.horizontal_wrapped(|ui| {
        egui::ComboBox::from_id_salt("local-book")
            .selected_text(named(&book.cover, &book.name))
            .truncate()
            .width(ui.available_width().min(205.))
            .show_ui(ui, |ui| {
                for item in std::iter::once(book).chain(&shelf.others) {
                    if ui
                        .selectable_label(
                            item.id == book.id,
                            format!("{} · {}", item.name, item.currency),
                        )
                        .clicked()
                    {
                        go(a, Command::SelectBook(item.id.clone()));
                    }
                }
                ui.separator();
                link(ui, "管理账本", Panel::Books, a);
            });
        if !book.private
            && (primary(ui, "＋  记一笔")
                || ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::N)))
        {
            *a = Action::New;
        }
        if button(
            ui,
            if book.private {
                "显示账本"
            } else {
                "隐藏金额"
            },
        ) {
            go(a, Command::Privacy);
        }
        if saved.is_some() && button(ui, "选择云账本") {
            *a = Action::Cloud;
        }
        if !pending
            && button(
                ui,
                if saved.is_some() {
                    "连接设置"
                } else {
                    "连接 BeeCount"
                },
            )
        {
            *a = Action::Login;
        }
        if let Some(s) = saved {
            website(ui, &s.login, synthetic);
        }
    });
    if book.private {
        card(ui, |ui| {
            title(ui, "••••••");
            muted(
                ui,
                "当前本机账本已遮罩。点击「显示账本」后可查看金额和流水。",
            );
        });
        return;
    }
    ui.horizontal_wrapped(|ui| {
        for (panel, text) in [
            (Panel::Overview, "概览"),
            (Panel::Transactions, "流水"),
            (Panel::Calendar, "日历"),
            (Panel::Assets, "资产"),
            (Panel::Stats, "统计"),
            (Panel::Budget, "预算"),
            (Panel::Plans, "周期记账"),
            (Panel::Categories, "分类"),
            (Panel::Tags, "标签"),
            (Panel::Books, "账本"),
        ] {
            if ui.selectable_label(desk.panel == panel, text).clicked() {
                go(a, Command::Open(panel));
            }
        }
        if button(ui, "导入与联动") {
            go(a, Command::Exchange);
        }
        if button(ui, "本机设置") {
            *a = Action::Settings;
        }
    });
    if matches!(
        desk.panel,
        Panel::Overview | Panel::Calendar | Panel::Stats | Panel::Budget | Panel::Transactions
    ) {
        cycle(ui, v, form, a);
    }
    if desk.panel != Panel::Transactions && !query.trim().is_empty() {
        if button(ui, "在全部本机流水中查找") {
            *a = Action::Find(Filter {
                all_dates: true,
                ..Default::default()
            });
        }
    }
    match desk.panel {
        Panel::Overview => {
            if let View::Report(r) = &v.view {
                overview(ui, v, r, book, &mut desk.cache, a);
            }
        }
        Panel::Transactions => {
            if let View::Flow(page) = &v.view {
                transactions::list(ui, page, v, book, desk, query, shown, a);
            }
        }
        Panel::Assets => {
            if let View::Profile(p) = &v.view {
                manager::assets(ui, book, p, &mut desk.wealth, synthetic, a);
            }
        }
        Panel::Budget => {
            if let View::Profile(p) = &v.view {
                ui.horizontal_wrapped(|ui| {
                    title(ui, "本期支出预算");
                    if button(ui, "设置预算") {
                        go(a, Command::Start(Target::Cap(String::new())));
                    }
                    if button(ui, "更改账期") {
                        *a = Action::Settings;
                    }
                });
                forecast::show(ui, book, v.window, &mut desk.cache, a);
                card(ui, |ui| {
                    budget(ui, p, book, v.window, false, a);
                    muted(
                        ui,
                        "各期共用预算设置。父类包含其子类支出，不会重复计入总预算。",
                    );
                });
            }
        }
        Panel::Plans => manager::plans(ui, book, a),
        Panel::Categories => manager::categories(ui, book, desk, a),
        Panel::Tags => manager::tags(ui, book, a),
        Panel::Books => manager::books(ui, book, shelf, a),
        Panel::Layout => layout(ui, book, a),
        Panel::Calendar => insights::calendar(ui, book, v.window, &mut desk.cache, a),
        Panel::Stats => insights::statistics(ui, book, v.window, desk, a),
    }
}

fn layout(ui: &mut Ui, book: &LocalBook, a: &mut Action) {
    card(ui, |ui| {
        title(ui, "概览内容与顺序");
        ui.horizontal_wrapped(|ui| {
            muted(ui, "收支摘要");
            for (i, text) in ["完整", "预算环", "精简"].into_iter().enumerate() {
                if ui
                    .selectable_label(i as u8 == book.summary_style, text)
                    .clicked()
                {
                    go(a, Command::SummaryStyle(i as u8));
                }
            }
        });
        muted(ui, "点击箭头排序，停用的内容仍可在相应栏目中查看。");
        for (i, id) in book.cards.iter().copied().enumerate() {
            ui.push_id(id, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.strong(HOME[id as usize]);
                    let mut next = book.cards.clone();
                    if i > 0 && button(ui, "上移") {
                        next.swap(i - 1, i);
                    } else if i + 1 < next.len() && button(ui, "下移") {
                        next.swap(i, i + 1);
                    } else if button(ui, "隐藏") {
                        next.remove(i);
                    }
                    if next != book.cards {
                        go(a, Command::Cards(next));
                    }
                })
            });
        }
        ui.horizontal_wrapped(|ui| {
            for (i, name) in HOME.iter().enumerate() {
                if !book.cards.contains(&(i as u8)) && button(ui, &format!("＋ {name}")) {
                    let mut cards = book.cards.clone();
                    cards.push(i as u8);
                    go(a, Command::Cards(cards));
                }
            }
        });
        if primary(ui, "完成") {
            go(a, Command::Open(Panel::Overview));
        }
    });
}

pub(super) struct Overview {
    today: NaiveDate,
    profile: Profile,
    recent: Vec<(&'static str, NaiveDate, NaiveDate, insights::Sum)>,
    activity: habits::Activity,
}

impl Overview {
    fn new(book: &LocalBook, w: Window, today: NaiveDate) -> Self {
        let recent = [
            ("今日", today, today),
            ("昨日", today - Duration::days(1), today - Duration::days(1)),
            (
                "本周",
                today - Duration::days(today.weekday().num_days_from_monday() as i64),
                today,
            ),
        ]
        .into_iter()
        .map(|(label, from, to)| (label, from, to, insights::totals(book, from, to)))
        .collect();
        Self {
            today,
            recent,
            profile: book.profile(w),
            activity: habits::Activity::new(book, today),
        }
    }
}

fn overview(
    ui: &mut Ui,
    v: &Loaded,
    r: &Report,
    book: &LocalBook,
    cache: &mut LocalCache,
    a: &mut Action,
) {
    let w = v.window;
    let cur = &book.currency;
    let today = Local::now().date_naive();
    if cache.overview.as_ref().is_some_and(|c| c.today != today) {
        cache.overview = None;
    }
    let summary = cache
        .overview
        .get_or_insert_with(|| Overview::new(book, w, today));
    let p = &summary.profile;
    let fill = if ui.visuals().dark_mode {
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
            let mut draw = |ui: &mut Ui, i: usize| {
                ui.label(
                    RichText::new(cells[i].0)
                        .size(14.)
                        .color(Color32::from_rgb(195, 235, 224)),
                );
                let amount = money(cells[i].1, cur);
                let size =
                    (ui.available_width() / amount.chars().count() as f32 * 1.55).clamp(14., 25.);
                let response = ui.add(
                    egui::Label::new(
                        RichText::new(amount)
                            .size(size)
                            .strong()
                            .color(Color32::WHITE),
                    )
                    .wrap()
                    .sense(Sense::click()),
                );
                if response.on_hover_text("查看对应流水").clicked() {
                    let kind = [None, Some(Kind::Income), Some(Kind::Expense)][i];
                    let mut filter = Filter {
                        kind,
                        ..Default::default()
                    };
                    filter.extra.stats = Some(true);
                    *a = Action::Find(filter);
                }
            };
            if book.summary_style == 2 {
                ui.horizontal_wrapped(|ui| {
                    for (i, (label, value)) in cells.iter().enumerate() {
                        let label = format!("{label}  {}   ", money(*value, cur));
                        if ui
                            .add(
                                egui::Label::new(
                                    RichText::new(label)
                                        .size(16.)
                                        .strong()
                                        .color(Color32::WHITE),
                                )
                                .sense(Sense::click()),
                            )
                            .clicked()
                        {
                            let mut f = Filter {
                                kind: [None, Some(Kind::Income), Some(Kind::Expense)][i],
                                ..Default::default()
                            };
                            f.extra.stats = Some(true);
                            *a = Action::Find(f);
                        }
                    }
                });
            } else if book.summary_style == 1 && ui.available_width() > 655. {
                let open_budget = ui.columns(4, |cols| {
                    for (i, col) in cols.iter_mut().enumerate().take(3) {
                        col.add_space(5.);
                        draw(col, i);
                    }
                    summary_ring(&mut cols[3], book, p)
                });
                if open_budget {
                    go(a, Command::Open(Panel::Budget));
                }
            } else if ui.available_width() > 530. {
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
    ui.horizontal_wrapped(|ui| {
        muted(ui, format!("本期收支 {} 笔  ·  {cur}", r.count));
        link(ui, "自定义概览", Panel::Layout, a);
        if button(ui, "租金流水") {
            *a = Action::Find(Filter {
                rent: true,
                ..Default::default()
            });
        }
    });
    if book.rows.is_empty() {
        card(ui, |ui| {
            title(ui, "从第一笔收支开始");
            muted(ui, "先为现金或银行卡设置初始余额，也可直接导入以往账单。");
            ui.horizontal_wrapped(|ui| {
                if primary(ui, "记第一笔") {
                    *a = Action::New;
                }
                if button(ui, "新建账户") {
                    go(a, Command::Start(Target::Account(None)));
                }
                if button(ui, "导入账单") {
                    go(a, Command::Exchange);
                }
            });
        });
    }
    let wide = ui.available_width() >= 950.;
    let render = |ui: &mut Ui, index: u8, action: &mut Action| {
        ui.push_id(index, |ui| {
            card(ui, |ui| {
                if wide && index <= 2 {
                    ui.set_min_height(175.);
                }
                title(ui, HOME[index as usize]);
                match index {
                    0 => {
                        for &(label, from, to, ref sum) in &summary.recent {
                            ui.horizontal_wrapped(|ui| {
                                if ui.link(label).clicked() {
                                    *action = insights::by_date(from, to);
                                }
                                ui.label(
                                    RichText::new(format!(
                                        "收入 {}   支出 {}",
                                        money(sum.income, cur),
                                        money(sum.expense, cur)
                                    ))
                                    .size(14.),
                                );
                            });
                        }
                        let (streak, count) = (summary.activity.streak, summary.activity.total);
                        muted(ui, format!("连续记账 {streak} 天  ·  累计 {count} 天"));
                    }
                    1 => {
                        net(ui, book, &p.balances);
                        link(ui, "管理账户与汇率", Panel::Assets, action);
                    }
                    2 => {
                        budget(ui, p, book, w, true, action);
                        if let Some(b) = p.budgets.first() {
                            if b.amount > 0 {
                                muted(
                                    ui,
                                    format!(
                                        "已使用 {:.1}%",
                                        b.spent as f64 * 100. / b.amount as f64
                                    ),
                                );
                            }
                        }
                        link(ui, "查看全部预算", Panel::Budget, action);
                    }
                    3 => {
                        let mut any = false;
                        for row in book.rows.iter().filter(|r| w.contains(r.at)).take(5) {
                            any = true;
                            ui.horizontal_wrapped(|ui| {
                                muted(ui, Zone::Local.show(row.at).format("%m-%d").to_string());
                                let label = row.category_label();
                                if ui.link(label).clicked() {
                                    go(action, Command::Row(row.id.clone()));
                                }
                                let color = match row.kind {
                                    Kind::Expense => expense(ui),
                                    Kind::Income => ink(ui),
                                    Kind::Transfer => ui.visuals().text_color(),
                                };
                                ui.colored_label(
                                    color,
                                    format!("{} {}", row.kind.label(), row.amount_label()),
                                );
                            });
                        }
                        if !any {
                            muted(ui, "本期没有流水。");
                        }
                        if ui.link("本期流水").clicked() {
                            *action = Action::Find(Filter::default());
                        }
                    }
                    4 => {
                        for (name, amount) in r.ranks.iter().take(5) {
                            ui.horizontal_wrapped(|ui| {
                                if ui
                                    .link(if name.is_empty() {
                                        "未分类"
                                    } else {
                                        name.as_str()
                                    })
                                    .clicked()
                                {
                                    let mut filter = Filter {
                                        kind: Some(Kind::Expense),
                                        category: name.clone(),
                                        ..Default::default()
                                    };
                                    filter.extra.stats = Some(true);
                                    filter.extra.no_category = name.is_empty();
                                    *action = Action::Find(filter);
                                }
                                ui.label(money(*amount, cur));
                                if r.expense > 0 {
                                    muted(
                                        ui,
                                        format!("{:.1}%", *amount as f64 * 100. / r.expense as f64),
                                    );
                                }
                            });
                        }
                        if r.ranks.is_empty() {
                            muted(ui, "本期没有计入统计的支出。");
                        }
                        link(ui, "收支分析", Panel::Stats, action);
                    }
                    5 => {
                        if r.count > 0 {
                            chart(ui, r, cur);
                        } else {
                            muted(ui, "本期暂无计入统计的收支。");
                        }
                        link(ui, "查看记账日历", Panel::Calendar, action);
                    }
                    6 => {
                        let mut plans: Vec<_> = book.plans.iter().filter(|p| p.enabled).collect();
                        plans.sort_by_key(|p| p.next());
                        if plans.is_empty() {
                            muted(ui, "可以定期记入房租、工资和订阅。");
                        }
                        for plan in plans.into_iter().take(4) {
                            let row = &plan.template;
                            if let Some(next) = plan.next() {
                                pair(
                                    ui,
                                    &next.to_string(),
                                    &format!("{} · {}", row.category_label(), row.amount_label()),
                                );
                            }
                        }
                        link(ui, "管理周期记账", Panel::Plans, action);
                    }
                    7..=9 => activity_card(ui, index, &summary.activity, book, today, action),
                    _ => {}
                }
            })
        });
    };
    let count = if ui.available_width() >= 950. {
        3
    } else if ui.available_width() >= 740. {
        2
    } else {
        1
    };
    for chunk in book.cards.chunks(count) {
        if chunk.len() > 1 {
            ui.columns(chunk.len(), |cols| {
                for (col, &index) in cols.iter_mut().zip(chunk) {
                    render(col, index, a);
                }
            });
        } else {
            render(ui, chunk[0], a);
        }
    }
}

fn summary_ring(ui: &mut Ui, book: &LocalBook, p: &Profile) -> bool {
    let (rect, res) = ui.allocate_exact_size(vec2(ui.available_width(), 66.), Sense::click());
    let center = rect.left_center() + vec2(33., 0.);
    let painter = ui.painter_at(rect);
    let cap = book.budget.and_then(|_| p.budgets.first());
    let fraction = cap.map_or(0., |b| b.spent as f32 / b.amount as f32);
    let bright = if fraction > 1. {
        Color32::from_rgb(255, 201, 155)
    } else {
        Color32::from_rgb(163, 248, 218)
    };
    let white = Color32::WHITE;
    painter.circle_stroke(
        center,
        26.,
        egui::Stroke::new(5.0_f32, white.gamma_multiply(0.23)),
    );
    if fraction > 0. {
        let pts = (0..=64)
            .map(|i| {
                let angle = std::f32::consts::TAU * (fraction.min(1.) * i as f32 / 64. - 0.25);
                center + vec2(angle.cos(), angle.sin()) * 26.
            })
            .collect();
        painter.add(egui::Shape::line(pts, egui::Stroke::new(5.0_f32, bright)));
    }
    if let Some(b) = cap {
        let percent = b.spent * 100 / b.amount;
        let tag = if percent > 999 {
            ">999%".into()
        } else {
            format!("{percent}%")
        };
        painter.text(
            center - vec2(0., 8.),
            Align2::CENTER_CENTER,
            "已用",
            FontId::proportional(10.),
            bright,
        );
        painter.text(
            center + vec2(0., 7.),
            Align2::CENTER_CENTER,
            tag,
            FontId::proportional(12.),
            white,
        );
    } else {
        painter.text(
            center,
            Align2::CENTER_CENTER,
            "预算",
            FontId::proportional(13.),
            white,
        );
    }
    let pt = rect.left_center() + vec2(72., 0.);
    if let Some(b) = cap {
        painter.text(
            pt - vec2(0., 12.),
            Align2::LEFT_CENTER,
            if b.spent > b.amount {
                "超出预算"
            } else {
                "预算剩余"
            },
            FontId::proportional(13.),
            bright,
        );
        let amount = money((b.amount - b.spent).abs(), &book.currency);
        let size = ((rect.width() - 72.) / amount.chars().count() as f32 * 1.5).clamp(10., 17.);
        painter.text(
            pt + vec2(0., 10.),
            Align2::LEFT_CENTER,
            amount,
            FontId::proportional(size),
            white,
        );
    } else {
        painter.text(
            pt,
            Align2::LEFT_CENTER,
            "设置预算",
            FontId::proportional(14.),
            bright,
        );
    }
    res.on_hover_text("打开本期预算").clicked()
}

fn activity_card(
    ui: &mut Ui,
    id: u8,
    data: &habits::Activity,
    book: &LocalBook,
    today: NaiveDate,
    a: &mut Action,
) {
    match id {
        7 => {
            let mut names: Vec<_> = data.frequent.iter().collect();
            if names.is_empty() {
                names.extend(
                    book.categories
                        .iter()
                        .filter(|c| c.kind == Kind::Expense && c.parent.is_empty())
                        .map(|c| &c.name)
                        .take(5),
                );
            }
            muted(ui, "点分类记一笔");
            ui.horizontal_wrapped(|ui| {
                for name in names {
                    if button(ui, name) {
                        go(a, Command::QuickExpense(name.clone()));
                    }
                }
            });
            link(ui, "管理分类", Panel::Categories, a);
        }
        8 => {
            let max = data.spend.iter().copied().max().unwrap_or(0).max(1);
            let (rect, res) =
                ui.allocate_exact_size(vec2(ui.available_width(), 60.), Sense::click());
            let step = rect.width() / 30.;
            let color = if data.change() > 0 {
                expense(ui)
            } else {
                ink(ui)
            };
            for (i, v) in data.spend.iter().enumerate() {
                let h = (rect.height() * (*v as f32 / max as f32)).max(2.);
                let r = egui::Rect::from_min_size(
                    egui::pos2(rect.left() + (i as f32 + 0.10) * step, rect.bottom() - h),
                    vec2(step * 0.8, h),
                );
                ui.painter().rect_filled(
                    r,
                    2.,
                    color.gamma_multiply(if i < 23 { 0.4 } else { 1. }),
                );
            }
            let delta = data.change();
            muted(
                ui,
                if delta == 0 {
                    "近 7 天与前一周持平".into()
                } else {
                    format!(
                        "近 7 天比前一周{} {}",
                        if delta > 0 { "多" } else { "少" },
                        money(delta.abs(), &book.currency)
                    )
                },
            );
            if button(ui, "近 30 天支出") || res.clicked() {
                let mut f = Filter {
                    kind: Some(Kind::Expense),
                    date_from: (today - Duration::days(29)).to_string(),
                    date_to: today.to_string(),
                    ..Default::default()
                };
                f.extra.stats = Some(true);
                *a = Action::Find(f);
            }
        }
        _ => {
            muted(ui, format!("近 28 天已记 {} 天", data.logged()));
            let w = (ui.available_width() / 14.).min(24.);
            let (rect, res) = ui.allocate_exact_size(vec2(14. * w, w * 2.), Sense::click());
            for (i, n) in data.counts[2..].iter().enumerate() {
                let pos = rect.min + vec2((i % 14) as f32 * w, (i / 14) as f32 * w);
                let color = match n {
                    0 => ui.visuals().faint_bg_color,
                    1 | 2 => ink(ui).gamma_multiply(0.42),
                    _ => ink(ui),
                };
                ui.painter().rect_filled(
                    egui::Rect::from_min_size(pos, vec2((w - 3.).max(1.), (w - 3.).max(1.))),
                    3.,
                    color,
                );
            }
            if let Some(pt) = res.interact_pointer_pos() {
                let i = (((pt.x - rect.left()) / w) as i64).min(13)
                    + 14 * (((pt.y - rect.top()) / w) as i64).min(1);
                let d = today - Duration::days(27 - i);
                *a = insights::by_date(d, d);
            }
            link(ui, "打开日历", Panel::Calendar, a);
        }
    }
}

pub(super) fn net(ui: &mut Ui, book: &LocalBook, balances: &[Balance]) {
    match book.totals(balances) {
        Ok((assets, owed)) => {
            let numbers = [
                ("净资产", assets - owed),
                ("总资产", assets),
                ("负债", owed),
            ];
            if ui.available_width() >= 600. {
                ui.columns(3, |columns| {
                    for (col, (label, n)) in columns.iter_mut().zip(numbers) {
                        muted(col, label);
                        col.label(RichText::new(money(n, &book.currency)).strong().size(22.));
                    }
                });
            } else {
                for (label, n) in numbers {
                    ui.horizontal_wrapped(|ui| {
                        muted(ui, label);
                        ui.label(
                            RichText::new(money(n, &book.currency))
                                .strong()
                                .size(if label == "净资产" { 21. } else { 16. }),
                        );
                    });
                }
            }
            if balances.is_empty() {
                muted(ui, "未指定账户的流水不计入资产。");
            }
        }
        Err(error) => {
            ui.colored_label(ui.visuals().error_fg_color, error);
        }
    }
}

fn budget(ui: &mut Ui, p: &Profile, book: &LocalBook, w: Window, compact: bool, a: &mut Action) {
    let cur = &book.currency;
    let days = (w.limit - Local::now().date_naive().max(w.first)).num_days();
    if p.budgets.is_empty() {
        muted(ui, "还没有预算，可以先设置本期可用的总额。");
        if button(ui, "设置预算") {
            go(a, Command::Start(Target::Cap(String::new())));
        }
    }
    for (i, b) in p
        .budgets
        .iter()
        .enumerate()
        .take(if compact { 1 } else { usize::MAX })
    {
        let left = b.amount - b.spent;
        let all = book.budget.is_some() && i == 0;
        ui.horizontal_wrapped(|ui| {
            ui.strong(&b.name);
            muted(
                ui,
                format!("已用 {} / {}", money(b.spent, cur), money(b.amount, cur)),
            );
            if !compact {
                ui.strong(format!("{:.0}%", b.spent as f64 * 100. / b.amount as f64));
            }
            if !compact && button(ui, "查看流水") {
                let mut f = Filter {
                    kind: Some(Kind::Expense),
                    category: if all { String::new() } else { b.name.clone() },
                    date_from: w.first.to_string(),
                    date_to: (w.limit - Duration::days(1)).to_string(),
                    ..Default::default()
                };
                f.extra.children = !all;
                f.extra.budget = Some(true);
                *a = Action::Find(f);
            }
            if !compact && button(ui, "修改") {
                go(
                    a,
                    Command::Start(Target::Cap(if all {
                        String::new()
                    } else {
                        b.name.clone()
                    })),
                );
            }
        });
        let ratio = b.spent as f32 / b.amount as f32;
        ui.add(
            egui::ProgressBar::new(ratio.min(1.))
                .desired_height(8.)
                .fill(if left < 0 { expense(ui) } else { ink(ui) }),
        );
        ui.horizontal_wrapped(|ui| {
            if left < 0 {
                ui.colored_label(expense(ui), format!("超出 {}", money(-left, cur)));
            } else {
                ui.label(format!("剩余 {}", money(left, cur)));
                if days > 0 {
                    muted(
                        ui,
                        format!("余下 {days} 天日均 {}", forecast::daily(left, days, cur)),
                    );
                }
                if ratio >= 0.9 {
                    ui.colored_label(expense(ui), "已用掉九成以上");
                }
            }
        });
    }
}
