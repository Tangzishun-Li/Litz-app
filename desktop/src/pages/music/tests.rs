//! Music page tests never need a window server, sound device or account.
use super::*;
use crate::shared::Change;
use egui::{CentralPanel, RawInput, Rect, TextEdit};
use library::fixture;
use serde_json::json;

fn context(store: &mut Store) -> Context<'_> {
    Context {
        store,
        navigate: None,
        notice: None,
        query: "",
    }
}
fn recording(title: &str) -> Track {
    let mut t = fixture(title);
    t.source = Source::Local("synthetic-do-not-export/song.wav".into());
    t
}
fn input(width: f32) -> RawInput {
    RawInput {
        screen_rect: Some(Rect::from_min_size(
            egui::Pos2::ZERO,
            egui::vec2(width, 690.),
        )),
        ..Default::default()
    }
}
fn remote_queue() -> Change {
    let item = json!({"kind":"local","title":"海风","artist":"乐手","album":"有声","seconds":191});
    Change {
        module: "music".into(),
        id: "queue".into(),
        deleted: false,
        modified_ms: now_ms(),
        value: json!({"version":1,"songs":[item,item],"index":1,"position":26500,"mode":"ORDERED"}),
    }
}

#[test]
fn a_future_record_survives_open_and_deactivation_without_losing_incoming_items() {
    let raw = json!({"future_record":true});
    let mut store = Store::memory();
    store.put(KEY, &raw).unwrap();
    assert!(store.receive(remote_queue()));
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.tick(&egui::Context::default(), &mut cx);
    assert!(app.unreadable);
    app.deactivate(&mut cx);
    assert_eq!(cx.store.get::<serde_json::Value>(KEY).unwrap(), raw);
    assert_eq!(cx.store.take_incoming("music").len(), 1);
}

#[test]
fn opening_the_library_never_autoplays_or_exports_private_fields() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let song = recording("海风");
    let mut player = Music::default();
    player.restore(cx.store);
    player.index_tracks(vec![song.clone()]);
    player
        .db
        .queue
        .replace(vec![song.id.clone(), song.id.clone()], 1, 34000, &[]);
    player.db.like(&song.id);
    player.changed("queue");
    player.changed("favorites");
    player.save(&mut cx);
    player.deactivate(&mut cx);
    assert!(player.db.tracks.is_empty());
    assert_eq!(cx.store.pending().len(), 2);
    let data = serde_json::to_string(&cx.store.pending()).unwrap();
    assert!(!data.contains("synthetic-do-not-export"));
    player.restore(cx.store);
    assert_eq!(player.db.queue.slots.len(), 2);
    assert_eq!(player.db.queue.ms, 34000);
    assert_eq!(player.db.queue.index, 1);
    assert_eq!(player.db.hearts, vec![song.id]);
    assert!(player.player.is_none());
}

#[test]
fn incoming_progress_does_not_interrupt_or_echo_after_restart() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut player = Music::default();
    player.restore(cx.store);
    let local = recording("松林");
    player.index_tracks(vec![local.clone()]);
    player.db.queue.replace(vec![local.id], 0, 12345, &[]);
    assert!(cx.store.receive(remote_queue()));
    player.tick(&egui::Context::default(), &mut cx);
    assert_eq!(player.db.queue.ms, 12345);
    player.seek(34000);
    player.deactivate(&mut cx);
    player.restore(cx.store);
    assert!(cx.store.pending().is_empty());
    assert_eq!(player.db.queue.ms, 34000);
    let pending = &player.incoming.pending["queue"];
    assert_eq!(pending.mapping(&player.db).missing(), 2);
    player.index_tracks(vec![recording("海风")]);
    let pending = &player.incoming.pending["queue"];
    let q = pending.queue(&pending.mapping(&player.db)).unwrap();
    assert_eq!((q.index, q.ms), (1, 26500));
    assert!(cx.store.pending().is_empty());
}

