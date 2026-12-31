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
    assert_eq!(Page::Library.id(), "library");
    assert_eq!(Page::Library.title(), "工具组");
    assert_eq!(Page::Interests.title(), "兴趣馆");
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
            (Settings, settings::Section::Updates),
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
    assert_eq!(layouts, 40);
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

#[test]
fn shelf_hides_only_known_empty_counts_and_preserves_content() {
    let mut store = Store::memory();
    for (p, title, detail) in [
        (Books, "书房", "0 本藏书 · 读完 0 本"),
        (Music, "音乐", "0 首音乐 · 0 张歌单"),
        (Feeds, "RSS 阅读", "0 篇未读 · 0 个来源"),
        (Interests, "0 条收藏", "0 条有日期  ·  0 个新版本"),
        (Blog, "0 篇本机副本", "文章 0  ·  知识库 0"),
        (Ai, "0 项 AI 订阅", "连接服务或导入快照"),
        (Nodes, "0 个套餐", "流量与到期提醒"),
        (Devices, "设备管理", "本机采样与只读连接"),
        (Sync, "尚未配对", "0 类内容 · 0 项待核对"),
    ] {
        store.summary(p.id(), title, detail);
        assert_eq!(p.card_summary(&store), None, "{p:?}");
        assert_ne!(p.hint(), p.title());
        assert_eq!(store.get_summary(p.id()).unwrap().0, title);
    }
    for (p, title, detail, want) in [
        (Books, "书房", "3 本藏书 · 读完 0 本", "3 本藏书"),
        (Feeds, "RSS 阅读", "0 篇未读 · 2 个来源", "2 个来源"),
        (Music, "0 点的歌", "12 首音乐 · 0 张歌单", "0 点的歌"),
        (Devices, "0 / 2 台在线", "只读采样", "0 / 2 台在线"),
        (Sync, "等待重试", "0 类内容 · 2 项待核对", "等待重试"),
    ] {
        store.summary(p.id(), title, detail);
        let (main, sub) = p.card_summary(&store).unwrap();
        assert_eq!(main, want);
        assert!(!sub.starts_with("0 "));
    }
    set_enabled(&mut store, Music, false).unwrap();
    assert!(Music.card_summary(&store).is_none());
}

#[test]
fn icon_choices_change_the_sidebar_and_survive_restart_without_changing_layout() {
    use icons::Choice;
    let (ctx, mut app) = fixture();
    let old = serde_json::json!({"compact":true,"zoom":115});
    app.store.put(DESK, &old).unwrap();
    let legacy = Prefs::load(&app.store);
    assert!(legacy.compact);
    assert_eq!(legacy.icon, Choice::Paws);
    app.store
        .put(DESK, &serde_json::json!({"icon":"future","zoom":105}))
        .unwrap();
    let future = Prefs::load(&app.store);
    assert_eq!((future.icon, future.zoom), (Choice::Paws, 105));
    assert_eq!(app.prefs.icon, Choice::Paws);
    app.go(Settings);
    let size = [1260., 1500.];
    let _ = frame(&ctx, &mut app, size, vec![]);
    let default = app.prefs.clone();
    for (title, icon) in [
        ("捧花", Choice::Flowers),
        ("听音乐", Choice::Music),
        ("伸懒腰", Choice::Stretch),
        ("搓手手", Choice::Paws),
    ] {
        let pos = frame(&ctx, &mut app, size, vec![])
            .shapes
            .into_iter()
            .find_map(|s| match s.shape {
                egui::Shape::Text(t) if t.galley.text() == title => {
                    Some(t.visual_bounding_rect().center())
                }
                _ => None,
            })
            .expect("visible icon in Settings");
        let old = app.art.logo.id();
        for pressed in [true, false] {
            frame(
                &ctx,
                &mut app,
                size,
                vec![
                    Event::PointerMoved(pos),
                    Event::PointerButton {
                        pos,
                        pressed,
                        button: egui::PointerButton::Primary,
                        modifiers: Modifiers::NONE,
                    },
                ],
            );
        }
        assert_ne!(app.art.logo.id(), old);
        assert_eq!(app.prefs.icon, icon);
        let restored = Prefs::load(&app.store);
        assert_eq!(restored.icon, icon);
        assert_eq!(restored.dock, default.dock);
        assert_eq!(restored.zoom, default.zoom);
        assert_eq!(restored.cards, default.cards);
    }
}

