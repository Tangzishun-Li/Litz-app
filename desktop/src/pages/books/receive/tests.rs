use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::{aead, agreement, hkdf, rand::SystemRandom};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    cell::{Cell, RefCell},
    io::{Cursor, Write},
};
use transport::BLOCK;

fn zip(name: &str, data: &[u8]) -> Vec<u8> {
    let mut writer = zip::ZipWriter::new(Cursor::new(Vec::new()));
    let options =
        zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored);
    writer.start_file(name, options).unwrap();
    writer.write_all(data).unwrap();
    writer.finish().unwrap().into_inner()
}

fn encrypt(key: &[u8], iv: [u8; 12], aad: &[u8], data: &[u8]) -> Vec<u8> {
    let mut output = data.to_vec();
    aead::LessSafeKey::new(aead::UnboundKey::new(&aead::AES_256_GCM, key).unwrap())
        .seal_in_place_append_tag(
            aead::Nonce::assume_unique_for_key(iv),
            aead::Aad::from(aad),
            &mut output,
        )
        .unwrap();
    output
}

// Same nested archive and mandatory authenticated EOF as LibraryBooks.saveOriginal.
fn archive(plain: &[u8], name: &str, complete: bool) -> Vec<u8> {
    let inner = zip(name, plain);
    let mut header = [7u8; 32];
    header[..8].copy_from_slice(b"LITZBAK1");
    let mut bytes = header.to_vec();
    for (index, block) in inner
        .chunks(256 * 1024)
        .chain(std::iter::once(&[][..]))
        .enumerate()
    {
        if block.is_empty() && !complete {
            break;
        }
        let mut iv = [7; 12];
        iv[8..].copy_from_slice(&(index as u32).to_be_bytes());
        let mut aad = header.to_vec();
        aad.extend_from_slice(&(index as u32).to_be_bytes());
        let length = (block.len() as u32).to_be_bytes();
        aad.extend_from_slice(&length);
        bytes.extend_from_slice(&length);
        bytes.extend_from_slice(&encrypt(&[5; 32], iv, &aad, block));
    }
    zip("litz-v1.enc", &bytes)
}

struct Fixture {
    device: String,
    registration: RefCell<Value>,
    server_ms: Cell<i64>,
    expires: Cell<i64>,
    approved: RefCell<Option<Value>>,
    data: Vec<u8>,
    plain: Vec<u8>,
    requests: RefCell<Vec<usize>>,
    interrupt: Cell<bool>,
    corrupt: Cell<bool>,
    cancel_on_reply: Cell<bool>,
    deny_finish: Cell<bool>,
}

impl Fixture {
    fn new(device: &str, large: bool) -> Self {
        let plain = "甲的合成阅读内容。\n"
            .repeat(if large { 25000 } else { 4 })
            .into_bytes();
        Self {
            device: device.repeat(16),
            registration: RefCell::new(Value::Null),
            server_ms: Cell::new(1_800_000_000_000),
            expires: Cell::new(1_800_001_800),
            approved: RefCell::new(None),
            data: archive(&plain, "original", true),
            plain,
            requests: RefCell::new(Vec::new()),
            interrupt: Cell::new(false),
            corrupt: Cell::new(false),
            cancel_on_reply: Cell::new(false),
            deny_finish: Cell::new(false),
        }
    }

    fn approve(&self, ext: &str) {
        let reg = self.registration.borrow();
        let secret =
            agreement::EphemeralPrivateKey::generate(&agreement::ECDH_P256, &SystemRandom::new())
                .unwrap();
        let peer = STANDARD.encode(secret.compute_public_key().unwrap().as_ref());
        let recipient = STANDARD.decode(reg["public"].as_str().unwrap()).unwrap();
        let public = agreement::UnparsedPublicKey::new(&agreement::ECDH_P256, recipient);
        let blob = digest(&self.data);
        let aad = format!(
            "litz-desktop-book-v1\n{}\n{}\n{}\n{}\n{}\n{}\n{}",
            self.device,
            reg["session"].as_str().unwrap(),
            reg["expires"],
            reg["public"].as_str().unwrap(),
            peer,
            blob,
            self.data.len()
        );
        let iv = [2; 12];
        let mut material = [0; 32];
        agreement::agree_ephemeral(secret, &public, |shared| {
            hkdf::Salt::new(hkdf::HKDF_SHA256, &iv)
                .extract(shared)
                .expand(&[aad.as_bytes()], hkdf::HKDF_SHA256)
                .unwrap()
                .fill(&mut material)
                .unwrap()
        })
        .unwrap();
        let fields = json!({
            "key":STANDARD.encode([5;32]), "hash":digest(&self.plain),
            "length":self.plain.len(), "title":"甲", "ext":ext
        });
        let sealed = encrypt(&material, iv, aad.as_bytes(), fields.to_string().as_bytes());
        *self.approved.borrow_mut() = Some(json!({
            "blob":blob, "size":self.data.len(), "peer":peer,
            "nonce":STANDARD.encode(iv), "box":STANDARD.encode(sealed)
        }));
    }
}

