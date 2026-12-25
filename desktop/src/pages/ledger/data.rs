//! BeeCount Cloud 1.11.0 field validation. See docs/beecount.md for the mobile contract.
use super::model::*;
use chrono::{DateTime, SecondsFormat, Utc};
use serde_json::{json, Value as V};
use std::collections::{BTreeMap, BTreeSet};

pub(super) fn field<'a>(v: &'a V, name: &str) -> &'a str {
    v[name].as_str().unwrap_or_default()
}
pub(super) fn required(v: &V, name: &str) -> Result<String> {
    let s = field(v, name);
    require(!s.trim().is_empty() && s.len() <= 4096, INVALID)?;
    Ok(s.to_owned())
}
pub(super) fn array<'a>(v: &'a V, name: &str) -> Result<&'a [V]> {
    v[name].as_array().map(Vec::as_slice).ok_or(INVALID)
}
pub(super) fn amount(v: &V, name: &str) -> Result<Amount> {
    let n = &v[name];
    let raw = if n.is_number() {
        n.to_string()
    } else {
        required(v, name)?
    };
    let s = raw.strip_prefix('-').unwrap_or(&raw);
    let s = if s.split_once('.').is_some_and(|(_, fraction)| {
        fraction.len() > 4 && fraction.bytes().all(|v| v.is_ascii_digit())
    }) {
        s.trim_end_matches('0').trim_end_matches('.')
    } else {
        s
    };
    let value = decimal(s, 4, 16)?;
    Ok(if raw.starts_with('-') { -value } else { value })
}
fn iso(at: DateTime<Utc>) -> String {
    at.to_rfc3339_opts(SecondsFormat::Secs, true)
}
pub(super) fn instant(v: &V, name: &str) -> Result<DateTime<Utc>> {
    field(v, name).parse().map_err(|_| INVALID)
}
fn cur(v: &V, name: &str) -> Result<String> {
    let s = required(v, name)?.to_ascii_uppercase();
    require(
        s.len() == 3 && s.bytes().all(|b| b.is_ascii_uppercase()),
        INVALID,
    )?;
    Ok(s)
}
fn owner(v: &V) -> &str {
    let s = field(v, "owner_user_id");
    if s.trim() == s {
        s
    } else {
        ""
    }
}
fn choice(v: &V) -> Result<Choice> {
    let id = required(v, "sync_id")?;
    let name = field(v, "name").to_owned();
    Ok(Choice {
        id,
        label: name.clone(),
        name,
    })
}
fn dictionary<'a>(data: &'a V, key: &str) -> Result<BTreeMap<String, &'a V>> {
    let mut ids = BTreeMap::new();
    for item in array(data, key)? {
        require(
            ids.insert(required(item, "sync_id")?, item).is_none(),
            INVALID,
        )?;
    }
    Ok(ids)
}

pub fn catalog(data: &V) -> Result<Catalog> {
    require(
        array(data, "pat_scopes")?.iter().any(|v| v == "mcp:read"),
        DENIED,
    )?;
    let rows = array(data, "ledgers")?;
    let mut counts = BTreeMap::new();
    for row in rows {
        *counts.entry(required(row, "id")?).or_insert(0usize) += 1;
    }
    let mut result = Catalog::default();
    for (index, row) in rows.iter().enumerate() {
        let id = required(row, "id")?;
        if counts[&id] > 1 {
            result.conflicts += 1;
            continue;
        }
        let title = field(row, "name").trim();
        let named = !title.is_empty();
        result.books.push(Book {
            id,
            owner: owner(row).to_owned(),
            named,
            name: if named {
                title.into()
            } else {
                format!("未命名账本 {}", index + 1)
            },
            currency: cur(row, "currency")?,
            first: row["month_start_day"].as_u64().unwrap_or(1).clamp(1, 28) as u32,
            shared: row["shared"] != false,
        });
    }
    Ok(result)
}

