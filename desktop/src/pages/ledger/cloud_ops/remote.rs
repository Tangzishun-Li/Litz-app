use super::*;
use std::collections::BTreeMap;

async fn snapshot<W: Wire>(s: &mut Session<W>, ctx: &Context, strict: bool) -> Result<(Context, Option<u64>)> {
    let value = s.call(Tool::Context, json!({"ledger_id":ctx.book.id})).await?;
    let next = data::context(&value, &ctx.book.id)?;
    require(next.book == ctx.book && next.zone == ctx.zone, OWNER)?;
    if strict { ctx.ensure_same(&next)?; }
    Ok((next, value["revision"].as_u64()))
}

async fn transaction<W: Wire>(
    s: &mut Session<W>, ctx: &Context, id: &str, revision: Option<u64>,
) -> Result<V> {
    require(safe_id(id), INVALID)?;
    let row = s.call(Tool::Entry, json!({"ledger_id":ctx.book.id,"sync_id":id})).await?;
    let rev = row["revision"].as_u64().ok_or(INVALID)?;
    require(row["ledger_id"] == ctx.book.id && row["sync_id"] == id
        && revision.is_none_or(|r| r == rev), CHANGED)?;
    require(matches!(field(&row, "tx_type"), "income" | "expense" | "transfer")
        && amount(&row, "amount")? > 0 && field(&row, "currency_code").len() == 3, INVALID)?;
    instant(&row, "happened_at")?;
    Ok(row)
}

async fn plan<W: Wire>(s: &mut Session<W>, ctx: &Context, id: &str, revision: u64) -> Result<V> {
    require(safe_id(id), INVALID)?;
    let data = s.call(Tool::Record, json!({"record_id":id})).await?;
    require(data["ledger_id"] == ctx.book.id && data["id"] == id && data["kind"] == "import_plan"
        && data["revision"] == revision && array(&data["data"], "items")?.len() <= 200, CHANGED)?;
    Ok(data)
}

fn records(v: V) -> Result<Vec<V>> {
    match v {
        V::Array(list) => Ok(list),
        V::Object(_) => Ok(vec![v]),
        _ => Err(INVALID),
    }
}

async fn members<W: Wire>(s: &mut Session<W>, ctx: &Context, window: Window) -> Result<Vec<String>> {
    let users = records(s.call(Tool::Members, json!({"ledger_id":ctx.book.id})).await?)?;
    let mut stats: BTreeMap<String, (Amount, Amount)> = BTreeMap::new();
    let mut previous: Option<Page> = None;
    let mut missing = 0usize;
    let filter = Filter::default();
    for _ in 0..10 {
        let cursor = previous.as_ref().and_then(|p| p.cursor.as_deref());
        let args = data::query(ctx, window, &filter, cursor)?;
        let page = s.call(Tool::Entries, args).await?;
        let rows = data::page(&page, ctx, window, &filter)?;
        for (row, item) in rows.rows.iter().zip(array(&page, "items")?) {
            if row.no_stats || row.kind == Kind::Transfer { continue; }
            let id = field(item, "created_by_user_id");
            let value = row.native.or_else(|| (row.currency == ctx.book.currency).then_some(row.amount));
            if id.is_empty() || value.is_none() { missing += 1; continue; }
            let totals = stats.entry(id.to_string()).or_default();
            let bucket = if row.kind == Kind::Income { &mut totals.0 } else { &mut totals.1 };
            *bucket = bucket.checked_add(value.unwrap_or_default()).ok_or(INVALID)?;
        }
        let more = rows.cursor.is_some();
        previous = Some(Page::merge(previous, rows)?);
        if !more { break; }
    }
    let summary = previous.ok_or(INVALID)?;
    let mut lines = vec![format!("{} · 已检查 {}/{} 笔 · 按创建者统计 · {} 笔缺少归属或本位币金额",
        window.month.format(MONTH), summary.rows.len(), summary.total, missing)];
    for user in users {
        let id = required(&user, "user_id")?;
        let name = field(&user, "display_name");
        let label = if name.is_empty() { &id } else { name };
        let role = match field(&user, "role") { "owner" => "所有者", "editor" => "编辑者", _ => "成员" };
        let totals = stats.remove(&id).unwrap_or_default();
        lines.push(format!("{label}  ·  {role}  ·  收入 {}    支出 {}",
            money(totals.0, &ctx.book.currency), money(totals.1, &ctx.book.currency)));
    }
    if !stats.is_empty() { lines.push("另有非当前成员的流水，未计入上列成员。".into()); }
    Ok(lines)
}

