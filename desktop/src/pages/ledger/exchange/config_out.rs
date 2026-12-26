//! BeeCount 4.2 standalone configuration, one visible local book.
//! Write only the fields understood by both readers. The preview retains no plaintext file.
use super::{bills, local, model::*, save};
use chrono::{Datelike, Local, NaiveDateTime, NaiveTime, Timelike};
use egui::Ui;
use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};
use zeroize::Zeroizing;

const TOO_BIG: &str = "配置超过 4 MiB 或 1 万条的迁移上限，请减少内容后再导出。";
const INVALID_BOOK: &str = "账本名称、币种或预算无法无损迁移，请先核对本机配置。";
const PRIVATE: &str = "隐藏金额时不能导出配置。";
const CHANGED_CONFIG: &str = "账本或计划的下次时间已变化，请重新预览并确认。";
const PHONE_MAX: Amount = 90_000_000_000_000;

#[derive(Default, PartialEq, Eq)]
pub(super) struct Counts {
    pub(super) accounts: usize,
    pub(super) categories: usize,
    pub(super) tags: usize,
    pub(super) budgets: usize,
    pub(super) plans: usize,
    pub(super) skipped: usize,
    hidden: usize,
    fallback: usize,
    foreign: usize,
    children: usize,
    transfers: usize,
    advanced: usize,
    notes: usize,
    tagged: usize,
    missing: usize,
    converted: usize,
    excluded: usize,
    inactive: usize,
    invalid: usize,
    phone_limit: bool,
}

pub(super) struct YamlExport {
    pub(super) bytes: Zeroizing<Vec<u8>>,
    pub(super) counts: Counts,
}

#[derive(Default)]
struct Writer {
    bytes: Zeroizing<Vec<u8>>,
    group: &'static str,
    records: usize,
}

impl Writer {
    fn push(&mut self, value: &str) {
        self.bytes.extend_from_slice(value.as_bytes());
    }

    // The bare dash also selects JSON decoding in both Litz standalone readers.
    fn item(&mut self, group: &'static str) -> Result<()> {
        self.records += 1;
        require(
            self.records <= 10_000 && self.bytes.len() <= 4 * 1024 * 1024,
            TOO_BIG,
        )?;
        if self.group != group {
            self.push(group);
            self.push(":\n  items:\n");
            self.group = group;
        }
        self.push("    -\n");
        Ok(())
    }

    fn key(&mut self, key: &'static str) {
        self.push("      ");
        self.push(key);
        self.push(": ");
    }

    // Only static booleans, unsigned date/ordering fields and fixed point decimals.
    fn numeric(&mut self, key: &'static str, value: impl ToString) {
        self.key(key);
        self.push(&value.to_string());
        self.push("\n");
    }

    // JSON quotes strings and string arrays. Additionally escape line separators
    // and control characters that a YAML parser could normalize before JSON decoding.
    fn quoted<T: Serialize + ?Sized>(&mut self, key: &'static str, value: &T) -> Result<()> {
        let encoded = Zeroizing::new(serde_json::to_string(value).map_err(|_| INVALID_BOOK)?);
        self.key(key);
        let mut start = 0;
        for (i, c) in encoded.char_indices() {
            if matches!(
                c,
                '\u{7f}'
                    ..='\u{9f}' | '\u{2028}' | '\u{2029}' | '\u{feff}' | '\u{fffe}' | '\u{ffff}'
            ) {
                self.push(&encoded[start..i]);
                self.push(&format!("\\u{:04x}", u32::from(c)));
                start = i + c.len_utf8();
            }
        }
        self.push(&encoded[start..]);
        self.push("\n");
        Ok(())
    }
}

fn type_name(kind: Kind) -> &'static str {
    match kind {
        Kind::Expense => "expense",
        Kind::Income => "income",
        Kind::Transfer => "transfer",
    }
}

fn account_type(kind: u8) -> &'static str {
    match kind {
        0 => "cash",
        1 => "bank_card",
        2 => "wechat",
        3 => "alipay",
        4 => "credit_card",
        7 => "loan",
        8 => "investment",
        10 => "real_estate",
        11 => "vehicle",
        12 => "insurance",
        13 => "social_fund",
        _ => "other",
    }
}

fn check_name(value: &str, counts: &mut Counts) -> Result<()> {
    require(
        local::valid_name(value),
        "名称为空、过长或不规范，请先核对本机资料。",
    )?;
    counts.phone_limit |= value.encode_utf16().count() > 64;
    Ok(())
}

