use super::*;
use crate::shared::{Change, Store};
use serde_json::{json, Value};
use std::{
    io::{BufRead, BufReader, Read},
    path::Path,
    process::{Child, Command as Process, Stdio},
};

fn list(title: &str) -> Value {
    json!({"version":1,"title":title,"songs":[]})
}
fn id() -> String {
    format!("playlist-{}", "5a".repeat(16))
}
fn hash(s: &str) -> String {
    hex::encode(ring::digest::digest(&ring::digest::SHA256, s.as_bytes()))
}

#[test]
fn defaults_off_and_account_switch_cannot_send() {
    let mut store = Store::memory();
    let mut page = SyncPage::default();
    page.progress(&mut store).unwrap();
    assert!(page.job.is_none() && !page.settings.running);
    let mut settings = Settings {
        running: true,
        ..Default::default()
    };
    let suffix = hash("synthetic-item");
    let scope = hash("synthetic-account");
    store.put("feeds.sync.scope.v1", &scope).unwrap();
    store.put("feeds.sync.ids.v1", &vec![&suffix]).unwrap();
    settings.grants.insert("read".to_owned(), scope.clone());
    store
        .publish(
            "feeds",
            &format!("read-{suffix}"),
            Some(json!({"version":1,"read":true})),
        )
        .unwrap();
    assert!(settings.active(&store).contains_key("read"));
    store.put("feeds.sync.scope.v1", &hash("second")).unwrap();
    assert!(settings.active(&store).is_empty());
    store.put("feeds.sync.scope.v1", &scope).unwrap();
    store.put("shell.disabled.v1", &vec!["feeds"]).unwrap();
    assert!(settings.active(&store).is_empty());
    assert_eq!(store.pending().len(), 1);
}

#[test]
fn new_selection_stays_empty_and_old_binding_is_display_only() {
    let mut page = SyncPage::default();
    assert!(page.server_grants.is_empty());
    assert!(page.recovery_grants.is_empty());
    let mut store = Store::memory();
    page.progress(&mut store).unwrap();
    assert!(page.server_grants.is_empty());
    assert!(page.recovery_grants.is_empty());
    let session = Session {
        root: "https://sync.example.invalid/litz-sync/v1/".into(),
        token: "A".repeat(43),
        vault: "01".repeat(16),
        device: "ab".repeat(8),
        owner: true,
        secret: wire::new_secret().unwrap(),
        grants: None,
    };
    let raw = serde_json::to_string(&session).unwrap();
    // A session on its own must not revive a missing device or vault binding.
    let mut incomplete = Store::memory();
    incomplete.set_secret(SECRET, Some(&raw)).unwrap();
    let outcome = SyncPage::default().load(&incomplete);
    assert!(matches!(outcome, Err(Fault::Store)));
    // Restore a complete legacy binding without enabling background sync.
    provision(&mut store, &raw, false).unwrap();
    let mut reopened = SyncPage::default();
    reopened.load(&store).unwrap();
    assert!(reopened.session.as_ref().unwrap().grants.is_none());
    assert!(reopened.server_grants.is_empty());
    assert!(reopened.recovery_grants.is_empty());
    // Clearing a draft never repopulates all nine kinds.
    reopened.server_grants.push("read".into());
    reopened.server_grants.clear();
    assert!(reopened.server_grants.is_empty());
}

