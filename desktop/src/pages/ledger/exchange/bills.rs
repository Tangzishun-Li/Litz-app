use super::super::{local, model::*};
use chrono::{Datelike, Local, NaiveDate, NaiveDateTime, TimeZone};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashSet};

pub const FIELDS: [&str; 22] = [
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
    "二级分类",
    "转出账户",
    "附件",
];
const ALIAS: [&str; 22] = [
    "时间|日期|账单时间|交易日期|创建时间|date|time|happened_at",
    "收/支|收入/支出|类型|方向|type|tx_type",
    "金额(元)|交易金额|amount",
    "currency",
    "交易分类|交易类型|category",
    "支付方式|收/付款方式|付款方式|account",
    "to_account|toaccount",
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
    "子分类|subcategory",
    "fromaccount|from_account",
    "attachments",
];
const ORIGINAL: [&str; 5] = [
    "类型,分类,二级分类,金额,币种,账户,转出账户,转入账户,备注,时间,标签,附件",
    "類型,分類,二級分類,金額,幣種,帳戶,轉出帳戶,轉入帳戶,備註,時間,標籤,附件",
    "Type,Category,Subcategory,Amount,Currency,Account,From Account,To Account,Note,Time,Tags,Attachments",
    "유형,카테고리,하위 카테고리,금액,Currency,계정,출금 계정,입금 계정,메모,시간,태그,첨부파일",
    "Тип,Категория,Подкатегория,Сумма,Валюта,Счёт,Счёт списания,Счёт зачисления,Заметка,Время,Теги,Вложения",
];
pub(super) fn original_head(header: &[String]) -> bool {
    header.len() == 12
        && ORIGINAL
            .iter()
            .any(|head| head.split(',').eq(header.iter().map(String::as_str)))
}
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
    pub categories: Vec<local::Category>,
    pub attachments: BTreeMap<String, Vec<String>>,
}
impl Batch {
    pub(super) fn apply(self, book: &mut LocalBook) -> Result<()> {
        book.categories.extend(self.categories);
        book.rows.extend(self.rows);
        book.adopt_labels()?;
        book.validate()
    }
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

pub fn original_csv(book: &LocalBook) -> Result<Vec<u8>> {
    let mut data = format!("\u{feff}{}\r\n", ORIGINAL[0]);
    for row in &book.rows {
        let transfer = row.kind == Kind::Transfer;
        let parent = book
            .category(row.kind, &row.category)
            .map_or("", |c| c.parent.as_str());
        let amount = number(row.amount, if row.amount % 100 == 0 { 2 } else { 4 });
        let when = Zone::Local
            .show(row.at)
            .format("%Y-%m-%d %H:%M:%S")
            .to_string();
        let tags = row.tags.join(",");
        let fields = [
            row.kind.label(),
            if !parent.is_empty() {
                parent
            } else {
                &row.category
            },
            if !parent.is_empty() {
                &row.category
            } else {
                ""
            },
            &amount,
            &row.currency,
            if transfer { "" } else { &row.account },
            if transfer { &row.account } else { "" },
            &row.to_account,
            &row.note,
            &when,
            &tags,
            "",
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
pub(super) fn date(s: &str) -> Result<chrono::DateTime<chrono::Utc>> {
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
pub(super) fn digest(s: impl AsRef<[u8]>) -> String {
    hex::encode(Sha256::digest(s.as_ref()))
}
fn legs(row: &Row) -> [(&str, &str); 2] {
    [
        (&row.account, &row.currency),
        (&row.to_account, row.received_currency()),
    ]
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
        Self::from_rows(super::sheet::parse(bytes)?, false)
    }
    pub(super) fn portable(bytes: &[u8]) -> Result<Self> {
        Self::from_rows(super::sheet::portable(bytes)?, true)
    }
    fn from_rows(mut all: Vec<Vec<String>>, portable: bool) -> Result<Self> {
        if all.first().is_some_and(|h| original_head(h)) {
            return Ok(Self {
                header: all.remove(0),
                rows: all,
                offset: 2,
                columns: [
                    9, 0, 3, 4, 1, 5, 7, 10, 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2, 6, 11,
                ]
                .into_iter()
                .map(|n| usize::try_from(n).ok())
                .collect(),
            });
        }
        require(!portable, "无法识别原版账单表头，请重新导出完整数据。")?;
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
        self.plan_with(book, None)
    }
    pub(super) fn plan_with(
        &self,
        book: &LocalBook,
        actual: Option<&BTreeMap<usize, Amount>>,
    ) -> Result<Batch> {
        require(
            self.columns[..3].iter().all(Option::is_some)
                && self.columns.iter().flatten().collect::<HashSet<_>>().len()
                    == self.columns.iter().flatten().count(),
            BAD,
        )?;
        let original = original_head(&self.header);
        let source = if original {
            "beecount"
        } else if self.header.iter().any(|h| h == "本位币金额") {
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
        let mut ranks = BTreeMap::<String, usize>::new();
        let mut parents: BTreeMap<_, _> = book
            .categories
            .iter()
            .map(|c| ((c.kind.label(), c.name.clone()), c.parent.clone()))
            .collect();
        let mut assigned: BTreeMap<_, _> = book
            .accounts
            .iter()
            .map(|a| (a.name.clone(), a.currency.clone()))
            .collect();
        let mut out = Batch {
            rows: vec![],
            ignored: 0,
            skipped: 0,
            count: 0,
            errors: vec![],
            categories: vec![],
            attachments: BTreeMap::new(),
        };
        for (index, row) in self.rows.iter().enumerate() {
            let get = |i: usize| {
                let text = self.columns[i]
                    .and_then(|n| row.get(n))
                    .map_or("", |s| s.trim());
                if source == "litz" {
                    text.strip_prefix('\'').unwrap_or(text)
                } else if !original && text == "/" {
                    ""
                } else {
                    text
                }
            };
            if !original
                && (matches!(
                    get(1),
                    "不计收支" | "不计入收支" | "中性交易" | "其他" | "不计收支项"
                ) || ["失败", "关闭", "已撤销", "已取消", "待付款"]
                    .iter()
                    .any(|s| get(16).contains(*s)))
            {
                out.ignored += 1;
                continue;
            }
            let build = || -> Result<Row> {
                require(!original || row.len() == 12, "原版账单列数不完整")?;
                let kind = match get(1).to_lowercase().as_str() {
                    "支出" | "expense" | "付款" | "出" | "지출" | "расход" => {
                        Kind::Expense
                    }
                    "收入" | "income" | "收款" | "入" | "수입" | "доход" => {
                        Kind::Income
                    }
                    "转账" | "轉帳" | "transfer" | "이체" | "перевод" => {
                        Kind::Transfer
                    }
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
                        assigned
                            .get(get(6))
                            .cloned()
                            .unwrap_or_else(|| currency.clone())
                    } else {
                        get(15).to_ascii_uppercase()
                    };
                    require(local::currency_code(&target), "转入币种无效")?;
                    let incoming = actual
                        .and_then(|map| map.get(&(index + self.offset)))
                        .copied();
                    require(
                        target == currency || !get(13).is_empty() || incoming.is_some(),
                        "跨币转账缺少实际到账金额",
                    )?;
                    let received = if let Some(value) = incoming {
                        value
                    } else if get(13).is_empty() {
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
                } else if !get(19).is_empty() {
                    get(19)
                } else if !get(4).is_empty() {
                    get(4)
                } else if kind == Kind::Expense {
                    "其他支出"
                } else {
                    "其他收入"
                };
                let mut labels = vec![];
                for tag in get(7)
                    .split(if original { ',' } else { '|' })
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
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
                    account: (if transfer && !get(20).is_empty() {
                        get(20)
                    } else {
                        get(5)
                    })
                    .into(),
                    to_account: get(6).into(),
                    to_currency,
                    to_amount,
                    tags: labels,
                    note: notes.join(" · "),
                    no_stats: transfer || flag(get(9))?,
                    no_budget: transfer || flag(get(10))?,
                };
                book.validate_row(&value)?;
                for (name, code) in legs(&value) {
                    require(
                        name.is_empty() || assigned.get(name).is_none_or(|c| c == code),
                        "同一账户不能混用币种",
                    )?;
                }
                if !transfer && !get(19).is_empty() && !get(4).is_empty() {
                    let parent = get(4);
                    require(
                        parent != category
                            && local::valid_name(parent)
                            && parents
                                .get(&(kind.label(), parent.to_owned()))
                                .is_none_or(String::is_empty)
                            && parents
                                .get(&(kind.label(), category.to_owned()))
                                .is_none_or(|p| p == parent),
                        "二级分类与现有层级冲突",
                    )?;
                }
                Ok(value)
            };
            match build() {
                Ok(mut value) => {
                    let original = get(11);
                    let key = if original.is_empty() && source == "beecount" {
                        let mut body = String::new();
                        for s in row {
                            body.push_str(&s.len().to_string());
                            body.push(':');
                            body.push_str(s);
                        }
                        let identity = digest(body);
                        let rank = ranks.entry(identity.clone()).or_default();
                        let key = digest(format!("beecount|{identity}|{rank}"));
                        *rank += 1;
                        key
                    } else if original.is_empty() {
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
                        for (name, code) in legs(&value) {
                            if !name.is_empty() {
                                assigned.insert(name.to_owned(), code.to_owned());
                            }
                        }
                        if value.kind != Kind::Transfer && !get(19).is_empty() && !get(4).is_empty()
                        {
                            for (name, parent) in [(get(4), ""), (get(19), get(4))] {
                                if parents
                                    .insert((value.kind.label(), name.into()), parent.into())
                                    .is_none()
                                {
                                    out.categories.push(local::Category {
                                        name: name.into(),
                                        parent: parent.into(),
                                        kind: value.kind,
                                        icon: name.chars().take(1).collect(),
                                        color: 0,
                                    });
                                }
                            }
                        }
                        value.id = if actual.is_some() {
                            format!("B-{}", digest(format!("{}|{key}", book.id)))
                        } else {
                            format!("I-{key}-{batch}-{}", fingerprint(&value)?)
                        };
                        if !get(21).is_empty() {
                            out.attachments.insert(
                                value.id.clone(),
                                get(21)
                                    .split(',')
                                    .map(str::trim)
                                    .filter(|s| !s.is_empty())
                                    .map(str::to_owned)
                                    .collect(),
                            );
                        }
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