impl Api for Fixture {
    fn post(&self, action: &str, body: &Value, cancel: &Cancel) -> Result<Vec<u8>, String> {
        cancel.check()?;
        let mut reg = self.registration.borrow_mut();
        if action != "request" && (reg.is_null() || reg["session"] != body["session"]) {
            return Err(E_DENIED.into());
        }
        let reply = match action {
            "request" => {
                *reg = json!({"v":1, "public":body["public"], "session":self.device.repeat(2),
                              "device":self.device, "expires":self.expires.get(),
                              "serverTimeMs":self.server_ms.get()});
                reg.clone()
            }
            "list" => {
                let mut result = reg.clone();
                result["serverTimeMs"] = json!(self.server_ms.get());
                result["books"] = Value::Array(self.approved.borrow().iter().cloned().collect());
                result
            }
            "chunk" => {
                let index = body["index"].as_u64().unwrap() as usize;
                self.requests.borrow_mut().push(index);
                if index == 1 && self.interrupt.replace(false) {
                    return Err(E_OFFLINE.into());
                }
                assert_eq!(body["blob"], digest(&self.data));
                let bytes = self.data.chunks(BLOCK).nth(index).unwrap();
                let mut result = Sha256::digest(bytes).to_vec();
                result.extend_from_slice(bytes);
                if self.corrupt.get() {
                    result[33] ^= 1;
                }
                if self.cancel_on_reply.get() {
                    cancel.cancel();
                }
                return Ok(result);
            }
            "finish" if !self.deny_finish.get() => {
                *reg = Value::Null;
                body.clone()
            }
            _ => return Err(E_DENIED.into()),
        };
        Ok(reply.to_string().into_bytes())
    }
}

fn launch(api: &Fixture) -> Transfer {
    let mut task = Transfer::request(api, &Cancel::default()).unwrap();
    api.approve("txt");
    task.refresh(api, &Cancel::default()).unwrap();
    task
}

fn receive(task: &mut Transfer, api: &Fixture, cache: &Cache) -> Result<Ready, String> {
    task.receive(api, cache, &AtomicUsize::default(), &Cancel::default())
}

#[test]
fn server_clock_controls_registration_and_renewed_queries_with_wall_clock_skew() {
    let client_wall = 1_800_000_000_i64;
    let cancel = Cancel::default();
    for skew in [-5, 60] {
        let win = Fixture::new("1", false);
        let server = client_wall - skew;
        win.server_ms.set(server * 1000);
        win.expires.set(server + 1800);
        let before = Instant::now();
        let mut task = Transfer::request(&win, &cancel).unwrap();
        let initial = task.deadline;
        assert!(initial >= before + Duration::from_secs(1800));
        assert!(initial <= Instant::now() + Duration::from_secs(1800));
        win.approve("txt");
        win.server_ms.set((win.expires.get() - 45) * 1000);
        let queried = Instant::now();
        task.refresh(&win, &cancel).unwrap();
        assert!(task.approved.is_some());
        let near = task.deadline;
        assert!(near >= queried + Duration::from_secs(45));
        assert!(near <= Instant::now() + Duration::from_secs(45));
        assert!(near < initial);
        // Even an older snapshot with a longer remaining TTL cannot renew it.
        win.server_ms.set(server * 1000);
        task.refresh(&win, &cancel).unwrap();
        assert_eq!(near, task.deadline);
        win.server_ms.set(win.expires.get() * 1000);
        assert!(task.refresh(&win, &cancel).is_err());
        assert!(win.requests.borrow().is_empty());
    }
}

