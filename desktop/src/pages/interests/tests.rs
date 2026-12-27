use super::*;
use crate::shared::Change;
use catalog::Page;
use chrono::Days;
use serde_json::json;

const CSV:&str="bvid,title,fav_time,folder\r\nBV0000000001,\"木工, 入门\",2022-05-01,甲\r\nBV0000000001,\"木工, 入门\",2022-05-01,乙\r\nBV0000000002,琴声,,音乐\r\nbad,无效,,无";

fn apply(batch: &Batch, atlas: &mut Atlas) {
    batch.apply(atlas, &batch.rows.keys().cloned().collect());
}

#[test]
fn public_links_are_local_and_canonical() {
    let text="【山中晨光】 https://www.xiaohongshu.com/explore/demo-note?xsec_token=private 复制后打开\nhttps://www.xiaohongshu.com/discovery/item/demo-note\n木舟 https://xhslink.com/a/synthetic\nhttps://www.bilibili.com/video/BV0000000001?p=5\nhttps://github.com/Orchard/Notes/issues/1";
    let items = import::parse(text, 1).unwrap().rows;
    assert_eq!(items.len(), 4);
    assert_eq!(items["x:demo-note"].title, "山中晨光");
    assert_eq!(
        items["x:demo-note"].url,
        "https://www.xiaohongshu.com/explore/demo-note"
    );
    assert_eq!(items["s:xhslink.com/a/synthetic"].title, "木舟");
    assert_eq!(items["g:orchard/notes"].title, "Orchard/Notes");
    assert!(items.values().all(|item| item.saved.is_none()));
    for bad in [
        "https://github.com@fake.invalid/demo/repo",
        "https://fake.invalid@github.com/demo/repo",
        "https://github.com:8443/demo/repo",
        "https://www.bilibili.com.invalid/video/BV0000000001",
        "file:///note",
        "https://github.com/../demo",
        "https://github.com/demo/%2e%2e",
        "https://b23.tv/..",
        "https://www.xiaohongshu.com/user/profile/demo",
        "https://www.xiaohongshu.com/explore/%2Fadmin",
    ] {
        assert!(import::link(bad, 1).is_none());
    }
    assert_eq!(
        import::folder_id("https://space.bilibili.com/12/favlist?fid=123&ftype=create").as_deref(),
        Some("123")
    );
    assert_eq!(
        import::folder_id("https://www.bilibili.com/medialist/play/ml123").as_deref(),
        Some("123")
    );
    assert!(import::folder_id("https://demo.invalid/?fid=123").is_none());
}

#[test]
fn import_limits_and_alias_merge_protect_local_edits() {
    let csv = import::parse(CSV, 1).unwrap();
    assert_eq!(csv.report.total, 4);
    assert_eq!(csv.report.skipped, 1);
    assert_eq!(csv.rows.len(), 2);
    let mut atlas = Atlas::default();
    apply(&csv, &mut atlas);
    let row = atlas.edit().rows.get_mut("b:BV0000000001").unwrap();
    assert_eq!(row.folders.len(), 2);
    assert_eq!(row.title, "木工, 入门");
    row.note = "课堂".into();
    row.custom = "远山".into();
    apply(&import::parse("av42", 2).unwrap(), &mut atlas);
    atlas.edit().rows.get_mut("b:av42").unwrap().note = "即兴".into();
    let export = json!({"data":{"info":{"title":"手作"},"medias":[{"id":42,"bvid":"BV0000000001","title":"旧标题","saved_at":"2020/05/02"}]}});
    apply(&import::parse(&export.to_string(), 3).unwrap(), &mut atlas);
    let owner = &atlas.active().rows["b:BV0000000001"];
    assert_eq!(owner.folders.len(), 3);
    assert!(owner.note.contains("课堂") && owner.note.contains("即兴"));
    assert_eq!(owner.saved, date("2020-05-02"));
    assert_eq!(owner.name(), "远山");
    assert_eq!(atlas.active().rows.len(), 2);
    assert_eq!(date("1735660800"), date("1735660800000"));
    assert_eq!(date("1735660800"), date("2024-12-31T16:00:00Z"));
    assert_eq!(date("1900-01-01"), None);
    assert!(import::parse(&"[".repeat(10_000), 1).is_err());
    assert!(import::parse("url,title\nhttps://github.com/demo/lens,\"断开", 1).is_err());
    assert!(import::parse(&"av42\n".repeat(MAX_ROWS + 1), 1).is_err());
    let tsv = import::parse(
        "视频链接\t视频标题\nhttps://www.bilibili.com/video/av1\t\"木工\n课堂\"",
        1,
    )
    .unwrap();
    assert_eq!(tsv.rows["b:av1"].title, "木工\n课堂");
}

