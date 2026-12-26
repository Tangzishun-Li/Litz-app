//! Local-only navigation and atomic editing operations. No command here contacts BeeCount.
use super::{
    entry::{Entry, Suggested},
    local::{self, Account, Category, Label, Library, Receipt},
    *,
};
use chrono::{Datelike, Utc};
use std::collections::BTreeSet;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Panel {
    #[default]
    Overview,
    Transactions,
    Calendar,
    Assets,
    Stats,
    Budget,
    Plans,
    Categories,
    Tags,
    Books,
    Layout,
}

impl Panel {
    pub fn tab(self) -> Tab {
        match self {
            Self::Transactions => Tab::Flow,
            Self::Assets | Self::Budget => Tab::Profile,
            _ => Tab::Report,
        }
    }
}

#[derive(Default)]
pub struct Desk {
    pub cache: ui::LocalCache,
    pub panel: Panel,
    pub selected: BTreeSet<String>,
    pub editor: Option<Editor>,
    pub category_kind: Option<Kind>,
    pub wealth: ui::Wealth,
    pub drag_category: Option<usize>,
    pub stats: usize,
    pub start: String,
    pub end: String,
    pub group: usize,
    pub filter: Filter,
    pub confirm: bool,
    pub expanded: bool,
    pub reminder_tick: Option<std::time::Instant>,
    pub suggested: Option<Suggested>,
}

impl Desk {
    pub fn close_editor(&mut self) {
        self.editor = None;
        self.confirm = false;
    }
}

pub enum Target {
    Book,
    Account(Option<usize>),
    Reconcile(usize),
    Rate,
    Category(Option<usize>),
    Tag(Option<usize>),
    Cap(String),
    MoveCategory(usize),
    DeleteAccount(usize),
    DeleteCategory(usize),
    DeleteTag(usize),
    DeletePlan(usize),
    DeleteBook,
    Batch(bool),
}

#[derive(Default)]
pub struct AccountEdit {
    pub hidden: bool,
    pub default_expense: bool,
    pub default_income: bool,
    pub bank: String,
    pub last_four: String,
    pub note: String,
    pub credit: String,
    pub bill: String,
    pub due: String,
    pub adjust_opening: bool,
    pub related: usize,
}

impl AccountEdit {
    fn day(s: &str) -> Result<u8> {
        if s.trim().is_empty() {
            return Ok(0);
        }
        s.trim()
            .parse::<u8>()
            .ok()
            .filter(|n| (1..=31).contains(n))
            .ok_or("请填写 1 至 31 的日期，或留空。")
    }
    fn from_account(a: &Account, book: &LocalBook) -> Self {
        let text = |n: u8| if n == 0 { String::new() } else { n.to_string() };
        Self {
            hidden: a.hidden,
            default_expense: a.default_expense,
            default_income: a.default_income,
            bank: a.bank.clone(),
            last_four: a.last_four.clone(),
            note: a.note.clone(),
            credit: if a.credit_limit > 0 {
                number(a.credit_limit, local::places(a.credit_limit, &a.currency))
            } else {
                String::new()
            },
            bill: text(a.billing_day),
            due: text(a.payment_due_day),
            related: book
                .plans
                .iter()
                .filter(|p| p.enabled && p.template.uses(&a.name))
                .count(),
            adjust_opening: false,
        }
    }
}

pub struct Editor {
    pub account: AccountEdit,
    pub target: Target,
    pub name: String,
    pub icon: String,
    pub group: String,
    pub value: String,
    pub color: u8,
    pub account_kind: u8,
    pub currency: String,
    pub create_book: bool,
    pub kind: Kind,
    pub count: usize,
    pub original: Amount,
}

pub enum Command {
    Open(Panel),
    Exchange,
    Privacy,
    SelectBook(String),
    Pin(String),
    RenameBook,
    CreatePlan,
    EditPlan(usize),
    Pause(usize),
    PostDue,
    Start(Target),
    Commit,
    Repay(usize),
    ExchangeRates(fx::Change),
    InspectAccount(String),
    MoveAccount(usize, usize),
    MoveCategory(usize, usize),
    Cards(Vec<u8>),
    SummaryStyle(u8),
    QuickExpense(String),
    Row(String),
    Duplicate(String),
    Copy,
    Continue,
    Picture,
    PickPicture,
    SelectPicture(usize),
    RemovePicture,
}

fn value_with_precision(raw: &str, precision: usize) -> Result<Amount> {
    let raw = raw.trim();
    let sign = if raw.starts_with('-') { -1 } else { 1 };
    decimal(raw.strip_prefix('-').unwrap_or(raw), precision, 10)
        .map(|n| n * sign)
        .map_err(|_| "请按币种精度填写金额，整数最多十位。")
}