#[test]
fn deadline_charges_round_trip_and_rejects_invalid_or_unbounded_intervals() {
    let start = Instant::now();
    let end = 1_800_001_800_i64;
    let last = transfer::server_deadline(start, end * 1000 - 1, end).unwrap();
    assert_eq!(last, start + Duration::from_millis(1));
    let arrival = start + Duration::from_millis(2);
    assert!(arrival >= last);
    for (clock, expiry) in [
        (end * 1000, end),
        (end * 1000 + 1, end),
        (end * 1000 - 1_800_001, end),
        (0, 1),
        (-1, 1),
        (i64::MIN, i64::MAX),
        (1, i64::MAX),
    ] {
        assert!(transfer::server_deadline(start, clock, expiry).is_err());
    }
    let win = Fixture::new("1", false);
    win.expires.set(end + 1);
    assert!(Transfer::request(&win, &Cancel::default()).is_err());
    let mut bad = win.registration.borrow().clone();
    for value in [json!(null), json!(true), json!("1800000000000"), json!(1.5)] {
        bad["serverTimeMs"] = value;
        assert!(serde_json::from_value::<Registration>(bad.clone()).is_err());
    }
    bad.as_object_mut().unwrap().remove("serverTimeMs");
    assert!(serde_json::from_value::<Registration>(bad).is_err());
}

#[test]
fn windows_resumes_to_encrypted_shelf_preserving_position_mac_cannot_read_a_or_b() {
    let windows = Fixture::new("1", true);
    let mac = Fixture::new("2", false);
    let mut task = launch(&windows);
    let mut denied = Transfer::request(&mac, &Cancel::default()).unwrap();
    denied.refresh(&mac, &Cancel::default()).unwrap();
    assert!(denied.approved.is_none());
    *mac.approved.borrow_mut() = windows.approved.borrow().clone();
    assert!(denied.refresh(&mac, &Cancel::default()).is_err());
    assert!(mac.requests.borrow().is_empty());

    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    windows.interrupt.set(true);
    assert!(matches!(receive(&mut task, &windows, &cache), Err(e) if e == E_OFFLINE));
    assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 0);
    let ready = receive(&mut task, &windows, &cache).unwrap();
    assert_eq!(&*windows.requests.borrow(), &[0, 1, 1]);
    let id = ready.book.id.clone();
    let hash = ready.book.hash.clone();
    assert!(!tmp.path().join(&hash).exists());
    let mut shelf = Books::default();
    shelf.cache = Some(cache.clone());
    shelf.shelf.orphans.entry(id.clone()).or_default().percent = 61;
    shelf.install_received(ready).unwrap();
    let book = shelf.shelf.book(&id).unwrap();
    assert_eq!(book.position.percent, 61);
    assert_eq!(book.title, "甲");
    assert!(shelf.shelf.book(&digest("乙".as_bytes())[..32]).is_none());
    assert!(shelf.changes.meta.is_empty() && shelf.changes.position.is_empty());
    let stored = cache.read(&hash, content::FILE_LIMIT).unwrap();
    assert_eq!(stored, windows.plain);
    assert_ne!(std::fs::read(tmp.path().join(&hash)).unwrap(), stored);
    assert!(content::parse(&stored, "txt").is_ok());
    assert!(task.refresh(&windows, &Cancel::default()).is_err());
}

#[test]
fn corrupt_block_or_final_denial_cannot_replace_readable_copy() {
    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    let win = Fixture::new("1", false);
    let mut task = launch(&win);
    let old =
        super::super::prepare(&cache, "甲.txt", &win.plain, None, &Cancel::default()).unwrap();
    let hash = old.hash.clone();
    let before = std::fs::read(tmp.path().join(&hash)).unwrap();
    win.corrupt.set(true);
    assert!(receive(&mut task, &win, &cache).is_err());
    win.corrupt.set(false);
    win.deny_finish.set(true);
    assert!(matches!(receive(&mut task, &win, &cache), Err(e) if e == E_DENIED));
    assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 1);
    assert_eq!(std::fs::read(tmp.path().join(&hash)).unwrap(), before);
    assert_eq!(cache.read(&hash, content::FILE_LIMIT).unwrap(), win.plain);
}