#[tokio::test(flavor = "current_thread")]
async fn member_recovery_selects_grants_separately_and_preserves_state_on_rejection() {
    let server = Relay::start();
    let http = wire::client().unwrap();
    let secret = wire::new_secret().unwrap();
    let all: Vec<String> = schema::KINDS
        .iter()
        .map(|&(kind, _, _)| kind.to_owned())
        .collect();
    let owner = wire::pair_scoped(
        &http,
        server.root.clone(),
        server.first.clone(),
        secret.clone(),
        &all,
    )
    .await
    .unwrap();
    let remote = Remote::new(&http, &owner).unwrap();
    let invite = remote
        .invite_scoped(&vec!["read".to_owned()])
        .await
        .unwrap();
    let feed_scope = "a".repeat(64);
    let mut store = Store::memory();
    store.put("feeds.sync.scope.v1", &feed_scope).unwrap();
    store
        .publish("music", &id(), Some(list("恢复前本机修改")))
        .unwrap();
    let mut page = SyncPage::default();
    page.loaded = true;
    page.session = Some(owner.clone());
    page.settings = Settings {
        running: true,
        vault: owner.vault.clone(),
        device: owner.device.clone(),
        ..Default::default()
    };
    page.settings
        .grants
        .insert("read".into(), feed_scope.clone());
    page.server_grants = vec!["star".into()];
    page.code = invite.code.clone();
    assert!(page.recovery_grants.is_empty());

    page.start(
        &mut store,
        Command::PairScoped(
            server.root.clone(),
            invite.code.clone(),
            secret.clone(),
            page.recovery_grants.clone(),
        ),
    )
    .unwrap();
    let end = Instant::now() + Duration::from_secs(12);
    let failure = loop {
        match page.progress(&mut store) {
            Ok(()) => {
                assert!(
                    Instant::now() < end,
                    "empty recovery scope was not rejected"
                );
                thread::sleep(Duration::from_millis(15));
            }
            Err(error) => break error,
        }
    };
    assert_eq!(failure, Fault::Access);
    assert!(page.session.as_ref().unwrap().owner);
    assert!(page.settings.running);
    assert_eq!(
        page.settings.grants.get("read").map(String::as_str),
        Some(feed_scope.as_str())
    );
    assert_eq!(page.server_grants, vec!["star".to_string()]);
    assert!(page.recovery_grants.is_empty());
    assert_eq!(page.code, invite.code);
    assert_eq!(store.pending().len(), 1);

    page.recovery_grants = vec!["read".into()];
    page.start(
        &mut store,
        Command::PairScoped(
            server.root.clone(),
            invite.code.clone(),
            secret.clone(),
            page.recovery_grants.clone(),
        ),
    )
    .unwrap();
    let end = Instant::now() + Duration::from_secs(12);
    loop {
        page.progress(&mut store).unwrap();
        if page.job.is_none() && page.session.as_ref().is_some_and(|session| !session.owner) {
            break;
        }
        assert!(Instant::now() < end, "member recovery timed out");
        thread::sleep(Duration::from_millis(15));
    }
    let member = page.session.as_ref().unwrap();
    assert!(!member.owner);
    assert_eq!(member.grants, Some(vec!["read".into()]));
    assert!(page.recovery_grants.is_empty());
    assert!(page.server_grants.is_empty());
    assert!(!page.settings.running && page.settings.grants.is_empty());
    assert!(page.code.is_empty());
    assert_eq!(store.pending().len(), 1);
}

#[test]
fn daily_selection_is_bounded_by_current_device_grants_and_fails_closed() {
    let mut store = Store::memory();
    store.put("feeds.sync.scope.v1", &"a".repeat(64)).unwrap();
    store
        .put("interests.sync.scope.v1", &"b".repeat(64))
        .unwrap();
    let all: Grants = schema::KINDS
        .iter()
        .map(|&(kind, module, _)| (kind.to_owned(), engine::scope(&store, module).unwrap()))
        .collect();
    assert_eq!(all.len(), schema::KINDS.len());
    let keys = |grants: &Grants| {
        grants
            .keys()
            .cloned()
            .collect::<std::collections::BTreeSet<_>>()
    };
    let kinds = |list: &[&str]| {
        list.iter()
            .map(|kind| (*kind).to_owned())
            .collect::<std::collections::BTreeSet<_>>()
    };
    let base = Session {
        root: "https://sync.example.invalid/litz-sync/v1/".into(),
        token: "A".repeat(43),
        vault: "01".repeat(16),
        device: "ab".repeat(8),
        owner: true,
        secret: wire::new_secret().unwrap(),
        grants: Some(vec!["read".into(), "star".into(), "playlist".into()]),
    };
    let with_grants = |grants: Option<Vec<String>>| {
        let mut session = base.clone();
        session.grants = grants;
        session
    };
    let mut page = SyncPage::default();
    page.loaded = true;
    page.session = Some(with_grants(Some(vec![
        "read".into(),
        "star".into(),
        "playlist".into(),
    ])));
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = all.clone();
    store
        .publish("music", &id(), Some(list("保留本机内容")))
        .unwrap();
    let pending = store.pending().len();
    assert!(pending > 0);

    page.progress(&mut store).unwrap();
    assert_eq!(
        keys(&page.settings.grants),
        kinds(&["playlist", "read", "star"])
    );
    assert_eq!(page.staged, page.settings.grants);
    assert!(page.settings.running);
    assert_eq!(pending, store.pending().len());
    // Offline progress with the same cached restrictions never widens the selection.
    let cached = page.settings.grants.clone();
    page.progress(&mut store).unwrap();
    assert_eq!(cached, page.settings.grants);

    // Explicit empty grants disable and pause daily sync but keep local content.
    page.session = Some(with_grants(Some(vec![])));
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = all.clone();
    page.progress(&mut store).unwrap();
    assert!(page.settings.grants.is_empty());
    assert!(page.staged.is_empty());
    assert!(!page.settings.running);
    assert_eq!(pending, store.pending().len());

    // Legacy binding (None) keeps nine-kind compatibility, without auto-selecting a draft.
    page.session = Some(with_grants(None));
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = Grants::new();
    page.progress(&mut store).unwrap();
    assert_eq!(all, page.settings.grants);
    assert!(page.staged.is_empty());
    assert!(page.settings.running);

    // A refreshed device row tightening grants immediately removes stale selections.
    page.session = Some(with_grants(Some(vec!["read".into(), "playlist".into()])));
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = all.clone();
    page.progress(&mut store).unwrap();
    assert_eq!(keys(&page.settings.grants), kinds(&["playlist", "read"]));
    page.finish(
        &mut store,
        Output::Devices(vec![wire::Device {
            device: "ab".repeat(8),
            owner: true,
            grants: Some(vec!["star".into()]),
            legacy: false,
        }]),
    )
    .unwrap();
    assert_eq!(
        page.session.as_ref().unwrap().grants,
        Some(vec!["star".into()])
    );
    assert!(page.settings.grants.is_empty());
    assert!(page.staged.is_empty());
    assert!(!page.settings.running);
    let saved: Session = serde_json::from_str(&store.secret(SECRET).unwrap()).unwrap();
    assert_eq!(saved.grants, Some(vec!["star".into()]));
    assert_eq!(pending, store.pending().len());

    // Missing grant list on a non-legacy device row is unknown and fails closed.
    page.session = Some(with_grants(Some(vec!["read".into()])));
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = all.clone();
    page.finish(
        &mut store,
        Output::Devices(vec![wire::Device {
            device: "ab".repeat(8),
            owner: true,
            grants: None,
            legacy: false,
        }]),
    )
    .unwrap();
    assert_eq!(page.session.as_ref().unwrap().grants, Some(vec![]));
    assert!(page.settings.grants.is_empty());
    assert!(page.staged.is_empty());
    assert!(!page.settings.running);

    // Full nine explicit grants allow all available kinds; no auto-selection elsewhere.
    let every: Vec<String> = schema::KINDS
        .iter()
        .map(|&(kind, _, _)| kind.to_owned())
        .collect();
    page.session = Some(with_grants(Some(every)));
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = all.clone();
    page.progress(&mut store).unwrap();
    assert_eq!(all, page.settings.grants);
    assert_eq!(all, page.staged);
    assert!(page.settings.running);

    // A new paired account resets old drafts and never pre-selects new grants.
    page.settings.grants = all.clone();
    page.settings.running = true;
    page.staged = all.clone();
    page.finish(
        &mut store,
        Output::Paired(with_grants(Some(vec!["book".into()]))),
    )
    .unwrap();
    assert!(page.settings.grants.is_empty());
    assert!(page.staged.is_empty());
    assert!(!page.settings.running);
    assert!(page.server_grants.is_empty());
    assert_eq!(
        page.session.as_ref().unwrap().grants,
        Some(vec!["book".into()])
    );
    assert_eq!(pending, store.pending().len());
}

