use super::*;
use std::collections::BTreeSet;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum KindOfRecord {
    Entry,
    Account,
    Category,
    Tag,
    Budget,
    Ledger,
}
impl KindOfRecord {
    pub(super) const ALL: [Self; 6] = [
        Self::Entry,
        Self::Account,
        Self::Category,
        Self::Tag,
        Self::Budget,
        Self::Ledger,
    ];
    pub(super) fn label(self) -> &'static str {
        match self {
            Self::Entry => "完整记账",
            Self::Account => "账户",
            Self::Category => "分类",
            Self::Tag => "标签",
            Self::Budget => "预算",
            Self::Ledger => "账本",
        }
    }
    fn target(self) -> Result<(Tool, &'static str)> {
        Ok(match self {
            Self::Account => (Tool::Account, "account_id"),
            Self::Category => (Tool::Category, "category_id"),
            Self::Tag => (Tool::Tag, "tag_id"),
            Self::Budget => (Tool::Budget, "budget_id"),
            Self::Ledger => (Tool::Ledger, "ledger_id"),
            Self::Entry => return Err(INVALID),
        })
    }
}

pub(in crate::pages::ledger) struct Editor {
    kind: KindOfRecord,
    pub(super) budgets: Vec<V>,
    target: String,
    old: V,
    original_date: String,
    name: String,
    currency: String,
    day: String,
    category: String,
    account: String,
    destination: String,
    tx_type: Kind,
    amount: String,
    settlement: String,
    at: String,
    note: String,
    subtype: String,
    color: String,
    enabled: bool,
    hidden: String,
    tags: BTreeSet<String>,
    replace_tags: bool,
    remove_files: bool,
    upload: Option<Attachment>,
    no_stats: bool,
    no_budget: bool,
    error: Option<&'static str>,
}
impl Editor {
    pub(super) fn new(ctx: &Context, kind: KindOfRecord) -> Self {
        let now = Zone::Service(ctx.zone)
            .show(Utc::now())
            .format(FORMAT)
            .to_string();
        Self {
            kind,
            budgets: vec![],
            target: String::new(),
            old: V::Null,
            original_date: now.clone(),
            name: String::new(),
            currency: ctx.book.currency.clone(),
            day: "1".into(),
            category: String::new(),
            account: String::new(),
            destination: String::new(),
            tx_type: Kind::Expense,
            amount: String::new(),
            settlement: String::new(),
            at: now,
            note: String::new(),
            color: String::new(),
            hidden: String::new(),
            subtype: match kind {
                KindOfRecord::Account => "cash",
                KindOfRecord::Budget => "monthly",
                _ => "",
            }
            .into(),
            enabled: true,
            tags: BTreeSet::new(),
            replace_tags: true,
            remove_files: false,
            upload: None,
            no_stats: false,
            no_budget: false,
            error: None,
        }
    }
    fn from_row(ctx: &Context, row: &V) -> Result<Self> {
        let mut edit = Self::new(ctx, KindOfRecord::Entry);
        edit.target = required(row, "sync_id")?;
        edit.old = row.clone();
        edit.tx_type = serde_json::from_value(row["tx_type"].clone()).map_err(|_| INVALID)?;
        edit.currency = required(row, "currency_code")?;
        edit.account = field(
            row,
            if edit.tx_type == Kind::Transfer {
                "from_account_id"
            } else {
                "account_id"
            },
        )
        .into();
        edit.destination = field(row, "to_account_id").into();
        edit.category = field(row, "category_id").into();
        edit.note = field(row, "note").into();
        edit.amount = editable_amount(amount(row, "amount")?);
        edit.original_date = Zone::Service(ctx.zone)
            .show(instant(row, "happened_at")?)
            .format(FORMAT)
            .to_string();
        edit.at.clone_from(&edit.original_date);
        edit.no_stats = row["exclude_from_stats"] == true;
        edit.no_budget = row["exclude_from_budget"] == true;
        edit.replace_tags = false;
        Ok(edit)
    }
    fn entities(&self, ctx: &Context) -> Vec<(String, String)> {
        match self.kind {
            KindOfRecord::Account => ctx
                .accounts
                .iter()
                .map(|(_, a)| (a.id.clone(), a.label.clone()))
                .collect(),
            KindOfRecord::Category => ctx
                .categories
                .iter()
                .map(|(k, a)| (a.id.clone(), format!("{} · {}", a.label, k.label())))
                .collect(),
            KindOfRecord::Tag => ctx
                .tags
                .iter()
                .map(|a| (a.id.clone(), a.label.clone()))
                .collect(),
            KindOfRecord::Ledger => vec![(ctx.book.id.clone(), ctx.book.name.clone())],
            KindOfRecord::Budget => self
                .budgets
                .iter()
                .map(|b| {
                    let name = field(b, "category_name");
                    let name = if name.is_empty() { "总预算" } else { name };
                    let value = amount(b, "amount")
                        .map(|v| money(v, &ctx.book.currency))
                        .unwrap_or_default();
                    (
                        field(b, "id").into(),
                        format!("{name} · {value} · {}", period(field(b, "period"))),
                    )
                })
                .collect(),
            KindOfRecord::Entry => vec![],
        }
    }
    fn reset(&mut self, ctx: &Context) {
        let old = std::mem::take(&mut self.target);
        let budgets = std::mem::take(&mut self.budgets);
        *self = Self::new(ctx, self.kind);
        self.target = old;
        self.budgets = budgets;
        if self.target.is_empty() {
            return;
        }
        match self.kind {
            KindOfRecord::Account => {
                if let Some((cur, x)) = ctx.accounts.iter().find(|(_, a)| a.id == self.target) {
                    self.name.clone_from(&x.name);
                    self.currency.clone_from(cur);
                    self.subtype.clear();
                }
            }
            KindOfRecord::Category => {
                if let Some((kind, x)) = ctx.categories.iter().find(|(_, a)| a.id == self.target) {
                    self.name.clone_from(&x.name);
                    self.tx_type = *kind;
                }
            }
            KindOfRecord::Tag => {
                if let Some(x) = ctx.tags.iter().find(|a| a.id == self.target) {
                    self.name.clone_from(&x.name);
                }
            }
            KindOfRecord::Budget => {
                if let Some(b) = self.budgets.iter().find(|b| b["id"] == self.target) {
                    self.amount = amount(b, "amount").map(editable_amount).unwrap_or_default();
                    self.subtype = field(b, "period").into();
                    self.enabled = b["enabled"] == true;
                }
            }
            KindOfRecord::Ledger => {
                self.name.clone_from(&ctx.book.name);
                self.day = ctx.book.first.to_string();
            }
            KindOfRecord::Entry => {}
        }
    }
    fn type_picker(&mut self, ui: &mut Ui, transfer: bool) {
        let before = self.tx_type;
        ui.horizontal_wrapped(|ui| {
            for kind in [Kind::Expense, Kind::Income, Kind::Transfer] {
                if transfer || kind != Kind::Transfer {
                    ui.selectable_value(&mut self.tx_type, kind, kind.label());
                }
            }
        });
        if before != self.tx_type {
            self.category.clear();
            self.account.clear();
            self.destination.clear();
            self.settlement.clear();
        }
    }

