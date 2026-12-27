use super::*;
use crate::pages::blog::topics::model::{Fields, Stage};
use serde_json::{json, Value};

pub(in crate::pages::blog) fn item(version: u64) -> Value {
    json!({
        "id":"00112233-4455-4677-8899-aabbccddeeff", "repo":"Demo/Example",
        "url":"https://github.com/Demo/Example", "version":version, "source":"stars",
        "createdAt":"2026-01-01T12:00:00Z", "updatedAt":"2026-02-01T12:00:00Z",
        "stage":"later", "tried":false, "selected":false, "score":7, "tag":"测试",
        "summary":"合成简介", "note":"合成笔记", "imageUrl":"", "referenceUrl":"",
        "publishedIn":[{"title":"第一期","path":"/demo"}],
        "drafts":[{"id":"example","title":"待整理"}]
    })
}

fn rows(value: Value) -> Vec<Topic> {
    Topic::list(json!({"schema":1,"items":[value]})).unwrap()
}

fn board() -> Workbench {
    let mut board = Workbench {
        open: true,
        ..Default::default()
    };
    board.loaded(rows(item(1)));
    board.pick("demo/example".into(), Source::Radar).unwrap();
    board
}

pub(in crate::pages::blog) fn create() -> Submission {
    Edit::new("Demo/Example".into(), Source::Stars, None)
        .submission()
        .unwrap()
}

pub(in crate::pages::blog) fn created() -> Value {
    let mut reply = item(1);
    for (key, value) in json!(Fields::default()).as_object().unwrap() {
        reply[key] = value.clone();
    }
    reply
}

#[test]
fn a_new_version_alone_cannot_acknowledge_ignored_fields() {
    let mut draft = Edit::new("Demo/Example".into(), Source::Stars, None);
    draft.fields.summary = "  首行\n第二行  ".into();
    draft.fields.note = "  新笔记 ".into();
    draft.fields.reference_url = " https://EXAMPLE.invalid/R?a=B#c ".into();
    let post = draft.submission().unwrap();
    let mut reply = created();
    assert!(post.accepted(reply.clone()).is_err());
    reply["note"] = json!("新笔记");
    reply["summary"] = json!("首行\n第二行");
    reply["referenceUrl"] = json!("https://EXAMPLE.invalid/R?a=B#c");
    assert!(post.accepted(reply.clone()).is_ok());
    reply["source"] = json!("radar");
    assert!(post.accepted(reply).is_err());

    let mut board = board();
    let edit = board.edit.as_mut().unwrap();
    edit.fields.score = None;
    edit.fields.selected = true;
    let change = edit.submission().unwrap();
    let mut stale = item(2);
    assert!(change.accepted(stale.clone()).is_err());
    stale["selected"] = json!(true);
    stale.as_object_mut().unwrap().remove("score");
    assert!(change.accepted(stale).is_err());
    board.interrupted();
    let edit = board.edit.as_ref().unwrap();
    assert!(edit.must_refresh && edit.fields.selected && edit.fields.score.is_none());
}

pub(in crate::pages::blog) fn select(row: Topic) -> Submission {
    let mut edit = Edit::new(row.repo.clone(), row.source, Some(row));
    edit.fields.selected = !edit.fields.selected;
    edit.submission().unwrap()
}

#[test]
fn preview_never_connects_cancellation_rejects_late_results_and_disable_clears_state() {
    use crate::pages::blog::{Done, Pending};
    use crate::shared::{Context, Store};
    let mut store = Store::memory();
    let mut cx = Context {
        store: &mut store,
        navigate: None,
        notice: None,
        query: "",
    };
    let mut blog = Blog::default();
    let ctx = egui::Context::default();
    blog.tick(&ctx, &mut cx);
    blog.open_topics(TopicEntry::Star("Demo/Example".into()))
        .unwrap();
    assert!(blog.preview && blog.pending.is_none());
    assert!(blog.topics.edit.as_ref().unwrap().fields.note.is_empty());
    blog.topics.edit.as_mut().unwrap().fields.note = "未提交".into();
    assert!(blog.prepare_close(cx.store).is_err());
    let (tx, rx) = std::sync::mpsc::channel();
    let (cancel, mut listen) = tokio::sync::oneshot::channel();
    blog.pending = Some(Pending {
        rx,
        write: true,
        _cancel: cancel,
    });
    assert!(blog.back());
    assert!(listen.try_recv().is_err());
    assert!(tx.send(Ok(Done::Topics(rows(item(1))))).is_err());
    assert!(blog.topics.edit.as_ref().unwrap().must_refresh);
    assert!(blog.topics.unsaved());
    blog.deactivate(&mut cx);
    assert!(!blog.topics.open && blog.topics.edit.is_none());
    assert!(cx.store.pending().is_empty());
}