#[tokio::test(flavor = "current_thread")]
async fn requests_outside_session_grants_are_rejected_before_network() {
    let http = wire::client().unwrap();
    let session = Session {
        root: "https://sync.example.invalid/litz-sync/v1/".into(),
        token: "A".repeat(43),
        vault: "01".repeat(16),
        device: "ab".repeat(8),
        owner: false,
        secret: wire::new_secret().unwrap(),
        grants: Some(vec!["read".into()]),
    };
    assert!(session.allows("read"));
    assert!(!session.allows("star"));
    let remote = Remote::new(&http, &session).unwrap();
    let mut cursors = std::collections::BTreeMap::new();
    cursors.insert("star".into(), 0);
    assert_eq!(remote.wait(&cursors, 0).await, Err(Fault::Grant));
    assert_eq!(remote.pull("star", 0).await.err(), Some(Fault::Grant));
    let row: wire::Row = serde_json::from_value(json!({
        "kind":"star","key":"aa".repeat(32),"op":"ff".repeat(16),"base":0,
        "box":"AAECAwQFBgcICQoLPCC_f-ff4GvhIO7n2JoMQLa3slXFGmodDQbQ5CgINdM0cZudmqAn-UHFSoy95h1ZzHVC4DWyyrxW8k5GdZDX1MEL9krj4RZRLGSbXNyjLIxd5qwWEwdxUpuc8r8d3Jv7qpQsg4Z7szjoeUzBIRpPXYBWTomXrFH2KN1t72d25ugzwuVOIz9q-yrNatJStCuxFM64aEhss6gs1di-ml5b536U5HAipQ"
    })).unwrap();
    assert_eq!(remote.push(&row).await.err(), Some(Fault::Grant));
}

#[test]
fn rejects_credentials_and_unsafe_transport() {
    for s in [
        "https://user:pass@example.invalid",
        "https://example.invalid?token=a",
        "http://example.invalid",
        "https://example.invalid/pulse-edge",
        "https://example.invalid/#key",
    ] {
        assert!(wire::endpoint(s).is_err());
    }
    assert_eq!(
        wire::endpoint("https://example.invalid").unwrap(),
        "https://example.invalid/litz-sync/v1/"
    );
    for title in [
        "C:/books/synthetic",
        " /tmp/file",
        "../book",
        "token = a",
        "Authorization: Basic test",
        "file:thing",
        "https://example.invalid",
    ] {
        assert!(!schema::valid(&Change {
            module: "music".into(),
            id: id(),
            value: list(title),
            deleted: false,
            modified_ms: 10
        }));
    }
    let mut value = list("ok");
    value["cookie"] = json!("forbidden");
    assert!(!schema::valid(&Change {
        module: "music".into(),
        id: id(),
        value,
        deleted: false,
        modified_ms: 10
    }));
}