    pub(super) fn show(&mut self, ui: &mut Ui, ctx: &Context, next: &mut Next) {
        card(ui, |ui| {
            title(ui, self.kind.label());
            if self.kind == KindOfRecord::Entry {
                self.transaction_form(ui, ctx);
            } else {
                self.management_form(ui, ctx);
            }
            if let Some(err) = self.error {
                ui.colored_label(ui.visuals().error_fg_color, err);
            }
            ui.horizontal_wrapped(|ui| {
                let save = primary(ui, "核对内容");
                let delete = self.kind != KindOfRecord::Entry
                    && !self.target.is_empty()
                    && button(ui, &format!("删除此{}", self.kind.label()));
                if save || delete {
                    let result = if self.kind == KindOfRecord::Entry {
                        self.transaction(ctx)
                    } else {
                        self.management(ctx, delete)
                    };
                    match result {
                        Ok(command) => {
                            self.error = None;
                            *next = Next::Review(Box::new(command));
                        }
                        Err(e) => self.error = Some(e),
                    }
                }
            });
        });
    }

    fn management_form(&mut self, ui: &mut Ui, ctx: &Context) {
        let before = self.target.clone();
        let choices = self.entities(ctx);
        select(
            ui,
            "管理对象",
            &mut self.target,
            &choices,
            &format!("新建{}", self.kind.label()),
        );
        if self.target != before {
            self.reset(ctx);
        }
        let create = self.target.is_empty();
        if self.kind != KindOfRecord::Budget {
            input(ui, "名称", &mut self.name, "必填", 120);
        }
        if create && matches!(self.kind, KindOfRecord::Account | KindOfRecord::Ledger) {
            input(ui, "币种", &mut self.currency, "CNY", 3);
        }
        if matches!(
            self.kind,
            KindOfRecord::Account | KindOfRecord::Category | KindOfRecord::Tag
        ) {
            muted(ui, "同一所有者的多个账本共用这份资料，修改会影响其他账本。");
        }
        match self.kind {
            KindOfRecord::Account => {
                select(
                    ui,
                    "账户类型",
                    &mut self.subtype,
                    &options(&ACCOUNT_TYPES),
                    "保持不变",
                );
                input(
                    ui,
                    "初始余额",
                    &mut self.amount,
                    if create {
                        "默认为零"
                    } else {
                        "留空不改"
                    },
                    16,
                );
                if !create {
                    select(
                        ui,
                        "可见性",
                        &mut self.hidden,
                        &options(&[("yes", "隐藏"), ("no", "显示")]),
                        "保持不变",
                    );
                }
            }
            KindOfRecord::Category => {
                if create {
                    self.type_picker(ui, false);
                }
                let choices = ctx
                    .categories
                    .iter()
                    .filter(|(kind, c)| {
                        *kind == self.tx_type && c.label == c.name && c.id != self.target
                    })
                    .map(|(_, c)| (c.id.clone(), c.label.clone()))
                    .collect::<Vec<_>>();
                select(
                    ui,
                    "上级分类",
                    &mut self.category,
                    &choices,
                    if create {
                        "一级分类"
                    } else {
                        "保持不变"
                    },
                );
                input(ui, "图标标识", &mut self.color, "选填", 48);
            }
            KindOfRecord::Tag => input(ui, "标签颜色", &mut self.color, "如 #168C79，留空不改", 7),
            KindOfRecord::Budget => {
                input(ui, "预算金额", &mut self.amount, "0.00", 15);
                select(
                    ui,
                    "预算周期",
                    &mut self.subtype,
                    &options(&PERIODS),
                    "请选择",
                );
                if create {
                    let items = ctx
                        .categories
                        .iter()
                        .filter(|(k, _)| *k == Kind::Expense)
                        .map(|(_, c)| (c.id.clone(), c.label.clone()))
                        .collect::<Vec<_>>();
                    select(ui, "支出分类", &mut self.category, &items, "总预算");
                }
                ui.checkbox(&mut self.enabled, "启用预算");
            }
            KindOfRecord::Ledger => input(ui, "每月开始日", &mut self.day, "1 到 28", 2),
            KindOfRecord::Entry => {}
        }
    }

