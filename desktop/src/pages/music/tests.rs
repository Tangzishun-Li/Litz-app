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

#[test]
fn b5_mini_player_fixture_reports_playback_state_without_audio_device() {
    assert_eq!(
        super::controls::mini_byline("合成歌手", true, false, "本地"),
        "合成歌手  ·  正在缓冲",
    );
    assert_eq!(
        super::controls::mini_byline("", false, true, "本地"),
        "播放中 · 本地",
    );
    assert_eq!(
        super::controls::mini_byline("合成歌手", false, false, "飞牛"),
        "合成歌手  ·  已暂停 · 飞牛",
    );
}

#[test]
fn bottom_player_follows_this_session_and_reserves_space_only_while_visible() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.restore(cx.store);
    let song = recording("合成曲目");
    app.index_tracks(vec![song.clone()]);
    assert!(app
        .db
        .queue
        .replace(vec![song.id.clone(), song.id], 0, 25000, &[]));

    let frame = |app: &mut Music, cx: &mut Context<'_>, in_music, width| {
        let mut bottom = 0.;
        let out = ctx.run(input(width), |ctx| {
            app.mini(ctx, cx, in_music);
            bottom = ctx.available_rect().bottom();
        });
        let visible = out.shapes.iter().any(|item| matches!(&item.shape,
            egui::Shape::Text(t) if t.galley.text() == "合成曲目" && item.clip_rect.intersects(t.visual_bounding_rect())));
        if visible {
            assert!((580.0..620.).contains(&bottom), "bottom {bottom}");
        } else {
            assert_eq!(bottom, 690.);
        }
        assert_visible_text_fits(out, width, "bottom player");
        visible
    };
    app.go(Tab::Queue);
    assert!(!frame(&mut app, &mut cx, true, 1450.));
    app.go(Tab::Player);
    assert!(!frame(&mut app, &mut cx, true, 1450.));
    assert!(frame(&mut app, &mut cx, false, 1450.));
    app.back();
    assert!(frame(&mut app, &mut cx, true, 380.));
    assert!(app.player.is_none());
    assert_eq!(app.db.queue.ms, 25000);

    app.start();
    app.toggle();
    assert!(!app.running());
    assert!(frame(&mut app, &mut cx, true, 1450.));
    app.release_player();
    assert!(frame(&mut app, &mut cx, false, 1450.));
    app.db.hidden = true;
    app.advance(false, true);
    assert!(!frame(&mut app, &mut cx, true, 1450.));
    app.db.hidden = false;
    assert!(frame(&mut app, &mut cx, true, 1450.));
    app.cancel_player();
    assert!(!frame(&mut app, &mut cx, true, 1450.));
    assert_eq!(app.db.queue.slots.len(), 2);
    app.start();
    assert!(frame(&mut app, &mut cx, true, 1450.));
    app.deactivate(&mut cx);
    app.restore(cx.store);
    assert!(app.db.current().is_some());
    assert!(!frame(&mut app, &mut cx, true, 1450.));
    app.start();
    app.clear();
    assert!(!frame(&mut app, &mut cx, true, 1450.));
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
fn b2_local_favorites_write_target_and_remote_heart_stay_separate() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.restore(cx.store);
    app.loaded = true;
    let track = recording("同名合成曲");
    let mut other = recording("同名合成曲");
    other.id = library::hash("synthetic-other-recording");
    other.source = Source::Local("synthetic-other.wav".into());
    app.index_tracks(vec![track.clone(), other.clone()]);
    app.db.like(&track.id);
    app.changed("favorites");
    app.tab = Tab::Hearts;
    let mut texts = Vec::new();
    let out = ctx.run(input(900.), |ctx| {
        CentralPanel::default().show(ctx, |ui| {
            app.ui(ui, &mut cx);
        });
    });
    for item in out.shapes {
        if let egui::Shape::Text(text) = item.shape {
            texts.push(text.galley.text().to_owned());
        }
    }
    assert!(texts.iter().any(|text| {
        text.contains("本机写入")
            && text.contains("开启收藏同步后")
            && text.contains("匹配")
            && text.contains("跨设备")
            && text.contains("网易云红心")
    }));
    assert!(!texts.iter().any(|text| text.contains("仅写入本机收藏库")));
    assert!(app.db.hearts.contains(&track.id));
    // A same-title track with another stable identity stays unliked and never aliases.
    assert_ne!(other.id, track.id);
    app.db.like(&other.id);
    assert!(app.db.hearts.contains(&other.id));
    app.db.like(&other.id);
    assert!(!app.db.hearts.contains(&other.id));
    assert!(app.db.hearts.contains(&track.id));
}