#[test]
fn android_and_python_vector_and_tamper() {
    // Public synthetic fixture: bytes 0..63, nonce 0..11, produced independently by Python AESGCM.
    let key = wire::Keys::parse(
        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0-Pw",
    )
    .unwrap();
    assert_eq!(
        key.check(),
        "3deab448d40eef4a6c637504a9c3524884125887737a1c40e114030a82c7d50c"
    );
    let vault = "01".repeat(16);
    let mut row:wire::Row=serde_json::from_value(json!({
        "kind":"playlist","key":"b1feeb06b2613d2776665fccc2bf46354154581eed5d57c3c01c3b2fd2e17751","op":"f".repeat(32),"base":7,"rev":8,
        "box":"AAECAwQFBgcICQoLPCC_f-ff4GvhIO7n2JoMQLa3slXFGmodDQbQ5CgINdM0cZudmqAn-UHFSoy95h1ZzHVC4DWyyrxW8k5GdZDX1MEL9krj4RZRLGSbXNyjLIxd5qwWEwdxUpuc8r8d3Jv7qpQsg4Z7szjoeUzBIRpPXYBWTomXrFH2KN1t72d25ugzwuVOIz9q-yrNatJStCuxFM64aEhss6gs1di-ml5b536U5HAipQ"
    })).unwrap();
    let c = key.open(&vault, "playlist", &row).unwrap();
    assert_eq!(c.value, list("合成列表"));
    assert_eq!(c.id, id());
    assert_eq!(c.modified_ms, 1700000000123);
    assert!(key.open(&"02".repeat(16), "playlist", &row).is_err());
    row.base = 6;
    assert!(key.open(&vault, "playlist", &row).is_err());
    row.base = 7;
    row.body.replace_range(20..21, "-");
    assert!(key.open(&vault, "playlist", &row).is_err());
    let mut sealed = key.seal(&vault, &c, 8).unwrap();
    assert!(!serde_json::to_string(&sealed).unwrap().contains("合成列表"));
    sealed.rev = 10;
    assert_eq!(key.open(&vault, "playlist", &sealed).unwrap(), c);
}