#[test]
fn topic_permissions_erase_snapshots_and_undo_but_keep_only_the_pending_fields() {
    use crate::pages::blog::{Article, Failure, Pending, Session};
    use crate::shared::{Context, Store};
    for (expired, write) in [(true, true), (true, false), (false, true), (false, false)] {
        let mut store = Store::memory();
        let mut cx = Context {
            store: &mut store,
            navigate: None,
            notice: None,
            query: "",
        };
        let ctx = egui::Context::default();
        let mut blog = Blog::default();
        blog.tick(&ctx, &mut cx);
        let session = Session::synthetic();
        let site = session.site.clone();
        blog.session = Some(session);
        blog.remote.push(Article::blank(&site, "post"));
        blog.documents_loaded = true;
        blog.topics = board();
        blog.topics.edit.as_mut().unwrap().fields.summary = "本机改动".into();
        blog.topics.loaded(rows(item(2)));
        let _ = ctx.run(Default::default(), |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| {
                blog.topics.ui(ui, Some(&site), false).unwrap();
            });
        });
        let edit = blog.topics.edit.as_ref().unwrap();
        assert!(edit.compare.is_some());
        let ids = edit.inputs.ids.clone();
        assert!(
            !ids.is_empty()
                && ids
                    .iter()
                    .all(|&id| egui::TextEdit::load_state(&ctx, id).is_some())
        );
        let (tx, rx) = std::sync::mpsc::channel();
        let (cancel, _listen) = tokio::sync::oneshot::channel();
        blog.pending = Some(Pending {
            rx,
            write,
            _cancel: cancel,
        });
        assert!(tx
            .send(Err(Failure {
                message: "权限测试".into(),
                expired,
                topics_denied: true
            }))
            .is_ok());
        blog.tick(&ctx, &mut cx);
        assert_eq!(blog.session.is_none(), expired);
        assert_eq!(blog.remote.is_empty(), expired);
        assert_eq!(blog.documents_loaded, !expired);
        assert!(blog.topics.rows.is_none() && blog.topics.edit.is_none());
        assert!(ids
            .iter()
            .all(|&id| egui::TextEdit::load_state(&ctx, id).is_none()));
        assert_eq!(
            blog.topics.recovery.as_ref().unwrap().patch,
            json!({"summary":"本机改动"})
        );
        assert!(blog.topics.restore(&site).is_err());
        assert!(blog
            .topics
            .pick("Demo/Other".into(), Source::Manual)
            .is_err());
        blog.topics.restrict(&site);
        blog.topics.loaded(Vec::new());
        assert!(blog.topics.restore(&site).is_err());
        let mut replaced = item(3);
        replaced["id"] = json!("00112233-4455-4677-8899-aabbccddeef1");
        blog.topics.loaded(rows(replaced));
        assert!(blog.topics.restore(&site).is_err());
        let mut latest = item(4);
        latest["note"] = json!("重新授权后获取的笔记");
        blog.topics.loaded(rows(latest.clone()));
        assert!(blog.topics.restore("https://other.invalid").is_err());
        assert!(blog.topics.edit.is_none());
        blog.topics.restore(&site).unwrap();
        blog.topics.loaded(rows(latest));
        let edit = blog.topics.edit.as_mut().unwrap();
        assert!(edit.submission().is_err());
        edit.resolve(true).unwrap();
        assert_eq!(edit.fields.note, "重新授权后获取的笔记");
        assert_eq!(
            edit.submission().unwrap().body,
            json!({"version":4,"summary":"本机改动"})
        );
        assert!(cx.store.pending().is_empty());
    }
}

