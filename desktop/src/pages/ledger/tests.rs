use super::*;
use chrono::{DateTime, Utc};
use egui::{CentralPanel, Pos2, RawInput, Rect, Vec2};

fn host(store: &mut Store) -> Host<'_> {
    Host {
        store,
        navigate: None,
        notice: None,
        query: "",
    }
}
fn day(s: &str) -> NaiveDate {
    s.parse().unwrap()
}
fn instant(s: &str) -> DateTime<Utc> {
    s.parse().unwrap()
}
fn sample_draft() -> Draft {
    let mut d = Draft::new(Zone::Local);
    d.at = "2026-04-17 09:06".into();
    d.amount = "12.30".into();
    d.category = "餐饮".into();
    d.account = "现金".into();
    d.tag = "日常".into();
    d.note = "仅用于合成测试".into();
    d
}
fn sample_row() -> Row {
    sample_draft().preview(None, "sample".into()).unwrap()
}
fn sample_login() -> Login {
    Login {
        service: "https://ledger.example.invalid".into(),
        token: "bcmcp_synthetic_fixture_only".into(),
        site: String::new(),
    }
}
fn pending() -> Pending {
    Pending {
        key: "unique".into(),
        id: "a".into(),
        owner: "owner-a".into(),
        title: "合成账本".into(),
        zone: "Asia/Shanghai".into(),
        at: instant("2026-04-17T01:06:00Z"),
        amount: 123_000,
        currency: "CNY".into(),
        kind: Kind::Expense,
    }
}

#[test]
fn exact_amounts_filter_bounds_and_rent_evidence() {
    for s in [
        "0",
        "-2",
        "1e2",
        "1.",
        "NaN",
        "1.234",
        "12345678901",
        "1,000",
    ] {
        let mut d = sample_draft();
        d.amount = s.into();
        assert!(d.preview(None, "sample".into()).is_err());
    }
    assert_eq!(money(12345, "CNY"), "¥1.23");
    assert_eq!(money(12350, "CNY"), "¥1.24");
    assert_eq!(money(12345, "JPY"), "JPY 1");
    assert_eq!(money(12345, "KWD"), "KWD 1.235");
    assert!(Filter {
        low: "10".into(),
        high: "9".into(),
        ..Default::default()
    }
    .bounds()
    .is_err());
    let mut r = sample_row();
    r.account = "房租支付".into();
    assert!(r.rent().is_none());
    r.tags = vec!["租金".into()];
    r.note = "房租".into();
    assert_eq!(r.rent().as_deref(), Some("标签 · 租金"));
    r.category = "铺租".into();
    assert_eq!(r.rent().as_deref(), Some("分类 · 铺租"));
    r.kind = Kind::Transfer;
    assert!(r.rent().is_none());
}

#[test]
fn boundaries_are_distinct_during_dst_and_nonexistent_hours_are_rejected() {
    let zone = chrono_tz::America::New_York;
    let z = Zone::Service(zone);
    let w = Window::new(day("2026-11-01"), 1, z).unwrap();
    assert_eq!(w.from, instant("2026-11-01T04:00:00Z"));
    assert_eq!(w.until, instant("2026-12-01T05:00:00Z"));
    assert_eq!(w.report(zone).1, instant("2026-12-01T04:00:00Z"));
    assert!(w.contains(instant("2026-12-01T04:30:00Z")));
    assert!(!w.contains(w.until));
    assert_eq!(z.parse("2026-11-01 01:15"), Err(WHEN));
    assert_eq!(z.parse("2026-03-08 02:15"), Err(WHEN));
    let sh = Zone::Service(chrono_tz::Asia::Shanghai);
    assert_eq!(
        period(sh, instant("2026-04-09T15:59:59Z"), 10),
        day("2026-03-01")
    );
    assert_eq!(
        period(sh, instant("2026-04-09T16:00:00Z"), 10),
        day("2026-04-01")
    );
}