    fn management(&self, ctx: &Context, delete: bool) -> Result<Command> {
        let create = self.target.is_empty();
        let (tool, key) = self.kind.target()?;
        require(create || safe_id(&self.target), INVALID)?;
        let action = if create {
            "create"
        } else if delete {
            "delete"
        } else {
            "update"
        };
        let label = format!(
            "{}{}",
            if create {
                "新建"
            } else if delete {
                "删除"
            } else {
                "修改"
            },
            self.kind.label()
        );
        let mut args = json!({"ledger_id":ctx.book.id,"action":action});
        let mut lines = vec![];
        if !create {
            args[key] = json!(self.target);
            let prior = self
                .entities(ctx)
                .into_iter()
                .find(|(id, _)| *id == self.target)
                .ok_or(CHANGED)?;
            lines.push(format!("原项目  {}", prior.1));
        }
        if delete {
            require(!create, INVALID)?;
            args["confirm"] = json!(true);
            lines.push(if self.kind == KindOfRecord::Ledger {
                "将删除整个云账本及其流水，本机不能撤销。".into()
            } else {
                "将删除此项，可能影响关联流水和其他账本。".into()
            });
            return Ok(Command::new(tool, args, label, lines.join("\n"), true));
        }
        let mut data = json!({});
        if self.kind != KindOfRecord::Budget {
            require(!self.name.trim().is_empty(), "请填写名称。")?;
            let name = if self.kind == KindOfRecord::Ledger {
                "ledger_name"
            } else {
                "name"
            };
            data[name] = json!(self.name.trim());
            lines.push(format!("名称  {}", self.name.trim()));
        }
        let currency = self.currency.trim().to_ascii_uppercase();
        if create && matches!(self.kind, KindOfRecord::Account | KindOfRecord::Ledger) {
            require(
                currency.len() == 3 && currency.bytes().all(|c| c.is_ascii_uppercase()),
                "请填写三字母币种代码。",
            )?;
            data["currency"] = json!(currency);
            lines.push(format!("币种  {currency}"));
        }
        match self.kind {
            KindOfRecord::Account => {
                if !self.subtype.is_empty() {
                    data["account_type"] = json!(self.subtype);
                    lines.push(
                        ACCOUNT_TYPES
                            .iter()
                            .find(|(code, _)| *code == self.subtype)
                            .ok_or(INVALID)?
                            .1
                            .into(),
                    );
                }
                if !self.amount.trim().is_empty() {
                    let raw = self.amount.trim();
                    let value = decimal(raw.trim_start_matches('-'), scale(&currency), 10)
                        .map_err(|_| "请核对余额和小数位数。")?;
                    require(!raw.starts_with("--"), "请核对初始余额。")?;
                    data["initial_balance"] =
                        as_number(if raw.starts_with('-') { -value } else { value })?;
                    lines.push(format!("初始余额  {raw} {currency}"));
                }
                if !self.hidden.is_empty() {
                    data["hidden"] = json!(self.hidden == "yes");
                    lines.push(if self.hidden == "yes" {
                        "隐藏账户".into()
                    } else {
                        "显示账户".into()
                    });
                }
            }
            KindOfRecord::Category => {
                data["kind"] = json!(self.tx_type);
                lines.push(self.tx_type.label().into());
                if !self.category.is_empty() {
                    data["parent_sync_id"] = json!(self.category);
                    lines.push(format!("上级  {}", choice_name(ctx, &self.category)?));
                }
                if !self.color.is_empty() {
                    data["icon"] = json!(self.color);
                    lines.push(format!("图标  {}", self.color));
                }
            }
            KindOfRecord::Tag => {
                require(!self.name.contains(','), "标签不能包含英文逗号。")?;
                if !self.color.is_empty() {
                    require(
                        self.color.len() == 7
                            && self.color.starts_with('#')
                            && self.color.as_bytes()[1..].iter().all(u8::is_ascii_hexdigit),
                        "颜色应为 # 加六位十六进制。",
                    )?;
                    data["color"] = json!(self.color);
                    lines.push(format!("颜色  {}", self.color));
                }
            }
            KindOfRecord::Ledger => {
                if create {
                    args["ledger_id"] = json!(format!("litz_{}", uuid::Uuid::new_v4().simple()));
                }
                let day = self
                    .day
                    .trim()
                    .parse::<u32>()
                    .ok()
                    .filter(|v| (1..=28).contains(v))
                    .ok_or("每月开始日应在 1 到 28 之间。")?;
                data["month_start_day"] = json!(day);
                lines.push(format!("每月 {day} 日起算"));
            }
            KindOfRecord::Budget => {
                let value = positive(&self.amount, &ctx.book.currency)?;
                require(
                    PERIODS.iter().any(|(id, _)| *id == self.subtype),
                    "请选择预算周期。",
                )?;
                data["amount"] = as_number(value)?;
                data["period"] = json!(self.subtype);
                data["enabled"] = json!(self.enabled);
                if create {
                    if self.category.is_empty() {
                        data["type"] = json!("total");
                        lines.push("总预算".into());
                    } else {
                        data["type"] = json!("category");
                        data["category_id"] = json!(self.category);
                        lines.push(format!("分类  {}", choice_name(ctx, &self.category)?));
                    }
                }
                lines.push(format!(
                    "{} {} · {}",
                    period(&self.subtype),
                    money(value, &ctx.book.currency),
                    if self.enabled { "启用" } else { "停用" }
                ));
            }
            KindOfRecord::Entry => return Err(INVALID),
        }
        args["data"] = data;
        Ok(Command::new(tool, args, label, lines.join("\n"), false))
    }

