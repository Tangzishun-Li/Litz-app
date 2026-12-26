use super::*;
use local::{Account, Category};
use sha2::{Digest, Sha256};

#[derive(Default)]
pub(super) struct Fields {
    pub account: String,
    pub clear_account: bool,
    pub incoming: String,
    pub category: String,
    pub tags: BTreeSet<String>,
    pub tag_mode: u8,
    pub note: String,
    pub note_mode: u8,
    pub stats: Option<bool>,
    pub budget: Option<bool>,
    pub copy_receipts: bool,
    pub date: String,
    pub plans: bool,
    pub children: bool,
    pub first: String,
    pub last: String,
    pub target: String,
    pub accounts: BTreeMap<String, String>,
    pub categories: BTreeMap<String, String>,
}

pub(super) struct Changes {
    pub task: TaskKind,
    pub ids: BTreeSet<String>,
    pub facet: Option<Facet>,
    pub fields: Fields,
    pub kinds: Option<Kind>,
    pub has_transfers: bool,
    pub accounts: BTreeMap<String, String>,
    pub categories: Vec<Category>,
}

#[derive(PartialEq, Eq)]
pub(super) struct Review {
    pub title: String,
    pub done: &'static str,
    pub notes: Vec<String>,
    pub rows: Vec<String>,
    pub warnings: Vec<String>,
    snapshot: Vec<u8>,
}

pub(super) struct Prepared {
    pub book: LocalBook,
    pub shelf: Option<Library>,
    pub review: Review,
}

fn describe(r: &Row) -> String {
    let mut parts = vec![
        Zone::Local
            .show(r.at)
            .format("%Y-%m-%d %H:%M:%S")
            .to_string(),
        format!("{} {}", r.kind.label(), r.amount_label()),
    ];
    if r.kind != Kind::Transfer {
        parts.push(r.category_label().to_owned());
    }
    if !r.account.is_empty() {
        parts.push(r.account_label());
    }
    if !r.tags.is_empty() {
        parts.push(format!("#{}", r.tags.join(" #")));
    }
    if !r.note.is_empty() {
        parts.push(r.note.clone());
    }
    if r.kind != Kind::Transfer {
        if r.no_stats {
            parts.push("不计统计".into());
        }
        if r.no_budget {
            parts.push("不计预算".into());
        }
    }
    parts.join("  ·  ")
}

fn period(raw: &str) -> Result<Option<NaiveDate>> {
    if raw.trim().is_empty() {
        Ok(None)
    } else {
        local::day(raw).map(Some)
    }
}

fn audit(before: &LocalBook, after: &LocalBook, review: &mut Review) {
    let old: BTreeMap<_, _> = before
        .balances(None)
        .into_iter()
        .map(|a| (a.id, a.amount))
        .collect();
    for account in after.balances(None) {
        let prior = old.get(&account.id).copied().unwrap_or_default();
        if prior != account.amount {
            review.notes.push(format!(
                "{} · {}  {} → {}",
                after.name,
                account.label,
                money(prior, &account.currency),
                money(account.amount, &account.currency)
            ));
        }
    }
    let counted = |b: &LocalBook| {
        let mut total = [0_i128; 3];
        for r in &b.rows {
            if r.kind == Kind::Transfer {
                continue;
            }
            let n = r.base(&b.currency);
            if !r.no_stats {
                total[if r.kind == Kind::Expense { 1 } else { 0 }] += n;
            }
            if r.kind == Kind::Expense && !r.no_budget {
                total[2] += n;
            }
        }
        total
    };
    let (prior, next) = (counted(before), counted(after));
    for (i, key) in ["收入", "支出", "计入预算支出"].iter().enumerate() {
        if prior[i] != next[i] {
            review.notes.push(format!(
                "{} · 全部账期{key}  {} → {}",
                after.name,
                money(prior[i], &after.currency),
                money(next[i], &after.currency)
            ));
        }
    }
}

pub(super) fn key(cat: &Category) -> String {
    format!("{}:{}", cat.kind.label(), cat.name)
}