impl Editor {
    pub fn needs_confirmation(&self) -> bool {
        (matches!(self.target, Target::Account(_))
            && self.account.hidden
            && self.account.related > 0)
            || matches!(
                self.target,
                Target::DeleteAccount(_)
                    | Target::DeleteTag(_)
                    | Target::DeleteCategory(_)
                    | Target::DeletePlan(_)
                    | Target::DeleteBook
                    | Target::MoveCategory(_)
                    | Target::Batch(_)
                    | Target::Reconcile(_)
            )
    }

    fn for_target(target: Target, ledger: &Ledger) -> Result<Self> {
        let book = &ledger.local;
        let mut e = Self {
            account: Default::default(),
            target,
            name: String::new(),
            icon: String::new(),
            group: String::new(),
            value: String::new(),
            color: 0,
            account_kind: 0,
            currency: book.currency.clone(),
            kind: ledger.desk.category_kind.unwrap_or(Kind::Expense),
            count: 0,
            original: 0,
            create_book: false,
        };
        match &e.target {
            Target::Book => {
                e.name = book.name.clone();
                e.icon = book.cover.clone();
            }
            Target::Account(Some(i)) | Target::Reconcile(i) | Target::DeleteAccount(i) => {
                let a = book.accounts.get(*i).ok_or(CHANGED)?;
                e.name = a.name.clone();
                e.icon = a.icon.clone();
                e.color = a.color;
                e.account_kind = a.kind;
                e.account = AccountEdit::from_account(a, book);
                e.currency = a.currency.clone();
                e.value = number(a.opening, local::places(a.opening, &a.currency));
                e.original = book
                    .balances(Some(Zone::Local.show(Utc::now()).date()))
                    .get(*i)
                    .ok_or(CHANGED)?
                    .amount;
                if matches!(e.target, Target::Reconcile(_)) {
                    e.value = number(e.original, local::places(e.original, &a.currency));
                }
                e.count = book.references().filter(|r| r.uses(&e.name)).count();
            }
            Target::Category(Some(i)) | Target::MoveCategory(i) | Target::DeleteCategory(i) => {
                let c = book.categories.get(*i).ok_or(CHANGED)?;
                e.name = c.name.clone();
                e.icon = c.icon.clone();
                e.color = c.color;
                e.kind = c.kind;
                e.group = if matches!(e.target, Target::MoveCategory(_)) {
                    String::new()
                } else {
                    c.parent.clone()
                };
                e.count = book
                    .references()
                    .filter(|r| r.kind == c.kind && r.category == c.name)
                    .count();
            }
            Target::Tag(Some(i)) | Target::DeleteTag(i) => {
                let t = book.tags.get(*i).ok_or(CHANGED)?;
                e.name = t.name.clone();
                e.color = t.color;
                e.count = book
                    .references()
                    .filter(|r| r.tags.contains(&t.name))
                    .count();
            }
            Target::DeletePlan(i) => {
                let r = &book.plans.get(*i).ok_or(CHANGED)?.template;
                e.name = format!(
                    "{} · {} {}",
                    r.category_label(),
                    r.kind.label(),
                    r.amount_label()
                );
            }
            Target::DeleteBook => {
                e.group = book.name.clone();
                e.count = book.rows.len();
            }
            Target::Batch(delete) => {
                e.count = ledger.desk.selected.len();
                require(e.count != 0, "请先选择流水。")?;
                let mut selected = book
                    .rows
                    .iter()
                    .filter(|r| ledger.desk.selected.contains(&r.id));
                e.kind = selected.next().ok_or(CHANGED)?.kind;
                require(
                    *delete || (e.kind != Kind::Transfer && selected.all(|r| r.kind == e.kind)),
                    "请仅选择同类收入或支出，再批量修改分类。",
                )?;
            }
            Target::Cap(key) => {
                e.name = key.clone();
                let amount = if key.is_empty() {
                    book.budget
                } else {
                    book.limits.get(key).copied()
                };
                e.value = amount
                    .map(|n| number(n, local::places(n, &book.currency)))
                    .unwrap_or_default();
            }
            Target::Rate => e.currency.clear(),
            _ => {}
        }
        Ok(e)
    }

