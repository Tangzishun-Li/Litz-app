use super::*;
use crate::shared::Store;
use pages::Page::*;
use prefs::set_enabled;

#[test]
fn dock_swaps_hides_and_recovers_without_erasing_data() {
    let mut store = Store::memory();
    assert!(!live(&store, Ledger));
    let mut prefs = Prefs::load(&store);
    prefs.pin(0, Music);
    assert_eq!(prefs.dock, [Music, Library, Books]);
    prefs.pin(1, Feeds);
    store.put(DESK, &prefs).unwrap();
    store.put("music.fixture.v1", &17).unwrap();
    set_enabled(&mut store, Music, false).unwrap();
    assert!(!live(&store, Music));
    assert_eq!(Prefs::load(&store).dock, [Music, Feeds, Books]);
    set_enabled(&mut store, Music, true).unwrap();
    assert_eq!(store.get::<usize>("music.fixture.v1"), Some(17));
    assert!(live(&store, Music));
    assert!(!live(&store, Ledger));
}

#[test]
fn root_routes_are_unique_and_non_disableable() {
    let mut store = Store::memory();
    for p in Page::all() {
        assert_eq!(Page::parse(p.id()), Some(p));
        set_enabled(&mut store, p, false).unwrap();
        assert_eq!(live(&store, p), !p.is_module());
    }
}

use egui::{Event, Key, Modifiers, RawInput};

fn frame(
    ctx: &egui::Context,
    shell: &mut Shell,
    size: [f32; 2],
    events: Vec<Event>,
) -> egui::FullOutput {
    ctx.run(
        RawInput {
            screen_rect: Some(egui::Rect::from_min_size(egui::Pos2::ZERO, size.into())),
            focused: true,
            events,
            ..Default::default()
        },
        |ctx| shell.show(ctx),
    )
}

fn key(k: Key, m: Modifiers) -> Event {
    Event::Key {
        key: k,
        physical_key: None,
        pressed: true,
        repeat: false,
        modifiers: m,
    }
}

fn fixture() -> (egui::Context, Shell) {
    let ctx = egui::Context::default();
    configure(&ctx);
    let shell = Shell::new(&ctx, Store::memory());
    (ctx, shell)
}

#[test]
fn native_views_fit_compact_zoomed_and_wide_windows() {
    let (ctx, mut shell) = fixture();
    shell.store.summary(
        "tools",
        "合成名称".repeat(90).as_str(),
        "长摘要".repeat(90).as_str(),
    );
    shell.prefs.cards.push(Tools);
    let mut layouts = 0;
    for (width, height, dark) in [
        (486., 350., true),
        (680., 490., false),
        (1000., 640., true),
        (1260., 820., false),
        (1780., 980., true),
    ] {
        ctx.set_theme(if dark {
            egui::Theme::Dark
        } else {
            egui::Theme::Light
        });
        for (page, section) in [
            (Home, settings::Section::General),
            (Library, settings::Section::General),
            (Settings, settings::Section::General),
            (Settings, settings::Section::Modules),
            (Settings, settings::Section::Cards),
            (Settings, settings::Section::Keys),
            (Tools, settings::Section::General),
        ] {
            shell.go(page);
            shell.settings.section = section;
            let _ = frame(&ctx, &mut shell, [width, height], vec![]);
            let out = frame(&ctx, &mut shell, [width, height], vec![]);
            let mut texts = 0;
            for obj in out.shapes {
                if let egui::Shape::Text(text) = obj.shape {
                    let b = text.visual_bounding_rect();
                    if !obj.clip_rect.intersects(b) || text.galley.text().is_empty() {
                        continue;
                    }
                    assert!(
                        b.right() <= width + 2. && b.left() >= -1.,
                        "{page:?} width {width} text clipped {b:?} {:?}",
                        text.galley.text()
                    );
                    assert!(
                        !text.galley.text().contains("used twice"),
                        "duplicate control"
                    );
                    texts += 1;
                }
            }
            assert!(texts > 2, "empty page {page:?}");
            layouts += 1;
        }
    }
    assert_eq!(layouts, 35);
}

