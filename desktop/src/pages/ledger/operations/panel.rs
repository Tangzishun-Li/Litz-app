use super::*;
use change::{Changes, Fields, Review};

pub(super) fn options(
    ui: &mut Ui,
    draft: &mut Changes,
    book: &LocalBook,
    shelf: &Library,
    a: &mut Action,
) {
    card(ui, |ui| {
        if let Some(facet) = &draft.facet {
            title(ui, format!("迁移 · {}", facet.label()));
            migrate(ui, &mut draft.fields, facet, book);
        } else {
            let caption = match draft.task {
                TaskKind::Edit => "批量修改",
                TaskKind::Move => "移动到账本",
                TaskKind::Copy => "复制为新流水",
            };
            title(
                ui,
                format!("{caption} · {} · {} 笔", book.name, draft.ids.len()),
            );
            match draft.task {
                TaskKind::Edit => edit(ui, draft, book),
                TaskKind::Move => destination(ui, draft, book, shelf),
                TaskKind::Copy => {
                    input(
                        ui,
                        "副本记账日",
                        &mut draft.fields.date,
                        "年-月-日，留空保留原日期",
                        10,
                    );
                    ui.horizontal_wrapped(|ui| {
                        if button(ui, "改为今天") {
                            draft.fields.date = Local::now().date_naive().to_string();
                        }
                        if button(ui, "保留日期") {
                            draft.fields.date.clear();
                        }
                    });
                    ui.checkbox(&mut draft.fields.copy_receipts, "复制关联小票");
                    muted(
                        ui,
                        "副本使用新编号并保留原时刻、币种和历史折算值。金额会再次入账。",
                    );
                }
            }
        }
        ui.horizontal_wrapped(|ui| {
            if primary(ui, "预演并核对") {
                *a = Action::Tool(Run::Preview);
            }
            if button(ui, "取消") {
                *a = Action::Back;
            }
        });
    });
}

fn migrate(ui: &mut Ui, f: &mut Fields, facet: &Facet, book: &LocalBook) {
    let options: Vec<_> = match facet {
        Facet::Category(kind, old) => {
            if book
                .categories
                .iter()
                .any(|c| c.kind == *kind && c.parent == *old)
            {
                ui.checkbox(&mut f.children, "同时迁移所有子分类下的记录");
            }
            book.categories
                .iter()
                .filter(|c| c.kind == *kind && c.name != *old)
                .map(|c| (c.name.clone(), c.label()))
                .collect()
        }
        Facet::Tag(old) => book
            .tags
            .iter()
            .filter(|t| t.name != *old)
            .map(|t| (t.name.clone(), format!("#{}", t.name)))
            .collect(),
    };
    select(ui, "迁移到", &mut f.target, &options, "选择不同的目标");
    if options.is_empty() {
        muted(ui, "请先返回建立同类型的目标。");
    }
    ui.columns(2, |cols| {
        input(&mut cols[0], "从", &mut f.first, "年-月-日，不限", 10);
        input(&mut cols[1], "至", &mut f.last, "年-月-日，不限", 10);
    });
    if f.first.is_empty() && f.last.is_empty() {
        ui.checkbox(&mut f.plans, "同时修改周期计划模板（含暂停的计划）");
    } else {
        f.plans = false;
        muted(ui, "指定日期仅修改区间内已入账的流水。");
    }
    muted(
        ui,
        "保留原分类和标签以便继续使用。预算不随记录迁移，已存在的标签自动去重。",
    );
}

fn policy(ui: &mut Ui, label: &str, value: &mut Option<bool>) {
    ui.horizontal_wrapped(|ui| {
        ui.label(label);
        ui.selectable_value(value, None, "保持原样");
        ui.selectable_value(value, Some(true), "计入");
        ui.selectable_value(value, Some(false), "不计入");
    });
}

fn edit(ui: &mut Ui, draft: &mut Changes, book: &LocalBook) {
    let f = &mut draft.fields;
    muted(
        ui,
        "空白项保留原值。修改账户会重算余额，不改变每笔的金额、币种或时间。",
    );
    if let Some(kind) = draft.kinds.filter(|k| *k != Kind::Transfer) {
        let cats: Vec<_> = book
            .categories
            .iter()
            .filter(|c| c.kind == kind)
            .map(|c| (c.name.clone(), c.label()))
            .collect();
        select(ui, "分类", &mut f.category, &cats, "保持原样");
    }
    let accounts: Vec<_> = book
        .accounts
        .iter()
        .filter(|t| !t.hidden)
        .map(|t| (t.name.clone(), format!("{} · {}", t.name, t.currency)))
        .collect();
    let transfer = draft.kinds == Some(Kind::Transfer);
    select(
        ui,
        if transfer {
            "转出账户"
        } else {
            "账户 · 转账为转出方"
        },
        &mut f.account,
        &accounts,
        "保持原样",
    );
    if transfer {
        select(ui, "转入账户", &mut f.incoming, &accounts, "保持原样");
    } else if !draft.has_transfers && f.account.is_empty() {
        ui.checkbox(&mut f.clear_account, "清除账户关联");
    } else {
        f.clear_account = false;
    }
    ui.horizontal_wrapped(|ui| {
        ui.label("标签");
        for (i, text) in ["保持原样", "添加", "移除", "替换全部", "清空"]
            .into_iter()
            .enumerate()
        {
            ui.selectable_value(&mut f.tag_mode, i as u8, text);
        }
    });
    if (1..=3).contains(&f.tag_mode) {
        ui.horizontal_wrapped(|ui| {
            if book.tags.is_empty() {
                muted(ui, "请先在标签页添加标签。");
            }
            for tag in &book.tags {
                let checked = f.tags.contains(&tag.name);
                if ui
                    .selectable_label(checked, format!("#{}", tag.name))
                    .clicked()
                {
                    if checked {
                        f.tags.remove(&tag.name);
                    } else {
                        f.tags.insert(tag.name.clone());
                    }
                }
            }
        });
    }
    ui.horizontal_wrapped(|ui| {
        ui.label("备注");
        for (i, text) in ["保持原样", "替换", "追加", "清空"].into_iter().enumerate() {
            ui.selectable_value(&mut f.note_mode, i as u8, text);
        }
    });
    if matches!(f.note_mode, 1 | 2) {
        input(ui, "备注内容", &mut f.note, "最多 1024 字", 1024);
    }
    if !draft.has_transfers {
        policy(ui, "统计", &mut f.stats);
    }
    if draft.kinds == Some(Kind::Expense) {
        policy(ui, "预算", &mut f.budget);
    }
    if draft.kinds.is_none() {
        muted(
            ui,
            if draft.has_transfers {
                "当前包含转账。要改分类、统计、预算或转入账户，请先筛至单一类型。"
            } else {
                "收入与支出同时选中。要改分类或预算，请先筛至单一类型。"
            },
        );
    }
}

