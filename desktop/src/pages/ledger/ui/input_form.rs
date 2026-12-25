use super::super::local::exact_money as money;
use super::super::{
    entry::{calculate, ratio, Entry},
    local::CYCLES,
};
use super::*;
use super::{home::go, manager::tint};
use chrono::Utc;

// Holding the preview shortcut must not also confirm the transaction.
fn confirm_key(ui: &Ui) -> bool {
    ui.input_mut(|input| {
        let pressed = input.events.iter().any(|event| matches!(event,
            egui::Event::Key { key:egui::Key::Enter, pressed:true, repeat:false, modifiers, .. } if modifiers.command
        ));
        pressed && input.consume_key(egui::Modifiers::COMMAND, egui::Key::Enter)
    })
}

fn calculate_ui(ui: &mut Ui, d: &mut Draft, ext: &mut Entry) {
    let digits = ext.precision();
    muted(ui, format!("金额  ·  {}", ext.currency));
    private_edit(
        ui,
        TextEdit::singleline(&mut d.amount)
            .hint_text("0.00 或 20+8×2")
            .font(FontId::proportional(24.))
            .desired_width(ui.available_width())
            .char_limit(90),
    );
    ui.horizontal_wrapped(|ui| {
        if button(ui, "计算结果") {
            match calculate(&d.amount, digits) {
                Ok(value) => {
                    d.amount = number(value, digits);
                    ext.error = None;
                }
                Err(error) => ext.error = Some(error),
            }
        }
        if let Ok(value) = calculate(&d.amount, digits) {
            ui.strong(money(value, &ext.currency));
            ext.error = None;
        } else if let Some(error) = ext.error {
            ui.colored_label(ui.visuals().error_fg_color, error);
        }
    });
    ui.collapsing("数字键盘", |ui| {
        for row in [
            ["7", "8", "9", "÷"],
            ["4", "5", "6", "×"],
            ["1", "2", "3", "-"],
            ["0", ".", "退格", "+"],
        ] {
            ui.horizontal_wrapped(|ui| {
                let width = ((ui.available_width() - 3. * ui.spacing().item_spacing.x) / 4.)
                    .clamp(34., 96.);
                for key in row {
                    if ui.add_sized([width, 34.], Button::new(key)).clicked() {
                        if key == "退格" {
                            d.amount.pop();
                        } else if d.amount.len() < 90 {
                            d.amount.push_str(key);
                        }
                    }
                }
            });
        }
    });
}

fn account(ui: &mut Ui, label: &str, value: &mut String, currency: &str, book: &LocalBook) {
    input(ui, label, value, "选择或输入新账户名", 64);
    ui.horizontal_wrapped(|ui| {
        for a in book.accounts.iter().filter(|a| a.currency == currency) {
            let text = RichText::new(named(&a.icon, &a.name)).color(tint(ui, a.color));
            if ui.selectable_label(*value == a.name, text).clicked() {
                if *value == a.name {
                    value.clear();
                } else {
                    value.clone_from(&a.name);
                }
            }
        }
    });
}

fn transfer_details(ui: &mut Ui, d: &mut Draft, ext: &mut Entry, book: &LocalBook) {
    if ext.to_currency.is_empty() {
        ext.to_currency.clone_from(&ext.currency);
    }
    if !book.rates.is_empty() {
        ui.horizontal_wrapped(|ui| {
            muted(ui, "转入币种");
            for code in std::iter::once(&book.currency).chain(book.rates.keys()) {
                if ui
                    .selectable_value(&mut ext.to_currency, code.clone(), code.as_str())
                    .changed()
                {
                    ext.reset_target();
                }
            }
        });
    }
    ui.columns(2, |cols| {
        account(
            &mut cols[0],
            "转出账户",
            &mut d.account,
            &ext.currency,
            book,
        );
        account(
            &mut cols[1],
            "转入账户",
            &mut ext.to,
            &ext.to_currency,
            book,
        );
    });
    if ext.to_currency != ext.currency {
        ui.horizontal_wrapped(|ui| {
            ui.selectable_value(&mut ext.by_rate, false, "按实际到账");
            ui.selectable_value(&mut ext.by_rate, true, "按成交汇率");
        });
        if ext.by_rate {
            let label = format!("1 {} 可兑换的 {} 金额", ext.currency, ext.to_currency);
            input(ui, &label, &mut ext.to_rate, "最多十位小数", 21);
            if let (Some(from), Some(to)) = (
                book.rates
                    .get(&ext.currency)
                    .copied()
                    .or_else(|| (ext.currency == book.currency).then_some(10_000)),
                book.rates
                    .get(&ext.to_currency)
                    .copied()
                    .or_else(|| (ext.to_currency == book.currency).then_some(10_000)),
            ) {
                let rate = ratio(to, from);
                if !rate.starts_with('<') && ui.link(format!("采用账本参考汇率 {rate}")).clicked()
                {
                    ext.to_rate = rate;
                }
            }
        } else {
            let label = format!("实际到账 · {}", ext.to_currency);
            input(ui, &label, &mut ext.to_amount, "计入对方账户的金额", 90);
        }
        if let Ok(outgoing) = calculate(&d.amount, ext.precision()) {
            if let Ok(incoming) = ext.incoming(outgoing) {
                muted(
                    ui,
                    format!(
                        "实际到账 {}  ·  1 {} = {} {}",
                        money(incoming, &ext.to_currency),
                        ext.currency,
                        ratio(outgoing, incoming),
                        ext.to_currency
                    ),
                );
            }
        }
        if ext.repeat {
            muted(ui, "周期转账会固定两端金额，汇率变化后可编辑计划。");
        }
    }
    muted(ui, "转账只改变两个不同账户的余额，不计入收支与预算。");
}

