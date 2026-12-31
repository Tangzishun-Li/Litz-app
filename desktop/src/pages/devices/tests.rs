use super::*;
use serde_json::{json, Value};

pub(super) fn context(store: &mut Store) -> Context<'_> {
    Context {
        store,
        query: "",
        navigate: None,
        notice: None,
    }
}

fn fixture(time: i64) -> Value {
    json!({
        "version":1, "generatedAt":time,
        "nodes":[{"id":"n0","name":"合成主机甲","online":true,"measuredAt":time,"cpuPercent":43.5,"memoryPercent":67},
            {"id":"n1","name":"合成主机乙","online":false},
            {"id":"n2","name":"仅有内存的示例主机","online":true,"measuredAt":time-35,"memoryPercent":90}],
        "subscriptions":[{"id":"codex-local","name":"Codex","measuredAt":time,"windows":[{"label":"5h","remaining":68}]}],
        "rssUnread":0
    })
}

fn suggested_pairing() -> (Credentials, Report) {
    let keys = Credentials::Read {
        origin: "https://desk.invalid".into(),
        token: "r".repeat(43),
    };
    let mut report: Report = serde_json::from_value(json!({
        "version": 1, "generatedAt": now(), "pairDefaults": ["netease", "monitor", "details"]
    }))
    .unwrap();
    report.authenticated_origin = Some(keys.address().to_owned());
    report.received = Some(Instant::now());
    (keys, report)
}

#[test]
fn suggestions_are_neither_grants_nor_cached_authority() {
    let (keys, mut report) = suggested_pairing();
    let proposed = Form::replacement(&keys, Some(&report));
    assert_eq!(proposed.grants, ["details", "monitor", "netease"]);
    assert_eq!(proposed.address, keys.address());
    assert!(!proposed.can_submit() && proposed.confirm.is_none() && !proposed.books_only);
    assert!(!report.allows("netease") && report.grants.is_none());
    let saved = serde_json::to_value(&report).unwrap();
    assert!(saved.get("authenticatedOrigin").is_none() && saved.get("pairDefaults").is_none());
    report.device = Some("a".repeat(16));
    report.grants = Some(vec!["usage".to_owned()]);
    assert!(report.allows("usage") && !report.allows("monitor"));
    assert_eq!(
        Form::replacement(&keys, Some(&report)).grants,
        proposed.grants
    );
    report.grants = Some(vec!["details".to_owned()]);
    assert!(report.checked().is_err());
    assert!(Form::replacement(&keys, Some(&report)).grants.is_empty());

    let (_, mut report) = suggested_pairing();
    let agent = Credentials::Agent {
        origin: keys.address().into(),
        token: "a".repeat(64),
    };
    assert!(report.defaults_for(&agent).is_none());
    assert!(Form::replacement(&keys, None).grants.is_empty());
    report.cached = true;
    assert!(report.defaults_for(&keys).is_none());
    report.cached = false;
    report.received = Instant::now().checked_sub(Duration::from_secs(901));
    assert!(report.defaults_for(&keys).is_none());
    report.received = Some(Instant::now());
    report.authenticated_origin = Some("https://other.invalid".into());
    assert!(report.defaults_for(&keys).is_none());
    report.authenticated_origin = None;
    assert!(report.defaults_for(&keys).is_none());
}

#[test]
fn invalid_pair_defaults_never_preselect_a_subset_or_book_only() {
    let (keys, _) = suggested_pairing();
    for defaults in [
        json!(null),
        json!([]),
        json!("monitor"),
        json!(["monitor", false]),
        json!(["monitor", "nodes"]),
        json!(["usage", "usage"]),
        json!(["unread", "details"]),
        json!(["processes"]),
        json!(["flow"]),
    ] {
        let mut data = fixture(now());
        data["pairDefaults"] = defaults;
        let mut report: Report = serde_json::from_value(data).unwrap();
        report.received = Some(Instant::now());
        report.authenticated_origin = Some(keys.address().into());
        report.checked().unwrap();
        let form = Form::replacement(&keys, Some(&report));
        assert!(form.suggestion.is_none() && form.grants.is_empty() && !form.books_only);
    }
}