#[test]
fn malformed_archives_digest_changes_and_version_conflicts_fail_closed() {
    let win = Fixture::new("1", false);
    let mut task = launch(&win);
    let original = task.approved.as_mut().unwrap();
    let cancel = Cancel::default();
    for data in [
        archive(&win.plain, "../original", true),
        archive(&win.plain, "original", false),
        archive("乙".as_bytes(), "original", true),
        zip("other", &win.data),
    ] {
        assert!(package::unpack(Cursor::new(data), original, &cancel).is_err());
    }
    original.hash = digest(b"other");
    assert!(package::unpack(Cursor::new(&win.data), original, &cancel).is_err());
    win.approved.borrow_mut().as_mut().unwrap()["blob"] = json!("0".repeat(64));
    assert!(task.refresh(&win, &cancel).is_err());

    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    let mut shelf = Books::default();
    shelf.cache = Some(cache.clone());
    let win = Fixture::new("1", false);
    let mut task = launch(&win);
    let ready = receive(&mut task, &win, &cache).unwrap();
    let mut local = ready.book.clone();
    local.kind = "EPUB".into();
    local.position.percent = 66;
    shelf.shelf.books.push(local);
    assert!(shelf.install_received(ready).is_err());
    assert_eq!(shelf.shelf.books[0].position.percent, 66);
    assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 0);
}

#[test]
fn wrong_extension_tampered_envelope_and_expired_session() {
    for ext in ["../txt", "exe", "txt"] {
        let win = Fixture::new("1", false);
        let mut task = Transfer::request(&win, &Cancel::default()).unwrap();
        win.approve(ext);
        if ext == "txt" {
            win.approved.borrow_mut().as_mut().unwrap()["size"] = json!(win.data.len() + 1);
        }
        assert!(task.refresh(&win, &Cancel::default()).is_err());
        assert!(win.requests.borrow().is_empty());
    }
    let win = Fixture::new("1", false);
    let mut task = launch(&win);
    task.deadline = Instant::now();
    assert!(task.refresh(&win, &Cancel::default()).is_err());
    assert_eq!(transport::status(404, "request").unwrap_err(), E_OLD);
    assert_eq!(transport::status(403, "chunk").unwrap_err(), E_DENIED);
    assert_eq!(transport::status(502, "chunk").unwrap_err(), E_OFFLINE);
}

#[test]
fn disabling_or_rotating_credentials_discards_even_a_queued_success() {
    for change in ["books", "devices", "rotate", "leave"] {
        let mut store = Store::memory();
        let put = |store: &mut Store, s: &str| {
            crate::pages::devices::set_read_for_test(
                store,
                "https://books.invalid",
                Some(&s.repeat(43)),
            )
        };
        put(&mut store, "a");
        let ctx = egui::Context::default();
        let cache = Cache::new(store.dir().join("books"), [9; 32]);
        let mut shelf = Books::default();
        shelf.cache = Some(cache.clone());
        let win = Fixture::new("1", false);
        let mut task = launch(&win);
        let ready = receive(&mut task, &win, &cache).unwrap();
        let path = store.dir().join("books").join(&ready.book.hash);
        shelf.receiver.open = true;
        shelf.receiver.identity = access(&store).unwrap().identity;
        shelf.receiver.pending = Some(Job::launch(&ctx, move |_| Ok(Outcome::Received(ready))));
        match change {
            "rotate" => put(&mut store, "b"),
            "leave" => shelf.leave_page(),
            module => store.put("shell.disabled.v1", &vec![module]).unwrap(),
        }
        shelf.receive_tick(&ctx, &store);
        assert!(shelf.receiver.pending.is_none());
        assert!(shelf.shelf.books.is_empty());
        assert!(!path.exists());
    }
}

#[test]
fn cancellation_before_append_never_writes_or_installs_the_late_chunk() {
    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    let win = Fixture::new("1", false);
    let mut task = launch(&win);
    let progress = AtomicUsize::new(0);
    win.cancel_on_reply.set(true);
    let cancel = Cancel::default();
    assert!(task.receive(&win, &cache, &progress, &cancel).is_err());
    assert!(cancel.check().is_err());
    assert_eq!(progress.load(Ordering::Acquire), 0);
    drop(task);
    assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 0);
}