#[test]
fn three_sources_keep_stream_only_songs_out_of_the_local_tab() {
    let mut app = Music::default();
    let mut store = Store::memory();
    app.restore(&mut store);
    let track = recording("离线录音");
    app.index_tracks(vec![track.clone()]);
    let mut remote = fixture("远程录音");
    remote.source = Source::Nas {
        account: "demo".into(),
        song: "demo".into(),
        cover: String::new(),
        album_art: String::new(),
    };
    app.db.sort_ids.push(remote.id.clone());
    app.db.tracks.insert(remote.id.clone(), remote);
    app.go(Tab::Local);
    assert_eq!(app.local_tracks(), [track.id]);
    assert_eq!(app.db.sort_ids.len(), 2);
    app.search = "录音".into();
    app.go(Tab::Listen);
    assert!(app.search.is_empty());
    assert!(app.back());
    assert_eq!(app.tab, Tab::Local);
    assert_eq!(app.search, "录音");
    assert!(app.back());
    assert_eq!(app.tab, Tab::Home);
}

#[test]
fn playlist_search_survives_navigation_but_clears_with_the_view() {
    let mut app = Music::default();
    app.go(Tab::Lists);
    app.search = "合成歌单".into();
    app.go(Tab::Local);
    assert!(app.search.is_empty());
    app.search = "本机录音".into();
    assert!(app.back());
    assert_eq!(app.tab, Tab::Lists);
    assert_eq!(app.search, "合成歌单");
    app.clear_local_page_state();
    assert!(app.search.is_empty());
    assert!(app.page_queries.is_empty());
    assert!(app.player.is_none());
}

#[test]
fn find_shortcut_focuses_only_an_enabled_music_search_without_submitting() {
    for enabled in [true, false] {
        let ctx = egui::Context::default();
        let mut raw = input(620.);
        raw.focused = true;
        raw.events.push(egui::Event::Key {
            key: egui::Key::F,
            physical_key: None,
            pressed: true,
            repeat: false,
            modifiers: egui::Modifiers::COMMAND,
        });
        let mut query = "合成录音".to_owned();
        let mut focused = false;
        let _ = ctx.run(raw, |ctx| {
            CentralPanel::default().show(ctx, |ui| {
                ui.add_enabled_ui(enabled, |ui| {
                    let action = views::search_box(ui, "fixture", &mut query, "搜索", 350., 80);
                    focused = action.field.has_focus();
                    assert!(!action.submitted && !action.cleared);
                });
            });
        });
        assert_eq!(focused, enabled);
        assert_eq!(query, "合成录音");
    }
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
            Tab::Local,
            Tab::Listen,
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

#[test]
fn home_cover_grid_does_not_stretch_three_covers_across_wide_windows() {
    let (cols, cell) = views::home_cover_grid(900., 3);
    assert_eq!(cols, 3);
    assert!(cell <= 200.);
    let used = cols as f32 * cell + (cols.saturating_sub(1)) as f32 * 12.;
    assert!(used <= 900.);
    assert!(
        used < 720.,
        "three covers should stay in a compact left grid"
    );

    let (cols, cell) = views::home_cover_grid(470., 5);
    assert!((2..=4).contains(&cols));
    let used = cols as f32 * cell + (cols.saturating_sub(1)) as f32 * 12.;
    assert!(used <= 470. + 0.01);

    let (cols, cell) = views::home_cover_grid(320., 6);
    assert_eq!(cols, 2);
    let used = cols as f32 * cell + (cols.saturating_sub(1)) as f32 * 12.;
    assert!(used <= 320. + 0.01);
    assert!(cell >= 132. - 0.01);
}

fn assert_visible_text_fits(out: egui::FullOutput, width: f32, label: &str) {
    for obj in out.shapes {
        if let egui::Shape::Text(text) = obj.shape {
            let b = text.visual_bounding_rect();
            if !obj.clip_rect.intersects(b) || text.galley.text().is_empty() {
                continue;
            }
            assert!(
                b.right() <= width + 2. && b.left() >= -1.,
                "{label} width {width} text clipped {b:?} {:?}",
                text.galley.text()
            );
            assert!(
                !text.galley.text().contains("used twice"),
                "{label} duplicate control"
            );
        }
    }
}

#[test]
fn playlist_smoke_steps_show_real_controls_without_fetching_media() {
    for (width, theme) in [(360., egui::Theme::Dark), (980., egui::Theme::Light)] {
        let ctx = egui::Context::default();
        crate::shell::configure(&ctx);
        ctx.set_theme(theme);
        let mut store = Store::memory();
        let mut cx = context(&mut store);
        let mut app = Music::default();
        for (detail, expected) in [
            (false, ["晴日漂流", "导入与工具"]),
            (true, ["晴日漂流", "出发前的蓝色"]),
        ] {
            assert!(app.seed_playlist_preview(cx.store, detail));
            app.tick(&ctx, &mut cx);
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| app.ui(ui, &mut cx));
            });
            for label in expected {
                assert!(
                    out.shapes.iter().any(|shape| matches!(&shape.shape,
                        egui::Shape::Text(t) if t.galley.text().contains(label)
                            && shape.clip_rect.intersects(t.visual_bounding_rect())
                    )),
                    "missing {label} at {width}"
                );
            }
            assert_visible_text_fits(out, width, "playlist preview");
            assert!(!app.art.busy() && !app.cloud.busy() && app.player.is_none());
            assert!(app.cloud.streams.is_empty() && app.remote.profile.is_none());
        }
        let matched = app.matched.as_ref().unwrap();
        assert_eq!(matched.playable.len(), 7);
        assert_eq!(matched.missing(), 1);
        assert!(app.db.queue.ids().is_empty());
    }
}