pub fn context(data: &V, id: &str) -> Result<Context> {
    let list = catalog(data)?;
    require(data["selected_ledger_id"] == id, OWNER)?;
    let book = list
        .books
        .iter()
        .find(|b| b.id == id)
        .cloned()
        .ok_or(OWNER)?;
    let dict = &data["dictionary"];
    require(
        !book.owner.is_empty()
            && book.owner == owner(dict)
            && book.currency == cur(data, "currency")?,
        OWNER,
    )?;
    let zone = field(data, "time_zone")
        .parse()
        .map_err(|_| "未识别的服务时区。")?;
    let writable =
        data["role"] == "owner" && array(data, "pat_scopes")?.iter().any(|v| v == "mcp:write");
    let readonly = if book.shared {
        Some("共享账本只读。")
    } else if !book.named
        || list
            .books
            .iter()
            .filter(|b| {
                !b.shared
                    && b.name == book.name
                    && b.currency == book.currency
                    && b.first == book.first
            })
            .count()
            != 1
    {
        Some("请在原版为个人账本设置可区分的名称，当前只读。")
    } else if !writable {
        Some("只读。记账需本人所有及读写授权。")
    } else {
        None
    };
    let categories = dictionary(dict, "categories")?;
    let mut cs = vec![];
    for v in categories.values() {
        let mut c = choice(v)?;
        if c.name.trim().is_empty() {
            continue;
        }
        let parent = categories
            .get(field(v, "parent_sync_id"))
            .map(|p| field(p, "name"))
            .filter(|p| !p.is_empty())
            .unwrap_or_else(|| field(v, "parent_name"));
        if !parent.is_empty() {
            c.label = format!("{} / {}", parent, c.name);
        }
        let k = match field(v, "kind") {
            "income" => Kind::Income,
            "expense" => Kind::Expense,
            _ => continue,
        };
        cs.push((k, c));
    }
    let mut accounts = vec![];
    for v in dictionary(dict, "accounts")?.values() {
        let mut a = choice(v)?;
        if a.name.trim().is_empty() {
            continue;
        }
        let currency = if field(v, "currency").is_empty() {
            book.currency.clone()
        } else {
            cur(v, "currency")?
        };
        a.label = format!("{} · {}", a.name, currency);
        accounts.push((currency, a));
    }
    let tags = dictionary(dict, "tags")?
        .values()
        .map(|v| choice(v))
        .collect::<Result<Vec<_>>>()?
        .into_iter()
        .filter(|t| !t.name.trim().is_empty())
        .collect();
    Ok(Context {
        book,
        zone,
        readonly,
        categories: cs,
        accounts,
        tags,
    })
}

pub fn report_args(ctx: &Context, w: Window) -> V {
    json!({"ledger_id":ctx.book.id,"scope":"month","period":w.month.format(MONTH).to_string(),"tz_offset_minutes":w.report(ctx.zone).2})
}
pub fn report(data: &V, ctx: &Context, w: Window) -> Result<Report> {
    let (from, until, _) = w.report(ctx.zone);
    require(
        data["ledger_id"] == ctx.book.id && cur(data, "currency")? == ctx.book.currency,
        OWNER,
    )?;
    require(
        data["scope"] == "month"
            && data["period"] == w.month.format(MONTH).to_string()
            && instant(&data["range"], "start_at")? == from
            && instant(&data["range"], "end_at")? == until - chrono::Duration::seconds(1),
        CHANGED,
    )?;
    let mut report = Report {
        income: amount(data, "income")?,
        expense: amount(data, "expense")?,
        balance: amount(data, "balance")?,
        count: data["transaction_count"].as_u64().ok_or(INVALID)? as usize,
        ..Report::default()
    };
    for v in array(data, "top_categories")? {
        let name = field(v, "name");
        report.ranks.push((
            if name.is_empty() {
                "未分类".into()
            } else {
                name.into()
            },
            amount(v, "total")?,
        ));
    }
    for v in array(data, "series")? {
        report.series.push((
            required(v, "bucket")?,
            amount(v, "income")?,
            amount(v, "expense")?,
        ));
    }
    require(
        report.ranks.len() <= 10 && report.series.len() <= 31,
        INVALID,
    )?;
    Ok(report)
}

