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
        "version":1, "generatedAt":t, "device":"aaaaaaaaaaaaaaaa", "grants":["monitor","details","processes","ops","nas"],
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
fn backup_times_do_not_promote_later_or_previous_evidence() {
    let checked = 1_700_000_060;
    assert_eq!(center::backup_time(None, checked, None), "未记录");
    assert_eq!(
        center::backup_time(Some(checked), checked, None),
        stamp(checked)
    );
    assert_eq!(
        center::backup_time(Some(checked + 1), checked, None),
        "晚于巡检"
    );
    assert_eq!(
        center::backup_time(Some(checked - 60), checked, Some(checked)),
        format!("{} · 早于采集", stamp(checked - 60))
    );
}

#[test]
fn backup_notes_distinguish_offline_source_from_group_alerts() {
    let mut s = sample();
    let r = s.latest.as_mut().unwrap();
    let mut b = r.backups[0].clone();
    let source = r.hosts.iter_mut().find(|m| m.id == b.host).unwrap();
    source.reachable = false;
    b.versions = 0;
    b.pending = 0;
    b.failed = false;
    b.empty = false;
    assert_eq!(center::backup_status(&b), "未记录");
    b.versions = 2;
    assert_eq!(center::backup_status(&b), "2 个版本");
    b.pending = 1;
    assert_eq!(center::backup_status(&b), "待传 1");
    let mut late = s.events[0].clone();
    late.host = b.host.clone();
    late.code = "backup_late".into();
    late.group = Some(b.group.clone());
    late.phase = "open".into();
    late.service = None;
    s.events = vec![late.clone()];
    assert_eq!(
        center::backup_notes(&b, &s, 0, true),
        vec!["组内逾期", "来源离线", "缓存记录"]
    );
    late.seq += 1;
    late.phase = "recovered".into();
    s.events.push(late);
    s.resolve_events();
    assert_eq!(
        center::backup_notes(&b, &s, 5401, false),
        vec!["来源离线", "巡检过期"]
    );
    s.events[0].phase = "open".into();
    s.events[0].host = "fleet".into();
    s.events[0].group = None;
    assert_eq!(center::backup_notes(&b, &s, 0, false), vec!["来源离线"]);
    b.mode = "book".into();
    b.empty = true;
    b.pending = 0;
    b.versions = 0;
    assert_eq!(center::backup_status(&b), "尚无归档");
}

#[test]
fn attention_filter_keeps_source_and_group_alerts_on_a_completed_archive() {
    let mut s = sample();
    let r = s.latest.as_mut().unwrap();
    let mut b = r.backups[0].clone();
    let source = r.hosts.iter_mut().find(|m| m.id == b.host).unwrap();
    source.reachable = true;
    source.issues.clear();
    b.pending = 0;
    b.failed = false;
    b.empty = false;
    b.versions = 2;
    let mut event = s.events[0].clone();
    s.events.clear();
    assert!(!center::needs_attention(&b, &s));
    event.phase = "open".into();
    event.host = b.host.clone();
    event.group = Some(b.group.clone());
    event.service = None;
    event.code = "backup_late".into();
    s.events.push(event);
    assert!(center::needs_attention(&b, &s));
    s.events[0].code = "backup_failed".into();
    assert!(center::needs_attention(&b, &s));
    s.events[0].group = None;
    assert!(!center::needs_attention(&b, &s));
    s.events[0].code = "offline".into();
    assert!(center::needs_attention(&b, &s));
    s.events.clear();
    b.pending = 1;
    assert!(center::needs_attention(&b, &s));
    b.pending = 0;
    b.failed = true;
    assert!(center::needs_attention(&b, &s));
    b.failed = false;
    b.empty = true;
    b.mode = "book".into();
    assert!(center::needs_attention(&b, &s));
}