    fn update(&self, book: &mut LocalBook, selected: &BTreeSet<String>) -> Result<()> {
        let name = self.name.trim();
        let icon = if self.icon.trim().is_empty() {
            name.chars().take(1).collect()
        } else {
            self.icon.trim().chars().take(2).collect()
        };
        let code = self.currency.trim().to_ascii_uppercase();
        match &self.target {
            Target::Book => {
                require(local::valid_name(name), "账本名称为 1 至 64 字。")?;
                require(
                    local::currency_code(&code),
                    "请填写三个英文字母的币种代码。",
                )?;
                require(
                    book.currency == code || book.empty_for_currency(),
                    "已有资料的账本不能直接更换币种。",
                )?;
                book.name = name.into();
                book.cover = icon;
                book.currency = code;
            }
            Target::Rate => {
                require(
                    local::currency_code(&code) && code != book.currency,
                    "请填入与本位币不同的三字母代码。",
                )?;
                if self.value.trim().is_empty() {
                    require(
                        !book
                            .references()
                            .any(|r| r.currency == code || r.received_currency() == code)
                            && !book.accounts.iter().any(|a| a.currency == code),
                        "已有流水、账户或计划使用此汇率。",
                    )?;
                    book.rates.remove(&code);
                } else {
                    let rate = decimal(self.value.trim(), 4, 10)
                        .map_err(|_| "汇率应为正数，最多四位小数。")?;
                    require(rate > 0, "请设置有效汇率。")?;
                    book.rates.insert(code.clone(), rate);
                    // Store the same base value in portable backups that the next run will use.
                    let changes = book
                        .plans
                        .iter()
                        .enumerate()
                        .filter(|(_, plan)| plan.template.currency == code)
                        .map(|(index, plan)| {
                            let base = book.convert(plan.template.amount, &code)?;
                            require(base > 0, "周期折算后金额过小，请核对汇率和计划。")?;
                            Ok((index, base))
                        })
                        .collect::<Result<Vec<_>>>()?;
                    for (index, base) in changes {
                        book.plans[index].template.native = Some(base);
                    }
                }
            }
            Target::Account(index) => {
                require(local::valid_name(name), "请输入账户名称。")?;
                require(
                    book.currency == code || book.rates.contains_key(&code),
                    "请先在资产页设置汇率。",
                )?;
                let opening = if self.value.trim().is_empty() {
                    0
                } else {
                    value_with_precision(&self.value, 4)?
                };
                let x = &self.account;
                let account = Account {
                    hidden: x.hidden,
                    default_expense: !x.hidden && x.default_expense,
                    default_income: !x.hidden && x.default_income,
                    bank: x.bank.trim().into(),
                    note: x.note.trim().into(),
                    last_four: x.last_four.trim().into(),
                    credit_limit: if x.credit.trim().is_empty() {
                        0
                    } else {
                        value_with_precision(&x.credit, 4)?
                    },
                    billing_day: AccountEdit::day(&x.bill)?,
                    payment_due_day: AccountEdit::day(&x.due)?,
                    name: name.into(),
                    icon,
                    currency: code,
                    opening,
                    kind: self.account_kind,
                    color: self.color,
                };
                for other in &mut book.accounts {
                    if account.default_expense {
                        other.default_expense = false;
                    }
                    if account.default_income {
                        other.default_income = false;
                    }
                }
                if let Some(i) = index {
                    let old = book.accounts.get(*i).ok_or(CHANGED)?.clone();
                    require(
                        self.count == 0 || old.currency == account.currency,
                        "已有流水或计划，不能更换账户币种。",
                    )?;
                    for row in book.entries_mut() {
                        if row.account == old.name {
                            row.account = name.into();
                        }
                        if row.to_account == old.name {
                            row.to_account = name.into();
                        }
                    }
                    if account.hidden {
                        for p in book.plans.iter_mut().filter(|p| p.template.uses(name)) {
                            p.enabled = false;
                        }
                    }
                    book.accounts[*i] = account;
                } else {
                    book.accounts.push(account);
                }
            }
            Target::Reconcile(i) => {
                let a = book.accounts.get(*i).ok_or(CHANGED)?;
                let diff =
                    value_with_precision(&self.value, local::places(self.original, &a.currency))?
                        - self.original;
                require(diff != 0, "实际余额与账面一致，无需调整。")?;
                if self.account.adjust_opening {
                    book.accounts[*i].opening += diff;
                    return book.validate();
                }
                let row = Row {
                    id: local::id(),
                    kind: if diff > 0 {
                        Kind::Income
                    } else {
                        Kind::Expense
                    },
                    amount: diff.abs(),
                    currency: a.currency.clone(),
                    native: Some(book.convert(diff.abs(), &a.currency)?),
                    at: Utc::now(),
                    category: "余额调整".into(),
                    account: a.name.clone(),
                    to_account: String::new(),
                    to_currency: String::new(),
                    to_amount: None,
                    note: "账户对账".into(),
                    tags: vec![],
                    no_stats: true,
                    no_budget: true,
                };
                book.save(row, false)?;
            }
            Target::DeleteAccount(i) => {
                let a = book.accounts.get(*i).ok_or(CHANGED)?;
                require(
                    !book.references().any(|r| r.uses(&a.name)),
                    "账户还有流水或周期计划，不能删除。",
                )?;
                book.accounts.remove(*i);
            }
            Target::Category(index) => {
                require(local::valid_name(name), "请输入分类名称。")?;
                let item = Category {
                    kind: self.kind,
                    name: name.into(),
                    icon,
                    color: self.color,
                    parent: self.group.clone(),
                };
                if let Some(i) = index {
                    let old = book.categories.get(*i).ok_or(CHANGED)?.clone();
                    require(old.kind == self.kind, CHANGED)?;
                    book.rename_category(&old, name)?;
                    book.categories[*i] = item;
                } else {
                    book.categories.push(item);
                }
            }
            Target::MoveCategory(i) => {
                let old = book.categories.get(*i).ok_or(CHANGED)?.clone();
                let dest = book
                    .category(old.kind, &self.group)
                    .ok_or("请选择要合并到的分类。")?;
                require(
                    old.name != dest.name && dest.parent != old.name,
                    "不能合并到原分类或自己的子分类。",
                )?;
                book.rename_category(&old, &self.group)?;
                book.categories.remove(*i);
            }
            Target::DeleteCategory(i) => {
                let old = book.categories.get(*i).ok_or(CHANGED)?;
                require(
                    self.count == 0
                        && !book
                            .categories
                            .iter()
                            .any(|c| c.kind == old.kind && c.parent == old.name)
                        && (old.kind != Kind::Expense || !book.limits.contains_key(&old.name)),
                    "该分类仍有子类、流水、预算或计划。请先合并或迁移。",
                )?;
                book.categories.remove(*i);
            }
            Target::Tag(index) => {
                require(local::valid_name(name), "请输入标签名称。")?;
                let tag = Label {
                    name: name.into(),
                    color: self.color,
                };
                if let Some(i) = index {
                    let old = book.tags.get(*i).ok_or(CHANGED)?.name.clone();
                    for row in book.entries_mut() {
                        for t in &mut row.tags {
                            if *t == old {
                                *t = name.into();
                            }
                        }
                    }
                    book.tags[*i] = tag;
                } else {
                    book.tags.push(tag);
                }
            }
            Target::DeleteTag(i) => {
                let old = book.tags.get(*i).ok_or(CHANGED)?.name.clone();
                for row in book.entries_mut() {
                    row.tags.retain(|s| s != &old);
                }
                book.tags.remove(*i);
            }
            Target::DeletePlan(i) => {
                require(*i < book.plans.len(), CHANGED)?;
                let removed = book.plans.remove(*i);
                book.plan_conflicts.remove(&removed.id);
            }
            Target::Cap(_) => {
                let cap = if self.value.trim().is_empty() {
                    None
                } else {
                    let amount = value_with_precision(&self.value, 4)?;
                    require(amount > 0, "预算必须大于零。")?;
                    Some(amount)
                };
                if name.is_empty() {
                    book.budget = cap;
                } else if let Some(amount) = cap {
                    book.limits.insert(name.to_string(), amount);
                } else {
                    book.limits.remove(name);
                }
            }
            Target::Batch(delete) => {
                require(selected.len() == self.count && self.count > 0, CHANGED)?;
                let before = book.rows.len();
                if *delete {
                    book.rows.retain(|r| !selected.contains(&r.id));
                    book.receipts.retain(|key, _| !selected.contains(key));
                    require(before - book.rows.len() == self.count, CHANGED)?;
                } else {
                    require(
                        book.category(self.kind, &self.group).is_some(),
                        "请先选择新的分类。",
                    )?;
                    let mut n = 0;
                    for row in book.rows.iter_mut().filter(|r| selected.contains(&r.id)) {
                        require(row.kind == self.kind && row.kind != Kind::Transfer, CHANGED)?;
                        row.category.clone_from(&self.group);
                        n += 1;
                    }
                    require(n == self.count, CHANGED)?;
                }
            }
            Target::DeleteBook => return Err(CHANGED),
        }
        Ok(())
    }
}

