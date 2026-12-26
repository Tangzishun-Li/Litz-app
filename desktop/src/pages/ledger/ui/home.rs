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
                manager::assets(ui, book, p, a);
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
        Panel::Calendar => insights::calendar(ui, book, v.window, a),
        Panel::Stats => insights::statistics(ui, book, v.window, desk, a),
    }
}

fn layout(ui: &mut Ui, book: &LocalBook, a: &mut Action) {
    card(ui, |ui| {
        title(ui, "概览内容与顺序");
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
    streak: (usize, usize),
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
            streak: insights::streak(book, today),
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
                    *a = Action::Find(Filter {
                        kind,
                        ..Default::default()
                    });
                }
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
                        let (streak, count) = summary.streak;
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
                                if name.is_empty() {
                                    muted(ui, "未分类");
                                } else if ui.link(name).clicked() {
                                    *action = Action::Find(Filter {
                                        kind: Some(Kind::Expense),
                                        category: name.clone(),
                                        ..Default::default()
                                    });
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
                        format!("每日可用 {}", super::money(left / days as i128, cur)),
                    );
                }
                if ratio >= 0.9 {
                    ui.colored_label(expense(ui), "已用掉九成以上");
                }
            }
        });
    }
}