#[test]
fn holds_are_origin_bound_and_cleared_on_switch_logout_and_disable() {
    use crate::pages::blog::Session;
    let session = Session::synthetic();
    let mut blog = Blog {
        preview: true,
        ..Default::default()
    };
    blog.topics.open = true;
    blog.topics.pick("Demo/New".into(), Source::Manual).unwrap();
    blog.topics.edit.as_mut().unwrap().fields.note = "未提交".into();
    blog.topics.restrict(&session.site);
    blog.topics.back();
    assert!(!blog.topics.open && blog.topics.unsaved());
    blog.topics.check_site(&session.site);
    blog.topics.loaded(Vec::new());
    blog.topics.restore(&session.site).unwrap();
    assert_eq!(blog.topics.edit.as_ref().unwrap().fields.note, "未提交");
    blog.topics.restrict(&session.site);
    blog.topics.check_site("https://other.invalid");
    assert!(blog.topics.recovery.is_none() && blog.topics.rows.is_none());
    blog.topics = board();
    blog.topics.edit.as_mut().unwrap().fields.selected = true;
    blog.topics.restrict(&session.site);
    blog.topics.back();
    blog.session = Some(session);
    assert!(blog.logout().is_err()); // Synthetic preview never sends to the site.
    assert!(blog.session.is_none() && !blog.topics.unsaved());
}

#[test]
fn conflicting_stage_rules_are_disclosed_before_and_after_merging() {
    let mut archived = board();
    archived.edit.as_mut().unwrap().fields.selected = true;
    let mut latest = item(2);
    latest["stage"] = json!("archived");
    archived.loaded(rows(latest));
    let edit = archived.edit.as_mut().unwrap();
    assert!(edit.merge_warning().unwrap().contains("加入下期"));
    edit.resolve(true).unwrap();
    assert!(edit.rule_notice.unwrap().contains("归档") && !edit.fields.selected);
    let mut tried = board();
    let mut start = item(1);
    start["tried"] = json!(true);
    tried.edit = None;
    tried.loaded(rows(start));
    tried.pick("Demo/Example".into(), Source::Stars).unwrap();
    tried.edit.as_mut().unwrap().fields.tried = false;
    let mut latest = item(2);
    latest["stage"] = json!("tried");
    latest["tried"] = json!(true);
    tried.loaded(rows(latest));
    let edit = tried.edit.as_mut().unwrap();
    assert!(edit.merge_warning().unwrap().contains("试用过"));
    edit.resolve(true).unwrap();
    assert!(edit.rule_notice.unwrap().contains("已试用") && edit.fields.tried);
}

#[test]
fn creates_one_repo_and_updates_only_changed_fields_with_exact_version() {
    let new = Edit::new("Demo/Example".into(), Source::Radar, None);
    let create = new.submission().unwrap();
    assert!(create.target().is_none());
    assert_eq!(create.body, json!({"repo":"Demo/Example","source":"radar"}));

    let mut board = board();
    let edit = board.edit.as_mut().unwrap();
    assert!(edit.source == Source::Stars);
    assert!(edit.submission().is_err());
    edit.fields.selected = true;
    edit.fields.score = None;
    edit.fields.note = "新的私密笔记".into();
    let change = edit.submission().unwrap();
    assert!(change.target().is_some());
    assert_eq!(
        change.body,
        json!({"version":1,"score":null,"note":"新的私密笔记","selected":true})
    );
    assert!(change.accepted(item(1)).is_err());
    for (key, value) in [
        ("id", "00112233-4455-4677-8899-aaaabbbbcccc"),
        ("repo", "Demo/Other"),
    ] {
        let mut reply = item(2);
        reply[key] = json!(value);
        assert!(change.accepted(reply).is_err());
    }
    let mut reply = item(2);
    reply["selected"] = json!(true);
    reply["score"] = Value::Null;
    reply["note"] = json!("新的私密笔记");
    board.saved(change.accepted(reply).unwrap());
    assert!(board.edit.is_none());
    let list = board.rows.unwrap();
    assert_eq!(list.len(), 1);
    assert!(list[0].fields.selected);
    assert_eq!(list[0].published_in[0].title, "第一期");
}

