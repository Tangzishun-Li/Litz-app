use super::{
    data,
    model::*,
    wire::{Http, Login, Session, Tool, Wire},
};
use chrono::{DateTime, NaiveDate, Utc};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tokio::sync::oneshot;

// Only recovery fields. A marker never contains a replayable request.
#[derive(Clone, Serialize, Deserialize)]
pub struct Pending {
    pub key: String,
    pub id: String,
    pub owner: String,
    pub title: String,
    pub zone: String,
    pub at: DateTime<Utc>,
    pub amount: Amount,
    pub currency: String,
    pub kind: Kind,
}
impl Pending {
    pub fn new(c: &Context, r: &Row) -> Self {
        Self {
            key: r.id.clone(),
            id: c.book.id.clone(),
            owner: c.book.owner.clone(),
            title: c.book.name.clone(),
            zone: c.zone.name().into(),
            at: r.at,
            amount: r.amount,
            currency: r.currency.clone(),
            kind: r.kind,
        }
    }
    fn check(&self, c: &Context, r: &Row) -> Result<()> {
        require(
            self.key == r.id
                && self.id == c.book.id
                && self.owner == c.book.owner
                && self.currency == c.book.currency
                && self.amount == r.amount
                && self.kind == r.kind
                && self.at == r.at
                && self.zone == c.zone.name(),
            LOCK,
        )
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Tab {
    #[default]
    Report,
    Flow,
    Profile,
}
#[derive(Clone, Default)]
pub struct Query {
    pub tab: Tab,
    pub month: Option<NaiveDate>,
    pub filter: Filter,
}
impl Query {
    pub fn window(&self, zone: Zone, first: u32) -> Result<Window> {
        let current = |at| period(zone, at, first);
        let month = self
            .filter
            .minute
            .map(current)
            .or(self.month)
            .unwrap_or_else(|| current(Utc::now()));
        Window::new(month, first, zone)
    }
}
pub enum View {
    Report(Report),
    Flow(Page),
    Profile(Profile),
}
pub struct Loaded {
    pub local_currency: String,
    pub context: Option<Context>,
    pub query: Query,
    pub window: Window,
    pub view: View,
}
impl Loaded {
    pub fn local(book: &LocalBook, mut query: Query) -> Result<Self> {
        let w = query.window(Zone::Local, book.first)?;
        query.month = Some(w.month);
        let view = match query.tab {
            Tab::Report => View::Report(book.report(w)),
            Tab::Flow => View::Flow(book.find(w, &query.filter)?),
            Tab::Profile => View::Profile(book.profile(w)),
        };
        Ok(Self {
            local_currency: book.currency.clone(),
            context: None,
            query,
            window: w,
            view,
        })
    }
    pub fn zone(&self) -> Zone {
        self.context
            .as_ref()
            .map_or(Zone::Local, |c| Zone::Service(c.zone))
    }
    pub fn currency(&self) -> &str {
        self.context
            .as_ref()
            .map_or(self.local_currency.as_str(), |c| c.book.currency.as_str())
    }
}

pub struct Write {
    pub expected: Context,
    pub draft: Draft,
    pub key: String,
}
pub struct Read {
    pub book: Book,
    pub query: Query,
    pub previous: Option<(Context, Page)>,
}
pub enum Task {
    Operations(Box<(Context, super::cloud_ops::Request)>),
    List,
    Read(Box<Read>),
    Review(Pending),
    Check(Box<Write>),
    Post(Box<Write>, Pending),
}
pub enum Reply {
    Operations(Box<super::cloud_ops::Outcome>),
    Catalog(Catalog),
    Loaded(Box<Loaded>),
    Checked(Box<Write>, Pending),
    Posted,
}

async fn fetch<W: Wire>(s: &mut Session<W>, id: &str) -> Result<Context> {
    data::context(&s.call(Tool::Context, json!({"ledger_id":id})).await?, id)
}
async fn verify<W: Wire>(s: &mut Session<W>, ctx: &Context) -> Result<()> {
    ctx.ensure_same(&fetch(s, &ctx.book.id).await?)
}

async fn read<W: Wire>(
    s: &mut Session<W>,
    ctx: Context,
    mut query: Query,
    previous: Option<Page>,
) -> Result<Reply> {
    let w = query.window(Zone::Service(ctx.zone), ctx.book.first)?;
    query.month = Some(w.month);
    let view = match query.tab {
        Tab::Report => {
            let report = data::report(
                &s.call(Tool::Month, data::report_args(&ctx, w)).await?,
                &ctx,
                w,
            )?;
            verify(s, &ctx).await?;
            View::Report(report)
        }
        Tab::Flow => {
            let f = &query.filter;
            let mut page = previous;
            for _ in 0..if f.rent { 4 } else { 1 } {
                let cursor = page.as_ref().and_then(|p| p.cursor.as_deref());
                let args = data::query(&ctx, w, f, cursor)?;
                let next = data::page(&s.call(Tool::Entries, args).await?, &ctx, w, f)?;
                verify(s, &ctx).await?;
                let more = next.cursor.is_some();
                page = Some(Page::merge(page, next)?);
                if !more {
                    break;
                }
            }
            View::Flow(page.ok_or(INVALID)?)
        }
        Tab::Profile => {
            let args = json!({"ledger_id":ctx.book.id});
            let balances = s.call(Tool::Balances, args.clone()).await?;
            let budgets = s.call(Tool::Budgets, args).await?;
            let profile = data::profile(&balances, &budgets, &ctx.book)?;
            verify(s, &ctx).await?;
            View::Profile(profile)
        }
    };
    Ok(Reply::Loaded(Box::new(Loaded {
        local_currency: String::new(),
        context: Some(ctx),
        query,
        window: w,
        view,
    })))
}

async fn execute<W: Wire>(wire: W, task: Task) -> Result<Reply> {
    let mut s = Session::open(wire).await?;
    match task {
        Task::Operations(job) => {
            let (ctx, request) = *job;
            let result = super::cloud_ops::run(&mut s, &ctx, request).await?;
            Ok(Reply::Operations(Box::new(result)))
        }
        Task::List => Ok(Reply::Catalog(data::catalog(
            &s.call(Tool::Context, json!({})).await?,
        )?)),
        Task::Read(req) => {
            let ctx = fetch(&mut s, &req.book.id).await?;
            require(ctx.book == req.book, OWNER)?;
            if let Some((before, page)) = &req.previous {
                before.ensure_same(&ctx)?;
                require(page.cursor.is_some(), CHANGED)?;
            }
            read(&mut s, ctx, req.query, req.previous.map(|(_, page)| page)).await
        }
        Task::Review(marker) => {
            let ctx = fetch(&mut s, &marker.id).await?;
            require(
                ctx.book.owner == marker.owner && ctx.book.currency == marker.currency,
                OWNER,
            )?;
            read(
                &mut s,
                ctx,
                Query {
                    tab: Tab::Flow,
                    month: None,
                    filter: Filter {
                        kind: Some(marker.kind),
                        minute: Some(marker.at),
                        ..Default::default()
                    },
                },
                None,
            )
            .await
        }
        Task::Check(write) => {
            verify(&mut s, &write.expected).await?;
            let r = write
                .draft
                .preview(Some(&write.expected), write.key.clone())?;
            data::create(&write.expected, &write.draft, &write.key)?;
            let pending = Pending::new(&write.expected, &r);
            Ok(Reply::Checked(write, pending))
        }
        Task::Post(write, marker) => {
            // UI must durably store the marker between Check and Post. Recheck live permissions here.
            let ctx = &write.expected;
            let r = write.draft.preview(Some(ctx), write.key.clone())?;
            marker.check(ctx, &r)?;
            let args = data::create(ctx, &write.draft, &write.key)?;
            verify(&mut s, ctx).await?;
            let received = s.call(Tool::Create, args).await?;
            data::receipt(&received, &ctx.book, &r)?;
            verify(&mut s, ctx).await?;
            Ok(Reply::Posted)
        }
    }
}

pub struct Worker {
    _cancel: oneshot::Sender<()>,
    pub reply: oneshot::Receiver<Result<Reply>>,
}
impl Worker {
    pub fn start(login: Login, task: Task, ctx: egui::Context) -> Result<Self> {
        let (tx, rx) = oneshot::channel();
        let (cancelled, stop) = oneshot::channel();
        std::thread::Builder::new()
            .name("ledger-request".into())
            .spawn(move || {
                let result = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|_| NETWORK)
                    .and_then(|runtime| {
                        runtime.block_on(async {
                            tokio::select! {
                                biased;
                                _=stop=>Err(NETWORK),
                                result=async { execute(Http::new(login)?,task).await }=>result,
                            }
                        })
                    });
                if tx.send(result).is_ok() {
                    ctx.request_repaint();
                }
            })
            .map_err(|_| NETWORK)?;
        Ok(Self {
            _cancel: cancelled,
            reply: rx,
        })
    }
}

#[cfg(test)]
mod tests;
