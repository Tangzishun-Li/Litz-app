//! User-initiated FX lookup. The only outbound inputs are a fixed endpoint
//! and a source selection. All conversion, matching and review stay local.
use super::{local, model::*};
use chrono::{Local, NaiveDate, Utc};
use egui::Ui;
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::mpsc::{self, Receiver, TryRecvError},
    time::{Duration, Instant},
};
use tokio::sync::oneshot;

const MIXED: &str = "https://api.frankfurter.dev/v2/rates.csv?base=EUR";
const ECB: &str = "https://api.frankfurter.dev/v2/rates.csv?base=EUR&providers=ecb";
const BAD: &str = "公开汇率表格式或来源异常，未修改任何汇率。";
const NETWORK: &str = "无法获取参考汇率。请检查网络或手动更换来源，当前汇率保持不变。";
const EXPIRED: &str = "预览已过期，请重新获取参考汇率。";
const CHANGED_BOOK: &str = "账本、账户或计划已变动，请重新获取。";
const RANGE: &str = "汇率过低或超出支持范围，无法按四位小数应用。";
const PLAN: &str = "折算后有周期计划超出金额范围，请保留手工汇率。";
const ONE: Amount = 1_000_000_000_000_000_000;
const RATE_LIMIT: Amount = 1_000_000_000_000;
const ROW_LIMIT: Amount = 90_000_000_000_000;
const TIMEOUT: Duration = Duration::from_secs(600);

#[derive(Clone)]
struct Quote {
    date: NaiveDate,
    rate: Option<Amount>,
}
type Table = BTreeMap<String, Quote>;

fn units(raw: &str) -> Option<Amount> {
    if raw.is_empty() || raw.len() > 48 {
        return None;
    }
    let (num, power) = match raw.split_once(['e', 'E']) {
        Some((number, exponent)) => (number, exponent.parse::<i32>().ok()?),
        None => (raw, 0),
    };
    if !(-18..=18).contains(&power) {
        return None;
    }
    let (whole, fraction) = num.split_once('.').unwrap_or((num, ""));
    if whole.is_empty()
        || !whole
            .bytes()
            .chain(fraction.bytes())
            .all(|c| c.is_ascii_digit())
    {
        return None;
    }
    let digits = format!("{whole}{fraction}");
    let mut value = digits.parse::<Amount>().ok()?;
    let decimals = 18 + power - fraction.len() as i32;
    let factor = 10_i128.checked_pow(decimals.unsigned_abs())?;
    if decimals < 0 {
        if value % factor != 0 {
            return None;
        }
        value /= factor;
    } else {
        value = value.checked_mul(factor)?;
    }
    (1..10_000_000_000 * ONE).contains(&value).then_some(value)
}

fn parse(bytes: &[u8]) -> Result<Table> {
    let text = std::str::from_utf8(bytes)
        .map_err(|_| BAD)?
        .trim_start_matches('\u{feff}');
    let mut lines = text.lines();
    let header = lines.next().ok_or(BAD)?.replace('"', "");
    require(header == "date,base,quote,rate", BAD)?;
    let mut table = BTreeMap::new();
    for line in lines.filter(|s| !s.trim().is_empty()) {
        require(table.len() <= 512 && line.len() <= 256, BAD)?;
        let mut fields = line.split(',').map(|s| s.trim().trim_matches('"'));
        let date =
            NaiveDate::parse_from_str(fields.next().ok_or(BAD)?, "%Y-%m-%d").map_err(|_| BAD)?;
        require(fields.next() == Some("EUR"), BAD)?;
        let code = fields.next().ok_or(BAD)?;
        let rate = units(fields.next().ok_or(BAD)?);
        require(fields.next().is_none(), BAD)?;
        if !local::currency_code(code) {
            continue;
        }
        require(code != "EUR" || rate == Some(ONE), BAD)?;
        require(
            table.insert(code.into(), Quote { date, rate }).is_none(),
            BAD,
        )?;
    }
    require(table.len() >= 2, BAD)?;
    Ok(table)
}

async fn request(ecb: bool) -> Result<Table> {
    let client = reqwest::Client::builder()
        .https_only(true)
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(5))
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|_| NETWORK)?;
    let mut response = client
        .get(if ecb { ECB } else { MIXED })
        .header("Accept", "text/csv")
        .header("Cache-Control", "no-cache")
        .send()
        .await
        .map_err(|_| NETWORK)?;
    require(response.status() == reqwest::StatusCode::OK, NETWORK)?;
    let mut data = vec![];
    while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK)? {
        require(data.len() + chunk.len() <= 128 * 1024, BAD)?;
        data.extend_from_slice(&chunk);
    }
    parse(&data)
}