impl Changes {
    pub fn batch(book: &LocalBook, task: TaskKind, ids: BTreeSet<String>) -> Result<Self> {
        let mut accounts = BTreeMap::new();
        let mut cats = BTreeSet::new();
        let mut kinds = None;
        let mut has_transfers = false;
        let mut count = 0;
        for r in book.rows.iter().filter(|r| ids.contains(&r.id)) {
            has_transfers |= r.kind == Kind::Transfer;
            if count == 0 {
                kinds = Some(r.kind);
            }
            if kinds != Some(r.kind) {
                kinds = None;
            }
            count += 1;
            if !r.account.is_empty() {
                accounts.insert(r.account.clone(), r.currency.clone());
            }
            if !r.to_account.is_empty() {
                accounts.insert(r.to_account.clone(), r.received_currency().to_owned());
            }
            if r.kind != Kind::Transfer && !r.category.is_empty() {
                cats.insert(format!("{}:{}", r.kind.label(), r.category));
            }
        }
        require(count != 0 && count == ids.len(), CHANGED)?;
        let categories = book
            .categories
            .iter()
            .filter(|c| cats.contains(&key(c)))
            .cloned()
            .collect();
        Ok(Self {
            task,
            ids,
            facet: None,
            fields: Fields::default(),
            kinds,
            has_transfers,
            accounts,
            categories,
        })
    }

    pub fn migration(source: Facet) -> Self {
        Self {
            task: TaskKind::Edit,
            ids: BTreeSet::new(),
            facet: Some(source),
            fields: Fields::default(),
            kinds: None,
            has_transfers: false,
            accounts: BTreeMap::new(),
            categories: Vec::new(),
        }
    }

    pub fn prepare(&self, source: &LocalBook, shelf: &Library) -> Result<Prepared> {
        let target = if self.task == TaskKind::Move {
            let dest = shelf
                .others
                .iter()
                .find(|d| d.id == self.fields.target)
                .ok_or("请先选择目标账本。")?;
            require(
                source.id != dest.id && !dest.private && source.currency == dest.currency,
                "只能在已显示且本位币相同的本机账本间移动。",
            )?;
            Some(dest)
        } else {
            None
        };
        // Include plans, attachments and dictionaries in the snapshot. Never apply a preview to a different ledger.
        let bytes = serde_json::to_vec(&(source, target)).map_err(|_| STORAGE)?;
        let snapshot = Sha256::digest(&bytes).to_vec();
        drop(bytes);
        let mut book = source.clone();
        let mut review = Review {
            title: String::new(),
            done: "已保存批量修改。",
            rows: Vec::new(),
            notes: Vec::new(),
            warnings: Vec::new(),
            snapshot,
        };
        let mut next_shelf = None;
        if let Some(facet) = &self.facet {
            self.migrate(source, &mut book, facet, &mut review)?;
        } else {
            let rows: Vec<_> = source
                .rows
                .iter()
                .filter(|r| self.ids.contains(&r.id))
                .collect();
            require(!rows.is_empty() && rows.len() == self.ids.len(), CHANGED)?;
            match self.task {
                TaskKind::Edit => self.edit(source, &mut book, &mut review)?,
                TaskKind::Copy => self.copy(source, &mut book, rows, &mut review)?,
                TaskKind::Move => {
                    let dest = target.ok_or(CHANGED)?;
                    let mut library = shelf.clone();
                    let changed = library
                        .others
                        .iter_mut()
                        .find(|b| b.id == dest.id)
                        .ok_or(CHANGED)?;
                    self.relocate(source, &mut book, changed, rows, &mut review)?;
                    audit(dest, changed, &mut review);
                    next_shelf = Some(library);
                }
            }
        }
        require(!review.rows.is_empty(), "没有符合条件或需要修改的记录。")?;
        book.adopt_labels()?;
        if let Some(library) = &next_shelf {
            library.validate(&book)?;
        } else {
            book.validate()?;
        }
        audit(source, &book, &mut review);
        Ok(Prepared {
            book,
            shelf: next_shelf,
            review,
        })
    }

