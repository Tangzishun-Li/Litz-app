use super::super::local::exact_money as money;
use super::super::{
    local::{Library, ACCOUNT_KINDS, COLORS, CYCLES},
    workspace::Target,
};
use super::home::{go, net};
use super::*;

pub(super) fn tint(ui: &Ui, i: u8) -> Color32 {
    let (day, night) = [
        ([16, 115, 97], [112, 221, 186]),
        ([36, 98, 158], [144, 202, 255]),
        ([156, 83, 24], [246, 177, 120]),
        ([112, 66, 159], [210, 176, 241]),
        ([163, 63, 58], [250, 159, 158]),
        ([19, 101, 120], [115, 204, 221]),
        ([74, 79, 160], [179, 185, 255]),
        ([75, 100, 57], [182, 212, 149]),
    ][i as usize % COLORS.len()];
    let [r, g, b] = if ui.visuals().dark_mode { night } else { day };
    Color32::from_rgb(r, g, b)
}

fn palette(ui: &mut Ui, selected: &mut u8) {
    ui.horizontal_wrapped(|ui| {
        for (i, label) in COLORS.iter().enumerate() {
            ui.selectable_value(
                selected,
                i as u8,
                RichText::new(*label).color(tint(ui, i as u8)),
            );
        }
    });
}

fn choices(book: &LocalBook, kind: Kind, skip: &str, roots: bool) -> Vec<(String, String)> {
    book.categories
        .iter()
        .filter(|c| c.kind == kind && c.name != skip && (!roots || c.parent.is_empty()))
        .map(|c| (c.name.clone(), c.label()))
        .collect()
}