#[derive(Clone, PartialEq, Eq)]
struct Snapshot {
    id: String,
    currency: String,
    rates: BTreeMap<String, Amount>,
    accounts: Vec<(String, String, Amount)>,
    plans: Vec<(String, String, Amount, Option<Amount>)>,
    rows: usize,
}
impl Snapshot {
    fn from_book(book: &LocalBook) -> Self {
        Self {
            id: book.id.clone(),
            currency: book.currency.clone(),
            rates: book.rates.clone(),
            accounts: book
                .accounts
                .iter()
                .map(|a| (a.name.clone(), a.currency.clone(), a.opening))
                .collect(),
            plans: book
                .plans
                .iter()
                .map(|p| {
                    (
                        p.id.clone(),
                        p.template.currency.clone(),
                        p.template.amount,
                        p.template.native,
                    )
                })
                .collect(),
            rows: book.rows.len(),
        }
    }
}
struct Pending {
    before: Snapshot,
    rx: Receiver<Result<Table>>,
    // Closing this sender aborts the request, including on drop or a source switch.
    _cancel: oneshot::Sender<()>,
}
impl Pending {
    fn start(book: &LocalBook, ecb: bool) -> Result<Self> {
        let (tx, rx) = mpsc::sync_channel(1);
        let (cancel, closed) = oneshot::channel::<()>();
        std::thread::Builder::new()
            .name("bee-fx".into())
            .spawn(move || {
                let result = match tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                {
                    Ok(rt) => rt.block_on(async {
                        tokio::select! {
                            biased;
                            _ = closed => Err(NETWORK),
                            result = request(ecb) => result,
                        }
                    }),
                    Err(_) => Err(NETWORK),
                };
                let _ = tx.send(result);
            })
            .map_err(|_| NETWORK)?;
        Ok(Self {
            before: Snapshot::from_book(book),
            rx,
            _cancel: cancel,
        })
    }
}

struct Candidate {
    date: String,
    result: Result<Amount>,
    loss: bool,
}
fn cross(table: &Table, base: &str, code: &str) -> Candidate {
    let missing = Candidate {
        date: "无报价".into(),
        result: Err("此来源未提供对应币种。"),
        loss: false,
    };
    let first = table.get(if base == "EUR" { code } else { base });
    let second = table.get(if code == "EUR" { base } else { code });
    let (Some(a), Some(b)) = (first, second) else {
        return missing;
    };
    let mut out = Candidate {
        date: a.date.to_string(),
        result: Err(RANGE),
        loss: false,
    };
    if a.date != b.date {
        out.date = format!("{} / {}", a.date, b.date);
        out.result = Err("两种货币报价日期不同，请换源或手工维护。");
        return out;
    }
    let days = (Utc::now().date_naive() - a.date).num_days();
    if !(0..=7).contains(&days) {
        out.result = Err(if days < 0 {
            "报价日期在未来，请检查系统时间。"
        } else {
            "报价超过 7 天，已过期。"
        });
        return out;
    }
    let Some(base_units) = (if base == "EUR" { Some(ONE) } else { a.rate }) else {
        return out;
    };
    let Some(other_units) = (if code == "EUR" { Some(ONE) } else { b.rate }) else {
        return out;
    };
    let scaled = base_units * 10_000;
    let rounded = (scaled + other_units / 2) / other_units;
    if scaled >= other_units && (1..RATE_LIMIT).contains(&rounded) {
        out.result = Ok(rounded);
        out.loss = (rounded * other_units - scaled).abs() * 100 > scaled;
    }
    out
}

pub(super) struct Change {
    before: Snapshot,
    balances: Vec<Amount>,
    selected: BTreeMap<String, Amount>,
    day: NaiveDate,
    fetched: Instant,
}
impl Change {
    fn changed(&self, book: &LocalBook) -> Result<LocalBook> {
        require(
            !book.private && !self.selected.is_empty() && self.before == Snapshot::from_book(book),
            CHANGED_BOOK,
        )?;
        require(
            self.fetched.elapsed() < TIMEOUT && self.day == Utc::now().date_naive(),
            EXPIRED,
        )?;
        let mut next = book.clone();
        for (code, value) in &self.selected {
            require(
                book.rates.contains_key(code)
                    && code != &book.currency
                    && (1..RATE_LIMIT).contains(value),
                RANGE,
            )?;
            next.rates.insert(code.clone(), *value);
        }
        for plan in &mut next.plans {
            let row = &mut plan.template;
            if let Some(rate) = self.selected.get(&row.currency) {
                let amount = row
                    .amount
                    .checked_mul(*rate)
                    .and_then(|n| n.checked_add(5000))
                    .ok_or(PLAN)?
                    / 10_000;
                require((1..=ROW_LIMIT).contains(&amount), PLAN)?;
                row.native = Some(amount);
            }
        }
        next.validate()?;
        Ok(next)
    }
    pub(super) fn apply(self, book: &LocalBook) -> Result<LocalBook> {
        let balances = book.balances(Some(Local::now().date_naive()));
        require(
            self.balances
                .iter()
                .copied()
                .eq(balances.iter().map(|b| b.amount)),
            CHANGED_BOOK,
        )?;
        self.changed(book)
    }
}