impl LocalBook {
    pub fn empty_for_currency(&self) -> bool {
        self.rows.is_empty()
            && self.accounts.is_empty()
            && self.plans.is_empty()
            && self.rates.is_empty()
            && self.budget.is_none()
            && self.limits.is_empty()
    }

    fn entries_mut(&mut self) -> impl Iterator<Item = &mut Row> {
        self.rows
            .iter_mut()
            .chain(self.plans.iter_mut().map(|p| &mut p.template))
    }

    fn rename_category(&mut self, old: &Category, new: &str) -> Result<()> {
        if old.name == new {
            return Ok(());
        }
        for item in self
            .entries_mut()
            .filter(|r| r.kind == old.kind && r.category == old.name)
        {
            item.category = new.into();
        }
        for child in self
            .categories
            .iter_mut()
            .filter(|c| c.kind == old.kind && c.parent == old.name)
        {
            child.parent = new.into();
        }
        if old.kind == Kind::Expense {
            if let Some(cap) = self.limits.remove(&old.name) {
                require(
                    !self.limits.contains_key(new),
                    "两项均有分类预算，请先清除其中一项。",
                )?;
                self.limits.insert(new.into(), cap);
            }
        }
        Ok(())
    }
}

fn process_due(
    store: &mut Store,
    active: &mut LocalBook,
    library: &mut Library,
) -> Result<Option<&'static str>> {
    let now = Utc::now();
    let mut posted = 0;
    let mut matched = 0;
    let mut paused = 0;
    let mut remind = false;
    let mut credit = false;
    for book in std::iter::once(&mut *active).chain(&mut library.others) {
        if !book.plans.is_empty() {
            let due = book.due(now, 366)?;
            posted += due.posted;
            matched += due.matched;
            paused += due.paused;
        }
        remind |= book.reminder(now);
        credit |= book.card_reminder(now);
    }
    if posted == 0 && matched == 0 && paused == 0 && !remind && !credit {
        return Ok(None);
    }
    vault::save_library(store, active, library)?;
    if paused > 0 {
        return Ok(Some(if credit {
            "有周期流水冲突，相关计划已暂停。请核对周期计划及临近还款的信用卡。"
        } else {
            "已有同一期流水但内容不同或存在多份，仅暂停相关计划。请到周期计划核对。"
        }));
    }
    if credit {
        return Ok(Some(if posted > 0 {
            "已补记周期流水，有信用卡临近还款日，请核对账单。"
        } else if remind {
            "今天还有未记账的账本，有信用卡临近还款日，请核对。"
        } else {
            "有信用卡临近还款日，请到资产页核对账单。"
        }));
    }
    Ok(Some(match (posted != 0, remind) {
        (true, true) => "本机已补记周期流水，另有账本今天尚未记账。",
        (true, false) => "已按本机周期计划记入到期流水。",
        (false, true) => "今天还有账本尚未记账，记得核对收支。",
        (false, false) => "已核对已有周期流水并推进计划，未重复入账。",
    }))
}

