use super::*;

pub(super) struct Details {
    facet: Facet,
    window: Window,
    mode: u8,
    children: bool,
    from: String,
    until: String,
    sort: u8,
    cached: Option<Snapshot>,
}

type Selection = (u8, bool, String, String, u8);

struct Snapshot {
    key: Selection,
    total: usize,
    sample: Vec<Row>,
    counted: usize,
    income: Amount,
    expense: Amount,
    breakdown: BTreeMap<(String, String), (usize, Amount)>,
    accounts: BTreeMap<String, Amount>,
    trend: BTreeMap<String, (Amount, Amount)>,
}

impl Snapshot {
    fn read(book: &LocalBook, window: Window, filter: &Filter, key: Selection) -> Result<Self> {
        let mut rows = book.find(window, filter)?.rows;
        let mut data = Self {
            key,
            total: rows.len(),
            sample: Vec::new(),
            counted: 0,
            income: 0,
            expense: 0,
            breakdown: BTreeMap::new(),
            accounts: BTreeMap::new(),
            trend: BTreeMap::new(),
        };
        for row in &rows {
            if row.no_stats || row.kind == Kind::Transfer {
                continue;
            }
            let n = row.base(&book.currency);
            data.counted += 1;
            let month = period(Zone::Local, row.at, book.first)
                .format(MONTH)
                .to_string();
            let bucket = data.trend.entry(month).or_default();
            if row.kind == Kind::Income {
                data.income += n;
                bucket.0 += n;
            } else {
                data.expense += n;
                bucket.1 += n;
            }
            let item = data
                .breakdown
                .entry((row.kind.label().into(), row.category.clone()))
                .or_default();
            item.0 += 1;
            item.1 += n;
            *data.accounts.entry(row.account.clone()).or_default() += n;
        }
        rows.truncate(12);
        rows.shrink_to_fit();
        data.sample = rows;
        Ok(data)
    }
}

impl Details {
    pub fn new(facet: Facet, window: Window) -> Self {
        Self {
            facet,
            mode: 2,
            children: true,
            from: window.first.to_string(),
            until: window.limit.pred_opt().unwrap_or(window.first).to_string(),
            sort: 0,
            window,
            cached: None,
        }
    }

    fn bounds(&self) -> Result<Option<(NaiveDate, NaiveDate)>> {
        let year = report::annual_start(self.window);
        Ok(match self.mode {
            0 => Some((self.window.first, self.window.limit.pred_opt().ok_or(WHEN)?)),
            1 => Some((year, year + Months::new(12) - Days::new(1))),
            3 => {
                let (from, to) = (local::day(&self.from)?, local::day(&self.until)?);
                require(from <= to, "开始日不能晚于结束日。")?;
                Some((from, to))
            }
            _ => None,
        })
    }

