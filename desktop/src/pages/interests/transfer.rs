use super::{import::link, model::*};
use crate::shared::{Change, Store};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;

pub(super) const SCOPE: &str = "interests.sync.scope.v1";
pub(super) const MODULE: &str = "interests";

pub(super) fn scope(space: &str) -> String {
    hex::encode(Sha256::digest(space.as_bytes()))
}
pub(super) fn id(space: &str, key: &str) -> String {
    format!("interest-{}", scope(&format!("{space}\n{key}")))
}

fn safe(s: &str, limit: usize) -> bool {
    let lower = s.to_ascii_lowercase();
    s.chars().count() <= limit
        && !s.chars().any(char::is_control)
        && !s.starts_with('/')
        && !s.contains('\\')
        && ![
            "://",
            "content:",
            "file:",
            "token=",
            "password=",
            "auth=",
            "cookie:",
            "bearer ",
            "key=",
            "pass=",
            "signature=",
            "../",
        ]
        .iter()
        .any(|p| lower.contains(p))
}

pub(super) fn public(item: &Item, scope: &str) -> Option<Value> {
    let clean = link(&item.url, item.imported)?;
    if item.key != clean.key
        || item.key.starts_with("s:")
        || clean.url != item.url
        || !safe(&item.title, 512)
    {
        return None;
    }
    let mut value = json!({"version":1,"scope":scope,"title":item.title,"url":clean.url});
    if !item.by.is_empty() && safe(&item.by, 256) {
        value["by"] = json!(item.by);
    }
    if let Some(saved) = item.saved {
        value["saved"] = json!(saved);
    }
    Some(value)
}

pub(super) fn publish(store: &mut Store, before: &Atlas, after: &Atlas) -> Result<(), String> {
    let user = &after.current;
    let scope = scope(user);
    let previous = before.spaces.get(user);
    let current = &after.active().rows;
    if let Some(space) = previous {
        for item in space.rows.values() {
            if !current.contains_key(&item.key) && public(item, &scope).is_some() {
                store.publish(MODULE, &id(user, &item.key), None)?;
            }
        }
    }
    for (key, item) in current {
        let old = previous.and_then(|s| s.rows.get(key));
        if old == Some(item) {
            continue;
        }
        if let Some(value) = public(item, &scope) {
            if old.and_then(|o| public(o, &scope)).as_ref() != Some(&value) {
                store.publish(MODULE, &id(user, key), Some(value))?;
            }
        }
    }
    Ok(())
}

fn read(change: &Change, user: &str, scope: &str, now: i64) -> Option<Item> {
    let v = &change.value;
    if v["version"] != 1 || v["scope"] != scope {
        return None;
    }
    let mut item = link(v["url"].as_str()?, now)?;
    if change.id != id(user, &item.key) || v["url"] != item.url || item.key.starts_with("s:") {
        return None;
    }
    let title = v["title"].as_str()?;
    if !safe(title, 512) || title.trim().is_empty() {
        return None;
    }
    if item.origin != Origin::Github {
        item.title = title.into();
    }
    if let Some(by) = v.get("by") {
        let by = by.as_str()?;
        if !safe(by, 256) {
            return None;
        }
        item.by = by.into();
    }
    if let Some(saved) = v.get("saved") {
        let date = date(saved.as_str()?)?;
        if saved != &date.to_string() {
            return None;
        }
        item.saved = Some(date);
    }
    Some(item)
}

/// Materialize only the active space. A remote deletion cannot destroy local annotations.
pub(super) fn apply(next: &mut Atlas, changes: &[Change], now: i64) -> usize {
    let user = next.current.clone();
    let scope = scope(&user);
    let rows = &mut next.edit().rows;
    let mut keys = if changes.iter().any(|c| c.deleted) {
        rows.keys()
            .map(|key| (id(&user, key), key.clone()))
            .collect()
    } else {
        HashMap::new()
    };
    let mut applied = 0;
    for c in changes.iter().filter(|c| c.module == MODULE) {
        if c.deleted && c.value.is_null() {
            if let Some(key) = keys.remove(&c.id) {
                if let Some(mut row) = rows.remove(&key) {
                    if !row.note.is_empty()
                        || !row.custom.is_empty()
                        || !row.topics.is_empty()
                        || row.watch
                    {
                        row.key = format!("past:{}", c.id);
                        row.missing = true;
                        let mut n = 0;
                        while rows.contains_key(&row.key) {
                            n += 1;
                            row.key = format!("past:{}-{n}", c.id);
                        }
                        rows.insert(row.key.clone(), row);
                    }
                    applied += 1;
                }
            }
        } else if let Some(item) = read(c, &user, &scope, now) {
            keys.insert(c.id.clone(), item.key.clone());
            if let Some(old) = rows.get_mut(&item.key) {
                old.title = item.title;
                old.by = item.by;
                old.saved = item.saved;
                old.url = item.url;
            } else {
                rows.insert(item.key.clone(), item);
            }
            applied += 1;
        }
    }
    applied
}
