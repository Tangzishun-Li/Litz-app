use super::super::{local, model::*};
use chrono::{Datelike, Local, NaiveDate, NaiveDateTime, TimeZone};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashSet};

pub const FIELDS: [&str; 19] = [
    "交易时间",
    "收支",
    "金额",
    "币种",
    "分类",
    "账户",
    "转入账户",
    "标签",
    "备注",
    "不计入统计",
    "不计入预算",
    "交易单号",
    "本位币金额",
    "转入金额",
    "本位币",
    "转入币种",
    "交易状态",
    "交易对方",
    "商品",
];
const ALIAS: [&str; 19] = [
    "时间|日期|账单时间|交易日期|创建时间|date|happened_at",
    "收/支|收入/支出|类型|方向|type|tx_type",
    "金额(元)|交易金额|amount",
    "currency",
    "交易分类|交易类型|category",
    "支付方式|收/付款方式|付款方式|转出账户|account",
    "to_account",
    "tags",
    "说明|note",
    "exclude_from_stats",
    "exclude_from_budget",
    "交易订单号|订单号|流水号|id",
    "base_amount",
    "to_amount",
    "base_currency",
    "to_currency",
    "当前状态|状态",
    "对方",
    "商品说明|商品名称",
];
pub const MAX: usize = 16 * 1024 * 1024;
const BAD: &str = "请核对表头，时间、收支和金额为必填，字段不能重复。";