pub(super) fn editor(ui: &mut Ui, desk: &mut Desk, book: &LocalBook, a: &mut Action) {
    let Some(e) = &mut desk.editor else {
        return;
    };
    card(ui, |ui| {
        match &e.target {
            Target::Book => {
                title(
                    ui,
                    if e.create_book {
                        "新建本机账本"
                    } else {
                        "修改账本"
                    },
                );
                input(ui, "名称", &mut e.name, "例如家庭账本", 64);
                input(ui, "封面字", &mut e.icon, "一至两个字", 2);
                if e.create_book || book.empty_for_currency() {
                    input(ui, "本位币代码", &mut e.currency, "CNY、USD、JPY", 3);
                    muted(ui, "创建账户或录入金额后，本位币将锁定。");
                } else {
                    pair(ui, "本位币", &book.currency);
                }
            }
            Target::DeleteBook => {
                title(ui, "删除这本本机账本？");
                ui.label(format!(
                    "「{}」共 {} 笔流水。此操作也会移除其账户、计划、分类、预算和附件，无法撤销。",
                    e.group, e.count
                ));
                input(ui, "输入完整账本名确认", &mut e.name, "账本名称", 64);
            }
            Target::Account(index) => {
                title(
                    ui,
                    if index.is_none() {
                        "新建账户"
                    } else {
                        "修改账户"
                    },
                );
                ui.horizontal_wrapped(|ui| {
                    for (i, name) in ACCOUNT_KINDS.iter().enumerate() {
                        if ui
                            .selectable_value(&mut e.account_kind, i as u8, *name)
                            .clicked()
                            && index.is_none()
                        {
                            e.icon = name.chars().take(1).collect();
                        }
                    }
                });
                input(ui, "账户名称", &mut e.name, "如工资卡或现金", 64);
                input(ui, "图标字", &mut e.icon, "一至两个字", 2);
                palette(ui, &mut e.color);
                if e.count == 0 {
                    ui.horizontal_wrapped(|ui| {
                        muted(ui, "账户币种");
                        for code in std::iter::once(&book.currency).chain(book.rates.keys()) {
                            ui.selectable_value(&mut e.currency, code.clone(), code.as_str());
                        }
                    });
                } else {
                    muted(
                        ui,
                        format!(
                            "{}  ·  名称修改将同步更新 {} 笔流水及计划。",
                            e.currency, e.count
                        ),
                    );
                }
                input(
                    ui,
                    "期初余额",
                    &mut e.value,
                    "如 500，尚欠 100 则填 -100",
                    16,
                );
                muted(
                    ui,
                    "负数表示欠款，正数表示可用资产。调整期初余额会改变所有历史日期的估算净值。",
                );
                wealth::account_fields(ui, &mut e.account);
            }
            Target::Reconcile(_) => {
                title(ui, "余额对账");
                pair(ui, &e.name, &money(e.original, &e.currency));
                input(
                    ui,
                    "实际余额",
                    &mut e.value,
                    "请填写实际余额，欠款填负数",
                    16,
                );
                ui.horizontal_wrapped(|ui| {
                    ui.selectable_value(&mut e.account.adjust_opening, false, "生成平账流水");
                    ui.selectable_value(&mut e.account.adjust_opening, true, "仅修改期初余额");
                });
                if e.account.adjust_opening {
                    muted(ui, "仅修正期初，不新增流水。所有历史日期的余额将随之改变。");
                } else {
                    muted(ui, "差额将记为一笔余额调整，不计入统计和预算。");
                }
            }
            Target::Rate => {
                title(ui, "手工汇率");
                input(ui, "原币代码", &mut e.currency, "如 USD、HKD、JPY", 3);
                ui.horizontal_wrapped(|ui| {
                    for (code, rate) in &book.rates {
                        if ui.selectable_label(*code == e.currency, code).clicked() {
                            e.currency.clone_from(code);
                            e.value = number(*rate, 4);
                        }
                    }
                });
                input(
                    ui,
                    &format!("每 1 单位原币可兑换多少 {}", book.currency),
                    &mut e.value,
                    "例如 7.2000",
                    15,
                );
                muted(ui, "正数，最多四位小数。更新汇率影响资产估值和未来周期计划，保留历史交易折算金额。清空可移除未使用的汇率。");
            }
            Target::Category(index) => {
                title(
                    ui,
                    if index.is_none() {
                        "新建分类"
                    } else {
                        "修改分类"
                    },
                );
                pair(ui, "类型", e.kind.label());
                input(ui, "分类名称", &mut e.name, "同一类型内需唯一", 64);
                input(ui, "图标字", &mut e.icon, "一至两个字", 2);
                palette(ui, &mut e.color);
                let old_name = (*index)
                    .and_then(|i| book.categories.get(i))
                    .map_or("", |c| c.name.as_str());
                if old_name.is_empty()
                    || !book
                        .categories
                        .iter()
                        .any(|c| c.kind == e.kind && c.parent == old_name)
                {
                    select(
                        ui,
                        "所属分类",
                        &mut e.group,
                        &choices(book, e.kind, old_name, true),
                        "顶级分类",
                    );
                } else {
                    muted(ui, "已有子分类，保留为顶级分类。");
                }
                if e.count > 0 {
                    muted(ui, format!("会同时更新 {} 笔流水及计划中的分类。", e.count));
                }
            }
            Target::MoveCategory(_) => {
                title(ui, "合并分类");
                pair(ui, "原分类", &e.name);
                select(
                    ui,
                    "目标分类",
                    &mut e.group,
                    &choices(book, e.kind, &e.name, false),
                    "请选择",
                );
                ui.label(format!(
                    "迁移 {} 笔流水及计划、子类和分类预算，再移除原分类。此操作无法撤销。",
                    e.count
                ));
            }
            Target::Tag(index) => {
                title(
                    ui,
                    if index.is_none() {
                        "新建标签"
                    } else {
                        "修改标签"
                    },
                );
                input(ui, "名称", &mut e.name, "例如差旅", 64);
                palette(ui, &mut e.color);
                if e.count > 0 {
                    muted(ui, format!("会同时更新 {} 笔流水及计划中的标签。", e.count));
                }
            }
            Target::Cap(old) => {
                title(ui, "每期支出预算");
                if old.is_empty() {
                    let items = choices(book, Kind::Expense, "", false);
                    let before = e.name.clone();
                    select(ui, "预算范围", &mut e.name, &items, "总预算");
                    if before != e.name {
                        let current = if e.name.is_empty() {
                            book.budget
                        } else {
                            book.limits.get(&e.name).copied()
                        };
                        e.value = current
                            .map(|n| number(n, local::places(n, &book.currency)))
                            .unwrap_or_default();
                    }
                } else {
                    pair(ui, "分类", old);
                }
                input(
                    ui,
                    &format!("金额 · {}", book.currency),
                    &mut e.value,
                    "正数，留空取消所选预算",
                    15,
                );
                muted(
                    ui,
                    "按账本开始日计算每期；超出设定后，将在本机概览和预算页提醒。",
                );
            }
            Target::Batch(delete) => {
                if *delete {
                    title(ui, "批量删除本机流水");
                    ui.label(format!(
                        "将删除已选择的 {} 笔流水和对应小票，无法撤销。",
                        e.count
                    ));
                } else {
                    title(ui, "批量修改分类");
                    ui.label(format!("将同时修改 {} 笔{}。", e.count, e.kind.label()));
                    select(
                        ui,
                        "新分类",
                        &mut e.group,
                        &choices(book, e.kind, "", false),
                        "请选择",
                    );
                }
            }
            Target::DeletePlan(_) => {
                title(ui, "删除周期计划？");
                ui.label(&e.name);
                muted(ui, "停止后续自动记账，已生成的流水会保留。");
            }
            Target::DeleteTag(_) => {
                title(ui, "删除标签？");
                ui.label(format!(
                    "将从 {} 笔流水及计划中移除「{}」，不会删除流水本身。",
                    e.count, e.name
                ));
            }
            Target::DeleteAccount(_) | Target::DeleteCategory(_) => {
                title(ui, &format!("确认删除「{}」？", e.name));
                if e.count > 0 {
                    muted(ui, format!("仍被 {} 笔流水或计划使用，请先迁移。", e.count));
                } else if matches!(e.target, Target::DeleteAccount(_)) {
                    muted(
                        ui,
                        format!(
                            "将移除账户及其期初余额 {}。",
                            money(e.original, &e.currency)
                        ),
                    );
                }
            }
        }
        let confirm = e.needs_confirmation();
        if confirm {
            ui.checkbox(&mut desk.confirm, "我已核对以上变更");
        }
        ui.horizontal_wrapped(|ui| {
            if ui
                .add_enabled(
                    !confirm || desk.confirm,
                    Button::new(if confirm { "确认执行" } else { "保存" }).min_size(vec2(75., 34.)),
                )
                .clicked()
            {
                go(a, Command::Commit);
            }
            if button(ui, "取消") {
                *a = Action::Back;
            }
        });
    });
}