struct Review {
    change: Change,
    before: Amount,
    after: Amount,
    accounts: usize,
    plans: usize,
    confirmed: bool,
}
struct Published {
    before: Snapshot,
    table: Table,
    day: NaiveDate,
    fetched: Instant,
    checked: BTreeSet<String>,
    review: Option<Review>,
}
impl Published {
    fn preview(&self, book: &LocalBook) -> Result<Review> {
        let mut selected = BTreeMap::new();
        for code in &self.checked {
            selected.insert(
                code.clone(),
                cross(&self.table, &book.currency, code).result?,
            );
        }
        let accounts = book
            .accounts
            .iter()
            .filter(|a| selected.contains_key(&a.currency))
            .count();
        let plans = book
            .plans
            .iter()
            .filter(|p| selected.contains_key(&p.template.currency))
            .count();
        let balances = book.balances(Some(Local::now().date_naive()));
        let change = Change {
            before: self.before.clone(),
            balances: balances.iter().map(|b| b.amount).collect(),
            selected,
            day: self.day,
            fetched: self.fetched,
        };
        let next = change.changed(book)?;
        let (assets, debts) = book.totals(&balances)?;
        let (after, owed) = next.totals(&balances)?;
        Ok(Review {
            change,
            before: assets - debts,
            after: after - owed,
            accounts,
            plans,
            confirmed: false,
        })
    }
}

#[derive(Default)]
pub(super) struct Fx {
    expanded: bool,
    ecb: bool,
    lookup: String,
    pending: Option<Pending>,
    published: Option<Published>,
    error: Option<&'static str>,
}
impl Fx {
    fn clear(&mut self) {
        self.pending = None;
        self.published = None;
        self.error = None;
        self.lookup.clear();
    }
    pub(super) fn ui(&mut self, ui: &mut Ui, book: &LocalBook, synthetic: bool) -> Option<Change> {
        if synthetic || book.private {
            self.clear();
            self.expanded = false;
            return None;
        }
        if ui.selectable_label(self.expanded, "公开参考汇率").clicked() {
            self.expanded = !self.expanded;
            self.clear();
        }
        if !self.expanded {
            return None;
        }
        let result = ui.group(|ui| self.panel(ui, book)).inner;
        match result {
            Ok(action) => action,
            Err(message) => {
                self.error = Some(message);
                None
            }
        }
    }