fn destination(ui: &mut Ui, draft: &mut Changes, book: &LocalBook, shelf: &Library) {
    let f = &mut draft.fields;
    let choices: Vec<_> = shelf
        .others
        .iter()
        .filter(|b| !b.private && b.currency == book.currency)
        .map(|b| (b.id.clone(), format!("{} · {}", b.name, b.currency)))
        .collect();
    muted(
        ui,
        "仅限本机同本位币账本。目标缺少的账户将以零期初补建，缺少的分类与标签可随流水建立。",
    );
    if choices.is_empty() {
        muted(
            ui,
            "暂无可用目标。请先建立同本位币的另一本账本，或在目标账本中解除金额遮罩。",
        );
        return;
    }
    let old = f.target.clone();
    select(ui, "移入账本", &mut f.target, &choices, "请选择");
    if old != f.target {
        f.accounts.clear();
        f.categories.clear();
    }
    let Some(dest) = shelf.others.iter().find(|b| b.id == f.target && !b.private) else {
        return;
    };
    if !draft.accounts.is_empty() {
        ui.separator();
        ui.strong("账户匹配");
    }
    for (name, cur) in &draft.accounts {
        ui.push_id(("to-account", name), |ui| {
            let mapped = f.accounts.entry(name.clone()).or_default();
            let original = dest.account(name);
            let mismatch = original.is_some_and(|a| a.hidden || a.currency != *cur);
            let hint = if mismatch {
                "同名账户隐藏或币种冲突，请改选或输入新名称"
            } else if original.is_some() {
                "留空沿用同名账户"
            } else {
                "留空新建同名账户"
            };
            input(ui, &format!("{name} · {cur} →"), mapped, hint, 64);
            ui.horizontal_wrapped(|ui| {
                if mismatch && mapped.is_empty() {
                    ui.colored_label(ui.visuals().error_fg_color, "需重新匹配");
                }
                for acct in dest
                    .accounts
                    .iter()
                    .filter(|a| !a.hidden && a.currency == *cur)
                {
                    if ui
                        .selectable_label(*mapped == acct.name, &acct.name)
                        .clicked()
                    {
                        mapped.clone_from(&acct.name);
                    }
                }
            });
        });
    }
    if !draft.categories.is_empty() {
        ui.separator();
        ui.strong("分类匹配");
    }
    for cat in &draft.categories {
        ui.push_id(("to-category", change::key(cat)), |ui| {
            let mapped = f.categories.entry(change::key(cat)).or_default();
            let origin = dest.category(cat.kind, &cat.name);
            let mismatch = origin.is_some_and(|c| c.parent != cat.parent)
                || (!cat.parent.is_empty()
                    && dest
                        .category(cat.kind, &cat.parent)
                        .is_some_and(|p| !p.parent.is_empty()));
            let options: Vec<_> = dest
                .categories
                .iter()
                .filter(|c| c.kind == cat.kind)
                .map(|c| (c.name.clone(), c.label()))
                .collect();
            let hint = if mismatch {
                "层级冲突，请明确选择"
            } else if origin.is_some() {
                "沿用同名同层级分类"
            } else {
                "按原层级建立"
            };
            select(
                ui,
                &format!("{} · {}", cat.kind.label(), cat.label()),
                mapped,
                &options,
                hint,
            );
        });
    }
}

pub(super) fn review(
    ui: &mut Ui,
    review: &Review,
    page: &mut usize,
    confirmed: &mut bool,
    a: &mut Action,
) {
    card(ui, |ui| {
        title(ui, &review.title);
        for line in &review.warnings {
            ui.colored_label(ui.visuals().warn_fg_color, line);
        }
        for line in &review.notes {
            ui.label(line);
        }
        ui.separator();
        let pages = review.rows.len().div_ceil(8);
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("明细 · 第 {} / {} 页", *page + 1, pages));
            if *page > 0 && button(ui, "上页") {
                *page -= 1;
            }
            if *page + 1 < pages && button(ui, "下页") {
                *page += 1;
            }
        });
        for line in review.rows.iter().skip(*page * 8).take(8) {
            ui.label(line);
            ui.separator();
        }
        ui.checkbox(confirmed, "已核对明细和余额变化，确认处理这些记录");
        ui.horizontal_wrapped(|ui| {
            if ui
                .add_enabled(*confirmed, egui::Button::new("确认执行"))
                .clicked()
            {
                *a = Action::Tool(Run::Commit);
            }
            if button(ui, "返回调整") {
                *a = Action::Back;
            }
        });
    });
}
