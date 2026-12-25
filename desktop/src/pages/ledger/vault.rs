//! Only desktop private storage is used here. No shared sync records.
use super::{cloud::Pending, local::Library, model::*, wire::Login};
use crate::shared::Store;
use serde::{Deserialize, Serialize};

const CONNECTION: &str = "ledger.connection.v1";
const INDEX: &str = "ledger.local.v1";
const PAGE_BYTES: usize = 512 * 1024;
const MAX_PAGES: usize = 64;
fn slot(i: usize) -> String {
    format!("{INDEX}.{i}")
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
            require(envelope.schema == 2, STORAGE)?;
            (envelope.active, envelope.library)
        }
        Err(_) => {
            let original: Original = serde_json::from_str(&data).map_err(|_| STORAGE)?;
            let v1 = LocalBook {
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

pub fn save_library(store: &mut Store, book: &LocalBook, library: &Library) -> Result<()> {
    library.validate(book)?;
    let previous = size(store)?;
    let data = serde_json::to_string(&Borrowed {
        schema: 2,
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