pub(super) fn assets(
    ui: &mut Ui,
    book: &LocalBook,
    p: &Profile,
    state: &mut Wealth,
    synthetic: bool,
    a: &mut Action,
) {
    card(ui, |ui| {
        net(ui, book, &p.balances);
        muted(
            ui,
            format!("本位币 {}  ·  截至今天  ·  负余额列为负债。", book.currency),
        );
        ui.horizontal_wrapped(|ui| {
            if primary(ui, "＋  新建账户") {
                go(a, Command::Start(Target::Account(None)));
            }
            if button(ui, "手工汇率") {
                go(a, Command::Start(Target::Rate));
            }
            for (code, rate) in &book.rates {
                muted(ui, format!("{code} × {}", number(*rate, 4)));
            }
        });
    });
    if let Some(change) = state.fx.ui(ui, book, synthetic) {
        go(a, Command::ExchangeRates(change));
    }
    wealth::dashboard(ui, book, p, state, a);
    let visible = wealth::visible(book, state);
    let render = |ui: &mut Ui, index: usize, a: &mut Action| {
        let i = visible[index];
        let (account, balance) = (&book.accounts[i], &p.balances[i]);
        ui.push_id(i, |ui| {
            card(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(
                        tint(ui, account.color),
                        RichText::new(named(&account.icon, &account.name)).strong(),
                    );
                    let kind = ACCOUNT_KINDS[account.kind as usize];
                    if !account.name.contains(kind) {
                        muted(ui, kind);
                    }
                    ui.strong(money(balance.amount, &account.currency));
                    if account.currency != book.currency {
                        if let Ok(value) = book.convert(balance.amount, &account.currency) {
                            muted(ui, format!("约 {}", money(value, &book.currency)));
                        }
                    }
                });
                wealth::info(ui, account, balance.amount);
                muted(
                    ui,
                    format!(
                        "期初 {}   收入 {}   支出 {}",
                        money(account.opening, &account.currency),
                        money(balance.income, &account.currency),
                        money(balance.expense, &account.currency)
                    ),
                );
                ui.horizontal_wrapped(|ui| {
                    if button(ui, "余额走势") {
                        go(a, Command::InspectAccount(account.name.clone()));
                    }
                    if button(ui, "账户流水") {
                        *a = Action::Find(Filter {
                            account: account.name.clone(),
                            all_dates: true,
                            ..Default::default()
                        });
                    }
                    if account.kind == 4
                        && balance.amount < 0
                        && !account.hidden
                        && button(ui, "记还款")
                    {
                        go(a, Command::Repay(i));
                    }
                    if button(ui, "调整余额") {
                        go(a, Command::Start(Target::Reconcile(i)));
                    }
                    if button(ui, "编辑") {
                        go(a, Command::Start(Target::Account(Some(i))));
                    }
                    if i > 0 && button(ui, "上移") {
                        go(a, Command::MoveAccount(i, i - 1));
                    }
                    if i + 1 < book.accounts.len() && button(ui, "下移") {
                        go(a, Command::MoveAccount(i, i + 1));
                    }
                    if button(ui, "删除") {
                        go(a, Command::Start(Target::DeleteAccount(i)));
                    }
                });
            })
        });
    };
    pairs(ui, visible.len(), a, render);
}

