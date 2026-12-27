use super::super::tests::{get, sample};
use super::*;

fn detailed() -> Value {
    let mut data = sample();
    data["selective"] = json!(true);
    data["audit"]["items"] = json!([
        {"key":"1".repeat(24),"name":"曲一","artist":"甲","reason":"found","detail":"marker"},
        {"key":"2".repeat(24),"name":"曲二","artist":"甲","reason":"found","detail":"tags"},
        {"key":"3".repeat(24),"name":"曲三","artist":"乙","reason":"queued","detail":"waiting"},
        {"key":"4".repeat(24),"name":"曲四","artist":"乙","reason":"missing","detail":""},
        {"key":"5".repeat(24),"name":"曲五","artist":"乙","reason":"failed","detail":"storage"},
        {"key":"6".repeat(24),"name":"曲六","artist":"丙","reason":"removed","detail":""},
        {"key":"7".repeat(24),"name":"曲七","artist":"丙","reason":"manual","detail":"ambiguous"}
    ]);
    data
}

fn body(action: Action, s: &Status, selection: &Selection) -> Outcome<Value> {
    command(action, Some(s), &"8".repeat(32), &"9".repeat(24), selection)
}

#[test]
fn inspection_proofs_are_never_interchangeable() {
    let modern = get(&detailed()).unwrap();
    let legacy = get(&sample()).unwrap();
    let mut pick = Selection::default();
    assert_eq!(
        body(Action::Inspect, &modern, &pick).unwrap()["selective"],
        true
    );
    for request in [
        body(Action::InspectAll, &modern, &pick),
        body(Action::Inspect, &legacy, &pick),
    ] {
        let request = request.unwrap();
        assert_eq!(request["action"], "inspect");
        assert!(request.get("selective").is_none());
    }
    assert!(body(Action::RepairSelected, &modern, &pick).is_err());
    pick.selected.insert("5".repeat(24));
    assert!(body(Action::RepairSelected, &legacy, &pick).is_err());
    assert!(body(Action::Repair, &modern, &pick).is_err());
    assert_eq!(
        body(Action::RepairSelected, &modern, &pick).unwrap(),
        json!({
            "op":"backup","action":"repair_selected","revision":"a".repeat(32),
            "proof":"b".repeat(32),"key":"9".repeat(24),"scope":"8".repeat(32),"keys":["5".repeat(24)]
        })
    );
    for blocked in ["1", "3", "7", "f"] {
        pick.selected.insert(blocked.repeat(24));
        assert!(pick.keys(&modern).is_err());
        pick.selected.remove(&blocked.repeat(24));
    }
    let mut changed = modern;
    changed.queue_paused = true;
    assert!(pick.keys(&changed).is_err());
    changed.queue_paused = false;
    changed.audit.as_mut().unwrap().proof.clear();
    assert!(pick.keys(&changed).is_err());
}

#[test]
fn the_receipt_must_account_for_every_selected_key_and_not_just_the_count() {
    let mut data = detailed();
    let mut pick = Selection::default();
    pick.selected.insert("5".repeat(24));
    data["added"] = json!(1);
    assert!(!pick.receipt_matches(&get(&data).unwrap()));
    data["audit"]["items"][4]["reason"] = json!("queued");
    data["audit"]["items"][4]["detail"] = json!("waiting");
    data["audit"]["failed"] = json!(0);
    data["audit"]["queued"] = json!(2);
    assert!(pick.receipt_matches(&get(&data).unwrap()));
    data["added"] = json!(2);
    assert!(!pick.receipt_matches(&get(&data).unwrap()));
    data["issue"] = json!("incomplete");
    assert!(!pick.receipt_matches(&get(&data).unwrap()));
    data["added"] = json!(0);
    assert!(pick.receipt_matches(&get(&data).unwrap()));
}

#[test]
fn incomplete_inventories_and_ambiguous_albums_are_read_only() {
    let mut data = detailed();
    data["catalog"]["usable"] = json!(false);
    data["audit"]["items"][6]["detail"] = json!("album_mismatch");
    let status = get(&data).unwrap();
    let mut pick = Selection::default();
    pick.selected.insert("4".repeat(24));
    assert!(pick.keys(&status).is_err());
    let item = &status.audit.as_ref().unwrap().items[6];
    assert!(!item.reason.eligible());
    assert!(item.why().contains("专辑不同"));
}

#[test]
fn malformed_or_duplicate_rows_cannot_reach_confirmation() {
    for (field, value) in [
        ("key", json!("1".repeat(24))),
        ("key", json!("A".repeat(24))),
        ("name", json!("x".repeat(81))),
        ("artist", json!("x".repeat(65))),
        ("reason", json!("found")),
        ("reason", json!("other")),
    ] {
        let mut data = detailed();
        data["audit"]["items"][4][field] = value;
        assert!(get(&data).is_err());
    }
    let mut data = detailed();
    data["audit"]["items"].as_array_mut().unwrap().pop();
    assert!(get(&data).is_err());
}

#[test]
fn hard_limit_and_fresh_result_clear_every_selection() {
    let mut data = detailed();
    let count = LIMIT + 1;
    let items = (0..count)
        .map(|i| {
            json!({
                "key":format!("{i:024x}"),"name":"曲","artist":"甲","reason":"missing","detail":""
            })
        })
        .collect::<Vec<_>>();
    data["audit"] = json!({
        "total":count, "found":0,"queued":0,"missing":count,"failed":0,
        "removed":0,"manual":0,"verify":0,"deferred":0,"proof":"b".repeat(32),
        "examples":[],"items":items
    });
    let status = get(&data).unwrap();
    let mut p = Panel::default();
    let selection = &mut p.selection;
    selection
        .selected
        .extend((0..LIMIT).map(|i| format!("{i:024x}")));
    let payload = body(Action::RepairSelected, &status, selection).unwrap();
    assert!(serde_json::to_vec(&payload).unwrap().len() <= 4096);
    assert_eq!(payload["keys"].as_array().unwrap().len(), LIMIT);
    selection.selected.insert(format!("{LIMIT:024x}"));
    assert!(selection.keys(&status).is_err());
    p.confirm = Some(Action::RepairSelected);
    assert_eq!(p.accept(get(&data)), None);
    assert!(p.confirm.is_none() && p.selection.len() == 0);
}

#[test]
fn filters_keep_hidden_picks_and_review_shows_the_exact_list() {
    let s = get(&detailed()).unwrap();
    let a = s.safe_audit().unwrap();
    let mut selection = Selection::default();
    selection.filter = Filter::Eligible;
    assert_eq!(selection.rows(a).len(), 3);
    selection.selected.insert("5".repeat(24));
    selection.search = "丙".into();
    assert_eq!(selection.rows(a).len(), 1);
    assert!(selection.rows(a)[0].why().contains("文件缺失"));
    assert_eq!(selection.keys(&s).unwrap().len(), 1);
    for width in [350., 940.] {
        for review in [false, true] {
            let ctx = egui::Context::default();
            let input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(width, 1500.),
                )),
                ..Default::default()
            };
            let out = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    let mut confirm = review.then_some(Action::RepairSelected);
                    assert_eq!(
                        controls(ui, &s, Action::Inspect, &mut confirm, &mut selection),
                        None
                    );
                    assert!(ui.min_rect().right() <= width + 2.);
                });
            });
            let visible = |text: &str| {
                out.shapes.iter().any(
                    |s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text().contains(text)),
                )
            };
            assert_eq!(visible("曲五"), review);
            assert_eq!(visible("曲六"), !review);
            assert_eq!(visible("确认所选入库"), review);
            assert!(!visible("并同步新增"));
        }
    }
}