/// Called only while the host has the module enabled and no interactive session is open.
pub(crate) fn background(store: &mut Store) -> Result<Option<&'static str>> {
    if !store.enabled("ledger") {
        return Ok(None);
    }
    let (mut book, mut shelf) = vault::load_library(store)?;
    process_due(store, &mut book, &mut shelf)
}

impl Ledger {
    pub(super) fn clock(&mut self, cx: &mut Host<'_>, ctx: &egui::Context) {
        if self.locked
            || self.worker.is_some()
            || self.sheet != Sheet::Main
            || !cx.store.enabled("ledger")
            || self.loaded.is_none()
        {
            return;
        }
        if self.desk.suggested.is_some() && self.current().is_ok_and(|v| v.context.is_none()) {
            self.open_expense();
            return;
        }
        let wait = std::time::Duration::from_secs(60);
        ctx.request_repaint_after(wait);
        if self.desk.reminder_tick.is_some_and(|t| t.elapsed() < wait) {
            return;
        }
        self.desk.reminder_tick = Some(std::time::Instant::now());
        if !std::iter::once(&self.local)
            .chain(&self.library.others)
            .any(|b| {
                b.remind_at.is_some() || b.card_lead.is_some() || b.plans.iter().any(|p| p.enabled)
            })
        {
            return;
        }
        match self.process_plans(cx.store) {
            Ok(Some(notice)) => cx.notice = Some(notice.to_owned()),
            Ok(None) => {}
            Err(e) => self.error = Some(e),
        }
    }