fn categories(ui: &mut Ui, book: &LocalBook, draft: &mut Draft) {
    input(
        ui,
        "分类",
        &mut draft.category,
        "选择分类或输入新的分类名",
        64,
    );
    ui.horizontal_wrapped(|ui| {
        muted(ui, "最近");
        let mut recent = BTreeSet::new();
        for row in book.rows.iter().filter(|r| r.kind == draft.kind) {
            if !row.category.is_empty()
                && recent.insert(&row.category)
                && ui.link(&row.category).clicked()
            {
                draft.category.clone_from(&row.category);
            }
            if recent.len() >= 5 {
                break;
            }
        }
    });
    ui.horizontal_wrapped(|ui| {
        for cat in book
            .categories
            .iter()
            .filter(|c| c.kind == draft.kind && c.parent.is_empty())
        {
            let selected = draft.category == cat.name
                || book
                    .category(draft.kind, &draft.category)
                    .is_some_and(|c| c.parent == cat.name);
            let name = RichText::new(named(&cat.icon, &cat.name)).color(tint(ui, cat.color));
            if ui
                .add(
                    Button::new(name)
                        .selected(selected)
                        .min_size(vec2(64., 34.)),
                )
                .clicked()
            {
                draft.category.clone_from(&cat.name);
            }
        }
    });
    let parent = book.category(draft.kind, &draft.category).map(|c| {
        if c.parent.is_empty() {
            c.name.clone()
        } else {
            c.parent.clone()
        }
    });
    if let Some(parent) = parent {
        let children = book
            .categories
            .iter()
            .filter(|c| c.kind == draft.kind && c.parent == parent);
        if children.clone().next().is_some() {
            ui.horizontal_wrapped(|ui| {
                muted(ui, format!("{parent} 下的分类"));
                for child in children {
                    if ui
                        .selectable_label(draft.category == child.name, child.name.as_str())
                        .clicked()
                    {
                        draft.category.clone_from(&child.name);
                    }
                }
            });
        }
    }
}

fn picture(ui: &mut Ui, ext: &Entry, a: &mut Action) {
    if button(
        ui,
        if ext.preview.is_some() {
            "收起小票"
        } else {
            "预览小票"
        },
    ) {
        go(a, Command::Picture);
    }
    if let Some(texture) = &ext.preview {
        let original = texture.size_vec2();
        let scale = (ui.available_width() / original.x).min(1.);
        ui.image((texture.id(), original * scale));
    }
}

pub(super) fn edit(
    ui: &mut Ui,
    d: &mut Draft,
    ext: &mut Entry,
    book: &LocalBook,
    synthetic: bool,
    a: &mut Action,
) {
    card(ui, |ui| {
        ui.horizontal_wrapped(|ui| {
            title(
                ui,
                if ext.plan.is_some() {
                    "修改周期计划"
                } else if d.editing.is_some() {
                    "修改本机流水"
                } else {
                    "记一笔"
                },
            );
            muted(ui, format!("{}  ·  本机", book.name));
        });
        if ui.available_width() >= 812. {
            ui.scope(|ui| {
                ui.spacing_mut().item_spacing.x = 24.;
                ui.columns(2, |cols| {
                    for col in cols.iter_mut() {
                        col.spacing_mut().item_spacing.x = 9.;
                    }
                    entry_fields(&mut cols[0], d, ext, book);
                    entry_options(&mut cols[1], d, ext, book, synthetic, a);
                });
            });
        } else {
            entry_fields(ui, d, ext, book);
            entry_options(ui, d, ext, book, synthetic, a);
        }
    });
}

