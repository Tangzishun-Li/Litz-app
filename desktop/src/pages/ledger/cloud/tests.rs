use super::*;
use serde_json::Value as V;
use std::{
    collections::VecDeque,
    sync::{Arc, Mutex},
};

const CTX: &str = "get_bookkeeping_context";
const MONTHLY: &str = "get_analytics_summary";
const TX: &str = "list_transactions";
const CREATE: &str = "create_transaction";

fn sample() -> V {
    json!({"time_zone":"Asia/Shanghai","pat_scopes":["mcp:read","mcp:write"],"role":"owner","currency":"CNY","selected_ledger_id":"a",
        "ledgers":[{"id":"a","name":"合成账本","owner_user_id":"owner-a","shared":false,"month_start_day":10,"currency":"CNY"}],
        "dictionary":{"owner_user_id":"owner-a","categories":[{"sync_id":"food","name":"餐饮","kind":"expense"}],
            "accounts":[{"sync_id":"cash","name":"现金","currency":"CNY"},{"sync_id":"other","name":"其他币种","currency":"USD"}],
            "tags":[{"sync_id":"rent","name":"租房"}]}})
}
fn context() -> Context {
    data::context(&sample(), "a").unwrap()
}
fn write() -> Box<Write> {
    let expected = context();
    let mut draft = Draft::new(Zone::Service(expected.zone));
    draft.at = "2026-04-17 09:06".into();
    draft.category = "food".into();
    draft.note = "合成备注".into();
    draft.tag = "rent".into();
    draft.account = "cash".into();
    draft.amount = "12.30".into();
    Box::new(Write {
        expected,
        draft,
        key: "sample-unique".into(),
    })
}
fn receipt() -> V {
    json!({"ledger_id":"a","operation_id":"op","status":"created","sync_id":"item","sync_ids":["item"],
        "created_count":1,"tx_type":"expense","amount":12.30,"happened_at":"2026-04-17T01:06:00Z"})
}
fn transaction(id: &str, cursor: Option<&str>) -> V {
    json!({"ledger_id":"a","currency":"CNY","total":2,"has_more":cursor.is_some(),"next_cursor":cursor,
        "revision":6,"items":[{"ledger_id":"a","sync_id":id,"tx_type":"expense","category_name":"餐饮","tag_ids":["rent"],
        "amount":12.30,"currency_code":"CNY","happened_at":"2026-04-17T01:06:00Z"}]})
}