    fn panel(&mut self, ui: &mut Ui, book: &LocalBook) -> Result<Option<Change>> {
        ui.label("仅点击获取时联网。Frankfurter 会收到一次固定欧元全表请求和网络地址。账本、余额和所选币种留在本机。");
        ui.weak(
            "按 1 单位外币折合本位币。报价日期使用 UTC，超过 7 天或不同日的价格不应用。仅供参考。",
        );
        let source = self.ecb;
        let (fetch, cancel) = ui
            .horizontal_wrapped(|ui| {
                ui.selectable_value(&mut self.ecb, false, "Frankfurter 综合");
                ui.selectable_value(&mut self.ecb, true, "欧洲央行 · Frankfurter");
                (
                    ui.add_enabled(self.pending.is_none(), egui::Button::new("获取参考汇率"))
                        .clicked(),
                    ui.button("取消并收起").clicked(),
                )
            })
            .inner;
        if source != self.ecb {
            self.clear();
        }
        if cancel {
            self.expanded = false;
            self.clear();
            return Ok(None);
        }
        if fetch {
            self.clear();
            self.pending = Some(Pending::start(book, self.ecb)?);
        }
        if let Some(message) = self.error {
            ui.strong(message);
        }
        if let Some(pending) = self.pending.as_ref() {
            if pending.before != Snapshot::from_book(book) {
                self.clear();
                return Err(CHANGED_BOOK);
            }
            let result = match pending.rx.try_recv() {
                Ok(response) => response,
                Err(TryRecvError::Disconnected) => Err(NETWORK),
                Err(TryRecvError::Empty) => {
                    ui.label("正在获取汇率表…");
                    ui.ctx().request_repaint_after(Duration::from_millis(80));
                    return Ok(None);
                }
            };
            self.pending = None;
            self.published = Some(Published {
                table: result?,
                before: Snapshot::from_book(book),
                day: Utc::now().date_naive(),
                fetched: Instant::now(),
                checked: BTreeSet::new(),
                review: None,
            });
        }
        let Some(data) = self.published.as_mut() else {
            return Ok(None);
        };
        if data.before != Snapshot::from_book(book) {
            self.clear();
            return Err(CHANGED_BOOK);
        }
        if data.fetched.elapsed() >= TIMEOUT || data.day != Utc::now().date_naive() {
            self.clear();
            return Err(EXPIRED);
        }
        ui.ctx().request_repaint_after(Duration::from_secs(15));
        let base = &book.currency;
        let newest = data.table.values().map(|q| q.date).max().ok_or(BAD)?;
        let provider = if self.ecb { "欧洲央行" } else { "综合" };
        ui.label(format!("Frankfurter {provider} · 全表最新日期 {newest}"));
        ui.weak(format!("本位币 {base} · 仅更新主动勾选的汇率和相应周期模板，不重算历史流水。预览 10 分钟内有效。"));
        if book.rates.is_empty() {
            ui.label("没有外币汇率。可先查价，再用「手工汇率」添加。");
        }
        for (code, current) in &book.rates {
            let quote = cross(&data.table, base, code);
            let mut selected = data.checked.contains(code);
            let now = number(*current, 4);
            match quote.result {
                Ok(rate) => {
                    let plan_changed = book.plans.iter().any(|plan| {
                        let row = &plan.template;
                        row.currency == *code
                            && row.native != Some((row.amount * rate + 5_000) / 10_000)
                    });
                    let changed = rate != *current || plan_changed;
                    let extra = if quote.loss {
                        " · 四位舍入偏差超过 1%"
                    } else if !changed {
                        " · 未变"
                    } else if rate == *current {
                        " · 仅周期折算变动"
                    } else {
                        ""
                    };
                    let title = format!(
                        "{code}   {now} → {} {base}   · {}{extra}",
                        number(rate, 4),
                        quote.date
                    );
                    if ui
                        .add_enabled(changed, egui::Checkbox::new(&mut selected, title))
                        .changed()
                    {
                        if selected {
                            data.checked.insert(code.clone());
                        } else {
                            data.checked.remove(code);
                        }
                        data.review = None;
                        self.error = None;
                    }
                }
                Err(message) => {
                    ui.label(format!("{code}   当前 {now} · {} · {message}", quote.date));
                }
            }
        }
        ui.horizontal_wrapped(|ui| {
            ui.add(
                egui::TextEdit::singleline(&mut self.lookup)
                    .hint_text("本机查价 · USD")
                    .char_limit(3)
                    .desired_width(140.),
            );
            let code = self.lookup.trim().to_ascii_uppercase();
            if local::currency_code(&code) && &code != base {
                let quote = cross(&data.table, base, &code);
                let value = quote
                    .result
                    .map(|rate| format!("1 {code} ≈ {} {base}", number(rate, 4)))
                    .unwrap_or_else(str::to_owned);
                let precision = if quote.loss {
                    " · 四位舍入偏差超过 1%"
                } else {
                    ""
                };
                ui.label(format!("{value} · {}{precision}", quote.date));
            }
        });
        if ui
            .add_enabled(!data.checked.is_empty(), egui::Button::new("预览所选变动"))
            .clicked()
        {
            self.error = None;
            data.review = None;
            data.review = Some(data.preview(book)?);
        }
        if let Some(review) = data.review.as_mut() {
            ui.label(format!(
                "估算净资产 {} → {} · 影响 {} 个账户、{} 个周期（含暂停）。",
                local::exact_money(review.before, base),
                local::exact_money(review.after, base),
                review.accounts,
                review.plans
            ));
            ui.checkbox(
                &mut review.confirmed,
                "已核对报价，替换所选币种现有汇率（含手工值）。",
            );
            if ui
                .add_enabled(review.confirmed, egui::Button::new("确认应用"))
                .clicked()
            {
                let change = data.review.take().ok_or(CHANGED_BOOK)?.change;
                self.clear();
                self.expanded = false;
                return Ok(Some(change));
            }
        }
        Ok(None)
    }
}