// Exercise the actual WSGI service on an ephemeral loopback port. No local
// profile, listening LAN adapter, cert store or user-provided URL is involved.
struct Relay {
    child: Child,
    _dir: tempfile::TempDir,
    root: String,
    first: String,
}
impl Drop for Relay {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
impl Relay {
    fn start() -> Self {
        let source = Path::new(file!()).canonicalize().unwrap();
        let dir = source.ancestors().nth(5).unwrap().join("selfhost/sync");
        let temp = tempfile::tempdir().unwrap();
        let child = Process::new(if cfg!(windows) { "python" } else { "python3" })
            .current_dir(dir)
            .args([
                "-B",
                "-c",
                r#"import sys, relay
s=relay.local_server(sys.argv[1],0)
print(s.server_port,s.get_app().store.owner_code()['code'],flush=True)
s.serve_forever()"#,
            ])
            .arg(temp.path().join("state"))
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        // Install Drop before touching the pipe, including the timeout and panic paths.
        let mut relay = Self {
            child,
            _dir: temp,
            root: String::new(),
            first: String::new(),
        };
        let stdout = relay.child.stdout.take().unwrap();
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let mut line = String::new();
            let result = BufReader::new(stdout.take(128)).read_line(&mut line);
            let _ = tx.send(result.map(|_| line));
        });
        let line = rx
            .recv_timeout(std::time::Duration::from_secs(12))
            .expect("test relay startup timed out")
            .expect("could not read test relay startup");
        assert!(line.ends_with('\n'), "incomplete test relay startup");
        let (port, code) = line
            .trim()
            .split_once(' ')
            .expect("test relay did not start");
        assert!(wire::valid_code(code) && code.starts_with("O-"));
        relay.root = format!("http://127.0.0.1:{}/", port.parse::<u16>().unwrap());
        relay.first = code.into();
        relay
    }
}
struct Client {
    session: Session,
    store: Store,
    journal: Journal,
    grants: Grants,
}
impl Client {
    fn new(session: Session) -> Self {
        let mut store = Store::memory();
        let feed = hash("test-account");
        store.put("feeds.sync.scope.v1", &feed).unwrap();
        store
            .put("feeds.sync.ids.v1", &vec![hash("entry")])
            .unwrap();
        store.put("interests.sync.scope.v1", &hash("")).unwrap();
        let grants = schema::KINDS
            .iter()
            .map(|&(k, m, _)| (k.into(), engine::scope(&store, m).unwrap()))
            .collect();
        Self {
            session,
            store,
            journal: Journal::default(),
            grants,
        }
    }
    fn edit(&mut self, title: &str) {
        self.store
            .publish("music", &id(), Some(list(title)))
            .unwrap()
    }
    fn title(&self) -> String {
        self.store
            .snapshot("music")
            .into_iter()
            .find(|c| c.id == id())
            .unwrap()
            .value["title"]
            .as_str()
            .unwrap()
            .to_owned()
    }
    async fn run(&mut self, http: &reqwest::Client, drop_reply: bool) -> Result<()> {
        let plan = self
            .journal
            .plan(&self.store, &self.grants, true, &self.session)?;
        self.journal.save(&mut self.store, "test")?;
        let remote = Remote::new(http, &self.session)?;
        let delivery = engine::exchange(&remote, plan).await?;
        assert!(delivery.damaged.is_empty() && delivery.held == 0);
        if drop_reply {
            self.journal = self.store.get("test").unwrap();
        } else {
            self.journal.apply(&mut self.store, &self.grants, delivery);
        }
        Ok(())
    }
}
#[tokio::test(flavor = "current_thread")]
async fn real_relay_three_devices_nine_kinds_conflict_lost_ack_and_revoke() {
    let server = Relay::start();
    let http = wire::client().unwrap();
    let secret = wire::new_secret().unwrap();
    let owner = wire::pair(
        &http,
        server.root.clone(),
        server.first.clone(),
        secret.clone(),
    )
    .await
    .unwrap();
    let admin = Remote::new(&http, &owner).unwrap();
    assert!(matches!(
        wire::pair(
            &http,
            server.root.clone(),
            server.first.clone(),
            secret.clone()
        )
        .await,
        Err(Fault::PairCode)
    ));
    let ticket = admin.invite().await.unwrap();
    assert!(matches!(
        wire::pair(
            &http,
            server.root.clone(),
            ticket.code.clone(),
            wire::new_secret().unwrap()
        )
        .await,
        Err(Fault::Access)
    ));
    let second = wire::pair(&http, server.root.clone(), ticket.code, secret.clone())
        .await
        .unwrap();
    let third = wire::pair(
        &http,
        server.root.clone(),
        admin.invite().await.unwrap().code,
        secret,
    )
    .await
    .unwrap();
    assert_eq!(admin.devices().await.unwrap().len(), 3);
    let mut a = Client::new(owner.clone());
    let mut b = Client::new(second);
    let mut c = Client::new(third);
    let book = "a".repeat(32);
    let song =
        json!({"kind":"local","title":"合成录音","artist":"乐手","album":"专辑","seconds":10});
    for (m, id, value) in [
        (
            "books",
            format!("book-{book}"),
            json!({"version":1,"title":"合成书","author":"作者","kind":"EPUB","favorite":true}),
        ),
        (
            "books",
            format!("position-{book}"),
            json!({"version":1,"page":1,"offset":30,"section":"a/b.xhtml","percent":4,"finished":false}),
        ),
        ("music", id(), list("第一版")),
        (
            "music",
            format!(
                "history-{}",
                &hash("local\0合成录音\0乐手\0专辑\010\0\0")[..32]
            ),
            json!({"version":1,"song":song,"playedAt":1000}),
        ),
        (
            "music",
            "queue".into(),
            json!({"version":1,"position":333,"mode":"ORDERED","index":1,"songs":[song,song]}),
        ),
        (
            "music",
            "favorites".into(),
            json!({"version":1,"songs":[song]}),
        ),
        (
            "feeds",
            format!("read-{}", hash("entry")),
            json!({"version":1,"read":true}),
        ),
        (
            "feeds",
            format!("star-{}", hash("entry")),
            json!({"version":1,"starred":false}),
        ),
        (
            "interests",
            format!("interest-{}", hash("\ng:sample/test")),
            json!({"version":1,"scope":hash(""),"title":"sample/test","url":"https://github.com/sample/test"}),
        ),
    ] {
        a.store.publish(m, &id, Some(value)).unwrap();
    }
    a.run(&http, true).await.unwrap();
    a.run(&http, false).await.unwrap();
    assert!(a.store.pending().is_empty());
    b.run(&http, false).await.unwrap();
    c.run(&http, false).await.unwrap();
    for (m, n) in [("books", 2), ("music", 4), ("feeds", 2), ("interests", 1)] {
        assert_eq!(b.store.take_incoming(m).len(), n);
        assert_eq!(c.store.take_incoming(m).len(), n);
    }
    // A goes offline, B commits and C races B with a stale base.
    b.edit("离线期间的更新");
    c.edit("冲突副本");
    b.run(&http, false).await.unwrap();
    c.run(&http, false).await.unwrap();
    assert_eq!(c.title(), "冲突副本");
    assert_eq!(c.journal.conflicts.len(), 1);
    c.journal
        .resolve(&mut c.store, &c.grants, &id(), false)
        .unwrap();
    c.run(&http, false).await.unwrap();
    a.run(&http, false).await.unwrap();
    assert_eq!(a.title(), "冲突副本");
    b.edit("本机尚未确认");
    b.run(&http, false).await.unwrap();
    b.journal
        .resolve(&mut b.store, &b.grants, &id(), true)
        .unwrap();
    assert_eq!(b.title(), "冲突副本");
    assert!(b.store.pending().is_empty());
    // A failed acknowledgement plus a newer edit must not conflict with ourselves.
    c.edit("提交后断线");
    c.run(&http, true).await.unwrap();
    c.store.publish("music", &id(), None).unwrap();
    c.run(&http, false).await.unwrap();
    c.run(&http, false).await.unwrap();
    assert!(c.journal.conflicts.is_empty() && c.store.pending().is_empty());
    a.run(&http, false).await.unwrap();
    assert!(a
        .store
        .snapshot("music")
        .iter()
        .any(|row| row.id == id() && row.deleted));
    admin.revoke(&b.session.device).await.unwrap();
    assert_eq!(b.run(&http, false).await, Err(Fault::Credentials));
    assert!(Fault::Credentials.message().contains("服务恢复后重新配对"));
    assert!(Fault::Credentials.message().contains("保留同步密钥"));
    assert!(Fault::TooLarge.message().contains("手动分成"));
    c.run(&http, false).await.unwrap();
    assert_eq!(admin.devices().await.unwrap().len(), 2);
}

