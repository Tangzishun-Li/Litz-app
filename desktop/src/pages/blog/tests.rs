use super::*;
use serde_json::json;

fn cx(store: &mut Store) -> Context<'_> {
    Context {
        store,
        navigate: None,
        notice: None,
        query: "",
    }
}

#[test]
fn local_drafts_autosave_survive_pause_and_require_confirmed_discard() {
    let ctx = egui::Context::default();
    let mut blog = Blog::default();
    let mut store = Store::memory();
    blog.tick(&ctx, &mut cx(&mut store));
    blog.create("wiki");
    let editor = blog.editor.as_mut().unwrap();
    let key = editor.draft.local.clone();
    editor.draft.title = "合成的知识库".into();
    editor.draft.body = "# 一级标题\n> 草稿".into();
    editor.dirty = Some(Instant::now() - Duration::from_secs(1));
    blog.tick(&ctx, &mut cx(&mut store));
    assert_eq!(blog.local[&key].kind, "wiki");
    assert!(!store.dirty());
    assert!(blog.perform(&mut store, Confirm::Discard).is_err());
    assert!(blog.perform(&mut store, Confirm::Publish).is_err());
    let editor = blog.editor.as_mut().unwrap();
    editor.draft.body.push_str("，续写");
    editor.dirty = Some(Instant::now());
    blog.deactivate(&mut cx(&mut store));
    blog.tick(&ctx, &mut cx(&mut store));
    assert!(blog.local[&key].body.ends_with("续写"));
    assert!(store.pending().is_empty());
    let mut editor = Editor::new(blog.local[&key].clone());
    editor.confirm = Some(Confirm::Discard);
    blog.editor = Some(editor);
    blog.perform(&mut store, Confirm::Discard).unwrap();
    assert!(blog.editor.is_none() && blog.local.is_empty());
    assert_eq!(store.get::<serde_json::Value>(KEY), Some(json!({})));
}

#[test]
fn invalid_draft_data_and_untrusted_origins_cannot_be_replaced_or_used() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    store.put(KEY, &json!({"bad":"old"})).unwrap();
    let mut blog = Blog::default();
    blog.tick(&ctx, &mut cx(&mut store));
    assert!(blog.blocked);
    blog.deactivate(&mut cx(&mut store));
    assert_eq!(
        store.get::<serde_json::Value>(KEY),
        Some(json!({"bad":"old"}))
    );
    for input in [
        "ftp://example.invalid",
        "http://example.invalid",
        "https://user@example.invalid",
        "https://example.invalid/page",
        "https://example.invalid/../",
        "https://example.invalid/?token=demo",
        "https://example.invalid/#page",
        "https://example.invalid\\page",
        "https://@example.invalid",
    ] {
        assert!(studio::origin(input).is_err());
    }
    assert_eq!(
        studio::origin("https://EXAMPLE.invalid:443/").unwrap(),
        "https://example.invalid"
    );
    assert_eq!(
        studio::origin("https://example.invalid:9443/").unwrap(),
        "https://example.invalid:9443"
    );
}

#[test]
fn synthetic_preview_rejects_real_connections_and_forgets_sensitive_fields() {
    let mut blog = Blog::default();
    let mut store = Store::memory();
    blog.load(&mut store).unwrap();
    blog.login = true;
    blog.site = "https://example.invalid".into();
    blog.password = Zeroizing::new("synthetic".to_string());
    blog.otp = Zeroizing::new("000000".to_string());
    assert!(blog.login().is_err());
    assert!(blog.password.is_empty() && blog.otp.is_empty() && blog.pending.is_none());
    assert!(blog.back());
    assert!(store.get::<String>(SITE).is_none());
}

#[test]
fn same_remote_id_does_not_replace_a_diverging_local_draft() {
    let mut store = Store::memory();
    let mut blog = Blog::default();
    blog.load(&mut store).unwrap();
    let mut existing = Article::blank("https://example.invalid", "post");
    existing.id = "a-1".into();
    existing.title = "未上传".into();
    blog.editor = Some(Editor::new(existing.clone()));
    blog.save_local(&mut store).unwrap();
    let mut remote = existing.clone();
    remote.local = uuid::Uuid::new_v4().to_string();
    remote.title = "站点文档".into();
    blog.finish(&mut store, Done::Edit(remote)).unwrap();
    blog.save_local(&mut store).unwrap();
    assert_eq!(blog.local.len(), 2);
    assert_eq!(blog.local[&existing.local].title, "未上传");
    blog.editor.as_mut().unwrap().mode = Mode::Details;
    assert!(blog.back());
    assert!(blog.back());
    blog.tick(&egui::Context::default(), &mut cx(&mut store));
    assert!(blog.editor.is_none());
}

