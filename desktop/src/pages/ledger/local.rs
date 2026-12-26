//! Plain local ledger domain. All amounts and rates are signed decimal fixed point.
//! A row freezes its base-currency value at posting. Asset valuations use today's rate.
use super::model::*;
use chrono::{DateTime, Datelike, Days, Local, Months, NaiveDate, Timelike, Utc};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

pub const DATE: &str = "%Y-%m-%d";
pub const MONEY_LIMIT: Amount = 100_000_000_000_000;
pub const COLORS: [&str; 8] = [
    "松绿",
    "海蓝",
    "杏橙",
    "紫藤",
    "砖红",
    "青碧",
    "靛青",
    "鼠尾草",
];
pub const ACCOUNT_KINDS: [&str; 14] = [
    "现金",
    "银行卡",
    "微信",
    "支付宝",
    "信用卡",
    "负债",
    "其他",
    "贷款",
    "投资",
    "应收款",
    "不动产",
    "车辆",
    "保险",
    "公积金/社保",
];
pub const HOME: [&str; 10] = [
    "近期收支",
    "资产总览",
    "预算进度",
    "最近流水",
    "分类排行",
    "每日收支",
    "周期提醒",
    "常用支出",
    "消费节奏",
    "记账打卡",
];
pub const CYCLES: [&str; 4] = ["每日", "每周", "每月", "每年"];

pub fn id() -> String {
    uuid::Uuid::new_v4().to_string()
}

pub fn valid_name(s: &str) -> bool {
    !s.is_empty() && s == s.trim() && s.chars().count() <= 64 && !s.chars().any(char::is_control)
}

pub fn currency_code(s: &str) -> bool {
    s.len() == 3 && s.bytes().all(|b| b.is_ascii_uppercase())
}

pub fn day(s: &str) -> Result<NaiveDate> {
    let d = NaiveDate::parse_from_str(s.trim(), DATE).map_err(|_| "日期请按 2026-04-17 填写。")?;
    require((2..=9997).contains(&d.year()), WHEN)?;
    Ok(d)
}

#[derive(Default, Clone, Serialize, Deserialize)]
pub struct Library {
    pub others: Vec<LocalBook>,
    /// Empty means follow the book selected at last close.
    pub pinned: String,
}

impl Library {
    pub fn validate(&self, active: &LocalBook) -> Result<()> {
        let mut names = BTreeSet::new();
        let mut ids = BTreeSet::new();
        for book in std::iter::once(active).chain(&self.others) {
            require(
                names.insert(&book.name) && ids.insert(&book.id),
                "账本名称或标识重复。",
            )?;
            book.validate()?;
        }
        require(
            self.pinned.is_empty() || ids.contains(&self.pinned),
            STORAGE,
        )
    }