#[test]
fn resume_checks_receipt_expiry_and_partial_before_the_next_block() {
    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    for change in [
        "revoke",
        "version",
        "expiry",
        "server_expiry",
        "renew",
        "damage",
    ] {
        let win = Fixture::new("1", true);
        let mut task = launch(&win);
        win.interrupt.set(true);
        assert!(matches!(receive(&mut task, &win, &cache), Err(e) if e == E_OFFLINE));
        match change {
            "revoke" => *win.approved.borrow_mut() = None,
            "version" => {
                win.approved.borrow_mut().as_mut().unwrap()["blob"] = json!("b".repeat(64))
            }
            "expiry" => task.deadline = Instant::now(),
            "server_expiry" => win.server_ms.set(win.expires.get() * 1000),
            "renew" => win.registration.borrow_mut()["expires"] = json!(win.expires.get() + 1),
            _ => task.damage_partial(),
        }
        assert!(receive(&mut task, &win, &cache).is_err());
        assert_eq!(&*win.requests.borrow(), &[0, 1]);
        drop(task);
        assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 0);
    }
}

#[test]
fn queued_finish_cannot_install_after_the_monotonic_deadline() {
    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    let win = Fixture::new("1", false);
    let mut task = launch(&win);
    let mut ready = receive(&mut task, &win, &cache).unwrap();
    let mut shelf = Books::default();
    shelf.cache = Some(cache);
    ready.deadline = Instant::now();
    assert!(shelf.install_received(ready).is_err());
    assert!(shelf.shelf.books.is_empty());
    assert_eq!(std::fs::read_dir(tmp.path()).unwrap().count(), 0);
}

#[test]
fn restart_discards_the_session_and_only_reaps_unlocked_receives() {
    let tmp = tempfile::tempdir().unwrap();
    let cache = Cache::new(tmp.path().into(), [9; 32]);
    let win = Fixture::new("1", true);
    let mut interrupted = launch(&win);
    win.interrupt.set(true);
    assert!(matches!(receive(&mut interrupted, &win, &cache), Err(e) if e == E_OFFLINE));
    drop(interrupted);
    let fresh = Receiver::default();
    assert!(fresh.active.is_none() && fresh.session.is_empty());
    // A freshly generated key cannot open a prior session's approval.
    let mut restarted = Transfer::request(&win, &Cancel::default()).unwrap();
    assert!(restarted.refresh(&win, &Cancel::default()).is_err());
    assert!(restarted.approved.is_none());
    let preserved = tmp.path().join("a".repeat(64));
    std::fs::write(&preserved, b"existing").unwrap();
    let stale = tmp.path().join(".litz-receive-abcd1234efgh");
    std::fs::create_dir(&stale).unwrap();
    std::fs::write(stale.join(".receiving-v1"), b"v1").unwrap();
    std::fs::write(stale.join("b".repeat(64)), b"unfinished").unwrap();
    let other = tmp.path().join(".litz-receive-abcd1234ijkl");
    std::fs::create_dir(&other).unwrap();
    let (live, stage) = cache.staging().unwrap();
    let id = "d".repeat(64);
    stage.save(&id, b"in progress", &Cancel::default()).unwrap();
    cache.reap_received();
    assert!(!stale.exists());
    assert!(other.is_dir());
    assert_eq!(stage.read(&id, 1024).unwrap(), b"in progress");
    assert_eq!(std::fs::read(preserved).unwrap(), b"existing");
    drop(live);
    assert!(stage.read(&id, 1024).is_err());
}

#[test]
fn phone_reception_closes_before_imports_and_clears_the_session_on_exit() {
    use super::super::Tab;
    use crate::shared::Context;

    let opened = || Receiver {
        open: true,
        identity: "test-device".into(),
        session: "test-session".into(),
        ..Receiver::default()
    };
    let assert_closed = |receiver: &Receiver| {
        assert!(!receiver.open);
        assert!(receiver.session.is_empty());
        assert!(receiver.identity.is_empty());
    };
    let mut books = Books {
        tab: Tab::Imports,
        receiver: opened(),
        ..Books::default()
    };
    assert!(books.back());
    assert_closed(&books.receiver);
    assert!(books.tab == Tab::Imports);
    assert!(books.back());
    assert!(books.tab == Tab::Shelf);
    assert!(!books.back());

    books.receiver = opened();
    books.leave_page();
    assert_closed(&books.receiver);

    let mut store = Store::memory();
    let mut cx = Context {
        store: &mut store,
        query: "",
        navigate: None,
        notice: None,
    };
    books.receiver = opened();
    books.source_group = "合成分组".into();
    books.deactivate(&mut cx);
    assert_closed(&books.receiver);
    assert!(books.source_group.is_empty());
}