    fn transaction_form(&mut self, ui: &mut Ui, ctx: &Context) {
        let create = self.target.is_empty();
        if create {
            self.type_picker(ui, true);
        } else {
            muted(
                ui,
                format!("{} · 修改时保留币种及收支类型", self.tx_type.label()),
            );
        }
        let transfer = self.tx_type == Kind::Transfer;
        if !transfer {
            let choices = ctx
                .categories
                .iter()
                .filter(|(k, _)| *k == self.tx_type)
                .map(|(_, c)| (c.id.clone(), c.label.clone()))
                .collect::<Vec<_>>();
            select(
                ui,
                "分类",
                &mut self.category,
                &choices,
                if create {
                    "请选择"
                } else {
                    "保持原分类"
                },
            );
        }
        let choices = ctx
            .accounts
            .iter()
            .filter(|(cur, _)| create || *cur == self.currency)
            .map(|(_, c)| (c.id.clone(), c.label.clone()))
            .collect::<Vec<_>>();
        let previous = self.account.clone();
        select(
            ui,
            if transfer { "转出账户" } else { "账户" },
            &mut self.account,
            &choices,
            if transfer {
                "请选择"
            } else if create {
                "不指定"
            } else {
                "保持原账户"
            },
        );
        if previous != self.account {
            self.destination.clear();
            self.settlement.clear();
        }
        if create {
            self.currency = ctx
                .accounts
                .iter()
                .find(|(_, a)| a.id == self.account)
                .map_or_else(|| ctx.book.currency.clone(), |(c, _)| c.clone());
        }
        if transfer {
            let targets = ctx
                .accounts
                .iter()
                .filter(|(cur, a)| *cur == self.currency && a.id != self.account)
                .map(|(_, c)| (c.id.clone(), c.label.clone()))
                .collect::<Vec<_>>();
            select(
                ui,
                "转入账户",
                &mut self.destination,
                &targets,
                "请选择另一个同币种账户",
            );
        }
        input(
            ui,
            &format!("金额 · {}", self.currency),
            &mut self.amount,
            "0.00",
            15,
        );
        if !transfer && self.currency != ctx.book.currency {
            input(
                ui,
                &format!("本位币金额 · {}", ctx.book.currency),
                &mut self.settlement,
                if create {
                    "留空由服务折算"
                } else {
                    "留空沿用原折算比例"
                },
                15,
            );
        }
        input(
            ui,
            &format!("交易时间 · {}", ctx.zone.name()),
            &mut self.at,
            "年-月-日 时:分",
            16,
        );
        input(ui, "备注", &mut self.note, "选填", 300);
        ui.horizontal_wrapped(|ui| {
            ui.checkbox(&mut self.no_stats, "不计入统计");
            ui.checkbox(&mut self.no_budget, "不计入预算");
        });
        if !create {
            ui.checkbox(
                &mut self.replace_tags,
                format!("替换原有标签  {}", field(&self.old, "tags")),
            );
        }
        if self.replace_tags {
            ui.collapsing(format!("标签 · 已选 {}", self.tags.len()), |ui| {
                ui.horizontal_wrapped(|ui| {
                    for tag in ctx.tags.iter().filter(|v| ctx.valid_tag(v)) {
                        if ui
                            .selectable_label(self.tags.contains(&tag.name), &tag.name)
                            .clicked()
                            && !self.tags.remove(&tag.name)
                        {
                            self.tags.insert(tag.name.clone());
                        }
                    }
                });
            });
        }
        if self.old["attachments"]
            .as_array()
            .is_some_and(|a| !a.is_empty())
        {
            ui.checkbox(&mut self.remove_files, "移除原有附件");
        }
        ui.horizontal_wrapped(|ui| {
            if button(ui, "选择小票") {
                match Attachment::pick(true) {
                    Ok(Some(file)) => self.upload = Some(file),
                    Ok(None) => {}
                    Err(e) => self.error = Some(e),
                }
            }
            if let Some(upload) = &self.upload {
                muted(ui, upload.caption());
                if button(ui, "移除所选") {
                    self.upload = None;
                }
            }
        });
        muted(
            ui,
            "选择图片或 PDF，最多 8 MiB。确认时上传原文件，可能含敏感信息。",
        );
    }