async fn verify<W: Wire>(s: &mut Session<W>, ctx: &Context, command: &Command) -> Result<()> {
    require(!ctx.book.shared && ctx.readonly.is_none() && safe_id(&ctx.book.id), DENIED)?;
    let (_, rev) = snapshot(s, ctx, true).await?;
    require(command.revision.is_none() || command.revision == rev, CHANGED)?;
    let args = &command.args;
    if matches!(command.tool, Tool::Import | Tool::Undo) {
        let info = plan(s, ctx, field(args, "plan_id"), args["expected_revision"].as_u64().ok_or(INVALID)?).await?;
        let expected = if command.tool == Tool::Import { "ready" } else { "completed" };
        return require(info["status"] == expected, CHANGED);
    }
    if command.tool == Tool::Ledger && args["action"] == "create" {
        return require(safe_id(field(args, "ledger_id")) && args["ledger_id"] != ctx.book.id, INVALID);
    }
    require(args["ledger_id"] == ctx.book.id, OWNER)?;
    if matches!(command.tool, Tool::Update | Tool::Delete) {
        transaction(s, ctx, field(args, "sync_id"), Some(args["expected_revision"].as_u64().ok_or(INVALID)?)).await?;
    }
    Ok(())
}

fn receipt(c: &Command, args: &V, reply: &V) -> Result<()> {
    let meta = |m: &V| require(m["ledger_id"] == args["ledger_id"] && m["new_change_id"].is_u64(), INVALID);
    match c.tool {
        Tool::Create => {
            require(reply["status"] == "created" && reply["ledger_id"] == args["ledger_id"] &&
                required(reply, "operation_id").is_ok() && reply["created_count"] == 1 &&
                reply["tx_type"] == args["tx_type"] && amount(reply, "amount")? == amount(args, "amount")? &&
                instant(reply, "happened_at")? == instant(args, "happened_at")? &&
                reply["sync_ids"] == json!([required(reply, "sync_id")?]), INVALID)?;
        }
        Tool::Update | Tool::Delete => {
            require(reply["ledger_id"] == args["ledger_id"] && reply["sync_id"] == args["sync_id"], INVALID)?;
            if c.tool == Tool::Delete { require(reply["status"] == "deleted", INVALID)?; }
            else {
                meta(&reply["_meta"])?;
                require(!array(reply, "updated")?.is_empty(), INVALID)?;
            }
        }
        Tool::Import | Tool::Undo => {
            let kind = if c.tool == Tool::Import { "import" } else { "undo_import" };
            require(reply["plan_id"] == args["plan_id"] && reply["status"] == "completed"
                && reply["kind"] == kind && required(reply, "operation_id").is_ok(), INVALID)?;
            if c.tool == Tool::Import {
                require(reply["plan_revision"] == args["expected_revision"] && reply["sources_linked"] == true, INVALID)?;
            }
        }
        Tool::Ledger if args["action"] == "create" => meta(reply)?,
        tool => {
            let (entity, id) = match tool {
                Tool::Ledger => ("ledger", "ledger_id"),
                Tool::Account => ("accounts", "account_id"),
                Tool::Category => ("categories", "category_id"),
                Tool::Tag => ("tags", "tag_id"),
                Tool::Budget => ("budgets", "budget_id"),
                _ => return Err(DENIED),
            };
            require(reply["status"] == "completed" && required(reply, "operation_id").is_ok() &&
                reply["kind"] == format!("{}_{entity}", field(args, "action")) &&
                reply["completed_steps"] == 1 && reply["total_steps"] == 1 &&
                array(reply, "results")?.len() == 1, INVALID)?;
            let result = &reply["results"][0];
            meta(result)?;
            if args["action"] != "create" && !result["entity_id"].is_null() {
                require(result["entity_id"] == args[id], INVALID)?;
            }
        }
    }
    if let Some(ids) = args["attachments"].as_array() {
        let files = array(reply, "attachments")?;
        require(files.len() == ids.len() && files.iter().zip(ids).all(|(item, id)| &item["cloudFileId"] == id), INVALID)?;
    }
    Ok(())
}

