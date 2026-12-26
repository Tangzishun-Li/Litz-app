//! Only desktop private storage is used here. No shared sync records.
use super::{
    cloud::Pending,
    local::{valid_name, Library},
    model::*,
    wire::Login,
};
use crate::shared::Store;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

const CONNECTION: &str = "ledger.connection.v1";

#[cfg(windows)]
const PRIVACY: &str = "ledger.windows-hello.v1";

#[cfg(windows)]
pub(super) fn protected(store: &Store) -> bool {
    !store.is_preview() && store.secret(PRIVACY).is_some()
}

#[cfg(windows)]
pub(super) fn set_privacy(store: &mut Store, enabled: bool) -> Result<()> {
    write(
        store,
        &[(PRIVACY.into(), enabled.then(|| "enabled".to_owned()))],
    )
}
const INDEX: &str = "ledger.local.v1";
const PAGE_BYTES: usize = 512 * 1024;
const MAX_PAGES: usize = 64;
fn slot(i: usize) -> String {
    format!("{INDEX}.{i}")
}

// V1 allowed control characters inside otherwise valid labels. Convert all
// references together, before adopting the labels, so reports and renames use
// the same names as the catalogue. Never repair malformed v2 data this way.
fn migrate_v1_names<'a>(
    refs: impl Iterator<Item = &'a mut String>,
    reserved: impl Iterator<Item = &'a String>,
) {
    let names: Vec<_> = refs.filter(|s| !s.is_empty()).collect();
    let mut used: BTreeSet<String> = reserved.cloned().collect();
    let mut aliases = BTreeMap::<String, String>::new();
    for name in &names {
        if valid_name(name) {
            used.insert((**name).clone());
        } else if name.trim() == name.as_str() && name.chars().count() <= 60 {
            aliases.entry((**name).clone()).or_default();
        }
    }
    // Reserve every literal name first. A real "␉" and a pasted tab must stay
    // distinct, regardless of row order, including after saving and reopening.
    for (raw, target) in &mut aliases {
        let mut visible = String::new();
        for c in raw.chars() {
            match c {
                '\0'..='\u{1f}' => visible.push(char::from_u32(0x2400 + c as u32).unwrap()),
                '\u{7f}' => visible.push('␡'),
                c if c.is_control() => visible.push_str(&format!("⟦{:02X}⟧", c as u32)),
                c => visible.push(c),
            }
        }
        let mut index = 1;
        loop {
            let suffix = if index == 1 {
                String::new()
            } else {
                format!("~{index}")
            };
            let mut candidate: String = visible.chars().take(64 - suffix.len()).collect();
            candidate.push_str(&suffix);
            if valid_name(&candidate) && used.insert(candidate.clone()) {
                *target = candidate;
                break;
            }
            index += 1;
        }
    }
    for name in names {
        if let Some(target) = aliases.get(name.as_str()) {
            name.clone_from(target);
        }
    }
}