#[test]
fn conflict_refresh_keeps_local_notes_and_adopts_unmodified_remote_fields_only_after_choice() {
    let mut board = board();
    let edit = board.edit.as_mut().unwrap();
    edit.fields.note = "本次修改".into();
    edit.confirm = true;
    board.interrupted();
    assert!(board.edit.as_ref().unwrap().submission().is_err());
    assert!(board.pick("Demo/Other".into(), Source::Stars).is_err());
    let mut remote = item(2);
    remote["summary"] = json!("另一台设备修改");
    remote["note"] = json!("另一台设备的笔记");
    board.loaded(rows(remote));
    let edit = board.edit.as_mut().unwrap();
    assert!(!edit.confirm && edit.submission().is_err());
    assert_eq!(edit.fields.note, "本次修改");
    assert_eq!(edit.original.as_ref().unwrap().version, 1);
    assert_eq!(
        edit.compare.as_ref().unwrap().fields.note,
        "另一台设备的笔记"
    );
    edit.resolve(true).unwrap();
    assert_eq!(edit.fields.summary, "另一台设备修改");
    assert_eq!(
        edit.submission().unwrap().body,
        json!({"version":2,"note":"本次修改"})
    );
    board.back();
    assert!(board.edit.as_ref().unwrap().discard);
    board.back();
    assert!(board.unsaved() && !board.edit.as_ref().unwrap().discard);
    board.loaded(Vec::new());
    assert!(board.edit.as_ref().unwrap().submission().is_err());
}

#[test]
fn duplicate_create_never_overwrites_private_data_or_submits_on_refresh() {
    let mut board = Workbench::default();
    board.pick("Demo/Example".into(), Source::Manual).unwrap();
    board.edit.as_mut().unwrap().fields.selected = true;
    board.interrupted();
    board.loaded(rows(item(3)));
    let edit = board.edit.as_mut().unwrap();
    assert!(edit.submission().is_err());
    edit.resolve(true).unwrap();
    assert_eq!(edit.fields.note, "合成笔记");
    assert_eq!(
        edit.submission().unwrap().body,
        json!({"version":3,"selected":true})
    );
    board.loaded(rows(item(4)));
    let edit = board.edit.as_mut().unwrap();
    edit.resolve(false).unwrap();
    assert!(!edit.dirty() && edit.submission().is_err());
}

#[test]
fn rejects_wrong_schema_duplicate_names_invalid_versions_links_and_limits() {
    assert!(Topic::list(json!({"schema":2,"items":[]})).is_err());
    assert!(Topic::list(json!({"schema":1,"items":[item(1),item(2)]})).is_err());
    for (key, value) in [
        ("id", json!("../other")),
        ("id", json!("00112233-4455-1677-8899-aabbccddeeff")),
        ("id", json!("00112233-4455-4677-0899-aabbccddeeff")),
        ("url", json!("https://example.invalid/fake")),
        ("stage", json!("publishing")),
        ("score", json!(11)),
        ("version", json!(0)),
        ("tag", json!("two tags")),
        ("tag", json!("#demo")),
        ("tag", json!("字".repeat(31))),
        ("summary", json!("字".repeat(601))),
        ("note", json!("字".repeat(2001))),
        ("imageUrl", json!("https://demo@example.invalid/a")),
        ("imageUrl", json!("https://@example.invalid")),
        ("referenceUrl", json!("http://example.invalid/path")),
        (
            "referenceUrl",
            json!("https://example.invalid/".to_string() + &"x".repeat(500)),
        ),
    ] {
        let mut reply = item(1);
        reply[key] = value;
        assert!(
            Topic::list(json!({"schema":1,"items":[reply]})).is_err(),
            "{key}"
        );
    }
    let mut fields = Fields {
        stage: Stage::Tried,
        tried: true,
        tag: "字".repeat(30),
        score: Some(10),
        summary: "字".repeat(600),
        note: "字".repeat(2000),
        reference_url: "https://example.invalid/@demo".into(),
        ..Default::default()
    };
    fields.validate().unwrap();
    fields.tried = false;
    assert!(fields.validate().is_err());
    fields.apply_stage();
    assert!(fields.tried);
    fields.selected = true;
    fields.stage = Stage::Archived;
    fields.apply_stage();
    assert!(!fields.selected);
    fields.tag = "C++".into();
    fields.validate().unwrap();
    fields.tag = "one,two".into();
    assert!(fields.validate().is_err());
}

