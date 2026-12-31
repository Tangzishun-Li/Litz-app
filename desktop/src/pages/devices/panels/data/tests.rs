use super::*;
use crate::pages::devices::{
    gateway::Access,
    panels::{matches_panel, view, Panel},
    tests::{layout, ui_context},
    Devices, Insights, Store, View,
};
use serde_json::{json, Value};

const GATEWAY: &str = "https://panel.example.invalid";
const ORIGIN: &str = "http://100.64.0.1:8092";

fn read_key() -> Credentials {
    Credentials::Read {
        origin: GATEWAY.into(),
        token: "r".repeat(43),
    }
}

fn directory(origin: &str) -> Result<Tailnet> {
    Tailnet::parse(Directory {
        version: 1,
        origin: origin.into(),
    })
}

#[test]
fn fixed_panel_requests_never_carry_the_bearer_to_the_nas() {
    for (kind, path) in [(Kind::Fleet, "fleet"), (Kind::Logan, "logan")] {
        let request = gateway_request(&read_key(), kind).unwrap().build().unwrap();
        assert_eq!(request.method().as_str(), "GET");
        assert_eq!(
            request.url().as_str(),
            format!("{GATEWAY}/pulse-edge/gateway/panels/{path}")
        );
        assert!(request.headers().contains_key(header::AUTHORIZATION));
        let collector = Credentials::Agent {
            origin: GATEWAY.into(),
            token: "a".repeat(64),
        };
        assert!(gateway_request(&collector, kind).is_err());
        let wrong = Credentials::Read {
            origin: format!("{GATEWAY}/other"),
            token: "r".repeat(43),
        };
        assert!(gateway_request(&wrong, kind).is_err());
    }
    let site = directory(ORIGIN).unwrap();
    assert_eq!(site.root(), format!("{ORIGIN}/"));
    let direct = site.summary().unwrap().build().unwrap();
    assert_eq!(direct.method().as_str(), "GET");
    assert_eq!(direct.url().as_str(), format!("{ORIGIN}/api/nas?period=1h"));
    for key in [
        header::AUTHORIZATION,
        header::COOKIE,
        header::PROXY_AUTHORIZATION,
    ] {
        assert!(!direct.headers().contains_key(key));
    }
}

#[test]
fn reject_noncanonical_logan_destinations_and_extra_gateway_data() {
    assert!(directory("http://100.127.255.255:8092").is_ok());
    for value in [
        "http://100.63.255.255:8092",
        "http://100.128.0.0:8092",
        "http://127.0.0.1:8092",
        "http://100.064.0.1:8092",
        "http://100.64.0.1:8093",
        "https://100.64.0.1:8092",
        "http://guest@100.64.0.1:8092",
        "http://100.64.0.1:8092/",
        "http://100.64.0.1:8092?q",
        "http://100.64.0.1:8092#x",
        "http://panel.example.invalid:8092",
    ] {
        assert!(directory(value).is_err());
    }
    assert!(Tailnet::parse(Directory {
        version: 2,
        origin: ORIGIN.into()
    })
    .is_err());
    assert!(serde_json::from_value::<Directory>(
        json!({"version":1,"origin":ORIGIN,"url":"/other"})
    )
    .is_err());
}

#[test]
fn authorization_is_bound_to_one_scoped_desktop_identity() {
    let mut store = Store::memory();
    let mut d = Devices::default();
    let key = read_key();
    d.insights.restore(&store, Some(&key));
    assert_eq!(d.insights.panel_grants(&key, Kind::Fleet.grants()), None);
    for (device, grants, fleet, logan) in [
        ("legacy", vec!["monitor", "ops", "nas"], false, false),
        ("0123456789abcdef", vec!["monitor"], false, false),
        ("0123456789abcdef", vec!["ops"], false, false),
        ("0123456789abcdef", vec!["monitor", "ops"], true, false),
        ("0123456789abcdef", vec!["nas"], false, true),
    ] {
        Insights::stage_access(
            &mut store,
            &key,
            Some(Access {
                device: device.into(),
                grants: grants.into_iter().map(String::from).collect(),
            }),
        )
        .unwrap();
        d.insights.restore(&store, Some(&key));
        assert_eq!(
            d.insights.panel_grants(&key, Kind::Fleet.grants()),
            Some(fleet)
        );
        assert_eq!(
            d.insights.panel_grants(&key, Kind::Logan.grants()),
            Some(logan)
        );
    }
    let other = Credentials::Read {
        origin: GATEWAY.into(),
        token: "x".repeat(43),
    };
    assert_eq!(
        d.insights.panel_grants(&other, Kind::Logan.grants()),
        Some(false)
    );
    d.online = Some(Panel::new(Kind::Logan));
    assert!(d.back());
    assert!(d.online.is_none());
    d.online = Some(Panel::new(Kind::Fleet));
    d.leave_gateway();
    assert!(d.online.is_none());
}

