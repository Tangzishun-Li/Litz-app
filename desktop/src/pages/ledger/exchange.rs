//! Explicit transfer from the active local book. No cloud credentials or host snapshots.
mod bills;
pub(super) mod mirror;
mod sealed;
mod sheet;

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
        self.sheet == Sheet::Exchange && !self.local.private && !self.locked
    }

    pub(crate) fn renewals(&mut self, suggestions: Vec<Cost>) {
        if self.sheet == Sheet::Exchange {
            self.exchange.suggestions = suggestions;
        }
    }

    pub(crate) fn quick_entry(&mut self, ctx: &egui::Context, store: &mut Store) {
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
                    .totals(&book.balances(None))
                    .ok()?;
                Some((
                    format!("净资产  {}", cash(assets - debt)),
                    format!("资产 {} · 负债 {}", cash(assets), cash(debt)),
                ))
            }
            _ => None,
        }
    }

    pub(super) fn exchange_ui(&mut self, ui: &mut Ui, store: &mut Store) {
        if !self.current().is_ok_and(|v| v.context.is_none()) || self.locked || self.local.private {
            return;
        }
        if self.synthetic {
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
        let mut import = false;
        ui.group(|ui| -> Result<()> {
            ui.strong("流水文件");
            ui.label("微信、支付宝和自定义 CSV / XLSX · 仅读取首张工作表，最大 16 MiB。CSV 为明文，不含附件。");
            let (open,output)=ui.horizontal_wrapped(|ui|(ui.button("选择账单").clicked(),ui.button("导出明文 CSV").clicked())).inner;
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
                    ui.label(format!("新增 {} · 重复 {} · 非收支或已关闭 {} · 异常 {}",plan.rows.len(),plan.skipped,plan.ignored,plan.count));
                    for (line,e) in &plan.errors{ui.weak(format!("第 {line} 行  {e}"));}
                    if !plan.rows.is_empty(){
                        for r in plan.rows.iter().skip(flow.page*10).take(10){
                            ui.label(format!("{}   {}   {}   {}   {}",Zone::Local.show(r.at).format(FORMAT),
                                r.kind.label(),money(r.amount,&r.currency),r.category,r.account_label()));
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
            local.accept(flow.preview.as_ref().ok_or(CHANGED)?.rows.clone())?;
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
        let mut restore = false;
        ui.group(|ui|->Result<()>{
            ui.strong("加密备份与恢复");
            ui.label("保存当前桌面账本、附件和计划，不含连接信息。恢复为新账本，自动入账初始暂停。请牢记密码。");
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
                    let raw=Zeroizing::new(serde_json::to_vec(book).map_err(|_|STORAGE)?);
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
                    let mut recovered:LocalBook=serde_json::from_slice(&raw).map_err(|_|"无法识别桌面账本备份。")?;
                    recovered.validate()?;
                    for plan in &mut recovered.plans { plan.enabled=false; }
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
        let mut plan = None;
        ui.add_space(12.);
        ui.group(|ui| {
            ui.strong("订阅与设备续费");
            ui.label("只预填名称和到期日。请核对周期并填写实际金额，保存前不会记账。");
            ui.horizontal_wrapped(|ui| {
                if ui.button("VPS 租金").clicked() {
                    plan = Some(("设备", "VPS 租金".into(), None));
                }
                if ui.button("域名续费").clicked() {
                    plan = Some(("订阅", "域名续费".into(), None));
                }
            });
            for (i, (kind, name, due)) in flow.suggestions.iter().enumerate() {
                let date = due.map(|s| format!(" · {s}")).unwrap_or_default();
                if ui
                    .push_id(i, |ui| {
                        ui.button(format!("{kind} · {name}{date}")).clicked()
                    })
                    .inner
                {
                    plan = Some((
                        *kind,
                        name.clone(),
                        due.filter(|d| *d >= Local::now().date_naive()),
                    ));
                }
            }
        });
        if let Some((kind, name, due)) = plan {
            self.plan_expense(kind, &name, due);
        }
        Ok(())
    }
}
