//! An opt-in local-book mirror using a single encrypted HTTPS object.
//! Never propagate a deletion implicitly. Different versions need a per-row choice.
use super::super::{local, model::*, Ledger, Query, Sheet, Store};
use super::{password, sealed};
use chrono::{Datelike, Local, NaiveDateTime, TimeZone, Timelike};
use egui::Ui;
use reqwest::{header, Client, Url};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, BTreeSet},
    time::{Duration, Instant},
};
use tokio::sync::oneshot;
use zeroize::{Zeroize, Zeroizing};

const BAD: &str = "请核对两端的文件、密码、本位币、汇率和转入账户币种。";
const ADDRESS: &str = "请使用同一 HTTPS 文件的访问地址。签名读写地址不能附带其他登录信息。";
const NETWORK_ERROR: &str =
    "同步未确认，请核对网络、授权、对象版本和强 ETag 支持，重新读取后再操作。";
const LIMIT: usize = 16 * 1024 * 1024;
const TOO_LARGE: &str = "同步上限为 4 万笔、16 MiB，请分账或使用完整备份。";
type Rows = BTreeMap<String, Entry>;

#[derive(Clone, Default)]
struct Settings {
    read: String,
    write: String,
    user: String,
    token: String,
    secret: String,
}
impl Drop for Settings {
    fn drop(&mut self) {
        self.read.zeroize();
        self.write.zeroize();
        self.user.zeroize();
        self.token.zeroize();
        self.secret.zeroize();
    }
}
impl Settings {
    fn addresses(&self) -> Result<(Url, Url)> {
        let from = Url::parse(self.read.trim()).map_err(|_| ADDRESS)?;
        let to = if self.write.trim().is_empty() {
            from.clone()
        } else {
            Url::parse(self.write.trim()).map_err(|_| ADDRESS)?
        };
        require(
            from.origin() == to.origin()
                && from.path() == to.path()
                && from.path() != "/"
                && [&from, &to].iter().all(|url| {
                    url.scheme() == "https"
                        && url.has_host()
                        && url.username().is_empty()
                        && url.password().is_none()
                        && url.fragment().is_none()
                        && (self.token.is_empty() || url.query().is_none())
                })
                && !self.user.contains(':')
                && !self.token.chars().any(char::is_control)
                && !self.user.chars().any(char::is_control),
            ADDRESS,
        )?;
        require(
            (12..=256).contains(&self.secret.encode_utf16().count()),
            "文件独立密码至少 12 位。",
        )?;
        Ok((from, to))
    }
    fn authorize(&self, req: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let req = req.header(header::CACHE_CONTROL, "no-store");
        if self.token.is_empty() {
            req
        } else if self.user.is_empty() {
            req.bearer_auth(&self.token)
        } else {
            req.basic_auth(&self.user, Some(&self.token))
        }
    }
}

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Entry {
    id: String,
    kind: Kind,
    amount: Amount,
    currency: String,
    base_amount: Amount,
    date: String,
    account: String,
    to_account: String,
    #[serde(default)]
    to_currency: String,
    to_amount: Amount,
    category: String,
    tags: Vec<String>,
    note: String,
    no_stats: bool,
    no_budget: bool,
}
impl Entry {
    fn description(&self, base: &str) -> String {
        let mut parts = vec![
            self.date.clone(),
            self.kind.label().to_owned(),
            local::exact_money(self.amount, &self.currency),
            self.category.clone(),
            self.account.clone(),
        ];
        if self.currency != base {
            parts.push(format!(
                "折合 {}",
                local::exact_money(self.base_amount, base)
            ));
        }
        if self.kind == Kind::Transfer {
            parts.push(format!(
                "→ {} 到账 {}",
                self.to_account,
                local::exact_money(self.to_amount, &self.to_currency)
            ));
        } else {
            if self.no_stats {
                parts.push("不计统计".into());
            }
            if self.no_budget {
                parts.push("不计预算".into());
            }
        }
        parts.extend(self.tags.iter().map(|tag| format!("#{tag}")));
        parts.push(self.note.clone());
        parts.retain(|s| !s.is_empty());
        parts.join("  ")
    }

