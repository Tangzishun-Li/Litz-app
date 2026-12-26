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
    edit.fields.selected = true;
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
        };
        let mut board = board();
        board.edit.as_mut().unwrap().fields.note = "合成笔记".repeat(120);
        render(&mut board);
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
