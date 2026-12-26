//! Portable encrypted local libraries. The envelope is independent of the
//! single-device backups and mirror, with an allowlist of local book data.
use super::{bills, local, model::*, original, password, read, save, sealed};
use base64::{engine::general_purpose::STANDARD, Engine};
use chrono::{DateTime, Datelike, Local, NaiveDate, NaiveDateTime, TimeZone, Utc};
use egui::Ui;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use zeroize::{Zeroize, Zeroizing};

const MAGIC: &[u8] = b"LitzBeeLibrary1";
const MAX: usize = 34 * 1024 * 1024;
const BAD: &str = "无法识别通用备份，请核对密码和文件版本。旧版 .bee 请在对应设备单账本入口恢复。";
const LARGE: &str = "通用备份最多 64 个账本、34 MiB。请分批导出。";
const PHOTO: &str = "小票或封面无法解码、格式不一致或超出容量，未恢复该账本。";
const RATE: &str = "汇率超出桌面精度或同币账户汇率不一致。请先在手机上核对统一汇率。";
const CARDS: [&str; 10] = [
    "本期收支",
    "净资产",
    "预算",
    "最近流水",
    "支出排行",
    "记账日历",
    "即将入账",
    "常用分类",
    "消费节奏",
    "记账打卡",
];
const CYCLES: [&str; 4] = ["每天", "每周", "每月", "每年"];

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Package {
    schema: u8,
    id: String,
    origin: String,
    zone: String,
    created_at: DateTime<Utc>,
    books: Vec<Book>,
}
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Book {
    schema: u8,
    id: String,
    name: String,
    currency: String,
    start_day: u32,
    budget: Amount,
    icon: u8,
    color: u8,
    cover: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    cover_jpeg: Option<String>,
    cards: Vec<String>,
    summary_style: u8,
    accounts: Vec<Wallet>,
    categories: Vec<Category>,
    tags: Vec<Tag>,
    entries: Vec<Entry>,
    schedules: Vec<Schedule>,
    #[serde(default)]
    rates: BTreeMap<String, Amount>,
    #[serde(default)]
    private: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    remind_at: Option<u8>,
    #[serde(skip_serializing_if = "Option::is_none")]
    reminded: Option<NaiveDate>,
}
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Wallet {
    name: String,
    currency: String,
    initial: Amount,
    #[serde(rename = "type")]
    kind: String,
    rate: String,
    icon: u8,
    color: u8,
    hidden: bool,
    default_expense: bool,
    default_income: bool,
    bank: String,
    last_four: String,
    note: String,
    credit_limit: Amount,
    billing_day: u8,
    payment_due_day: u8,
    glyph: Option<String>,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Category {
    name: String,
    kind: Kind,
    parent: String,
    icon: u8,
    color: u8,
    budget: Amount,
    glyph: Option<String>,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Tag {
    name: String,
    color: u8,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Picture {
    mime: String,
    data: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    extra: Vec<Picture>,
}
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Entry {
    kind: Kind,
    id: String,
    amount: Amount,
    currency: String,
    date: String,
    instant: Option<DateTime<Utc>>,
    base_amount: Amount,
    category: String,
    account: String,
    to_account: String,
    to_amount: Amount,
    to_currency: Option<String>,
    tags: Vec<String>,
    note: String,
    no_stats: bool,
    no_budget: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    receipt: Option<Picture>,
}
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Schedule {
    id: String,
    template: Entry,
    frequency: String,
    next: NaiveDate,
    interval: u32,
    until: String,
    active: bool,
    anchor: u32,
    original_anchor: Option<NaiveDate>,
    cursor: Option<u32>,
    clock: Option<String>,
}

impl Picture {
    fn from_local(photo: &local::Receipt) -> Self {
        Self {
            mime: match photo.format.as_str() {
                "jpg" => "image/jpeg",
                "png" => "image/png",
                _ => "image/webp",
            }
            .into(),
            data: photo.content.clone(),
            extra: photo.extra.iter().map(Self::from_local).collect(),
        }
    }
    fn restore(self) -> Result<local::Receipt> {
        require(
            self.extra.len() <= 8 && self.extra.iter().all(|p| p.extra.is_empty()),
            PHOTO,
        )?;
        require(self.data.len() <= 5_592_408, PHOTO)?;
        let raw = STANDARD.decode(&self.data).map_err(|_| PHOTO)?;
        require(raw.len() <= 4 * 1024 * 1024, PHOTO)?;
        let mut receipt = original::receipt(&raw).ok_or(PHOTO)?;
        let mime = match receipt.format.as_str() {
            "jpg" => "image/jpeg",
            "png" => "image/png",
            _ => "image/webp",
        };
        require(self.mime == mime, PHOTO)?;
        for picture in self.extra {
            receipt.extra.push(picture.restore()?);
        }
        Ok(receipt)
    }
}

// The billing day is a civil date on both clients. An absolute timestamp may
// only disambiguate a repeated local hour, never move a purchase to another day.
fn transaction_time<T: TimeZone>(
    zone: &T,
    civil: NaiveDateTime,
    hint: Option<DateTime<Utc>>,
) -> Result<DateTime<Utc>> {
    match zone.from_local_datetime(&civil) {
        chrono::LocalResult::Single(t) => Ok(t.to_utc()),
        chrono::LocalResult::Ambiguous(early, late) => hint
            .filter(|t| *t == early.to_utc() || *t == late.to_utc())
            .ok_or("有流水处于夏令时重复的时段，无法确认具体时刻，请在来源设备核对。"),
        chrono::LocalResult::None => Err("本机时区不存在该流水时间，请在来源设备核对。"),
    }
}

#[cfg(test)]
#[test]
fn portable_bill_keeps_its_day_across_time_zones() {
    let civil = NaiveDate::from_ymd_opt(2026, 12, 31)
        .unwrap()
        .and_hms_opt(23, 50, 0)
        .unwrap();
    let east = chrono::FixedOffset::east_opt(8 * 3600).unwrap();
    let saved = transaction_time(&east, civil, Some(civil.and_utc())).unwrap();
    assert_eq!(saved.with_timezone(&east).naive_local(), civil);
    assert_eq!(
        transaction_time(&Utc, civil, Some(saved)).unwrap(),
        civil.and_utc()
    );
}

#[test]
fn portable_transfer_and_schedule_keep_both_accounts_without_a_display_category() {
    let row = Row {
        id: "transfer-example".into(),
        kind: Kind::Transfer,
        amount: 125_000,
        currency: "CNY".into(),
        native: Some(125_000),
        at: DateTime::parse_from_rfc3339("2026-04-17T04:00:00Z")
            .unwrap()
            .to_utc(),
        category: "转账".into(),
        account: "合成现金".into(),
        to_account: "合成银行卡".into(),
        to_currency: String::new(),
        to_amount: None,
        tags: vec![],
        note: String::new(),
        no_stats: true,
        no_budget: true,
    };
    let plan = local::Plan {
        id: "transfer-plan".into(),
        template: Row {
            id: "transfer-template".into(),
            ..row.clone()
        },
        cycle: 2,
        interval: 2,
        anchor: NaiveDate::from_ymd_opt(2099, 1, 31).unwrap(),
        until: None,
        clock: "09:30".into(),
        index: 0,
        enabled: true,
    };
    let mut source = LocalBook {
        rows: vec![row],
        plans: vec![plan],
        ..Default::default()
    };
    source.adopt_labels().unwrap();
    let portable = Book::from_local(&source).unwrap();
    assert!(portable.entries[0].category.is_empty());
    assert!(portable.schedules[0].template.category.is_empty());
    let mut entry = source.rows[0].clone();
    entry.kind = Kind::Expense;
    assert_eq!(entry.portable_category(), "转账");

    for android in [false, true] {
        let mut data = serde_json::to_value(&portable).unwrap();
        let caption = if android { "" } else { "转账" };
        data["entries"][0]["category"] = serde_json::json!(caption);
        data["schedules"][0]["template"]["category"] = serde_json::json!(caption);
        if android {
            // Android derives target currency from the wallet and the clock from the template.
            data["entries"][0]
                .as_object_mut()
                .unwrap()
                .remove("toCurrency");
            let schedule = &mut data["schedules"][0];
            schedule["template"]
                .as_object_mut()
                .unwrap()
                .remove("toCurrency");
            for key in ["originalAnchor", "cursor", "clock"] {
                schedule.as_object_mut().unwrap().remove(key);
            }
        }
        let decoded: Book = serde_json::from_value(data).unwrap();
        let (book, _) = decoded.restore("restored".into(), android).unwrap();
        for value in [&book.rows[0], &book.plans[0].template] {
            assert_eq!(value.account, "合成现金");
            assert_eq!(value.to_account, "合成银行卡");
            assert_eq!(value.received_currency(), "CNY");
            assert_eq!(value.received(), 125_000);
            assert!(value.no_stats && value.no_budget && value.category.is_empty());
        }
        assert!(!book.plans[0].enabled);
        assert_eq!(book.plans[0].interval, 2);
        assert_eq!(book.plans[0].next(), source.plans[0].next());
    }

    let yaml = super::config_out::export_yaml(&source).unwrap();
    assert_eq!((yaml.counts.plans, yaml.counts.skipped), (1, 0));
    let text = std::str::from_utf8(&yaml.bytes).unwrap();
    let (_, transfer) = text.split_once("recurring_transactions:").unwrap();
    assert!(transfer.contains("to_account_name") && !transfer.contains("category_name"));
    assert_eq!(source.rows[0].category, "转账");
}

impl Entry {
    fn from_local(row: &Row, book: &LocalBook) -> Self {
        Self {
            kind: row.kind,
            id: row.id.clone(),
            amount: row.amount,
            currency: row.currency.clone(),
            date: row
                .at
                .with_timezone(&Local)
                .format("%Y-%m-%dT%H:%M:%S%.f")
                .to_string(),
            instant: Some(row.at),
            base_amount: row.base(&book.currency),
            category: row.portable_category().to_owned(),
            account: row.account.clone(),
            to_account: row.to_account.clone(),
            to_amount: if row.kind == Kind::Transfer {
                row.received()
            } else {
                0
            },
            to_currency: (row.kind == Kind::Transfer).then(|| row.received_currency().to_owned()),
            tags: row.tags.clone(),
            note: row.note.clone(),
            no_stats: row.no_stats,
            no_budget: row.no_budget,
            receipt: book.receipts.get(&row.id).map(Picture::from_local),
        }
    }
    fn restore(
        self,
        book: &mut LocalBook,
        plan: bool,
        warnings: &mut BTreeSet<String>,
    ) -> Result<Row> {
        let civil = NaiveDateTime::parse_from_str(&self.date, "%Y-%m-%dT%H:%M:%S%.f")
            .or_else(|_| NaiveDateTime::parse_from_str(&self.date, "%Y-%m-%dT%H:%M"))
            .map_err(|_| WHEN)?;
        let at = transaction_time(&Local, civil, self.instant)?;
        if self.instant.is_some_and(|instant| instant != at) {
            warnings.insert("时区不同，仍按原账本填写的日期和时间入账。".into());
        }
        let transfer = self.kind == Kind::Transfer;
        let target = if transfer {
            require(self.category.is_empty() || self.category == "转账", BAD)?;
            let account = book.account(&self.to_account).ok_or("转入账户缺失。")?;
            require(
                self.to_currency
                    .as_ref()
                    .is_none_or(|s| s == &account.currency),
                "转入币种与账户不一致。",
            )?;
            account.currency.clone()
        } else {
            require(self.to_amount == 0 && self.to_currency.is_none(), BAD)?;
            String::new()
        };
        if self.currency != book.currency && !book.rates.contains_key(&self.currency) {
            // Android may hold foreign cash rows without an account or a global rate.
            require(
                (1..local::MONEY_LIMIT).contains(&self.amount) && self.base_amount > 0,
                RATE,
            )?;
            let scaled = self
                .base_amount
                .checked_mul(10000)
                .and_then(|n| n.checked_add(self.amount / 2))
                .ok_or(RATE)?;
            let rate = scaled / self.amount;
            require((1..local::MONEY_LIMIT).contains(&rate), RATE)?;
            book.rates.insert(self.currency.clone(), rate);
            warnings.insert(format!(
                "{} 没有账户汇率，按首笔折算值初始化。所有流水的本位币金额保持原值。",
                self.currency
            ));
        }
        if let Some(photo) = self.receipt {
            require(!plan, PHOTO)?;
            book.receipts.insert(self.id.clone(), photo.restore()?);
        }
        Ok(Row {
            id: self.id,
            kind: self.kind,
            amount: self.amount,
            currency: self.currency,
            native: Some(self.base_amount),
            at,
            category: if transfer {
                String::new()
            } else {
                self.category
            },
            account: self.account,
            to_account: self.to_account,
            to_amount: transfer.then_some(self.to_amount),
            to_currency: target,
            tags: self.tags,
            note: self.note,
            no_stats: transfer || self.no_stats,
            no_budget: transfer || self.no_budget,
        })
    }
}

impl Schedule {
    fn from_local(plan: &local::Plan, book: &LocalBook) -> Result<Self> {
        let mut template = Entry::from_local(&plan.template, book);
        template.receipt = None;
        Ok(Self {
            id: plan.id.clone(),
            template,
            frequency: CYCLES[usize::from(plan.cycle)].into(),
            next: plan
                .scheduled_day()
                .ok_or("存在超出日期支持范围的周期，请核对。")?,
            interval: plan.interval,
            until: plan.until.map(|d| d.to_string()).unwrap_or_default(),
            active: plan.enabled,
            anchor: plan.anchor.day(),
            original_anchor: Some(plan.anchor),
            cursor: Some(plan.index),
            clock: Some(plan.clock.clone()),
        })
    }
    fn restore(self, book: &mut LocalBook, warnings: &mut BTreeSet<String>) -> Result<local::Plan> {
        let cycle = CYCLES
            .iter()
            .position(|s| *s == self.frequency)
            .ok_or(BAD)? as u8;
        require(
            (1..=31).contains(&self.anchor) && (1..=365).contains(&self.interval),
            BAD,
        )?;
        if self.clock.is_none()
            && self
                .template
                .date
                .get(17..19)
                .is_some_and(|seconds| seconds != "00")
        {
            warnings.insert("桌面周期按分钟执行，模板内的交易时间仍保留原秒数。".into());
        }
        let clock = self
            .clock
            .unwrap_or_else(|| self.template.date.get(11..16).unwrap_or("").to_owned());
        chrono::NaiveTime::parse_from_str(&clock, "%H:%M").map_err(|_| WHEN)?;
        let template = self.template.restore(book, true, warnings)?;
        let until = if self.until.is_empty() {
            None
        } else {
            Some(local::day(&self.until)?)
        };
        let (anchor, index) = match (self.original_anchor, self.cursor) {
            (Some(date), Some(index)) => (date, index),
            (None, None) if cycle <= 1 => {
                let step = u64::from(self.interval) * if cycle == 1 { 7 } else { 1 };
                let days = until
                    .filter(|end| *end < self.next)
                    .map_or(0, |end| (self.next - end).num_days() as u64);
                let index = days.div_ceil(step);
                let anchor = self
                    .next
                    .checked_sub_days(chrono::Days::new(index * step))
                    .ok_or(WHEN)?;
                (anchor, u32::try_from(index).map_err(|_| WHEN)?)
            }
            (None, None) => {
                let step = if cycle == 2 {
                    self.interval
                } else {
                    self.interval * 12
                };
                (0..=400)
                    .find_map(|i| {
                        let month = self
                            .next
                            .with_day(1)?
                            .checked_sub_months(chrono::Months::new(i * step))?;
                        month
                            .with_day(self.anchor)
                            .filter(|date| date.year() >= 2 && until.is_none_or(|end| *date <= end))
                            .map(|date| (date, i))
                    })
                    .ok_or("无法保留周期约定日，请核对来源计划。")?
            }
            _ => return Err(BAD),
        };
        let plan = local::Plan {
            id: self.id,
            template,
            cycle,
            interval: self.interval,
            anchor,
            index,
            clock,
            until,
            enabled: false,
        };
        require(
            plan.scheduled_day() == Some(self.next),
            "周期游标与约定日不匹配。",
        )?;
        Ok(plan)
    }
}

impl Book {
    fn from_local(book: &LocalBook) -> Result<Self> {
        book.validate()?;
        let accounts = book
            .accounts
            .iter()
            .map(|a| {
                let rate = book.rates.get(&a.currency).copied().unwrap_or(10_000);
                Wallet {
                    name: a.name.clone(),
                    currency: a.currency.clone(),
                    initial: a.opening,
                    kind: local::ACCOUNT_KINDS[usize::from(a.kind)].into(),
                    rate: number(rate, 4),
                    icon: 0,
                    color: a.color,
                    hidden: a.hidden,
                    default_expense: a.default_expense,
                    default_income: a.default_income,
                    bank: a.bank.clone(),
                    last_four: a.last_four.clone(),
                    note: a.note.clone(),
                    credit_limit: a.credit_limit,
                    billing_day: a.billing_day,
                    payment_due_day: a.payment_due_day,
                    glyph: Some(a.icon.clone()),
                }
            })
            .collect();
        let categories = book
            .categories
            .iter()
            .map(|c| Category {
                name: c.name.clone(),
                kind: c.kind,
                parent: c.parent.clone(),
                icon: 0,
                color: c.color,
                budget: if c.kind == Kind::Expense {
                    book.limits.get(&c.name).copied().unwrap_or(0)
                } else {
                    0
                },
                glyph: Some(c.icon.clone()),
            })
            .collect();
        Ok(Self {
            schema: 2,
            id: book.id.clone(),
            name: book.name.clone(),
            currency: book.currency.clone(),
            start_day: book.first,
            budget: book.budget.unwrap_or_default(),
            icon: 0,
            color: 0,
            cover: book.cover.clone(),
            cover_jpeg: None,
            cards: book
                .cards
                .iter()
                .map(|i| CARDS[usize::from(*i)].into())
                .collect(),
            summary_style: book.summary_style,
            accounts,
            categories,
            tags: book
                .tags
                .iter()
                .map(|t| Tag {
                    name: t.name.clone(),
                    color: t.color,
                })
                .collect(),
            entries: book
                .rows
                .iter()
                .map(|row| Entry::from_local(row, book))
                .collect(),
            schedules: book
                .plans
                .iter()
                .map(|p| Schedule::from_local(p, book))
                .collect::<Result<_>>()?,
            rates: book.rates.clone(),
            private: book.private,
            remind_at: book.remind_at,
            reminded: book.reminded,
        })
    }
    fn restore(self, id: String, android: bool) -> Result<(LocalBook, BTreeSet<String>)> {
        require(
            (1..=2).contains(&self.schema),
            "来源账本版本不兼容，请升级。",
        )?;
        let mut warnings = BTreeSet::new();
        if android {
            warnings.insert("手机图标、配色与首页卡片按桌面样式适配。".into());
            if self.cover_jpeg.is_some() {
                warnings.insert("桌面不支持手机图片封面，只保留文字封面。".into());
            }
        }
        let mut book = LocalBook {
            id,
            name: self.name,
            currency: self.currency,
            first: self.start_day,
            budget: (self.budget != 0).then_some(self.budget),
            cover: self.cover,
            private: self.private,
            summary_style: self.summary_style,
            categories: Vec::new(),
            cards: Vec::new(),
            rates: self.rates,
            ..LocalBook::default()
        };
        if self.remind_at.is_some() || self.reminded.is_some() {
            warnings.insert("新账本默认关闭提醒，以免重复通知。".into());
        }
        for card in self.cards {
            if let Some(i) = CARDS.iter().position(|v| *v == card) {
                book.cards.push(i as u8);
            }
        }
        for wallet in self.accounts {
            let kind = local::ACCOUNT_KINDS
                .iter()
                .position(|s| *s == wallet.kind)
                .ok_or("无法匹配账户类型。")?;
            let mut raw = wallet.rate.as_str();
            if raw.contains('.') {
                raw = raw.trim_end_matches('0').trim_end_matches('.');
            }
            let value = decimal(raw, 4, 10).map_err(|_| RATE)?;
            if wallet.currency == book.currency {
                require(value == 10000, RATE)?;
            } else {
                require(
                    book.rates
                        .insert(wallet.currency.clone(), value)
                        .is_none_or(|prior| prior == value),
                    RATE,
                )?;
            }
            let icon = wallet
                .glyph
                .unwrap_or_else(|| wallet.kind.chars().take(1).collect());
            book.accounts.push(local::Account {
                name: wallet.name,
                kind: kind as u8,
                icon,
                color: wallet.color,
                currency: wallet.currency,
                opening: wallet.initial,
                hidden: wallet.hidden,
                default_expense: wallet.default_expense,
                default_income: wallet.default_income,
                bank: wallet.bank,
                last_four: wallet.last_four,
                note: wallet.note,
                credit_limit: wallet.credit_limit,
                billing_day: wallet.billing_day,
                payment_due_day: wallet.payment_due_day,
            });
        }
        for group in self.categories {
            if group.budget != 0 {
                require(group.kind == Kind::Expense, BAD)?;
                book.limits.insert(group.name.clone(), group.budget);
            }
            let icon = group
                .glyph
                .unwrap_or_else(|| group.name.chars().take(1).collect());
            book.categories.push(local::Category {
                name: group.name,
                kind: group.kind,
                parent: group.parent,
                icon,
                color: group.color,
            });
        }
        for tag in self.tags {
            book.tags.push(local::Label {
                name: tag.name,
                color: tag.color,
            });
        }
        for entry in self.entries {
            let row = entry.restore(&mut book, false, &mut warnings)?;
            book.rows.push(row);
        }
        for schedule in self.schedules {
            let plan = schedule.restore(&mut book, &mut warnings)?;
            book.plans.push(plan);
        }
        book.adopt_labels()?;
        book.validate()?;
        Ok((book, warnings))
    }
}

fn export(books: &[&LocalBook], key: &str) -> Result<Vec<u8>> {
    require((1..=64).contains(&books.len()), LARGE)?;
    let now = Utc::now();
    let package = Package {
        schema: 1,
        id: local::id(),
        origin: "desktop".into(),
        zone: now.with_timezone(&Local).format("%:z").to_string(),
        created_at: now,
        books: books
            .iter()
            .map(|book| Book::from_local(book))
            .collect::<Result<_>>()?,
    };
    let raw = Zeroizing::new(serde_json::to_vec(&package).map_err(|_| STORAGE)?);
    require(raw.len() <= MAX - MAGIC.len() - 44, LARGE)?;
    sealed::seal(MAGIC, &raw, key)
}

struct Item {
    name: String,
    selected: bool,
    value: Result<(LocalBook, BTreeSet<String>)>,
}
struct Opened {
    title: String,
    items: Vec<Item>,
    confirmed: bool,
}
fn open(data: &[u8], key: &str, existing: &BTreeSet<&str>) -> Result<Opened> {
    let raw = sealed::open(MAGIC, data, key).map_err(|_| BAD)?;
    let package: Package = serde_json::from_slice(&raw).map_err(|_| BAD)?;
    require(
        package.schema == 1 && matches!(package.origin.as_str(), "android" | "desktop"),
        BAD,
    )?;
    require(
        !package.id.is_empty()
            && package.id.len() <= 80
            && package.zone.len() <= 100
            && !package.zone.chars().any(char::is_control),
        BAD,
    )?;
    require((1..=64).contains(&package.books.len()), LARGE)?;
    let android = package.origin == "android";
    let mut items = Vec::new();
    let mut ids = BTreeSet::new();
    for book in package.books {
        let name = book
            .name
            .chars()
            .filter(|c| !c.is_control())
            .take(64)
            .collect();
        let id = format!(
            "LB-{}",
            bills::digest(format!("{}|{}", package.id, book.id))
        );
        require(ids.insert(id.clone()), BAD)?;
        let value = if existing.contains(id.as_str()) {
            Err("这个备份中的账本已经恢复。")
        } else {
            book.restore(id, android)
        };
        items.push(Item {
            name,
            selected: value.is_ok(),
            value,
        });
    }
    let platform = if android { "Android" } else { "桌面" };
    let title = format!(
        "{platform} · {} · 源时区 {}",
        package.created_at.format("%Y-%m-%d %H:%M UTC"),
        package.zone
    );
    Ok(Opened {
        title,
        items,
        confirmed: false,
    })
}

#[derive(Default)]
pub(super) struct Backup {
    visible: bool,
    key: String,
    repeat: String,
    exporting: Option<BTreeSet<String>>,
    opened: Option<Opened>,
    message: Option<&'static str>,
    prepared: Option<Vec<LocalBook>>,
}
impl Drop for Backup {
    fn drop(&mut self) {
        self.key.zeroize();
        self.repeat.zeroize();
    }
}

impl Backup {
    pub(super) fn ui(
        &mut self,
        ui: &mut Ui,
        active: &LocalBook,
        shelf: &local::Library,
    ) -> Result<Option<Vec<LocalBook>>> {
        if ui
            .selectable_label(self.visible, "手机与桌面通用加密备份 · 可选多个账本")
            .clicked()
        {
            self.visible = !self.visible;
            self.key.zeroize();
            self.repeat.zeroize();
            self.opened = None;
            self.prepared = None;
            self.message = None;
        }
        if !self.visible {
            return Ok(None);
        }
        let books: Vec<_> = std::iter::once(active).chain(&shelf.others).collect();
        ui.label(
            "含账本、账户、分类、标签、小票、流水、周期和预算。不含云端密钥。请妥善保管独立密码。",
        );
        if let Some(hint) = self.message {
            ui.strong(hint);
        }
        if self.opened.is_none() {
            let selection = self
                .exporting
                .get_or_insert_with(|| BTreeSet::from([active.id.clone()]));
            if ui
                .button(if selection.len() == books.len() {
                    "取消全选"
                } else {
                    "全部本机账本"
                })
                .clicked()
            {
                if selection.len() == books.len() {
                    selection.clear();
                } else {
                    *selection = books.iter().map(|b| b.id.clone()).collect();
                }
            }
            for book in &books {
                let mut selected = selection.contains(&book.id);
                let title = if book.private {
                    format!("{} · 隐私账本", book.name)
                } else {
                    format!("{} · {} · {} 笔", book.name, book.currency, book.rows.len())
                };
                if ui.checkbox(&mut selected, title).changed() {
                    if selected {
                        selection.insert(book.id.clone());
                    } else {
                        selection.remove(&book.id);
                    }
                }
            }
            ui.horizontal_wrapped(|ui| {
                password(ui, "独立密码 · 12–256 位", &mut self.key);
                password(ui, "导出时再次输入", &mut self.repeat);
            });
            let valid = (12..=256).contains(&self.key.encode_utf16().count());
            let (output, input) = ui
                .horizontal_wrapped(|ui| {
                    (
                        ui.add_enabled(
                            valid && self.key == self.repeat && !selection.is_empty(),
                            egui::Button::new(format!("导出 {} 本", selection.len())),
                        )
                        .clicked(),
                        ui.add_enabled(valid, egui::Button::new("打开通用备份"))
                            .clicked(),
                    )
                })
                .inner;
            if output {
                let suggested = format!("Litz-Library-{}.litzbee", Local::now().date_naive());
                if let Some(path) = rfd::FileDialog::new().set_file_name(suggested).save_file() {
                    let chosen: Vec<_> = books
                        .iter()
                        .copied()
                        .filter(|book| selection.contains(&book.id))
                        .collect();
                    require(chosen.len() == selection.len(), CHANGED)?;
                    let result = export(&chosen, &self.key);
                    self.key.zeroize();
                    self.repeat.zeroize();
                    save(&path, &result?)?;
                    self.message = Some("备份已保存，请将密码和备份分开保管。");
                }
            }
            if input {
                if let Some(path) = rfd::FileDialog::new()
                    .add_filter("Litz 通用加密备份", &["litzbee"])
                    .pick_file()
                {
                    self.message = None;
                    let known = books.iter().map(|b| b.id.as_str()).collect();
                    let result = open(&read(&path, MAX)?, &self.key, &known);
                    self.key.zeroize();
                    self.repeat.zeroize();
                    self.opened = Some(result?);
                }
            }
        }
        if let Some(archive) = self.opened.as_mut() {
            ui.strong(&archive.title);
            ui.weak("按原账本当地日期和时间恢复。保留现有账本、默认账本和提醒设置。新账本中的周期全部暂停。");
            for item in &mut archive.items {
                match &item.value {
                    Ok((book, warnings)) => {
                        let label = if book.private {
                            format!("{} · 隐私账本", book.name)
                        } else {
                            format!(
                                "{} · {} · {} 笔 · {} 账户 · {} 周期 · {} 图",
                                book.name,
                                book.currency,
                                book.rows.len(),
                                book.accounts.len(),
                                book.plans.len(),
                                book.receipts
                                    .values()
                                    .map(|r| 1 + r.extra.len())
                                    .sum::<usize>()
                            )
                        };
                        if ui.checkbox(&mut item.selected, label).changed() {
                            self.prepared = None;
                            archive.confirmed = false;
                        }
                        for warning in warnings {
                            ui.weak(warning);
                        }
                    }
                    Err(hint) => {
                        ui.label(format!("{} · {hint}", item.name));
                    }
                }
            }
            let (preview, cancel) = ui
                .horizontal(|ui| {
                    (
                        ui.button("检查并预览").clicked(),
                        ui.button("取消恢复").clicked(),
                    )
                })
                .inner;
            if cancel {
                self.opened = None;
                self.prepared = None;
                return Ok(None);
            }
            if preview {
                self.prepared = None;
                archive.confirmed = false;
                let mut names: BTreeSet<_> = books.iter().map(|book| book.name.clone()).collect();
                let mut additions = Vec::new();
                for item in archive.items.iter().filter(|it| it.selected) {
                    let (source, _) = item.value.as_ref().map_err(|s| *s)?;
                    let mut book = source.clone();
                    let mut index = 0;
                    while !names.insert(book.name.clone()) {
                        index += 1;
                        book.name = format!(
                            "{} · 恢复 {index}",
                            source.name.chars().take(48).collect::<String>().trim_end()
                        );
                    }
                    additions.push(book);
                }
                require(!additions.is_empty(), "请选择可恢复的账本。")?;
                let size =
                    Zeroizing::new(serde_json::to_vec(&(&books, &additions)).map_err(|_| STORAGE)?)
                        .len();
                require(
                    size + 1024 <= 32 * 1024 * 1024,
                    "合计超出 32 MiB 本机账本容量，请减少勾选。",
                )?;
                self.prepared = Some(additions);
            }
            if let Some(prepared) = &self.prepared {
                for book in prepared {
                    ui.label(format!(
                        "新增「{}」· {} 分类 · {} 标签 · {} 项预算",
                        book.name,
                        book.categories.len(),
                        book.tags.len(),
                        book.limits.len() + usize::from(book.budget.is_some())
                    ));
                }
                ui.checkbox(&mut archive.confirmed, "已核对差异，另存并切换到第一本。");
                if ui
                    .add_enabled(
                        archive.confirmed,
                        egui::Button::new(format!("确认恢复 {} 本", prepared.len())),
                    )
                    .clicked()
                {
                    archive.confirmed = false;
                    return Ok(self.prepared.take());
                }
            }
        }
        Ok(None)
    }
}