struct Fake {
    script: VecDeque<(&'static str, V)>,
    calls: Arc<Mutex<Vec<V>>>,
}
impl Wire for Fake {
    async fn send(&mut self, frame: V, version: Option<&str>) -> Result<V> {
        assert_eq!(frame["jsonrpc"], "2.0");
        let result = match frame["method"].as_str().unwrap() {
            "initialize" => {
                assert_eq!(version, None);
                json!({"protocolVersion":"2025-06-18","capabilities":{"tools":{}}})
            }
            "notifications/initialized" => {
                assert!(frame.get("id").is_none());
                return Ok(V::Null);
            }
            "tools/call" => {
                assert_eq!(version, Some("2025-06-18"));
                let params = &frame["params"];
                self.calls.lock().unwrap().push(params.clone());
                let (tool, data) = self.script.pop_front().expect("unexpected tool");
                assert_eq!(params["name"], tool);
                if data.is_null() {
                    return Err(NETWORK);
                }
                json!({"structuredContent":data})
            }
            _ => panic!("unexpected method"),
        };
        Ok(json!({"jsonrpc":"2.0","id":frame["id"],"result":result}))
    }
}
async fn run(script: Vec<(&'static str, V)>, task: Task) -> (Result<Reply>, Vec<V>) {
    let calls = Arc::new(Mutex::new(vec![]));
    let result = execute(
        Fake {
            script: script.into(),
            calls: calls.clone(),
        },
        task,
    )
    .await;
    (
        result,
        Arc::into_inner(calls).unwrap().into_inner().unwrap(),
    )
}
fn read_task(tab: Tab, rent: bool) -> Task {
    Task::Read(Box::new(Read {
        book: context().book,
        previous: None,
        query: Query {
            tab,
            month: NaiveDate::from_ymd_opt(2026, 4, 1),
            filter: Filter {
                rent,
                ..Default::default()
            },
        },
    }))
}
#[test]
fn account_ownership_currency_tags_and_scope() {
    let mut d = sample();
    d["dictionary"]["owner_user_id"] = json!("other");
    assert_eq!(data::context(&d, "a").err(), Some(OWNER));
    d = sample();
    d["ledgers"][0]["shared"] = json!(true);
    assert!(data::context(&d, "a").unwrap().readonly.is_some());
    d = sample();
    d["pat_scopes"] = json!(["mcp:read"]);
    assert!(data::context(&d, "a").unwrap().readonly.is_some());
    d = sample();
    d["pat_scopes"] = json!(["mcp:write"]);
    assert_eq!(data::context(&d, "a").err(), Some(DENIED));
    d = sample();
    let duplicate = d["ledgers"][0].clone();
    d["ledgers"].as_array_mut().unwrap().push(duplicate);
    assert_eq!(data::catalog(&d).unwrap().conflicts, 2);
    assert_eq!(data::context(&d, "a").err(), Some(OWNER));
    d["ledgers"][1]["id"] = json!("b");
    assert!(data::context(&d, "a").unwrap().readonly.is_some());
    d = sample();
    d["dictionary"]["tags"]
        .as_array_mut()
        .unwrap()
        .push(json!({"sync_id":"other","name":"租房"}));
    let mut w = write();
    assert!(w
        .draft
        .preview(Some(&data::context(&d, "a").unwrap()), w.key.clone())
        .is_err());
    w.draft.account = "other".into();
    assert!(data::create(&w.expected, &w.draft, &w.key).is_err());
}
#[tokio::test(flavor = "current_thread")]
async fn half_open_reads_and_rent_paging() {
    let script = vec![
        (CTX, sample()),
        (TX, transaction("one", Some("next"))),
        (CTX, sample()),
        (TX, transaction("two", None)),
        (CTX, sample()),
    ];
    let (result, calls) = run(script, read_task(Tab::Flow, true)).await;
    let Reply::Loaded(view) = result.unwrap() else {
        panic!()
    };
    let View::Flow(page) = view.view else {
        panic!()
    };
    assert_eq!(page.rows.len(), 2);
    assert_eq!(page.rows[0].rent().as_deref(), Some("标签 · 租房"));
    assert_eq!(calls[1]["arguments"]["limit"], 150);
    assert_eq!(calls[1]["arguments"]["date_from"], "2026-04-09T16:00:00Z");
    assert_eq!(calls[1]["arguments"]["date_to"], "2026-05-09T16:00:00Z");
    assert_eq!(calls[3]["arguments"]["cursor"], "next");
    for mut second in [transaction("one", None), transaction("two", None)] {
        if second["items"][0]["sync_id"] == "two" {
            second["revision"] = json!(7);
        }
        let script = vec![
            (CTX, sample()),
            (TX, transaction("one", Some("next"))),
            (CTX, sample()),
            (TX, second),
            (CTX, sample()),
        ];
        assert_eq!(
            run(script, read_task(Tab::Flow, true)).await.0.err(),
            Some(CHANGED)
        );
    }
    let mut edge = transaction("one", Some("next"));
    edge["items"][0]["happened_at"] = json!("2026-05-09T16:00:00Z");
    assert_eq!(
        run(
            vec![(CTX, sample()), (TX, edge)],
            read_task(Tab::Flow, false)
        )
        .await
        .0
        .err(),
        Some(CHANGED)
    );
}
#[tokio::test(flavor = "current_thread")]
async fn validates_month_report_and_final_owner() {
    let d = json!({"ledger_id":"a","currency":"CNY","period":"2026-04","scope":"month","range":{"start_at":"2026-04-09T16:00:00Z","end_at":"2026-05-09T15:59:59Z"},
        "income":80,"expense":12.30,"balance":67.70,"transaction_count":2,"top_categories":[{"name":"餐饮","total":12.30}],
        "series":[{"bucket":"2026-04-17","income":80,"expense":12.30}]});
    let (result, calls) = run(
        vec![(CTX, sample()), (MONTHLY, d.clone()), (CTX, sample())],
        read_task(Tab::Report, false),
    )
    .await;
    let Reply::Loaded(view) = result.unwrap() else {
        panic!()
    };
    let View::Report(report) = view.view else {
        panic!()
    };
    assert_eq!(report.balance, 677_000);
    assert_eq!(calls[1]["arguments"]["tz_offset_minutes"], 480);
    let mut other = sample();
    other["ledgers"][0]["owner_user_id"] = json!("owner-b");
    other["dictionary"]["owner_user_id"] = json!("owner-b");
    assert_eq!(
        run(
            vec![(CTX, sample()), (MONTHLY, d), (CTX, other)],
            read_task(Tab::Report, false)
        )
        .await
        .0
        .err(),
        Some(OWNER)
    );
}
#[tokio::test(flavor = "current_thread")]
async fn validates_current_profile_scope_and_owner() {
    let mut balances = json!({"coverage":{"ledger_ids":["a"]},"accounts":[{"account_id":"cash","name":"现金","owner_user_id":"owner-a",
        "currency":"CNY","income":80,"expense":12.30,"balance":67.70}]});
    let budgets = json!({"result":[{"ledger_id":"a","currency":"CNY","period":"monthly","amount":120,"spent":12.30,"enabled":true}]});
    let script = vec![
        (CTX, sample()),
        ("get_account_balances", balances.clone()),
        ("list_budgets", budgets.clone()),
        (CTX, sample()),
    ];
    let Reply::Loaded(view) = run(script, read_task(Tab::Profile, false)).await.0.unwrap() else {
        panic!()
    };
    let View::Profile(profile) = view.view else {
        panic!()
    };
    assert_eq!(profile.budgets[0].spent, 123_000);
    assert_eq!(profile.balances[0].amount, 677_000);
    balances["accounts"][0]["owner_user_id"] = json!("wrong-owner");
    assert!(matches!(
        data::profile(&balances, &budgets["result"], &context().book),
        Err(OWNER)
    ));
}
#[tokio::test(flavor = "current_thread")]
async fn post_once_only_after_permissions_and_exact_receipt() {
    let (result, calls) = run(vec![(CTX, sample())], Task::Check(write())).await;
    let Reply::Checked(w, p) = result.unwrap() else {
        panic!()
    };
    assert_eq!(calls.len(), 1);
    let (result, calls) = run(
        vec![(CTX, sample()), (CREATE, receipt()), (CTX, sample())],
        Task::Post(w, p.clone()),
    )
    .await;
    assert!(matches!(result, Ok(Reply::Posted)));
    let args = &calls[1]["arguments"];
    assert_eq!(args["idempotency_key"], p.key);
    assert_eq!(args["tags"], json!(["租房"]));
    assert_eq!(args["amount"], 12.30);
    assert_eq!(args["happened_at"], "2026-04-17T01:06:00Z");
    let mut revoked = sample();
    revoked["pat_scopes"] = json!(["mcp:read"]);
    let (result, calls) = run(vec![(CTX, revoked)], Task::Post(write(), p.clone())).await;
    assert!(result.is_err());
    assert_eq!(calls.len(), 1);
    let mut wrong = receipt();
    wrong["amount"] = json!(12.31);
    for reply in [wrong, V::Null] {
        let (result, calls) = run(
            vec![(CTX, sample()), (CREATE, reply)],
            Task::Post(write(), p.clone()),
        )
        .await;
        assert!(result.is_err());
        assert_eq!(calls.len(), 2);
    }
    let mut changed = sample();
    changed["dictionary"]["owner_user_id"] = json!("wrong");
    let (result, _) = run(
        vec![(CTX, sample()), (CREATE, receipt()), (CTX, changed)],
        Task::Post(write(), p.clone()),
    )
    .await;
    assert_eq!(result.err(), Some(OWNER));
    let mut changed = sample();
    changed["time_zone"] = json!("America/New_York");
    let (result, calls) = run(
        vec![
            (CTX, changed.clone()),
            (TX, transaction("one", Some("next"))),
            (CTX, changed),
        ],
        Task::Review(p),
    )
    .await;
    assert!(result.is_ok());
    assert_eq!(calls[1]["arguments"]["date_from"], "2026-04-17T01:06:00Z");
    assert_eq!(calls[1]["arguments"]["date_to"], "2026-04-17T01:07:00Z");
}

#[test]
fn deactivation_cancels_pending_worker_and_drops_late_replies() {
    let (cancel, mut closed) = oneshot::channel();
    let (tx, reply) = oneshot::channel();
    let mut ledger = super::super::Ledger {
        worker: Some(Worker {
            _cancel: cancel,
            reply,
        }),
        ..Default::default()
    };
    let mut store = crate::shared::Store::memory();
    let mut cx = crate::shared::Context {
        store: &mut store,
        navigate: None,
        notice: None,
        query: "",
    };
    ledger.deactivate(&mut cx);
    assert!(matches!(
        closed.try_recv(),
        Err(oneshot::error::TryRecvError::Closed)
    ));
    assert!(tx.send(Ok(Reply::Posted)).is_err());
}
