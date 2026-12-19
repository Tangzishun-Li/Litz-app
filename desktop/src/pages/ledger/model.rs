use chrono::{
    DateTime, Datelike, Duration, Local, Months, NaiveDate, NaiveDateTime, Offset, TimeZone, Utc,
};
use chrono_tz::Tz;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

pub type Result<T> = std::result::Result<T, &'static str>;
pub const INVALID: &str = "服务返回的内容不完整，请核对 BeeCount Cloud 版本。";
pub const CHANGED: &str = "账期或流水已变化，请重新刷新。";
pub const OWNER: &str = "账本归属已变化或编号冲突，请重新选择账本。";
pub const DENIED: &str = "无法确认授权，请核对访问网关、令牌与账本权限。";
pub const LOCK: &str = "请先核对上一笔交易。";
pub const STORAGE: &str = "无法保存或核验本机加密资料，请检查磁盘空间和系统密钥。";
pub const NETWORK: &str = "连接失败，请检查网络、端点和服务证书。";
pub const WHEN: &str = "请填写唯一有效的时间，如 2026-04-17 09:30。";
pub const FORMAT: &str = "%Y-%m-%d %H:%M";
pub const MONTH: &str = "%Y-%m";
pub fn require(ok: bool, reason: &'static str) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(reason)
    }
}