#[derive(Default)]
struct Names<'a> {
    accounts: BTreeMap<&'a str, &'a str>,
    categories: BTreeSet<(&'static str, &'a str)>,
    tags: BTreeSet<&'a str>,
}

fn write_names<'a>(
    out: &mut Writer,
    book: &'a local::LocalBook,
    counts: &mut Counts,
) -> Result<Names<'a>> {
    let mut names = Names::default();
    let mut folded = BTreeSet::new();
    let mut currencies = BTreeSet::new();
    for a in &book.accounts {
        if a.hidden {
            counts.hidden += 1;
            continue;
        }
        check_name(&a.name, counts)?;
        require(
            folded.insert(a.name.to_lowercase()),
            "账户名称忽略大小写后重复，请区分后再导出。",
        )?;
        require(
            local::currency_code(&a.currency)
                && a.opening > -local::MONEY_LIMIT
                && a.opening < local::MONEY_LIMIT,
            "账户币种或期初余额超出范围，请核对后再导出。",
        )?;
        if a.currency != book.currency {
            currencies.insert(a.currency.as_str());
            require(
                currencies.len() <= 64,
                "可见账户包含超过 64 种外币，无法完整迁移。",
            )?;
        }
        names.accounts.insert(&a.name, &a.currency);
        out.item("accounts")?;
        out.quoted("name", &a.name)?;
        out.quoted("type", account_type(a.kind))?;
        out.quoted("currency", &a.currency)?;
        out.numeric("initial_balance", number(a.opening, 4));
        counts.accounts += 1;
        counts.fallback += usize::from(account_type(a.kind) == "other" && a.kind != 6);
        counts.phone_limit |= a.opening.abs() > PHONE_MAX;
    }
    counts.foreign = currencies.len();
    let mut groups = BTreeSet::new();
    let mut roots = BTreeSet::new();
    for child in [false, true] {
        for cat in book
            .categories
            .iter()
            .filter(|c| c.parent.is_empty() != child)
        {
            check_name(&cat.name, counts)?;
            let kind = type_name(cat.kind);
            require(
                cat.kind != Kind::Transfer && groups.insert((kind, cat.name.to_lowercase())),
                "存在非收支分类或同类型分类忽略大小写后重名，请区分后再导出。",
            )?;
            if child {
                require(
                    roots.contains(&(kind, cat.parent.as_str())),
                    "子分类缺少同类型的一级分类，请先核对。",
                )?;
                counts.children += 1;
            } else {
                roots.insert((kind, cat.name.as_str()));
            }
            names.categories.insert((kind, &cat.name));
            out.item("categories")?;
            out.quoted("name", &cat.name)?;
            out.quoted("kind", kind)?;
            out.numeric("level", if child { 2 } else { 1 });
            out.numeric("sort_order", counts.categories);
            if child {
                out.quoted("parent_name", &cat.parent)?;
            }
            counts.categories += 1;
        }
    }
    folded.clear();
    for tag in &book.tags {
        check_name(&tag.name, counts)?;
        require(
            folded.insert(tag.name.to_lowercase()),
            "标签名称忽略大小写后重复，请区分后再导出。",
        )?;
        names.tags.insert(&tag.name);
        out.item("tags")?;
        out.quoted("name", &tag.name)?;
        counts.tags += 1;
    }
    Ok(names)
}

fn write_budgets(
    out: &mut Writer,
    book: &local::LocalBook,
    names: &Names<'_>,
    counts: &mut Counts,
) -> Result<()> {
    let total = book.budget.map(|amount| (None, amount));
    let limits = book
        .limits
        .iter()
        .map(|(name, amount)| (Some(name.as_str()), *amount));
    for (category, amount) in total.into_iter().chain(limits) {
        require(
            (1..local::MONEY_LIMIT).contains(&amount)
                && category.is_none_or(|name| names.categories.contains(&("expense", name))),
            INVALID_BOOK,
        )?;
        out.item("budgets")?;
        out.quoted("ledger_name", &book.name)?;
        out.quoted(
            "type",
            if category.is_some() {
                "category"
            } else {
                "total"
            },
        )?;
        out.numeric("amount", number(amount, 4));
        out.numeric("start_day", book.first);
        if let Some(name) = category {
            out.quoted("category_name", name)?;
        }
        counts.budgets += 1;
        counts.phone_limit |= amount > PHONE_MAX;
    }
    Ok(())
}