fn pairs(ui: &mut Ui, len: usize, a: &mut Action, render: impl Fn(&mut Ui, usize, &mut Action)) {
    let stride = if ui.available_width() >= 880. { 2 } else { 1 };
    for i in (0..len).step_by(stride) {
        if stride == 2 {
            ui.columns(2, |cols| {
                render(&mut cols[0], i, a);
                if i + 1 < len {
                    render(&mut cols[1], i + 1, a);
                }
            });
        } else {
            render(ui, i, a);
        }
    }
}

pub(super) fn categories(ui: &mut Ui, book: &LocalBook, desk: &mut Desk, a: &mut Action) {
    use super::super::operations::{Facet, Run};
    let kind = desk.category_kind.get_or_insert(Kind::Expense);
    ui.horizontal_wrapped(|ui| {
        ui.selectable_value(kind, Kind::Expense, "支出");
        ui.selectable_value(kind, Kind::Income, "收入");
        if primary(ui, "＋  新建分类") {
            go(a, Command::Start(Target::Category(None)));
        }
        muted(ui, "拖动图标排序，点名称查看分类收支与明细。");
    });
    let mut uses = std::collections::BTreeMap::<&str, usize>::new();
    for row in book.rows.iter().filter(|r| r.kind == *kind) {
        *uses.entry(row.category.as_str()).or_default() += 1;
    }
    let indexes: Vec<_> = book
        .categories
        .iter()
        .enumerate()
        .filter(|(_, c)| c.kind == *kind)
        .map(|(i, _)| i)
        .collect();
    card(ui, |ui| {
        for (n, &i) in indexes.iter().enumerate() {
            let cat = &book.categories[i];
            let group = ui.push_id(i, |ui| {
                ui.horizontal_wrapped(|ui| {
                    let drag = ui.add(
                        egui::Label::new(
                            RichText::new(if cat.name.contains(&cat.icon) {
                                "≡".to_owned()
                            } else {
                                format!("≡  {}", cat.icon)
                            })
                            .color(tint(ui, cat.color))
                            .strong(),
                        )
                        .sense(Sense::drag()),
                    );
                    if drag.drag_started() {
                        desk.drag_category = Some(i);
                    }
                    let facet = Facet::Category(cat.kind, cat.name.clone());
                    if ui.link(cat.label()).clicked() {
                        *a = Action::Tool(Run::Inspect(facet.clone()));
                    }
                    let count = uses.get(cat.name.as_str()).copied().unwrap_or_default();
                    muted(ui, format!("直属 {count} 笔"));
                    if button(ui, "记一笔") {
                        *a = Action::Tool(Run::Preset(facet.clone()));
                    }
                    if button(ui, "迁移记录") {
                        *a = Action::Tool(Run::Migrate(facet));
                    }
                    if button(ui, "编辑") {
                        go(a, Command::Start(Target::Category(Some(i))));
                    }
                    if button(ui, "合并") {
                        go(a, Command::Start(Target::MoveCategory(i)));
                    }
                    if n > 0 && button(ui, "上移") {
                        go(a, Command::MoveCategory(i, indexes[n - 1]));
                    }
                    if n + 1 < indexes.len() && button(ui, "下移") {
                        go(a, Command::MoveCategory(i, indexes[n + 1]));
                    }
                    if button(ui, "删除") {
                        go(a, Command::Start(Target::DeleteCategory(i)));
                    }
                })
            });
            if let Some(from) = desk.drag_category.filter(|source| *source != i) {
                if ui.input(|input| {
                    input
                        .pointer
                        .interact_pos()
                        .is_some_and(|p| group.response.rect.contains(p))
                }) {
                    ui.painter().hline(
                        group.response.rect.x_range(),
                        group.response.rect.bottom(),
                        (2., ink(ui)),
                    );
                    if ui.input(|input| input.pointer.any_released()) {
                        go(a, Command::MoveCategory(from, i));
                    }
                }
            }
        }
    });
    if !ui.input(|i| i.pointer.any_down()) {
        desk.drag_category = None;
    }
}

