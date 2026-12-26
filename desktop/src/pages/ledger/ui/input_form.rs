use super::super::local::exact_money as money;
use super::super::operations::{Facet, Run};
use super::super::{
    entry::{calculate, ratio, Entry},
    local::CYCLES,
};
use super::*;
use super::{home::go, manager::tint};
use chrono::{Days, Local, NaiveDateTime, Utc};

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
    let amount = private_edit(
        ui,
        TextEdit::singleline(&mut d.amount)
            .hint_text("0.00 或 20+8×2")
            .font(FontId::proportional(24.))
            .desired_width(ui.available_width())
            .char_limit(90),
    );
    if d.amount.is_empty() && ui.memory(|m| m.focused().is_none()) {
        amount.request_focus();
    }
    ui.horizontal_wrapped(|ui| {
        if button(ui, "计算结果")
            || (amount.lost_focus()
                && ui.input(|i| i.key_pressed(egui::Key::Enter) && !i.modifiers.command))
        {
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
            ["清空", "00", "÷2", "="],
        ] {
            ui.horizontal_wrapped(|ui| {
                let width = ((ui.available_width() - 3. * ui.spacing().item_spacing.x) / 4.)
                    .clamp(34., 96.);
                for key in row {
                    if ui.add_sized([width, 34.], Button::new(key)).clicked() {
                        match key {
                            "退格" => {
                                d.amount.pop();
                            }
                            "清空" => {
                                d.amount.clear();
                                ext.error = None;
                            }
                            "=" | "÷2" => match calculate(&d.amount, digits) {
                                Ok(n) => {
                                    let result = if key == "÷2" {
                                        calculate(&format!("{}/2", number(n, digits)), digits)
                                    } else {
                                        Ok(n)
                                    };
                                    match result {
                                        Ok(value) => {
                                            d.amount = number(value, digits);
                                            ext.error = None;
                                        }
                                        Err(e) => ext.error = Some(e),
                                    }
                                }
                                Err(e) => ext.error = Some(e),
                            },
                            _ if d.amount.len() < 90 => d.amount.push_str(key),
                            _ => {}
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
            if a.hidden && a.name != *value {
                continue;
            }
            let mut display = named(&a.icon, &a.name);
            if a.hidden {
                display.push_str(" · 已隐藏");
            }
            let text = RichText::new(display).color(tint(ui, a.color));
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

fn picture(ui: &mut Ui, ext: &Entry, album: &super::super::local::Receipt, a: &mut Action) {
    let count = album.count();
    let index = ext.picture_index.min(count.saturating_sub(1));
    ui.horizontal_wrapped(|ui| {
        if count > 1 {
            muted(ui, format!("小票 {} / {count}", index + 1));
            for n in 0..count {
                if ui
                    .selectable_label(index == n, (n + 1).to_string())
                    .clicked()
                {
                    go(a, Command::SelectPicture(n));
                }
            }
        }
        if let Some(current) = album.images().nth(index) {
            muted(
                ui,
                format!(
                    "{} · 约 {} KiB",
                    current.format.to_uppercase(),
                    (current.content.len() * 3 / 4).div_ceil(1024)
                ),
            );
        }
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
        if button(ui, "查看原图") {
            *a = Action::Tool(Run::Original);
        }
    });
    if let Some(texture) = &ext.preview {
        let original = texture.size_vec2();
        let scale = (ui.available_width() / original.x).min(1.);
        if ui
            .add(egui::Image::new((texture.id(), original * scale)).sense(Sense::click()))
            .on_hover_text("查看当前小票原图")
            .clicked()
        {
            *a = Action::Tool(Run::Original);
        }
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
                d.no_budget = false;
                d.no_stats = false;
                ext.reset_target();
                ext.to_currency.clear();
                if d.editing.is_none() && ext.plan.is_none() && kind != Kind::Transfer {
                    let old = ext.currency.clone();
                    d.account.clear();
                    ext.apply_default(d, book);
                    if old != ext.currency {
                        ext.rate.clear();
                        ext.imported_digits = 0;
                    }
                }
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
    ui.collapsing("从近期备注填入", |ui| {
        let mut seen = BTreeSet::new();
        for row in book
            .rows
            .iter()
            .filter(|r| !r.note.is_empty() && r.kind == d.kind)
        {
            if !seen.insert(row.note.as_str()) {
                continue;
            }
            if ui
                .add(egui::Label::new(&row.note).truncate().sense(Sense::click()))
                .on_hover_text(format!("{} · 点击替换当前备注", row.category_label()))
                .clicked()
            {
                d.note.clone_from(&row.note);
            }
            if seen.len() == 12 {
                break;
            }
        }
        if seen.is_empty() {
            muted(ui, "此类型暂无历史备注。");
        }
    });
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
            ui.label("每");
            private_edit(
                ui,
                TextEdit::singleline(&mut ext.interval)
                    .desired_width(43.)
                    .char_limit(3)
                    .hint_text("1"),
            );
            for (i, text) in ["天", "周", "月", "年"].into_iter().enumerate() {
                ui.selectable_value(&mut ext.cycle, i as u8, text);
            }
            muted(ui, "间隔 1 至 365");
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
    ui.horizontal_wrapped(|ui| {
        let now = Local::now().naive_local();
        let current = NaiveDateTime::parse_from_str(d.at.trim(), FORMAT).unwrap_or(now);
        for (name, date) in [
            ("前一天", current.date() - Days::new(1)),
            ("今天", now.date()),
            ("后一天", current.date() + Days::new(1)),
        ] {
            if button(ui, name) {
                d.at = date.and_time(current.time()).format(FORMAT).to_string();
            }
        }
        if button(ui, "现在") {
            d.at = now.format(FORMAT).to_string();
        }
    });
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
        let count = ext.receipt.as_ref().map_or(0, |pic| pic.count());
        ui.horizontal_wrapped(|ui| {
            if !synthetic
                && ui
                    .add_enabled(
                        count < 9,
                        Button::new(if count == 0 {
                            "附加小票"
                        } else {
                            "追加小票"
                        }),
                    )
                    .clicked()
            {
                go(a, Command::PickPicture);
            }
            if count != 0 && button(ui, "移除当前图片") {
                go(a, Command::RemovePicture);
            }
            muted(
                ui,
                format!("已选 {count} / 9 张 · 每张不超过 4 MiB，本机加密保存"),
            );
        });
        if let Some(album) = ext.receipt.as_ref() {
            let size = album.images().map(|pic| pic.content.len()).sum::<usize>();
            muted(
                ui,
                format!(
                    "本笔附件编码后约 {:.1} MiB · 所有本机账本与附件合计上限 32 MiB",
                    size as f64 / 1_048_576.
                ),
            );
            picture(ui, ext, album, a);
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
        let color = match row.kind {
            Kind::Expense => expense(ui),
            Kind::Income => ink(ui),
            Kind::Transfer => ui.visuals().text_color(),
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
            &Zone::Local
                .show(row.at)
                .format("%Y-%m-%d %H:%M:%S")
                .to_string(),
        );
        if entry.repeat {
            let unit = CYCLES[entry.cycle as usize];
            let interval = entry.interval.trim().parse::<u32>().unwrap_or(1);
            let text = if interval == 1 {
                unit.to_owned()
            } else {
                format!(
                    "每 {interval} {}",
                    ["天", "周", "月", "年"][entry.cycle as usize]
                )
            };
            pair(ui, "周期", &text);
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
        let can_follow = sheet == Sheet::Detail;
        if row.kind != Kind::Transfer {
            let category = book.category(row.kind, &row.category);
            let label = category
                .map(|c| c.label())
                .unwrap_or_else(|| row.category_label().to_owned());
            ui.horizontal_wrapped(|ui| {
                muted(ui, "分类");
                if can_follow && category.is_some() {
                    if ui.link(label).clicked() {
                        *a = Action::Tool(Run::Inspect(Facet::Category(
                            row.kind,
                            row.category.clone(),
                        )));
                    }
                } else {
                    ui.label(label);
                }
            });
        }
        let transfer = row.kind == Kind::Transfer;
        for (label, name, amount) in [
            (
                if transfer { "转出账户" } else { "账户" },
                &row.account,
                money(row.amount, &row.currency),
            ),
            (
                "转入账户",
                &row.to_account,
                money(row.received(), row.received_currency()),
            ),
        ] {
            if label == "转入账户" && !transfer {
                continue;
            }
            ui.horizontal_wrapped(|ui| {
                muted(ui, label);
                if name.is_empty() {
                    muted(ui, "未指定");
                } else if can_follow {
                    if ui.link(name).on_hover_text("查看该账户全部流水").clicked() {
                        *a = Action::Find(Filter {
                            account: name.clone(),
                            all_dates: true,
                            ..Default::default()
                        });
                    }
                } else {
                    ui.label(name);
                }
                if transfer {
                    ui.strong(amount);
                }
            });
        }
        ui.horizontal_wrapped(|ui| {
            muted(ui, "标签");
            if row.tags.is_empty() {
                muted(ui, "无");
            }
            for tag in &row.tags {
                let label = format!("#{tag}");
                if can_follow {
                    if ui.link(label).clicked() {
                        *a = Action::Tool(Run::Inspect(Facet::Tag(tag.clone())));
                    }
                } else {
                    ui.label(label);
                }
            }
        });
        if !row.note.is_empty() {
            pair(ui, "备注", &row.note);
        }
        pair(
            ui,
            "收支统计",
            if row.no_stats || transfer {
                "不计入"
            } else {
                "计入"
            },
        );
        pair(
            ui,
            "支出预算",
            if row.no_budget || row.kind != Kind::Expense {
                "不计入"
            } else {
                "计入"
            },
        );
        if can_follow {
            ui.collapsing("流水编号与来源", |ui| {
                pair(ui, "本机编号", &row.id);
                if row.id.starts_with("I-") {
                    muted(ui, "批量导入流水");
                }
                if row.id.starts_with("plan-") {
                    muted(ui, "周期计划生成的流水");
                }
            });
        }
        if let Some(album) = match sheet {
            Sheet::Preview => entry.receipt.as_ref(),
            Sheet::Detail => book.receipts.get(&row.id),
            _ => None,
        } {
            picture(ui, entry, album, a);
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
                if button(ui, "修改")
                    || ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::E))
                {
                    *a = Action::Edit;
                }
                if button(ui, "复制为新交易")
                    || ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::D))
                {
                    go(a, Command::Copy);
                }
                if button(ui, "移动到账本") {
                    *a = Action::Tool(Run::MoveOne(row.id.clone()));
                }
                if button(ui, "创建周期计划") {
                    *a = Action::Tool(Run::Repeat(row.id.clone()));
                }
                if button(ui, "删除") {
                    *a = Action::Remove;
                }
            }
        });
    });
}