// Jump to the current calendar interval, without replaying years of overdue bills.
// The original index is a lower bound even if the local clock moved backwards.
fn next_start(plan: &local::Plan, now: NaiveDateTime) -> Option<(String, bool)> {
    let clock = NaiveTime::parse_from_str(&plan.clock, "%H:%M").ok()?;
    let today = now.date();
    let distance = match plan.cycle {
        0 => (today - plan.anchor).num_days(),
        1 => (today - plan.anchor).num_days() / 7,
        2 => {
            i64::from(today.year() - plan.anchor.year()) * 12 + i64::from(today.month())
                - i64::from(plan.anchor.month())
        }
        3 => i64::from(today.year() - plan.anchor.year()),
        _ => return None,
    };
    let interval = u32::try_from(distance.max(0))
        .ok()?
        .checked_div(plan.interval)?;
    let mut cursor = plan.clone();
    cursor.index = cursor.index.max(interval);
    let mut due = cursor.next()?;
    if due < today || (due == today && (clock.hour(), clock.minute()) < (now.hour(), now.minute()))
    {
        cursor.index = cursor.index.checked_add(1)?;
        due = cursor.next()?;
    }
    let start = due.and_time(clock).format("%Y-%m-%dT%H:%M:00").to_string();
    // Reject dates outside the reader's range, DST gaps and ambiguous local times.
    bills::date(&start).ok()?;
    Some((start, cursor.index != plan.index))
}

enum Skip {
    Link,
    Currency,
    Flags,
    Schedule,
    Other,
}

struct Timing {
    start: String,
    end: Option<String>,
    advanced: bool,
}

fn check_plan(
    plan: &local::Plan,
    book: &local::LocalBook,
    names: &Names<'_>,
    now: NaiveDateTime,
) -> std::result::Result<Timing, Skip> {
    let row = &plan.template;
    let transfer = row.kind == Kind::Transfer;
    let category = row.portable_category();
    if row.currency != book.currency
        || row.native.is_some_and(|v| v != row.amount)
        || (transfer && (row.received_currency() != row.currency || row.received() != row.amount))
    {
        return Err(Skip::Currency);
    }
    if row.no_stats != transfer || row.no_budget != transfer {
        return Err(Skip::Flags);
    }
    if !(1..local::MONEY_LIMIT).contains(&row.amount)
        || row.note.encode_utf16().count() > 1024
        || row.tags.len() > 32
        || row.tags.iter().collect::<BTreeSet<_>>().len() != row.tags.len()
        || (transfer
            && (!category.is_empty()
                || row.account.is_empty()
                || row.to_account.is_empty()
                || row.account == row.to_account))
        || (!transfer
            && (!row.to_account.is_empty()
                || !row.to_currency.is_empty()
                || row.to_amount.is_some()))
    {
        return Err(Skip::Other);
    }
    if [&row.account, &row.to_account].into_iter().any(|name| {
        !name.is_empty()
            && names.accounts.get(name.as_str()).copied() != Some(row.currency.as_str())
    }) || (!category.is_empty() && !names.categories.contains(&(type_name(row.kind), category)))
        || row
            .tags
            .iter()
            .any(|name| !names.tags.contains(name.as_str()))
    {
        return Err(Skip::Link);
    }
    if !(1..=365).contains(&plan.interval) || book.plan_conflicts.contains(&plan.id) {
        return Err(Skip::Schedule);
    }
    let (start, advanced) = next_start(plan, now).ok_or(Skip::Schedule)?;
    let end = plan
        .until
        .map(|day| day.format("%Y-%m-%dT23:59:59").to_string());
    if end.as_ref().is_some_and(|s| bills::date(s).is_err()) {
        return Err(Skip::Schedule);
    }
    Ok(Timing {
        start,
        end,
        advanced,
    })
}