#[test]
fn manual_pairing_uses_the_phone_permission_titles() {
    assert_eq!(
        GRANTS,
        [
            ("monitor", "设备负载"),
            ("usage", "AI 额度"),
            ("unread", "RSS 未读"),
            ("netease", "网易云读取"),
            ("details", "设备资源与趋势"),
            ("flow", "主机今日与累计流量"),
            ("processes", "按需读取进程占用"),
            ("ops", "巡检与备份记录"),
            ("nas", "NAS 线路与容器"),
        ]
    );
}

#[test]
fn user_can_reduce_or_clear_only_the_offered_scopes_and_cancel() {
    let (keys, report) = suggested_pairing();
    let mut form = Form::replacement(&keys, Some(&report));
    let ctx = ui_context();
    let click = click_form(&ctx);
    click(&mut form, "设备负载");
    assert_eq!(form.grants, ["netease"]);
    for width in [330., 660., 1008.] {
        layout(&ctx, width, |ui| assert!(form.ui(ui).is_none()));
        assert_eq!(form.grants, ["netease"]);
    }
    click(&mut form, "清空");
    assert!(form.grants.is_empty() && !form.books_only);
    click(&mut form, "全选");
    assert_eq!(form.grants, ["details", "monitor", "netease"]);
    click(&mut form, "只申请书籍");
    assert!(form.grants.is_empty() && form.books_only);
    form.input = "Q".repeat(20);
    click(&mut form, "核对地址");
    assert!(form.confirm.as_ref().is_some_and(Pairing::books_only) && !form.can_submit());
    click(&mut form, "重新填写");
    click(&mut form, "只申请书籍");
    assert!(form.grants.is_empty() && !form.books_only);
    click(&mut form, "全选");
    form.input = "Q".repeat(20);
    click(&mut form, "核对地址");
    assert_eq!(
        form.confirm.as_ref().unwrap().grant_labels(),
        "设备负载、网易云读取、设备资源与趋势"
    );
    assert!(!form.can_submit());
    let mut devices = Devices {
        read: Some(keys),
        report: Some(report),
        form: Some(form),
        ..Devices::default()
    };
    assert!(devices.back() && devices.form.is_none() && devices.work.is_none());
    assert_eq!(
        devices.read.as_ref().unwrap().address(),
        "https://desk.invalid"
    );
    assert!(devices.report.is_some() && !devices.pairing);
    devices.form = Some(Form::replacement(
        devices.read.as_ref().unwrap(),
        devices.report.as_ref(),
    ));
    devices.revoke_read(&mut Store::memory());
    assert!(devices.form.is_none() && devices.report.is_none() && devices.read.is_none());
}

#[test]
fn edited_or_pasted_origin_and_token_mode_discard_the_suggestion() {
    let (keys, report) = suggested_pairing();
    let ctx = ui_context();
    for (address, input, mode) in [
        ("https://desk.invalid:444", "", Mode::Pair),
        ("", "https://desk.invalid\nQQQQ", Mode::Pair),
        (
            "https://desk.invalid",
            "https://other.invalid\nQQQQ",
            Mode::Pair,
        ),
        ("https://desk.invalid", "", Mode::Token),
    ] {
        let mut form = Form::replacement(&keys, Some(&report));
        form.input = format!("https://DESK.invalid:443/pulse-edge/\r\n{}", "Q".repeat(20));
        layout(&ctx, 660., |ui| assert!(form.ui(ui).is_none()));
        assert!(form.suggestion.is_some());
        form.address = address.into();
        form.input = input.into();
        form.mode = mode;
        layout(&ctx, 660., |ui| assert!(form.ui(ui).is_none()));
        assert!(form.grants.is_empty() && form.suggestion.is_none() && !form.books_only);
        form.address = keys.address().into();
        form.input.clear();
        form.mode = Mode::Pair;
        layout(&ctx, 660., |ui| assert!(form.ui(ui).is_none()));
        assert!(form.grants.is_empty() && form.suggestion.is_none());
    }
}

