use super::*;
use serde_json::json;

fn synthetic(path: &Path) -> Store {
    Store::load(path.to_path_buf(), |_, _| Ok(Zeroizing::new([7; 32]))).unwrap()
}
fn position(ms: i64, page: i32) -> Change {
    Change {
        module: "books".into(),
        id: "position-00000000000000000000000000000001".into(),
        modified_ms: ms,
        deleted: false,
        value: json!({"page":page}),
    }
}

#[test]
fn changes_and_secrets_are_encrypted_but_only_changes_can_be_synced() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("profile.lz");
    let mut store = synthetic(temp.path());
    let marker = "synthetic-private";
    store.put("label", &marker).unwrap();
    store.set_secret("login", Some(marker)).unwrap();
    store.summary("books", marker, "demo");
    store
        .publish("music", "queue", Some(json!({"index": 4})))
        .unwrap();
    assert!(store.receive(position(100, 3)));
    store.flush().unwrap();
    let before = fs::read(&path).unwrap();
    assert!(!before.windows(marker.len()).any(|s| s == marker.as_bytes()));
    assert!(!serde_json::to_string(&store.pending())
        .unwrap()
        .contains(marker));
    assert!(!store.dirty());
    store.put("label", &marker).unwrap();
    store.summary("books", marker, "demo");
    store.set_secret("login", Some(marker)).unwrap();
    assert!(!store.dirty());
    drop(store);
    let mut store = synthetic(temp.path());
    assert_eq!(store.secret("login").as_deref(), Some(marker));
    assert_eq!(store.get::<String>("label").as_deref(), Some(marker));
    assert_eq!(store.get_summary("books").unwrap().0, marker);
    assert_eq!(store.take_incoming("books"), vec![position(100, 3)]);
    let queued = store.pending().pop().unwrap();
    store.ack(&queued);
    store.set_secret("login", None).unwrap();
    store.remove("label");
    store.flush().unwrap();
    assert_ne!(before[24..36], fs::read(&path).unwrap()[24..36]);
    drop(store);
    let mut store = synthetic(temp.path());
    assert!(store.pending().is_empty());
    assert!(store.take_incoming("books").is_empty());
    assert_eq!(store.snapshot("music"), vec![queued]);
    assert!(store.secret("login").is_none() && store.get::<String>("label").is_none());
}

#[test]
fn concurrent_open_and_missing_credentials_preserve_the_profile() {
    let temp = tempfile::tempdir().unwrap();
    let store = synthetic(temp.path());
    assert!(Store::load(temp.path().into(), |_, _| panic!(
        "lock must precede key access"
    ))
    .is_err());
    drop(store);
    let path = temp.path().join("profile.lz");
    let original = fs::read(&path).unwrap();
    for wrong in [None, Some([8; 32])] {
        let result = Store::load(temp.path().into(), |_, create| {
            assert!(!create);
            wrong.map(Zeroizing::new).ok_or_else(|| UNLOCK.to_owned())
        });
        assert!(result.is_err());
        assert_eq!(fs::read(&path).unwrap(), original);
    }
    assert!(!synthetic(temp.path()).is_preview());
}

#[test]
fn corrupted_header_ciphertext_or_truncated_file_never_reset_user_state() {
    let temp = tempfile::tempdir().unwrap();
    drop(synthetic(temp.path()));
    let path = temp.path().join("profile.lz");
    let bytes = fs::read(&path).unwrap();
    for at in [0, 8, 24, 36, bytes.len() - 1] {
        let mut tampered = bytes.clone();
        tampered[at] ^= 1;
        for bad in [&tampered[..], &bytes[..at]] {
            fs::write(&path, bad).unwrap();
            assert!(Store::load(temp.path().into(), |_, _| Ok(Zeroizing::new([7; 32]))).is_err());
            assert_eq!(fs::read(&path).unwrap(), bad);
        }
    }
}