#[test]
fn shortcuts_search_and_disabling_preserve_access_boundaries() {
    let (ctx, mut app) = fixture();
    let size = [1150., 700.];
    frame(&ctx, &mut app, size, vec![]);
    assert!(app.sessions.ledger.is_none());
    assert!(app.sessions.tools.is_some());
    app.enable(Tools, false);
    assert!(app.sessions.tools.is_none());
    assert!(!app.smoke_step("tools"));
    assert!(!app.smoke_step("typo"));
    assert!(!app.results("rustdesk").iter().any(|(p, _)| *p == Tools));
    app.enable(Tools, true);
    frame(
        &ctx,
        &mut app,
        size,
        vec![key(Key::Num3, Modifiers::COMMAND)],
    );
    assert_eq!(app.current, Library);
    assert!(app.sessions.tools.is_some());
    frame(&ctx, &mut app, size, vec![key(Key::K, Modifiers::COMMAND)]);
    assert!(app.search.is_some());
    frame(&ctx, &mut app, size, vec![Event::Text("rustdesk".into())]);
    frame(&ctx, &mut app, size, vec![key(Key::Enter, Modifiers::NONE)]);
    assert_eq!(app.current, Tools);
    assert!(app.query.is_empty());
    app.back();
    assert_eq!(app.current, Library);
    app.open(Tools, "sample".into(), true);
    app.enable(Tools, false);
    assert_eq!(app.current, Library);
    app.enable(Ledger, true);
    app.go(Ledger);
    frame(&ctx, &mut app, size, vec![]);
    assert!(app.sessions.ledger.is_some());
    assert_eq!(app.results("测试账目")[0], (Ledger, true));
    app.open(Ledger, "测试账目".into(), true);
    app.go(Home);
    assert!(app.sessions.ledger.is_none());
    assert!(app.history.iter().all(|(_, s)| !s.contains("测试账目")));
    assert!(!app.prefs.recent.contains(&Ledger));
    assert!(!app.results("测试账目").iter().any(|(p, _)| *p == Ledger));
}

#[test]
fn window_close_retry_and_discard_release_the_next_native_close() {
    let (ctx, mut app) = fixture();
    let close = |app: &mut Shell| {
        let mut raw = RawInput::default();
        raw.viewports
            .get_mut(&egui::ViewportId::ROOT)
            .unwrap()
            .events
            .push(egui::ViewportEvent::Close);
        let output = ctx.run(raw, |ctx| app.show(ctx));
        output.viewport_output[&egui::ViewportId::ROOT]
            .commands
            .iter()
            .any(|cmd| matches!(cmd, egui::ViewportCommand::CancelClose))
    };
    app.exit = Exit::Blocked;
    assert!(close(&mut app));
    app.shutdown().unwrap();
    assert_eq!(app.exit, Exit::Saved);
    assert!(!close(&mut app));
    app.exit = Exit::Discarded;
    app.store.put("fixture.unsaved", &1).unwrap();
    assert!(!close(&mut app));
    app.shutdown().unwrap();
    assert!(app.store.dirty());
}

#[test]
fn focused_text_editor_keeps_option_left_and_time_is_local() {
    let (ctx, mut app) = fixture();
    app.go(Settings);
    let edit = egui::Id::new("fixture.editor");
    let _ = ctx.run(
        RawInput {
            events: vec![key(Key::ArrowLeft, Modifiers::ALT)],
            ..Default::default()
        },
        |ctx| {
            ctx.memory_mut(|m| m.request_focus(edit));
            assert!(ctx.wants_keyboard_input());
            app.shortcuts(ctx);
        },
    );
    assert_eq!(app.current, Settings);
    assert!(!app.prefs.focus_time);
    app.activity
        .add(chrono::Local::now().date_naive(), 0, 45000);
    app.activity.save(&mut app.store).unwrap();
    assert!(app
        .store
        .get::<serde_json::Value>("shell.focus.v1")
        .is_some());
    assert!(app.store.pending().is_empty());
    app.activity.clear(&mut app.store);
    assert!(app
        .store
        .get::<serde_json::Value>("shell.focus.v1")
        .is_none());
}