#[test]
fn local_report_and_budget_exclusions_are_independent() {
    let mut book = LocalBook {
        budget: Some(100_000),
        ..Default::default()
    };
    let mut row = sample_row();
    row.no_stats = true;
    book.save(row.clone(), false).unwrap();
    assert!(book.save(row.clone(), false).is_err());
    row.id = "expense".into();
    row.no_budget = true;
    row.no_stats = false;
    row.amount = 33_000;
    book.save(row.clone(), false).unwrap();
    row.id = "income".into();
    row.kind = Kind::Income;
    row.amount = 200_000;
    book.save(row, false).unwrap();
    let w = Window::new(day("2026-04-01"), 1, Zone::Local).unwrap();
    let r = book.report(w);
    assert_eq!(
        (r.income, r.expense, r.balance, r.count),
        (200_000, 33_000, 167_000, 2)
    );
    let profile = book.profile(w);
    assert_eq!(profile.budgets[0].spent, 123_000);
    assert_eq!(profile.balances[0].amount, 44_000);
    let f = Filter {
        kind: Some(Kind::Expense),
        low: "12.30".into(),
        high: "12.30".into(),
        tag: "日常".into(),
        account: "现金".into(),
        text: "合成".into(),
        ..Default::default()
    };
    assert_eq!(book.find(w, &f).unwrap().total, 1);
}

#[test]
fn no_account_create_edit_delete_survives_reopen_without_publication() {
    let mut store = Store::memory();
    let mut ledger = Ledger::default();
    let ctx = egui::Context::default();
    ledger.tick(&ctx, &mut host(&mut store));
    ledger.act(&ctx, &mut store, Action::New).unwrap();
    ledger.form.draft = Some(sample_draft());
    ledger.act(&ctx, &mut store, Action::Preview).unwrap();
    assert!(ledger.local.rows.is_empty());
    assert!(ledger.back());
    assert_eq!(ledger.sheet, Sheet::Edit);
    ledger.act(&ctx, &mut store, Action::Preview).unwrap();
    ledger.act(&ctx, &mut store, Action::Confirm).unwrap();
    assert!(ledger.act(&ctx, &mut store, Action::Confirm).is_err());
    assert_eq!(ledger.local.rows.len(), 1);
    ledger
        .act(&ctx, &mut store, Action::Tab(Tab::Flow))
        .unwrap();
    ledger.act(&ctx, &mut store, Action::Detail(0)).unwrap();
    ledger.act(&ctx, &mut store, Action::Edit).unwrap();
    ledger.form.draft.as_mut().unwrap().amount = "8.80".into();
    ledger.act(&ctx, &mut store, Action::Preview).unwrap();
    ledger.act(&ctx, &mut store, Action::Confirm).unwrap();
    ledger.deactivate(&mut host(&mut store));
    assert!(ledger.loaded.is_none() && ledger.local.rows.is_empty() && ledger.form.draft.is_none());
    ledger.tick(&ctx, &mut host(&mut store));
    assert_eq!(ledger.local.rows.len(), 1);
    assert_eq!(ledger.local.rows[0].amount, 88_000);
    assert!(store.pending().is_empty() && store.snapshot("ledger").is_empty());
    assert_eq!(store.get_summary("ledger").unwrap().1, "查看收支或记一笔");
    ledger.form.month = "2026-04".into();
    ledger.act(&ctx, &mut store, Action::Jump).unwrap();
    for a in [
        Action::Tab(Tab::Flow),
        Action::Detail(0),
        Action::Remove,
        Action::Delete,
    ] {
        ledger.act(&ctx, &mut store, a).unwrap();
    }
    assert!(vault::load(&store).unwrap().rows.is_empty());
}