#[test]
fn discovery_dates_are_optional_read_only_calendar_dates_on_list_create_and_update() {
    let mut value = item(1);
    value["createdAt"] = json!("2025-12-31T23:54:00Z");
    let local = chrono::DateTime::parse_from_rfc3339("2025-12-31T23:54:00Z")
        .unwrap()
        .with_timezone(&chrono::Local)
        .date_naive();
    let fallback = format!("入库 {local}");
    assert_eq!(rows(value.clone())[0].date_label(), fallback);
    for invalid in [
        json!(""),
        json!("2025-02-29"),
        json!("2024-2-29"),
        json!("0000-02-28"),
        json!("2024-02-29T00:00:00Z"),
        json!(42),
        json!({}),
        Value::Null,
    ] {
        value["discoveredOn"] = invalid;
        assert_eq!(rows(value.clone())[0].date_label(), fallback);
    }
    value["discoveredOn"] = json!("2024-02-29");
    let row = rows(value.clone()).remove(0);
    assert_eq!(row.date_label(), "发现 2024-02-29");
    let put = select(row);
    assert_eq!(put.body, json!({"version":1,"selected":true}));
    value["version"] = json!(2);
    value["selected"] = json!(true);
    assert_eq!(put.accepted(value).unwrap().date_label(), "发现 2024-02-29");
    let post = create();
    assert_eq!(post.body, json!({"repo":"Demo/Example","source":"stars"}));
    let mut reply = created();
    reply["discoveredOn"] = json!("2024-02-29");
    assert_eq!(
        post.accepted(reply).unwrap().date_label(),
        "发现 2024-02-29"
    );
}

#[test]
fn narrow_wide_and_dark_layout_fit_with_long_text_and_version_comparison() {
    let ctx = egui::Context::default();
    let mut fonts = egui::FontDefinitions::default();
    let wenkai = include_bytes!("../../../../../app/src/main/res/font/lxgw_wenkai_regular.ttf");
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
        style.spacing.button_padding = egui::vec2(12., 7.);
        style.spacing.item_spacing = egui::vec2(10., 9.);
    });
    for width in [340., 465., 860., 1280.] {
        if width == 860. {
            ctx.set_visuals(egui::Visuals::dark());
        }
        let render = |board: &mut Workbench| {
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
                        board
                            .ui(ui, Some("https://example.invalid"), false)
                            .unwrap();
                        assert!(
                            ui.min_rect().width() <= width + 1.,
                            "width {} > {width}",
                            ui.min_rect().width()
                        );
                    });
                },
            );
            assert!(!out.shapes.is_empty());
            out.shapes.iter().any(|shape| matches!(&shape.shape, egui::Shape::Text(t) if t.galley.text() == "发现 2024-02-29"))
        };
        let mut board = board();
        let mut dated = item(1);
        dated["discoveredOn"] = json!("2024-02-29");
        board.loaded(rows(dated));
        board.edit.as_mut().unwrap().fields.note = "合成笔记".repeat(120);
        assert!(
            render(&mut board),
            "missing discovery date in detail at {width}"
        );
        let edit = board.edit.take();
        assert!(
            render(&mut board),
            "missing discovery date in list at {width}"
        );
        board.edit = edit;
        board.loaded(rows(item(2)));
        render(&mut board);
        board.edit = None;
        board.candidates = vec![format!("Demo/{}", "x".repeat(100))];
        for tab in [
            Tab::All,
            Tab::Add,
            Tab::Next,
            Tab::Published,
            Tab::Archived,
            Tab::Radar,
        ] {
            board.tab = tab;
            render(&mut board);
        }
    }
}
