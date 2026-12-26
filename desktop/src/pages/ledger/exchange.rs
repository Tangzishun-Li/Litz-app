//! Explicit transfer from the active local book. No cloud credentials or host snapshots.
mod bills;
mod bundle;
mod config_out;
pub(super) mod mirror;
mod original;
mod sealed;
mod sheet;

pub(super) fn source_keys(id: &str) -> impl Iterator<Item = String> {
    bills::source_keys(id)
}

use super::*;
use chrono::{Local, Utc};
use egui::{TextEdit, Ui};
use std::{
    collections::{BTreeMap, HashSet},
    io::{Read, Write},
    path::Path,
};
use zeroize::{Zeroize, Zeroizing};

type Cost = (&'static str, String, Option<NaiveDate>);
#[derive(Default)]
pub(super) struct Exchange {
    suggestions: Vec<Cost>,
    table: Option<bills::Table>,
    original: Option<original::Archive>,
    yaml: Option<config_out::Preview>,
    bundle: bundle::Backup,
    loading: Option<std::sync::mpsc::Receiver<Result<original::Archive>>>,
    preview: Option<bills::Batch>,
    page: usize,
    undo: Option<BTreeMap<String, Vec<String>>>,
    confirm: String,
    password: String,
    repeat: String,
    backup: Option<LocalBook>,
    name: String,
    result: Option<&'static str>,
}
impl Drop for Exchange {
    fn drop(&mut self) {
        self.password.zeroize();
        self.repeat.zeroize();
    }
}

fn read(path: &Path, max: usize) -> Result<Vec<u8>> {
    let file = std::fs::File::open(path).map_err(|_| "无法读取文件。")?;
    require(
        file.metadata()
            .is_ok_and(|m| m.is_file() && m.len() <= max as u64),
        "文件过大或不是普通文件。",
    )?;
    let mut out = vec![];
    file.take(max as u64 + 1)
        .read_to_end(&mut out)
        .map_err(|_| "文件读取失败。")?;
    require(out.len() <= max, "文件过大。")?;
    Ok(out)
}

fn save(path: &Path, bytes: &[u8]) -> Result<()> {
    let mut target =
        tempfile::NamedTempFile::new_in(path.parent().ok_or(STORAGE)?).map_err(|_| STORAGE)?;
    target.write_all(bytes).map_err(|_| STORAGE)?;
    target.as_file().sync_all().map_err(|_| STORAGE)?;
    target
        .persist_noclobber(path)
        .map_err(|_| "请选择未被占用的新文件名。")?;
    Ok(())
}

fn password(ui: &mut Ui, title: &str, value: &mut String) -> bool {
    let mut edit = TextEdit::singleline(value)
        .hint_text(title)
        .char_limit(8192)
        .password(true)
        .show(ui);
    edit.state.clear_undoer();
    edit.state.store(ui.ctx(), edit.response.id);
    edit.response.changed()
}

impl Ledger {
    pub(crate) fn needs_renewals(&self) -> bool {
        #[cfg(windows)]
        if self.privacy.blocked() {
            return false;
        }
        self.sheet == Sheet::Exchange && !self.local.private && !self.locked
    }

    pub(crate) fn renewals(&mut self, suggestions: Vec<Cost>) {
        if self.sheet == Sheet::Exchange {
            self.exchange.suggestions = suggestions;
        }
    }

    pub(crate) fn quick_entry(&mut self, ctx: &egui::Context, store: &mut Store) {
        #[cfg(windows)]
        if self.privacy.blocked() {
            self.privacy.queue_entry();
            return;
        }
        if self.ready
            && !self.locked
            && !self.local.private
            && self.sheet == Sheet::Main
            && self.worker.is_none()
            && self.current().is_ok_and(|v| v.context.is_none())
        {
            if let Err(e) = self.act(ctx, store, Action::New) {
                self.error = Some(e);
            }
        } else {
            self.status = Some("请先完成当前操作，并切换到本机账本。");
        }
    }

    pub(crate) fn widget(store: &Store, mode: u8) -> Option<(String, String)> {
        #[cfg(windows)]
        if vault::protected(store) {
            return None;
        }
        if !store.enabled("ledger") || mode == 0 || store.is_preview() {
            return None;
        }
        let book = vault::load(store).ok()?;
        if book.private {
            return None;
        }
        let w = Window::new(
            period(Zone::Local, Utc::now(), book.first),
            book.first,
            Zone::Local,
        )
        .ok()?;
        let cash = |v| money(v, &book.currency);
        match mode {
            1 => {
                let r = book.report(w);
                Some((
                    format!("本期结余  {}", cash(r.balance)),
                    format!("收入 {} · 支出 {}", cash(r.income), cash(r.expense)),
                ))
            }
            2 => {
                let cap = book.budget?;
                let spent = book.profile(w).budgets.first()?.spent;
                Some((
                    format!("预算剩余  {}", cash(cap - spent)),
                    format!("已用 {} · 总计 {}", cash(spent), cash(cap)),
                ))
            }
            3 => {
                let (assets, debt) = book
                    .totals(&book.balances(Some(Local::now().date_naive())))
                    .ok()?;
                Some((
                    format!("净资产  {}", cash(assets - debt)),
                    format!("资产 {} · 负债 {}", cash(assets), cash(debt)),
                ))
            }
            _ => habits::widget(&book, mode),
        }
    }

    pub(super) fn exchange_ui(&mut self, ui: &mut Ui, store: &mut Store) {
        if !self.current().is_ok_and(|v| v.context.is_none())
            || self.locked
            || self.local.private
            || !store.enabled("ledger")
        {
            self.exchange.yaml = None;
            return;
        }
        if self.synthetic {
            self.exchange.yaml = None;
            ui.label("预览模式不读写文件。");
            return;
        }
        if let Err(e) = self.files(ui, store) {
            self.exchange.result = Some(e);
        }
    }
    fn files(&mut self, ui: &mut Ui, store: &mut Store) -> Result<()> {
        let book = &self.local;
        let flow = &mut self.exchange;
        ui.heading("导入与联动");
        ui.weak(format!(
            "本机 · {} · {}    仅在确认后新增，云账本请在云端单独导入。",
            book.name, book.currency
        ));
        if let Some(text) = flow.result {
            ui.strong(text);
        }
        if let Some(mut pending) = flow.yaml.take() {
            match pending.show(ui, book)? {
                config_out::Outcome::Stay => flow.yaml = Some(pending),
                config_out::Outcome::Cancel => flow.result = None,
                config_out::Outcome::Saved => {
                    flow.result = Some("已导出 BeeCount 配置 YAML，请妥善保管明文文件。");
                }
            }
            return Ok(());
        }
        if let Some(rx) = flow.loading.as_ref() {
            match rx.try_recv() {
                Ok(result) => {
                    flow.loading = None;
                    flow.original = Some(result?);
                }
                Err(std::sync::mpsc::TryRecvError::Empty) => {
                    ui.label("正在读取 BeeCount 导出资料…");
                    if ui.button("取消读取").clicked() {
                        flow.loading = None;
                    }
                    ui.ctx()
                        .request_repaint_after(std::time::Duration::from_millis(80));
                    return Ok(());
                }
                Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                    flow.loading = None;
                    return Err("读取导出包未完成，原账本已保留。");
                }
            }
        }
        ui.group(|ui| -> Result<()> {
            ui.strong("从 BeeCount 迁移");
            ui.label("在原版蜜蜂记账中导出全部数据，直接打开 ZIP（最多 128 MiB）。先预览，再另存为新账本。");
            let zip = ui.button("打开 BeeCount 完整导出 ZIP").clicked();
            ui.label("只有原版导出的配置时，可选择 YAML / YML（最多 4 MiB）。仅读取本机记账资料，不迁入历史流水、云连接或密钥。");
            let (yaml, export) = ui.horizontal_wrapped(|ui| {
                let read = ui.button("打开 BeeCount 配置 YAML / YML").clicked();
                let write = ui.add_enabled(flow.original.is_none(),
                    egui::Button::new("导出 BeeCount 配置 YAML")).clicked();
                (read, write)
            }).inner;
            if export {
                flow.result = None;
                flow.yaml = Some(config_out::Preview::new(book)?);
                ui.ctx().request_repaint();
            } else if zip || yaml {
                let extensions: &[&str] = if yaml { &["yaml", "yml"] } else { &["zip"] };
                if let Some(file) = rfd::FileDialog::new().add_filter("BeeCount", extensions).pick_file() {
                    flow.original = None;
                    flow.table = None;
                    flow.preview = None;
                    flow.backup = None;
                    flow.result = None;
                    let known = std::iter::once(book).chain(&self.library.others).map(|b| b.id.clone()).collect();
                    let (tx, rx) = std::sync::mpsc::sync_channel(1);
                    std::thread::Builder::new().name("bee-import".into()).spawn(move || {
                        let result = if yaml { original::Archive::open_config(&file, &known) }
                            else { original::Archive::open(&file, &known) };
                        let _ = tx.send(result);
                    }).map_err(|_| "暂时无法读取文件。")?;
                    flow.loading = Some(rx);
                    ui.ctx().request_repaint();
                }
            }
            Ok(())
        }).inner?;
        if flow.loading.is_some() || flow.yaml.is_some() {
            return Ok(());
        }
        if let Some(archive) = flow.original.as_mut() {
            let action = archive.ui(ui, book, &self.library)?;
            match action {
                original::Choice::Cancel => {
                    flow.original = None;
                    flow.result = None;
                }
                original::Choice::Store(mut books) => {
                    let first = books.remove(0);
                    let mut next = self.library.clone();
                    next.others.push(book.clone());
                    next.others.append(&mut books);
                    return self.install_book(store, first, next);
                }
                original::Choice::Stay => {}
            }
            return Ok(());
        }
        let mut import = false;
        ui.group(|ui| -> Result<()> {
            ui.strong("流水文件");
            ui.label("BeeCount、微信、支付宝和自定义 CSV / XLSX · 仅读取首张工作表，最大 16 MiB。CSV 为明文，不含附件。");
            let (open,output,official)=ui.horizontal_wrapped(|ui|(ui.button("选择账单").clicked(),ui.button("导出明文 CSV").clicked(),ui.button("导出 BeeCount 兼容 CSV").clicked())).inner;
            ui.weak("原版兼容 CSV 仅保留 12 列，不含本位与到账金额、统计排除标记和小票。标签中的英文逗号会被视为分隔符。");
            if official {
                if let Some(path)=rfd::FileDialog::new().set_file_name(format!("BeeCount-{}.csv",Local::now().date_naive())).save_file(){
                    save(&path,&bills::original_csv(book)?)?;
                    flow.result=Some("已导出 BeeCount 兼容 CSV，请妥善保管明文文件。");
                }
            }
            if open {
                if let Some(path)=rfd::FileDialog::new().add_filter("账单",&["csv","tsv","xlsx"]).pick_file(){
                    flow.preview=None;
                    flow.table=None;
                    flow.result=None;
                    flow.table=Some(bills::Table::parse(&read(&path,bills::MAX)?)?);
                }
            }
            if output {
                if let Some(path)=rfd::FileDialog::new().set_file_name(format!("Litz-{}.csv",Local::now().date_naive())).save_file(){
                    save(&path,&bills::csv(book)?)?;
                    flow.result=Some("已保存明文流水，请妥善保管。");
                }
            }
            if let Some(t)=flow.table.as_mut(){
                ui.label(format!("共 {} 行，先确认时间、收支和金额三列。",t.rows.len()));
                egui::CollapsingHeader::new("调整字段映射").default_open(t.columns[..3].contains(&None)).show(ui,|ui|{
                    let mut changed=false;
                    ui.horizontal_wrapped(|ui|{
                        for (i,c) in t.columns.iter_mut().enumerate(){
                            let title=(*c).and_then(|k|t.header.get(k)).map_or("未选",|v|v.as_str());
                            egui::ComboBox::from_id_salt(("col",i)).width(165.).truncate()
                                .selected_text(format!("{} → {}",bills::FIELDS[i],title)).show_ui(ui,|ui|{
                                    changed|=ui.selectable_value(c,None,"未选").changed();
                                    for (n,text) in t.header.iter().enumerate(){
                                        changed|=ui.selectable_value(c,Some(n),format!("{} · {}",n+1,text)).changed();
                                    }
                                });
                        }
                    });
                    if changed{flow.preview=None;}
                });
                if ui.button("检查重复并预览").clicked(){
                    flow.preview=Some(t.plan(book)?);
                    flow.result=None;
                    flow.page=0;
                }
                if let Some(plan)=flow.preview.as_ref(){
                    if !plan.attachments.is_empty(){ui.weak("账单含附件名。如需迁入小票，请打开完整导出 ZIP。");}
                    ui.label(format!("新增 {} · 重复 {} · 非收支或已关闭 {} · 异常 {}",plan.rows.len(),plan.skipped,plan.ignored,plan.count));
                    for (line,e) in &plan.errors{ui.weak(format!("第 {line} 行  {e}"));}
                    if !plan.rows.is_empty(){
                        for r in plan.rows.iter().skip(flow.page*10).take(10){
                            ui.label(format!("{}   {}   {}   {}   {}",Zone::Local.show(r.at).format(FORMAT),
                                r.kind.label(),r.amount_label(),r.category_label(),r.account_label()));
                        }
                        ui.horizontal_wrapped(|ui|{
                            if ui.add_enabled(flow.page>0,egui::Button::new("上页")).clicked(){flow.page-=1;}
                            if ui.add_enabled((flow.page+1)*10<plan.rows.len(),egui::Button::new("下页")).clicked(){flow.page+=1;}
                            import=ui.button(format!("确认仅导入 {} 笔",plan.rows.len())).clicked();
                        });
                        ui.weak("异常和重复行会跳过。请核对账单的退款、分类和币种。");
                    }
                }
                if ui.button("取消导入").clicked(){flow.table=None;flow.preview=None;}
            }
            Ok(())
        }).inner?;
        if import {
            let mut local = book.clone();
            flow.preview.take().ok_or(CHANGED)?.apply(&mut local)?;
            return self.save_local(store, local, Query::default());
        }
        let mut remove = None;
        let groups = flow.undo.get_or_insert_with(|| bills::undo_groups(book));
        if !groups.is_empty() {
            ui.collapsing("撤销导入", |ui| {
                ui.weak("只撤销未改动的流水。保留已编辑、已加附件的记录和分类、账户。");
                for (code, ids) in groups.iter() {
                    ui.horizontal_wrapped(|ui| {
                        ui.label(format!("批次 {} · {} 笔", &code[..8], ids.len()));
                        if *code == flow.confirm {
                            if ui.button("确认撤销").clicked() {
                                remove = Some(code.clone());
                            }
                            if ui.button("取消").clicked() {
                                flow.confirm.clear();
                            }
                        } else if ui.button("撤销此批").clicked() {
                            flow.confirm = code.clone();
                        }
                    });
                }
            });
        }
        if let Some(code) = remove {
            let current = bills::undo_groups(book);
            let ids = current
                .get(&code)
                .ok_or(CHANGED)?
                .iter()
                .collect::<HashSet<_>>();
            let mut local = book.clone();
            local.rows.retain(|r| !ids.contains(&r.id));
            return self.save_local(store, local, Query::default());
        }
        ui.add_space(12.);
        if let Some(mut books) = flow.bundle.ui(ui, book, &self.library)? {
            let first = books.remove(0);
            let mut next = self.library.clone();
            next.others.push(book.clone());
            next.others.append(&mut books);
            return self.install_book(store, first, next);
        }
        ui.add_space(12.);
        let mut restore = false;
        ui.group(|ui|->Result<()>{
            ui.strong("桌面单账本备份与恢复 · .bee");
            ui.label("保存当前桌面账本、附件和计划，不含连接信息。含新版功能的备份需新版桌面端恢复。恢复为新账本，自动入账初始暂停。请牢记密码。");
            ui.horizontal_wrapped(|ui|{
                password(ui,"备份密码 · 至少 12 位",&mut flow.password);
                password(ui,"导出时再次输入",&mut flow.repeat);
            });
            let (out,input)=ui.horizontal_wrapped(|ui|{
                let allowed=flow.password.encode_utf16().count()>=12;
                (ui.add_enabled(allowed && flow.password==flow.repeat,egui::Button::new("加密导出")).clicked(),
                 ui.add_enabled(allowed,egui::Button::new("打开备份")).clicked())
            }).inner;
            if out{
                if let Some(path)=rfd::FileDialog::new().set_file_name(format!("Litz-{}.bee",Local::now().date_naive())).save_file(){
                    let raw = Zeroizing::new(vault::backup_bytes(book)?);
                    save(&path,&sealed::seal(sealed::BACKUP,&raw,&flow.password)?)?;
                    flow.password.zeroize();flow.repeat.zeroize();
                    flow.result=Some("已导出当前账本的加密备份。");
                }
            }
            if input {
                flow.backup=None;
                if let Some(path)=rfd::FileDialog::new().add_filter("Litz 桌面账本",&["bee"]).pick_file(){
                    let data=read(&path,34*1024*1024)?;
                    let raw=sealed::open(sealed::BACKUP,&data,&flow.password)?;
                    let recovered = vault::restore_backup(&raw)?;
                    flow.name=format!("{} · 副本",recovered.name.chars().take(52).collect::<String>());
                    flow.backup=Some(recovered);
                    flow.result=None;flow.password.zeroize();flow.repeat.zeroize();
                }
            }
            if let Some(b)=&flow.backup{
                ui.label(format!("{} · {} · {} 笔",b.name,b.currency,b.rows.len()));
                ui.text_edit_singleline(&mut flow.name);
                restore=ui.button("确认另存为新账本并切换").clicked();
                if ui.button("取消恢复").clicked(){flow.backup=None;}
            }
            Ok(())
        }).inner?;
        if restore {
            let local = flow.backup.as_ref().ok_or(CHANGED)?.clone();
            let name = flow.name.clone();
            return self.restore_book(store, local, name);
        }
        ui.add_space(12.);
        self.mirror.ui(ui, book)?;
        let mut selection = None;
        let mut history = None;
        ui.add_space(12.);
        ui.group(|ui| {
            ui.strong("订阅与设备续费");
            ui.label(
                "本次记账使用今天的日期，周期计划可带入到期日。仅预填名称与日期，金额由你确认。",
            );
            ui.weak("按同名备注提示已有支出与计划。请先核对，避免重复记账。");
            let mut sources = flow.suggestions.clone();
            sources.extend([
                ("设备", "VPS 租金".into(), None),
                ("订阅", "域名续费".into(), None),
            ]);
            let mut seen = HashSet::new();
            for (_, label, _) in &mut sources {
                *label = label.trim().chars().take(300).collect();
            }
            sources.retain(|item| !item.1.is_empty() && seen.insert(item.clone()));
            let mut matches: BTreeMap<_, (Option<NaiveDate>, usize)> = sources
                .iter()
                .map(|(_, name, _)| (name.as_str(), (None, 0)))
                .collect();
            for row in &book.rows {
                if row.kind == Kind::Expense {
                    if let Some((last, _)) = matches.get_mut(row.note.as_str()) {
                        *last = (*last).max(Some(row.at.with_timezone(&Local).date_naive()));
                    }
                }
            }
            for p in book
                .plans
                .iter()
                .filter(|p| p.enabled && p.template.kind == Kind::Expense)
            {
                if let Some((_, n)) = matches.get_mut(p.template.note.as_str()) {
                    *n += 1;
                }
            }
            for (i, (kind, name, due)) in sources.iter().enumerate() {
                ui.push_id(i, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        ui.label(format!("{kind} · {name}"));
                        if let Some(date) = due {
                            ui.weak(format!("到期 {date}"));
                        }
                        let (last, active) = matches[name.as_str()];
                        if let Some(day) = last {
                            ui.weak(format!("最近支出 {day}"));
                        }
                        if active > 0 {
                            ui.strong(format!("已有 {active} 个启用计划"));
                        }
                        if ui.button("本次记账").clicked() {
                            selection = Some((*kind, name.clone(), None, false));
                        }
                        if ui.button("周期计划").clicked() {
                            selection = Some((
                                *kind,
                                name.clone(),
                                due.filter(|d| *d >= Local::now().date_naive()),
                                true,
                            ));
                        }
                        if ui.link("查历史").clicked() {
                            history = Some(name.clone());
                        }
                    });
                });
            }
        });
        if let Some(text) = history {
            let mut filter = Filter {
                text,
                kind: Some(Kind::Expense),
                all_dates: true,
                ..Filter::default()
            };
            filter.extra.note_only = true;
            self.act(ui.ctx(), store, Action::Find(filter))?;
            self.exchange = Default::default();
        } else if let Some((kind, name, due, repeat)) = selection {
            self.prefill_expense(kind, &name, due, repeat);
        }
        Ok(())
    }
}