    fn edit(&self, source: &LocalBook, book: &mut LocalBook, review: &mut Review) -> Result<()> {
        let f = &self.fields;
        require(!f.clear_account || f.account.is_empty(), CHANGED)?;
        let lookup = |name: &str| {
            source
                .account(name)
                .filter(|a| !a.hidden)
                .ok_or("所选账户不存在或已隐藏。")
        };
        if !f.account.is_empty() {
            lookup(&f.account)?;
        }
        if !f.incoming.is_empty() {
            lookup(&f.incoming)?;
        }
        let mut plans_excluded = false;
        for r in book.rows.iter_mut().filter(|r| self.ids.contains(&r.id)) {
            let before = describe(r);
            if !f.account.is_empty() {
                require(
                    lookup(&f.account)?.currency == r.currency,
                    "所选流水与新账户币种不同，请按原币分批修改。",
                )?;
                r.account.clone_from(&f.account);
            }
            if f.clear_account {
                require(r.kind != Kind::Transfer, "转账必须保留两端账户。")?;
                r.account.clear();
            }
            if !f.incoming.is_empty() {
                require(
                    r.kind == Kind::Transfer
                        && lookup(&f.incoming)?.currency == r.received_currency(),
                    "请只选择转入币种相同的转账。",
                )?;
                r.to_account.clone_from(&f.incoming);
            }
            if !f.category.is_empty() {
                require(
                    r.kind != Kind::Transfer && source.category(r.kind, &f.category).is_some(),
                    "请选择同类型分类。",
                )?;
                r.category.clone_from(&f.category);
            }
            if let Some(want) = f.stats {
                require(r.kind != Kind::Transfer, "转账不参与收支统计，请分批修改。")?;
                r.no_stats = !want;
            }
            if let Some(want) = f.budget {
                require(r.kind == Kind::Expense, "只有支出参与预算，请分批修改。")?;
                r.no_budget = !want;
            }
            match f.tag_mode {
                1 => {
                    for name in &f.tags {
                        if !r.tags.contains(name) {
                            r.tags.push(name.clone());
                        }
                    }
                }
                2 => r.tags.retain(|t| !f.tags.contains(t)),
                3 => {
                    require(!f.tags.is_empty(), "请指定新标签，或选择清空。")?;
                    r.tags = f.tags.iter().cloned().collect();
                }
                4 => r.tags.clear(),
                _ => {}
            }
            match f.note_mode {
                1 | 2 => {
                    require(!f.note.trim().is_empty(), "请填写备注，或选择清空。")?;
                    if f.note_mode == 1 {
                        r.note.clear();
                    }
                    if !r.note.is_empty() {
                        r.note.push(' ');
                    }
                    r.note.push_str(f.note.trim());
                    require(
                        r.note.encode_utf16().count() <= 1024,
                        "合并备注超过 1024 字，请缩短内容。",
                    )?;
                }
                3 => r.note.clear(),
                _ => {}
            }
            let after = describe(r);
            if before != after {
                review.rows.push(format!("{before}\n改为  {after}"));
                plans_excluded |= r.id.starts_with("plan-");
            }
        }
        if plans_excluded {
            review
                .notes
                .push("仅更新已入账流水，后续周期计划保持原样。".into());
        }
        review.title = format!(
            "{} · 修改 {} 笔，跳过 {} 笔未变化流水",
            source.name,
            review.rows.len(),
            self.ids.len() - review.rows.len()
        );
        Ok(())
    }

    fn copy(
        &self,
        source: &LocalBook,
        book: &mut LocalBook,
        rows: Vec<&Row>,
        review: &mut Review,
    ) -> Result<()> {
        let date = period(&self.fields.date)?;
        let mut pictures = 0;
        for original in rows {
            require(
                !source
                    .accounts
                    .iter()
                    .any(|a| a.hidden && original.uses(&a.name)),
                "副本包含已隐藏的账户。请先恢复该账户，或移除关联的流水后再复制。",
            )?;
            let mut row = original.clone();
            row.id = local::id();
            if let Some(date) = date {
                let old = Zone::Local.show(original.at);
                use chrono::TimeZone;
                row.at = Local
                    .from_local_datetime(&date.and_time(old.time()))
                    .single()
                    .ok_or(WHEN)?
                    .to_utc();
            }
            if self.fields.copy_receipts {
                if let Some(receipt) = source.receipts.get(&original.id) {
                    book.receipts.insert(row.id.clone(), receipt.clone());
                    pictures += receipt.count();
                }
            }
            review.rows.push(describe(&row));
            book.rows.push(row);
        }
        review.title = format!("{} · 新增 {} 笔副本", source.name, review.rows.len());
        review.done = "已复制为新的本机流水。";
        review.notes.push(format!(
            "复制小票 {pictures} 张，保留原金额、折算值、标签和统计设置。"
        ));
        review
            .warnings
            .push("副本将独立影响余额、收支和预算。复制不会生成新的周期计划。".into());
        Ok(())
    }