#[test]
fn blog_layout_fits_narrow_wide_and_dark_with_long_synthetic_text() {
    let mut store = Store::memory();
    let mut blog = Blog::default();
    let ctx = egui::Context::default();
    let mut fonts = egui::FontDefinitions::default();
    let wenkai = include_bytes!("../../../../app/src/main/res/font/lxgw_wenkai_regular.ttf");
    fonts.font_data.insert(
        "LXGW".into(),
        std::sync::Arc::new(egui::FontData::from_static(wenkai)),
    );
    fonts
        .families
        .entry(egui::FontFamily::Proportional)
        .or_default()
        .push("LXGW".into());
    ctx.set_fonts(fonts);
    ctx.style_mut(|style| {
        style
            .text_styles
            .insert(egui::TextStyle::Body, egui::FontId::proportional(16.));
        style
            .text_styles
            .insert(egui::TextStyle::Button, egui::FontId::proportional(15.));
        style.spacing.item_spacing = egui::vec2(10., 9.);
        style.spacing.button_padding = egui::vec2(12., 7.);
        style.spacing.interact_size = egui::vec2(38., 32.);
    });
    blog.tick(&ctx, &mut cx(&mut store));
    for width in [340., 465., 568., 860., 1280.] {
        if width == 860. {
            ctx.set_visuals(egui::Visuals::dark());
        }
        let render = |blog: &mut Blog, store: &mut Store| {
            let out = ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(width, 680.),
                    )),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        blog.ui(ui, &mut cx(store));
                        assert!(
                            ui.min_rect().width() <= width + 1.,
                            "blog overflow {} > {width}",
                            ui.min_rect().width()
                        );
                    });
                },
            );
            assert!(!out.shapes.is_empty());
        };
        blog.editor = None;
        render(&mut blog, &mut store);
        blog.login = true;
        render(&mut blog, &mut store);
        blog.back();
        blog.create("post");
        let draft = &mut blog.editor.as_mut().unwrap().draft;
        draft.title = "合成的长标题".repeat(32);
        draft.body = "## 目录\n\n- 清单\n> 引文\n~~~\n代码\n~~~".repeat(10);
        blog.save_local(&mut store).unwrap();
        for mode in [Mode::Write, Mode::Preview, Mode::Details] {
            blog.editor.as_mut().unwrap().mode = mode;
            render(&mut blog, &mut store);
        }
        blog.editor.as_mut().unwrap().confirm = Some(Confirm::Discard);
        render(&mut blog, &mut store);
        blog.editor.as_mut().unwrap().confirm = None;
        blog.editor.as_mut().unwrap().versions = Some(vec![(1, 2), (3, 4)]);
        render(&mut blog, &mut store);
    }
}

#[test]
fn live_preview_reflows_without_modifying_the_draft_or_contacting_a_site() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    let mut blog = Blog::default();
    blog.tick(&ctx, &mut cx(&mut store));
    blog.create("post");
    let body = "## LiveHeading\nA local draft";
    blog.editor.as_mut().unwrap().draft.body = body.to_owned();
    for (width, enabled, visible) in [
        (1280., true, true),
        (560., true, false),
        (1280., false, false),
    ] {
        blog.editor.as_mut().unwrap().live_preview = enabled;
        let output = ctx.run(
            egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(width, 720.),
                )),
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| blog.ui(ui, &mut cx(&mut store)));
            },
        );
        let rendered = output
            .shapes
            .iter()
            .any(|s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text() == "LiveHeading"));
        assert_eq!(rendered, visible);
        let draft = blog.editor.as_ref().unwrap();
        assert_eq!(draft.draft.body, body);
        assert!(draft.dirty.is_none() && blog.pending.is_none());
    }
}

#[test]
fn oversized_draft_prevents_shutdown_and_disable_until_it_is_safely_saved() {
    let mut blog = Blog::default();
    let mut store = Store::memory();
    blog.load(&mut store).unwrap();
    blog.create("post");
    let key = blog.editor.as_ref().unwrap().draft.local.clone();
    blog.editor.as_mut().unwrap().draft.body = "上次成功的副本".into();
    blog.save_local(&mut store).unwrap();
    let editor = blog.editor.as_mut().unwrap();
    editor.draft.body = "x".repeat(16_000_001);
    editor.dirty = Some(Instant::now());
    editor.close = true;
    assert!(blog.prepare_close(&mut store).is_err());
    assert!(!blog.editor.as_ref().unwrap().close);
    let mut context = cx(&mut store);
    blog.deactivate(&mut context);
    assert!(context.notice.is_some());
    let editor = blog
        .editor
        .as_mut()
        .expect("unsaved text survives refusal to close");
    assert_eq!(editor.draft.body.len(), 16_000_001);
    assert_eq!(
        store.get::<BTreeMap<String, Article>>(KEY).unwrap()[&key].body,
        "上次成功的副本"
    );
    editor.draft.body = "缩短后的正文".into();
    blog.prepare_close(&mut store).unwrap();
    assert!(blog.editor.as_ref().unwrap().dirty.is_none());
    assert_eq!(
        store.get::<BTreeMap<String, Article>>(KEY).unwrap()[&key].body,
        "缩短后的正文"
    );
    blog.deactivate(&mut cx(&mut store));
    assert!(blog.editor.is_none());
}