#[test]
fn playlist_actions_and_cover_loading_stay_inside_the_visible_tile() {
    use super::landing::ArtKind;
    let ctx = egui::Context::default();
    let mut requested = Vec::new();
    let _ = ctx.run(input(360.), |ctx| {
        requested.clear();
        CentralPanel::default().show(ctx, |ui| {
            ui.set_clip_rect(Rect::from_min_size(
                ui.min_rect().min,
                egui::vec2(340., 160.),
            ));
            for key in ["visible", "below"] {
                ui.push_id(key, |ui| {
                    let tile = playlist_ui::Tile {
                        key,
                        title: "合成歌单",
                        source: "手机歌单",
                        count: "8 首".into(),
                        kind: ArtKind::Playlist,
                        busy: false,
                        loading: false,
                    };
                    let opened = tile.show(
                        ui,
                        170.,
                        || {
                            requested.push(key);
                            None
                        },
                        Some(|ui: &mut egui::Ui| {
                            ui.label("管理");
                        }),
                    );
                    assert!(!opened);
                });
            }
        });
    });
    assert_eq!(requested, ["visible"]);
    assert_eq!(playlist_ui::total_seconds([61, 120].into_iter()), 181);
    assert_eq!(playlist_ui::total_seconds([61, 0].into_iter()), 0);
}