fn write_plan(
    out: &mut Writer,
    book: &local::LocalBook,
    plan: &local::Plan,
    time: Timing,
    counts: &mut Counts,
) -> Result<()> {
    let row = &plan.template;
    out.item("recurring_transactions")?;
    out.quoted("ledger_name", &book.name)?;
    out.quoted("type", type_name(row.kind))?;
    out.numeric("amount", number(row.amount, 4));
    out.quoted("currency_code", &row.currency)?;
    out.quoted(
        "frequency",
        ["daily", "weekly", "monthly", "yearly"][usize::from(plan.cycle)],
    )?;
    out.numeric("interval", plan.interval);
    out.quoted("start_date", &time.start)?;
    out.numeric("enabled", false);
    if let Some(end) = time.end {
        out.quoted("end_date", &end)?;
    }
    match plan.cycle {
        1 => out.numeric("day_of_week", plan.anchor.weekday().number_from_monday()),
        2 => out.numeric("day_of_month", plan.anchor.day()),
        3 => {
            out.numeric("month_of_year", plan.anchor.month());
            out.numeric("day_of_month", plan.anchor.day());
        }
        _ => {}
    }
    for (key, value) in [
        ("category_name", row.portable_category()),
        ("account_name", row.account.as_str()),
        ("to_account_name", row.to_account.as_str()),
        ("note", row.note.as_str()),
    ] {
        if !value.is_empty() {
            out.quoted(key, value)?;
        }
    }
    if !row.tags.is_empty() {
        out.quoted("tag_names", &row.tags)?;
        counts.tagged += 1;
    }
    counts.notes += usize::from(!row.note.is_empty());
    counts.plans += 1;
    counts.transfers += usize::from(row.kind == Kind::Transfer);
    counts.advanced += usize::from(time.advanced);
    counts.phone_limit |= row.amount > PHONE_MAX;
    Ok(())
}

pub(super) fn export_yaml(book: &local::LocalBook) -> Result<YamlExport> {
    require(!book.private, PRIVATE)?;
    require(
        !book.name.eq_ignore_ascii_case("Unknown"),
        "BeeCount 将 Unknown 识别为未关联的账本，请先更改账本名。",
    )?;
    require(
        local::currency_code(&book.currency) && (1..=28).contains(&book.first),
        INVALID_BOOK,
    )?;
    let mut counts = Counts::default();
    check_name(&book.name, &mut counts)?;
    let mut out = Writer::default();
    out.item("ledgers")?;
    out.quoted("name", &book.name)?;
    out.quoted("currency", &book.currency)?;
    out.quoted("type", "personal")?;
    let names = write_names(&mut out, book, &mut counts)?;
    write_budgets(&mut out, book, &names, &mut counts)?;
    let now = Local::now().naive_local();
    for plan in &book.plans {
        match check_plan(plan, book, &names, now) {
            Ok(time) => write_plan(&mut out, book, plan, time, &mut counts)?,
            Err(reason) => {
                counts.skipped += 1;
                match reason {
                    Skip::Link => counts.missing += 1,
                    Skip::Currency => counts.converted += 1,
                    Skip::Flags => counts.excluded += 1,
                    Skip::Schedule => counts.inactive += 1,
                    Skip::Other => counts.invalid += 1,
                }
            }
        }
    }
    require(out.bytes.len() <= 4 * 1024 * 1024, TOO_BIG)?;
    require(
        out.bytes
            .split(|&b| b == b'\n')
            .all(|line| line.len() <= 16_384),
        "单条配置过长，请缩短相关名称或计划备注。",
    )?;
    counts.phone_limit |= counts.accounts > 512
        || counts.categories > 1024
        || counts.tags > 1024
        || counts.plans > 500;
    Ok(YamlExport {
        bytes: out.bytes,
        counts,
    })
}

pub(super) struct Preview {
    book_id: String,
    fingerprint: String,
    size: usize,
    counts: Counts,
    consent: bool,
}

pub(super) enum Outcome {
    Stay,
    Saved,
    Cancel,
}

impl Preview {
    pub(super) fn new(book: &local::LocalBook) -> Result<Self> {
        let out = export_yaml(book)?;
        Ok(Self {
            book_id: book.id.clone(),
            fingerprint: bills::digest(&out.bytes[..]),
            size: out.bytes.len(),
            counts: out.counts,
            consent: false,
        })
    }