    fn from(row: &Row, book: &LocalBook) -> Self {
        let transfer = row.kind == Kind::Transfer;
        Self {
            id: row.id.clone(),
            kind: row.kind,
            amount: row.amount,
            currency: row.currency.clone(),
            base_amount: row.base(&book.currency),
            date: Zone::Local
                .show(row.at)
                .format("%Y-%m-%dT%H:%M:%S")
                .to_string(),
            account: row.account.clone(),
            to_account: row.to_account.clone(),
            to_currency: if transfer {
                row.received_currency().to_owned()
            } else {
                String::new()
            },
            to_amount: if transfer { row.received() } else { 0 },
            category: if transfer {
                String::new()
            } else {
                row.category.clone()
            },
            tags: row.tags.clone(),
            note: row.note.clone(),
            no_stats: transfer || row.no_stats,
            no_budget: transfer || row.no_budget,
        }
    }
    fn row(&self) -> Result<Row> {
        let dt = NaiveDateTime::parse_from_str(&self.date, "%Y-%m-%dT%H:%M:%S")
            .or_else(|_| NaiveDateTime::parse_from_str(&self.date, "%Y-%m-%dT%H:%M"))
            .map_err(|_| BAD)?;
        require(
            (1900..=2200).contains(&dt.year())
                && dt.nanosecond() == 0
                && self.note.encode_utf16().count() <= 1024
                && (1..=128).contains(&self.id.encode_utf16().count())
                && !self.id.chars().any(char::is_control)
                && (1..=90_000_000_000_000).contains(&self.amount)
                && (1..=90_000_000_000_000).contains(&self.base_amount)
                && (if self.kind == Kind::Transfer {
                    (1..=90_000_000_000_000).contains(&self.to_amount)
                        && self.category.is_empty()
                        && self.no_stats
                        && self.no_budget
                } else {
                    self.to_amount == 0 && self.to_account.is_empty() && self.to_currency.is_empty()
                }),
            BAD,
        )?;
        Ok(Row {
            id: self.id.clone(),
            kind: self.kind,
            amount: self.amount,
            currency: self.currency.clone(),
            native: Some(self.base_amount),
            at: Local
                .from_local_datetime(&dt)
                .single()
                .ok_or(WHEN)?
                .to_utc(),
            account: self.account.clone(),
            to_account: self.to_account.clone(),
            to_currency: self.to_currency.clone(),
            to_amount: (self.kind == Kind::Transfer).then_some(self.to_amount),
            category: self.category.clone(),
            tags: self.tags.clone(),
            note: self.note.clone(),
            no_stats: self.no_stats,
            no_budget: self.no_budget,
        })
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct File {
    schema: u8,
    id: String,
    currency: String,
    entries: Vec<Entry>,
}
struct Remote {
    id: String,
    rows: Rows,
    tag: Option<String>,
}
struct Plan {
    remote: Remote,
    local: Rows,
    aliases: BTreeMap<String, String>,
    conflicts: Vec<String>,
    uploads: usize,
    downloads: usize,
    removed: usize,
}
fn snapshot(book: &LocalBook) -> Rows {
    book.rows
        .iter()
        .map(|row| (row.id.clone(), Entry::from(row, book)))
        .collect()
}

const PERIOD_CONFLICT: &str =
    "同一期计划出现新旧两种单号，已停止同步，未写入。请打开导入与联动核对日期。";

// An old desktop serial and a new date-based id can describe a single
// occurrence. Both are real history: never pass either to CSV id remapping.
fn mixed_periodic_day(local: &Rows, remote: &Rows) -> Option<String> {
    local.values().chain(remote.values()).find_map(|old| {
        let (plan, serial) = old.id.strip_prefix("plan-")?.rsplit_once('-')?;
        if plan.is_empty()
            || plan.trim() != plan
            || plan.len() > 100
            || serial.parse::<u32>().ok()?.to_string() != serial
        {
            return None;
        }
        // Both snapshots have already normalized the civil time to ISO seconds.
        let day = old.date.get(..10)?;
        let new_id = format!("auto-{plan}-{day}");
        [local, remote]
            .into_iter()
            .any(|rows| {
                rows.get(&new_id)
                    .is_some_and(|row| row.date.get(..10) == Some(day))
            })
            .then(|| day.to_owned())
    })
}

// Independent imports get device-specific batch IDs. Only reconcile a one-to-one
// source match, after review. A local attachment follows the accepted identifier.
const DUPLICATE: &str = "同一导入单号对应多笔流水，请先核对两端的导入批次。";
fn match_imports(local: &Rows, remote: &Rows) -> Result<BTreeMap<String, String>> {
    let mut aliases = BTreeMap::new();
    if remote.is_empty() || local.is_empty() {
        return Ok(aliases);
    }
    let mut index = BTreeMap::<String, &str>::new();
    for id in local.keys().filter(|id| !remote.contains_key(*id)) {
        for key in super::bills::source_keys(id) {
            index
                .entry(key)
                .and_modify(|old| {
                    if *old != id.as_str() {
                        *old = ""
                    }
                })
                .or_insert(id);
        }
    }
    if index.is_empty() {
        return Ok(aliases);
    }
    let mut used = BTreeSet::new();
    for id in remote.keys().filter(|id| !local.contains_key(*id)) {
        let keys = super::bills::source_keys(id)
            .filter_map(|k| index.get(&k).copied())
            .collect::<BTreeSet<_>>();
        if let Some(&old) = keys.first() {
            require(
                keys.len() == 1 && !old.is_empty() && used.insert(old),
                DUPLICATE,
            )?;
            aliases.insert(id.clone(), old.to_owned());
        }
    }
    Ok(aliases)
}
fn snapshot_with_aliases(book: &LocalBook, aliases: &BTreeMap<String, String>) -> Result<Rows> {
    let mut local = snapshot(book);
    for (id, old) in aliases {
        let mut entry = local.remove(old).ok_or(CHANGED)?;
        entry.id.clone_from(id);
        require(local.insert(id.clone(), entry).is_none(), CHANGED)?;
    }
    Ok(local)
}

fn remap(book: &mut LocalBook, aliases: &BTreeMap<String, String>) {
    if aliases.is_empty() {
        return;
    }
    let lookup = aliases
        .iter()
        .map(|(id, old)| (old, id))
        .collect::<BTreeMap<_, _>>();
    for row in &mut book.rows {
        if let Some(&id) = lookup.get(&row.id) {
            if let Some(receipt) = book.receipts.remove(&row.id) {
                book.receipts.insert(id.clone(), receipt);
            }
            row.id.clone_from(id);
        }
    }
}
impl Plan {
    fn new(remote: Remote, mut local: Rows, known: &BTreeSet<String>) -> Result<Self> {
        let aliases = match_imports(&local, &remote.rows)?;
        for (id, old) in &aliases {
            let mut entry = local.remove(old).ok_or(CHANGED)?;
            entry.id.clone_from(id);
            local.insert(id.clone(), entry);
        }
        let uploads = local
            .keys()
            .filter(|k| !remote.rows.contains_key(*k))
            .count();
        let downloads = remote
            .rows
            .keys()
            .filter(|k| !local.contains_key(*k))
            .count();
        let removed = known
            .iter()
            .filter(|k| local.contains_key(*k) != remote.rows.contains_key(*k))
            .count();
        let conflicts = local
            .iter()
            .filter(|(k, v)| remote.rows.get(*k).is_some_and(|r| r != *v))
            .map(|(k, _)| k.clone())
            .collect();
        Ok(Self {
            remote,
            local,
            aliases,
            conflicts,
            uploads,
            downloads,
            removed,
        })
    }
}

enum Outcome {
    PeriodConflict(String),
    Review(Plan),
    Complete {
        channel: String,
        before: Rows,
        aliases: BTreeMap<String, String>,
        merged: Rows,
        updated: Option<LocalBook>,
    },
}

struct Job {
    _cancel: oneshot::Sender<()>,
    result: oneshot::Receiver<Result<Outcome>>,
}
struct Work {
    config: Settings,
    book: LocalBook,
    known: BTreeSet<String>,
    previous: Option<String>,
    manual: Option<Plan>,
    decisions: BTreeMap<String, bool>,
    automatic: bool,
}
impl Work {
    async fn fetch(&self, client: &Client, from: Url) -> Result<Remote> {
        let mut response = self
            .config
            .authorize(client.get(from))
            .send()
            .await
            .map_err(|_| NETWORK_ERROR)?;
        if response.status() == reqwest::StatusCode::NOT_FOUND && self.previous.is_none() {
            return Ok(Remote {
                id: local::id(),
                rows: BTreeMap::new(),
                tag: None,
            });
        }
        require(response.status() == reqwest::StatusCode::OK, NETWORK_ERROR)?;
        let tag = response
            .headers()
            .get(header::ETAG)
            .and_then(|h| h.to_str().ok())
            .filter(|h| h.starts_with('"') && h.ends_with('"') && h.len() <= 512)
            .ok_or(NETWORK_ERROR)?
            .to_string();
        let mut bytes = vec![];
        while let Some(block) = response.chunk().await.map_err(|_| NETWORK_ERROR)? {
            require(bytes.len() + block.len() <= LIMIT + 128, TOO_LARGE)?;
            bytes.extend_from_slice(&block);
        }
        let raw = sealed::open(sealed::SYNC, &bytes, &self.config.secret)?;
        let f: File = serde_json::from_slice(&raw).map_err(|_| BAD)?;
        require(
            f.schema == 1
                && f.currency == self.book.currency
                && (1..=128).contains(&f.id.len())
                && self.previous.as_ref().is_none_or(|id| id == &f.id)
                && f.entries.len() <= 40000,
            BAD,
        )?;
        let mut rows = BTreeMap::new();
        for mut entry in f.entries {
            if entry.kind == Kind::Transfer && entry.to_currency.is_empty() {
                entry.to_currency.clone_from(&entry.currency);
            }
            let row = entry.row()?;
            self.book.validate_row(&row)?;
            entry.date = Zone::Local
                .show(row.at)
                .format("%Y-%m-%dT%H:%M:%S")
                .to_string();
            require(rows.insert(entry.id.clone(), entry).is_none(), BAD)?;
        }
        Ok(Remote {
            id: f.id,
            rows,
            tag: Some(tag),
        })
    }
    async fn run(mut self) -> Result<Outcome> {
        let (from, to) = self.config.addresses()?;
        let client = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(45))
            .https_only(true)
            .build()
            .map_err(|_| NETWORK_ERROR)?;
        let plan = if let Some(plan) = self.manual.take() {
            require(
                plan.local == snapshot_with_aliases(&self.book, &plan.aliases)?,
                CHANGED,
            )?;
            plan
        } else {
            let remote = self.fetch(&client, from).await?;
            let local = snapshot(&self.book);
            if let Some(day) = mixed_periodic_day(&local, &remote.rows) {
                return Ok(Outcome::PeriodConflict(day));
            }
            let plan = Plan::new(remote, local, &self.known)?;
            if !self.automatic
                || !plan.aliases.is_empty()
                || !plan.conflicts.is_empty()
                || plan.removed > 0
            {
                return Ok(Outcome::Review(plan));
            }
            plan
        };
        let mut merged = plan.local.clone();
        require(
            plan.conflicts
                .iter()
                .all(|key| self.decisions.contains_key(key)),
            CHANGED,
        )?;
        for (id, val) in &plan.remote.rows {
            if !merged.contains_key(id) || self.decisions.get(id) == Some(&true) {
                merged.insert(id.clone(), val.clone());
            }
        }
        require(merged.len() <= 40000, TOO_LARGE)?;
        let mut extras = vec![];
        for (id, val) in &merged {
            let row = val.row()?;
            if !plan.local.contains_key(id) {
                extras.push(row);
            }
        }
        let updated = if !plan.aliases.is_empty() || merged != plan.local {
            let mut book = self.book.clone();
            remap(&mut book, &plan.aliases);
            for row in &mut book.rows {
                if self.decisions.get(&row.id) == Some(&true) {
                    *row = merged.get(&row.id).ok_or(BAD)?.row()?;
                }
            }
            book.accept(extras)?;
            Some(book)
        } else {
            None
        };
        if merged != plan.remote.rows || plan.remote.tag.is_none() {
            let file = File {
                schema: 1,
                id: plan.remote.id.clone(),
                currency: self.book.currency.clone(),
                entries: merged.values().cloned().collect(),
            };
            let bytes = Zeroizing::new(serde_json::to_vec(&file).map_err(|_| BAD)?);
            require(bytes.len() <= LIMIT, TOO_LARGE)?;
            let data = sealed::seal(sealed::SYNC, &bytes, &self.config.secret)?;
            let req = self.config.authorize(client.put(to)).body(data);
            let req = if let Some(t) = plan.remote.tag {
                req.header(header::IF_MATCH, t)
            } else {
                req.header(header::IF_NONE_MATCH, "*")
            };
            let response = req.send().await.map_err(|_| NETWORK_ERROR)?;
            require(
                matches!(response.status().as_u16(), 200 | 201 | 204),
                NETWORK_ERROR,
            )?;
        }
        Ok(Outcome::Complete {
            channel: plan.remote.id,
            before: if plan.aliases.is_empty() {
                plan.local
            } else {
                snapshot(&self.book)
            },
            aliases: plan.aliases,
            merged,
            updated,
        })
    }
    fn start(self, ctx: egui::Context) -> Result<Job> {
        let (cancel, stop) = oneshot::channel();
        let (tx, result) = oneshot::channel();
        std::thread::Builder::new()
            .name("ledger-mirror".into())
            .spawn(move || {
                let output = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|_| NETWORK_ERROR)
                    .and_then(|runtime| {
                        runtime.block_on(async {
                            tokio::select! {biased; _=stop=>Err(NETWORK_ERROR),v=self.run()=>v,}
                        })
                    });
                if tx.send(output).is_ok() {
                    ctx.request_repaint();
                }
            })
            .map_err(|_| NETWORK_ERROR)?;
        Ok(Job {
            _cancel: cancel,
            result,
        })
    }
}