#[test]
fn backup_warnings_count_sources_once_and_keep_nas_and_groups_separate() {
    let s = sample();
    let mut r = s.latest.unwrap();
    let event = |host: &str| Event {
        host: host.into(),
        code: "backup_late".into(),
        service: None,
        ..s.events[0].clone()
    };
    let mut grouped = event("ca");
    grouped.group = Some("app".into());
    let mut closed = event("seoul");
    closed.phase = "recovered".into();
    let mut offline = event("tw");
    offline.code = "offline".into();
    let events = [
        event("west"),
        event("gz"),
        event("nas"),
        event("fleet"),
        grouped,
        closed,
        offline,
    ];
    assert!(center::backup_warnings(&r, &[]).is_empty());
    let expected = vec!["来源异常 2 台", "存储端需检查"];
    assert_eq!(center::backup_warnings(&r, &events), expected);
    for m in &mut r.hosts {
        if m.id == "west" || m.id == "nas" {
            m.issues = vec!["backup_failed".into(), "backup_late".into()];
        }
    }
    assert_eq!(
        center::backup_warnings(&r, &[]),
        vec!["来源异常 1 台", "存储端需检查"]
    );
    assert_eq!(center::backup_warnings(&r, &events), expected);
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

fn monitor_sample() -> serde_json::Value {
    let phone: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../../app/src/androidTest/assets/monitor-sample.json"
    ))
    .unwrap();
    // The isolated gateway suite only mounts selfhost.
    let server: serde_json::Value = serde_json::from_str(include_str!(
        "../../../../../selfhost/qa/monitor-sample.fixture"
    ))
    .unwrap();
    assert_eq!(phone, server);
    phone
}

#[test]
fn shared_sample_preserves_zero_missing_stale_and_scope_boundaries() {
    let source = monitor_sample();
    let mut report: Report = serde_json::from_value(source["desktop"].clone()).unwrap();
    report.checked().unwrap();
    let t = report.generated_at;
    let h = &report.nodes[0];
    assert_eq!(h.measured_at, Some(t - 5));
    assert_eq!(h.cpu_percent, Some(0.));
    assert_eq!(h.resources.history, [(t - 15, 40.), (t - 5, 0.)]);
    assert_eq!(h.resources.memory_gb, Some(16.));
    assert_eq!(h.resources.rx, Some(1024.5));
    assert_eq!(h.resources.tx, Some(0.));
    assert_eq!(h.state(t + 30, false), "在线");
    assert_eq!(h.state(t + 31, false), "已过期");
    assert_eq!(h.state(t, true), "缓存已过期");
    let c = h.traffic.as_ref().unwrap();
    assert!(c.current(t - 5, t) && !c.current(t - 5, t + 86400));
    assert_eq!(c.rx_today, Some(2147483648));
    assert_eq!(c.tx_today, Some(0));
    assert_eq!(c.rx_bytes, Some(8589934592));
    assert_eq!(flow_stamp(c.since.unwrap()), "01-01 00:00:00");
    for denied in ["usage", "monitor", "details", "flow"] {
        let mut wrong = report.clone();
        wrong.grants.as_mut().unwrap().retain(|g| g != denied);
        assert_eq!(wrong.checked(), Err(net::REVOKED));
    }
    report.nodes[0].status = Some("offline".into());
    assert_eq!(report.nodes[0].state(t, false), "已离线");
    let mut old: Report = serde_json::from_value(source["legacy"].clone()).unwrap();
    old.checked().unwrap();
    let node = &mut old.nodes[0];
    assert!(node.traffic.is_none() && node.resources.disk.is_none());
    node.online = false;
    assert_eq!(node.state(t, false), "未知");
    node.traffic = report.nodes[0].traffic.clone();
    assert_eq!(old.checked(), Err(net::REVOKED));

    let nas: Nas = serde_json::from_value(source["nas"].clone()).unwrap();
    assert!(!nas.expired(0) && nas.expired(1));
    let snap = nas.snapshot.unwrap();
    assert!(snap.partial);
    assert_eq!(snap.containers[0].cpu, Some(105.5));
    assert_eq!(snap.containers[0].tx, Some(0));
    let hosts = sample().latest.unwrap().hosts;
    let mut ca = hosts.iter().find(|h| h.id == "ca").unwrap().clone();
    assert_eq!(ca.available(), "Web");
    ca.reachable = false;
    assert_eq!(ca.available(), "未知");
    let linux = hosts.iter().find(|h| h.id == "seoul").unwrap();
    assert_eq!(linux.available(), "未知");
    assert_eq!(linux.load, Some(0.57));
}