fn stars(user: &str, ids: &[(u64, &str)], more: bool) -> Batch {
    let data=ids.iter().map(|(id,name)|json!({"starred_at":"2022-04-08","repo":{"id":id,"full_name":name,"topics":["rust"]}})).collect::<Vec<_>>();
    catalog::collect(user, true, 1, &mut |url, dated| {
        assert!(dated);
        if url.ends_with("&page=1") {
            Ok(Page {
                data: json!(data),
                next: Some(more),
            })
        } else {
            Err("中断".into())
        }
    })
    .unwrap()
}

#[test]
fn incomplete_pages_do_not_mark_missing_or_reassign_an_owners_notes() {
    let mut atlas = Atlas::default();
    let first = stars("demo-a", &[(42, "demo/repo"), (43, "demo/story")], false);
    apply(&first, &mut atlas);
    atlas.edit().rows.get_mut("g:demo/repo").unwrap().note = "单独备注".into();
    let partial = stars("demo-a", &[(42, "demo/lens")], true);
    assert!(partial.report.partial());
    apply(&partial, &mut atlas);
    assert_eq!(atlas.active().rows["g:demo/lens"].note, "单独备注");
    assert!(!atlas.active().rows["g:demo/story"].missing);
    assert_eq!(atlas.active().reports["GitHub · demo-a"].last_full, Some(1));
    let subset = stars("demo-a", &[(42, "demo/lens"), (44, "demo/test")], false);
    subset.apply(&mut atlas, &BTreeSet::from(["g:demo/test".to_string()]));
    assert!(!atlas.active().rows["g:demo/story"].missing);
    apply(&stars("demo-a", &[(45, "demo/lens")], false), &mut atlas);
    assert!(atlas.active().rows["g:demo/story"].missing);
    assert_eq!(atlas.active().rows["g:demo/lens"].note, "");
    assert!(atlas
        .active()
        .rows
        .values()
        .any(|i| i.external == Some(42) && i.note == "单独备注" && i.missing));
    apply(&stars("DEMO-B", &[(45, "demo/lens")], false), &mut atlas);
    assert_eq!(atlas.spaces.len(), 2);
    assert_eq!(atlas.active().rows.len(), 1);
    let empty = stars("demo-b", &[], false);
    assert_eq!(Review::new(empty.clone(), &atlas).missing, 1);
    apply(&empty, &mut atlas);
    assert!(atlas.active().rows["g:demo/lens"].missing);
}

#[test]
fn anon_bili_and_release_checks_are_read_only_and_bounded() {
    let batch = catalog::collect("ml1001", false, 1, &mut |url, stars| {
        assert!(!stars && url.ends_with("media_id=1001&ps=20&pn=1"));
        Ok(Page {
            next: None,
            data: json!({"code":0,"data":{"info":{"media_count":3},"medias":[
            {"type":2,"bvid":"BV0000000001","title":"木工","id":1,"upper":{"name":"工坊"}},
            {"type":2,"bvid":"BV0000000002","title":"已失效视频","id":2},
            {"type":24,"id":3,"title":"其他内容"}],"has_more":false}}),
        })
    })
    .unwrap();
    assert!(batch.report.partial());
    assert_eq!(batch.rows.len(), 2);
    assert!(batch.rows["b:BV0000000002"].missing);
    let mut rows=catalog::discover("排版",false,1,&mut |url,_|{
        assert!(url.contains("archived%3Afalse") && url.contains("sort=stars"));
        Ok(Page{next:None,data:json!({"items":[{"full_name":"demo/example","id":48},{"private":true,"full_name":"demo/no","id":19}]})})
    }).unwrap();
    assert_eq!(rows.len(), 1);
    rows[0].watch = true;
    for (tag, expected) in [("v1", false), ("v2", true), ("v2", false)] {
        let (mut found, _) = catalog::releases(&rows, &mut |url, _| {
            assert!(url.ends_with("/repos/demo/example/releases/latest"));
            Ok(Page {
                data: json!({"tag_name":tag}),
                next: None,
            })
        });
        let mut rel = found.remove("g:demo/example").unwrap();
        assert_eq!(rel.unseen, expected);
        rel.unseen = false;
        rows[0].release = Some(rel);
    }
    assert!(catalog::releases(&rows, &mut |_, _| Err("离线".into()))
        .0
        .is_empty());
    assert!(catalog::releases(&rows, &mut |_, _| Ok(Page {
        data: json!({"prerelease":true,"tag_name":"rc"}),
        next: None
    }))
    .0
    .is_empty());
}