#[derive(Default)]
pub(crate) struct Panel {
    book: String,
    config: Settings,
    job: Option<Job>,
    preview: Option<Plan>,
    channel: Option<String>,
    choices: BTreeMap<String, bool>,
    known: BTreeSet<String>,
    auto: bool,
    next: Option<Instant>,
    message: String,
    page: usize,
}

impl Panel {
    fn begin(
        &mut self,
        ctx: &egui::Context,
        book: &LocalBook,
        apply: bool,
        automatic: bool,
    ) -> Result<()> {
        require(
            self.job.is_none() && !book.private && (self.book.is_empty() || self.book == book.id),
            CHANGED,
        )?;
        self.book = book.id.clone();
        self.config.addresses()?;
        let manual = if apply {
            Some(self.preview.take().ok_or(CHANGED)?)
        } else {
            self.preview = None;
            None
        };
        let decisions = if apply {
            std::mem::take(&mut self.choices)
        } else {
            BTreeMap::new()
        };
        let work = Work {
            config: self.config.clone(),
            book: book.clone(),
            known: self.known.clone(),
            previous: self.channel.clone(),
            manual,
            decisions,
            automatic,
        };
        self.job = Some(work.start(ctx.clone())?);
        self.message = "正在核对加密流水…".into();
        Ok(())
    }

