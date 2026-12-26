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

fn put_single_page(store: &mut Store, raw: &str) {
    store.set_secret("ledger.local.v1.0", Some(raw)).unwrap();
    store.set_secret("ledger.local.v1", Some("1")).unwrap();
}

fn old_row(
    id: &str,
    amount: i64,
    category: &str,
    account: &str,
    tags: &[String],
) -> serde_json::Value {
    serde_json::json!({
        "id": id,
        "kind": "expense",
        "amount": amount,
        "currency": "CNY",
        "native": amount,
        "at": "2026-04-17T01:06:00Z",
        "category": category,
        "account": account,
        "note": "旧版合成备注",
        "tags": tags,
        "no_stats": false,
        "no_budget": false
    })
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
fn restored_schedules_reuse_existing_dates_and_isolate_a_conflict() {
    let plan = local::Plan {
        id: "club-dues".into(),
        template: sample_row(),
        cycle: 2,
        interval: 1,
        anchor: day("2026-01-31"),
        until: None,
        clock: "09:06".into(),
        index: 0,
        enabled: true,
    };
    let mut book = LocalBook {
        plans: vec![plan.clone()],
        ..Default::default()
    };
    book.adopt_labels().unwrap();
    let jan = plan.occurrence().unwrap();
    assert_eq!(book.due(jan, 366).unwrap().posted, 1);
    assert_eq!(book.rows[0].id, "auto-club-dues-2026-01-31");
    assert_eq!(book.plans[0].next(), Some(day("2026-02-28")));
    // Simulate a legacy desktop posting and an imported cursor reset.
    book.rows[0].id = "plan-club-dues-7".into();
    book.plans[0].index = 0;
    assert_eq!(book.due(jan, 366).unwrap().matched, 1);
    assert_eq!(book.rows.len(), 1);
    let feb = book.plans[0].occurrence().unwrap();
    assert_eq!(book.due(feb, 366).unwrap().posted, 1);
    assert_eq!(book.plans[0].next(), Some(day("2026-03-31")));

    // Keep a user-edited bill, keep its date for review, and continue other plans.
    book.rows[0].note = "已手工更正".into();
    book.plans[0].index = 1;
    book.plans.push(local::Plan {
        id: "separate".into(),
        index: 1,
        ..plan
    });
    let posted = book.due(feb, 366).unwrap();
    assert_eq!((posted.posted, posted.paused), (1, 1));
    assert_eq!(book.rows.len(), 3);
    assert!(book.rows.iter().any(|r| r.note == "已手工更正"));
    assert!(book.plan_conflicts.contains("club-dues"));
    assert!(!book.plans[0].enabled);
    assert!(book.plans[1].enabled);
    assert_eq!(book.due(feb, 366).unwrap().posted, 0);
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

#[test]
fn legacy_v1_actual_json_tab_labels_upgrade_without_early_overwrite() {
    let mut store = Store::memory();
    let legacy = r#"{"rows":[{"id":"old-tab","kind":"expense","amount":12300,"currency":"CNY","native":12300,"at":"2026-04-17T01:06:00Z","category":"餐饮\t午餐","account":"现金\t钱包","note":"旧版合成备注","tags":["日常\t标签"],"no_stats":false,"no_budget":false}],"first":17,"budget":500000}"#;
    put_single_page(&mut store, legacy);
    let before_index = store.secret("ledger.local.v1");
    let before_page = store.secret("ledger.local.v1.0");
    let (book, shelf) = vault::load_library(&store).unwrap();
    assert_eq!(store.secret("ledger.local.v1"), before_index);
    assert_eq!(store.secret("ledger.local.v1.0"), before_page);
    assert_eq!((book.first, book.budget), (17, Some(500_000)));
    assert_eq!(book.rows.len(), 1);
    let row = &book.rows[0];
    assert_eq!(row.id, "old-tab");
    assert_eq!(row.amount, 12300);
    assert_eq!(row.category, "餐饮\u{2409}午餐");
    assert_eq!(row.account, "现金\u{2409}钱包");
    assert_eq!(row.tags, vec!["日常\u{2409}标签".to_owned()]);
    assert_eq!(row.note, "旧版合成备注");
    assert!(book.validate().is_ok());
    let category = book.category(Kind::Expense, "餐饮\u{2409}午餐").unwrap();
    assert_eq!(category.name, "餐饮\u{2409}午餐");
    assert!(super::local::valid_name(&category.name));
    let account = book.account("现金\u{2409}钱包").unwrap();
    assert_eq!(account.name, "现金\u{2409}钱包");
    assert!(super::local::valid_name(&account.name));
    assert!(book
        .tags
        .iter()
        .any(|tag| tag.name.as_str() == "日常\u{2409}标签"));
    assert!(book.validate().is_ok());

    vault::save_library(&mut store, &book, &shelf).unwrap();
    assert_eq!(store.secret("ledger.local.v1").as_deref(), Some("1"));
    let saved = store.secret("ledger.local.v1.0").unwrap();
    let parsed: serde_json::Value = serde_json::from_str(&saved).unwrap();
    assert_eq!(parsed["schema"].as_u64(), Some(2));
    assert_eq!(book.cards, vec![0, 1, 2, 3, 4, 5, 6]);
    assert_eq!(book.summary_style, 0);
    assert!(parsed.get("rows").is_none());
    assert_eq!(
        parsed["active"]["rows"][0]["category"].as_str(),
        Some("餐饮\u{2409}午餐")
    );
    assert_eq!(parsed["active"]["rows"][0]["amount"].as_i64(), Some(12300));
    assert_eq!(parsed["active"]["first"].as_u64(), Some(17));
    assert!(parsed["active"].get("legacy_expense_categories").is_none());
    assert!(parsed["active"].get("legacy_accounts").is_none());
    assert!(parsed["library"]["others"].is_array());

    let (again, shelf2) = vault::load_library(&store).unwrap();
    assert_eq!(again.rows.len(), 1);
    assert_eq!(again.rows[0].category, "餐饮\u{2409}午餐");
    assert_eq!(again.rows[0].account, "现金\u{2409}钱包");
    assert_eq!(again.rows[0].amount, 12300);
    assert_eq!(again.rows[0].note, "旧版合成备注");
    assert_eq!(
        again
            .category(Kind::Expense, "餐饮\u{2409}午餐")
            .unwrap()
            .name,
        "餐饮\u{2409}午餐"
    );
    assert_eq!(
        again.account("现金\u{2409}钱包").unwrap().name,
        "现金\u{2409}钱包"
    );
    assert!(shelf2.validate(&again).is_ok());
    assert!(again.validate().is_ok());
}

#[test]
fn legacy_v1_normalization_conflicts_length_and_non_ascii_roundtrip() {
    let long_tab = format!("{}\t{}", "餐".repeat(29), "饮".repeat(30));
    let long_literal = format!("{}\u{2409}{}", "餐".repeat(29), "饮".repeat(30));
    let account = "现金\t钱包".to_owned();
    let account_literal = "现金\u{2409}钱包".to_owned();
    let rows = serde_json::json!([
        old_row(
            "old-tab",
            12300,
            "餐饮\t午餐",
            &account,
            &["日常\t标签".to_owned()]
        ),
        old_row(
            "old-literal",
            4560,
            "餐饮\u{2409}午餐",
            &account_literal,
            &["日常\u{2409}标签".to_owned()]
        ),
        old_row(
            "old-long-tab",
            7890,
            &long_tab,
            "钱包\t测试",
            &["标签\t名称".to_owned()]
        ),
        old_row(
            "old-long-literal",
            1110,
            &long_literal,
            "钱包\t测试",
            &["标签\u{2409}名称".to_owned()]
        )
    ]);
    let legacy = serde_json::json!({
        "rows": rows,
        "first": 1,
        "budget": null
    })
    .to_string();
    let mut store = Store::memory();
    put_single_page(&mut store, &legacy);
    let (book, shelf) = vault::load_library(&store).unwrap();
    let tab_category = "餐饮\u{2409}午餐~2".to_owned();
    let literal_category = "餐饮\u{2409}午餐".to_owned();
    let long_tab_name = format!("{long_literal}~2");
    let tab_account = "现金\u{2409}钱包~2".to_owned();
    let literal_account = "现金\u{2409}钱包".to_owned();
    let common_account = "钱包\u{2409}测试".to_owned();
    assert!(book.validate().is_ok());
    assert_eq!(book.rows.len(), 4);
    assert_eq!(book.rows[0].category, tab_category);
    assert_eq!(book.rows[0].account, tab_account);
    assert_eq!(book.rows[0].tags, vec!["日常\u{2409}标签~2".to_owned()]);
    assert_eq!(book.rows[1].category, literal_category);
    assert_eq!(book.rows[1].account, literal_account);
    assert_eq!(book.rows[1].tags, vec!["日常\u{2409}标签".to_owned()]);
    assert_eq!(book.rows[2].category, long_tab_name);
    assert_eq!(book.rows[2].account, common_account);
    assert_eq!(book.rows[2].tags, vec!["标签\u{2409}名称~2".to_owned()]);
    assert_eq!(book.rows[3].category, long_literal);
    assert_eq!(book.rows[3].account, common_account);
    assert_eq!(book.rows[3].tags, vec!["标签\u{2409}名称".to_owned()]);
    assert_eq!(book.rows[0].amount, 12300);
    assert_eq!(book.rows[1].amount, 4560);

    let first = book.category(Kind::Expense, &tab_category).unwrap();
    let second = book.category(Kind::Expense, &literal_category).unwrap();
    assert_ne!(first.name, second.name);
    assert!(super::local::valid_name(&first.name));
    assert!(super::local::valid_name(&second.name));
    assert_eq!(second.name, "餐饮\u{2409}午餐");
    let long_first = book.category(Kind::Expense, &long_tab_name).unwrap();
    let long_second = book.category(Kind::Expense, &long_literal).unwrap();
    assert_ne!(long_first.name, long_second.name);
    assert!(super::local::valid_name(&long_first.name));
    assert!(super::local::valid_name(&long_second.name));
    assert!(long_first.name.chars().count() <= 64);
    assert_eq!(long_second.name, long_literal);
    assert_ne!(
        book.account(&tab_account).unwrap().name,
        book.account(&literal_account).unwrap().name
    );
    assert!(book
        .account(&tab_account)
        .is_some_and(|a| super::local::valid_name(&a.name)));
    assert!(book
        .account(&literal_account)
        .is_some_and(|a| super::local::valid_name(&a.name)));
    let tags: Vec<_> = book.tags.iter().map(|tag| tag.name.clone()).collect();
    assert!(tags.iter().any(|tag| tag.as_str() == "日常\u{2409}标签"));
    assert!(tags.iter().any(|tag| tag.as_str() == "日常\u{2409}标签~2"));
    assert!(tags.iter().all(|tag| super::local::valid_name(tag)));

    let w = Window::new(day("2026-04-01"), 1, Zone::Local).unwrap();
    let account_name = book.account(&tab_account).unwrap().name.clone();
    let found = book
        .find(
            w,
            &Filter {
                kind: Some(Kind::Expense),
                category: first.name.clone(),
                account: account_name.clone(),
                ..Default::default()
            },
        )
        .unwrap();
    assert_eq!(found.total, 1);
    assert_eq!(found.rows[0].id, "old-tab");
    // Each expense debits only the account that originally owned it.
    let balances = book.balances(None);
    let balance = |name: &str| balances.iter().find(|b| b.label == name).unwrap().amount;
    assert_eq!(balance(&account_name), -12_300);
    assert_eq!(balance(&literal_account), -4_560);
    assert_eq!(balance(&common_account), -(7_890 + 1_110));

    vault::save_library(&mut store, &book, &shelf).unwrap();
    let (again, shelf2) = vault::load_library(&store).unwrap();
    assert!(shelf2.validate(&again).is_ok());
    assert_eq!(again.rows[2].category, long_tab_name);
    assert_ne!(
        again.category(Kind::Expense, &long_tab_name).unwrap().name,
        again.category(Kind::Expense, &long_literal).unwrap().name
    );
    assert_eq!(
        again
            .category(Kind::Expense, &literal_category)
            .unwrap()
            .name,
        "餐饮\u{2409}午餐"
    );
    assert_ne!(
        again.category(Kind::Expense, &tab_category).unwrap().name,
        literal_category
    );
    assert!(again.account(&tab_account).is_some());
    assert!(again.account(&literal_account).is_some());
    assert_ne!(
        again.account(&tab_account).unwrap().name,
        again.account(&literal_account).unwrap().name
    );
}

#[test]
fn existing_v2_preserves_card_order_until_extended_data_needs_v3() {
    let mut store = Store::memory();
    let mut fresh = LocalBook::default();
    fresh.cards = vec![4, 2, 0];
    fresh.summary_style = 0;
    fresh.plans.push(local::Plan {
        id: "synthetic-repeating".into(),
        template: sample_row(),
        cycle: 2,
        interval: 1,
        anchor: day("2026-01-31"),
        until: None,
        clock: "09:06".into(),
        index: 1,
        enabled: true,
    });
    fresh.adopt_labels().unwrap();
    let mut raw = serde_json::json!({
        "schema": 2, "active": fresh, "library": {"others": [], "pinned": ""}
    });
    let active = raw["active"].as_object_mut().unwrap();
    active.remove("summary_style");
    active["plans"][0]
        .as_object_mut()
        .unwrap()
        .remove("interval");
    put_single_page(&mut store, &raw.to_string());
    let mut book = vault::load(&store).unwrap();
    assert_eq!(book.cards, vec![4, 2, 0]);
    assert_eq!(book.plans[0].interval, 1);
    assert_eq!(book.plans[0].next(), Some(day("2026-02-28")));
    vault::save(&mut store, &book).unwrap();
    let saved = || store.secret("ledger.local.v1.0").unwrap();
    let compatible: serde_json::Value = serde_json::from_str(&saved()).unwrap();
    assert_eq!(compatible["schema"], 2);
    let plain = vault::backup_bytes(&book).unwrap();
    assert!(serde_json::from_slice::<LocalBook>(&plain).is_ok());
    assert!(!vault::restore_backup(&plain).unwrap().plans[0].enabled);

    book.plans[0].interval = 2;
    vault::save(&mut store, &book).unwrap();
    let page = store.secret("ledger.local.v1.0").unwrap();
    let extended: serde_json::Value = serde_json::from_str(&page).unwrap();
    assert_eq!(extended["schema"], 3);
    let loaded = vault::load(&store).unwrap();
    assert_eq!(loaded.plans[0].next(), Some(day("2026-03-31")));
    assert_eq!(loaded.cards, vec![4, 2, 0]);
    let backup = vault::backup_bytes(&loaded).unwrap();
    assert!(serde_json::from_slice::<LocalBook>(&backup).is_err());
    let restored = vault::restore_backup(&backup).unwrap();
    assert_eq!(restored.plans[0].interval, 2);
    assert!(!restored.plans[0].enabled);
    assert!(loaded.plans[0].enabled);
    assert!(vault::restore_backup(&backup[..backup.len() / 2]).is_err());
    let mut invalid = extended;
    invalid["schema"] = serde_json::json!(4);
    assert!(vault::restore_backup(&serde_json::to_vec(&invalid).unwrap()).is_err());
    assert_eq!(store.secret("ledger.local.v1.0"), Some(page));
}

#[test]
fn new_cards_and_extended_sibling_protect_the_whole_library() {
    let mut store = Store::memory();
    let fresh = LocalBook::default();
    assert!(fresh.cards.iter().any(|i| *i >= 7));
    let backup = vault::backup_bytes(&fresh).unwrap();
    assert!(serde_json::from_slice::<LocalBook>(&backup).is_err());
    assert_eq!(vault::restore_backup(&backup).unwrap().cards, fresh.cards);
    let old = LocalBook {
        id: "old".into(),
        name: "旧合成账本".into(),
        summary_style: 0,
        cards: vec![2, 0],
        ..Default::default()
    };
    let library = local::Library {
        others: vec![fresh],
        pinned: String::new(),
    };
    vault::save_library(&mut store, &old, &library).unwrap();
    let page = store.secret("ledger.local.v1.0").unwrap();
    let parsed: serde_json::Value = serde_json::from_str(&page).unwrap();
    assert_eq!(parsed["schema"], 3);
    assert!(vault::restore_backup(page.as_bytes()).is_err());
    let (active, others) = vault::load_library(&store).unwrap();
    assert_eq!(active.cards, vec![2, 0]);
    assert_eq!(others.others.len(), 1);
    assert_eq!(others.others[0].cards, library.others[0].cards);
}

#[test]
fn invalid_new_labels_stay_rejected_after_migration() {
    let mut fresh = LocalBook::default();
    let mut row = sample_row();
    row.id = "bad-new".into();
    row.category = "非法\t分类".into();
    assert!(fresh.save(row, false).is_err());
    assert!(fresh.rows.is_empty());

    let mut store = Store::memory();
    fresh.save(sample_row(), false).unwrap();
    vault::save(&mut store, &fresh).unwrap();
    assert!(vault::load_library(&store).is_ok());
    let mut data: serde_json::Value =
        serde_json::from_str(&store.secret("ledger.local.v1.0").unwrap()).unwrap();
    data["active"]["rows"][0]["category"] = serde_json::json!("非法\t分类");
    put_single_page(&mut store, &data.to_string());
    assert!(vault::load_library(&store).is_err());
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
        for panel in [
            Panel::Calendar,
            Panel::Stats,
            Panel::Budget,
            Panel::Plans,
            Panel::Books,
            Panel::Categories,
            Panel::Tags,
            Panel::Layout,
        ] {
            ledger
                .command(&ctx, &mut store, Command::Open(panel))
                .unwrap();
            paint(&mut ledger, &mut store, width, "");
        }
        ledger.act(&ctx, &mut store, Action::Login).unwrap();
        paint(&mut ledger, &mut store, width, "");
    }
}