#[test]
fn synthetic_previews_leave_no_profile_or_credentials() {
    let mut s = Store::memory();
    let dir = s.dir().to_path_buf();
    assert!(s.is_preview() && !s.enabled("ledger"));
    s.set_secret("test", Some("fixture")).unwrap();
    s.flush().unwrap();
    assert_eq!(fs::read_dir(&dir).unwrap().count(), 0);
    drop(s);
    assert!(!dir.exists());
}

#[test]
fn late_ack_cannot_clear_newer_local_changes_or_revive_deletions() {
    let mut s = Store::memory();
    s.publish("music", "queue", Some(json!({"index":1})))
        .unwrap();
    let old = s.pending()[0].clone();
    s.publish("music", "queue", None).unwrap();
    let deletion = s.pending()[0].clone();
    assert!(deletion.deleted && deletion.modified_ms > old.modified_ms);
    s.ack(&old);
    assert!(!s.receive(old.clone()));
    assert_eq!(s.pending(), vec![deletion.clone()]);
    s.ack(&deletion);
    assert!(s.pending().is_empty());
    assert!(!s.receive(old));
    assert!(s.take_incoming("music").is_empty());
    assert_eq!(s.snapshot("music"), vec![deletion]);
}

#[test]
fn only_explicit_resolution_can_replace_an_unsent_local_edit() {
    let mut s = Store::memory();
    let start = position(100, 1);
    assert!(s.receive(start.clone()));
    assert!(s.receive(start.clone()));
    s.publish("books", &start.id, Some(json!({"page":2})))
        .unwrap();
    assert!(s.take_incoming("books").is_empty());
    let local = s.pending().pop().unwrap();
    let next = position(local.modified_ms + 1, 5);
    assert!(!s.receive(next.clone()));
    assert_eq!(s.pending(), vec![local]);
    assert!(s.accept_remote(next.clone()));
    assert!(s.pending().is_empty());
    s.put("shell.disabled.v1", &vec!["books"]).unwrap();
    assert!(s.take_incoming("books").is_empty());
    s.remove("shell.disabled.v1");
    assert_eq!(s.take_incoming("books"), vec![next]);
    assert!(s.take_incoming("books").is_empty());
    assert!(!s.receive(start));
}

#[test]
fn retired_snapshots_stay_local_across_reopen_and_late_acks() {
    let tmp = tempfile::tempdir().unwrap();
    let mut store = synthetic(tmp.path());
    store
        .publish("music", "queue", Some(json!({"index": 1})))
        .unwrap();
    let old = store.pending().pop().unwrap();
    store
        .publish("books", "keep", Some(json!({"page": 2})))
        .unwrap();
    store.flush().unwrap();
    store.forget_snapshots("music", |_| true);
    assert!(store.dirty());
    store.flush().unwrap();
    drop(store);
    let mut store = synthetic(tmp.path());
    assert!(store.snapshot("music").is_empty());
    assert_eq!(store.pending(), store.snapshot("books"));
    assert_eq!(store.pending().len(), 1);
    store
        .publish("music", "queue", Some(json!({"index": 2})))
        .unwrap();
    store.ack(&old);
    assert_eq!(store.pending().len(), 2);
}

#[test]
fn only_bounded_public_changes_enter_the_outbox() {
    let mut s = Store::memory();
    for (page, id, value) in [
        ("settings", "token", json!({})),
        ("feeds", "", json!({})),
        ("music", "bad\0name", json!({})),
        ("books", "test", Value::Null),
        ("interests", "i", json!({"title":"a".repeat(MAX_CHANGE-28)})),
    ] {
        assert!(s.publish(page, id, Some(value)).is_err());
    }
    assert!(!s.receive(position(0, 0)));
    let mut invalid = position(42, 0);
    invalid.deleted = true;
    assert!(!s.accept_remote(invalid));
    assert!(s.pending().is_empty() && !s.dirty());
}