    fn summary(&self, ui: &mut Ui, book: &local::LocalBook) {
        let c = &self.counts;
        ui.strong("导出 BeeCount 配置 YAML");
        ui.label(format!(
            "「{}」  ·  {}  ·  个人账本  ·  {:.2} KiB",
            book.name,
            book.currency,
            self.size as f64 / 1024.
        ));
        ui.separator();
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("{} 个账户", c.accounts));
            ui.label(format!(
                "{} 个一级分类  ·  {} 个二级分类  ·  {} 个标签",
                c.categories - c.children,
                c.children,
                c.tags
            ));
        });
        ui.label(format!(
            "{} 项预算  ·  {} 个周期计划（其中 {} 个转账）  ·  {} 个含备注  ·  {} 个含标签",
            c.budgets, c.plans, c.transfers, c.notes, c.tagged
        ));
        if c.budgets > 0 {
            ui.weak(format!("预算从每月 {} 日起算。", book.first));
        } else if book.first != 1 {
            ui.weak(format!(
                "当前无预算，原版配置无法单独携带每月 {} 日的账期起算设置。",
                book.first
            ));
        }
        if c.plans > 0 {
            ui.label("所有计划导入后均暂停，请先核对再启用。");
            if c.advanced > 0 {
                ui.weak(format!(
                    "按本机时间，{} 个计划的原定时间已过，已顺延到下一期。",
                    c.advanced
                ));
            }
        }
        let warn = ui.visuals().warn_fg_color;
        if c.hidden > 0 {
            ui.colored_label(warn, format!("已略过 {} 个隐藏账户。", c.hidden));
        }
        if c.fallback > 0 {
            ui.colored_label(
                warn,
                format!("{} 个账户的类型将在原版中显示为「其他」。", c.fallback),
            );
        }
        if c.foreign > 0 {
            ui.colored_label(
                warn,
                format!(
                    "已保留 {} 种外币的原币期初余额。配置不含汇率，导入后请补充汇率。",
                    c.foreign
                ),
            );
        }
        if c.skipped > 0 {
            ui.colored_label(
                warn,
                format!("另有 {} 个计划无法无损迁移，已跳过", c.skipped),
            );
            ui.horizontal_wrapped(|ui| {
                for (reason, count) in [
                    ("隐藏或缺失的账户、分类或标签", c.missing),
                    ("涉及外币折算或转账金额不同", c.converted),
                    ("统计或预算排除标记", c.excluded),
                    ("已结束、待核对或日期无法表示", c.inactive),
                    ("备注过长或其他字段不兼容", c.invalid),
                ] {
                    if count > 0 {
                        ui.label(format!("{reason}  {count}"));
                    }
                }
            });
        }
        if c.phone_limit {
            ui.colored_label(
                warn,
                "有名称、金额或配置数量超过 Litz Android 本机限制，手机端可能无法完整导入。",
            );
        }
        ui.separator();
        ui.label("仅含当前账本配置。流水、小票、期末余额、银行卡资料、外观、应用设置及云端凭据均不导出。");
        ui.colored_label(warn, "原版按名称匹配。请核对目标账本和同名账户、分类、标签，避免关联到其他资料。重复导入可能新增重复计划。");
        ui.colored_label(
            warn,
            "YAML 是明文，包含账户名称与期初、预算、计划金额、备注及标签。请仅保存到可信位置。",
        );
    }

    pub(super) fn show(&mut self, ui: &mut Ui, book: &local::LocalBook) -> Result<Outcome> {
        require(!book.private && self.book_id == book.id, CHANGED_CONFIG)?;
        let action = ui
            .group(|ui| {
                self.summary(ui, book);
                ui.checkbox(
                    &mut self.consent,
                    "我已核对导出范围及跳过项，同意保存明文配置",
                );
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .add_enabled(self.consent, egui::Button::new("选择位置并保存 YAML"))
                        .clicked()
                    {
                        Outcome::Saved
                    } else if ui.button("取消导出").clicked() {
                        Outcome::Cancel
                    } else {
                        Outcome::Stay
                    }
                })
                .inner
            })
            .inner;
        if !matches!(action, Outcome::Saved) {
            return Ok(action);
        }
        require(std::mem::take(&mut self.consent), "请先确认明文导出范围。")?;
        let Some(path) = rfd::FileDialog::new()
            .add_filter("BeeCount YAML", &["yml", "yaml"])
            .set_file_name(format!("BeeCount-Config-{}.yml", Local::now().date_naive()))
            .save_file()
        else {
            return Ok(Outcome::Stay);
        };
        // Recompute after the picker: even a minute boundary can change the next occurrence.
        let out = export_yaml(book)?;
        require(
            out.counts == self.counts && bills::digest(&out.bytes[..]) == self.fingerprint,
            CHANGED_CONFIG,
        )?;
        save(&path, &out.bytes[..]).map_err(|e| {
            if e == STORAGE {
                "无法写入配置，请检查保存位置和磁盘空间。"
            } else {
                e
            }
        })?;
        Ok(Outcome::Saved)
    }
}