pub(super) fn tags(ui: &mut Ui, book: &LocalBook, a: &mut Action) {
    use super::super::operations::{Facet, Run};
    let mut uses = std::collections::BTreeMap::<&str, usize>::new();
    for row in &book.rows {
        for tag in &row.tags {
            *uses.entry(tag.as_str()).or_default() += 1;
        }
    }
    if primary(ui, "＋  新建标签") {
        go(a, Command::Start(Target::Tag(None)));
    }
    card(ui, |ui| {
        if book.tags.is_empty() {
            muted(ui, "在记账时输入标签，或在这里新建彩色标签。");
        }
        for (i, tag) in book.tags.iter().enumerate() {
            ui.push_id(i, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .button(RichText::new(format!("#{}", tag.name)).color(tint(ui, tag.color)))
                        .clicked()
                    {
                        *a = Action::Tool(Run::Inspect(Facet::Tag(tag.name.clone())));
                    }
                    let count = uses.get(tag.name.as_str()).copied().unwrap_or_default();
                    muted(ui, format!("{count} 笔"));
                    if button(ui, "记一笔") {
                        *a = Action::Tool(Run::Preset(Facet::Tag(tag.name.clone())));
                    }
                    if button(ui, "迁移记录") {
                        *a = Action::Tool(Run::Migrate(Facet::Tag(tag.name.clone())));
                    }
                    if button(ui, "编辑") {
                        go(a, Command::Start(Target::Tag(Some(i))));
                    }
                    if button(ui, "删除") {
                        go(a, Command::Start(Target::DeleteTag(i)));
                    }
                })
            });
        }
    });
}

pub(super) fn books(ui: &mut Ui, book: &LocalBook, shelf: &Library, a: &mut Action) {
    ui.horizontal_wrapped(|ui| {
        if primary(ui, "＋  新建账本") {
            go(a, Command::Start(Target::Book));
        }
        if ui
            .selectable_label(shelf.pinned.is_empty(), "打开上次使用的账本")
            .clicked()
        {
            go(a, Command::Pin(String::new()));
        }
    });
    for (i, item) in std::iter::once(book).chain(&shelf.others).enumerate() {
        ui.push_id(i, |ui| {
            card(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    title(ui, named(&item.cover, &item.name));
                    muted(
                        ui,
                        format!("{}  ·  每月 {} 日起", item.currency, item.first),
                    );
                    if item.id == shelf.pinned {
                        ui.colored_label(ink(ui), "默认账本");
                    }
                    if i == 0 {
                        ui.strong("当前使用");
                    }
                });
                ui.horizontal_wrapped(|ui| {
                    if i == 0 {
                        if button(ui, "编辑") {
                            go(a, Command::RenameBook);
                        }
                        if button(ui, "本机设置") {
                            *a = Action::Settings;
                        }
                        if !shelf.others.is_empty() && button(ui, "删除") {
                            go(a, Command::Start(Target::DeleteBook));
                        }
                    } else if button(ui, "切换") {
                        go(a, Command::SelectBook(item.id.clone()));
                    }
                    if item.id != shelf.pinned && button(ui, "设为默认") {
                        go(a, Command::Pin(item.id.clone()));
                    }
                });
            })
        });
    }
    muted(ui, "本机账本各自独立。切换到其他账本后可修改其资料。");
}

