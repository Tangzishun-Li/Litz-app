//! A revision belongs to one opaque object. A cursor only acknowledges durable pages.
//! No filesystem or UI objects cross into the HTTP worker.
use super::{
    schema::{self, KINDS},
    wire::{Fault, Keys, Receipt, Remote, Result, Row, Session},
};
use crate::shared::{Change, Store};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

pub(super) type Grants = BTreeMap<String, String>;
// A connection change invalidates music grants. Deserialize just the library's
// random local account ID. Never request the profile in the secret store.
#[derive(Deserialize)]
struct MusicState {
    db: MusicLibrary,
}
#[derive(Deserialize)]
struct MusicLibrary {
    nas_account: Option<String>,
}
pub(super) fn scope(store: &Store, module: &str) -> Option<String> {
    if !store.enabled(module) {
        return None;
    }
    match module {
        "feeds" | "interests" => store
            .get::<String>(&format!("{module}.sync.scope.v1"))
            .filter(|s| schema::hex(s, 64)),
        "music" => match store
            .get::<MusicState>("music.library.v1")
            .and_then(|state| state.db.nas_account)
        {
            Some(id) => schema::hex(&id, 32).then_some(id),
            None => Some("local".into()),
        },
        _ => Some("local".into()),
    }
}
#[derive(Default, Serialize, Deserialize)]
pub(super) struct Settings {
    pub grants: Grants,
    pub running: bool,
    pub device: String,
    pub vault: String,
}
impl Settings {
    pub fn active(&self, store: &Store) -> Grants {
        if !self.running || !store.enabled("sync") {
            return Grants::new();
        }
        KINDS
            .iter()
            .filter_map(|&(k, m, _)| {
                let s = scope(store, m)?;
                (self.grants.get(k) == Some(&s)).then(|| (k.into(), s))
            })
            .collect()
    }
    pub fn journal_key(&self) -> String {
        format!("sync.journal.v1.{}.{}", self.vault, self.device)
    }
}
#[derive(Default, Serialize, Deserialize)]
pub(super) struct Journal {
    // On a new account, rescan from zero. Per-object IDs are already account scoped.
    cursors: BTreeMap<String, u64>,
    scopes: Grants,
    bases: BTreeMap<String, u64>,
    interest_scopes: BTreeMap<String, String>,
    rss_set: String,
    pub conflicts: BTreeMap<String, Conflict>,
    retry: BTreeSet<String>,
    #[serde(default)]
    staged: BTreeMap<String, Staged>,
    pub last_ms: i64,
}
#[derive(Serialize, Deserialize)]
pub(super) struct Conflict {
    pub remote: Change,
    pub rev: u64,
}
// Keep the exact ciphertext and operation ID across an uncertain HTTP result.
// An edit made before the retry supersedes the payload, but a previous receipt
// is still our own revision and cannot overwrite that newer local edit.
#[derive(Serialize, Deserialize, Clone)]
struct Staged {
    stamp: String,
    row: Row,
    previous: Vec<String>,
}
pub(super) struct Plan {
    cursors: BTreeMap<String, u64>,
    writes: Vec<(Change, Staged)>,
    pub held: usize,
    more: bool,
    pub force: bool,
}
impl Plan {
    pub fn live_books(&self) -> Vec<String> {
        self.writes
            .iter()
            .filter_map(|(c, _)| live_book_id(c).map(str::to_owned))
            .collect()
    }
    pub fn count(&self) -> usize {
        self.writes.len()
    }
}
#[derive(Default)]
pub(super) struct Delivery {
    pub damaged: BTreeSet<String>,
    prior: Vec<(String, u64)>,
    sent: Vec<(Change, u64)>,
    remote: Vec<(u64, Change)>,
    cursors: BTreeMap<String, u64>,
    pub more: bool,
    pub held: usize,
}