#[test]
fn small_window_has_a_usable_page_and_no_work_without_consent() {
    let mut store = Store::memory();
    let mut page = SyncPage::default();
    let ctx = egui::Context::default();
    let input = egui::RawInput {
        screen_rect: Some(egui::Rect::from_min_size(
            egui::Pos2::ZERO,
            egui::vec2(360., 500.),
        )),
        ..Default::default()
    };
    let out = ctx.run(input, |ctx| {
        let mut cx = Context {
            store: &mut store,
            navigate: None,
            notice: None,
            query: "",
        };
        page.tick(ctx, &mut cx);
        egui::CentralPanel::default().show(ctx, |ui| page.ui(ui, &mut cx));
    });
    assert!(!out.shapes.is_empty());
    assert!(page.job.is_none() && !page.back());
}

#[test]
fn desktop_pairing_columns_stack_without_enabling_sync_or_revealing_secrets() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut page = SyncPage {
        key: "synthetic-private-key".to_owned(),
        code: "synthetic-private-code".to_owned(),
        ..Default::default()
    };
    for (width, split) in [(360., false), (1180., true)] {
        let out = ctx.run(
            egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(width, 1800.),
                )),
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    page.pair_form(ui, &mut store).unwrap();
                });
            },
        );
        let mut positions = std::collections::HashMap::new();
        for item in out.shapes {
            if let egui::Shape::Text(t) = item.shape {
                let label = t.galley.text();
                assert!(!label.contains("synthetic-private"));
                positions.insert(label.to_owned(), t.pos);
            }
        }
        let start = positions["首台设备"];
        let access = positions["授权与密钥"];
        if split {
            assert!(access.x > start.x + 350. && (access.y - start.y).abs() < 1.);
        } else {
            assert!(access.y > start.y && (access.x - start.x).abs() < 1.);
        }
        assert!(page.job.is_none() && page.server_grants.is_empty());
        assert!(!page.settings.running && !page.saved && !page.reveal);
    }
}

#[test]
fn ctrl_z_cannot_restore_the_previous_pairing_key_or_lan_capability() {
    use egui::{Event, Key, Modifiers, TextEdit};
    let ctx = egui::Context::default();
    for (salt, password) in [
        ("address", false),
        ("code", true),
        ("key", true),
        ("shown", false),
        ("lan", true),
    ] {
        let id = egui::Id::new(salt);
        let mut value = String::new();
        let frame = |value: &mut String, events: Vec<Event>| {
            let input = egui::RawInput {
                events,
                ..Default::default()
            };
            let _ = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    private_edit(ui, TextEdit::singleline(value).id(id).password(password))
                        .request_focus();
                });
            });
        };
        frame(&mut value, vec![]);
        frame(
            &mut value,
            vec![Event::Paste("synthetic-first-account".to_owned())],
        );
        assert_eq!(value, "synthetic-first-account");
        let state = TextEdit::load_state(&ctx, id).unwrap();
        let empty = (
            egui::text::CCursorRange::one(Default::default()),
            String::new(),
        );
        assert!(!state.undoer().has_undo(&empty));
        assert!(!state.undoer().has_redo(&empty));
        assert!(!state.undoer().is_in_flux());
        value.clear();
        frame(
            &mut value,
            vec![Event::Key {
                key: Key::Z,
                physical_key: None,
                pressed: true,
                repeat: false,
                modifiers: Modifiers {
                    ctrl: true,
                    command: true,
                    ..Default::default()
                },
            }],
        );
        assert!(value.is_empty());
    }
}