    fn poll(
        &mut self,
        ctx: &egui::Context,
        book: &LocalBook,
        allow_auto: bool,
    ) -> Result<Option<LocalBook>> {
        if book.private || (!self.book.is_empty() && self.book != book.id) {
            *self = Self::default();
            return Ok(None);
        }
        if let Some(job) = self.job.as_mut() {
            let result = match job.result.try_recv() {
                Ok(value) => value,
                Err(oneshot::error::TryRecvError::Empty) => return Ok(None),
                Err(_) => Err(NETWORK_ERROR),
            };
            self.job = None;
            self.next = Some(Instant::now() + Duration::from_secs(120));
            match result? {
                Outcome::PeriodConflict(day) => {
                    self.preview = None;
                    self.choices.clear();
                    self.auto = false;
                    self.message = format!(
                        "{day} 同一计划有 plan- 和 auto- 两种单号，未写入两端。请先备份，按日期核对流水和小票。整理好一份完整账本后，断开连接并改用新的同步文件。"
                    );
                    return Err(PERIOD_CONFLICT);
                }
                Outcome::Review(plan) => {
                    require(
                        plan.local == snapshot_with_aliases(book, &plan.aliases)?,
                        CHANGED,
                    )?;
                    self.preview = Some(plan);
                    self.message = "请在「导入与联动」确认合并范围。".into();
                    self.choices.clear();
                    self.page = 0;
                }
                Outcome::Complete {
                    channel,
                    before,
                    aliases,
                    merged,
                    updated,
                } => {
                    require(before == snapshot(book), CHANGED)?;
                    self.message = format!(
                        "已核对 {} 笔 · {}",
                        merged.len(),
                        Local::now().format("%H:%M")
                    );
                    self.channel = Some(channel);
                    self.known = merged.into_keys().collect();
                    // An account, budget, attachment or schedule may have changed during the request.
                    // Only the validated rows belong to this response.
                    return updated
                        .map(|snapshot| {
                            require(snapshot.currency == book.currency, CHANGED)?;
                            let mut current = book.clone();
                            remap(&mut current, &aliases);
                            current.rows = snapshot.rows;
                            current.adopt_labels()?;
                            current.validate()?;
                            Ok(current)
                        })
                        .transpose();
                }
            }
        }
        if allow_auto
            && self.auto
            && self.channel.is_some()
            && self.preview.is_none()
            && self.job.is_none()
        {
            if self.next.is_none_or(|at| at <= Instant::now()) {
                self.begin(ctx, book, false, true)?;
            } else if let Some(at) = self.next {
                ctx.request_repaint_after(at.saturating_duration_since(Instant::now()));
            }
        }
        Ok(None)
    }