    fn migrate(
        &self,
        source: &LocalBook,
        book: &mut LocalBook,
        facet: &Facet,
        review: &mut Review,
    ) -> Result<()> {
        let f = &self.fields;
        require(
            facet.available(source) && f.target != facet.name() && !f.target.is_empty(),
            "请选择不同的目标。",
        )?;
        let dest = match facet {
            Facet::Category(k, _) => Facet::Category(*k, f.target.clone()),
            Facet::Tag(_) => Facet::Tag(f.target.clone()),
        };
        require(dest.available(source), CHANGED)?;
        let from = period(&f.first)?;
        let until = period(&f.last)?;
        require(
            !matches!((from,until), (Some(a),Some(b)) if a > b),
            "开始日不能晚于结束日。",
        )?;
        require(
            !f.plans || (from.is_none() && until.is_none()),
            "指定日期时仅迁移已入账流水。",
        )?;
        let mut count = 0;
        let mut migrate = |row: &mut Row, rule: bool| {
            if !facet.has(source, row, f.children) {
                return;
            }
            let date = Zone::Local.show(row.at).date();
            if from.is_some_and(|d| date < d) || until.is_some_and(|d| date > d) {
                return;
            }
            let was = describe(row);
            match facet {
                Facet::Category(_, _) => row.category.clone_from(&f.target),
                Facet::Tag(old) => {
                    row.tags.retain(|t| t != old);
                    if !row.tags.contains(&f.target) {
                        row.tags.push(f.target.clone());
                    }
                }
            }
            let after = describe(row);
            if after != was {
                if !rule {
                    count += 1;
                }
                let kind = if rule { "周期计划" } else { "流水" };
                review.rows.push(format!("{kind}  {was}\n改为  {after}"));
            }
        };
        for r in &mut book.rows {
            migrate(r, false);
        }
        if f.plans {
            for p in &mut book.plans {
                migrate(&mut p.template, true);
            }
        }
        review.title = format!("{} → {}", facet.label(), dest.label());
        review.notes.push(format!(
            "迁移 {count} 笔流水、{} 项周期计划。保留原分类和标签，不迁移预算。",
            review.rows.len() - count
        ));
        review.done = "已迁移选定范围内的记录。";
        Ok(())
    }
}

fn match_key(r: &Row) -> Result<Vec<u8>> {
    serde_json::to_vec(&(
        r.at.timestamp(),
        r.kind,
        r.amount,
        &r.currency,
        &r.account,
        &r.to_account,
        r.received(),
        r.received_currency(),
        &r.note,
    ))
    .map_err(|_| STORAGE)
}