#[test]
fn home_prioritizes_real_content_and_shows_continue_entries() {
    let (ctx, mut app) = fixture();
    let size = [900., 760.];
    let texts = |shell: &mut Shell| {
        let out = frame(&ctx, shell, size, vec![]);
        out.shapes
            .into_iter()
            .filter_map(|item| match item.shape {
                egui::Shape::Text(text) => Some(text.galley.text().to_owned()),
                _ => None,
            })
            .collect::<Vec<_>>()
    };
    let empty = texts(&mut app);
    assert!(empty.iter().any(|text| text.contains("从工具组开始")));
    assert!(!empty.iter().any(|text| text == "可用内容"));

    app.store
        .summary("music", "合成旋律", "12 首音乐 · 2 张歌单");
    app.store
        .summary("feeds", "RSS 阅读", "4 篇未读 · 2 个来源");
    app.prefs.recent = vec![Feeds, Music];
    let populated = texts(&mut app);
    assert!(populated.iter().any(|text| text == "可用内容"));
    assert!(populated.iter().any(|text| text.contains("合成旋律")));
    assert!(populated.iter().any(|text| text == "继续读文章"));
    assert!(populated
        .iter()
        .any(|text| text.contains("可用内容 · RSS 阅读")));
    let out = frame(&ctx, &mut app, size, vec![]);
    let pos = out
        .shapes
        .into_iter()
        .find_map(|item| match item.shape {
            egui::Shape::Text(text) if text.galley.text() == "合成旋律" => {
                Some(text.visual_bounding_rect().center())
            }
            _ => None,
        })
        .expect("music continue card must show real track content");
    for pressed in [true, false] {
        let _ = frame(
            &ctx,
            &mut app,
            size,
            vec![
                Event::PointerMoved(pos),
                Event::PointerButton {
                    pos,
                    pressed,
                    button: egui::PointerButton::Primary,
                    modifiers: Modifiers::NONE,
                },
            ],
        );
    }
    assert_eq!(app.current, Music);
    app.go(Home);

    // Disabled or empty modules never become continuation entries.
    set_enabled(&mut app.store, Feeds, false).unwrap();
    app.prefs.recent.retain(|page| *page != Feeds);
    let without_feeds = texts(&mut app);
    assert!(without_feeds
        .iter()
        .any(|text| text.contains("可用内容 · 音乐")));
    assert!(!without_feeds.iter().any(|text| text == "继续读文章"));

    // Long synthetic summaries stay inside narrow and wide workbench layouts.
    app.store.summary(
        "music",
        "长标题".repeat(80).as_str(),
        "长说明".repeat(90).as_str(),
    );
    for width in [486., 680., 1260.] {
        let out = frame(&ctx, &mut app, [width, 740.], vec![]);
        for item in out.shapes {
            if let egui::Shape::Text(text) = item.shape {
                let b = text.visual_bounding_rect();
                if !item.clip_rect.intersects(b) || text.galley.text().is_empty() {
                    continue;
                }
                assert!(b.right() <= width + 2., "home text clipped {b:?}");
                assert!(!text.galley.text().contains("used twice"));
            }
        }
    }
}

#[test]
fn startup_shortcut_only_navigates_and_sync_respects_disabled_state() {
    let (ctx, mut app) = fixture();
    let size = [760., 570.];
    app.settings.section = settings::Section::Cards;
    set_enabled(&mut app.store, Sync, false).unwrap();
    let find = |frame: egui::FullOutput, title: &str| {
        frame.shapes.into_iter().find_map(|item| match item.shape {
            egui::Shape::Text(t) if t.galley.text() == title => {
                Some(t.visual_bounding_rect().center())
            }
            _ => None,
        })
    };
    let _ = frame(&ctx, &mut app, size, vec![]);
    assert!(find(frame(&ctx, &mut app, size, vec![]), "同步与互传").is_none());
    let pos = find(frame(&ctx, &mut app, size, vec![]), "开机自启").unwrap();
    for pressed in [true, false] {
        frame(
            &ctx,
            &mut app,
            size,
            vec![
                Event::PointerMoved(pos),
                Event::PointerButton {
                    pos,
                    pressed,
                    button: egui::PointerButton::Primary,
                    modifiers: Modifiers::NONE,
                },
            ],
        );
    }
    assert_eq!(app.current, Settings);
    assert!(app.settings.section == settings::Section::General);
    assert!(find(frame(&ctx, &mut app, size, vec![]), "启动与登录").is_some());
    app.go(Home);
    set_enabled(&mut app.store, Sync, true).unwrap();
    assert!(find(frame(&ctx, &mut app, size, vec![]), "同步与互传").is_some());
}

#[test]
fn navigation_keeps_reading_turning_unified_widgets_and_device_ops_discoverable() {
    assert!(Books.matches("翻页"));
    assert!(Devices.matches("设备详情") && Devices.matches("网关") && Devices.matches("巡检"));
    assert_eq!(Devices.section(), Ai.section());
    assert!(Settings.matches("统一小组件") && Settings.matches("设备与巡检"));
}

