use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use chrono::{Local, NaiveDateTime, TimeZone};
use sha2::{Digest, Sha256};
use std::io::{Read as IoRead, Write as IoWrite};
use std::sync::Arc;

const LIMIT: u64 = 8 * 1024 * 1024;
const FILE_ERROR: &str = "请选择不超过 8 MiB 的可读文件。";
const CSV_ERROR: &str = "无法读取 Litz 本机 CSV。请检查表头、日期、金额、币种及交易编号。";
const HEADER: &str = "交易时间,收支,金额,币种,分类,账户,转入账户,标签,备注,不计入统计,不计入预算,交易单号,本位币金额,转入金额,本位币,转入币种";

#[derive(Clone)]
pub(super) struct Attachment {
    bytes: Arc<Vec<u8>>,
    suffix: String,
    digest: String,
}
impl Attachment {
    pub(super) fn pick(receipt: bool) -> Result<Option<Self>> {
        let extensions: &[&str] = if receipt {
            &["png", "jpg", "jpeg", "webp", "pdf"]
        } else {
            &["csv", "tsv", "xlsx"]
        };
        let Some(path) = rfd::FileDialog::new()
            .add_filter(if receipt { "小票" } else { "账单" }, extensions)
            .pick_file()
        else {
            return Ok(None);
        };
        let suffix = path
            .extension()
            .and_then(|v| v.to_str())
            .ok_or(FILE_ERROR)?
            .to_ascii_lowercase();
        require(extensions.contains(&suffix.as_str()), FILE_ERROR)?;
        let file = std::fs::File::open(path).map_err(|_| FILE_ERROR)?;
        let metadata = file.metadata().map_err(|_| FILE_ERROR)?;
        require(
            metadata.is_file() && (1..=LIMIT).contains(&metadata.len()),
            FILE_ERROR,
        )?;
        let mut raw = Vec::with_capacity(metadata.len() as usize);
        file.take(LIMIT + 1)
            .read_to_end(&mut raw)
            .map_err(|_| FILE_ERROR)?;
        require(raw.len() as u64 == metadata.len(), FILE_ERROR)?;
        Ok(Some(Self {
            digest: hex::encode(Sha256::digest(&raw)),
            bytes: Arc::new(raw),
            suffix,
        }))
    }
    pub(super) fn caption(&self) -> String {
        format!(
            "{} · {} 字节 · SHA-256 {}…",
            self.suffix,
            self.bytes.len(),
            &self.digest[..12]
        )
    }
    pub(super) async fn upload<W: Wire>(
        &self,
        s: &mut Session<W>,
        ctx: &Context,
    ) -> Result<String> {
        let name = format!("Litz-{}.{}", &self.digest[..12], self.suffix);
        let args = json!({"ledger_id":ctx.book.id,"file_name":name,"content_base64":STANDARD.encode(self.bytes.as_slice())});
        let reply = s.call(Tool::Upload, args).await?;
        let id = required(&reply, "file_id")?;
        require(
            reply["ledger_id"] == ctx.book.id
                && reply["sha256"] == self.digest
                && reply["size"] == self.bytes.len()
                && safe_id(&id),
            INVALID,
        )?;
        Ok(id)
    }
}

pub(super) async fn image<W: Wire>(s: &mut Session<W>, item: &V) -> Result<egui::ColorImage> {
    let id = required(item, "cloudFileId")?;
    let size = item["fileSize"].as_u64().ok_or(INVALID)?;
    require(
        size <= 2 * 1024 * 1024 && field(item, "mimeType").starts_with("image/"),
        "仅支持预览 2 MiB 以内的小票图片。",
    )?;
    let result = s.resource("attachments", &id).await?;
    let bytes = STANDARD
        .decode(field(&result, "blob"))
        .map_err(|_| INVALID)?;
    require(
        bytes.len() as u64 == size && item["cloudSha256"] == hex::encode(Sha256::digest(&bytes)),
        INVALID,
    )?;
    crate::pages::books::runtime::decode_bitmap(&bytes, 1800).map_err(|_| "图片过大或无法识别。")
}

pub(super) async fn export<W: Wire>(s: &mut Session<W>, ctx: &Context) -> Result<Outcome> {
    let meta = s
        .call(Tool::Export, json!({"ledger_id":ctx.book.id}))
        .await?;
    let id = required(&meta, "export_id")?;
    let count = meta["row_count"].as_u64().ok_or(INVALID)?;
    require(
        count <= 50000 && meta["resource_uri"] == format!("beecount://exports/{id}"),
        INVALID,
    )?;
    let value = s.resource("exports", &id).await?;
    let bytes = field(&value, "text").as_bytes();
    require(
        !bytes.is_empty() && meta["sha256"] == hex::encode(Sha256::digest(bytes)),
        INVALID,
    )?;
    Ok(Outcome::Export(bytes.to_vec(), count))
}