pub struct Table {
    pub header: Vec<String>,
    pub rows: Vec<Vec<String>>,
    pub columns: Vec<Option<usize>>,
    offset: usize,
}
pub struct Batch {
    pub rows: Vec<Row>,
    pub ignored: usize,
    pub skipped: usize,
    pub count: usize,
    pub errors: Vec<(usize, &'static str)>,
}
fn mapping(header: &[String]) -> Vec<Option<usize>> {
    let keys = header
        .iter()
        .map(|s| {
            s.trim()
                .replace('（', "(")
                .replace('）', ")")
                .replace(' ', "")
                .to_lowercase()
        })
        .collect::<Vec<_>>();
    FIELDS
        .iter()
        .enumerate()
        .map(|(i, &key)| {
            std::iter::once(key)
                .chain(ALIAS[i].split('|'))
                .find_map(|alias| keys.iter().position(|k| k == alias))
        })
        .collect()
}

fn quote(s: &str) -> String {
    let prefix = if s.trim_start().starts_with(['=', '+', '-', '@', '\'']) {
        "'"
    } else {
        ""
    };
    format!("\"{prefix}{}\"", s.replace('"', "\"\""))
}
pub fn csv(book: &LocalBook) -> Result<Vec<u8>> {
    let mut data = format!("\u{feff}{}\r\n", FIELDS[..16].join(","));
    for row in &book.rows {
        let transfer = row.kind == Kind::Transfer;
        let amount = number(row.amount, 4);
        let fields = [
            Zone::Local
                .show(row.at)
                .format("%Y-%m-%d %H:%M:%S")
                .to_string(),
            row.kind.label().into(),
            amount,
            row.currency.clone(),
            row.category.clone(),
            row.account.clone(),
            row.to_account.clone(),
            row.tags
                .iter()
                .map(|s| s.replace('%', "%25").replace('|', "%7C"))
                .collect::<Vec<_>>()
                .join("|"),
            row.note.clone(),
            u8::from(row.no_stats).to_string(),
            u8::from(row.no_budget).to_string(),
            row.id.clone(),
            number(row.base(&book.currency), 4),
            if transfer {
                number(row.received(), 4)
            } else {
                String::new()
            },
            book.currency.clone(),
            if transfer {
                row.received_currency().to_owned()
            } else {
                String::new()
            },
        ];
        data.push_str(
            &fields
                .iter()
                .map(|s| quote(s))
                .collect::<Vec<_>>()
                .join(","),
        );
        data.push_str("\r\n");
        require(data.len() <= MAX, "文件超过 16 MiB，请改用完整备份。")?;
    }
    Ok(data.into_bytes())
}

fn date(s: &str) -> Result<chrono::DateTime<chrono::Utc>> {
    let text = s.replace('/', "-").replace('T', " ");
    let value = if let Ok(serial) = text.parse::<f64>() {
        require((1000.0..=99999.0).contains(&serial), WHEN)?;
        NaiveDate::from_ymd_opt(1899, 12, 30)
            .ok_or(WHEN)?
            .and_hms_opt(0, 0, 0)
            .ok_or(WHEN)?
            + chrono::Duration::seconds((serial * 86400.).round() as i64)
    } else {
        let s = text.split('.').next().ok_or(WHEN)?.trim();
        NaiveDateTime::parse_from_str(s, "%Y-%m-%d %H:%M:%S")
            .or_else(|_| NaiveDateTime::parse_from_str(s, FORMAT))
            .or_else(|_| {
                NaiveDate::parse_from_str(s, "%Y-%m-%d").map(|d| d.and_time(chrono::NaiveTime::MIN))
            })
            .map_err(|_| WHEN)?
    };
    require((1900..=2200).contains(&value.year()), WHEN)?;
    Ok(Local
        .from_local_datetime(&value)
        .single()
        .ok_or(WHEN)?
        .to_utc())
}
fn flag(s: &str) -> Result<bool> {
    match s.to_ascii_lowercase().as_str() {
        "" | "0" | "false" | "否" => Ok(false),
        "1" | "true" | "是" => Ok(true),
        _ => Err("排除标记无效"),
    }
}
fn sum(s: &str) -> Result<Amount> {
    let s = s.strip_prefix(['¥', '￥']).unwrap_or(s).trim();
    if s.contains(',') {
        let (int, frac) = s.split_once('.').unwrap_or((s, ""));
        let mut groups = int.split(',');
        require(
            (1..=3).contains(&groups.next().unwrap_or_default().len())
                && groups.all(|part| part.len() == 3)
                && !frac.contains(','),
            "金额千分位有歧义",
        )?;
    }
    let t = s.replace(',', "");
    let v = decimal(t.trim(), 4, 10).map_err(|_| "金额无效")?;
    require(v > 0, "金额须大于零")?;
    Ok(v)
}
fn digest(s: impl AsRef<[u8]>) -> String {
    hex::encode(Sha256::digest(s.as_ref()))
}
fn fingerprint(r: &Row) -> Result<String> {
    let mut value = r.clone();
    value.id.clear();
    Ok(digest(serde_json::to_vec(&value).map_err(|_| STORAGE)?)[..24].to_owned())
}
fn content(r: &Row) -> String {
    digest(
        serde_json::to_vec(&(
            r.at.timestamp(),
            r.kind,
            r.amount,
            &r.currency,
            &r.category,
            &r.account,
            &r.to_account,
            r.received_currency(),
            r.received(),
            &r.note,
        ))
        .unwrap_or_default(),
    )
}
// Mirror BeeBillFiles.noOrderKey. Preserve embedded punctuation in user input.
fn no_order_key(row: &Row) -> String {
    let kind = match row.kind {
        Kind::Expense => "expense",
        Kind::Income => "income",
        Kind::Transfer => "transfer",
    };
    let date = Zone::Local
        .show(row.at)
        .format("%Y-%m-%dT%H:%M:%S")
        .to_string();
    let amount = row.amount.to_string();
    let incoming = if row.kind == Kind::Transfer {
        row.received()
    } else {
        0
    }
    .to_string();
    let mut body = String::new();
    for value in [
        date.as_str(),
        kind,
        &amount,
        &row.currency,
        &row.category,
        &row.account,
        &row.to_account,
        &incoming,
        &row.note,
    ] {
        body.push_str(&value.len().to_string());
        body.push(':');
        body.push_str(value);
    }
    digest(body)
}
pub(super) fn source_keys(id: &str) -> impl Iterator<Item = String> {
    parts(id)
        .map(|p| p.0.to_owned())
        .into_iter()
        .chain(std::iter::once(
            digest(format!("litz|{id}"))[..32].to_owned(),
        ))
}

fn parts(id: &str) -> Option<(&str, &str, &str)> {
    let mut it = id.split('-');
    if it.next()? != "I" {
        return None;
    }
    let (key, batch, hash) = (it.next()?, it.next()?, it.next()?);
    (it.next().is_none()
        && key.len() == 32
        && batch.len() == 24
        && hash.len() == 24
        && [key, batch, hash]
            .iter()
            .all(|s| s.bytes().all(|b| b.is_ascii_hexdigit())))
    .then_some((key, batch, hash))
}
pub fn undo_groups(book: &LocalBook) -> BTreeMap<String, Vec<String>> {
    let mut groups = BTreeMap::<String, Vec<String>>::new();
    for row in &book.rows {
        if let Some((_, batch, hash)) = parts(&row.id) {
            if !book.receipts.contains_key(&row.id)
                && fingerprint(row).ok().as_deref() == Some(hash)
            {
                groups
                    .entry(batch.to_owned())
                    .or_default()
                    .push(row.id.clone());
            }
        }
    }
    groups
}

impl Table {
    pub fn parse(bytes: &[u8]) -> Result<Self> {
        let mut all = super::sheet::parse(bytes)?;
        let (index, columns) = all
            .iter()
            .take(100)
            .enumerate()
            .map(|(idx, row)| (idx, mapping(row)))
            .max_by_key(|(idx, c)| (c.iter().flatten().count(), std::cmp::Reverse(*idx)))
            .ok_or(BAD)?;
        require(index + 1 < all.len() && all[index].len() > 1, BAD)?;
        Ok(Self {
            rows: all.split_off(index + 1),
            header: all.pop().ok_or(BAD)?,
            columns,
            offset: index + 2,
        })
    }