#[test]
fn cloud_wall_and_nas_fit_narrow_long_names_in_light_and_dark() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.loaded = true;
    app.db.nas_art = false;
    let long = "合成超长歌单与曲目名称".repeat(12);
    let account = "a".repeat(32);
    let mut track = fixture(&long);
    track.title = long.clone();
    track.artist = long.clone();
    track.album = long.clone();
    track.duration = 191_000;
    track.source = Source::Nas {
        account: account.clone(),
        song: "synthetic-1".into(),
        cover: String::new(),
        album_art: String::new(),
    };
    let mut second = track.clone();
    second.id = library::hash("nas-second-synthetic");
    second.title = "合成第二首".into();
    second.duration = 120_000;
    app.db.tracks.insert(track.id.clone(), track.clone());
    app.db.sort_ids.push(track.id.clone());
    app.db.tracks.insert(second.id.clone(), second.clone());
    app.db.sort_ids.push(second.id.clone());
    app.db.nas_account = Some(account.clone());
    app.db.playlists.insert(
        "playlist-synthetic".into(),
        library::List {
            title: long.clone(),
            songs: Vec::new(),
            netease: true,
        },
    );
    app.cloud.entries = vec![super::netease_cloud::CloudEntry {
        key: "b".repeat(24),
        name: long.clone(),
        count: 42,
    }];
    let mut profile = nas::Profile::default();
    profile.address = "https://music.example.invalid".into();
    profile.user = "sample".into();
    profile.password = "synthetic".into();
    profile.account = account;
    app.remote.profile = Some(profile);
    let group = nas::Group {
        id: "album-synthetic".into(),
        title: long.clone(),
        by: long.clone(),
        count: 3,
        album: true,
        art: String::new(),
    };
    for width in [360., 470., 980.] {
        for dark in [false, true] {
            ctx.set_theme(if dark {
                egui::Theme::Dark
            } else {
                egui::Theme::Light
            });
            app.tab = Tab::Home;
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    assert!(
                        ui.min_rect().right() <= width + 2.,
                        "home right {} > {width}",
                        ui.min_rect().right()
                    );
                });
            });
            assert_visible_text_fits(out, width, "home");

            app.tab = Tab::Cloud;
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    assert!(
                        ui.min_rect().right() <= width + 2.,
                        "cloud right {} > {width}",
                        ui.min_rect().right()
                    );
                });
            });
            assert_visible_text_fits(out, width, "cloud");

            app.remote.query = nas::Query {
                section: nas::Section::Albums,
                index: 0,
            };
            app.remote.page = Some(nas::Page {
                groups: vec![group.clone(), group.clone()],
                tracks: Vec::new(),
                more: true,
            });
            app.tab = Tab::Nas;
            let mut right = 0.;
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    right = ui.min_rect().right();
                });
            });
            if right > width + 2. {
                let mut detail = Vec::new();
                for item in &out.shapes {
                    let b = item.shape.visual_bounding_rect();
                    if b.right() > width + 2. {
                        detail.push(format!("{:?} {:?}", b, item.shape));
                    }
                }
                panic!("nas grid right {right} > {width}: {}", detail.join(" | "));
            }
            assert_visible_text_fits(out, width, "nas grid");

            app.remote.parent = Some(nas::Query {
                section: nas::Section::Albums,
                index: 0,
            });
            app.remote.query = nas::Query {
                section: nas::Section::Group(group.clone()),
                index: 0,
            };
            app.remote.page = Some(nas::Page {
                groups: Vec::new(),
                tracks: vec![track.clone(), second.clone()],
                more: false,
            });
            app.remote.selected = None;
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    assert!(
                        ui.min_rect().right() <= width + 2.,
                        "nas tracks right {} > {width}",
                        ui.min_rect().right()
                    );
                });
            });
            assert_visible_text_fits(out, width, "nas tracks");

            app.remote.selected = Some(track.id.clone());
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    assert!(
                        ui.min_rect().right() <= width + 2.,
                        "nas detail right {} > {width}",
                        ui.min_rect().right()
                    );
                });
            });
            assert_visible_text_fits(out, width, "nas detail");
        }
    }
    app.tab = Tab::Nas;
    app.remote.parent = Some(nas::Query {
        section: nas::Section::Albums,
        index: 0,
    });
    let alignment_group = nas::Group {
        id: group.id.clone(),
        title: "合成专辑".into(),
        by: "合成歌手".into(),
        count: 2,
        album: true,
        art: String::new(),
    };
    app.remote.query = nas::Query {
        section: nas::Section::Group(alignment_group),
        index: 0,
    };
    app.remote.page = Some(nas::Page {
        groups: Vec::new(),
        tracks: vec![track.clone(), second.clone()],
        more: false,
    });
    app.remote.selected = None;
    let out = ctx.run(input(470.), |ctx| {
        CentralPanel::default().show(ctx, |ui| {
            app.ui(ui, &mut cx);
        });
    });
    let mut detail_x = Vec::new();
    for item in out.shapes {
        if let egui::Shape::Text(text) = item.shape {
            if text.galley.text() == "详情" {
                detail_x.push(text.visual_bounding_rect().left());
            }
        }
    }
    assert!(
        detail_x.len() >= 2,
        "both NAS track rows must show detail: {detail_x:?}"
    );
    for x in &detail_x {
        assert!(
            (x - detail_x[0]).abs() < 0.5,
            "NAS control columns must align: {detail_x:?}"
        );
    }
    ctx.set_zoom_factor(1.4);
    for tab in [Tab::Home, Tab::Cloud] {
        app.tab = tab;
        let out = ctx.run(input(470.), |ctx| {
            CentralPanel::default().show(ctx, |ui| {
                app.ui(ui, &mut cx);
                assert!(ui.min_rect().right() <= 472., "zoomed layout overflow");
            });
        });
        assert_visible_text_fits(out, 470., "zoomed 140%");
    }
    ctx.set_zoom_factor(1.0);
    app.tab = Tab::Nas;
    app.remote.selected = Some(track.id.clone());
    assert!(app.back());
    assert!(app.remote.selected.is_none());
}