#[test]
fn timelines_ignore_unknown_future_and_bulk_bias() {
    let today = date("2026-12-12").unwrap();
    let mut space = Space::default();
    for (i, (label, age)) in std::iter::repeat_n(("摄影", Some(2)), 60)
        .chain([
            ("手工", Some(980)),
            ("手工", Some(18)),
            ("手工", Some(8)),
            ("手工", Some(1)),
            ("钢琴", Some(365)),
            ("钢琴", Some(730)),
            ("钢琴", Some(1095)),
            ("游戏", None),
            ("运动", Some(-1)),
        ])
        .enumerate()
    {
        let mut row =
            import::link(&format!("https://www.bilibili.com/video/av{}", i + 1), 1).unwrap();
        row.title = label.to_string();
        row.saved = age.map(|age| today - chrono::Duration::days(age));
        space.rows.insert(row.key.clone(), row);
    }
    let h = History::of(&space, today);
    assert_eq!(h.profiles[0].label, "最近又在关注");
    assert_eq!(h.profiles[0].counts[0], 3);
    assert_eq!(h.profiles.last().unwrap().label, "往年常收");
    assert_eq!(h.missing, 2);
    assert!(h.anniversary);
    let filter = Filter {
        year: Some(0),
        ..Default::default()
    };
    assert_eq!(filter.apply(&space, &h, "").len(), 1);
    assert_eq!(Filter::default().apply(&space, &h, "摄影").len(), 60);
    assert_eq!(h.months.values().sum::<usize>(), 67);
    space.reports.insert(
        "partial".into(),
        Report {
            skipped: 1,
            ..Default::default()
        },
    );
    assert_ne!(History::of(&space, today).profiles[0].label, "最近又在关注");
    space.hidden.insert("手作".into());
    assert_eq!(History::of(&space, today).profiles.len(), 2);
    space.analysis_off = true;
    assert!(History::of(&space, today).profiles.is_empty());
    assert_eq!(today - Days::new(365), date("2025-12-12").unwrap());
}

fn cx(store: &mut Store) -> Context<'_> {
    Context {
        store,
        navigate: None,
        notice: None,
        query: "",
    }
}

#[test]
fn topics_pass_one_name_in_memory_and_respect_disabled_blog() {
    let mut store = Store::memory();
    let mut host = Interests::default();
    let mut context = cx(&mut store);
    host.open_topics(&mut context, TopicEntry::Star("Demo/Example".into()));
    assert_eq!(context.navigate.take().as_deref(), Some("blog"));
    assert!(
        matches!(host.take_topic_entry(), Some(TopicEntry::Star(repo)) if repo=="Demo/Example")
    );
    assert!(host.take_topic_entry().is_none());
    assert!(context.store.pending().is_empty());
    context
        .store
        .put("shell.disabled.v1", &vec!["blog"])
        .unwrap();
    host.open_topics(&mut context, TopicEntry::Board);
    assert!(context.navigate.is_none() && host.take_topic_entry().is_none());
    assert!(host.message.contains("开启博客"));
}