fn convert_legacy_labels(book: &mut LocalBook) {
    migrate_v1_names(
        book.rows.iter_mut().map(|r| &mut r.account),
        book.accounts.iter().map(|a| &a.name),
    );
    for kind in [Kind::Expense, Kind::Income] {
        migrate_v1_names(
            book.rows
                .iter_mut()
                .filter(|r| r.kind == kind)
                .map(|r| &mut r.category),
            book.categories
                .iter()
                .filter(|c| c.kind == kind)
                .map(|c| &c.name),
        );
    }
    migrate_v1_names(
        book.rows.iter_mut().flat_map(|r| &mut r.tags),
        book.tags.iter().map(|t| &t.name),
    );
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Saved {
    pub login: Login,
    pub pending: Option<Pending>,
}

fn write(store: &mut Store, values: &[(String, Option<String>)]) -> Result<()> {
    let old: Vec<_> = values.iter().map(|(key, _)| store.secret(key)).collect();
    let apply = |store: &mut Store| -> Result<()> {
        for (k, v) in values {
            store.set_secret(k, v.as_deref()).map_err(|_| STORAGE)?;
        }
        store.flush().map_err(|_| STORAGE)?;
        require(values.iter().all(|(k, v)| store.secret(k) == *v), STORAGE)
    };
    if apply(store).is_err() {
        // Retain the last acknowledged state in memory even if media become unwritable.
        for ((k, _), v) in values.iter().zip(old) {
            store.set_secret(k, v.as_deref()).map_err(|_| STORAGE)?;
        }
        store.flush().map_err(|_| STORAGE)?;
        return Err(STORAGE);
    }
    Ok(())
}

pub fn connection(store: &Store) -> Result<Option<Saved>> {
    store
        .secret(CONNECTION)
        .map(|s| serde_json::from_str(&s).map_err(|_| STORAGE))
        .transpose()
}
pub fn change(store: &mut Store, saved: Option<&Saved>) -> Result<()> {
    require(connection(store)?.is_none_or(|s| s.pending.is_none()), LOCK)?;
    let value = saved
        .map(|s| serde_json::to_string(s).map_err(|_| STORAGE))
        .transpose()?;
    write(store, &[(CONNECTION.into(), value)])
}
pub fn resolve(store: &mut Store, key: &str) -> Result<Saved> {
    let mut original = connection(store)?.ok_or(STORAGE)?;
    require(
        original.pending.as_ref().is_some_and(|p| p.key == key),
        LOCK,
    )?;
    original.pending = None;
    write(
        store,
        &[(
            CONNECTION.into(),
            Some(serde_json::to_string(&original).map_err(|_| STORAGE)?),
        )],
    )?;
    Ok(original)
}

fn size(store: &Store) -> Result<usize> {
    match store.secret(INDEX) {
        Some(count) => count
            .parse::<usize>()
            .ok()
            .filter(|n| (1..=MAX_PAGES).contains(n))
            .ok_or(STORAGE),
        None if store.secret(&slot(0)).is_none() => Ok(0),
        None => Err(STORAGE),
    }
}
// Keep the existing page keys. The v2 envelope intentionally lacks a top-level
// "rows" field so an older client will refuse to open it rather than lose the
// other books on its next write. v1 remains readable until the first change.
#[derive(Deserialize)]
struct Envelope {
    schema: u8,
    active: LocalBook,
    library: Library,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Original {
    rows: Vec<Row>,
    first: u32,
    budget: Option<Amount>,
}
#[derive(Serialize)]
struct Borrowed<'a> {
    schema: u8,
    active: &'a LocalBook,
    library: &'a Library,
}

pub fn load_library(store: &Store) -> Result<(LocalBook, Library)> {
    let count = size(store)?;
    if count == 0 {
        return Ok((
            LocalBook {
                id: "local-v1".into(),
                ..Default::default()
            },
            Library::default(),
        ));
    }
    let mut data = String::new();
    for i in 0..count {
        data.push_str(&store.secret(&slot(i)).ok_or(STORAGE)?);
    }
    // Deserialize directly rather than through serde_json::Value to keep i128 precision.
    let (mut local, mut shelf) = match serde_json::from_str::<Envelope>(&data) {
        Ok(envelope) => {
            require(matches!(envelope.schema, 2 | 3), STORAGE)?;
            (envelope.active, envelope.library)
        }
        Err(_) => {
            let original: Original = serde_json::from_str(&data).map_err(|_| STORAGE)?;
            let mut v1 = LocalBook {
                cards: super::local::legacy_cards(),
                summary_style: 0,
                rows: original.rows,
                first: original.first,
                budget: original.budget,
                id: "local-v1".into(),
                ..Default::default()
            };
            require(
                v1.rows
                    .iter()
                    .all(|r| r.currency == "CNY" && r.kind != Kind::Transfer),
                STORAGE,
            )?;
            convert_legacy_labels(&mut v1);
            (v1, Library::default())
        }
    };
    for item in std::iter::once(&mut local).chain(&mut shelf.others) {
        item.adopt_labels()?;
    }
    shelf.validate(&local)?;
    if !shelf.pinned.is_empty() {
        let pinned = shelf.pinned.clone();
        shelf.switch(&mut local, &pinned)?;
    }
    Ok((local, shelf))
}

pub fn load(store: &Store) -> Result<LocalBook> {
    load_library(store).map(|(book, _)| book)
}

#[cfg(test)]
pub fn save(store: &mut Store, book: &LocalBook) -> Result<()> {
    save_library(store, book, &Library::default())
}

// Keep unmodified legacy books readable. A reader that discards extensions could
// silently drop receipts or run an every-N plan on every single occurrence.
fn needs_extended_reader(book: &LocalBook) -> bool {
    book.plans.iter().any(|p| p.interval != 1)
        || book.receipts.values().any(|pic| !pic.extra.is_empty())
        || book.cards.iter().any(|id| *id >= 7)
        || book.summary_style != 0
        || book.card_lead.is_some()
        || book.card_notified_on.is_some()
        || book.accounts.iter().any(|a| {
            a.hidden
                || a.default_expense
                || a.default_income
                || a.kind >= 7
                || !a.bank.is_empty()
                || !a.note.is_empty()
                || !a.last_four.is_empty()
                || a.credit_limit != 0
                || a.billing_day != 0
                || a.payment_due_day != 0
        })
}

// Keep the existing encrypted .bee container. Extended single books use the
// same envelope as the vault, with no other books, pins or service settings.
pub(super) fn backup_bytes(book: &LocalBook) -> Result<Vec<u8>> {
    book.validate()?;
    if needs_extended_reader(book) {
        serde_json::to_vec(&Borrowed {
            schema: 3,
            active: book,
            library: &Library::default(),
        })
    } else {
        serde_json::to_vec(book)
    }
    .map_err(|_| STORAGE)
}

pub(super) fn restore_backup(raw: &[u8]) -> Result<LocalBook> {
    const BAD: &str = "无法识别桌面账本备份，请核对文件和版本。";
    // Read the version without converting monetary values through a float.
    #[derive(Deserialize)]
    struct Header {
        schema: Option<u8>,
    }
    let header: Header = serde_json::from_slice(raw).map_err(|_| BAD)?;
    let mut book: LocalBook = match header.schema {
        None => serde_json::from_slice(raw).map_err(|_| BAD)?,
        Some(3) => {
            let saved: Envelope = serde_json::from_slice(raw).map_err(|_| BAD)?;
            require(
                saved.library.others.is_empty() && saved.library.pinned.is_empty(),
                BAD,
            )?;
            saved.active
        }
        Some(_) => return Err(BAD),
    };
    book.validate()?;
    for plan in &mut book.plans {
        plan.enabled = false;
    }
    book.card_lead = None;
    book.card_notified_on = None;
    Ok(book)
}

pub fn save_library(store: &mut Store, book: &LocalBook, library: &Library) -> Result<()> {
    library.validate(book)?;
    let previous = size(store)?;
    let schema = if std::iter::once(book)
        .chain(&library.others)
        .any(needs_extended_reader)
    {
        3
    } else {
        2
    };
    let data = serde_json::to_string(&Borrowed {
        schema,
        active: book,
        library,
    })
    .map_err(|_| STORAGE)?;
    let mut values = vec![];
    let mut rest = data.as_str();
    while !rest.is_empty() {
        require(
            values.len() < MAX_PAGES,
            "本机账本与附件合计超出 32 MiB，原记录已保留。",
        )?;
        let mut end = rest.len().min(PAGE_BYTES);
        while !rest.is_char_boundary(end) {
            end -= 1;
        }
        values.push((slot(values.len()), Some(rest[..end].to_owned())));
        rest = &rest[end..];
    }
    let count = values.len();
    for i in count..previous {
        values.push((slot(i), None));
    }
    values.push((INDEX.into(), Some(count.to_string())));
    write(store, &values)
}