#[test]
fn ledger_lock_clears_private_query_and_draft_without_disabling_navigation() {
    let (ctx, mut app) = fixture();
    app.enable(Ledger, true);
    app.go(Ledger);
    app.open(Ledger, "合成账目 123".into(), true);
    let size = [840., 780.];
    frame(&ctx, &mut app, size, vec![]);
    frame(&ctx, &mut app, size, vec![key(Key::K, Modifiers::COMMAND)]);
    let draft = app.search.as_mut().unwrap();
    assert_eq!(draft.draft, "合成账目 123");
    draft.draft = "还有未提交的合成查询".into();
    assert!(!app.scrub_ledger_search(false, false));
    assert!(app.scrub_ledger_search(false, true));
    assert!(app.query.is_empty());
    assert!(app.search.is_none());
    assert!(app
        .history
        .iter()
        .all(|(page, q)| *page != Ledger || q.is_empty()));
    frame(&ctx, &mut app, size, vec![key(Key::K, Modifiers::COMMAND)]);
    assert!(app.search.as_ref().unwrap().draft.is_empty());
    assert!(!app.scrub_ledger_search(true, true));
    assert!(app.search.is_some());
    app.open(Home, "其他页面".into(), true);
    assert!(!app.scrub_ledger_search(false, true));
    assert_eq!(app.query, "其他页面");
}

#[test]
fn opening_the_palette_with_enter_in_the_same_frame_keeps_rss_unread() {
    let (ctx, mut app) = fixture();
    let size = [1280., 780.];
    app.enable(Feeds, true);
    app.go(Feeds);
    let rss = crate::pages::feeds::Feeds::unread_fixture(&mut app.store);
    app.sessions.feeds = Some(Box::new(rss));
    let preview = |out: &egui::FullOutput| {
        out.shapes
            .iter()
            .any(|s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text() == "开始阅读"))
    };
    assert!(preview(&frame(&ctx, &mut app, size, vec![])));
    let pending = app.store.pending().len();
    let opening = frame(
        &ctx,
        &mut app,
        size,
        vec![
            key(Key::K, Modifiers::COMMAND),
            key(Key::Enter, Modifiers::NONE),
        ],
    );
    assert!(app.search.is_some());
    assert!(preview(&opening));
    assert_eq!(app.store.pending().len(), pending);
    frame(&ctx, &mut app, size, vec![Event::Text("rustdesk".into())]);
    frame(&ctx, &mut app, size, vec![key(Key::Enter, Modifiers::NONE)]);
    assert_eq!(app.current, Tools);
    assert!(app.search.is_none());
}

#[test]
fn palette_ime_commit_and_button_enter_keep_the_input_and_result_separate() {
    let (ctx, mut app) = fixture();
    let size = [760., 570.];
    let render = |app: &mut Shell, events| frame(&ctx, app, size, events);
    render(&mut app, vec![]);
    render(&mut app, vec![key(Key::K, Modifiers::COMMAND)]);
    render(&mut app, vec![]);
    let previous = app.current;
    let input = ctx
        .memory(|m| m.focused())
        .expect("palette must focus its input");
    render(
        &mut app,
        vec![
            Event::Ime(egui::ImeEvent::Enabled),
            Event::Ime(egui::ImeEvent::Preedit("yin".into())),
        ],
    );
    render(
        &mut app,
        vec![
            Event::Ime(egui::ImeEvent::Commit("音乐".into())),
            key(Key::Enter, Modifiers::NONE),
        ],
    );
    assert_eq!(app.current, previous, "candidate commit cannot open a page");
    assert!(app.search.is_some());
    render(&mut app, vec![Event::Ime(egui::ImeEvent::Disabled)]);
    assert_eq!(app.search.as_ref().unwrap().draft, "音乐");
    assert!(ctx.memory(|m| m.has_focus(input)));
    render(&mut app, vec![]);
    ctx.memory_mut(|m| m.request_focus(input.with("clear")));
    render(&mut app, vec![key(Key::Enter, Modifiers::NONE)]);
    assert_eq!(app.current, previous);
    assert!(app.search.as_ref().is_some_and(|s| s.draft.is_empty()));
    assert!(ctx.memory(|m| m.has_focus(input)));
    render(
        &mut app,
        vec![
            Event::Ime(egui::ImeEvent::Enabled),
            Event::Ime(egui::ImeEvent::Preedit("shu".into())),
        ],
    );
    render(
        &mut app,
        vec![
            key(Key::Escape, Modifiers::NONE),
            Event::Ime(egui::ImeEvent::Preedit(String::new())),
            Event::Ime(egui::ImeEvent::Disabled),
        ],
    );
    assert!(app.search.as_ref().is_some_and(|s| s.draft.is_empty()));
    assert!(ctx.memory(|m| m.has_focus(input)));
    render(&mut app, vec![Event::Text("音乐".to_owned())]);
    render(&mut app, vec![key(Key::Enter, Modifiers::NONE)]);
    assert_eq!(app.current, Music);
    assert!(app.search.is_none());
}