    pub(super) fn ui(&mut self, ui: &mut Ui, book: &LocalBook) -> Result<()> {
        ui.strong("跨端加密流水同步");
        ui.label("仅本次打开账本期间连接。同一文件、密码和本位币。仅合并流水，不传附件、期初余额、周期计划和云端凭证。");
        ui.label("跨币种转账请先在两端设置汇率，建立同名、同币种的转入账户。");
        if self.channel.is_none() && self.preview.is_none() && self.job.is_none() {
            ui.label("填写支持强 ETag 和条件写入的 HTTPS WebDAV 文件，或 S3、Supabase S3 兼容的同一对象签名读写地址。");
            ui.horizontal_wrapped(|ui| {
                if password(ui, "文件地址或签名 GET", &mut self.config.read) {
                    self.config.write.zeroize();
                    self.config.user.zeroize();
                    self.config.token.zeroize();
                    self.config.secret.zeroize();
                }
                password(ui, "签名 PUT · WebDAV 留空", &mut self.config.write);
                password(ui, "WebDAV 用户名 · 可留空", &mut self.config.user);
                password(ui, "访问密码或令牌 · 签名地址留空", &mut self.config.token);
                password(ui, "独立文件密码 · 至少 12 位", &mut self.config.secret);
            });
        }
        ui.label(&self.message);
        if self.job.is_none() {
            if ui.button("读取远端并核对").clicked() {
                self.begin(ui.ctx(), book, false, false)?;
            }
            if let Some(plan) = self.preview.as_ref() {
                ui.label(format!(
                    "本机独有 {} · 远端独有 {} · 内容有差异 {}",
                    plan.uploads,
                    plan.downloads,
                    plan.conflicts.len()
                ));
                if !plan.aliases.is_empty() {
                    ui.strong(format!("识别到 {} 笔同源导入。确认后每笔只保留一份，沿用远端编号，本机小票会保留。",plan.aliases.len()));
                }
                ui.weak("保留其他独有记录，包括曾在一端删除的流水。不同单号的相同内容仍会保留。");
                if plan.remote.tag.is_none() {
                    ui.strong("将创建新的加密文件。");
                }
                for id in plan.conflicts.iter().skip(8 * self.page).take(8) {
                    let a = &plan.local[id];
                    let b = &plan.remote.rows[id];
                    ui.push_id(id, |ui| {
                        ui.label(format!("本机  {}", a.description(&book.currency)));
                        ui.label(format!("远端  {}", b.description(&book.currency)));
                        ui.horizontal(|ui| {
                            for (other, label) in [(false, "保留本机"), (true, "采用远端")]
                            {
                                if ui
                                    .selectable_label(self.choices.get(id) == Some(&other), label)
                                    .clicked()
                                {
                                    self.choices.insert(id.clone(), other);
                                }
                            }
                        });
                    });
                }
                if plan.conflicts.len() > 8 {
                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(self.page > 0, egui::Button::new("上页"))
                            .clicked()
                        {
                            self.page -= 1;
                        }
                        if ui
                            .add_enabled(
                                (self.page + 1) * 8 < plan.conflicts.len(),
                                egui::Button::new("下页"),
                            )
                            .clicked()
                        {
                            self.page += 1;
                        }
                    });
                }
                if ui
                    .add_enabled(
                        plan.conflicts
                            .iter()
                            .all(|key| self.choices.contains_key(key)),
                        egui::Button::new("确认合并并同步两端"),
                    )
                    .clicked()
                {
                    self.begin(ui.ctx(), book, true, false)?;
                }
            }
            if self.channel.is_some() {
                ui.checkbox(
                    &mut self.auto,
                    "本次停留时每两分钟合并新增，遇到修改或删除暂停",
                );
            }
        }
        if ui.button("断开并清空连接").clicked() {
            *self = Self::default();
        }
        Ok(())
    }
}