pub(super) fn as_number(v: Amount) -> Result<V> {
    let s = number(v, 4);
    let n: V = serde_json::from_str(&s).map_err(|_| INVALID)?;
    require(
        amount(&json!({"v":n}), "v")? == v,
        "金额精度超出服务接受范围。",
    )?;
    Ok(n)
}
pub fn query(ctx: &Context, w: Window, f: &Filter, cursor: Option<&str>) -> Result<V> {
    let (from, until) = f.range(w);
    let (lo, hi) = f.bounds()?;
    let mut a = json!({"ledger_id":ctx.book.id,"date_from":iso(from),"date_to":iso(until),"time_zone":ctx.zone.name(),
        "limit":if f.rent {150}else{50}});
    if let Some(k) = f.kind {
        a["tx_type"] = json!(k);
    }
    if let Some(c) = cursor {
        a["cursor"] = json!(c);
    }
    if let Some(n) = lo {
        a["min_amount"] = as_number(n)?;
    }
    if let Some(n) = hi {
        a["max_amount"] = as_number(n)?;
    }
    for (key, v) in [
        ("q", f.text.trim()),
        ("account_id", &f.account),
        ("category_id", &f.category),
        ("tag_id", &f.tag),
    ] {
        if !v.is_empty() {
            a[key] = json!(v);
        }
    }
    Ok(a)
}
pub fn page(data: &V, ctx: &Context, w: Window, f: &Filter) -> Result<Page> {
    let b = &ctx.book;
    require(
        data["ledger_id"] == b.id && cur(data, "currency")? == b.currency,
        OWNER,
    )?;
    let total = data["total"].as_u64().ok_or(INVALID)? as usize;
    let revision = data["revision"].as_u64().ok_or(INVALID)?;
    let cursor = if data["next_cursor"].is_null() || data["next_cursor"] == "" {
        None
    } else {
        Some(required(data, "next_cursor")?)
    };
    require(data["has_more"] == cursor.is_some(), CHANGED)?;
    let mut rows = Vec::new();
    let (from, until) = f.range(w);
    for item in array(data, "items")? {
        require(item["ledger_id"] == b.id, OWNER)?;
        let kind: Kind = serde_json::from_value(item["tx_type"].clone()).map_err(|_| INVALID)?;
        let at = instant(item, "happened_at")?;
        require(
            from <= at && at < until && f.kind.is_none_or(|k| kind == k),
            CHANGED,
        )?;
        let mut tags: BTreeSet<String> = field(item, "tags")
            .split(',')
            .map(str::trim)
            .filter(|x| !x.is_empty())
            .map(str::to_owned)
            .collect();
        if let Some(ids) = item["tag_ids"].as_array() {
            for id in ids {
                if let Some(t) = ctx.tags.iter().find(|t| id == &t.id) {
                    tags.insert(t.name.clone());
                }
            }
        }
        let account = if kind == Kind::Transfer {
            format!(
                "{} → {}",
                field(item, "from_account_name"),
                field(item, "to_account_name")
            )
        } else {
            field(item, "account_name").into()
        };
        rows.push(Row {
            id: required(item, "sync_id")?,
            kind,
            at,
            amount: amount(item, "amount")?,
            currency: cur(item, "currency_code")?,
            native: if item["native_amount"].is_null() {
                None
            } else {
                Some(amount(item, "native_amount")?)
            },
            category: field(item, "category_name").into(),
            account,
            to_account: String::new(),
            to_currency: String::new(),
            to_amount: None,
            note: field(item, "note").into(),
            tags: tags.into_iter().collect(),
            no_stats: item["exclude_from_stats"] == true,
            no_budget: item["exclude_from_budget"] == true,
        });
    }
    require(
        rows.len() <= if f.rent { 150 } else { 50 } && (cursor.is_none() || !rows.is_empty()),
        CHANGED,
    )?;
    Ok(Page {
        rows,
        total,
        revision,
        cursor,
    })
}

pub fn profile(balances: &V, budgets: &V, b: &Book) -> Result<Profile> {
    require(balances["coverage"]["ledger_ids"] == json!([b.id]), OWNER)?;
    let mut profile = Profile::default();
    for v in array(balances, "accounts")? {
        require(!b.owner.is_empty() && owner(v) == b.owner, OWNER)?;
        profile.balances.push(Balance {
            id: required(v, "account_id")?,
            label: field(v, "name").into(),
            currency: cur(v, "currency")?,
            amount: amount(v, "balance")?,
            income: amount(v, "income")?,
            expense: amount(v, "expense")?,
            hidden: v["hidden"] == true,
        });
    }
    let budgets = if budgets.is_array() {
        budgets.as_array().unwrap().as_slice()
    } else {
        std::slice::from_ref(budgets)
    };
    for v in budgets {
        require(
            v["ledger_id"] == b.id && cur(v, "currency")? == b.currency,
            OWNER,
        )?;
        let name = field(v, "category_name");
        let name = if !name.is_empty() {
            name
        } else if v["type"] == "category" {
            "未命名分类预算"
        } else {
            "总预算"
        };
        profile.budgets.push(Budget {
            name: name.into(),
            period: required(v, "period")?,
            amount: amount(v, "amount")?,
            spent: amount(v, "spent")?,
            enabled: v["enabled"].as_bool().ok_or(INVALID)?,
        });
    }
    Ok(profile)
}

pub fn create(ctx: &Context, d: &Draft, key: &str) -> Result<V> {
    let r = d.preview(Some(ctx), key.to_string())?;
    let mut a = json!({"ledger_id":ctx.book.id,"tx_type":r.kind,"amount":as_number(r.amount)?,"currency":ctx.book.currency,
        "category_id":d.category,"happened_at":iso(r.at),"time_zone":ctx.zone.name(),"idempotency_key":key,
        "exclude_from_stats":r.no_stats,"exclude_from_budget":r.no_budget});
    if !d.account.is_empty() {
        a["account_id"] = json!(d.account);
    }
    if !r.tags.is_empty() {
        a["tags"] = json!(r.tags);
    }
    if !r.note.is_empty() {
        a["note"] = json!(r.note);
    }
    Ok(a)
}
pub fn receipt(data: &V, b: &Book, r: &Row) -> Result<()> {
    require(
        data["status"] == "created"
            && data["ledger_id"] == b.id
            && data["created_count"] == 1
            && required(data, "operation_id").is_ok()
            && data["sync_ids"] == json!([required(data, "sync_id")?])
            && data["tx_type"] == json!(r.kind)
            && amount(data, "amount")? == r.amount
            && instant(data, "happened_at")? == r.at,
        INVALID,
    )
}