#[test]
fn uncertain_transaction_survives_deactivation_and_blocks_reconnect() {
    let mut store = Store::memory();
    let saved = Saved {
        login: sample_login(),
        pending: Some(pending()),
    };
    vault::change(&mut store, Some(&saved)).unwrap();
    let raw = store.secret("ledger.connection.v1").unwrap();
    assert!(!raw.contains("备注") && !raw.contains("note"));
    assert!(vault::change(&mut store, None).is_err());
    assert!(vault::resolve(&mut store, "wrong").is_err());
    let mut ledger = Ledger::default();
    let ctx = egui::Context::default();
    ledger.tick(&ctx, &mut host(&mut store));
    assert!(ledger.act(&ctx, &mut store, Action::Login).is_err());
    assert!(ledger.act(&ctx, &mut store, Action::Cloud).is_err());
    assert!(ledger.worker.is_none()); // memory profile forbids any real request
    ledger.deactivate(&mut host(&mut store));
    assert!(ledger.saved.is_none());
    ledger.tick(&ctx, &mut host(&mut store));
    assert_eq!(ledger.pending().unwrap().key, "unique");
    ledger.act(&ctx, &mut store, Action::Pending).unwrap();
    assert!(ledger.act(&ctx, &mut store, Action::Acknowledge).is_err());
    ledger.form.checked = true;
    ledger.act(&ctx, &mut store, Action::Acknowledge).unwrap();
    assert!(vault::connection(&store)
        .unwrap()
        .unwrap()
        .pending
        .is_none());
    assert!(store.snapshot("ledger").is_empty());
}

#[test]
fn private_pages_split_only_at_utf8_boundaries_and_corruption_cannot_overwrite() {
    let mut store = Store::memory();
    let mut row = sample_row();
    row.note = "测试".repeat(150);
    let mut book = LocalBook::default();
    for n in 0..1100 {
        row.id = n.to_string();
        book.rows.push(row.clone());
    }
    vault::save(&mut store, &book).unwrap();
    assert_eq!(vault::load(&store).unwrap().rows.len(), 1100);
    assert!(store.secret("ledger.local.v1.1").is_some());
    store.set_secret("ledger.local.v1.1", None).unwrap();
    let mut ledger = Ledger::default();
    let ctx = egui::Context::default();
    ledger.tick(&ctx, &mut host(&mut store));
    assert!(ledger.locked);
    assert!(ledger.act(&ctx, &mut store, Action::New).is_err());
    assert!(store.secret("ledger.local.v1.0").is_some());
}

fn paint(ledger: &mut Ledger, store: &mut Store, width: f32, query: &str) {
    let ctx = egui::Context::default();
    let raw = RawInput {
        screen_rect: Some(Rect::from_min_size(Pos2::ZERO, Vec2::new(width, 860.))),
        ..Default::default()
    };
    let result = ctx.run(raw, |ctx| {
        CentralPanel::default().show(ctx, |ui| {
            let mut cx = Host {
                store,
                navigate: None,
                notice: None,
                query,
            };
            ledger.ui(ui, &mut cx);
            assert!(
                ui.min_rect().max.x <= width + 1.0,
                "{:?} / {:?} at {width} overflow {:?}",
                ledger.sheet,
                ledger.desk.panel,
                ui.min_rect()
            );
        });
    });
    assert!(!ctx
        .tessellate(result.shapes, result.pixels_per_point)
        .is_empty());
}
#[test]
fn synthetic_pages_fit_narrow_and_wide_panels() {
    for width in [320., 720., 1240.] {
        let ctx = egui::Context::default();
        let mut ledger = Ledger::default();
        let mut store = Store::memory();
        paint(&mut ledger, &mut store, width, "");
        ledger.act(&ctx, &mut store, Action::New).unwrap();
        ledger.form.draft = Some(sample_draft());
        paint(&mut ledger, &mut store, width, "");
        ledger.act(&ctx, &mut store, Action::Preview).unwrap();
        paint(&mut ledger, &mut store, width, "");
        ledger.act(&ctx, &mut store, Action::Confirm).unwrap();
        paint(&mut ledger, &mut store, width, "");
        ledger
            .act(&ctx, &mut store, Action::Tab(Tab::Flow))
            .unwrap();
        paint(&mut ledger, &mut store, width, "合成");
        ledger.act(&ctx, &mut store, Action::Filter).unwrap();
        paint(&mut ledger, &mut store, width, "");
        ledger.back();
        ledger
            .act(&ctx, &mut store, Action::Tab(Tab::Profile))
            .unwrap();
        paint(&mut ledger, &mut store, width, "");
        ledger.act(&ctx, &mut store, Action::Login).unwrap();
        paint(&mut ledger, &mut store, width, "");
    }
}
