use super::*;
use crate::pages::devices::tests::{context, layout, ui_context};
use serde_json::json;

fn sample() -> Summary {
    let s: Summary = serde_json::from_str(include_str!(
        "../../../../../app/src/androidTest/assets/ops-sample.json"
    ))
    .unwrap();
    s.validate().unwrap();
    s
}

fn device(cx: &mut Context<'_>) -> Devices {
    let mut d = Devices::default();
    let t = now();
    let report: Report=serde_json::from_value(json!({
        "version":1, "generatedAt":t, "grants":["monitor","details","processes","ops","nas"],
        "nodes":[{"id":"seoul","name":"合成主机","online":true,"measuredAt":t,"cpuPercent":37.5,"memoryPercent":46.5,
        "disk":53,"cores":4,"rx":124.2,"tx":6.3,"memory_gb":8,"history":[[t-65,15.0],[t,37.5]]}]
    })).unwrap();
    report.checked().unwrap();
    d.read = Some(Credentials::Read {
        origin: "https://example.invalid".into(),
        token: "A".repeat(43),
    });
    d.apply(cx.store, report).unwrap();
    d.insights.cache.summary = Some(sample());
    d.insights.cache.received = now();
    d.insights.cache.prefs.enabled = true;
    d
}

#[test]
fn mobile_fixture_handles_age_quiet_hours_repeat_recovery_and_empty_books() {
    let mut s = sample();
    assert!(!s.stale(5400) && s.stale(5401));
    assert_eq!(s.status(0), "巡检需关注");
    let mut c = Cache::default();
    c.prefs.enabled = true;
    c.prefs.notify = true;
    c.prefs.important = true;
    c.prefs.windows = [
        "23:00".into(),
        "06:00".into(),
        "05:00".into(),
        "07:00".into(),
    ];
    assert!(c.prefs.valid() && c.prefs.inside(0, 1439) && c.prefs.inside(0, 0));
    c.summary = Some(s.clone());
    let t = s.now;
    assert!(c.alert(t, 359).is_none());
    assert!(c.alert(t, 360).unwrap().1);
    assert!(c.alert(t + 60, 361).is_none());
    assert!(c.alert(t + 360 * 60, 720).is_some());
    s.events.clear();
    let r = s.latest.as_mut().unwrap();
    for h in &mut r.hosts {
        h.issues.clear();
        h.services.clear();
    }
    r.issues.clear();
    s.state = "ok".into();
    assert_eq!(s.status(0), "巡检正常");
    c.summary = Some(s.clone());
    assert_eq!(
        c.alert(t + 360 * 60 + 1, 721),
        Some(("服务器巡检已恢复", false))
    );
    assert!(c.alert(t + 360 * 60 + 2, 722).is_none());
    s.state = "stale".into();
    c.summary = Some(s);
    assert!(c.alert(t + 86400, 419).is_none());
    assert!(c.alert(t + 86460, 420).is_some());
}

#[test]
fn latest_event_wins_even_when_recovery_and_recurrence_arrive_out_of_order() {
    let mut s = sample();
    let mut recovery = s.events[0].clone();
    recovery.phase = "recovered".into();
    recovery.seq = 2;
    s.events.insert(0, recovery);
    s.resolve_events();
    assert_eq!(s.events.len(), 1);
    assert!(!s.events[0].active());
    let mut recurring = s.events[0].clone();
    recurring.seq = 3;
    recurring.phase = "open".into();
    s.events.insert(0, recurring);
    s.resolve_events();
    assert_eq!(s.events.len(), 1);
    assert!(s.events[0].active());
}

#[test]
fn mobile_sample_and_device_views_fit_all_widths() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut d = device(&mut cx);
    for v in [
        View::Device("seoul".into()),
        View::Ops,
        View::Trend,
        View::Backups,
        View::Events,
        View::Settings,
        View::Nas,
    ] {
        d.insights.go(v);
        for width in [330., 660., 1008.] {
            layout(&ctx, width, |ui| d.ui(ui, &mut cx));
        }
    }
}

#[test]
fn pointer_opens_card_metric_and_tabs_then_returns_to_the_same_host() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut d = device(&mut cx);
    let mut click = |d: &mut Devices, label: &str| {
        let mut frame = |d: &mut Devices, events| {
            ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        vec2(1008., 1200.),
                    )),
                    events,
                    focused: true,
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| d.ui(ui, &mut cx));
                },
            )
        };
        frame(d, vec![]);
        let pos = frame(d, vec![])
            .shapes
            .into_iter()
            .find_map(|shape| match shape.shape {
                egui::Shape::Text(text) if text.galley.text() == label => {
                    Some(text.visual_bounding_rect().center())
                }
                _ => None,
            })
            .unwrap_or_else(|| panic!("missing {label}"));
        for pressed in [true, false] {
            frame(
                d,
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
    };
    click(&mut d, "合成主机");
    assert_eq!(d.insights.view, View::Device("seoul".into()));
    click(&mut d, "46.5%");
    assert_eq!(d.insights.metric, 1);
    click(&mut d, "巡检与备份");
    assert_eq!(d.insights.view, View::Ops);
    click(&mut d, "备份中心");
    assert_eq!(d.insights.view, View::Backups);
    click(&mut d, "按业务");
    assert!(d.insights.by_service);
    assert!(d.back());
    assert_eq!(d.insights.view, View::Device("seoul".into()));
    assert!(d.back());
    assert_eq!(d.insights.view, View::List);
}

#[test]
fn cache_isolated_by_connection_and_erased_on_revoke() {
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut d = device(&mut cx);
    d.insights.save(cx.store);
    let mut other = Insights::default();
    other.restore(cx.store, d.read.as_ref());
    assert!(other.cache.summary.is_some());
    other.restore(
        cx.store,
        Some(&Credentials::Read {
            origin: "https://example.invalid".into(),
            token: "B".repeat(43),
        }),
    );
    assert!(other.cache.samples.is_empty() && other.cache.summary.is_none());
    d.insights.go(View::Ops);
    assert!(d.insights.pending.is_some());
    let mut report = d.report.take().unwrap();
    report.grants = Some(vec!["monitor".into()]);
    assert!(report.checked().is_err());
    report.nodes[0].resources = Default::default();
    report.checked().unwrap();
    d.apply(cx.store, report).unwrap();
    assert!(d.insights.pending.is_none() && d.insights.cache.summary.is_none());
    assert!(d.insights.cache.samples["seoul"][0].values[2].is_none());
    d.disconnect(cx.store, false).unwrap();
    assert!(cx.store.get::<Cache>(KEY).is_none());
}