fn entry_fields(ui: &mut Ui, d: &mut Draft, ext: &mut Entry, book: &LocalBook) {
    ui.horizontal_wrapped(|ui| {
        for kind in [Kind::Expense, Kind::Income, Kind::Transfer] {
            if ui
                .selectable_value(&mut d.kind, kind, kind.label())
                .changed()
            {
                d.category.clear();
                ext.reset_target();
                ext.to_currency.clear();
            }
        }
    });
    if !book.rates.is_empty() {
        ui.horizontal_wrapped(|ui| {
            muted(ui, "原币");
            for code in std::iter::once(&book.currency).chain(book.rates.keys()) {
                if ui
                    .selectable_value(&mut ext.currency, code.clone(), code.as_str())
                    .changed()
                {
                    d.account.clear();
                    ext.imported_digits = 0;
                    ext.rate.clear();
                    ext.reset_target();
                    ext.to_currency.clear();
                }
            }
        });
    }
    calculate_ui(ui, d, ext);
    if ext.currency != book.currency {
        if let Some(rate) = book.rates.get(&ext.currency) {
            muted(ui, format!("参考汇率  1 {} = {} {}。修改旧流水时，金额与币种未变且未填成交汇率将保留原折算值。",
                ext.currency, number(*rate, 4), book.currency));
            if !ext.repeat {
                let label = format!("交易汇率 · 1 {} 折合 {} 金额", ext.currency, book.currency);
                input(ui, &label, &mut ext.rate, "可选，最多十位小数", 21);
            }
        }
    }
    let transfer = d.kind == Kind::Transfer;
    if transfer {
        transfer_details(ui, d, ext, book);
    } else {
        categories(ui, book, d);
        account(ui, "账户 · 可选", &mut d.account, &ext.currency, book);
    }
}

fn entry_options(
    ui: &mut Ui,
    d: &mut Draft,
    ext: &mut Entry,
    book: &LocalBook,
    synthetic: bool,
    a: &mut Action,
) {
    let transfer = d.kind == Kind::Transfer;
    ui.horizontal_wrapped(|ui| {
        muted(ui, "标签");
        for tag in &book.tags {
            let selected = ext.tags.contains(&tag.name);
            if ui
                .selectable_label(
                    selected,
                    RichText::new(&tag.name).color(tint(ui, tag.color)),
                )
                .clicked()
            {
                if selected {
                    ext.tags.retain(|t| t != &tag.name);
                } else {
                    ext.tags.push(tag.name.clone());
                }
            }
        }
    });
    input(ui, "新增标签", &mut d.tag, "多个标签用逗号分隔", 300);
    input(ui, "备注", &mut d.note, "选填，最多 1024 字", 1024);
    if !transfer {
        ui.horizontal_wrapped(|ui| {
            ui.checkbox(&mut d.no_stats, "不计入统计");
            ui.checkbox(&mut d.no_budget, "不计入预算");
        });
    }
    if d.editing.is_none() && ext.plan.is_none() && ext.receipt.is_none() {
        if ui.checkbox(&mut ext.repeat, "设为周期记账").changed() && ext.repeat {
            ext.rate.clear();
        }
    }
    if ext.repeat {
        ui.horizontal_wrapped(|ui| {
            for (i, text) in CYCLES.iter().enumerate() {
                ui.selectable_value(&mut ext.cycle, i as u8, *text);
            }
        });
    }
    input(
        ui,
        if ext.repeat {
            "下次入账 · 系统时区"
        } else {
            "交易时间 · 系统时区"
        },
        &mut d.at,
        "年-月-日 时:分",
        16,
    );
    if ext.repeat {
        input(
            ui,
            "结束日期 · 含当天",
            &mut ext.until,
            "年-月-日，留空长期执行",
            10,
        );
        muted(
            ui,
            "从这个时间起按期入账。遇短月取月末，后续恢复原定日期。错过的日期在下次运行时补记。",
        );
    } else {
        ui.horizontal_wrapped(|ui| {
            if !synthetic
                && button(
                    ui,
                    if ext.receipt.is_none() {
                        "附加小票"
                    } else {
                        "更换小票"
                    },
                )
            {
                go(a, Command::PickPicture);
            }
            if ext.receipt.is_some() && button(ui, "移除小票") {
                go(a, Command::RemovePicture);
            }
            muted(ui, "本机加密保留一张 4 MiB 以内的图片");
        });
        if ext.receipt.is_some() {
            picture(ui, ext, a);
        }
    }
    ui.horizontal_wrapped(|ui| {
        if primary(ui, "预览并核对") || confirm_key(ui) {
            *a = Action::Preview;
        }
        muted(
            ui,
            if cfg!(target_os = "macos") {
                "⌘ + Enter"
            } else {
                "Ctrl + Enter"
            },
        );
    });
}