#[test]
fn changing_nas_connection_pauses_only_music_without_looking_up_credentials() {
    let mut store = Store::memory();
    let mut settings = Settings {
        running: true,
        ..Default::default()
    };
    settings.grants.insert("playlist".into(), "local".into());
    settings.grants.insert("position".into(), "local".into());
    assert_eq!(settings.active(&store).len(), 2);
    store
        .put(
            "music.library.v1",
            &json!({"db":{"nas_account":"5a".repeat(16)}}),
        )
        .unwrap();
    assert!(settings.active(&store).contains_key("position"));
    assert!(!settings.active(&store).contains_key("playlist"));
}

fn pump(page: &mut SyncPage, store: &mut Store, until: impl Fn(&SyncPage, &Store) -> bool) {
    let end = Instant::now() + Duration::from_secs(12);
    while !until(page, store) {
        page.progress(store).unwrap();
        assert!(Instant::now() < end, "foreground round failed to converge");
        thread::sleep(Duration::from_millis(15));
    }
}

#[test]
fn native_scheduler_stays_private_until_opt_in_wakes_on_change_and_stops_with_module() {
    let relay = Relay::start();
    let mut a = SyncPage::default();
    let mut b = SyncPage::default();
    let mut left = Store::memory();
    let mut right = Store::memory();
    let key = wire::new_secret().unwrap();
    left.publish("music", &id(), Some(list("队列修改")))
        .unwrap();
    let book = format!("book-{}", "c".repeat(32));
    left.publish(
        "books",
        &book,
        Some(json!({"version":1,"title":"未授权","author":"","kind":"TXT","favorite":false})),
    )
    .unwrap();
    a.progress(&mut left).unwrap();
    a.start(
        &mut left,
        Command::Pair(relay.root.clone(), relay.first.clone(), key.clone()),
    )
    .unwrap();
    pump(&mut a, &mut left, |p, _| p.session.is_some());
    assert!(!a.settings.running && a.job.is_none());
    assert_eq!(left.pending().len(), 2);
    a.start(&mut left, Command::Invite).unwrap();
    pump(&mut a, &mut left, |p, _| p.invite.is_some());
    b.progress(&mut right).unwrap();
    b.start(
        &mut right,
        Command::Pair(relay.root.clone(), a.invite.take().unwrap().code, key),
    )
    .unwrap();
    pump(&mut b, &mut right, |p, _| p.session.is_some());
    for (p, s) in [(&mut a, &mut left), (&mut b, &mut right)] {
        p.settings.grants.insert("playlist".into(), "local".into());
        p.settings.running = true;
        p.save(s).unwrap();
    }
    pump(&mut b, &mut right, |p, _| {
        p.journal.last_ms > 0 && p.job.is_none()
    });
    assert!(right.snapshot("music").is_empty());
    // B is now waiting in the multi-kind wait endpoint.
    pump(&mut b, &mut right, |p, _| p.job.is_some());
    pump(&mut a, &mut left, |_, s| s.pending().len() == 1);
    pump(&mut b, &mut right, |_, s| !s.snapshot("music").is_empty());
    assert_eq!(right.take_incoming("music").len(), 1);
    assert!(right.snapshot("books").is_empty());
    assert_eq!(left.pending()[0].id, book);
    let mut restart = SyncPage::default();
    restart.progress(&mut right).unwrap();
    assert!(restart.job.is_some());
    right.put("shell.disabled.v1", &vec!["music"]).unwrap();
    restart.progress(&mut right).unwrap();
    assert!(restart.job.is_none() && restart.settings.grants.is_empty());
    let old = restart.session.as_ref().unwrap().clone();
    let mut changed = old.clone();
    changed.vault = "00".repeat(16);
    assert!(matches!(
        restart.finish(&mut right, Output::Paired(changed)),
        Err(Fault::Recovery)
    ));
    assert_eq!(restart.settings.device, old.device);
}

#[test]
fn owner_import_is_exactly_two_lines_never_a_url_with_credentials() {
    let url = "https://sync.example.invalid:8443/litz-sync/v1/";
    let code = format!("O-{}", "A".repeat(26));
    for sep in ["\r\n", "\n"] {
        for end in ["", sep] {
            let (root, actual) = wire::initial_pair(&format!("{url}{sep}{code}{end}")).unwrap();
            assert_eq!(root, url);
            assert_eq!(actual, code);
        }
    }
    for other in [
        format!("{url}\n{code}\nsecret"),
        format!("{url}\n{code}\n\n"),
        format!("{url}\n{code} "),
        format!("{url}\n{}", code.replace("O-", "M-")),
        format!("{url}\n{}", code.replace("O-", "R-")),
        format!("{url}\n{}", code.replace("A", "1")),
        format!("http://127.0.0.1/litz-sync/v1/\n{code}"),
        format!("https://sync.example.invalid/\n{code}"),
        format!("https://sync.example.invalid/else/../litz-sync/v1/\n{code}"),
        format!("https://user@sync.example.invalid/litz-sync/v1/\n{code}"),
        format!("https://sync.example.invalid:0/litz-sync/v1/\n{code}"),
        format!("{url}?code={code}\n{code}"),
        format!("{url}#code\n{code}"),
    ] {
        assert!(wire::initial_pair(&other).is_err())
    }
}

