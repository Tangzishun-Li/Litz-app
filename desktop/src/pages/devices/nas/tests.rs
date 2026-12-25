use super::super::{
    tests::{context, layout, ui_context},
    Devices,
};
use super::*;
use serde_json::json;

fn fixture() -> serde_json::Value {
    json!({
        "name":"合成 NAS","now":1700000000,"mode":"auto","selected":"west","stale":false,
        "routes":[{"id":"west","name":"合成线路一","online":true,"local":false,"lastSeen":1699999999,"lossPercent":1.5,"rttMs":42},
        {"id":"east","name":"合成线路二","online":false,"local":true,"lastSeen":0,"lossPercent":100.0,"rttMs":0}],
        "snapshot":{"capturedAt":1699999990,"total":4,"partial":true,"containers":[
        {"name":"photos","state":"running","health":"unhealthy","cpu":175.5,"memory":0,"restarts":1,"rx":0,"tx":123456789},
        {"name":"backup","state":"exited"},{"name":"sync","state":"restarting"}]}
    })
}

fn sample() -> Status {
    serde_json::from_value(fixture()).unwrap()
}

#[tokio::test(flavor = "current_thread")]
async fn web_login_status_and_logout_use_only_the_panel_cookie() {
    use super::super::gateway::tests::loopback;
    let (origin, client, server) = loopback([
        (
            concat!(
                "204 No Content\r\nSet-Cookie: __Secure-litz-gateway=",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "; Path=/panel/; Secure; HttpOnly; SameSite=Strict"
            ),
            String::new(),
        ),
        ("200 OK", fixture().to_string()),
        ("204 No Content", String::new()),
    ]);
    let site = api::base(&format!("{origin}/panel/")).unwrap();
    let session = Session::login(client, site, Zeroizing::new("example-code".into()))
        .await
        .unwrap();
    let data = session.status(Mode::Auto).await.unwrap();
    assert_eq!(data.snapshot.unwrap().containers.len(), 3);
    session.logout().await.unwrap();
    let requests = server.join().unwrap();
    assert!(requests[0].0.starts_with("post /panel/api/v1/session "));
    assert!(!requests[0].0.contains("cookie:"));
    assert_eq!(
        serde_json::from_str::<serde_json::Value>(&requests[0].1).unwrap(),
        json!({"code":"example-code"})
    );
    assert!(requests[1]
        .0
        .starts_with("get /panel/api/v1/status?mode=auto "));
    assert!(requests[2].0.starts_with("delete /panel/api/v1/session "));
    for i in [0, 2] {
        assert!(requests[i].0.contains(&format!("origin: {origin}")));
        assert!(requests[i].0.contains("x-litz-request: console"));
    }
    for (headers, body) in &requests[1..] {
        assert!(headers.contains("cookie: __secure-litz-gateway="));
        assert!(body.is_empty());
    }
    assert!(requests.iter().all(|(h, _)| !h.contains("authorization:")));
}

#[test]
fn reading_is_bounded_and_never_silently_switches_manual_routes() {
    let mut s = sample();
    s.check(&Mode::Auto).unwrap();
    assert!(!s.expired(80));
    assert!(s.expired(81));
    let items = &s.snapshot.as_ref().unwrap().containers;
    assert!(Filter::Attention.matches(&items[0]) && Filter::State("running").matches(&items[0]));
    assert!(Filter::Inactive.matches(&items[1]) && !items[1].attention());
    assert!(items[2].attention());
    assert_eq!(items[0].memory, Some(0));
    assert_eq!(items[1].memory, None);
    s.mode = "manual".into();
    let manual = Mode::Manual("east".into());
    assert!(s.check(&manual).is_err());
    s.selected.clear();
    assert!(s.expired(0));
    s.check(&manual).unwrap();
    s.snapshot = None;
    s.check(&manual).unwrap();
    s.routes[1].id = "west".into();
    assert!(s.check(&Mode::Manual("west".into())).is_err());
}

#[test]
fn gateway_fits_small_windows_and_back_releases_private_state() {
    let ctx = ui_context();
    let mut store = Store::memory();
    let mut cx = context(&mut store);
    let mut device = Devices::default();
    device.nas = Some(Panel::new(Some("https://example.org".into())));
    for w in [330., 660., 1008.] {
        layout(&ctx, w, |ui| device.ui(ui, &mut cx));
        let mut d = sample();
        d.snapshot.as_mut().unwrap().containers[1].name = "a".repeat(128);
        layout(&ctx, w, |ui| {
            report::routes(ui, &d, Duration::from_secs(120), &mut Mode::Auto, true);
            report::list(ui, &d, &mut String::new(), &mut Filter::All);
            report::detail(ui, &d, Duration::ZERO, "photos");
        });
    }
    let panel = device.nas.as_mut().unwrap();
    assert!(panel.job.is_none());
    panel.data = Some((sample(), Instant::now()));
    panel.detail = Some("photos".to_string());
    assert!(device.back());
    assert!(device.nas.as_ref().unwrap().detail.is_none());
    assert!(device.back());
    assert!(device.nas.is_none());
    assert!(!cx.store.dirty());
}
