//! Only desktop private storage is used here. No shared sync records.
use super::{cloud::Pending, model::*, wire::Login};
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
pub fn load(store: &Store) -> Result<LocalBook> {
    let count = size(store)?;
    if count == 0 {
        return Ok(LocalBook::default());
    }
    let mut data = String::new();
    for i in 0..count {
        data.push_str(&store.secret(&slot(i)).ok_or(STORAGE)?);
    }
    let local: LocalBook = serde_json::from_str(&data).map_err(|_| STORAGE)?;
    require(
        (1..=28).contains(&local.first)
            && local.rows.iter().all(|r| {
                r.amount > 0
                    && r.amount < 100_000_000_000_000
                    && r.currency == "CNY"
                    && r.kind != Kind::Transfer
            }),
        STORAGE,
    )?;
    Ok(local)
}
pub fn save(store: &mut Store, book: &LocalBook) -> Result<()> {
    let previous = size(store)?;
    let data = serde_json::to_string(book).map_err(|_| STORAGE)?;
    let mut values = vec![];
    let mut rest = data.as_str();
    while !rest.is_empty() {
        require(
            values.len() < MAX_PAGES,
            "本机账本超出 32 MiB，原记录已保留。",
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