#[test]
fn disconnect_revokes_late_callbacks_and_retains_local_files() {
    let mut store = Store::memory();
    let mut player = Music::default();
    player.restore(&store);
    let mut nas = recording("远方");
    nas.source = Source::Nas {
        account: "old".into(),
        song: "s".into(),
        album_art: "a".into(),
        cover: "a".into(),
    };
    let local = recording("海风");
    player.db.nas_account = Some("old".into());
    player.index_tracks(vec![nas.clone(), local.clone()]);
    player
        .db
        .queue
        .replace(vec![nas.id.clone(), local.id.clone()], 1, 12000, &[]);
    player.db.like(&nas.id);
    store.set_secret(nas::SECRET, Some("synthetic")).unwrap();
    let job = Job::run(|_| Ok(nas::Page::default()));
    let flag = job.stop.clone();
    player.remote.load = Some(job);
    player.connection(&mut store, None).unwrap();
    assert!(flag.check().is_err());
    assert!(store.secret(nas::SECRET).is_none());
    assert!(player.db.hearts.is_empty());
    assert!(!player.db.tracks.contains_key(&nas.id));
    assert_eq!(player.db.current().unwrap().title, "海风");
    assert_eq!(player.db.queue.ms, 12000);
}

#[test]
fn removing_nas_retires_pending_and_acknowledged_exports_without_remote_deletes() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut player = Music::default();
    player.restore(cx.store);
    let old = library::fresh();
    let mut nas = recording("远方");
    nas.source = Source::Nas {
        account: old.clone(),
        song: "song-1".into(),
        album_art: "art".into(),
        cover: "cover".into(),
    };
    let local = recording("海风");
    player.db.nas_account = Some(old);
    player.index_tracks(vec![nas.clone(), local.clone()]);
    player.db.like(&nas.id);
    player.db.stats.entry(local.id.clone()).or_default().last = 7654;
    let mixed = format!("playlist-{}", library::fresh());
    let pure = format!("playlist-{}", library::fresh());
    for (key, songs) in [
        (&mixed, vec![nas.id.clone(), local.id.clone()]),
        (&pure, vec![local.id.clone()]),
    ] {
        player.db.playlists.insert(
            key.clone(),
            library::List {
                title: "示例".into(),
                songs,
                ..Default::default()
            },
        );
        player.changed(key);
    }
    assert!(player.db.queue.replace(vec![nas.id.clone()], 0, 100, &[]));
    player.changed("queue");
    player.changed("favorites");
    player.save(&mut cx);
    bridge::publish_history(cx.store, &nas, 1234).unwrap();
    bridge::publish_history(cx.store, &local, 7654).unwrap();
    assert_eq!(cx.store.pending().len(), 6);
    // A fresh pairing can resend acknowledged records as well.
    let ack = cx
        .store
        .pending()
        .into_iter()
        .find(|c| c.id == "favorites")
        .unwrap();
    cx.store.ack(&ack);
    for key in ["queue", "favorites", &mixed, &pure] {
        player.changed(key);
    }
    player.connection(cx.store, None).unwrap();
    assert_eq!(player.export, BTreeSet::from([pure.clone()]));
    player.deactivate(&mut cx);
    player.restore(cx.store);
    assert_eq!(player.db.playlists[&mixed].songs, [local.id.clone()]);
    assert_eq!(player.db.playlists[&pure].songs, [local.id.clone()]);
    assert_eq!(player.db.stats[&local.id].last, 7654);
    let rows = cx.store.snapshot("music");
    assert_eq!(rows, cx.store.pending());
    assert_eq!(rows.len(), 2);
    assert!(rows.iter().any(|c| c.id == pure));
    assert!(rows.iter().any(|c| c.value["song"]["title"] == local.title));
    assert!(rows.iter().all(|c| !c.deleted));
}

#[test]
fn address_login_and_masked_fields_forget_previous_undo_buffers() {
    let ctx = egui::Context::default();
    for (label, masked) in [
        ("服务地址", false),
        ("账号", false),
        ("密码", true),
        ("中转口令", true),
    ] {
        let mut value = "first sample".to_string();
        let mut field = egui::Id::NULL;
        let _ = ctx.run(input(640.), |ctx| {
            CentralPanel::default().show(ctx, |ui| {
                field = screens::private_field(ui, label, &mut value, masked);
            });
        });
        let cursor = egui::text::CCursorRange::default();
        let mut state = TextEdit::load_state(&ctx, field).unwrap();
        let mut history = state.undoer();
        history.add_undo(&(cursor, value.clone()));
        value = "different sample".into();
        assert!(history.has_undo(&(cursor, value.clone())));
        state.set_undoer(history);
        state.store(&ctx, field);
        let _ = ctx.run(input(640.), |ctx| {
            CentralPanel::default().show(ctx, |ui| {
                assert_eq!(screens::private_field(ui, label, &mut value, masked), field);
            });
        });
        let mut history = TextEdit::load_state(&ctx, field).unwrap().undoer();
        assert!(history.undo(&(cursor, value.clone())).is_none());
        assert!(!history.has_redo(&(cursor, value)));
    }
}