    fn transaction(&self, ctx: &Context) -> Result<Command> {
        let create = self.target.is_empty();
        let transfer = self.tx_type == Kind::Transfer;
        let value = positive(&self.amount, &self.currency)?;
        let at = if !create && self.at == self.original_date {
            instant(&self.old, "happened_at")?
        } else {
            Zone::Service(ctx.zone).parse(&self.at)?
        };
        require(self.note.chars().count() <= 300, "备注最多 300 字。")?;
        let mut args = json!({
            "ledger_id":ctx.book.id, "amount":as_number(value)?, "tx_type":self.tx_type,
            "note":self.note, "time_zone":ctx.zone.name(), "happened_at":at.to_rfc3339(),
            "exclude_from_stats":self.no_stats, "exclude_from_budget":self.no_budget
        });
        let mut lines = vec![
            format!("{}  {}", self.tx_type.label(), money(value, &self.currency)),
            format!("{} · {}", self.at, ctx.zone.name()),
        ];
        if create {
            args["currency"] = json!(self.currency);
        } else {
            require(
                safe_id(&self.target) && self.old["revision"].is_u64(),
                INVALID,
            )?;
            args["sync_id"] = json!(self.target);
            args["expected_revision"] = self.old["revision"].clone();
        }
        let account = |id: &str| {
            ctx.accounts
                .iter()
                .find(|(cur, a)| *cur == self.currency && a.id == id)
                .map(|(_, a)| a.label.clone())
                .ok_or("请选择可用的同币种账户。")
        };
        if transfer {
            require(
                self.account != self.destination,
                "转出账户和转入账户不能相同。",
            )?;
            lines.push(format!(
                "{} → {}",
                account(&self.account)?,
                account(&self.destination)?
            ));
            args["from_account_id"] = json!(self.account);
            args["to_account_id"] = json!(self.destination);
        } else {
            if !self.category.is_empty() {
                let category = ctx
                    .categories
                    .iter()
                    .find(|(k, a)| *k == self.tx_type && a.id == self.category)
                    .ok_or("分类已变更，请重新选择。")?;
                args["category_id"] = json!(self.category);
                lines.push(format!("分类  {}", category.1.label));
            } else {
                require(!create, "请选择分类。")?;
                lines.push("保留原分类".into());
            }
            if !self.account.is_empty() {
                lines.push(format!("账户  {}", account(&self.account)?));
                args["account_id"] = json!(self.account);
            } else if !create {
                lines.push("保留原账户".into());
            }
            if self.currency != ctx.book.currency && !self.settlement.trim().is_empty() {
                let settled = positive(&self.settlement, &ctx.book.currency)?;
                args["native_amount"] = as_number(settled)?;
                lines.push(format!("折合  {}", money(settled, &ctx.book.currency)));
            }
        }
        if self.replace_tags {
            require(
                self.tags
                    .iter()
                    .all(|name| ctx.tags.iter().any(|t| t.name == *name && ctx.valid_tag(t))),
                CHANGED,
            )?;
            args["tags"] = json!(self.tags);
            lines.push(format!(
                "标签  {}",
                self.tags.iter().cloned().collect::<Vec<_>>().join("、")
            ));
        } else {
            lines.push("保留原标签".into());
        }
        lines.push(format!("备注  {}", self.note));
        lines.push(format!(
            "{} · {}",
            if self.no_stats {
                "不计统计"
            } else {
                "计入统计"
            },
            if self.no_budget {
                "不计预算"
            } else {
                "计入预算"
            }
        ));
        if self.upload.is_some() || self.remove_files {
            let mut ids = vec![];
            if !self.remove_files && !create {
                for file in array(&self.old, "attachments")? {
                    let id = required(file, "cloudFileId")?;
                    require(safe_id(&id), INVALID)?;
                    ids.push(id);
                }
            }
            args["attachments"] = json!(ids);
            if self.remove_files {
                lines.push("移除已有附件".into());
            }
            if let Some(file) = &self.upload {
                lines.push(format!("上传原文件  {}", file.caption()));
            }
        }
        let mut command = Command::new(
            if create { Tool::Create } else { Tool::Update },
            args,
            if create {
                "新增流水"
            } else {
                "修改流水"
            },
            lines.join("\n"),
            self.remove_files,
        );
        command.attachment = self.upload.clone();
        Ok(command)
    }
}