pub(super) fn save(bytes: &[u8]) -> Result<bool> {
    let Some(path) = rfd::FileDialog::new()
        .set_file_name("Litz-Cloud.csv")
        .add_filter("CSV", &["csv"])
        .save_file()
    else {
        return Ok(false);
    };
    require(
        path.extension()
            .and_then(|x| x.to_str())
            .is_some_and(|v| v.eq_ignore_ascii_case("csv")),
        "文件名应以 .csv 结尾。",
    )?;
    let parent = path.parent().ok_or("保存位置不可用。")?;
    let mut temp = tempfile::NamedTempFile::new_in(parent).map_err(|_| "无法创建文件。")?;
    temp.write_all(bytes).map_err(|_| "无法写入文件。")?;
    temp.as_file().sync_all().map_err(|_| "无法写入文件。")?;
    temp.persist_noclobber(path)
        .map_err(|_| "文件已存在或无法写入，请换用新文件名。")?;
    Ok(true)
}

#[derive(Clone)]
pub(in crate::pages::ledger) struct UploadForm {
    input: Option<Attachment>,
    local: bool,
    start: String,
    source_id: String,
    error: Option<&'static str>,
}
impl Default for UploadForm {
    fn default() -> Self {
        Self {
            input: None,
            local: false,
            start: "1".into(),
            source_id: String::new(),
            error: None,
        }
    }
}
impl UploadForm {
    pub(super) fn show(
        &mut self,
        ui: &mut Ui,
        write: bool,
        export_rows: Option<u64>,
        next: &mut Next,
    ) {
        card(ui, |ui| {
            title(ui, "导出账本");
            muted(
                ui,
                "导出全部流水。服务会保存 CSV 快照，下载后可另存为明文文件。",
            );
            if button(ui, "生成 CSV 快照") {
                *next = Next::Load(Request::Export);
            }
            if let Some(count) = export_rows {
                ui.label(format!("已核对快照摘要 · {count} 笔"));
                if primary(ui, "保存到电脑") {
                    *next = Next::Save;
                }
            }
        });
        if !write {
            return;
        }
        card(ui, |ui| {
            title(ui, "导入账单");
            if button(ui, "最近导入与撤销") {
                *next = Next::Load(Request::ImportHistory);
            }
            ui.horizontal_wrapped(|ui| {
                ui.selectable_value(&mut self.local, false, "CSV / TSV / XLSX");
                ui.selectable_value(&mut self.local, true, "迁移 Litz 本机 CSV");
            });
            if button(ui, "选择文件") {
                match Attachment::pick(false) {
                    Ok(Some(file)) => {
                        self.input = Some(file);
                        self.start = "1".into();
                        self.error = None;
                    }
                    Ok(None) => {}
                    Err(err) => {
                        self.input = None;
                        self.error = Some(err);
                    }
                }
            }
            if let Some(file) = &self.input {
                ui.label(file.caption());
                input(ui, "起始数据行 · 不含表头", &mut self.start, "1", 5);
                if self.local {
                    muted(
                        ui,
                        "仅发送本批最多 200 笔。按本机时区解释时间，分类与账户名称需与云端一致。",
                    );
                } else {
                    input(
                        ui,
                        "唯一交易单号列名",
                        &mut self.source_id,
                        "选填，默认按文件和行号去重",
                        120,
                    );
                    muted(
                        ui,
                        "服务会保存整个原文件并匹配字段。预览不会直接入账，每批最多 200 行。",
                    );
                }
                if primary(ui, "确认发送并核对预览") {
                    if self
                        .start
                        .parse::<usize>()
                        .is_ok_and(|v| (1..=50000).contains(&v))
                    {
                        *next = Next::Load(Request::ImportPreview(Box::new(self.clone())));
                    } else {
                        self.error = Some("起始行应为 1 到 50000。");
                    }
                }
            }
            if let Some(e) = self.error {
                ui.colored_label(ui.visuals().error_fg_color, e);
            }
        });
    }
    pub(super) async fn preview<W: Wire>(
        &self,
        s: &mut Session<W>,
        ctx: &Context,
    ) -> Result<(V, String)> {
        let offset = self
            .start
            .parse::<usize>()
            .ok()
            .filter(|v| (1..=50000).contains(v))
            .ok_or(CSV_ERROR)?
            - 1;
        let file = self.input.as_ref().ok_or(FILE_ERROR)?;
        let (plan, count) = if self.local {
            require(file.suffix == "csv", CSV_ERROR)?;
            let text = std::str::from_utf8(&file.bytes).map_err(|_| CSV_ERROR)?;
            let (items, total) = local_rows(text, offset, ctx)?;
            let args =
                json!({"ledger_id":ctx.book.id,"candidates":items,"time_zone":ctx.zone.name()});
            (s.call(Tool::Plan, args).await?, total)
        } else {
            let id = file.upload(s, ctx).await?;
            let mut args = json!({"file_id":id,"offset":offset,"time_zone":ctx.zone.name(),"source_system":"litz-file"});
            if !self.source_id.trim().is_empty() {
                args["source_id_column"] = json!(self.source_id.trim());
            }
            let mut response = s.call(Tool::PlanFile, args).await?;
            require(
                response["file_id"] == id && response["file_sha256"] == file.digest,
                INVALID,
            )?;
            require(
                response["plan"].is_object(),
                "未生成导入计划。请核对列名、日期与金额。",
            )?;
            (
                response["plan"].take(),
                response["total_rows"].as_u64().ok_or(INVALID)? as usize,
            )
        };
        let end = offset + array(&plan["data"], "items")?.len();
        let mut caption = format!("本批第 {}–{} 行，共 {} 行。", offset + 1, end, count);
        if end < count {
            caption.push_str(&format!("下批请从第 {} 行继续。", end + 1));
        }
        Ok((plan, caption))
    }
}