    fn process_plans(&mut self, store: &mut Store) -> Result<Option<&'static str>> {
        let mut book = self.local.clone();
        let mut library = self.library.clone();
        let notice = process_due(store, &mut book, &mut library)?;
        if notice.is_some() {
            self.local = book;
            self.library = library;
            if let Some(q) = self
                .loaded
                .as_ref()
                .filter(|v| v.context.is_none())
                .map(|v| v.query.clone())
            {
                self.show_local(q)?;
            }
        }
        Ok(notice)
    }

    pub(super) fn prefill_expense(
        &mut self,
        category: &str,
        note: &str,
        due: Option<NaiveDate>,
        repeat: bool,
    ) {
        self.desk.suggested = Some(Suggested {
            repeat,
            category: category.chars().take(64).collect(),
            note: note.chars().take(300).collect(),
            due,
        });
        if self.ready
            && !self.locked
            && self.worker.is_none()
            && self.current().is_ok_and(|v| v.context.is_none())
        {
            self.open_expense();
        }
    }

    fn open_expense(&mut self) {
        if self.local.private {
            self.desk.suggested = None;
            self.status = Some("请先显示本机账本，再记录续费。");
            return;
        }
        if let Some(suggestion) = self.desk.suggested.take() {
            self.exchange = Default::default();
            let mut draft = Draft::new(Zone::Local);
            draft.note = suggestion.note;
            draft.category = suggestion.category;
            if let Some(date) = suggestion.due {
                draft.at = format!("{date} 09:00");
            }
            self.form.entry = Entry {
                repeat: suggestion.repeat,
                ..Entry::new(&self.local)
            };
            self.form.entry.apply_default(&mut draft, &self.local);
            self.form.draft = Some(draft);
            self.sheet = Sheet::Edit;
        }
    }

    pub(super) fn restore_book(
        &mut self,
        store: &mut Store,
        mut local: LocalBook,
        name: String,
    ) -> Result<()> {
        require(self.current()?.context.is_none(), DENIED)?;
        local.name = name.trim().to_string();
        local.id = local::id();
        local.card_lead = None;
        local.card_notified_on = None;
        for plan in &mut local.plans {
            plan.enabled = false;
        }
        local.adopt_labels()?;
        local.validate()?;
        let mut next = self.library.clone();
        next.others.push(self.local.clone());
        self.install_book(store, local, next)
    }

    pub(super) fn install_book(
        &mut self,
        store: &mut Store,
        book: LocalBook,
        library: Library,
    ) -> Result<()> {
        let view = Loaded::local(&book, Query::default())?;
        vault::save_library(store, &book, &library)?;
        self.desk = Desk::default();
        self.exchange = Default::default();
        self.local = book;
        self.library = library;
        self.set_view(Box::new(view));
        Ok(())
    }

    pub(super) fn post_local(&mut self, store: &mut Store, row: Row) -> Result<()> {
        let d = self.form.draft.as_ref().ok_or(CHANGED)?;
        let entry = &self.form.entry;
        let mut local = self.local.clone();
        if entry.repeat {
            require(d.editing.is_none(), CHANGED)?;
            entry.save_plan(&mut local, row)?;
            if let Some(id) = &entry.plan {
                local.plan_conflicts.remove(id);
            }
            let due = local.due(Utc::now(), 366)?;
            self.save_local(store, local, Query::default())?;
            self.desk.panel = Panel::Plans;
            self.status = Some(if due.paused > 0 {
                "已有同一期流水但内容不同或存在多份，仅暂停相关计划。请核对后再恢复。"
            } else if due.posted > 0 {
                "已保存计划并记入到期流水。"
            } else if due.matched > 0 {
                "已保存计划并核对已有流水，未重复入账。"
            } else {
                "已保存周期计划。"
            });
            return Ok(());
        }
        let month = period(Zone::Local, row.at, local.first);
        let key = row.id.clone();
        let next = entry.keep_writing.then(|| {
            let (mut draft, mut extra) = Entry::edit(&local, &row, true);
            draft.amount.clear();
            draft.note.clear();
            extra.to_amount.clear();
            extra.to_rate.clear();
            (draft, extra)
        });
        local.save(row, d.editing.is_some())?;
        if let Some(pic) = &entry.receipt {
            local.receipts.insert(key, pic.clone());
        } else {
            local.receipts.remove(&key);
        }
        self.save_local(
            store,
            local,
            Query {
                month: Some(month),
                ..Default::default()
            },
        )?;
        self.desk.panel = Panel::Overview;
        let overspent = self.current().is_ok_and(|v| {
            self.local
                .profile(v.window)
                .budgets
                .iter()
                .any(|item| item.spent > item.amount)
        });
        self.status = Some(if overspent {
            "已保存。本期存在超支预算，请在预算页核对。"
        } else {
            "已保存到本机账本。"
        });
        if let Some((draft, extra)) = next {
            self.form.draft = Some(draft);
            self.form.entry = extra;
            self.sheet = Sheet::Edit;
        }
        Ok(())
    }

    pub(super) fn command(
        &mut self,
        ctx: &egui::Context,
        store: &mut Store,
        cmd: Command,
    ) -> Result<()> {
        require(self.current()?.context.is_none(), DENIED)?;
        let query = self.current()?.query.clone();
        match cmd {
            Command::Open(panel) => {
                let mut q = query;
                q.tab = panel.tab();
                if q.tab == Tab::Flow {
                    q.filter = self.desk.filter.clone();
                }
                self.show_local(q)?;
                self.desk.panel = panel;
            }
            Command::InspectAccount(name) => self.desk.wealth.focus(&name),
            Command::ExchangeRates(change) => {
                require(!self.local.private && !self.synthetic, DENIED)?;
                let updated = change.apply(&self.local)?;
                self.save_local(store, updated, query)?;
                self.status = Some("已按选择更新资产汇率，历史流水折算金额未变。");
            }
            Command::Repay(i) => {
                let card = self.local.accounts.get(i).ok_or(CHANGED)?;
                require(
                    !card.hidden && card.kind == 4 && !self.local.private,
                    DENIED,
                )?;
                let owed = -self
                    .local
                    .balances(Some(Zone::Local.show(Utc::now()).date()))
                    .get(i)
                    .ok_or(CHANGED)?
                    .amount;
                require(owed > 0, "此账户当前无待还款。")?;
                let source = self
                    .local
                    .accounts
                    .iter()
                    .filter(|acc| {
                        !acc.hidden && acc.currency == card.currency && acc.name != card.name
                    })
                    .filter(|acc| !matches!(acc.kind, 4 | 5 | 7))
                    .min_by_key(|acc| !acc.default_expense);
                let mut draft = Draft::new(Zone::Local);
                draft.kind = Kind::Transfer;
                draft.amount = number(owed, local::places(owed, &card.currency));
                draft.note = "信用卡还款".into();
                if let Some(acc) = source {
                    draft.account.clone_from(&acc.name);
                }
                let mut entry = Entry::new(&self.local);
                entry.to.clone_from(&card.name);
                entry.currency.clone_from(&card.currency);
                entry.to_currency.clone_from(&card.currency);
                entry.imported_digits = local::places(owed, &card.currency);
                self.form.draft = Some(draft);
                self.form.entry = entry;
                self.sheet = Sheet::Edit;
                self.status =
                    Some("按当前欠款预填，请核对转出账户和实际还款金额。仅记账，不执行付款。");
            }
            Command::QuickExpense(category) => {
                require(
                    self.local.category(Kind::Expense, &category).is_some(),
                    CHANGED,
                )?;
                let mut draft = Draft::new(Zone::Local);
                draft.category = category;
                self.form.entry = Entry::new(&self.local);
                self.form.entry.apply_default(&mut draft, &self.local);
                self.form.draft = Some(draft);
                self.sheet = Sheet::Edit;
            }
            Command::SummaryStyle(style) => {
                let mut next = self.local.clone();
                next.summary_style = style;
                self.save_local(store, next, query)?;
            }
            Command::Exchange => self.sheet = Sheet::Exchange,
            Command::SelectBook(key) => {
                if self.local.id == key {
                    return Ok(());
                }
                let mut book = self.local.clone();
                let mut shelf = self.library.clone();
                shelf.switch(&mut book, &key)?;
                self.install_book(store, book, shelf)?;
            }
            Command::Pin(key) => {
                let mut shelf = self.library.clone();
                shelf.pinned = key;
                vault::save_library(store, &self.local, &shelf)?;
                self.library = shelf;
                self.status = Some("已保存启动时的账本选择。");
            }
            Command::Start(target) => {
                let mut editor = Editor::for_target(target, self)?;
                if matches!(editor.target, Target::Book) {
                    editor.create_book = true;
                    editor.name.clear();
                    editor.icon.clear();
                }
                self.desk.editor = Some(editor);
                self.desk.confirm = false;
                self.sheet = Sheet::Manage;
            }
            Command::RenameBook => {
                self.desk.editor = Some(Editor::for_target(Target::Book, self)?);
                self.sheet = Sheet::Manage;
            }
            Command::Commit => {
                require(self.sheet == Sheet::Manage, CHANGED)?;
                let e = self.desk.editor.as_ref().ok_or(CHANGED)?;
                require(
                    !e.needs_confirmation() || self.desk.confirm,
                    "请先核对变更范围。",
                )?;
                if e.create_book {
                    let mut book = LocalBook::default();
                    e.update(&mut book, &self.desk.selected)?;
                    let name = book.name.clone();
                    self.restore_book(store, book, name)?;
                } else if matches!(e.target, Target::DeleteBook) {
                    require(
                        self.desk.confirm && e.name.trim() == self.local.name,
                        "请核对并输入本机账本全名。",
                    )?;
                    let mut library = self.library.clone();
                    if library.pinned == self.local.id {
                        library.pinned.clear();
                    }
                    let replacement = library.others.pop().ok_or("请至少保留一个本机账本。")?;
                    self.install_book(store, replacement, library)?;
                } else {
                    let mut changed = self.local.clone();
                    e.update(&mut changed, &self.desk.selected)?;
                    self.save_local(store, changed, query)?;
                }
                self.status = Some("本机资料已更新。");
            }
            Command::CreatePlan => {
                let mut draft = Draft::new(Zone::Local);
                self.form.entry = Entry {
                    repeat: true,
                    ..Entry::new(&self.local)
                };
                self.form.entry.apply_default(&mut draft, &self.local);
                self.form.draft = Some(draft);
                self.sheet = Sheet::Edit;
            }
            Command::EditPlan(i) => {
                let plan = self.local.plans.get(i).ok_or(CHANGED)?;
                let (mut draft, mut extra) = Entry::edit(&self.local, &plan.template, true);
                draft.at = format!("{} {}", plan.scheduled_day().ok_or(WHEN)?, plan.clock);
                extra.until = plan.until.map(|d| d.to_string()).unwrap_or_default();
                extra.plan = Some(plan.id.clone());
                extra.repeat = true;
                extra.cycle = plan.cycle;
                extra.interval = plan.interval.to_string();
                self.form.draft = Some(draft);
                self.form.entry = extra;
                self.sheet = Sheet::Edit;
            }
            Command::PostDue => {
                self.status = self.process_plans(store)?.or(Some("没有到期的周期流水。"));
            }
            Command::Duplicate(key) => {
                let row = self
                    .local
                    .rows
                    .iter()
                    .find(|r| r.id == key)
                    .ok_or(CHANGED)?;
                let (draft, extra) = Entry::edit(&self.local, row, true);
                self.form.draft = Some(draft);
                self.form.entry = extra;
                self.sheet = Sheet::Edit;
            }
            Command::Row(key) => {
                let row = self
                    .local
                    .rows
                    .iter()
                    .find(|r| r.id == key)
                    .ok_or(CHANGED)?
                    .clone();
                self.form.row = Some(row);
                self.form.entry = Entry::default();
                self.sheet = Sheet::Detail;
            }
            Command::Copy => {
                let row = self.form.row.as_ref().ok_or(CHANGED)?;
                let (draft, extra) = Entry::edit(&self.local, row, true);
                self.form.draft = Some(draft);
                self.form.entry = extra;
                self.sheet = Sheet::Edit;
            }
            Command::Continue => {
                require(self.sheet == Sheet::Preview, CHANGED)?;
                self.form.entry.keep_writing = true;
                if let Err(error) = self.confirm(ctx, store) {
                    self.form.entry.keep_writing = false;
                    return Err(error);
                }
            }
            Command::PickPicture => {
                require(!self.synthetic && self.sheet == Sheet::Edit, DENIED)?;
                let entry = &mut self.form.entry;
                let count = entry.receipt.as_ref().map_or(0, Receipt::count);
                let images = Receipt::pick(9usize.saturating_sub(count))?;
                if !images.is_empty() {
                    entry.picture_index = count;
                    entry.preview = None;
                    for pic in images {
                        if let Some(group) = &mut entry.receipt {
                            group.extra.push(pic);
                        } else {
                            entry.receipt = Some(pic);
                        }
                    }
                }
            }
            Command::RemovePicture => {
                require(self.sheet == Sheet::Edit, DENIED)?;
                let entry = &mut self.form.entry;
                let group = entry.receipt.as_mut().ok_or(CHANGED)?;
                let count = group.count();
                require(entry.picture_index < count, CHANGED)?;
                if count == 1 {
                    entry.receipt = None;
                } else if entry.picture_index == 0 {
                    let mut first = group.extra.remove(0);
                    first.extra = std::mem::take(&mut group.extra);
                    entry.receipt = Some(first);
                } else {
                    group.extra.remove(entry.picture_index - 1);
                }
                entry.picture_index = entry.picture_index.min(count.saturating_sub(2));
                entry.preview = None;
            }
            op @ (Command::Picture | Command::SelectPicture(_)) => {
                let index = if let Command::SelectPicture(i) = op {
                    i
                } else {
                    self.form.entry.picture_index
                };
                if matches!(op, Command::Picture) && self.form.entry.preview.is_some() {
                    self.form.entry.preview = None;
                } else {
                    let pic = if self.sheet == Sheet::Detail {
                        self.local
                            .receipts
                            .get(&self.form.row.as_ref().ok_or(CHANGED)?.id)
                    } else {
                        self.form.entry.receipt.as_ref()
                    }
                    .ok_or(CHANGED)?;
                    let image = pic.images().nth(index).ok_or(CHANGED)?.image(ctx)?;
                    self.form.entry.preview = Some(image);
                    self.form.entry.picture_index = index;
                }
            }
            operation => {
                let mut book = self.local.clone();
                match operation {
                    Command::Privacy => book.private = !book.private,
                    Command::Pause(i) => {
                        let plan = book.plans.get_mut(i).ok_or(CHANGED)?;
                        if plan.enabled {
                            plan.enabled = false;
                        } else {
                            require(
                                !book
                                    .accounts
                                    .iter()
                                    .any(|a| a.hidden && plan.template.uses(&a.name)),
                                "请先恢复关联账户，或改用其他账户。",
                            )?;
                            // A resumed plan starts at its next non-past occurrence.
                            let now = Utc::now();
                            let today = Zone::Local.show(now).date();
                            let days = (today - plan.anchor).num_days().max(0) as u32;
                            let months = (12 * (today.year() - plan.anchor.year())
                                + today.month() as i32
                                - plan.anchor.month() as i32)
                                .max(0) as u32;
                            plan.index = plan.index.max(
                                match plan.cycle {
                                    0 => days,
                                    1 => days / 7,
                                    2 => months,
                                    _ => months / 12,
                                } / plan.interval,
                            );
                            require(
                                plan.next().is_some(),
                                "计划已结束，请先修改下次入账或结束日期。",
                            )?;
                            if plan.occurrence()? < now {
                                plan.index = plan.index.checked_add(1).ok_or(WHEN)?;
                            }
                            require(
                                plan.next().is_some(),
                                "计划已结束，请先修改下次入账或结束日期。",
                            )?;
                            plan.enabled = true;
                            book.plan_conflicts.remove(&plan.id);
                        }
                    }
                    Command::Cards(cards) => book.cards = cards,
                    Command::MoveAccount(i, j) => {
                        require(i < book.accounts.len() && j < book.accounts.len(), CHANGED)?;
                        book.accounts.swap(i, j);
                    }
                    Command::MoveCategory(i, j) => {
                        require(
                            i < book.categories.len() && j < book.categories.len(),
                            CHANGED,
                        )?;
                        let item = book.categories.remove(i);
                        book.categories.insert(j, item);
                    }
                    _ => return Err(CHANGED),
                }
                self.save_local(store, book, query)?;
            }
        }
        Ok(())
    }
}