#[test]
fn mobile_saved_station_playlist_finds_existing_nas_once_the_library_arrives() {
    let mut db = Store::memory();
    let mut cx = context(&mut db);
    let mut app = Music::default();
    app.restore(cx.store);
    // Same fields as CloudPlaylistEntry -> SaveMix -> MusicMapping.mix and
    // MusicHandoff.song. Only portable station metadata crosses devices.
    let key = format!("playlist-{}", library::fresh());
    let audio = json!({"kind":"station","provider":"netease","ref":"a".repeat(24),
        "title":"海风","artist":"乐手","album":"有声","seconds":191});
    let record = Change {
        module: "music".into(),
        id: key.clone(),
        deleted: false,
        modified_ms: now_ms(),
        value: json!({"version":1,"title":"我喜欢的音乐","songs":[audio,audio]}),
    };
    assert!(cx.store.receive(record.clone()));
    app.tick(&egui::Context::default(), &mut cx);
    let candidates = app.cloud_items();
    assert!(app
        .heart(&candidates)
        .is_some_and(|item| item.destination == Tab::Match(key.clone())));
    let mut t = recording("海风");
    let account = library::fresh();
    app.db.nas_account = Some(account.clone());
    t.source = Source::Nas {
        account: account.clone(),
        song: "song-1".into(),
        album_art: "album-1".into(),
        cover: "cover-1".into(),
    };
    t.id = library::hash(format!("nas|{account}|song-1"));
    app.index_tracks(vec![t.clone()]);
    assert_eq!(
        app.db.playlists[&key].songs,
        [&t.id, &t.id].map(String::from)
    );
    assert!(app.incoming.pending.is_empty());
    let candidates = app.cloud_items();
    assert_eq!(app.heart(&candidates).unwrap().place, "手机歌单");
    assert!(app
        .heart(&candidates)
        .is_some_and(|item| item.destination == Tab::List(key.clone())));
    assert!(cx.store.pending().is_empty());
    // Two matching list names should require choosing, never silently picking one.
    let mut another = record;
    another.id = format!("playlist-{}", library::fresh());
    assert!(cx.store.receive(another));
    app.tick(&egui::Context::default(), &mut cx);
    let candidates = app.cloud_items();
    assert!(app.heart(&candidates).is_none());
    app.db.heart_entry = Some(key.clone());
    assert_eq!(app.heart(&candidates).unwrap().id, key);
    assert!(app.player.is_none());
    assert!(cx.store.pending().is_empty());
}

#[test]
fn all_views_fit_a_desktop_panel_with_duplicate_slots() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut player = Music::default();
    player.restore(cx.store);
    let t = recording("海风");
    player.index_tracks(vec![t.clone()]);
    player
        .db
        .queue
        .replace(vec![t.id.clone(), t.id.clone()], 1, 3000, &[]);
    player.db.like(&t.id);
    let stat = player.db.stats.entry(t.id.clone()).or_default();
    stat.last = 7;
    stat.played = 3000;
    assert!(cx.store.receive(remote_queue()));
    player.tick(&ctx, &mut cx);
    for width in [470., 980.] {
        for tab in [
            Tab::Home,
            Tab::All,
            Tab::Queue,
            Tab::Settings,
            Tab::Lists,
            Tab::Cloud,
            Tab::Recent,
            Tab::Frequent,
            Tab::Hearts,
            Tab::Handoff,
            Tab::Match("queue".into()),
            Tab::Player,
        ] {
            player.set_page(tab);
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    player.ui(ui, &mut cx);
                    assert!(
                        ui.min_rect().right() <= width + 2.,
                        "{:?} right {} > {width}",
                        std::mem::discriminant(&player.tab),
                        ui.min_rect().right()
                    );
                });
            });
            assert!(!out.shapes.is_empty());
            assert!(player.player.is_none());
        }
    }
    player.deactivate(&mut cx);
    assert!(cx.store.pending().is_empty());
}