#[test]
fn scope_deletion_and_duplicate_imports_never_leak_local_fields_or_echo() {
    let mut store = Store::memory();
    let ctx = egui::Context::default();
    let mut host = Interests::default();
    host.tick(&ctx, &mut cx(&mut store));
    let mut next = host.atlas.clone();
    apply(
        &import::parse("https://github.com/demo/example\nhttps://b23.tv/opaque", 1).unwrap(),
        &mut next,
    );
    let key = "g:demo/example";
    let item = next.edit().rows.get_mut(key).unwrap();
    item.note = "private".into();
    item.topics.insert("private".into());
    item.watch = true;
    host.commit(&mut store, next, true).unwrap();
    let sent = store.pending();
    assert_eq!(sent.len(), 1);
    assert!(!sent[0].value.to_string().contains("private"));
    assert_eq!(sent[0].id, transfer::id("", key));
    store.ack(&sent[0]);
    let mut remote = sent[0].clone();
    remote.modified_ms += 1;
    remote.value["scope"] = json!(transfer::scope("different"));
    assert_eq!(
        transfer::apply(&mut host.atlas, std::slice::from_ref(&remote), 2),
        0
    );
    remote.value["scope"] = json!(transfer::scope(""));
    remote.value["saved"] = json!("2021-01-03");
    host.edit(host.atlas.active().rows[key].clone());
    assert!(store.receive(remote.clone()));
    host.tick(&ctx, &mut cx(&mut store));
    assert_eq!(host.atlas.active().rows[key].saved, date("2021-01-03"));
    assert_eq!(host.atlas.active().rows[key].note, "private");
    assert!(host.save_item(&mut store, false).is_err());
    assert!(store.pending().is_empty());
    assert!(store.receive(Change {
        modified_ms: remote.modified_ms + 1,
        deleted: true,
        value: json!(null),
        ..remote
    }));
    host.tick(&ctx, &mut cx(&mut store));
    assert!(!host.atlas.active().rows.contains_key(key));
    assert!(host
        .atlas
        .active()
        .rows
        .values()
        .any(|item| item.note == "private" && item.missing));
    host.deactivate(&mut cx(&mut store));
    assert!(store.get::<String>(SCOPE).is_none());
    assert_eq!(store.get::<Atlas>(KEY).unwrap().active().rows.len(), 2);
}

#[test]
fn invalid_archive_and_stopped_work_never_overwrite_the_store() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
    store.put(KEY, &json!({"unknown":true})).unwrap();
    let mut page = Interests::default();
    page.tick(&ctx, &mut cx(&mut store));
    assert!(page.blocked);
    assert_eq!(
        store.get::<serde_json::Value>(KEY),
        Some(json!({"unknown":true}))
    );
    store.remove(KEY);
    page = Interests::default();
    page.tick(&ctx, &mut cx(&mut store));
    page.start(Task::Paste(CSV.into()));
    page.deactivate(&mut cx(&mut store));
    page.tick(&ctx, &mut cx(&mut store));
    assert!(page.job.is_none() && page.review.is_none() && page.atlas.active().rows.is_empty());
}

#[test]
fn stars_form_grows_with_the_window_and_stacks_in_narrow_views() {
    let ctx = egui::Context::default();
    crate::shell::configure(&ctx);
    let mut store = Store::memory();
    let mut page = Interests::default();
    page.tick(&ctx, &mut cx(&mut store));
    page.open_add(Source::Github);
    page.user = "demo-gallery".into();
    let id = egui::Id::new(("interest-user", &page.atlas.current));
    for width in [1458., 720., 340.] {
        let mut field = egui::Rect::NOTHING;
        let output = ctx.run(
            egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(width, 720.),
                )),
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| page.ui(ui, &mut cx(&mut store)));
                // Read this frame's geometry before egui swaps its pass buffers.
                let edit = ctx.read_response(id).unwrap();
                field = edit.rect;
                if width == 1458. {
                    edit.request_focus();
                } else {
                    assert!(edit.has_focus());
                }
            },
        );
        let text = |label: &str| {
            output
                .shapes
                .iter()
                .find_map(|s| match &s.shape {
                    egui::Shape::Text(t) if t.galley.text() == label => {
                        Some(t.visual_bounding_rect())
                    }
                    _ => None,
                })
                .unwrap()
        };
        let button = text("预览公开 Stars");
        let notes = text("公开访问");
        assert!(field.height() >= 48.);
        if width == 340. {
            assert!(button.top() > field.bottom());
            assert!((button.center().x - field.center().x).abs() < 3.);
        } else {
            assert!(
                button.left() > field.right() && field.y_range().contains(button.center().y),
                "{width}: {field:?} {button:?}"
            );
        }
        if width == 1458. {
            assert!(field.width() > 620. && notes.left() > button.right());
        } else {
            assert!(notes.top() > button.bottom());
        }
        assert_eq!(page.user, "demo-gallery");
        assert!(page.job.is_none());
    }
}