#[test]
fn empty_cloud_nas_and_home_remain_readable_without_art_or_data() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.loaded = true;
    app.db.nas_art = false;
    let mut profile = nas::Profile::default();
    profile.address = "https://music.example.invalid".into();
    profile.user = "sample".into();
    profile.password = "synthetic".into();
    profile.account = "b".repeat(32);
    app.remote.profile = Some(profile);
    app.remote.page = Some(nas::Page::default());
    app.remote.query = nas::Query {
        section: nas::Section::Albums,
        index: 0,
    };
    for (width, dark) in [(360., false), (470., true)] {
        ctx.set_theme(if dark {
            egui::Theme::Dark
        } else {
            egui::Theme::Light
        });
        for (tab, expected) in [
            (Tab::Home, "本地音乐"),
            (Tab::Local, "本机音乐"),
            (Tab::Cloud, "还没有可用歌单"),
            (Tab::Nas, "这一页没有音乐"),
        ] {
            app.tab = tab;
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    assert!(ui.min_rect().right() <= width + 2.);
                });
            });
            let seen = out.shapes.iter().any(|item| match &item.shape {
                egui::Shape::Text(text) => text.galley.text().contains(expected),
                _ => false,
            });
            assert!(seen, "missing empty-state text {expected} at {width}");
            assert_visible_text_fits(out, width, "empty state");
        }
    }
}

fn visible_text_right(out: &egui::FullOutput) -> f32 {
    out.shapes
        .iter()
        .filter_map(|item| match &item.shape {
            egui::Shape::Text(text) if !text.galley.text().is_empty() => {
                let b = text.visual_bounding_rect();
                item.clip_rect.intersects(b).then_some(b.right())
            }
            _ => None,
        })
        .fold(0., f32::max)
}

fn queue_shape(app: &Music) -> (usize, usize, u64, &'static str) {
    (
        app.db.queue.slots.len(),
        app.db.queue.index,
        app.db.queue.ms,
        app.db.queue.mode.label(),
    )
}