fn local_rows(text: &str, offset: usize, ctx: &Context) -> Result<(Vec<V>, usize)> {
    let mut chars = text.trim_start_matches('\u{feff}').chars().peekable();
    let mut row: Vec<String> = Vec::new();
    let mut cell = String::new();
    let (mut quoted, mut closed, mut header) = (false, false, false);
    let mut items = vec![];
    let mut total = 0;
    loop {
        let value = chars.next();
        if quoted {
            match value {
                Some('"') if chars.peek() == Some(&'"') => {
                    chars.next();
                    cell.push('"');
                }
                Some('"') => {
                    quoted = false;
                    closed = true;
                }
                Some(c) => cell.push(c),
                None => return Err(CSV_ERROR),
            }
        } else {
            match value {
                Some('"') if cell.is_empty() && !closed => quoted = true,
                Some('"') => return Err(CSV_ERROR),
                Some(',') | Some('\r') | Some('\n') | None => {
                    row.push(std::mem::take(&mut cell));
                    closed = false;
                    require(row.len() <= 16, CSV_ERROR)?;
                    if value == Some(',') {
                        continue;
                    }
                    if value == Some('\r') && chars.peek() == Some(&'\n') {
                        chars.next();
                    }
                    if row.iter().any(|v| !v.trim().is_empty()) {
                        require(row.len() == 16, CSV_ERROR)?;
                        if !header {
                            require(row.join(",") == HEADER, CSV_ERROR)?;
                            header = true;
                        } else {
                            if total >= offset && items.len() < 200 {
                                for value in &mut row {
                                    if value.strip_prefix('\'').is_some_and(|s| {
                                        s.trim_start().starts_with(['=', '+', '-', '@', '\''])
                                    }) {
                                        value.remove(0);
                                    }
                                }
                                items.push(candidate(&row, ctx)?);
                            }
                            total += 1;
                            require(total <= 50000, "每份账单最多 50000 行。")?;
                        }
                    }
                    row.clear();
                    if value.is_none() {
                        break;
                    }
                }
                Some(c) => {
                    require(!closed, CSV_ERROR)?;
                    cell.push(c);
                }
            }
        }
        require(cell.len() <= 32768, CSV_ERROR)?;
    }
    require(!items.is_empty(), CSV_ERROR)?;
    Ok((items, total))
}

fn migration_amount(raw: &str, unit: &str) -> Result<Amount> {
    // A desktop CSV stores four digits even for whole yen. Only discard insignificant zeros.
    let amount = decimal(raw, 4, 10).map_err(|_| CSV_ERROR)?;
    let step = 10_i128.pow(4 - scale(unit) as u32);
    require(
        amount > 0 && amount % step == 0,
        "请先核对本机 CSV 的金额、本位币金额与币种精度。不会自动舍入。",
    )?;
    Ok(amount)
}