fn fleet_fixture() -> Value {
    json!({"version":1,"at":1700000000,"servers":[
        {"id":1,"name":"演示主机","online":true,"os":"Example OS","lastSeen":1699999999,
        "cpu":2.5,"memoryUsed":2,"memoryTotal":4,"diskUsed":3,"diskTotal":4,"uptime":32,"sent":12.25,"received":null},
        {"id":2,"name":"离线主机","online":false,"os":null,"lastSeen":null,"cpu":null,"memoryUsed":null,
        "memoryTotal":null,"diskUsed":null,"diskTotal":null,"uptime":null,"sent":null,"received":null}
    ]})
}

#[test]
fn nullable_samples_are_required_and_never_coerced_to_zero() {
    let data: Fleet = serde_json::from_value(fleet_fixture()).unwrap();
    data.check().unwrap();
    assert_eq!(data.servers.len(), 2);
    assert_eq!(data.servers[0].sent, Some(12.25));
    assert!(!data.servers[1].online);
    assert_eq!(data.servers[1].cpu, None);
    let mut missing = fleet_fixture();
    missing["servers"][1].as_object_mut().unwrap().remove("cpu");
    assert!(serde_json::from_value::<Fleet>(missing).is_err());
    for (field, value) in [
        ("id", json!(2)),
        ("name", json!("😀".repeat(41))),
        ("lastSeen", json!(1699999800)),
        ("cpu", json!(101)),
        ("memoryUsed", json!(9)),
        ("sent", json!(-0.1)),
    ] {
        let mut bad = fleet_fixture();
        bad["servers"][0][field] = value;
        assert!(serde_json::from_value::<Fleet>(bad)
            .unwrap()
            .check()
            .is_err());
    }
}

#[test]
fn stale_fleet_samples_do_not_gain_a_new_lifetime_on_refresh() {
    let mut data: Fleet = serde_json::from_value(fleet_fixture()).unwrap();
    data.servers[0].last_seen = Some(data.at - 40);
    data.fetched_at = data.at + 80;
    assert_eq!(
        data.sample_age(&data.servers[0], data.fetched_at),
        Some(120)
    );
    assert_eq!(data.sample_age(&data.servers[0], data.fetched_at + 1), None);
    data.fetched_at = data.at + 100;
    assert_eq!(data.sample_age(&data.servers[0], data.fetched_at), None);
    data.fetched_at = data.at - 31;
    assert_eq!(data.sample_age(&data.servers[0], data.fetched_at), None);
    data.servers[0].last_seen = Some(data.at + 10);
    data.fetched_at = data.at + 121;
    assert_eq!(data.sample_age(&data.servers[0], data.fetched_at), None);
}

#[test]
fn tools_shortcut_preserves_the_inspection_settings_page() {
    let ctx = ui_context();
    let mut devices = Devices::default();
    devices.insights.go(View::Settings);
    let _ = ctx.run(egui::RawInput::default(), |ctx| {
        egui::CentralPanel::default().show(ctx, |ui| {
            assert!(devices.panel_links(ui, "1s-ui", true));
        });
    });
    assert!(devices.back());
    assert_eq!(devices.insights.view, View::Settings);
}

#[test]
fn synthetic_panels_fit_light_and_dark_narrow_and_wide_views() {
    assert!(matches_panel("1s-ui") && matches_panel("logan"));
    let nas:Nas=serde_json::from_value(json!({
        "now":1700000000,"at":1699999998,"reading":[1699999998,25,33,46,null,123.5,98],
        "ram":{"usada":1,"total":3},"uptime":121,"disks":[{"ponto":"/vol1","presente":true,"usado":5,"total":8,"ro":false}],
        "docker":{"at":1699999987,"partial":false,"items":[{"state":"running","hot":false}]}
    })).unwrap();
    nas.check().unwrap();
    assert_eq!(
        nas.reading,
        [Some(25.), Some(33.), Some(46.), Some(123.5), Some(98.)]
    );
    let mut fleet: Fleet = serde_json::from_value(fleet_fixture()).unwrap();
    fleet.at = fleet.fetched_at;
    fleet.servers[0].last_seen = Some(fleet.at - 1);
    for sample in [
        Snapshot::Fleet(fleet),
        Snapshot::Logan(directory(ORIGIN).unwrap(), Box::new(nas)),
    ] {
        for theme in [egui::Visuals::light(), egui::Visuals::dark()] {
            let ctx = ui_context();
            ctx.set_visuals(theme);
            for width in [330., 780., 1160.] {
                layout(&ctx, width, |ui| view::draw(ui, &sample, "", false));
            }
        }
    }
}