    pub fn show(&mut self, ui: &mut Ui, book: &LocalBook, a: &mut Action) {
        card(ui, |ui| {
            title(ui, self.facet.label());
            ui.horizontal_wrapped(|ui| {
                for (i, text) in ["本期", "年度", "全部日期", "自定义"]
                    .into_iter()
                    .enumerate()
                {
                    ui.selectable_value(&mut self.mode, i as u8, text);
                }
                if button(ui, "记一笔") {
                    *a = Action::Tool(Run::Preset(self.facet.clone()));
                }
                if button(ui, "迁移记录") {
                    *a = Action::Tool(Run::Migrate(self.facet.clone()));
                }
            });
            if self.mode == 3 {
                ui.columns(2, |cols| {
                    input(&mut cols[0], "起始日", &mut self.from, "年-月-日", 10);
                    input(&mut cols[1], "结束日", &mut self.until, "年-月-日", 10);
                });
            }
            let mut filter = Filter {
                sort: self.sort,
                ..Default::default()
            };
            match self.bounds() {
                Ok(Some((first, last))) => {
                    filter.date_from = first.to_string();
                    filter.date_to = last.to_string();
                    muted(ui, format!("{first} 至 {last}"));
                }
                Ok(None) => filter.all_dates = true,
                Err(error) => {
                    muted(ui, error);
                    return;
                }
            }
            match &self.facet {
                Facet::Category(kind, name) => {
                    filter.kind = Some(*kind);
                    filter.category = name.clone();
                    if book
                        .categories
                        .iter()
                        .any(|c| c.kind == *kind && c.parent == *name)
                    {
                        ui.checkbox(&mut self.children, "包含子分类");
                        filter.extra.children = self.children;
                    }
                    if let Some(parent) =
                        book.category(*kind, name).filter(|c| !c.parent.is_empty())
                    {
                        if ui.link(format!("上级分类 · {}", parent.parent)).clicked() {
                            *a = Action::Tool(Run::Inspect(Facet::Category(
                                *kind,
                                parent.parent.clone(),
                            )));
                        }
                    }
                    if *kind == Kind::Expense {
                        if let Some(cap) = book.limits.get(name) {
                            pair(ui, "每期分类预算", &money(*cap, &book.currency));
                        }
                    }
                }
                Facet::Tag(name) => filter.tag = name.clone(),
            }
            ui.horizontal_wrapped(|ui| {
                for (i, t) in ["最新", "最早", "金额降序", "金额升序"]
                    .into_iter()
                    .enumerate()
                {
                    ui.selectable_value(&mut self.sort, i as u8, t);
                }
            });
            filter.sort = self.sort;
            let key = (
                self.mode,
                filter.extra.children,
                filter.date_from.clone(),
                filter.date_to.clone(),
                self.sort,
            );
            if self.cached.as_ref().is_none_or(|old| old.key != key) {
                match Snapshot::read(book, self.window, &filter, key) {
                    Ok(data) => self.cached = Some(data),
                    Err(e) => {
                        muted(ui, e);
                        return;
                    }
                }
            }
            let Some(data) = self.cached.as_ref() else {
                return;
            };
            let (income, expense, counted) = (data.income, data.expense, data.counted);
            ui.horizontal_wrapped(|ui| {
                ui.strong(format!("{} 笔 · 计入统计 {counted} 笔", data.total));
                ui.label(format!("收入 {}", money(income, &book.currency)));
                ui.label(format!("支出 {}", money(expense, &book.currency)));
                ui.strong(format!("结余 {}", money(income - expense, &book.currency)));
            });
            let plan_count = book
                .plans
                .iter()
                .filter(|p| self.facet.has(book, &p.template, filter.extra.children))
                .count();
            if plan_count != 0 {
                muted(
                    ui,
                    format!("另有关联周期计划 {plan_count} 项，含已暂停计划。"),
                );
            }
            if !data.breakdown.is_empty() {
                ui.horizontal_wrapped(|ui| {
                    for ((kind, name), (count, n)) in &data.breakdown {
                        let k = if kind == Kind::Income.label() {
                            Kind::Income
                        } else {
                            Kind::Expense
                        };
                        let base = if k == Kind::Income { income } else { expense };
                        let percent = if base > 0 {
                            *n as f64 * 100. / base as f64
                        } else {
                            0.
                        };
                        let display = if name.is_empty() {
                            "未分类"
                        } else {
                            name.as_str()
                        };
                        let label = format!(
                            "{kind} · {display}  {count} 笔  {}  {percent:.1}%",
                            money(*n, &book.currency)
                        );
                        if name.is_empty() || book.category(k, name).is_some() {
                            if ui.link(label).clicked() {
                                let mut subset = filter.clone();
                                subset.extra.children = false;
                                subset.extra.stats = Some(true);
                                subset.extra.no_category = name.is_empty();
                                subset.kind = Some(k);
                                subset.category.clone_from(name);
                                *a = Action::Find(subset);
                            }
                        } else {
                            ui.label(label);
                        }
                    }
                });
                ui.collapsing("每月收支与账户分布", |ui| {
                    for (month, (inc, out)) in data.trend.iter().rev() {
                        pair(
                            ui,
                            month,
                            &format!(
                                "收入 {}   支出 {}",
                                money(*inc, &book.currency),
                                money(*out, &book.currency)
                            ),
                        );
                    }
                    for (account, n) in &data.accounts {
                        let label = if account.is_empty() {
                            "无账户"
                        } else {
                            account.as_str()
                        };
                        if ui
                            .link(format!("{label} · 收支合计 {}", money(*n, &book.currency)))
                            .clicked()
                        {
                            let mut subset = filter.clone();
                            subset.extra.no_account = account.is_empty();
                            subset.extra.stats = Some(true);
                            subset.account = account.clone();
                            *a = Action::Find(subset);
                        }
                    }
                });
            }
            if data.sample.is_empty() {
                muted(ui, "该范围内没有流水。");
                return;
            }
            ui.separator();
            if primary(ui, "查看全部匹配流水与批量处理") {
                *a = Action::Find(filter);
            }
            for row in &data.sample {
                ui.horizontal_wrapped(|ui| {
                    muted(ui, Zone::Local.show(row.at).format(FORMAT).to_string());
                    if ui
                        .link(format!("{}  {}", row.category_label(), row.amount_label()))
                        .clicked()
                    {
                        *a = Action::LocalCommand(Command::Row(row.id.clone()));
                    }
                    if !row.account.is_empty() {
                        ui.label(row.account_label());
                    }
                    if !row.note.is_empty() {
                        ui.add(egui::Label::new(&row.note).truncate())
                            .on_hover_text(&row.note);
                    }
                });
            }
        });
    }
}
