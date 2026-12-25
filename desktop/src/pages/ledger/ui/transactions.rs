use super::*;
use super::super::local::exact_money as money;
use super::home::go;
use super::super::workspace::Target;
use chrono::Local;

pub(super) fn dates(ui: &mut Ui, f: &mut Filter) {
    ui.horizontal_wrapped(|ui| {
        if button(ui, "仅本期") {
            f.date_from.clear();
            f.date_to.clear();
            f.all_dates = false;
        }
        if button(ui, "今天") {
            f.date_from = Local::now().date_naive().to_string();
            f.date_to = f.date_from.clone();
            f.all_dates = false;
        }
        if button(ui, "跨全部账期") {
            f.date_from.clear();
            f.date_to.clear();
            f.all_dates = true;
        }
    });
    ui.columns(2, |cols| {
        input(&mut cols[0], "起始日期", &mut f.date_from, "年-月-日", 10);
        input(&mut cols[1], "结束日期", &mut f.date_to, "年-月-日", 10);
    });
    if f.date_from.is_empty() && f.date_to.is_empty() {
        muted(ui, if f.all_dates { "当前查询全部账期。" } else { "当前查询本期。" });
    } else {
        muted(ui, "包含起止日。只填写一端时，另一端不限。");
    }
}

#[derive(Default)]
pub(super) struct Matches {
    search: String,
    indices: Vec<usize>,
    ids: BTreeSet<String>,
    income: Amount,
    expense: Amount,
}

impl Matches {
    fn new(book: &LocalBook, page: &Page, search: &str) -> Self {
        let mut result = Self { search: search.to_owned(), ..Default::default() };
        for (i, r) in page.rows.iter().enumerate().filter(|(_, row)| row.matches(search)) {
            result.indices.push(i);
            result.ids.insert(r.id.clone());
            if r.no_stats { continue; }
            match r.kind {
                Kind::Income => result.income += r.base(&book.currency),
                Kind::Expense => result.expense += r.base(&book.currency),
                _ => {}
            }
        }
        result
    }
}