#[test]
fn desktop_payload_is_bounded_and_last_samples_are_not_live_forever() {
    let time = now();
    let base = fixture(time);
    let report: Report = serde_json::from_value(base.clone()).unwrap();
    report.checked().unwrap();
    assert!(report.nodes[0].live(time));
    assert!(!report.nodes[1].live(time));
    assert!(report.nodes[2].live(time));
    assert!(!report.nodes[2].live(time + 1));
    for path in [
        "/version",
        "/nodes/0/cpuPercent",
        "/nodes/0/memoryPercent",
        "/subscriptions/0/windows/0/remaining",
        "/rssUnread",
    ] {
        let mut value = base.clone();
        *value.pointer_mut(path).unwrap() = json!(if path == "/rssUnread" { -1 } else { 101 });
        assert!(!serde_json::from_value::<Report>(value).is_ok_and(|v| v.checked().is_ok()));
    }
    let mut value = base;
    value["nodes"][1]["id"] = json!("n0");
    assert!(serde_json::from_value::<Report>(value)
        .unwrap()
        .checked()
        .is_err());
}

#[test]
fn store_separates_authorizations_and_drops_revoked_remote_quota() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let ctx = egui::Context::default();
    let mut device = Devices::default();
    device.tick(&ctx, &mut cx);
    let read = Credentials::Read {
        origin: "https://example.invalid".into(),
        token: "r".repeat(43),
    };
    let node = Credentials::Agent {
        origin: "https://example.invalid".into(),
        token: "e".repeat(64),
    };
    let report = serde_json::from_value(fixture(now())).unwrap();
    device
        .complete(
            &ctx,
            &mut cx,
            Ok(Outcome::Connected(read, Some(report), None)),
        )
        .unwrap();
    device
        .complete(&ctx, &mut cx, Ok(Outcome::Connected(node, None, None)))
        .unwrap();
    assert!(cx.store.get::<RemoteQuota>(CODEX_CACHE).is_some());
    assert!(device.complete(&ctx, &mut cx, Err(net::REVOKED)).is_err());
    assert!(cx.store.get::<RemoteQuota>(CODEX_CACHE).is_none());
    assert!(device.report.is_none());
    device.disconnect(cx.store, false).unwrap();
    assert!(cx.store.secret(READ_KEY).is_none());
    assert!(cx.store.secret(AGENT_KEY).is_some());
    assert!(cx.store.pending().is_empty());
    device.deactivate(&mut cx);
    device.tick(&ctx, &mut cx);
    assert!(device.agent.is_some());
    assert!(device.work.is_none() && !device.meter.running() && !device.auto_upload);
}

#[test]
fn preview_and_disabled_modules_cannot_run_network_jobs_or_accept_late_results() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let ctx = egui::Context::default();
    let mut task: Option<Job<()>> = Some(Job::network(cx.store, &ctx, async {
        panic!("synthetic workspace attempted real transport")
    }));
    let start = Instant::now();
    loop {
        if let Some(done) = Job::poll(&mut task) {
            assert_eq!(done.unwrap_err(), "界面预览不连接真实服务");
            break;
        }
        assert!(start.elapsed() < Duration::from_secs(5));
        std::thread::sleep(Duration::from_millis(5));
    }
    let mut device = Devices::default();
    device.tick(&ctx, &mut cx);
    let (tx, rx) = std::sync::mpsc::channel::<()>();
    let job = Job::start(&ctx, async move {
        let _sender = tx;
        std::future::pending::<Result<Outcome>>().await
    });
    cx.store.flush().unwrap();
    device.work = Some(job);
    device.deactivate(&mut cx);
    assert!(matches!(
        rx.recv_timeout(Duration::from_secs(3)),
        Err(std::sync::mpsc::RecvTimeoutError::Disconnected)
    ));
    assert!(device.work.is_none());
    assert!(!cx.store.dirty());
}