impl Ledger {
    pub(crate) fn mirror_tick(&mut self, ctx: &egui::Context, store: &mut Store) {
        if self.locked
            || self.synthetic
            || !self.current().is_ok_and(|v| v.context.is_none())
            || self.local.private
            || !store.enabled("ledger")
        {
            self.mirror = Panel::default();
            return;
        }
        if self.worker.is_some() || !matches!(self.sheet, Sheet::Main | Sheet::Exchange) {
            return;
        }
        let was_waiting = self.mirror.preview.is_some();
        match self
            .mirror
            .poll(ctx, &self.local, self.sheet == Sheet::Main)
        {
            Ok(Some(updated)) => {
                let query = self
                    .current()
                    .map(|v| v.query.clone())
                    .unwrap_or_else(|_| Query::default());
                if let Err(e) = self.save_local(store, updated, query) {
                    self.mirror.auto = false;
                    self.error = Some(e);
                    self.mirror.message = "本机保存失败，请重新核对远端。".into();
                } else {
                    self.status = Some("已合并跨端流水。");
                }
            }
            Ok(None) => {
                if !was_waiting && self.mirror.preview.is_some() {
                    self.status = Some("跨端流水待确认，请打开导入与联动。");
                }
            }
            Err(e) => {
                self.mirror.auto = false;
                if e != PERIOD_CONFLICT {
                    self.mirror.message = e.into();
                }
                self.error = Some(e);
            }
        }
    }
}