    pub fn switch(&mut self, current: &mut LocalBook, id: &str) -> Result<()> {
        if current.id != id {
            let other = self.others.iter_mut().find(|b| b.id == id).ok_or(CHANGED)?;
            std::mem::swap(other, current);
        }
        Ok(())
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Account {
    pub name: String,
    pub icon: String,
    pub color: u8,
    pub kind: u8,
    pub currency: String,
    pub opening: Amount,
    #[serde(default)]
    pub hidden: bool,
    #[serde(default)]
    pub default_expense: bool,
    #[serde(default)]
    pub default_income: bool,
    #[serde(default)]
    pub bank: String,
    #[serde(default)]
    pub last_four: String,
    #[serde(default)]
    pub note: String,
    #[serde(default)]
    pub credit_limit: Amount,
    #[serde(default)]
    pub billing_day: u8,
    #[serde(default)]
    pub payment_due_day: u8,
}

impl Account {
    pub fn simple(name: String, currency: String) -> Self {
        let index = ACCOUNT_KINDS
            .iter()
            .position(|label| name.contains(*label))
            .unwrap_or(6);
        Self {
            icon: ACCOUNT_KINDS[index].chars().take(1).collect(),
            kind: index as u8,
            color: (index % COLORS.len()) as u8,
            name,
            currency,
            opening: 0,
            hidden: false,
            default_expense: false,
            default_income: false,
            bank: String::new(),
            last_four: String::new(),
            note: String::new(),
            credit_limit: 0,
            billing_day: 0,
            payment_due_day: 0,
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Category {
    pub kind: Kind,
    pub name: String,
    pub parent: String,
    pub icon: String,
    pub color: u8,
}

impl Category {
    pub fn label(&self) -> String {
        if self.parent.is_empty() {
            self.name.clone()
        } else {
            format!("{} / {}", self.parent, self.name)
        }
    }
}

fn templates() -> Vec<Category> {
    let mut cats = Vec::new();
    for (kind, list) in [
        (
            Kind::Expense,
            "餐饮 交通 购物 居住 娱乐 医疗 学习 家庭 通讯 订阅 设备 其他支出",
        ),
        (Kind::Income, "工资 奖金 兼职 理财 退款 其他收入"),
    ] {
        for (index, name) in list.split_whitespace().enumerate() {
            cats.push(Category {
                kind,
                name: name.into(),
                icon: name.chars().take(1).collect(),
                color: (index % COLORS.len()) as u8,
                parent: String::new(),
            });
        }
    }
    for (parent, children) in [("餐饮", "早餐 午餐 晚餐"), ("居住", "房租")] {
        let color = cats
            .iter()
            .find(|c| c.name == parent)
            .map_or(0, |c| c.color);
        for name in children.split_whitespace() {
            cats.push(Category {
                kind: Kind::Expense,
                name: name.into(),
                icon: name.chars().take(1).collect(),
                color,
                parent: parent.into(),
            });
        }
    }
    cats
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Label {
    pub name: String,
    pub color: u8,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Receipt {
    pub format: String,
    pub content: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub extra: Vec<Receipt>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Plan {
    pub id: String,
    pub template: Row,
    /// 0 daily, 1 weekly, 2 monthly, 3 yearly.
    pub cycle: u8,
    #[serde(default = "once")]
    pub interval: u32,
    pub anchor: NaiveDate,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub until: Option<NaiveDate>,
    pub clock: String,
    pub index: u32,
    pub enabled: bool,
}

fn once() -> u32 {
    1
}

impl Plan {
    pub fn next(&self) -> Option<NaiveDate> {
        self.scheduled_day()
            .filter(|day| self.until.is_none_or(|end| *day <= end))
    }

    pub fn scheduled_day(&self) -> Option<NaiveDate> {
        // Always advance from the anchor. A February clamp must not turn the 31st into the 28th.
        let offset = self.index.checked_mul(self.interval)?;
        let date = match self.cycle {
            0 => self.anchor.checked_add_days(Days::new(u64::from(offset))),
            1 => self
                .anchor
                .checked_add_days(Days::new(u64::from(offset) * 7)),
            2 => self.anchor.checked_add_months(Months::new(offset)),
            3 => self
                .anchor
                .checked_add_months(Months::new(offset.checked_mul(12)?)),
            _ => None,
        }?;
        ((2..=9997).contains(&date.year())).then_some(date)
    }

    pub(super) fn occurrence(&self) -> Result<DateTime<Utc>> {
        let date = self.next().ok_or(WHEN)?;
        let clock = chrono::NaiveTime::parse_from_str(&self.clock, "%H:%M").map_err(|_| WHEN)?;
        // On DST overlaps there is a single post, at the first occurrence. Skip a gap
        // by moving to the next valid wall minute, even in a skipped civil day.
        use chrono::TimeZone;
        (0..=1440)
            .find_map(|m| {
                Local
                    .from_local_datetime(&(date.and_time(clock) + chrono::Duration::minutes(m)))
                    .earliest()
                    .map(|v| v.to_utc())
            })
            .ok_or(WHEN)
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct LocalBook {
    // The three original fields must be present. Do not silently treat a broken book as empty.
    pub rows: Vec<Row>,
    pub first: u32,
    pub budget: Option<Amount>,
    #[serde(default = "id")]
    pub id: String,
    #[serde(default = "default_name")]
    pub name: String,
    #[serde(default)]
    pub cover: String,
    #[serde(default = "cny")]
    pub currency: String,
    #[serde(default)]
    pub private: bool,
    #[serde(default = "legacy_cards")]
    pub cards: Vec<u8>,
    #[serde(default)]
    pub summary_style: u8,
    #[serde(default)]
    pub accounts: Vec<Account>,
    #[serde(default = "templates")]
    pub categories: Vec<Category>,
    #[serde(default)]
    pub tags: Vec<Label>,
    #[serde(default)]
    pub rates: BTreeMap<String, Amount>,
    #[serde(default)]
    pub limits: BTreeMap<String, Amount>,
    #[serde(default)]
    pub plans: Vec<Plan>,
    /// Device-local only. The paused cursor points to the occurrence to review.
    #[serde(default, skip_serializing_if = "BTreeSet::is_empty")]
    pub plan_conflicts: BTreeSet<String>,
    #[serde(default)]
    pub receipts: BTreeMap<String, Receipt>,
    #[serde(default)]
    pub remind_at: Option<u8>,
    #[serde(default)]
    pub reminded: Option<NaiveDate>,
    #[serde(default)]
    pub card_lead: Option<u8>,
    #[serde(default)]
    pub card_notified_on: Option<NaiveDate>,
}

pub fn next_card_date(today: NaiveDate, day: u8) -> Option<NaiveDate> {
    if !(1..=31).contains(&day) {
        return None;
    }
    let first = today.with_day(1)?;
    (0..2)
        .filter_map(|i| {
            let month = first.checked_add_months(Months::new(i))?;
            month
                .with_day(day.into())
                .or_else(|| month.checked_add_months(Months::new(1))?.pred_opt())
        })
        .find(|d| *d >= today)
}

fn default_name() -> String {
    "本机账本".into()
}
// Missing cards on old books mean the original seven panels in their old order.
pub(super) fn legacy_cards() -> Vec<u8> {
    (0..7).collect()
}

fn default_cards() -> Vec<u8> {
    vec![0, 1, 2, 7, 8, 9, 3, 4, 5, 6]
}
fn cny() -> String {
    "CNY".into()
}

impl Default for LocalBook {
    fn default() -> Self {
        Self {
            rows: Vec::new(),
            first: 1,
            budget: None,
            id: id(),
            name: default_name(),
            cover: "本".into(),
            currency: cny(),
            private: false,
            cards: default_cards(),
            summary_style: 1,
            accounts: Vec::new(),
            categories: templates(),
            tags: Vec::new(),
            rates: BTreeMap::new(),
            limits: BTreeMap::new(),
            plans: Vec::new(),
            plan_conflicts: BTreeSet::new(),
            receipts: BTreeMap::new(),
            remind_at: None,
            reminded: None,
            card_lead: None,
            card_notified_on: None,
        }
    }
}

/// Preserve the precision of imported rows even when their currency usually uses fewer digits.
pub fn places(value: Amount, currency: &str) -> usize {
    let mut n = scale(currency);
    while n < 4 && value % 10_i128.pow((4 - n) as u32) != 0 {
        n += 1;
    }
    n
}

pub fn exact_money(value: Amount, currency: &str) -> String {
    let digits = places(value, currency);
    if digits == scale(currency) {
        return money(value, currency);
    }
    let text = number(value, digits);
    if currency == "CNY" {
        format!("¥{text}")
    } else {
        format!("{currency} {text}")
    }
}

impl Row {
    pub fn places(&self) -> usize {
        places(self.amount, &self.currency)
    }

    pub fn received(&self) -> Amount {
        self.to_amount.unwrap_or(self.amount)
    }

    pub fn received_currency(&self) -> &str {
        if self.to_currency.is_empty() {
            &self.currency
        } else {
            &self.to_currency
        }
    }

    pub fn received_places(&self) -> usize {
        places(self.received(), self.received_currency())
    }

    pub fn category_label(&self) -> &str {
        if self.kind == Kind::Transfer {
            "转账"
        } else if self.category.is_empty() {
            "未分类"
        } else {
            &self.category
        }
    }

    pub fn amount_label(&self) -> String {
        let outgoing = exact_money(self.amount, &self.currency);
        if self.kind == Kind::Transfer && self.received_currency() != self.currency {
            format!(
                "{} → {}",
                outgoing,
                exact_money(self.received(), self.received_currency())
            )
        } else {
            outgoing
        }
    }

    fn account_legs(&self) -> [(&str, &str); 2] {
        [
            (&self.account, &self.currency),
            (&self.to_account, self.received_currency()),
        ]
    }

    pub fn base(&self, currency: &str) -> Amount {
        if self.currency == currency {
            self.amount
        } else {
            // Validated local books never lack this field. A cloud row can lack it.
            self.native.unwrap_or_default()
        }
    }

    pub fn account_label(&self) -> String {
        if self.to_account.is_empty() {
            self.account.clone()
        } else {
            format!("{} → {}", self.account, self.to_account)
        }
    }

    pub fn uses(&self, name: &str) -> bool {
        !name.is_empty() && (self.account == name || self.to_account == name)
    }
}

#[derive(Default)]
pub(super) struct Due {
    pub posted: usize,
    pub matched: usize,
    pub paused: usize,
}

// Both devices post by the scheduled civil day, never by UTC day or a local
// counter. A backup may rebuild its cursor and still describe the same day.
fn occurrence_id(plan: &str, day: NaiveDate) -> String {
    format!("auto-{plan}-{day}")
}

// Read old desktop serial numbers without rewriting them. Only the recorded
// day identifies their occurrence after a backup has discarded the old index.
fn legacy_occurrence(row: &Row) -> Option<String> {
    let (plan, serial) = row.id.strip_prefix("plan-")?.rsplit_once('-')?;
    serial.parse::<u32>().ok()?;
    Some(occurrence_id(plan, Zone::Local.show(row.at).date()))
}

fn same_occurrence(saved: &Row, expected: &Row, base: &str) -> bool {
    let civil = |r: &Row| Zone::Local.show(r.at).with_nanosecond(0);
    civil(saved) == civil(expected)
        && saved.kind == expected.kind
        && saved.amount == expected.amount
        && saved.currency == expected.currency
        && saved.base(base) == expected.base(base)
        && saved.account == expected.account
        && saved.to_account == expected.to_account
        && saved.received() == expected.received()
        && saved.received_currency() == expected.received_currency()
        && (saved.kind == Kind::Transfer || saved.category == expected.category)
        && saved.note == expected.note
        && saved.tags == expected.tags
        && saved.no_stats == expected.no_stats
        && saved.no_budget == expected.no_budget
}

impl LocalBook {
    pub fn convert(&self, amount: Amount, currency: &str) -> Result<Amount> {
        if self.currency == currency {
            return Ok(amount);
        }
        let rate = self
            .rates
            .get(currency)
            .copied()
            .filter(|rate| (1..MONEY_LIMIT).contains(rate))
            .ok_or("请在资产中设置该币种对本位币的汇率。")?;
        let value = amount.checked_mul(rate).ok_or("折算金额过大。")?;
        let rounded = value
            .checked_add(5_000 * value.signum())
            .ok_or("折算金额过大。")?;
        Ok(rounded / 10_000)
    }

    pub fn account(&self, name: &str) -> Option<&Account> {
        self.accounts.iter().find(|item| item.name == name)
    }

    pub fn category(&self, kind: Kind, name: &str) -> Option<&Category> {
        self.categories
            .iter()
            .find(|item| item.kind == kind && item.name == name)
    }

    pub fn references(&self) -> impl Iterator<Item = &Row> {
        self.rows
            .iter()
            .chain(self.plans.iter().map(|p| &p.template))
    }

    pub(super) fn validate_row(&self, row: &Row) -> Result<()> {
        self.check_transaction(row, |name, currency| {
            self.account(name).is_none_or(|a| a.currency == currency)
        })
    }

    fn check_transaction(&self, row: &Row, currency_ok: impl Fn(&str, &str) -> bool) -> Result<()> {
        require(
            !row.id.is_empty() && row.id.len() <= 200,
            "流水标识不完整。",
        )?;
        require((2..=9997).contains(&Zone::Local.show(row.at).year()), WHEN)?;
        require((1..MONEY_LIMIT).contains(&row.amount), "流水金额超出范围。")?;
        if row.currency != self.currency {
            require(
                self.rates.contains_key(&row.currency)
                    && row
                        .native
                        .is_some_and(|n| (1..=MONEY_LIMIT * MONEY_LIMIT / 10_000).contains(&n)),
                "外币交易需要有效的汇率和折算金额。",
            )?;
        } else {
            require(
                row.native.is_none_or(|n| n == row.amount),
                "本位币金额与原币金额不符。",
            )?;
        }
        if row.kind == Kind::Transfer {
            require(
                !row.account.is_empty()
                    && !row.to_account.is_empty()
                    && row.account != row.to_account
                    && row.no_budget
                    && row.no_stats,
                "转账需要两个不同账户，且不计入收支统计和预算。",
            )?;
            let target = row.received_currency();
            if target == row.currency {
                require(
                    row.received() == row.amount,
                    "同币种转账的转入、转出金额应一致。",
                )?;
            } else {
                require(
                    target == self.currency || self.rates.contains_key(target),
                    "请先在资产页设置转入币种汇率。",
                )?;
                require(
                    row.to_amount.is_some_and(|n| (1..MONEY_LIMIT).contains(&n)),
                    "请核对实际到账金额。",
                )?;
            }
        } else {
            require(
                (row.category.is_empty() || valid_name(&row.category))
                    && row.to_account.is_empty()
                    && row.to_currency.is_empty()
                    && row.to_amount.is_none(),
                "请核对分类和转入账户。",
            )?;
        }
        for (name, currency) in row
            .account_legs()
            .into_iter()
            .filter(|(name, _)| !name.is_empty())
        {
            require(
                valid_name(name) && currency_ok(name, currency),
                "账户币种与交易不一致，请核对账户。",
            )?;
        }
        require(
            row.tags.len() <= 32
                && row.tags.iter().all(|s| valid_name(s))
                && row.tags.iter().collect::<BTreeSet<_>>().len() == row.tags.len(),
            "单笔最多 32 个互不重复的有效标签。",
        )
    }

    pub fn validate(&self) -> Result<()> {
        let valid_value = |v: &Amount| (1..MONEY_LIMIT).contains(v);
        let valid_color = |v: u8| usize::from(v) < COLORS.len();
        require(
            valid_name(&self.name)
                && !self.id.is_empty()
                && self.id.len() <= 200
                && currency_code(&self.currency)
                && (1..=28).contains(&self.first)
                && self.remind_at.is_none_or(|h| h <= 23)
                && self.card_lead.is_none_or(|n| n <= 14)
                && self.cards.iter().all(|i| usize::from(*i) < HOME.len())
                && self.cards.iter().collect::<BTreeSet<_>>().len() == self.cards.len()
                && self.budget.as_ref().is_none_or(valid_value),
            "请核对账本名称、币种和账期设置。",
        )?;
        for (code, rate) in &self.rates {
            require(
                currency_code(code) && code != &self.currency && valid_value(rate),
                "汇率资料无效。",
            )?;
        }
        require(self.summary_style <= 2, "概览样式无效。")?;
        let mut accounts = BTreeMap::new();
        require(
            self.accounts.iter().filter(|a| a.default_expense).count() <= 1
                && self.accounts.iter().filter(|a| a.default_income).count() <= 1,
            "同一类型只可有一个默认账户。",
        )?;
        for account in &self.accounts {
            require(
                (!account.hidden || (!account.default_expense && !account.default_income))
                    && (account.bank.is_empty() || valid_name(&account.bank))
                    && (account.last_four.is_empty()
                        || (account.last_four.len() == 4
                            && account.last_four.bytes().all(|c| c.is_ascii_digit())))
                    && account.note.chars().count() <= 240
                    && !account.note.chars().any(|c| c.is_control() && c != '\n')
                    && (0..MONEY_LIMIT).contains(&account.credit_limit)
                    && account.billing_day <= 31
                    && account.payment_due_day <= 31,
                "请检查账户资料、卡号后四位或账单日期。",
            )?;
            require(
                valid_name(&account.name)
                    && accounts
                        .insert(account.name.as_str(), account.currency.as_str())
                        .is_none()
                    && (account.currency == self.currency
                        || self.rates.contains_key(&account.currency))
                    && account.opening > -MONEY_LIMIT
                    && account.opening < MONEY_LIMIT
                    && valid_color(account.color)
                    && usize::from(account.kind) < ACCOUNT_KINDS.len(),
                "账户资料、币种或余额无效。",
            )?;
        }
        let roots: BTreeSet<_> = self
            .categories
            .iter()
            .filter(|cat| cat.parent.is_empty())
            .map(|cat| (cat.kind.label(), cat.name.as_str()))
            .collect();
        let mut cats = BTreeSet::new();
        for cat in &self.categories {
            require(
                valid_name(&cat.name)
                    && cat.kind != Kind::Transfer
                    && valid_color(cat.color)
                    && cats.insert((cat.kind.label(), &cat.name))
                    && (cat.parent.is_empty()
                        || (cat.name != cat.parent
                            && roots.contains(&(cat.kind.label(), cat.parent.as_str())))),
                "分类重复或父级无效。每个分类最多两级。",
            )?;
        }
        let mut tags = BTreeSet::new();
        for tag in &self.tags {
            require(
                valid_name(&tag.name) && tags.insert(&tag.name) && valid_color(tag.color),
                "标签重复或无效。",
            )?;
        }
        for (name, cap) in &self.limits {
            require(
                valid_value(cap) && self.category(Kind::Expense, name).is_some(),
                "分类预算没有有效归属。",
            )?;
        }
        let mut ids = BTreeSet::new();
        for row in &self.rows {
            require(ids.insert(row.id.as_str()), "流水编号重复。")?;
            self.check_transaction(row, |name, currency| {
                accounts.get(name).is_none_or(|c| *c == currency)
            })?;
        }
        for (key, attachment) in &self.receipts {
            require(
                ids.contains(key.as_str())
                    && attachment.extra.len() <= 8
                    && attachment.extra.iter().all(|pic| pic.extra.is_empty())
                    && attachment.images().all(|pic| {
                        matches!(pic.format.as_str(), "png" | "jpg" | "webp")
                            && (4..=6 * 1024 * 1024).contains(&pic.content.len())
                    }),
                "小票资料无效。",
            )?;
        }
        let mut plans = BTreeSet::new();
        for plan in &self.plans {
            require(
                !plan.id.is_empty()
                    && plan.id.len() <= 100
                    && plans.insert(&plan.id)
                    && plan.cycle < 4
                    && (1..=365).contains(&plan.interval)
                    && (2..=9997).contains(&plan.anchor.year())
                    && plan
                        .until
                        .is_none_or(|d| d >= plan.anchor && d.year() <= 9997),
                "周期计划无效。",
            )?;
            self.validate_row(&plan.template)?;
            if plan.enabled {
                require(
                    !self
                        .accounts
                        .iter()
                        .any(|a| a.hidden && plan.template.uses(&a.name)),
                    "请先恢复该计划使用的隐藏账户。",
                )?;
                plan.occurrence()?;
            }
        }
        Ok(())
    }

    /// Adopt free-form v1 labels and imported labels without changing any original row.
    pub fn adopt_labels(&mut self) -> Result<()> {
        let mut accounts: BTreeMap<String, String> = self
            .accounts
            .iter()
            .map(|a| (a.name.clone(), a.currency.clone()))
            .collect();
        let mut cats: BTreeSet<_> = self
            .categories
            .iter()
            .map(|c| (c.kind.label(), c.name.clone()))
            .collect();
        let mut tags: BTreeSet<_> = self.tags.iter().map(|t| t.name.clone()).collect();
        let mut add_accounts = Vec::new();
        let mut add_categories = Vec::new();
        let mut add_tags = Vec::new();
        for row in self.references() {
            for (name, currency) in row
                .account_legs()
                .into_iter()
                .filter(|(name, _)| !name.is_empty())
            {
                if let Some(code) = accounts.get(name) {
                    require(code == currency, "同一账户不能混用币种。")?;
                } else {
                    accounts.insert(name.to_owned(), currency.to_owned());
                    add_accounts.push(Account::simple(name.to_owned(), currency.to_owned()));
                }
            }
            if row.kind != Kind::Transfer
                && !row.category.is_empty()
                && cats.insert((row.kind.label(), row.category.clone()))
            {
                add_categories.push(Category {
                    kind: row.kind,
                    name: row.category.clone(),
                    icon: row.category.chars().take(1).collect(),
                    color: (cats.len() % COLORS.len()) as u8,
                    parent: String::new(),
                });
            }
            for name in &row.tags {
                if tags.insert(name.clone()) {
                    add_tags.push(Label {
                        name: name.clone(),
                        color: (tags.len() % COLORS.len()) as u8,
                    });
                }
            }
        }
        self.accounts.extend(add_accounts);
        self.categories.extend(add_categories);
        self.tags.extend(add_tags);
        self.rows.sort_by_key(|r| std::cmp::Reverse(r.at));
        Ok(())
    }

    pub fn save(&mut self, mut row: Row, editing: bool) -> Result<()> {
        if row.currency == self.currency {
            row.native = Some(row.amount);
        }
        self.validate_row(&row)?;
        let index = self.rows.iter().position(|r| r.id == row.id);
        match (editing, index) {
            (false, None) => self.rows.push(row),
            (true, Some(i)) => self.rows[i] = row,
            _ => return Err(CHANGED),
        }
        self.adopt_labels()
    }

    /// Work on a clone so a failed batch cannot leak partially adopted labels.
    pub fn accept(&mut self, rows: Vec<Row>) -> Result<()> {
        let mut candidate = self.clone();
        candidate.rows.extend(rows);
        candidate.adopt_labels()?;
        candidate.validate()?;
        *self = candidate;
        Ok(())
    }

    /// Advance the cursor and append the occurrence together in the same sealed snapshot.
    /// A deleted occurrence stays deleted. A paused plan never queues new writes.
    pub(super) fn due(&mut self, now: DateTime<Utc>, mut allowance: usize) -> Result<Due> {
        let mut result = Due::default();
        let today = Zone::Local.show(now).date();
        if !self
            .plans
            .iter()
            .any(|p| p.enabled && p.next().is_some_and(|day| day <= today))
        {
            return Ok(result);
        }
        let mut existing = BTreeMap::<String, Vec<&Row>>::new();
        let mut imports = BTreeMap::<String, Vec<&Row>>::new();
        for row in &self.rows {
            if row.id.starts_with("auto-") {
                existing.entry(row.id.clone()).or_default().push(row);
            } else if let Some(id) = legacy_occurrence(row) {
                existing.entry(id).or_default().push(row);
            } else if row.id.starts_with("I-") {
                if let Some(key) = super::exchange::source_keys(&row.id).next() {
                    imports.entry(key).or_default().push(row);
                }
            }
        }
        let mut new_rows = Vec::new();
        let mut updates = Vec::new();
        for (i, plan) in self.plans.iter().enumerate() {
            let mut next = plan.clone();
            let mut conflict = false;
            while next.enabled && allowance > 0 {
                let at = next.occurrence()?;
                if at > now {
                    break;
                }
                let mut row = next.template.clone();
                row.id = occurrence_id(&next.id, next.next().ok_or(WHEN)?);
                row.at = at;
                row.native = Some(self.convert(row.amount, &row.currency)?);
                self.validate_row(&row)?;
                // CSV round trips wrap the original id in a source key. An
                // ambiguous match must never choose or overwrite one copy.
                let imported = if imports.is_empty() {
                    None
                } else {
                    super::exchange::source_keys(&row.id)
                        .next()
                        .and_then(|key| imports.get(&key))
                };
                let mut found = existing.get(&row.id).into_iter().chain(imported).flatten();
                if let Some(saved) = found.next() {
                    if found.next().is_some() || !same_occurrence(saved, &row, &self.currency) {
                        next.enabled = false;
                        conflict = true;
                        result.paused += 1;
                        break;
                    }
                    result.matched += 1;
                } else {
                    new_rows.push(row);
                    result.posted += 1;
                }
                next.index = next.index.checked_add(1).ok_or(WHEN)?;
                next.enabled = next.next().is_some();
                allowance -= 1;
            }
            if conflict || next.index != plan.index {
                updates.push((i, next.index, next.enabled, conflict));
            }
        }
        for (i, index, enabled, conflict) in updates {
            let plan = &mut self.plans[i];
            plan.index = index;
            plan.enabled = enabled;
            if conflict {
                self.plan_conflicts.insert(plan.id.clone());
            }
        }
        if !new_rows.is_empty() {
            self.rows.extend(new_rows);
            self.rows.sort_by_key(|r| std::cmp::Reverse(r.at));
        }
        Ok(result)
    }

    pub fn card_reminder(&mut self, now: DateTime<Utc>) -> bool {
        let Some(lead) = self.card_lead else {
            return false;
        };
        let local = Zone::Local.show(now);
        let today = local.date();
        if self.private || local.hour() < 9 || self.card_notified_on == Some(today) {
            return false;
        }
        let due: Vec<_> = self
            .accounts
            .iter()
            .enumerate()
            .filter_map(|(i, a)| {
                if a.kind != 4 || a.hidden {
                    return None;
                }
                let date = next_card_date(today, a.payment_due_day)?;
                ((date - today).num_days() <= i64::from(lead)).then_some(i)
            })
            .collect();
        if due.is_empty() {
            return false;
        }
        let balances = self.balances(Some(today));
        if due
            .into_iter()
            .any(|i| balances.get(i).is_some_and(|b| b.amount < 0))
        {
            self.card_notified_on = Some(today);
            return true;
        }
        false
    }

    pub fn reminder(&mut self, now: DateTime<Utc>) -> bool {
        let local = Zone::Local.show(now);
        let day = local.date();
        if self
            .remind_at
            .is_some_and(|hour| local.hour() >= u32::from(hour))
            && self.reminded != Some(day)
            && !self
                .rows
                .iter()
                .any(|r| Zone::Local.show(r.at).date() == day)
        {
            self.reminded = Some(day);
            true
        } else {
            false
        }
    }

    pub fn find(&self, w: Window, f: &Filter) -> Result<Page> {
        let (min, max) = f.bounds()?;
        let parse = |s: &str| {
            if s.trim().is_empty() {
                Ok(None)
            } else {
                day(s).map(Some)
            }
        };
        let from = parse(&f.date_from)?;
        let until = parse(&f.date_to)?;
        require(
            !matches!((from, until), (Some(l), Some(r)) if l > r),
            "起始日期不能晚于结束日期。",
        )?;
        let dates = |r: &Row| {
            if from.is_none() && until.is_none() {
                f.all_dates || w.contains(r.at)
            } else {
                let date = Zone::Local.show(r.at).date();
                from.is_none_or(|d| date >= d) && until.is_none_or(|d| date <= d)
            }
        };
        let mut rows: Vec<_> = self
            .rows
            .iter()
            .filter(|r| {
                dates(r)
                    && f.kind.is_none_or(|k| k == r.kind)
                    && f.extra.matches(self, r, f, min, max)
            })
            .cloned()
            .collect();
        match f.sort {
            1 => rows.sort_by_key(|r| r.at),
            2 => rows.sort_by_key(|r| std::cmp::Reverse(r.base(&self.currency))),
            3 => rows.sort_by_key(|r| r.base(&self.currency)),
            _ => rows.sort_by_key(|r| std::cmp::Reverse(r.at)),
        }
        Ok(Page {
            total: rows.len(),
            rows,
            ..Default::default()
        })
    }

    pub fn report(&self, w: Window) -> Report {
        let mut d = Report::default();
        let mut cats = BTreeMap::<_, Amount>::new();
        let mut days = BTreeMap::<_, (Amount, Amount)>::new();
        for date in w.first.iter_days().take_while(|date| *date < w.limit) {
            days.insert(date, (0, 0));
        }
        for r in self
            .rows
            .iter()
            .filter(|r| w.contains(r.at) && !r.no_stats && r.kind != Kind::Transfer)
        {
            let bucket = days.entry(Zone::Local.show(r.at).date()).or_default();
            let amount = r.base(&self.currency);
            if r.kind == Kind::Expense {
                bucket.1 += amount;
                d.expense += amount;
                *cats.entry(r.category.clone()).or_default() += amount;
            } else {
                bucket.0 += amount;
                d.income += amount;
            }
            d.count += 1;
        }
        d.balance = d.income - d.expense;
        d.series = days
            .into_iter()
            .map(|(day, (i, e))| (day.to_string(), i, e))
            .collect();
        d.ranks = cats.into_iter().collect();
        d.ranks
            .sort_by_key(|(_, amount)| std::cmp::Reverse(*amount));
        d
    }

    pub fn balances(&self, until: Option<NaiveDate>) -> Vec<Balance> {
        let mut balances: BTreeMap<&str, (Amount, Amount, Amount)> = BTreeMap::new();
        for a in &self.accounts {
            balances.insert(a.name.as_str(), (a.opening, 0, 0));
        }
        for r in self
            .rows
            .iter()
            .filter(|r| until.is_none_or(|d| Zone::Local.show(r.at).date() <= d))
        {
            if !r.account.is_empty() {
                let entry = balances.entry(&r.account).or_default();
                if r.kind == Kind::Income {
                    entry.0 += r.amount;
                    entry.1 += r.amount;
                } else {
                    entry.0 -= r.amount;
                    if r.kind == Kind::Expense {
                        entry.2 += r.amount;
                    }
                }
            }
            if r.kind == Kind::Transfer {
                balances.entry(&r.to_account).or_default().0 += r.received();
            }
        }
        self.accounts
            .iter()
            .filter_map(|a| {
                let (amount, income, expense) = balances.get(a.name.as_str()).copied()?;
                Some(Balance {
                    id: a.name.clone(),
                    label: a.name.clone(),
                    currency: a.currency.clone(),
                    amount,
                    income,
                    expense,
                    hidden: false,
                })
            })
            .collect()
    }

    pub fn totals(&self, balances: &[Balance]) -> Result<(Amount, Amount)> {
        let (mut positive, mut owed) = (0, 0);
        for item in balances {
            let n = self.convert(item.amount, &item.currency)?;
            if n > 0 {
                positive += n;
            } else {
                owed -= n;
            }
        }
        Ok((positive, owed))
    }

    pub fn profile(&self, w: Window) -> Profile {
        let mut out = Profile {
            balances: self.balances(Some(Zone::Local.show(Utc::now()).date())),
            budgets: Vec::new(),
        };
        let mut spent = 0;
        let mut category_spent = BTreeMap::<&str, Amount>::new();
        let parents: BTreeMap<_, _> = self
            .categories
            .iter()
            .filter(|c| c.kind == Kind::Expense && !c.parent.is_empty())
            .map(|c| (c.name.as_str(), c.parent.as_str()))
            .collect();
        for r in self
            .rows
            .iter()
            .filter(|r| w.contains(r.at) && r.kind == Kind::Expense && !r.no_budget)
        {
            let n = r.base(&self.currency);
            spent += n;
            *category_spent.entry(&r.category).or_default() += n;
            if let Some(&parent) = parents.get(r.category.as_str()) {
                *category_spent.entry(parent).or_default() += n;
            }
        }
        let mut budget = |name: &str, amount: Amount, used: Amount| {
            out.budgets.push(Budget {
                name: name.to_string(),
                period: w.month.format(MONTH).to_string(),
                amount,
                spent: used,
                enabled: true,
            });
        };
        if let Some(cap) = self.budget {
            budget("本期预算", cap, spent);
        }
        for (name, cap) in &self.limits {
            budget(
                name,
                *cap,
                category_spent
                    .get(name.as_str())
                    .copied()
                    .unwrap_or_default(),
            );
        }
        out
    }
}