#[test]
fn pasting_a_ticket_prefills_but_does_not_connect_or_reuse_a_key() {
    let ctx = egui::Context::default();
    let id = egui::Id::new("sync.initial.v1");
    let mut page = SyncPage {
        saved: true,
        key: "synthetic-old-key".into(),
        ..Default::default()
    };
    let mut store = Store::memory();
    let code = format!("O-{}", "A".repeat(26));
    let root = "https://sync.example.invalid/litz-sync/v1/";
    for events in [
        vec![],
        vec![egui::Event::Paste(format!("{root}\r\n{code}\r\n"))],
    ] {
        let input = egui::RawInput {
            events,
            ..Default::default()
        };
        let _ = ctx.run(input, |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| {
                page.pair_form(ui, &mut store).unwrap();
                ctx.memory_mut(|m| m.request_focus(id));
            });
        });
    }
    assert_eq!(page.root, root);
    assert_eq!(page.code, code);
    assert!(wire::Keys::parse(&page.key).is_ok());
    assert!(!page.saved && !page.reveal && page.initial_input.is_empty());
    assert!(page.job.is_none() && page.session.is_none() && store.secret(SECRET).is_none());
    let field = egui::TextEdit::load_state(&ctx, id).unwrap();
    let empty = (
        egui::text::CCursorRange::one(Default::default()),
        String::new(),
    );
    assert!(!field.undoer().has_undo(&empty) && !field.undoer().has_redo(&empty));
}

#[tokio::test(flavor = "current_thread")]
async fn reader_allowlist_covers_initial_snapshot_retry_and_explicit_removal_but_not_incoming() {
    let relay = Relay::start();
    let http = wire::client().unwrap();
    let key = wire::new_secret().unwrap();
    let owner = wire::pair(&http, relay.root.clone(), relay.first.clone(), key.clone())
        .await
        .unwrap();
    let admin = Remote::new(&http, &owner).unwrap();
    let second = wire::pair(
        &http,
        relay.root.clone(),
        admin.invite().await.unwrap().code,
        key,
    )
    .await
    .unwrap();
    let mut a = Client::new(owner.clone());
    let mut b = Client::new(second);
    let book = "01".repeat(16);
    let private = "02".repeat(16);
    let title = |s: &str| json!({"version":1,"title":s,"author":"","kind":"TXT","favorite":false});
    let position =
        json!({"version":1,"page":0,"section":"txt-data","offset":8,"percent":4,"finished":false});
    for id in [&book, &private] {
        a.store
            .publish("books", &format!("book-{id}"), Some(title("合成资料")))
            .unwrap();
        a.store
            .publish("books", &format!("position-{id}"), Some(position.clone()))
            .unwrap();
    }
    for c in a.store.pending() {
        a.store.ack(&c)
    }
    let plan = a
        .journal
        .plan(&a.store, &a.grants, true, &a.session)
        .unwrap();
    assert_eq!(plan.count(), 4); // legacy host
    a.store.put("books.sync.ids.v1", &vec![&book]).unwrap();
    assert!(!engine::still_public(&a.store, &plan.live_books()));
    // Archived book has a previously staged ciphertext and a subsequent local edit.
    a.store
        .publish("books", &format!("book-{private}"), Some(title("已归档")))
        .unwrap();
    b.store
        .put("books.sync.ids.v1", &Vec::<String>::new())
        .unwrap();
    a.run(&http, false).await.unwrap();
    b.run(&http, false).await.unwrap();
    let received = b.store.take_incoming("books");
    assert_eq!(received.len(), 2);
    assert!(received.iter().all(|c| c.id.ends_with(&book)));
    a.store
        .put("books.sync.ids.v1", &Vec::<String>::new())
        .unwrap();
    a.store
        .publish("books", &format!("book-{book}"), Some(title("不应上传")))
        .unwrap();
    a.run(&http, false).await.unwrap();
    assert_eq!(
        admin.pull("book", 0).await.unwrap().changes[0].1.value,
        title("合成资料")
    );
    a.store
        .publish("books", &format!("book-{book}"), None)
        .unwrap();
    a.run(&http, false).await.unwrap();
    assert!(admin.pull("book", 0).await.unwrap().changes[0].1.deleted);
    assert_eq!(admin.pull("position", 0).await.unwrap().changes.len(), 1);
}