// All local operations use ten-thousandths, including subtotals. Never add binary floats.
pub type Amount = i128;
pub fn scale(currency: &str) -> usize {
    match currency {
        "BIF" | "CLP" | "DJF" | "GNF" | "ISK" | "JPY" | "KMF" | "KRW" | "PYG" | "RWF" | "UGX"
        | "UYI" | "VND" | "VUV" | "XAF" | "XOF" | "XPF" => 0,
        "BHD" | "IQD" | "JOD" | "KWD" | "LYD" | "OMR" | "TND" => 3,
        "CLF" | "UYW" => 4,
        _ => 2,
    }
}
pub fn decimal(s: &str, precision: usize, digits: usize) -> Result<Amount> {
    let (whole, part) = match s.split_once('.') {
        Some((_, "")) => return Err(INVALID),
        Some(pair) => pair,
        None => (s, ""),
    };
    require(
        !whole.is_empty()
            && whole.len() <= digits
            && part.len() <= precision
            && whole
                .bytes()
                .chain(part.bytes())
                .all(|b| b.is_ascii_digit()),
        INVALID,
    )?;
    let v = whole.parse::<Amount>().map_err(|_| INVALID)?;
    Ok(v * 10000 + part.parse::<Amount>().unwrap_or(0) * 10_i128.pow(4 - part.len() as u32))
}
pub fn number(v: Amount, places: usize) -> String {
    let div = 10_i128.pow((4 - places) as u32);
    let units = (v.abs() + div / 2) / div;
    let sign = if v < 0 && units > 0 { "-" } else { "" };
    let base = 10_i128.pow(places as u32);
    if places == 0 {
        format!("{sign}{units}")
    } else {
        format!(
            "{}{}.{:0width$}",
            sign,
            units / base,
            units % base,
            width = places
        )
    }
}
pub fn money(v: Amount, currency: &str) -> String {
    let value = number(v, scale(currency));
    if currency == "CNY" {
        format!("¥{value}")
    } else {
        format!("{currency} {value}")
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Expense,
    Income,
    Transfer,
}
impl Kind {
    pub fn label(self) -> &'static str {
        match self {
            Self::Expense => "支出",
            Self::Income => "收入",
            Self::Transfer => "转账",
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Zone {
    Local,
    Service(Tz),
}
impl Zone {
    pub fn label(self) -> &'static str {
        match self {
            Self::Local => "系统时区",
            Self::Service(tz) => tz.name(),
        }
    }
    pub fn show(self, at: DateTime<Utc>) -> NaiveDateTime {
        match self {
            Self::Local => at.with_timezone(&Local).naive_local(),
            Self::Service(tz) => at.with_timezone(&tz).naive_local(),
        }
    }
    fn resolve(self, at: NaiveDateTime, boundary: bool) -> Option<DateTime<Utc>> {
        let possible = match self {
            Self::Local => Local.from_local_datetime(&at).map(|dt| dt.to_utc()),
            Self::Service(tz) => tz.from_local_datetime(&at).map(|dt| dt.to_utc()),
        };
        if boundary {
            possible.earliest()
        } else {
            possible.single()
        }
    }
    pub fn parse(self, s: &str) -> Result<DateTime<Utc>> {
        let at = NaiveDateTime::parse_from_str(s.trim(), FORMAT).map_err(|_| WHEN)?;
        require((2..=9997).contains(&at.year()), WHEN)?;
        self.resolve(at, false).ok_or(WHEN)
    }
    fn midnight(self, day: NaiveDate) -> Result<DateTime<Utc>> {
        // Midnight gaps exist. Resolve the first valid minute of each boundary independently.
        let midnight = day.and_hms_opt(0, 0, 0).ok_or(CHANGED)?;
        (0..=1440)
            .find_map(|minute| self.resolve(midnight + Duration::minutes(minute), true))
            .ok_or(CHANGED)
    }
}
pub fn period(zone: Zone, at: DateTime<Utc>, first: u32) -> NaiveDate {
    let date = zone.show(at).date();
    let month = date.with_day(1).unwrap();
    if date.day() < first {
        month - Months::new(1)
    } else {
        month
    }
}

#[derive(Clone, Copy)]
pub struct Window {
    pub month: NaiveDate,
    pub first: NaiveDate,
    pub limit: NaiveDate,
    pub from: DateTime<Utc>,
    pub until: DateTime<Utc>,
}
impl Window {
    pub fn new(month: NaiveDate, first: u32, zone: Zone) -> Result<Self> {
        require(
            (1..=28).contains(&first) && month.day() == 1 && (1..=9998).contains(&month.year()),
            CHANGED,
        )?;
        let first = month.with_day(first).ok_or(CHANGED)?;
        let limit = first + Months::new(1);
        Ok(Self {
            month,
            first,
            limit,
            from: zone.midnight(first)?,
            until: zone.midnight(limit)?,
        })
    }
    pub fn report(&self, zone: Tz) -> (DateTime<Utc>, DateTime<Utc>, i32) {
        // The monthly tool takes one offset, unlike list_transactions.
        let offset = self
            .from
            .with_timezone(&zone)
            .offset()
            .fix()
            .local_minus_utc()
            / 60;
        let convert = |day: NaiveDate| {
            day.and_hms_opt(0, 0, 0).unwrap().and_utc() - Duration::minutes(offset as i64)
        };
        (convert(self.first), convert(self.limit), offset)
    }
    pub fn contains(&self, at: DateTime<Utc>) -> bool {
        at >= self.from && at < self.until
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct Book {
    pub id: String,
    pub name: String,
    pub currency: String,
    pub first: u32,
    pub shared: bool,
    pub owner: String,
    pub named: bool,
}
#[derive(Clone, PartialEq, Eq)]
pub struct Choice {
    pub id: String,
    pub name: String,
    pub label: String,
}
#[derive(Clone, PartialEq, Eq)]
pub struct Context {
    pub book: Book,
    pub zone: Tz,
    pub readonly: Option<&'static str>,
    pub categories: Vec<(Kind, Choice)>,
    pub accounts: Vec<(String, Choice)>,
    pub tags: Vec<Choice>,
}
impl Context {
    pub fn valid_tag(&self, tag: &Choice) -> bool {
        let s = &tag.name;
        !s.contains(',')
            && s.trim() == s
            && self
                .tags
                .iter()
                .filter(|t| t.name.to_lowercase() == s.to_lowercase())
                .count()
                == 1
    }
    pub fn ensure_same(&self, fresh: &Self) -> Result<()> {
        require(self.book == fresh.book, OWNER)?;
        require(self == fresh, CHANGED)
    }
}
#[derive(Default)]
pub struct Catalog {
    pub books: Vec<Book>,
    pub conflicts: usize,
}

#[derive(Default, Clone)]
pub struct Filter {
    pub kind: Option<Kind>,
    pub rent: bool,
    pub text: String,
    pub low: String,
    pub high: String,
    pub account: String,
    pub category: String,
    pub tag: String,
    pub minute: Option<DateTime<Utc>>,
}
impl Filter {
    pub fn bounds(&self) -> Result<(Option<Amount>, Option<Amount>)> {
        let bound = |s: &str| {
            if s.trim().is_empty() {
                Ok(None)
            } else {
                decimal(s.trim(), 4, 10)
                    .map(Some)
                    .map_err(|_| "金额范围请填写最多四位小数的非负数。")
            }
        };
        let (lo, hi) = (bound(&self.low)?, bound(&self.high)?);
        require(
            !matches!((lo,hi),(Some(a),Some(b)) if a>b),
            "金额下限不能大于上限。",
        )?;
        Ok((lo, hi))
    }
    pub fn range(&self, w: Window) -> (DateTime<Utc>, DateTime<Utc>) {
        match self.minute {
            Some(at) => (at, at + Duration::minutes(1)),
            None => (w.from, w.until),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Row {
    pub id: String,
    pub kind: Kind,
    pub amount: Amount,
    pub currency: String,
    pub native: Option<Amount>,
    pub at: DateTime<Utc>,
    pub category: String,
    pub account: String,
    pub note: String,
    pub tags: Vec<String>,
    pub no_stats: bool,
    pub no_budget: bool,
}
impl Row {
    pub fn rent(&self) -> Option<String> {
        if self.kind == Kind::Transfer {
            return None;
        }
        let tags = self.tags.join("、");
        for (field, s) in [
            ("分类", &self.category),
            ("标签", &tags),
            ("备注", &self.note),
        ] {
            for phrase in ["房租", "租金", "租房", "房屋租赁", "铺租", "租赁费"] {
                if s.contains(phrase) {
                    return Some(format!("{field} · {phrase}"));
                }
            }
        }
        None
    }
    pub fn matches(&self, query: &str) -> bool {
        let q = query.trim().to_lowercase();
        q.is_empty()
            || [&self.note, &self.category, &self.account]
                .into_iter()
                .chain(&self.tags)
                .any(|s| s.to_lowercase().contains(&q))
    }
}
#[derive(Default, Clone)]
pub struct Page {
    pub rows: Vec<Row>,
    pub total: usize,
    pub revision: u64,
    pub cursor: Option<String>,
}
impl Page {
    pub fn merge(previous: Option<Self>, mut next: Self) -> Result<Self> {
        if let Some(mut last) = previous {
            require(
                last.cursor.is_some()
                    && last.cursor != next.cursor
                    && last.total == next.total
                    && last.revision == next.revision,
                CHANGED,
            )?;
            last.rows.append(&mut next.rows);
            next.rows = last.rows;
        }
        let n = next.rows.len();
        require(
            n <= next.total
                && (next.cursor.is_none() == (n == next.total))
                && next
                    .rows
                    .iter()
                    .map(|r| &r.id)
                    .collect::<BTreeSet<_>>()
                    .len()
                    == n,
            CHANGED,
        )?;
        Ok(next)
    }
}

#[derive(Default)]
pub struct Report {
    pub income: Amount,
    pub expense: Amount,
    pub balance: Amount,
    pub count: usize,
    pub series: Vec<(String, Amount, Amount)>,
    pub ranks: Vec<(String, Amount)>,
}
#[derive(Default)]
pub struct Profile {
    pub balances: Vec<Balance>,
    pub budgets: Vec<Budget>,
}
pub struct Balance {
    pub id: String,
    pub label: String,
    pub currency: String,
    pub amount: Amount,
    pub income: Amount,
    pub expense: Amount,
    pub hidden: bool,
}
pub struct Budget {
    pub name: String,
    pub period: String,
    pub amount: Amount,
    pub spent: Amount,
    pub enabled: bool,
}

#[derive(Clone)]
pub struct Draft {
    pub kind: Kind,
    pub amount: String,
    pub category: String,
    pub account: String,
    pub tag: String,
    pub note: String,
    pub at: String,
    pub no_stats: bool,
    pub no_budget: bool,
    pub editing: Option<String>,
}
impl Draft {
    pub fn new(zone: Zone) -> Self {
        Self {
            kind: Kind::Expense,
            amount: String::new(),
            category: String::new(),
            account: String::new(),
            tag: String::new(),
            note: String::new(),
            at: zone.show(Utc::now()).format(FORMAT).to_string(),
            no_stats: false,
            no_budget: false,
            editing: None,
        }
    }
    pub fn edit(row: &Row) -> Self {
        Self {
            kind: row.kind,
            amount: number(row.amount, scale(&row.currency)),
            category: row.category.clone(),
            account: row.account.clone(),
            tag: row.tags.first().cloned().unwrap_or_default(),
            note: row.note.clone(),
            at: Zone::Local.show(row.at).format(FORMAT).to_string(),
            no_stats: row.no_stats,
            no_budget: row.no_budget,
            editing: Some(row.id.clone()),
        }
    }
    pub fn preview(&self, ctx: Option<&Context>, key: String) -> Result<Row> {
        let (currency, zone) = ctx.map_or(("CNY", Zone::Local), |c| {
            (c.book.currency.as_str(), Zone::Service(c.zone))
        });
        let amount = decimal(self.amount.trim(), scale(currency), 10)
            .map_err(|_| "请检查金额和币种对应的小数位数。")?;
        require(
            amount > 0 && self.kind != Kind::Transfer,
            "金额必须大于零，限收入和支出。",
        )?;
        require(self.note.chars().count() <= 300, "备注最多 300 字。")?;
        let at = zone.parse(&self.at)?;
        let (category, account, tag) = if let Some(c) = ctx {
            require(c.readonly.is_none() && self.editing.is_none(), DENIED)?;
            let category = c
                .categories
                .iter()
                .find(|(k, choice)| *k == self.kind && choice.id == self.category)
                .ok_or("请选择相应类型的分类。")?
                .1
                .label
                .clone();
            let account = if self.account.is_empty() {
                String::new()
            } else {
                c.accounts
                    .iter()
                    .find(|(cur, a)| cur == currency && a.id == self.account)
                    .ok_or("账户币种不一致。")?
                    .1
                    .name
                    .clone()
            };
            let tag = if self.tag.is_empty() {
                String::new()
            } else {
                c.tags
                    .iter()
                    .find(|t| t.id == self.tag && c.valid_tag(t))
                    .ok_or("请选择可唯一识别的标签。")?
                    .name
                    .clone()
            };
            (category, account, tag)
        } else {
            require(!self.category.trim().is_empty(), "请填写分类。")?;
            require(
                [&self.category, &self.account, &self.tag]
                    .iter()
                    .all(|s| s.chars().count() <= 60),
                "分类、账户和标签各限 60 字。",
            )?;
            (
                self.category.trim().to_owned(),
                self.account.trim().to_owned(),
                self.tag.trim().to_owned(),
            )
        };
        Ok(Row {
            id: self.editing.clone().unwrap_or(key),
            kind: self.kind,
            amount,
            currency: currency.to_owned(),
            native: Some(amount),
            at,
            category,
            account,
            note: self.note.trim().to_owned(),
            tags: if tag.is_empty() { vec![] } else { vec![tag] },
            no_stats: self.no_stats,
            no_budget: self.no_budget,
        })
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct LocalBook {
    pub rows: Vec<Row>,
    pub first: u32,
    pub budget: Option<Amount>,
}
impl Default for LocalBook {
    fn default() -> Self {
        Self {
            rows: vec![],
            first: 1,
            budget: None,
        }
    }
}
impl LocalBook {
    pub fn save(&mut self, row: Row, editing: bool) -> Result<()> {
        let index = self.rows.iter().position(|r| r.id == row.id);
        match (editing, index) {
            (false, None) => self.rows.push(row),
            (true, Some(i)) => self.rows[i] = row,
            _ => return Err(CHANGED),
        }
        self.rows.sort_by_key(|r| std::cmp::Reverse(r.at));
        Ok(())
    }
    pub fn find(&self, w: Window, f: &Filter) -> Result<Page> {
        let (min, max) = f.bounds()?;
        let rows: Vec<_> = self
            .rows
            .iter()
            .filter(|r| {
                w.contains(r.at)
                    && f.kind.is_none_or(|k| k == r.kind)
                    && (f.account.is_empty() || f.account == r.account)
                    && (f.category.is_empty() || f.category == r.category)
                    && (f.tag.is_empty() || r.tags.contains(&f.tag))
                    && r.matches(&f.text)
                    && min.is_none_or(|m| m <= r.amount)
                    && max.is_none_or(|m| m >= r.amount)
            })
            .cloned()
            .collect();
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
        for day in w.first.iter_days().take_while(|day| *day < w.limit) {
            days.insert(day, (0, 0));
        }
        for row in self.rows.iter().filter(|r| w.contains(r.at) && !r.no_stats) {
            let bucket = days.entry(Zone::Local.show(row.at).date()).or_default();
            if row.kind == Kind::Expense {
                bucket.1 += row.amount;
                d.expense += row.amount;
                *cats.entry(row.category.clone()).or_default() += row.amount;
            } else if row.kind == Kind::Income {
                bucket.0 += row.amount;
                d.income += row.amount;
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
        d.ranks.truncate(10);
        d
    }
    pub fn profile(&self, w: Window) -> Profile {
        let mut out = Profile::default();
        let mut balances = BTreeMap::<_, (Amount, Amount)>::new();
        let mut spent = 0;
        for r in &self.rows {
            if !r.account.is_empty() {
                let b = balances.entry(r.account.clone()).or_default();
                if r.kind == Kind::Expense {
                    b.1 += r.amount;
                } else if r.kind == Kind::Income {
                    b.0 += r.amount;
                }
            }
            if w.contains(r.at) && r.kind == Kind::Expense && !r.no_budget {
                spent += r.amount;
            }
        }
        for (label, (income, expense)) in balances {
            out.balances.push(Balance {
                id: label.clone(),
                label,
                amount: income - expense,
                income,
                expense,
                currency: "CNY".to_owned(),
                hidden: false,
            });
        }
        if let Some(amount) = self.budget {
            out.budgets.push(Budget {
                name: "本期预算".into(),
                period: w.month.format(MONTH).to_string(),
                amount,
                spent,
                enabled: true,
            });
        }
        out
    }
}