fn candidate(row: &[String], ctx: &Context) -> Result<V> {
    let date =
        NaiveDateTime::parse_from_str(&row[0], "%Y-%m-%d %H:%M:%S").map_err(|_| CSV_ERROR)?;
    let at = Local.from_local_datetime(&date).single().ok_or(WHEN)?;
    let kind = match row[1].as_str() {
        "支出" => "expense",
        "收入" => "income",
        "转账" => "transfer",
        _ => return Err(CSV_ERROR),
    };
    let unit = &row[3];
    let amount = migration_amount(&row[2], unit)?;
    require(
        amount > 0
            && !row[11].trim().is_empty()
            && row[11].chars().count() <= 255
            && (row[14].is_empty() || row[14] == ctx.book.currency)
            && matches!(row[9].as_str(), "0" | "1")
            && matches!(row[10].as_str(), "0" | "1"),
        CSV_ERROR,
    )?;
    let mut tx = json!({"tx_type":kind,"amount":as_number(amount)?,"happened_at":at.to_rfc3339(),
        "currency":unit,"note":row[8],"exclude_from_stats":row[9]=="1","exclude_from_budget":row[10]=="1"});
    if kind == "transfer" {
        require(
            !row[5].is_empty()
                && !row[6].is_empty()
                && row[5] != row[6]
                && (row[15].is_empty() || row[15] == *unit)
                && (row[13].is_empty() || migration_amount(&row[13], unit)? == amount),
            "仅支持同币种等额转账。",
        )?;
        tx["from_account"] = json!(row[5]);
        tx["to_account"] = json!(row[6]);
    } else {
        if !row[4].is_empty() {
            tx["category"] = json!(row[4]);
        }
        if !row[5].is_empty() {
            tx["account"] = json!(row[5]);
        }
        if !row[12].is_empty() {
            tx["native_amount"] = as_number(migration_amount(&row[12], &ctx.book.currency)?)?;
        }
    }
    if !row[7].is_empty() {
        let tags = row[7]
            .split('|')
            .map(|s| s.replace("%7C", "|").replace("%25", "%"))
            .collect::<Vec<_>>();
        tx["tags"] = json!(tags);
    }
    Ok(json!({"transaction":tx,"sources":[{"source_system":"litz","source_id":row[11]}]}))
}

pub(super) fn history(ui: &mut Ui, rows: &[V], next: &mut Next) {
    title(ui, "最近十次导入");
    if rows.is_empty() {
        muted(ui, "云端暂无导入计划。");
    }
    for row in rows {
        let status = match field(row, "status") {
            "ready" => "待确认",
            "completed" => "已导入",
            "undone" => "已撤销",
            _ => "需核对",
        };
        if button(ui, &format!("{} · {}", field(row, "created_at"), status)) {
            if let Some(version) = row["revision"].as_u64() {
                *next = Next::Load(Request::Plan(field(row, "id").into(), version));
            }
        }
    }
}
pub(super) fn review(ui: &mut Ui, plan: &V, caption: &str, write: bool, next: &mut Next) {
    let data = &plan["data"];
    let Some(rows) = data["items"].as_array() else {
        return;
    };
    let ready = rows.iter().filter(|r| r["status"] == "ready").count();
    let existing = rows.iter().filter(|r| r["status"] == "existing").count();
    let errors = data["errors"].as_array().map_or(0, Vec::len);
    let undo = plan["status"] == "completed";
    let summary = format!("新增 {ready} 笔 · 已存在 {existing} 笔 · 问题 {errors} 处");
    title(ui, &summary);
    muted(ui, caption);
    let can_apply = plan["status"] == "ready" && data["ready"] == true;
    if plan["status"] == "undone" {
        muted(ui, "本计划已撤销。");
    } else if !undo && !can_apply {
        muted(ui, "存在相似记录或字段问题，请检查源文件后重新预览。");
    }
    for row in rows {
        let status = match field(row, "status") {
            "ready" if undo => "已新增",
            "ready" => "新增",
            "existing" => "已存在",
            "review_required" => "相似",
            _ => "需核对",
        };
        let tx = &row["transaction"];
        ui.label(format!(
            "{} · {} · {} {} {} · {} · {}",
            status,
            field(tx, "happened_at"),
            field(tx, "tx_type"),
            tx["amount"],
            field(tx, "currency"),
            field(tx, "category"),
            field(tx, "note")
        ));
    }
    if write && ready > 0 && (undo || can_apply) {
        let label = if undo {
            "撤销本次导入"
        } else {
            "导入已核对流水"
        };
        if primary(ui, label) {
            let effect = if undo {
                "只删除本次导入新增且之后未修改的交易。"
            } else {
                "每 50 笔独立提交，中断后请核对结果。"
            };
            let args =
                json!({"plan_id":plan["id"],"expected_revision":plan["revision"],"confirm":true});
            *next = Next::Review(Box::new(Command::new(
                if undo { Tool::Undo } else { Tool::Import },
                args,
                label,
                format!("{summary}\n{effect}"),
                true,
            )));
        }
    }
}