#[test]
fn synthetic_views_cover_narrow_wide_and_dark_windows() {
    let ctx = egui::Context::default();
    let mut store = Store::memory();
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
    let mut page = Interests::default();
    page.tick(&ctx, &mut cx(&mut store));
    for width in [340., 465., 568., 840., 1250.] {
        if width == 840. {
            ctx.set_visuals(egui::Visuals::dark());
        }
        let render = |page: &mut Interests, store: &mut Store| {
            let out = ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(width, 720.),
                    )),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        page.ui(ui, &mut cx(store));
                        assert!(
                            ui.min_rect().width() <= width + 1.,
                            "view {} shelf {} {} overflows: {} > {width}",
                            page.view as u8,
                            page.shelf as u8,
                            page.atlas.active().rows.len(),
                            ui.min_rect().width()
                        );
                    });
                },
            );
            assert!(!out.shapes.is_empty());
        };
        page.reset_browser();
        render(&mut page, &mut store);
        for source in [Source::Github, Source::Bili, Source::Local] {
            page.open_add(source);
            render(&mut page, &mut store);
        }
        page.finish(&mut store, Event::Preview(import::parse(CSV, 1).unwrap()))
            .unwrap();
        render(&mut page, &mut store);
        page.save_review(&mut store).unwrap();
        page.advanced = true;
        for shelf in [Shelf::Saved, Shelf::Discover, Shelf::News, Shelf::Time] {
            page.shelf = shelf;
            render(&mut page, &mut store);
            if shelf == Shelf::Saved && width >= 840. {
                page.cards = true;
                render(&mut page, &mut store);
                page.cards = false;
            }
        }
        page.view = View::Sources;
        render(&mut page, &mut store);
        page.edit(page.atlas.active().rows.values().next().unwrap().clone());
        render(&mut page, &mut store);
        assert!(page.back());
    }
}

fn public_change(id: &str, modified_ms: i64) -> Change {
    let row = import::link(&format!("https://github.com/demo/{id}"), 1).unwrap();
    Change {
        module: MODULE.into(),
        id: transfer::id("", &row.key),
        modified_ms,
        deleted: false,
        value: transfer::public(&row, &transfer::scope("")).unwrap(),
    }
}

#[test]
fn new_sync_data_does_not_reset_a_partial_preview() {
    let mut store = Store::memory();
    let ctx = egui::Context::default();
    let mut page = Interests::default();
    page.tick(&ctx, &mut cx(&mut store));
    page.finish(&mut store, Event::Preview(import::parse(CSV, 1).unwrap()))
        .unwrap();
    let review = page.review.as_mut().unwrap();
    review.selected.remove("b:BV0000000002");
    review.search = "木工".into();
    assert!(store.receive(public_change("incoming", 1)));
    page.tick(&ctx, &mut cx(&mut store));
    let review = page.review.as_ref().unwrap();
    assert_eq!(review.selected.len(), 1);
    assert_eq!(review.search, "木工");
    page.save_review(&mut store).unwrap();
    assert!(!page.atlas.active().rows.contains_key("b:BV0000000002"));
    assert!(page.atlas.active().rows.contains_key("g:demo/incoming"));
}

#[test]
fn failed_delivery_survives_restart_and_never_replays_over_a_new_version() {
    let mut store = Store::memory();
    let mut page = Interests::default();
    page.load(&mut store).unwrap();
    for i in 1..=MAX_ROWS {
        let item = import::link(&format!("https://www.bilibili.com/video/av{i}"), 1).unwrap();
        page.atlas.edit().rows.insert(item.key.clone(), item);
    }
    assert!(store.receive(public_change("one", 1)));
    let changed = public_change("two", 1);
    assert!(store.receive(changed.clone()));
    let rows = store.take_incoming(MODULE);
    page.receive(&mut store, rows).unwrap();
    assert_eq!(page.retries[""].len(), 2);
    assert_eq!(page.atlas.active().rows.len(), MAX_ROWS);
    // The stored archive now has room. A newer edit invalidates only its own queued revision.
    store.publish(MODULE, &changed.id, None).unwrap();
    let mut restored = Interests::default();
    restored.load(&mut store).unwrap();
    assert_eq!(restored.retries[""].len(), 2);
    restored.retry(&mut store).unwrap();
    assert_eq!(restored.atlas.active().rows.len(), 1);
    assert!(restored.atlas.active().rows.contains_key("g:demo/one"));
    assert!(store.get::<serde_json::Value>(RETRIES).is_none());
    assert!(store
        .pending()
        .iter()
        .any(|c| c.id == changed.id && c.deleted));
}