    pub fn plan(&self, book: &LocalBook) -> Result<Batch> {
        require(
            self.columns[..3].iter().all(Option::is_some)
                && self.columns.iter().flatten().collect::<HashSet<_>>().len()
                    == self.columns.iter().flatten().count(),
            BAD,
        )?;
        let source = if self.header.iter().any(|h| h == "本位币金额") {
            "litz"
        } else if self.header.iter().any(|h| h == "当前状态") {
            "wechat"
        } else {
            "bill"
        };
        let cny = self.header.iter().any(|h| h.contains('元'));
        let old = book.rows.iter().map(content).collect::<HashSet<_>>();
        let ids = book
            .rows
            .iter()
            .map(|r| r.id.as_str())
            .collect::<HashSet<_>>();
        let mut known = ids
            .iter()
            .filter_map(|id| parts(id).map(|p| p.0.to_owned()))
            .collect::<HashSet<_>>();
        let batch = &uuid::Uuid::new_v4().simple().to_string()[..24];
        let mut out = Batch {
            rows: vec![],
            ignored: 0,
            skipped: 0,
            count: 0,
            errors: vec![],
        };
        for (index, row) in self.rows.iter().enumerate() {
            let get = |i: usize| {
                let text = self.columns[i]
                    .and_then(|n| row.get(n))
                    .map_or("", |s| s.trim());
                if source == "litz" {
                    text.strip_prefix('\'').unwrap_or(text)
                } else if text == "/" {
                    ""
                } else {
                    text
                }
            };
            if matches!(
                get(1),
                "不计收支" | "不计入收支" | "中性交易" | "其他" | "不计收支项"
            ) || ["失败", "关闭", "已撤销", "已取消", "待付款"]
                .iter()
                .any(|s| get(16).contains(*s))
            {
                out.ignored += 1;
                continue;
            }
            let build = || -> Result<Row> {
                let kind = match get(1).to_lowercase().as_str() {
                    "支出" | "expense" | "付款" | "出" => Kind::Expense,
                    "收入" | "income" | "收款" | "入" => Kind::Income,
                    "转账" | "transfer" => Kind::Transfer,
                    _ => return Err("收支类型未知"),
                };
                let transfer = kind == Kind::Transfer;
                let amount = sum(get(2))?;
                let currency = if get(3).is_empty() {
                    if source == "wechat" || cny || get(2).contains(['¥', '￥']) {
                        "CNY".to_owned()
                    } else {
                        book.currency.clone()
                    }
                } else {
                    get(3).to_ascii_uppercase()
                };
                require(local::currency_code(&currency), "币种无效")?;
                let (to_currency, to_amount) = if transfer {
                    let target = if get(15).is_empty() {
                        currency.clone()
                    } else {
                        get(15).to_ascii_uppercase()
                    };
                    require(local::currency_code(&target), "转入币种无效")?;
                    require(
                        target == currency || !get(13).is_empty(),
                        "跨币转账缺少实际到账金额",
                    )?;
                    let received = if get(13).is_empty() {
                        amount
                    } else {
                        sum(get(13))?
                    };
                    (target, Some(received))
                } else {
                    (String::new(), None)
                };
                let native =
                    if currency != book.currency && get(14) == book.currency && !get(12).is_empty()
                    {
                        sum(get(12))?
                    } else {
                        book.convert(amount, &currency)?
                    };
                let category = if transfer {
                    ""
                } else if !get(4).is_empty() {
                    get(4)
                } else if kind == Kind::Expense {
                    "其他支出"
                } else {
                    "其他收入"
                };
                let mut labels = vec![];
                for tag in get(7).split('|').map(str::trim).filter(|s| !s.is_empty()) {
                    let tag = if source == "litz" {
                        tag.replace("%7C", "|").replace("%25", "%")
                    } else {
                        tag.to_owned()
                    };
                    if !labels.contains(&tag) {
                        labels.push(tag);
                    }
                }
                let mut notes = vec![];
                for text in [get(17), get(18), get(8)] {
                    if !text.is_empty() && !notes.contains(&text) {
                        notes.push(text);
                    }
                }
                let value = Row {
                    id: "preview".into(),
                    kind,
                    amount,
                    currency,
                    native: Some(native),
                    at: date(get(0))?,
                    category: category.into(),
                    account: get(5).into(),
                    to_account: get(6).into(),
                    to_currency,
                    to_amount,
                    tags: labels,
                    note: notes.join(" · "),
                    no_stats: transfer || flag(get(9))?,
                    no_budget: transfer || flag(get(10))?,
                };
                book.validate_row(&value)?;
                Ok(value)
            };
            match build() {
                Ok(mut value) => {
                    let original = get(11);
                    let key = if original.is_empty() {
                        no_order_key(&value)
                    } else if source == "litz" {
                        source_keys(original).next().ok_or(CHANGED)?
                    } else {
                        digest(format!("{source}|{original}"))
                    };
                    let key = &key[..32];
                    if ids.contains(original)
                        || old.contains(&content(&value))
                        || !known.insert(key.to_string())
                    {
                        out.skipped += 1;
                    } else {
                        value.id = format!("I-{key}-{batch}-{}", fingerprint(&value)?);
                        out.rows.push(value);
                    }
                }
                Err(e) => {
                    out.count += 1;
                    if out.errors.len() < 8 {
                        out.errors.push((index + self.offset, e));
                    }
                }
            }
        }
        Ok(out)
    }
}

#[test]
fn bills_without_order_ids_match_android_even_at_zero_seconds() {
    // Mirror BeeImportKeyTest. Only the source key must match across devices.
    let source = "交易时间,收支,金额,币种,分类,账户,备注\n\
                  2026-04-17 09:06:00,支出,12.30,CNY,餐饮,现金,午餐|A:2\n\
                  2026-04-17 09:06:00,支出,12.30,CNY,餐饮,现金,午餐|A:2\n\
                  2026-04-17 09:06:33,支出,12.30,CNY,餐饮,现金,午餐|A:2";
    let batch = Table::parse(source.as_bytes())
        .unwrap()
        .plan(&LocalBook::default())
        .unwrap();
    assert_eq!(batch.count, 0);
    assert_eq!(batch.skipped, 1);
    let keys: Vec<_> = batch.rows.iter().map(|r| parts(&r.id).unwrap().0).collect();
    assert_eq!(
        keys,
        [
            "8b7695c1c0829e2995236fbe223e71ab",
            "c765de32c0a34a55b3dd9a322fa84cc4"
        ]
    );
}