#[test]
fn page_queries_survive_same_account_and_clear_on_auth_or_disable() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.restore(cx.store);
    app.cloud.enter(cx.store);

    let track = recording("海风");
    app.index_tracks(vec![track.clone()]);
    assert!(app
        .db
        .queue
        .replace(vec![track.id.clone(), track.id.clone()], 1, 3000, &[]));
    let queue = queue_shape(&app);

    app.go(Tab::All);
    app.search = "合成查询".into();
    app.go(Tab::Cloud);
    let key = "b".repeat(24);
    app.cloud.entries = vec![super::netease_cloud::CloudEntry {
        key: key.clone(),
        name: "同账号歌单".into(),
        count: 3,
    }];
    app.cloud.open = Some(super::netease_cloud::CloudOpen {
        songs: Default::default(),
        key: key.clone(),
        snapshot: super::bridge::Snapshot::netease_cloud("同账号歌单", &[], 1).unwrap(),
    });
    app.cloud.query = "筛选歌单".into();
    app.cloud.filter = super::netease_cloud::CloudFilter::Local;
    let view = app.view.value();

    app.go(Tab::All);
    assert_eq!(app.search, "合成查询");
    assert_eq!(app.cloud.query, "筛选歌单");
    assert_eq!(app.cloud.filter, super::netease_cloud::CloudFilter::Local);
    assert_eq!(app.cloud.entries.len(), 1);
    assert!(app.cloud.open.is_some());
    assert_eq!(app.view.value(), view);
    assert_eq!(queue_shape(&app), queue);

    app.go(Tab::Cloud);
    assert_eq!(app.cloud.query, "筛选歌单");
    assert!(app.cloud.open.is_some());
    app.go(Tab::All);
    assert_eq!(app.search, "合成查询");

    crate::pages::devices::set_read_for_test(
        &mut *cx.store,
        "https://example.invalid",
        Some(&"a".repeat(43)),
    );
    app.tick(&ctx, &mut cx);
    assert!(app.search.is_empty());
    assert!(app.page_queries.is_empty());
    assert!(app.cloud.query.is_empty());
    assert_eq!(app.cloud.filter, super::netease_cloud::CloudFilter::All);
    assert!(app.cloud.entries.is_empty());
    assert!(app.cloud.open.is_none());
    assert_ne!(app.view.value(), view);
    assert_eq!(queue_shape(&app), queue);

    // The UI entry point also notices a second credential/account change even
    // before the next background tick.
    app.search = "第二次账号查询".into();
    app.cloud.entries = vec![super::netease_cloud::CloudEntry {
        key: "c".repeat(24),
        name: "上一账号歌单".into(),
        count: 1,
    }];
    app.cloud.query = "上一账号筛选".into();
    app.cloud.filter = super::netease_cloud::CloudFilter::Bound;
    crate::pages::devices::set_read_for_test(
        &mut *cx.store,
        "https://example.invalid",
        Some(&"b".repeat(43)),
    );
    let _ = ctx.run(input(470.), |ctx| {
        CentralPanel::default().show(ctx, |ui| {
            app.ui(ui, &mut cx);
        });
    });
    assert!(app.search.is_empty());
    assert!(app.page_queries.is_empty());
    assert!(app.cloud.query.is_empty());
    assert_eq!(app.cloud.filter, super::netease_cloud::CloudFilter::All);
    assert!(app.cloud.entries.is_empty());
    assert_eq!(queue_shape(&app), queue);

    app.search = "停用前查询".into();
    app.cloud.query = "停用前筛选".into();
    app.cloud.filter = super::netease_cloud::CloudFilter::Local;
    app.cloud.entries = vec![super::netease_cloud::CloudEntry {
        key: "d".repeat(24),
        name: "停用前歌单".into(),
        count: 2,
    }];
    let before_disable = app.view.value();
    app.deactivate(&mut cx);
    assert!(app.search.is_empty());
    assert!(app.page_queries.is_empty());
    assert!(app.cloud.query.is_empty());
    assert_eq!(app.cloud.filter, super::netease_cloud::CloudFilter::All);
    assert!(app.cloud.entries.is_empty());
    assert_ne!(app.view.value(), before_disable);
    app.restore(cx.store);
    assert_eq!(queue_shape(&app), queue);
    assert!(app.search.is_empty());
    assert!(app.cloud.entries.is_empty());
}