#[allow(clippy::too_many_arguments)]
pub(super) fn list(ui: &mut Ui, page: &Page, v: &Loaded, book: &LocalBook, desk: &mut Desk,
    search: &str, shown: usize, a: &mut Action)
{
    let f = &v.query.filter;
    ui.horizontal_wrapped(|ui| {
        if primary(ui, "筛选与搜索") { *a = Action::Filter; }
        if button(ui, "本期流水") { *a = Action::Find(Filter::default()); }
        if button(ui, "全部日期") { *a = Action::Find(Filter { all_dates:true, ..Default::default() }); }
        if button(ui, "租金流水") { *a = Action::Find(Filter { rent:true, ..Default::default() }); }
        let mut order = f.sort;
        let sorts = ["时间倒序", "时间正序", "金额从大到小", "金额从小到大"];
        egui::ComboBox::from_id_salt("local-order")
            .selected_text(sorts[usize::from(order).min(3)])
            .width(130.)
            .show_ui(ui, |ui| {
                for (i, label) in sorts.iter().enumerate() {
                    ui.selectable_value(&mut order, i as u8, *label);
                }
            });
        if order != f.sort { *a = Action::Find(Filter { sort: order, ..f.clone() }); }
    });
    ui.horizontal_wrapped(|ui| {
        if !f.date_from.is_empty() || !f.date_to.is_empty() {
            let from = if f.date_from.is_empty() { "最早" } else { &f.date_from };
            let to = if f.date_to.is_empty() { "至今" } else { &f.date_to };
            muted(ui, format!("指定日期  {from} — {to}  ·  切换月份将回到单期"));
        } else if f.all_dates {
            muted(ui, "全部日期  ·  切换月份将回到单期");
        }
        if f.rent { muted(ui, "租金"); }
        if let Some(kind) = f.kind { muted(ui, kind.label()); }
        for word in [&f.text, &f.account, &f.category, &f.tag] {
            if !word.is_empty() { muted(ui, word); }
        }
        if !f.low.is_empty() || !f.high.is_empty() { muted(ui, format!("金额 {} — {}", f.low, f.high)); }
        if !search.trim().is_empty() { muted(ui, "已应用顶部搜索条件"); }
    });
    let slot = &mut desk.cache.transactions;
    if slot.as_ref().is_some_and(|cached| cached.search != search) {
        *slot = None;
    }
    let cached = slot.get_or_insert_with(|| Matches::new(book, page, search));
    desk.selected.retain(|id| cached.ids.contains(id));
    let (inc, out) = (cached.income, cached.expense);
    let matched = &cached.indices;
    ui.horizontal_wrapped(|ui| {
        ui.strong(format!("共 {} 笔", matched.len()));
        muted(ui, format!("计入统计  收入 {}   支出 {}", money(inc, &book.currency), money(out, &book.currency)));
        if f.rent { muted(ui, "按分类、标签、备注匹配"); }
    });
    if matched.is_empty() {
        card(ui, |ui| {
            title(ui, "没有匹配的流水");
            muted(ui, "可以切换日期或重置筛选条件。");
            if button(ui, "记一笔") { *a = Action::New; }
        });
        return;
    }
    ui.horizontal_wrapped(|ui| {
        if button(ui, "选中已展开") {
            desk.selected.extend(matched.iter().take(shown).map(|&i| page.rows[i].id.clone()));
        }
        if !desk.selected.is_empty() {
            muted(ui, format!("已选 {} 笔", desk.selected.len()));
            if button(ui, "批量改分类") { go(a, Command::Start(Target::Batch(false))); }
            if button(ui, "批量删除") { go(a, Command::Start(Target::Batch(true))); }
            if button(ui, "取消选择") { desk.selected.clear(); }
        }
    });
    let mut day = None;
    for &index in matched.iter().take(shown) {
        let row = &page.rows[index];
        let when = Zone::Local.show(row.at);
        if f.sort < 2 && day != Some(when.date()) {
            day = Some(when.date());
            ui.strong(when.date().to_string());
        }
        ui.push_id(index, |ui| {
            card(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    let mut marked = desk.selected.contains(&row.id);
                    if ui.checkbox(&mut marked, "").on_hover_text("选择此笔").changed() {
                        if marked { desk.selected.insert(row.id.clone()); } else { desk.selected.remove(&row.id); }
                    }
                    let color = match row.kind {
                        Kind::Income => ink(ui),
                        Kind::Expense => expense(ui),
                        Kind::Transfer => ui.visuals().text_color(),
                    };
                    ui.colored_label(color, RichText::new(format!("{}  {}", row.kind.label(), row.amount_label())).strong());
                    if row.kind != Kind::Transfer {
                        ui.label(row.category_label());
                    }
                    if book.receipts.contains_key(&row.id) { muted(ui, "有小票"); }
                    let detail = ui.button("明细");
                    if detail.clicked() { *a = Action::Detail(index); }
                    detail.context_menu(|ui| {
                        if ui.button("复制为新交易").clicked() {
                            go(a, Command::Duplicate(row.id.clone()));
                            ui.close_menu();
                        }
                        if row.kind != Kind::Transfer && !row.category.is_empty() && ui.button("查看此类流水").clicked() {
                            *a = Action::Find(Filter { category: row.category.clone(), kind: Some(row.kind), ..f.clone() });
                            ui.close_menu();
                        }
                    });
                    if button(ui, "复制") { go(a, Command::Duplicate(row.id.clone())); }
                });
                ui.horizontal_wrapped(|ui| {
                    muted(ui, when.format(if f.sort < 2 { "%H:%M" } else { FORMAT }).to_string());
                    if !row.account.is_empty() { muted(ui, row.account_label()); }
                    for tag in &row.tags {
                        if ui.link(format!("#{tag}")).clicked() {
                            *a = Action::Find(Filter { tag:tag.clone(), ..f.clone() });
                        }
                    }
                    if row.no_budget || row.no_stats { muted(ui, exclusions(row)); }
                    if f.rent {
                        if let Some(reason) = row.rent() { ui.colored_label(ink(ui), reason); }
                    }
                });
                if !row.note.is_empty() { ui.add(egui::Label::new(&row.note).truncate()).on_hover_text(&row.note); }
            });
        });
    }
    if matched.len() > shown && button(ui, "展开更多明细") { *a = Action::Expand; }
}