async fn submit<W: Wire>(s: &mut Session<W>, ctx: &Context, c: Command) -> Result<Outcome> {
    verify(s, ctx, &c).await?;
    let mut args = c.args.clone();
    if !matches!(c.tool, Tool::Update | Tool::Delete | Tool::Import | Tool::Undo) {
        args["idempotency_key"] = json!(c.key);
    }
    if let Some(file) = &c.attachment {
        require(matches!(c.tool, Tool::Create | Tool::Update), INVALID)?;
        let id = file.upload(s, ctx).await?;
        let ids = args["attachments"].as_array_mut().ok_or(INVALID)?;
        if !ids.iter().any(|item| item == &id) { ids.push(json!(id)); }
        snapshot(s, ctx, true).await?;
    }
    let reply = s.call(c.tool, args.clone()).await?;
    receipt(&c, &args, &reply)?;
    let catalog = if c.tool == Tool::Ledger {
        let list = data::catalog(&s.call(Tool::Context, json!({})).await?)?;
        let found = list.books.iter().find(|b| args["ledger_id"] == b.id);
        if args["action"] == "delete" {
            require(found.is_none() && list.conflicts == 0, OWNER)?;
        } else {
            let item = found.ok_or(OWNER)?;
            require(!item.shared && item.owner == ctx.book.owner && args["data"]["ledger_name"] == item.name &&
                args["data"]["month_start_day"] == item.first &&
                args["data"]["currency"].as_str().unwrap_or(&ctx.book.currency) == item.currency, OWNER)?;
        }
        Some(list)
    } else {
        snapshot(s, ctx, false).await?;
        None
    };
    Ok(Outcome::Updated(c.key, catalog))
}

pub(in crate::pages::ledger) async fn run<W: Wire>(s: &mut Session<W>, ctx: &Context, request: Request) -> Result<Outcome> {
    if let Request::Poll(known) = &request {
        let (fresh, actual) = snapshot(s, ctx, false).await?;
        return Ok(Outcome::Poll(actual.unwrap_or_default(), actual.is_none() || actual != *known || fresh != *ctx));
    }
    let revision = if matches!(&request, Request::Prepare(_) | Request::Submit(_)) {
        None
    } else {
        snapshot(s, ctx, true).await?.1
    };
    let output = match request {
        Request::Prepare(command) => {
            verify(s, ctx, &command).await?;
            return Ok(Outcome::Prepared(command));
        }
        Request::Submit(command) => return submit(s, ctx, *command).await,
        Request::Entry(id) => {
            let row = transaction(s, ctx, &id, None).await?;
            Outcome::Panel(Screen::Transaction(row), revision)
        }
        Request::Members(w) => Outcome::Panel(Screen::Members(members(s, ctx, w).await?), revision),
        Request::Budgets => {
            let rows = records(s.call(Tool::Budgets, json!({"ledger_id":ctx.book.id})).await?)?;
            require(rows.iter().all(|v| v["ledger_id"] == ctx.book.id && v["currency"] == ctx.book.currency
                && safe_id(field(v, "id"))), INVALID)?;
            let mut editor = Editor::new(ctx, KindOfRecord::Budget);
            editor.budgets = rows;
            Outcome::Panel(Screen::Edit(Box::new(editor)), revision)
        }
        Request::Attachment(item) => Outcome::Image(files::image(s, &item).await?),
        Request::Export => files::export(s, ctx).await?,
        Request::ImportHistory => {
            let data = s.call(Tool::History, json!({"ledger_id":ctx.book.id,"kind":"import_plan","limit":10})).await?;
            Outcome::Panel(Screen::Plans(array(&data, "items")?.to_vec()), revision)
        }
        Request::ImportPreview(form) => {
            require(ctx.readonly.is_none(), DENIED)?;
            let (candidate, caption) = form.preview(s, ctx).await?;
            let row = plan(s, ctx, field(&candidate, "id"), candidate["revision"].as_u64().ok_or(INVALID)?).await?;
            Outcome::Panel(Screen::Preview(row, caption), revision)
        }
        Request::Plan(id, version) => Outcome::Panel(Screen::Preview(plan(s, ctx, &id, version).await?, String::new()), revision),
        Request::Poll(_) => unreachable!(),
    };
    let (_, end) = snapshot(s, ctx, true).await?;
    require(revision == end, CHANGED)?;
    Ok(output)
}