pub(super) fn plans(ui: &mut Ui, book: &LocalBook, a: &mut Action) {
    ui.horizontal_wrapped(|ui| {
        if primary(ui, "＋  新建计划") {
            go(a, Command::CreatePlan);
        }
        if button(ui, "立即补记到期流水") {
            go(a, Command::PostDue);
        }
        if button(ui, "每日提醒") {
            *a = Action::Settings;
        }
    });
    muted(ui, "各本机账本按系统时间执行。应用关闭或模块停用时不写入，恢复运行后每轮每本最多补记 366 笔。暂停后恢复会跳过暂停期间的日期。");
    if book.plans.is_empty() {
        card(ui, |ui| {
            title(ui, "把固定收支交给周期计划");
            muted(ui, "定期收取工资，或每月记入房租、服务器续费和订阅开销。");
        });
    }
    pairs(ui, book.plans.len(), a, |ui, i, a| {
        let p = &book.plans[i];
        ui.push_id(i, |ui| {
            card(ui, |ui| {
                let row = &p.template;
                ui.horizontal_wrapped(|ui| {
                    title(
                        ui,
                        format!("{}  ·  {}", row.category_label(), row.amount_label()),
                    );
                    muted(
                        ui,
                        if p.interval <= 1 { format!("{}{}", CYCLES[p.cycle as usize], row.kind.label()) }
                        else { format!("每 {} {} · {}",p.interval,["天","周","月","年"][p.cycle as usize],row.kind.label()) },
                    );
                    muted(ui, row.account_label());
                });
                if !row.note.is_empty() {
                    ui.label(&row.note);
                }
                if let Some(d) = p.until {
                    pair(ui, "结束日期 · 含当天", &d.to_string());
                }
                let blocked = book.accounts.iter().any(|a| a.hidden && row.uses(&a.name));
                if !p.enabled && book.plan_conflicts.contains(&p.id) {
                    if let Some(day) = p.next() {
                        ui.colored_label(expense(ui), format!(
                            "{day} 的周期流水内容不符或存在多份，已暂停。原流水和小票均保留。请核对后恢复，恢复会跳过已过日期。"
                        ));
                    }
                }
                if p.enabled {
                    let mut future = p.clone();
                    let mut times = Vec::new();
                    for _ in 0..4 {
                        let Some(date) = future.next() else { break };
                        times.push(date.to_string());
                        let Some(index) = future.index.checked_add(1) else { break };
                        future.index = index;
                    }
                    if let Some((date, later)) = times.split_first() {
                        pair(ui, "下次入账", &format!("{date}  {}", p.clock));
                        if !later.is_empty() { muted(ui, format!("随后  {}", later.join(" · "))); }
                    }
                } else if p.next().is_none() {
                    muted(ui, "已结束，可修改日期后恢复。");
                } else if blocked {
                    muted(ui, "已暂停 · 请先恢复关联的隐藏账户，或编辑计划改用其他账户。");
                } else {
                    muted(ui, "已暂停");
                }
                ui.horizontal_wrapped(|ui| {
                    if p.next().is_some() && ui.add_enabled(p.enabled || !blocked, Button::new(if p.enabled { "暂停" } else { "恢复" }).min_size(vec2(0.,30.))).clicked() {
                        go(a, Command::Pause(i));
                    }
                    if button(ui, "编辑") {
                        go(a, Command::EditPlan(i));
                    }
                    if button(ui, "删除计划") {
                        go(a, Command::Start(Target::DeletePlan(i)));
                    }
                });
            })
        });
    });
}