pub(super) fn ui_context() -> egui::Context {
    let ctx = egui::Context::default();
    let mut fonts = egui::FontDefinitions::default();
    fonts.font_data.insert(
        "wenkai".into(),
        egui::FontData::from_static(include_bytes!(
            "../../../../app/src/main/res/font/lxgw_wenkai_regular.ttf"
        ))
        .into(),
    );
    fonts
        .families
        .get_mut(&egui::FontFamily::Proportional)
        .unwrap()
        .insert(0, "wenkai".into());
    ctx.set_fonts(fonts);
    ctx.style_mut(|style| {
        for name in [egui::TextStyle::Body, egui::TextStyle::Button] {
            style.text_styles.get_mut(&name).unwrap().size = 16.;
        }
    });
    ctx
}

pub(super) fn layout(ctx: &egui::Context, width: f32, mut draw: impl FnMut(&mut Ui)) {
    let input = egui::RawInput {
        screen_rect: Some(egui::Rect::from_min_size(
            egui::Pos2::ZERO,
            egui::vec2(width, 1600.),
        )),
        ..Default::default()
    };
    let output = ctx.run(input, |ctx| {
        egui::CentralPanel::default().show(ctx, |ui| draw(ui));
    });
    let mut labels = 0;
    for clipped in output.shapes {
        if let egui::Shape::Text(text) = clipped.shape {
            if text.galley.text().trim().is_empty() {
                continue;
            }
            let bounds = text.visual_bounding_rect();
            assert!(
                bounds.right() <= width + 1.,
                "horizontal overflow at {width}, x = {}, {}",
                bounds.right(),
                text.galley.text()
            );
            labels += 1;
        }
    }
    assert!(labels >= 4);
}

#[test]
fn synthetic_workspaces_fit_narrow_and_wide_content_areas() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut device = Devices::default();
    let mut ai = Ai::default();
    let mut nodes = Nodes::default();
    device.tick(&ctx, &mut cx);
    let data = fixture(now());
    device
        .apply(cx.store, serde_json::from_value(data).unwrap())
        .unwrap();
    ai.tick(&ctx, &mut cx);
    nodes.tick(&ctx, &mut cx);
    for width in [330., 680., 1180.] {
        layout(&ctx, width, |ui| device.ui(ui, &mut cx));
        device.form = Some(Form::default());
        layout(&ctx, width, |ui| device.ui(ui, &mut cx));
        assert!(device.back());
        layout(&ctx, width, |ui| ai.ui(ui, &mut cx));
        layout(&ctx, width, |ui| nodes.ui(ui, &mut cx));
    }
    assert!(!device.meter.running());
    ai.deactivate(&mut cx);
    nodes.deactivate(&mut cx);
    assert!(cx.store.pending().is_empty());
}

#[test]
fn b5_device_detail_fixture_reports_summary_and_online_total() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut device = Devices::default();
    device.tick(&ctx, &mut cx);
    device
        .apply(cx.store, serde_json::from_value(fixture(now())).unwrap())
        .unwrap();
    let input = egui::RawInput {
        screen_rect: Some(egui::Rect::from_min_size(
            egui::Pos2::ZERO,
            egui::vec2(900., 1200.),
        )),
        ..Default::default()
    };
    let output = ctx.run(input, |ctx| {
        egui::CentralPanel::default().show(ctx, |ui| device.ui(ui, &mut cx));
    });
    let mut texts = Vec::new();
    for item in output.shapes {
        if let egui::Shape::Text(text) = item.shape {
            texts.push(text.galley.text().to_owned());
        }
    }
    assert!(texts.iter().any(|text| text == "设备详情"));
    assert!(texts.iter().any(|text| text.ends_with("/ 3 在线")));
}