impl Changes {
    fn relocate(
        &self,
        source: &LocalBook,
        current: &mut LocalBook,
        dest: &mut LocalBook,
        rows: Vec<&Row>,
        review: &mut Review,
    ) -> Result<()> {
        let f = &self.fields;
        let mut codes = BTreeSet::new();
        let mut mapped = BTreeMap::new();
        for (origin, currency) in &self.accounts {
            let name = f
                .accounts
                .get(origin)
                .map(|n| n.trim())
                .filter(|n| !n.is_empty())
                .unwrap_or(origin.as_str());
            require(local::valid_name(name), "目标账户名称无效。")?;
            if let Some(account) = dest.account(name) {
                require(
                    !account.hidden && &account.currency == currency,
                    "目标账户已隐藏或币种冲突，请改选同币账户或输入新名称。",
                )?;
                review
                    .notes
                    .push(format!("匹配账户  {origin} → {name} · {currency}"));
            } else {
                let mut fresh = Account::simple(name.to_owned(), currency.clone());
                if let Some(old) = source.account(origin) {
                    fresh.kind = old.kind;
                    fresh.color = old.color;
                    fresh.icon.clone_from(&old.icon);
                }
                dest.accounts.push(fresh);
                review.notes.push(format!(
                    "新建账户  {origin} → {name} · {currency}，期初为零"
                ));
            }
            mapped.insert(origin.clone(), name.to_owned());
            codes.insert(currency.clone());
        }
        let mut categories = BTreeMap::new();
        for cat in &self.categories {
            let id = key(cat);
            let chosen = f.categories.get(&id).filter(|name| !name.is_empty());
            if let Some(name) = chosen {
                let target = dest.category(cat.kind, name).ok_or(CHANGED)?;
                review.notes.push(format!(
                    "指定{}分类  {} → {}",
                    cat.kind.label(),
                    cat.label(),
                    target.label()
                ));
                categories.insert(id, name.clone());
            } else {
                if let Some(target) = dest.category(cat.kind, &cat.name) {
                    require(
                        target.parent == cat.parent,
                        "同名分类层级不同，请在分类匹配中明确选择目标。",
                    )?;
                    review
                        .notes
                        .push(format!("匹配{}分类  {}", cat.kind.label(), cat.label()));
                } else {
                    if !cat.parent.is_empty() {
                        if let Some(parent) = dest.category(cat.kind, &cat.parent) {
                            require(
                                parent.parent.is_empty(),
                                "目标父分类已是子分类，请手工选择要使用的目标分类。",
                            )?;
                        } else {
                            let parent = source.category(cat.kind, &cat.parent).ok_or(CHANGED)?;
                            dest.categories.push(parent.clone());
                            review.notes.push(format!(
                                "新建{}父分类  {}",
                                cat.kind.label(),
                                parent.name
                            ));
                        }
                    }
                    dest.categories.push(cat.clone());
                    review
                        .notes
                        .push(format!("新建{}分类  {}", cat.kind.label(), cat.label()));
                }
                categories.insert(id, cat.name.clone());
            }
        }
        let mut tags = BTreeSet::new();
        for row in &rows {
            codes.insert(row.currency.clone());
            tags.extend(row.tags.iter().cloned());
        }
        for tag in tags {
            if dest.tags.iter().any(|t| t.name == tag) {
                review.notes.push(format!("匹配标签  #{tag}"));
            } else {
                dest.tags.push(
                    source
                        .tags
                        .iter()
                        .find(|t| t.name == tag)
                        .ok_or(CHANGED)?
                        .clone(),
                );
                review.notes.push(format!("新建标签  #{tag}"));
            }
        }
        for code in codes {
            if code == dest.currency {
                continue;
            }
            let rate = *source.rates.get(&code).ok_or(CHANGED)?;
            if let Some(other) = dest.rates.get(&code) {
                if *other != rate {
                    review.warnings.push(format!("目标 {code} 的资产估值使用目标汇率 {}，原账本为 {}。历史流水保留原折算金额。",number(*other,4), number(rate,4)));
                }
            } else {
                dest.rates.insert(code.clone(), rate);
                review.notes.push(format!(
                    "沿用汇率  1 {code} = {} {}",
                    number(rate, 4),
                    dest.currency
                ));
            }
        }
        let mut seen = BTreeSet::new();
        let mut duplicates = BTreeSet::new();
        for row in &dest.rows {
            seen.extend(exchange::source_keys(&row.id));
            duplicates.insert(match_key(row)?);
        }
        let mut pictures = 0;
        let mut incoming = Vec::new();
        for original in rows {
            require(
                exchange::source_keys(&original.id).all(|id| seen.insert(id)),
                "目标账本或所选流水已有同编号、同来源的订单。请先核对并取消勾选冲突项。",
            )?;
            let mut row = original.clone();
            if !row.account.is_empty() {
                row.account = mapped.get(&row.account).ok_or(CHANGED)?.clone();
            }
            if !row.to_account.is_empty() {
                row.to_account = mapped.get(&row.to_account).ok_or(CHANGED)?.clone();
                require(
                    row.account != row.to_account,
                    "转账两端不能映射到同一账户。",
                )?;
            }
            if row.kind != Kind::Transfer && !row.category.is_empty() {
                row.category = categories
                    .get(&format!("{}:{}", row.kind.label(), row.category))
                    .ok_or(CHANGED)?
                    .clone();
            }
            if !duplicates.insert(match_key(&row)?) {
                review.warnings.push(format!(
                    "目标已有相同时间、账户、金额与备注的不同编号流水，确认后会保留两笔。{}",
                    describe(&row)
                ));
            }
            if let Some(pic) = current.receipts.remove(&row.id) {
                pictures += pic.count();
                require(
                    dest.receipts.insert(row.id.clone(), pic).is_none(),
                    "目标已有同名附件。",
                )?;
            }
            review.rows.push(describe(&row));
            incoming.push(row);
        }
        current.rows.retain(|r| !self.ids.contains(&r.id));
        require(
            source.rows.len() - current.rows.len() == incoming.len(),
            CHANGED,
        )?;
        dest.rows.extend(incoming);
        dest.adopt_labels()?;
        dest.validate()?;
        review.title = format!(
            "{} → {} · 移动 {} 笔",
            source.name,
            dest.name,
            self.ids.len()
        );
        review.done = "已将流水和关联小票移动到目标账本。本次跨端连接已断开。";
        review.notes.insert(
            0,
            format!(
                "同时移动 {pictures} 张小票和流水原编号。账户期初余额、预算和周期计划留在原账本。"
            ),
        );
        review.warnings.push("移动只修改本机两个账本，并断开本次跨端同步。原账本若继续合并旧文件，远端独有流水可能再次进入原账本。".into());
        Ok(())
    }
}