#[test]
fn two_desktops_keep_independent_receipts_and_discard_late_replies() {
    let source = monitor_sample();
    let ctx = ui_context();
    let mut win = Store::memory();
    let mut mac = Store::memory();
    let mut windows = context(&mut win);
    let mut macos = context(&mut mac);
    let mut left = Devices::default();
    let mut right = Devices::default();
    let report: Report = serde_json::from_value(source["desktop"].clone()).unwrap();
    let mut other = report.clone();
    other.device = Some("b".repeat(16));
    for (d, cx, sample, seed) in [
        (&mut left, &mut windows, &report, "A"),
        (&mut right, &mut macos, &other, "B"),
    ] {
        d.tick(&ctx, cx);
        let read = Credentials::Read {
            origin: "https://example.invalid".into(),
            token: seed.repeat(43),
        };
        let receipt = gateway::Access {
            device: sample.device.clone().unwrap(),
            grants: sample.grants.clone().unwrap(),
        };
        let connected = Outcome::Connected(read, Some(sample.clone()), Some(receipt));
        d.complete(&ctx, cx, Ok(connected)).unwrap();
        let mut restored = Insights::default();
        restored.restore(cx.store, d.read.as_ref());
        assert!(restored.accepts(sample));
        let mut wider = sample.clone();
        wider.grants.as_mut().unwrap().push("nas".into());
        assert!(!restored.accepts(&wider));
        let legacy = serde_json::from_value(source["legacy"].clone()).unwrap();
        assert!(!restored.accepts(&legacy));
        for width in [330., 1008.] {
            d.insights.go(View::Device("seoul".into()));
            layout(&ctx, width, |ui| d.ui(ui, cx));
        }
    }
    assert!(!left.insights.accepts(&other));
    assert!(left.complete(&ctx, &mut windows, Err("测试断网")).is_err());
    assert!(left.report.as_ref().unwrap().cached);
    assert!(
        windows
            .store
            .get::<RemoteQuota>(CODEX_CACHE)
            .unwrap()
            .cached
    );
    let mut late = report.clone();
    late.generated_at += 1;
    late.nodes[0].measured_at = Some(report.generated_at - 10);
    late.nodes[0].cpu_percent = Some(90.);
    late.nodes[0].resources.history.clear();
    left.complete(&ctx, &mut windows, Ok(Outcome::Updated(late)))
        .unwrap();
    let live = left.report.as_ref().unwrap();
    assert!(!live.cached);
    assert_eq!(live.nodes[0].cpu_percent, Some(0.));
    assert_eq!(live.nodes[0].measured_at, report.nodes[0].measured_at);
    assert!(left.apply(windows.store, report.clone()).is_err());
    left.auto_read = true;
    left.next_read = Some(Instant::now());
    assert!(left
        .complete(&ctx, &mut windows, Err(net::REVOKED))
        .is_err());
    assert!(left.revoked && !left.auto_read && left.next_read.is_none());
    assert!(left
        .complete(&ctx, &mut windows, Ok(Outcome::Updated(report)))
        .is_err());
    assert!(left.report.is_none() && left.work.is_none());
    assert!(windows.store.get::<RemoteQuota>(CODEX_CACHE).is_none());
    assert!(windows.store.get::<Cache>(KEY).is_none());
    assert!(windows.store.secret(READ_KEY).is_none());
    assert!(right.report.is_some() && macos.store.secret(READ_KEY).is_some());
    assert!(macos.store.get::<RemoteQuota>(CODEX_CACHE).is_some());
    right.deactivate(&mut macos);
    assert!(right
        .complete(&ctx, &mut macos, Ok(Outcome::Updated(other)))
        .is_err());
    assert!(right.report.is_none() && macos.store.get::<RemoteQuota>(CODEX_CACHE).is_none());
    assert!(macos.store.secret(READ_KEY).is_some());
}