// The reader owns publication rights. A missing key is a legacy host. An empty or
// malformed list publishes no live books. Inbound records may precede import of the book.
// Only a deliberate delete published by the module can create a tombstone.
fn live_book_id(c: &Change) -> Option<&str> {
    if c.module == "books" && !c.deleted {
        c.id.split_once('-').map(|(_, id)| id)
    } else {
        None
    }
}
fn allowed_books(store: &Store) -> Option<BTreeSet<String>> {
    store
        .get::<serde_json::Value>("books.sync.ids.v1")
        .map(|v| {
            serde_json::from_value::<Vec<String>>(v)
                .unwrap_or_default()
                .into_iter()
                .filter(|id| schema::hex(id, 32))
                .collect()
        })
}
pub(super) fn still_public(store: &Store, ids: &[String]) -> bool {
    ids.is_empty()
        || allowed_books(store).is_none_or(|allowed| ids.iter().all(|id| allowed.contains(id)))
}
struct Filter<'a> {
    grants: &'a Grants,
    feeds: BTreeSet<String>,
    books: Option<BTreeSet<String>>,
}
impl<'a> Filter<'a> {
    fn new(store: &Store, grants: &'a Grants) -> Self {
        let feeds = if grants.contains_key("read") || grants.contains_key("star") {
            store.get("feeds.sync.ids.v1").unwrap_or_default()
        } else {
            BTreeSet::new()
        };
        let books = if grants.contains_key("book") || grants.contains_key("position") {
            allowed_books(store)
        } else {
            None
        };
        Self {
            grants,
            feeds,
            books,
        }
    }
    fn outbound(&self, journal: &Journal, c: &Change) -> bool {
        self.allows(journal, c)
            && live_book_id(c)
                .is_none_or(|id| self.books.as_ref().is_none_or(|books| books.contains(id)))
    }
    fn allows(&self, journal: &Journal, c: &Change) -> bool {
        let Some(k) = schema::kind(c) else {
            return false;
        };
        let Some(scope) = self.grants.get(k) else {
            return false;
        };
        match k {
            "read" | "star" => self.feeds.contains(&c.id[5..]),
            "interest" if c.deleted => journal.interest_scopes.get(&c.id) == Some(scope),
            "interest" => c.value["scope"].as_str() == Some(scope.as_str()),
            _ => true,
        }
    }
}
fn same(c: &Change, other: &Change) -> bool {
    c.module == other.module
        && c.id == other.id
        && c.value == other.value
        && c.deleted == other.deleted
}
impl Journal {
    pub fn save(&self, store: &mut Store, key: &str) -> Result<()> {
        store
            .put(key, self)
            .and_then(|_| store.flush())
            .map_err(|_| Fault::Store)
    }
    pub fn recovered(&self) -> Self {
        // Space identity survives; revisions, ciphertext retries and device credentials do not.
        Self {
            interest_scopes: self.interest_scopes.clone(),
            ..Default::default()
        }
    }
    pub fn reset(&mut self) {
        self.bases.clear();
        self.cursors.clear();
        self.staged.clear();
        self.conflicts.clear();
        self.retry.clear();
    }
    pub fn plan(
        &mut self,
        store: &Store,
        grants: &Grants,
        mut force: bool,
        session: &Session,
    ) -> Result<Plan> {
        let keys = Keys::parse(&session.secret)?;
        let filter = Filter::new(store, grants);
        if grants.contains_key("read") || grants.contains_key("star") {
            let mut digest = ring::digest::Context::new(&ring::digest::SHA256);
            for id in &filter.feeds {
                digest.update(id.as_bytes())
            }
            let next = hex::encode(digest.finish());
            if next != self.rss_set {
                self.rss_set = next;
                self.cursors.remove("read");
                self.cursors.remove("star");
            }
        }
        let mut cursors = BTreeMap::new();
        for (k, s) in grants {
            if self.scopes.get(k) != Some(s) {
                self.scopes.insert(k.clone(), s.clone());
                self.cursors.remove(k);
            }
            if !self.cursors.contains_key(k) {
                force = true
            }
            cursors.insert(k.clone(), self.cursors.get(k).copied().unwrap_or(0));
        }

        let mut items: BTreeMap<String, Change> = store
            .pending()
            .into_iter()
            .map(|c| (c.id.clone(), c))
            .collect();
        // A fresh pairing has no server baseline, even when the old device had acks.
        // Use the locally registered snapshot, never private module state.
        for m in ["books", "music", "feeds", "interests"] {
            if !KINDS
                .iter()
                .any(|&(k, module, _)| module == m && grants.contains_key(k))
            {
                continue;
            }
            for c in store.snapshot(m) {
                if (!self.bases.contains_key(&c.id) && !c.deleted) || self.retry.contains(&c.id) {
                    items.entry(c.id.clone()).or_insert(c);
                }
            }
        }
        let mut writes = Vec::new();
        let mut held = 0;
        let mut more = false;
        for (id, c) in items {
            if !filter.outbound(self, &c) || self.conflicts.contains_key(&id) {
                continue;
            }
            if !schema::valid(&c)
                || serde_json::to_vec(&c).map_or(true, |bytes| bytes.len() > 49152 - 28)
            {
                held += 1;
                continue;
            }
            if writes.len() == 24 {
                more = true;
                break;
            }
            if let Some(scope) = c.value.get("scope").and_then(|s| s.as_str()) {
                self.interest_scopes.insert(id.clone(), scope.to_owned());
            }
            let stamp = hex::encode(ring::digest::digest(
                &ring::digest::SHA256,
                &serde_json::to_vec(&c).map_err(|_| Fault::Data)?,
            ));
            let base = self.bases.get(&id).copied().unwrap_or(0);
            if self
                .staged
                .get(&id)
                .is_none_or(|v| v.stamp != stamp || v.row.base != base)
            {
                let row = keys.seal(&session.vault, &c, base)?;
                let mut previous = Vec::new();
                if let Some(mut old) = self.staged.remove(&id).filter(|old| old.row.base == base) {
                    previous.push(old.row.op);
                    previous.append(&mut old.previous);
                    previous.truncate(8);
                }
                self.staged.insert(
                    id.clone(),
                    Staged {
                        stamp,
                        row,
                        previous,
                    },
                );
            }
            writes.push((c, self.staged[&id].clone()));
        }
        Ok(Plan {
            cursors,
            writes,
            held,
            more,
            force,
        })
    }
    pub fn apply(&mut self, store: &mut Store, grants: &Grants, d: Delivery) {
        let filter = Filter::new(store, grants);
        for (id, rev) in d.prior {
            self.staged.remove(&id);
            self.bases.insert(id.clone(), rev);
            self.retry.insert(id);
        }
        for (c, rev) in d.sent {
            if !filter.outbound(self, &c) {
                continue;
            }
            if let Some(s) = c.value.get("scope").and_then(|v| v.as_str()) {
                self.interest_scopes.insert(c.id.clone(), s.into());
            }
            self.bases.insert(c.id.clone(), rev);
            self.retry.remove(&c.id);
            self.staged.remove(&c.id);
            store.ack(&c);
        }
        let mut local = BTreeMap::new();
        for m in ["books", "music", "feeds", "interests"] {
            if d.remote.iter().any(|(_, c)| c.module == m) {
                for c in store.snapshot(m) {
                    local.insert(c.id.clone(), c);
                }
            }
        }
        for (rev, c) in d.remote {
            let id = c.id.clone();
            if !filter.allows(self, &c)
                || rev <= self.bases.get(&id).copied().unwrap_or(0)
                || self.conflicts.get(&id).is_some_and(|old| rev <= old.rev)
            {
                continue;
            }
            if let Some(s) = c.value.get("scope").and_then(|v| v.as_str()) {
                self.interest_scopes.insert(id.clone(), s.into());
            }
            self.staged.remove(&id);
            let existing = local.get(&id);
            if let Some(equal) = existing.filter(|here| same(here, &c)) {
                // This includes an accepted write whose HTTP response was lost.
                store.ack(equal);
            } else if self.retry.contains(&id)
                || (existing.is_some() && !self.bases.contains_key(&id))
                || !store.receive(c.clone())
            {
                self.conflicts.insert(id, Conflict { remote: c, rev });
                continue;
            }
            self.conflicts.remove(&id);
            self.retry.remove(&id);
            self.bases.insert(id.clone(), rev);
            local.insert(id, c);
        }
        self.cursors.extend(d.cursors);
        self.last_ms = crate::shared::now_ms();
    }
    pub fn idle(d: &Delivery) -> bool {
        d.cursors.is_empty() && d.prior.is_empty() && d.sent.is_empty() && d.remote.is_empty()
    }
    pub fn visible(&self, store: &Store, grants: &Grants) -> Vec<String> {
        let filter = Filter::new(store, grants);
        self.conflicts
            .iter()
            .filter(|(_, c)| {
                filter.allows(self, &c.remote)
                    && (c.remote.module != "books"
                        || filter.books.as_ref().is_none_or(|ids| {
                            c.remote
                                .id
                                .split_once('-')
                                .is_some_and(|(_, id)| ids.contains(id))
                        })
                        || store
                            .snapshot("books")
                            .iter()
                            .any(|local| local.id == c.remote.id && local.deleted))
            })
            .map(|(id, _)| id.clone())
            .collect()
    }
    pub fn resolve(
        &mut self,
        store: &mut Store,
        grants: &Grants,
        id: &str,
        use_remote: bool,
    ) -> Result<()> {
        let conflict = self.conflicts.get(id).ok_or(Fault::Data)?;
        let filter = Filter::new(store, grants);
        if !filter.allows(self, &conflict.remote) {
            return Err(Fault::Access);
        }
        if use_remote {
            if !store.accept_remote(conflict.remote.clone()) {
                return Err(Fault::Store);
            }
            self.retry.remove(id);
        } else {
            if !store
                .snapshot(&conflict.remote.module)
                .iter()
                .any(|c| c.id == id && filter.outbound(self, c))
            {
                return Err(Fault::Data);
            }
            self.retry.insert(id.to_owned());
        }
        self.bases.insert(id.to_owned(), conflict.rev);
        self.conflicts.remove(id);
        Ok(())
    }
}
pub(super) async fn exchange(remote: &Remote<'_>, plan: Plan) -> Result<Delivery> {
    let mut delivery = Delivery {
        held: plan.held,
        more: plan.more,
        ..Default::default()
    };
    if plan.writes.is_empty() && !plan.force && !remote.wait(&plan.cursors, 3).await? {
        return Ok(delivery);
    }
    for (c, item) in plan.writes {
        match remote.push(&item.row).await {
            Ok(Receipt::Sent(rev)) => delivery.sent.push((c, rev)),
            Ok(Receipt::Collision(rev, _, op)) if item.previous.contains(&op) => {
                delivery.prior.push((c.id, rev));
                delivery.more = true;
            }
            Ok(Receipt::Collision(rev, change, _)) => delivery.remote.push((rev, change)),
            Err(Fault::Data) => {
                delivery.damaged.insert(item.row.kind);
            }
            Err(e) => return Err(e),
        }
    }
    for (k, after) in plan.cursors {
        let page = match remote.pull(&k, after).await {
            Ok(page) => page,
            Err(Fault::Data) => {
                delivery.damaged.insert(k);
                continue;
            }
            Err(e) => return Err(e),
        };
        delivery.more |= page.more;
        delivery
            .cursors
            .insert(k, page.changes.last().map_or(after, |r| r.0));
        delivery.remote.extend(page.changes);
    }
    Ok(delivery)
}