pub(super) fn detail(
    ui: &mut Ui,
    row: &Row,
    entry: &Entry,
    book: &LocalBook,
    sheet: Sheet,
    a: &mut Action,
) {
    card(ui, |ui| {
        title(
            ui,
            match sheet {
                Sheet::Preview if entry.repeat => "核对周期计划",
                Sheet::Preview => "核对这一笔",
                Sheet::Remove => "删除本机记录与小票？",
                _ => "流水明细",
            },
        );
        pair(ui, "本机账本", &book.name);
        let color = if row.kind == Kind::Expense {
            expense(ui)
        } else {
            ink(ui)
        };
        ui.colored_label(
            color,
            RichText::new(format!("{}   {}", row.kind.label(), row.amount_label()))
                .size(23.)
                .strong(),
        );
        if row.kind == Kind::Transfer && row.received_currency() != row.currency {
            pair(
                ui,
                "实际兑换",
                &format!(
                    "1 {} = {} {}",
                    row.currency,
                    ratio(row.amount, row.received()),
                    row.received_currency()
                ),
            );
        }
        if row.currency != book.currency {
            pair(
                ui,
                "本位币",
                &money(row.base(&book.currency), &book.currency),
            );
            pair(
                ui,
                "折算汇率",
                &format!(
                    "1 {} = {} {}",
                    row.currency,
                    ratio(row.amount, row.base(&book.currency)),
                    book.currency
                ),
            );
        }
        pair(
            ui,
            "发生时间",
            &Zone::Local.show(row.at).format(FORMAT).to_string(),
        );
        if entry.repeat {
            pair(ui, "周期", CYCLES[entry.cycle as usize]);
            if !entry.until.trim().is_empty() {
                pair(ui, "结束日期 · 含当天", entry.until.trim());
            }
            let paused = entry
                .plan
                .as_ref()
                .and_then(|id| book.plans.iter().find(|p| p.id == *id))
                .is_some_and(|p| !p.enabled);
            if paused {
                muted(ui, "此计划当前未执行，保存后可在周期记账中恢复。");
            } else if row.at <= Utc::now() {
                ui.colored_label(
                    expense(ui),
                    "下次入账时间已到。保存启用的计划时将立即入账并补记此后到期的流水。",
                );
            }
        }
        for (label, text) in [
            ("分类", row.category_label().to_owned()),
            ("账户", row.account_label()),
            ("标签", row.tags.join("、")),
            ("备注", row.note.clone()),
        ] {
            if !text.is_empty() {
                pair(ui, label, &text);
            }
        }
        muted(ui, exclusions(row));
        if (sheet == Sheet::Preview && entry.receipt.is_some())
            || (sheet == Sheet::Detail && book.receipts.contains_key(&row.id))
        {
            picture(ui, entry, a);
        }
        ui.horizontal_wrapped(|ui| match sheet {
            Sheet::Preview => {
                if primary(
                    ui,
                    if entry.repeat {
                        "确认保存计划"
                    } else {
                        "确认保存到本机"
                    },
                ) || confirm_key(ui)
                {
                    *a = Action::Confirm;
                }
                if !entry.repeat && button(ui, "保存并继续") {
                    go(a, Command::Continue);
                }
                if button(ui, "返回修改") {
                    *a = Action::Back;
                }
            }
            Sheet::Remove => {
                if button(ui, "确认删除，无法撤销") {
                    *a = Action::Delete;
                }
            }
            _ => {
                if button(ui, "修改") {
                    *a = Action::Edit;
                }
                if button(ui, "复制为新交易") {
                    go(a, Command::Copy);
                }
                if button(ui, "删除") {
                    *a = Action::Remove;
                }
            }
        });
    });
}
