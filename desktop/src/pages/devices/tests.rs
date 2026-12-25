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
        .complete(&ctx, &mut cx, Ok(Outcome::Connected(read, Some(report))))
        .unwrap();
    device
        .complete(&ctx, &mut cx, Ok(Outcome::Connected(node, None)))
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