#[test]
fn long_cloud_detail_fits_narrow_and_keyboard_back_closes_it_before_leaving() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.loaded = true;
    app.cloud.enter(cx.store);
    let long = "合成超长歌单标题".repeat(12);
    let long_song = "合成超长歌曲名称".repeat(10);
    let tracks = vec![json!({
        "name": long_song,
        "ar": [{"name": "合成歌手"}],
        "al": {"name": "合成专辑"},
        "dt": 191000
    })];
    let snapshot = super::bridge::Snapshot::netease_cloud(&long, &tracks, 100).unwrap();
    let key = "b".repeat(24);
    app.cloud.entries = vec![super::netease_cloud::CloudEntry {
        key: key.clone(),
        name: long.clone(),
        count: 1,
    }];
    app.cloud.open = Some(super::netease_cloud::CloudOpen {
        songs: Default::default(),
        key: key.clone(),
        snapshot,
    });
    app.cloud.query = "合成".into();
    app.cloud.filter = super::netease_cloud::CloudFilter::Bound;
    let track = recording("海风");
    app.index_tracks(vec![track.clone()]);
    assert!(app
        .db
        .queue
        .replace(vec![track.id.clone(), track.id.clone()], 0, 1200, &[]));
    let queue = queue_shape(&app);
    app.go(Tab::All);
    app.search = "保留查询".into();
    app.go(Tab::Cloud);

    for width in [360., 470., 1400.] {
        for dark in [false, true] {
            ctx.set_theme(if dark {
                egui::Theme::Dark
            } else {
                egui::Theme::Light
            });
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                });
            });
            let seen_title = out.shapes.iter().any(|item| match &item.shape {
                egui::Shape::Text(text) => text.galley.text().contains("合成超长歌单标题"),
                _ => false,
            });
            assert!(seen_title, "detail title missing at {width}");
            let max_right = visible_text_right(&out);
            assert!(
                max_right <= width + 2.,
                "detail overflow at {width}: {max_right}"
            );
            if width > 1000. {
                let title_width = out
                    .shapes
                    .iter()
                    .find_map(|item| match &item.shape {
                        egui::Shape::Text(text)
                            if text.galley.text().contains("合成超长歌单标题") =>
                        {
                            Some(text.visual_bounding_rect().width())
                        }
                        _ => None,
                    })
                    .unwrap();
                assert!(
                    title_width <= views::DETAIL_MAX_WIDTH + 2.,
                    "detail title stretched: {title_width}"
                );
            }
            assert_visible_text_fits(out, width, "cloud detail");
        }
    }
    assert_eq!(app.tab, Tab::Cloud);
    assert!(app.back());
    assert!(app.cloud.open.is_none());
    assert_eq!(app.tab, Tab::Cloud);
    assert_eq!(app.cloud.query, "合成");
    assert_eq!(app.cloud.filter, super::netease_cloud::CloudFilter::Bound);
    assert_eq!(app.cloud.entries.len(), 1);
    assert_eq!(queue_shape(&app), queue);
    assert!(app.back());
    assert_eq!(app.tab, Tab::All);
    assert_eq!(app.search, "保留查询");
    assert_eq!(app.cloud.query, "合成");
    assert_eq!(app.cloud.filter, super::netease_cloud::CloudFilter::Bound);
    assert_eq!(app.cloud.entries.len(), 1);
    assert_eq!(queue_shape(&app), queue);

    let list_key = "long-local-list".to_string();
    app.db.playlists.insert(
        list_key.clone(),
        library::List {
            title: long,
            songs: vec![track.id.clone()],
            netease: false,
        },
    );
    app.go(Tab::List(list_key));
    let out = ctx.run(input(360.), |ctx| {
        CentralPanel::default().show(ctx, |ui| {
            app.ui(ui, &mut cx);
        });
    });
    assert_visible_text_fits(out, 360., "long local playlist title");
    assert_eq!(queue_shape(&app), queue);
}

#[test]
fn music_fills_the_window_and_sparse_covers_stay_compact() {
    assert_eq!(views::detail_width(1400.), 760.);
    assert_eq!(views::detail_width(360.), 360.);
    for width in [960., 1400., 2308., 3588.] {
        let (cols, cell) = views::cloud_wall_grid(width, 50);
        assert!((140.0..=220.).contains(&cell));
        let used = cols as f32 * cell + (cols - 1) as f32 * views::CLOUD_WALL_GAP;
        assert!((used - (width - 16.)).abs() < 0.01);
        let (cols, cell) = views::home_cover_grid(width, 50);
        assert!((132.0..=200.).contains(&cell));
        assert!((cols as f32 * cell + (cols - 1) as f32 * 12. - width).abs() < 0.01);
        if width > 960. {
            assert!(cols > 6);
        }
    }
    let (cols, cell) = views::cloud_wall_grid(2308., 1);
    assert_eq!(cols, 1);
    assert!(cell <= 220.);
    let (cols, cell) = views::home_cover_grid(1400., 1);
    assert_eq!(cols, 1);
    assert!(cell <= 200.);

    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.loaded = true;
    app.cloud.enter(cx.store);
    let track = recording("海风");
    app.index_tracks(vec![track]);
    app.cloud.entries = vec![super::netease_cloud::CloudEntry {
        key: "b".repeat(24),
        name: "合成单张歌单".into(),
        count: 1,
    }];
    assert!(app.db.queue.replace(app.db.sort_ids.clone(), 0, 0, &[]));
    for (tab, label) in [
        (Tab::Home, "home wide"),
        (Tab::Cloud, "cloud wide"),
        (Tab::Queue, "queue wide"),
    ] {
        app.tab = tab;
        for dark in [false, true] {
            ctx.set_theme(if dark {
                egui::Theme::Dark
            } else {
                egui::Theme::Light
            });
            for width in [1400., 2308., 470.] {
                let out = ctx.run(input(width), |ctx| {
                    CentralPanel::default().show(ctx, |ui| {
                        app.ui(ui, &mut cx);
                    });
                });
                let right = visible_text_right(&out);
                if width > 1000. && app.tab == Tab::Queue {
                    assert!(
                        right > width - 140.,
                        "queue controls stopped at {right} for {width}"
                    );
                }
                if width > 1000. && app.tab == Tab::Home {
                    assert!(
                        right > width * 0.66,
                        "home shortcuts stopped at {right} for {width}"
                    );
                }
                assert_visible_text_fits(out, width, label);
            }
        }
    }
}
#[test]
fn details_and_preferences_fit_and_back_preserves_playlist_and_queue() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.restore(cx.store);
    let t = recording(&"合成长歌名".repeat(12));
    app.index_tracks(vec![t.clone()]);
    app.db.queue.add(t.id.clone(), false);
    let before = queue_shape(&app);
    app.go(Tab::Cloud);
    let ctx = egui::Context::default();
    crate::shell::configure(&ctx);
    for width in [360., 470., 960.] {
        for panel in [
            details::Panel::Song(t.id.clone()),
            details::Panel::Preferences,
        ] {
            app.panel = Some(panel);
            let out = ctx.run(input(width), |ctx| {
                CentralPanel::default().show(ctx, |ui| {
                    app.ui(ui, &mut cx);
                    assert!(ui.min_rect().right() <= width + 2.);
                });
            });
            assert_visible_text_fits(out, width, "song detail/settings");
            assert!(app.back());
            assert_eq!(app.tab, Tab::Cloud);
            assert!(app.panel.is_none());
            assert_eq!(before, queue_shape(&app));
        }
    }
}