const ACCOUNT_TYPES: [(&str, &str); 6] = [
    ("cash", "现金"),
    ("bank_card", "银行卡"),
    ("credit_card", "信用卡"),
    ("wechat", "微信"),
    ("alipay", "支付宝"),
    ("other", "其他"),
];
const PERIODS: [(&str, &str); 3] = [("monthly", "每月"), ("weekly", "每周"), ("yearly", "每年")];
fn options(items: &[(&str, &str)]) -> Vec<(String, String)> {
    items
        .iter()
        .map(|(a, b)| (a.to_string(), b.to_string()))
        .collect()
}
fn period(key: &str) -> &'static str {
    PERIODS
        .iter()
        .find(|(k, _)| *k == key)
        .map_or("未识别周期", |(_, text)| *text)
}
fn editable_amount(value: Amount) -> String {
    // Keep every nonzero digit. A currency-precision mismatch needs an explicit correction.
    number(value, 4)
        .trim_end_matches('0')
        .trim_end_matches('.')
        .to_owned()
}
fn positive(raw: &str, unit: &str) -> Result<Amount> {
    let value = decimal(raw.trim(), scale(unit), 10).map_err(|_| "请核对金额和小数位数。")?;
    require(value > 0, "金额应大于零。")?;
    Ok(value)
}
fn choice_name<'a>(ctx: &'a Context, id: &str) -> Result<&'a str> {
    ctx.categories
        .iter()
        .find(|(_, c)| c.id == id)
        .map(|(_, c)| c.label.as_str())
        .ok_or(CHANGED)
}