#[test]
fn monitor_keeps_names_status_and_missing_samples_distinct_at_grid_breakpoints() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut data = fixture(now());
    data["nodes"][0]["name"] = json!("渲染工作站".repeat(20));
    data["nodes"][2]["measuredAt"] = json!(now() - 3600);
    data["rssUnread"] = json!(i32::MAX);
    let report: Report = serde_json::from_value(data).unwrap();
    report.checked().unwrap();
    let mut devices = Devices::default();
    devices.apply(cx.store, report).unwrap();
    for width in [330., 455., 570., 660., 950., 1008.] {
        layout(&ctx, width, |ui| devices.ui(ui, &mut cx));
    }
    let mut render = |query| {
        cx.query = query;
        let input = egui::RawInput {
            screen_rect: Some(egui::Rect::from_min_size(
                egui::Pos2::ZERO,
                egui::vec2(1030., 820.),
            )),
            ..Default::default()
        };
        let output = ctx.run(input, |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| devices.ui(ui, &mut cx));
        });
        output
            .shapes
            .into_iter()
            .filter_map(|item| match item.shape {
                egui::Shape::Text(t) => Some((t.galley.text().to_owned(), t.pos)),
                _ => None,
            })
            .collect::<Vec<_>>()
    };
    let all = render("");
    let rows: Vec<_> = all
        .iter()
        .filter(|(text, _)| text == "CPU")
        .map(|(_, p)| p.y)
        .collect();
    assert_eq!(rows.len(), 3);
    assert!(rows.iter().all(|y| (y - rows[0]).abs() < 1.));
    let filtered = render("仅有内存");
    for label in ["0 / 1 在线", "已过期", "未提供", "90.0%"] {
        assert!(filtered.iter().any(|(text, _)| text == label), "{label}");
    }
    assert!(!filtered.iter().any(|(text, _)| text == "43.5%"));
    let empty = render("没有此设备");
    assert!(empty.iter().any(|(text, _)| text == "没有匹配的设备"));
    assert!(!empty.iter().any(|(text, _)| text == "CPU"));
}

#[test]
fn desktop_availability_filter_never_treats_cached_samples_as_live() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut page = Devices::default();
    page.apply(cx.store, serde_json::from_value(fixture(now())).unwrap())
        .unwrap();
    let mut render = |page: &mut Devices, events| {
        ctx.run(
            egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(1080., 1100.),
                )),
                focused: true,
                events,
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| page.ui(ui, &mut cx));
            },
        )
        .shapes
        .into_iter()
        .filter_map(|item| match item.shape {
            egui::Shape::Text(t) => Some((
                t.galley.text().to_owned(),
                t.visual_bounding_rect().center(),
            )),
            _ => None,
        })
        .collect::<Vec<_>>()
    };
    render(&mut page, vec![]);
    let pos = render(&mut page, vec![])
        .into_iter()
        .find(|(text, _)| text == "在线")
        .unwrap()
        .1;
    for pressed in [true, false] {
        render(
            &mut page,
            vec![
                egui::Event::PointerMoved(pos),
                egui::Event::PointerButton {
                    pos,
                    pressed,
                    button: egui::PointerButton::Primary,
                    modifiers: egui::Modifiers::NONE,
                },
            ],
        );
    }
    let live = render(&mut page, vec![]);
    assert!(live.iter().any(|(text, _)| text == "合成主机甲"));
    assert!(!live.iter().any(|(text, _)| text == "合成主机乙"));
    page.report.as_mut().unwrap().cached = true;
    let stale = render(&mut page, vec![]);
    assert!(stale.iter().any(|(text, _)| text == "没有匹配的设备"));
    assert!(!stale.iter().any(|(text, _)| text == "CPU"));
    assert!(page.back());
    let all = render(&mut page, vec![]);
    assert!(all.iter().any(|(text, _)| text == "合成主机乙"));
    assert!(!page.back() && page.work.is_none());
}