#[test]
fn clicking_a_playlist_title_starts_at_that_occurrence_and_details_leave_it_alone() {
    let ctx = egui::Context::default();
    crate::shell::configure(&ctx);
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut app = Music::default();
    app.restore(cx.store);
    app.cloud.enter(cx.store);
    let mut a = recording("合成前奏");
    let mut b = recording("合成尾声");
    // A deliberately absent source exercises queue dispatch without opening an audio device.
    a.source = Source::Local(cx.store.dir().join("absent-a.wav"));
    b.source = Source::Local(cx.store.dir().join("absent-b.wav"));
    app.index_tracks(vec![a.clone(), b.clone()]);
    let rows = ["合成前奏", "未匹配样例", "合成尾声"].map(|name| {
        json!({
            "name":name,"ar":[{"name":"乐手"}],"al":{"name":"有声"},"dt":191000
        })
    });
    app.cloud.open = Some(netease_cloud::CloudOpen {
        key: "f".repeat(24),
        snapshot: Snapshot::netease_cloud("合成歌单", &rows, 1).unwrap(),
        songs: Default::default(),
    });
    app.go(Tab::Cloud);
    let mut click = |app: &mut Music, title: &str| {
        let mut pos = egui::Pos2::ZERO;
        for press in [None, None, Some(true), Some(false)] {
            let mut raw = input(976.);
            if let Some(pressed) = press {
                raw.events.push(egui::Event::PointerMoved(pos));
                raw.events.push(egui::Event::PointerButton {
                    pos,
                    button: egui::PointerButton::Primary,
                    pressed,
                    modifiers: Default::default(),
                });
            }
            let output = ctx.run(raw, |ctx| {
                CentralPanel::default().show(ctx, |ui| app.ui(ui, &mut cx));
            });
            if press.is_none() {
                pos = output
                    .shapes
                    .iter()
                    .find_map(|item| match &item.shape {
                        egui::Shape::Text(t) if t.galley.text() == title => {
                            Some(t.visual_bounding_rect().center())
                        }
                        _ => None,
                    })
                    .expect("visible song title");
            }
        }
    };
    click(&mut app, "合成尾声");
    assert_eq!(app.db.queue.ids(), [a.id, b.id]);
    assert_eq!(app.db.queue.index, 1);
    assert!(app.player.is_some());
    let before = queue_shape(&app);
    click(&mut app, "未匹配样例");
    assert!(matches!(app.panel, Some(details::Panel::Missing(_))));
    assert_eq!(before, queue_shape(&app));
    assert!(app.back());
    assert!(app.cloud.open.is_some());
}