pub(super) fn detail(ui: &mut Ui, ctx: &Context, item: &V, write: bool, next: &mut Next) {
    card(ui, |ui| {
        title(ui, "云端最新记录");
        let value = amount(item, "amount")
            .map(|v| money(v, field(item, "currency_code")))
            .unwrap_or_default();
        let kind = match field(item, "tx_type") {
            "income" => "收入",
            "expense" => "支出",
            _ => "转账",
        };
        let date = instant(item, "happened_at")
            .map(|t| Zone::Service(ctx.zone).show(t).format(FORMAT).to_string())
            .unwrap_or_default();
        pair(ui, kind, &value);
        pair(ui, "发生时间", &date);
        for (label, key) in [
            ("分类", "category_name"),
            ("账户", "account_name"),
            ("转出", "from_account_name"),
            ("转入", "to_account_name"),
            ("标签", "tags"),
            ("备注", "note"),
            ("创建人编号", "created_by_user_id"),
            ("最近编辑人编号", "last_edited_by_user_id"),
        ] {
            if !field(item, key).is_empty() {
                pair(ui, label, field(item, key));
            }
        }
        if let Some(list) = item["attachments"].as_array() {
            for file in list {
                let name = field(file, "originalName");
                if field(file, "mimeType").starts_with("image/")
                    && file["fileSize"]
                        .as_u64()
                        .is_some_and(|v| v <= 2 * 1024 * 1024)
                {
                    if button(ui, &format!("查看小票  {name}")) {
                        *next = Next::Load(Request::Attachment(file.clone()));
                    }
                } else {
                    muted(
                        ui,
                        format!("{name} · 请在原版查看非图片或超过 2 MiB 的附件。"),
                    );
                }
            }
        }
        if !write {
            return;
        }
        ui.horizontal_wrapped(|ui| {
            if primary(ui, "编辑交易") {
                if let Ok(form) = Editor::from_row(ctx, item) {
                    *next = Next::Open(Screen::Edit(Box::new(form)));
                }
            }
            if button(ui, "删除交易") {
                let args = json!({"ledger_id":ctx.book.id,"sync_id":item["sync_id"],
                    "expected_revision":item["revision"],"confirm":true});
                let description = format!(
                    "{}  {} · {}\n{}\n此操作不能直接撤销。",
                    kind,
                    value,
                    date,
                    field(item, "note")
                );
                *next = Next::Review(Box::new(Command::new(
                    Tool::Delete,
                    args,
                    "删除交易",
                    description,
                    true,
                )));
            }
        });
    });
}
