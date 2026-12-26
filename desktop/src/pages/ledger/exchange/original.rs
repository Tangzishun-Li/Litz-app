//! Import the portable BeeCount 4.2 export into independent local books.
//! No YAML object construction, service settings, extraction or network lookups.
use super::{bills, local, model::*};
use base64::{engine::general_purpose::STANDARD, Engine};
use chrono::{Datelike, Days, Local, Months, NaiveDate};
use egui::{TextEdit, Ui};
use std::{
    collections::{BTreeMap, BTreeSet},
    io::{Cursor, Read},
    path::Path,
};

const BAD: &str = "请选择原版蜜蜂记账「导出全部数据」生成的 ZIP，勿手工修改目录或配置。";
const BAD_YAML: &str =
    "无法识别配置。请选择 BeeCount 导出的 UTF-8 YAML 或 YML 文件，或改用完整导出 ZIP。";
const EMPTY_YAML: &str = "配置中没有可迁入的本机资料。请在原版勾选账本、账户、分类、标签、预算或周期，并一同导出关联账本。";
const YAML_LIMIT: &str = "配置文件最多 4 MiB、64 个账本和 1 万条配置，请在原版分批导出。";
const LARGE: &str = "文件超过迁移上限，请在原版分账本导出 CSV 后分别导入。";
const MIB: usize = 1024 * 1024;
const PERIOD: &str = "周期资料无法匹配。";
type Config = BTreeMap<String, Vec<Item>>;
#[derive(Default)]
struct Item {
    values: BTreeMap<String, String>,
    tags: Vec<String>,
}
impl Item {
    fn field(&self, key: &str) -> &str {
        self.values.get(key).map_or("", |s| s.trim())
    }
    fn currency(&self) -> Result<String> {
        let code = match self.field("currency") {
            "" => "CNY".to_owned(),
            s => s.to_ascii_uppercase(),
        };
        require(local::currency_code(&code), "备份存在不支持的币种。")?;
        Ok(code)
    }
    fn integer(&self, key: &str, default: u32) -> Result<u32> {
        match self.field(key) {
            "" => Ok(default),
            s => s.parse().map_err(|_| BAD),
        }
    }
}
fn items<'a>(cfg: &'a Config, key: &str) -> &'a [Item] {
    cfg.get(key).map_or(&[], Vec::as_slice)
}

fn budget_start(cfg: &Config, name: &str, hints: &mut Vec<String>) -> u32 {
    let days: BTreeSet<_> = items(cfg, "budgets")
        .iter()
        .filter(|b| b.field("ledger_name") == name)
        .map(|b| b.integer("start_day", 1).unwrap_or(0))
        .collect();
    let first = days
        .first()
        .copied()
        .filter(|n| days.len() == 1 && (1..=28).contains(n))
        .unwrap_or(1);
    if days.iter().any(|d| *d != first) {
        hints.push(format!(
            "「{name}」的预算起算日不一致或超出范围，暂按每月 1 日，请在预览中核对。"
        ));
    }
    first
}

fn scalar(raw: &str) -> Result<String> {
    if raw.starts_with('"') {
        return serde_json::from_str::<String>(raw).map_err(|_| BAD);
    }
    let n = raw.strip_prefix('-').unwrap_or(raw);
    let (whole, fraction) = n.split_once('.').unwrap_or((n, ""));
    require(
        !whole.is_empty()
            && whole.len() <= 18
            && fraction.len() <= 20
            && whole
                .bytes()
                .chain(fraction.bytes())
                .all(|b| b.is_ascii_digit()),
        BAD,
    )?;
    Ok(raw.to_owned())
}
fn config(data: &[u8], standalone: bool) -> Result<Config> {
    let text = std::str::from_utf8(data)
        .map_err(|_| BAD)?
        .trim_start_matches('\u{feff}');
    let mut output = Config::new();
    let mut section = "";
    let mut nested = false;
    let mut compact = false;
    let mut count = 0;
    for line in text.lines() {
        require(line.len() <= 65536, LARGE)?;
        if line.trim().is_empty() || line.trim_start().starts_with('#') {
            continue;
        }
        let text = line.trim_start_matches(' ');
        let spaces = line.len() - text.len();
        if spaces == 0 {
            section = text.strip_suffix(':').unwrap_or("");
            if matches!(
                section,
                "ledgers"
                    | "app_settings"
                    | "accounts"
                    | "categories"
                    | "tags"
                    | "budgets"
                    | "recurring_transactions"
            ) {
                require(output.insert(section.into(), vec![]).is_none(), BAD)?;
            }
            nested = false;
            continue;
        }
        let Some(group) = output.get_mut(section) else {
            continue;
        };
        if section == "app_settings" {
            if standalone {
                continue;
            }
            if let Some((
                key @ ("default_income_account_name" | "default_expense_account_name"),
                raw,
            )) = text.split_once(": ")
            {
                if spaces == 2 {
                    if group.is_empty() {
                        group.push(Item::default());
                    }
                    group[0].values.insert(key.into(), scalar(raw)?);
                }
            }
            continue;
        }
        // The standalone exporter puts the first field on the dash line;
        // the portable ZIP exporter uses a separate line and JSON quoting.
        let first = standalone && spaces == 4 && text.starts_with("- ");
        if spaces == 4 && (text == "-" || first) {
            count += 1;
            require(count <= 10000, LARGE)?;
            group.push(Item::default());
            nested = false;
            compact = first;
            if !first {
                continue;
            }
        }
        let (spaces, text) = if first {
            (6, &text[2..])
        } else {
            (spaces, text)
        };
        match (spaces, text) {
            (2, "items:" | "items: []") => {}
            (6, _) => {
                let item = group.last_mut().ok_or(BAD)?;
                nested = text == "tag_names:";
                if let Some((key, raw)) = text.split_once(": ") {
                    if standalone && section == "recurring_transactions" && key == "tag_names" {
                        require(item.tags.is_empty(), BAD)?;
                        item.tags = serde_json::from_str::<Vec<String>>(raw).map_err(|_| BAD)?;
                        require(item.tags.len() <= 32, BAD)?;
                    }
                    if matches!(
                        key,
                        "name"
                            | "currency"
                            | "type"
                            | "created_at"
                            | "initial_balance"
                            | "bank_name"
                            | "credit_limit"
                            | "billing_day"
                            | "payment_due_day"
                            | "card_last_four"
                            | "note"
                            | "kind"
                            | "parent_name"
                            | "level"
                            | "sort_order"
                            | "ledger_name"
                            | "category_name"
                            | "account_name"
                            | "to_account_name"
                            | "amount"
                            | "frequency"
                            | "interval"
                            | "start_date"
                            | "end_date"
                            | "day_of_month"
                            | "day_of_week"
                            | "month_of_year"
                            | "currency_code"
                            | "start_day"
                    ) {
                        let value = if compact && section != "tags" && raw.starts_with('"') {
                            raw.strip_prefix('"')
                                .and_then(|v| v.strip_suffix('"'))
                                .ok_or(BAD)?
                                .to_owned()
                        } else {
                            scalar(raw)?
                        };
                        require(item.values.insert(key.into(), value).is_none(), BAD)?;
                    }
                }
            }
            (8, _) if nested => {
                let item = group.last_mut().ok_or(BAD)?;
                require(item.tags.len() < 32, BAD)?;
                item.tags.push(scalar(text.strip_prefix("- ").ok_or(BAD)?)?);
            }
            _ => return Err(BAD),
        }
    }
    require(items(&output, "ledgers").len() <= 64, LARGE)?;
    require(standalone || !items(&output, "ledgers").is_empty(), BAD)?;
    Ok(output)
}

// Fingerprint only the allowlisted records. Export timestamps in comments and
// credentials from other sections never affect the new local book's identity.
fn config_key(cfg: &Config) -> String {
    fn part(dst: &mut String, value: &str) {
        dst.push_str(&value.len().to_string());
        dst.push(':');
        dst.push_str(value);
    }
    let mut data = String::new();
    for key in [
        "accounts",
        "budgets",
        "categories",
        "ledgers",
        "recurring_transactions",
        "tags",
    ] {
        part(&mut data, key);
        for record in items(cfg, key) {
            data.push('-');
            for (k, v) in &record.values {
                part(&mut data, k);
                part(&mut data, v);
            }
            for tag in &record.tags {
                part(&mut data, tag);
            }
        }
    }
    bills::digest(data)
}

fn folder_name(name: &str) -> String {
    let raw: String = name
        .chars()
        .map(|c| {
            if "<>:\"/\\|?*".contains(c) || c.is_ascii_control() {
                '_'
            } else {
                c
            }
        })
        .collect();
    let tail = |c: char| c == '.' || c.is_whitespace();
    let clean = raw.trim().trim_start_matches('.').trim_end_matches(tail);
    if clean.is_empty() {
        return "Ledger".into();
    }
    let base = clean
        .split('.')
        .next()
        .unwrap_or_default()
        .to_ascii_uppercase();
    let reserved = matches!(base.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (base.len() == 4
            && (base.starts_with("COM") || base.starts_with("LPT"))
            && matches!(base.as_bytes()[3], b'1'..=b'9'));
    let mut out = if reserved {
        String::from("_")
    } else {
        String::new()
    };
    out.push_str(clean);
    out.chars()
        .take(55)
        .collect::<String>()
        .trim_end_matches(tail)
        .to_owned()
}

pub(super) fn receipt(data: &[u8]) -> Option<local::Receipt> {
    let format = match image::guess_format(data).ok()? {
        image::ImageFormat::Png => "png",
        image::ImageFormat::Jpeg => "jpg",
        image::ImageFormat::WebP => "webp",
        _ => return None,
    };
    let mut reader = image::ImageReader::new(Cursor::new(data))
        .with_guessed_format()
        .ok()?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(7000);
    limits.max_image_height = Some(7000);
    limits.max_alloc = Some(72 << 20);
    reader.limits(limits);
    let decoded = reader.decode().ok()?;
    if decoded.width() == 0 || decoded.height() == 0 {
        return None;
    }
    Some(local::Receipt {
        format: format.into(),
        content: STANDARD.encode(data),
        extra: vec![],
    })
}

struct Source {
    folder: String,
    name: String,
    unit: String,
    id: String,
    table: Option<bills::Table>,
    custom_name: Option<String>,
    manual_unit: bool,
    rates: BTreeSet<String>,
    incoming: BTreeMap<usize, (String, String)>,
    observed: BTreeMap<String, BTreeSet<String>>,
    unmatched: BTreeMap<(String, String), String>,
    selected: bool,
    first: u32,
    page: usize,
}
pub(super) enum Choice {
    Stay,
    Store(Vec<LocalBook>),
    Cancel,
}
struct Preview {
    books: Vec<LocalBook>,
    warnings: BTreeSet<String>,
    confirmed: bool,
}
pub(super) struct Archive {
    config: Config,
    photos: BTreeMap<String, local::Receipt>,
    missing: bool,
    sources: Vec<Source>,
    rates: BTreeMap<String, String>,
    images: bool,
    preview: Option<Preview>,
    error: String,
    hints: Vec<String>,
}
impl Archive {
    pub(super) fn open_config(path: &Path, known: &BTreeSet<String>) -> Result<Self> {
        let file = std::fs::File::open(path).map_err(|_| BAD_YAML)?;
        require(
            file.metadata()
                .is_ok_and(|m| m.is_file() && m.len() <= (4 * MIB) as u64),
            YAML_LIMIT,
        )?;
        let mut bytes = zeroize::Zeroizing::new(Vec::new());
        file.take((4 * MIB + 1) as u64)
            .read_to_end(&mut bytes)
            .map_err(|_| BAD_YAML)?;
        require(bytes.len() <= 4 * MIB, YAML_LIMIT)?;
        let mut cfg =
            config(&bytes, true).map_err(|e| if e == LARGE { YAML_LIMIT } else { BAD_YAML })?;
        drop(bytes);
        let mut hints = Vec::new();
        let mut currencies = BTreeSet::new();
        let mut accounts = BTreeSet::new();
        for a in items(&cfg, "accounts") {
            require(
                accounts.insert(a.field("name")),
                "存在同名账户，请在原版区分后重新导出。",
            )?;
            require(
                !a.field("currency").is_empty(),
                "账户缺少币种，请在原版补全后重新导出。",
            )?;
            currencies.insert(a.currency()?);
        }
        let skipped = items(&cfg, "categories")
            .iter()
            .filter(|r| !matches!(r.field("kind"), "income" | "expense"))
            .count();
        if skipped > 0 {
            hints.push(format!("已跳过 {skipped} 个非收支分类。"));
        }
        let shared = !accounts.is_empty()
            || !items(&cfg, "tags").is_empty()
            || items(&cfg, "categories").len() > skipped;
        let declared = !items(&cfg, "ledgers").is_empty();
        let bound = |name: &str| local::valid_name(name) && !name.eq_ignore_ascii_case("Unknown");
        let mut names = Vec::new();
        let mut found = BTreeSet::new();
        if declared {
            for item in items(&cfg, "ledgers") {
                let name = item.field("name");
                require(
                    local::valid_name(name) && found.insert(name.to_owned()),
                    "账本名称为空、过长或重名，请在原版区分后重新导出。",
                )?;
                names.push(name.to_owned());
            }
        } else {
            // A budget-only configuration can contain explicit ledger names but
            // no home currencies. Never look up a similarly named local book.
            for entry in items(&cfg, "budgets")
                .iter()
                .chain(items(&cfg, "recurring_transactions"))
            {
                let name = entry.field("ledger_name");
                if bound(name) && found.insert(name.to_owned()) {
                    names.push(name.to_owned());
                }
            }
            if names.is_empty() {
                require(shared, EMPTY_YAML)?;
                names.push(String::new());
                hints.push(
                    "文件没有账本分组。只迁入共用账户期初、分类与标签，请手填新账本名称和本位币。"
                        .into(),
                );
            } else {
                hints.push("文件没有账本分组。仅按预算或周期明确写出的账本名列出候选，请勾选并手填各自本位币。".into());
            }
        }
        require(names.len() <= 64, YAML_LIMIT)?;
        for (key, label) in [("budgets", "预算"), ("recurring_transactions", "周期")] {
            if let Some(records) = cfg.get_mut(key) {
                let total = records.len();
                records.retain(|item| {
                    bound(item.field("ledger_name")) && found.contains(item.field("ledger_name"))
                });
                if records.len() < total {
                    hints.push(format!(
                        "已略过 {} 项未对应到明确账本的{label}。",
                        total - records.len()
                    ));
                }
            }
        }
        let key = config_key(&cfg);
        let mut sources = Vec::new();
        for (i, name) in names.into_iter().enumerate() {
            let unit = items(&cfg, "ledgers")
                .get(i)
                .map_or("", |b| b.field("currency"))
                .to_ascii_uppercase();
            require(
                unit.is_empty() || local::currency_code(&unit),
                "账本币种无效，请在原版核对。",
            )?;
            let id = format!("BCY-{}", bills::digest(format!("4|{key}|{name}")));
            let mut rates = currencies.clone();
            for plan in items(&cfg, "recurring_transactions")
                .iter()
                .filter(|p| p.field("ledger_name") == name)
            {
                if !plan.field("currency_code").is_empty() {
                    rates.insert(plan.field("currency_code").to_ascii_uppercase());
                }
            }
            rates.remove(&unit);
            require(
                rates.len() <= 64 && rates.iter().all(|s| local::currency_code(s)),
                "账户或周期的币种无效，请在原版核对。",
            )?;
            let first = budget_start(&cfg, &name, &mut hints);
            sources.push(Source {
                selected: !unit.is_empty() && !known.contains(&id),
                manual_unit: unit.is_empty(),
                custom_name: name.is_empty().then(String::new),
                first,
                page: 0,
                folder: String::new(),
                name,
                unit,
                id,
                table: None,
                rates,
                incoming: BTreeMap::new(),
                observed: BTreeMap::new(),
                unmatched: BTreeMap::new(),
            });
        }
        Ok(Self {
            config: cfg,
            sources,
            hints,
            photos: BTreeMap::new(),
            missing: false,
            rates: BTreeMap::new(),
            images: false,
            preview: None,
            error: String::new(),
        })
    }

    pub(super) fn open(path: &Path, known: &BTreeSet<String>) -> Result<Self> {
        let file = std::fs::File::open(path).map_err(|_| BAD)?;
        require(
            file.metadata()
                .is_ok_and(|m| m.is_file() && m.len() <= (128 * MIB) as u64),
            LARGE,
        )?;
        let mut zip = zip::ZipArchive::new(file).map_err(|_| BAD)?;
        require(zip.len() <= 8192, LARGE)?;
        let mut paths = BTreeSet::new();
        let mut controls = None;
        let mut photos = BTreeMap::new();
        let mut tables = BTreeMap::new();
        let mut documents = 24 * MIB;
        let mut rows = 0;
        let mut image_capacity = 12 * MIB;
        let mut pictures = 0;
        let mut total = (192 * MIB) as u64;
        for i in 0..zip.len() {
            let entry = zip.by_index(i).map_err(|_| BAD)?;
            let name = entry.name().to_owned();
            require(
                paths.insert(name.clone())
                    && name.len() <= 4096
                    && !name.contains('\\')
                    && !name.chars().any(char::is_control)
                    && entry.enclosed_name().is_some(),
                BAD,
            )?;
            let parts: Vec<_> = name.trim_end_matches('/').split('/').collect();
            require(
                !parts
                    .iter()
                    .any(|p| p.is_empty() || *p == "." || *p == ".."),
                BAD,
            )?;
            total = total.checked_sub(entry.size()).ok_or(LARGE)?;
            if entry.is_dir() {
                continue;
            }
            let journal = matches!(parts.as_slice(), ["ledgers", _, "transactions.csv"]);
            let picture = matches!(parts.as_slice(), ["ledgers", _, "images", _]);
            let max = if name == "config.yaml" {
                documents.min(4 * MIB)
            } else if journal {
                documents.min(bills::MAX)
            } else if picture
                && pictures < 500
                && image_capacity > 0
                && entry.size() <= (4 * MIB) as u64
            {
                4 * MIB
            } else {
                continue;
            };
            let size = entry.size();
            require(size <= max as u64, LARGE)?;
            let mut data = Vec::new();
            entry
                .take(size + 1)
                .read_to_end(&mut data)
                .map_err(|_| BAD)?;
            require(data.len() as u64 == size, BAD)?;
            if picture {
                pictures += 1;
                if let Some(r) = receipt(&data).filter(|r| r.content.len() <= image_capacity) {
                    image_capacity -= r.content.len();
                    photos.insert(name, r);
                }
            } else {
                documents -= data.len();
                if journal {
                    let table = bills::Table::portable(&data)?;
                    rows += table.rows.len();
                    require(tables.len() < 64 && rows <= 40000, LARGE)?;
                    tables.insert(parts[1].to_string(), table);
                } else {
                    controls = Some(config(&data, false)?);
                }
            }
        }
        let cfg = controls.ok_or(BAD)?;
        let mut units = BTreeMap::new();
        for account in items(&cfg, "accounts") {
            require(
                units
                    .insert(account.field("name"), account.currency()?)
                    .is_none(),
                "存在同名账户，请先在原版区分账户后重新导出。",
            )?;
        }
        let mut sources = vec![];
        let mut used = BTreeSet::new();
        let mut hints = Vec::new();
        for item in items(&cfg, "ledgers") {
            let name = item.field("name");
            let unit = item.currency()?;
            let folder = folder_name(item.values.get("name").ok_or(BAD)?);
            require(
                used.insert(folder.to_lowercase()),
                "账本目录名冲突，请在原版区分名称后重新导出。",
            )?;
            let table = tables
                .remove(&folder)
                .ok_or("无法匹配账本目录，请检查是否有重名账本。")?;
            let created = item.field("created_at");
            let id = format!("BC-{}", bills::digest(format!("4|{created}|{unit}|{name}")));
            let mut rates: BTreeSet<String> = units.values().cloned().collect();
            let mut incoming = BTreeMap::new();
            let mut observed = BTreeMap::<String, BTreeSet<String>>::new();
            for (i, row) in table.rows.iter().enumerate() {
                require(row.len() == 12, BAD)?;
                let code = row[4].to_ascii_uppercase();
                rates.insert(code.clone());
                if let Some(other) = units.get(row[7].as_str()).filter(|other| **other != code) {
                    incoming.insert(i + 2, (other.clone(), String::new()));
                }
                let kind = match row[0].to_lowercase().as_str() {
                    "支出" | "expense" | "расход" | "지출" => "expense",
                    "收入" | "income" | "доход" | "수입" => "income",
                    _ => continue,
                };
                let names = observed.entry(kind.into()).or_default();
                for field in [&row[1], &row[2]] {
                    if !field.is_empty() {
                        names.insert(field.clone());
                    }
                }
            }
            let mut unmatched = BTreeMap::new();
            for entry in items(&cfg, "budgets")
                .iter()
                .chain(items(&cfg, "recurring_transactions"))
            {
                if entry.field("ledger_name") != name {
                    continue;
                }
                let kind = match entry.field("type") {
                    "category" => "expense",
                    s => s,
                };
                let raw = entry.field("category_name");
                if !raw.is_empty()
                    && observed
                        .get(kind)
                        .is_some_and(|options| !options.is_empty() && !options.contains(raw))
                {
                    unmatched.insert((kind.to_owned(), raw.to_owned()), String::new());
                }
            }
            for plan in items(&cfg, "recurring_transactions")
                .iter()
                .filter(|p| p.field("ledger_name") == name)
            {
                if !plan.field("currency_code").is_empty() {
                    rates.insert(plan.field("currency_code").to_ascii_uppercase());
                }
            }
            rates.remove(&unit);
            require(
                rates.len() <= 64 && rates.iter().all(|s| local::currency_code(s)),
                "币种无效，请检查原版账户。",
            )?;
            sources.push(Source {
                selected: !known.contains(&id),
                first: budget_start(&cfg, name, &mut hints),
                page: 0,
                folder,
                name: name.into(),
                unit,
                id,
                table: Some(table),
                rates,
                incoming,
                custom_name: None,
                manual_unit: false,
                observed,
                unmatched,
            });
        }
        require(tables.is_empty(), BAD)?;
        Ok(Self {
            config: cfg,
            sources,
            photos,
            missing: paths.contains("missing_files.csv"),
            rates: BTreeMap::new(),
            images: true,
            preview: None,
            error: String::new(),
            hints,
        })
    }

    fn build(
        &self,
        active: &LocalBook,
        library: &local::Library,
        error: &mut String,
    ) -> Result<Preview> {
        let mut names: BTreeSet<_> = std::iter::once(active)
            .chain(&library.others)
            .map(|b| b.name.clone())
            .collect();
        let mut ids: BTreeSet<_> = std::iter::once(active)
            .chain(&library.others)
            .map(|b| b.id.clone())
            .collect();
        let mut capacity = 12 * MIB;
        let mut warnings = BTreeSet::new();
        let mut books = Vec::new();
        if self.sources.first().is_some_and(|s| s.table.is_none()) {
            require(
                self.sources.iter().filter(|s| s.selected).count() + names.len() <= 64,
                "本次迁入后将超过 64 个账本，请减少选择。",
            )?;
        }
        for source in self.sources.iter().filter(|s| s.selected) {
            require(
                ids.insert(source.id.clone()),
                "已有同源账本，本次不会重复写入。",
            )?;
            let provided = source.custom_name.as_deref().unwrap_or(&source.name).trim();
            require(
                local::valid_name(provided),
                "请填写独立账本名称，最多 64 个字符。",
            )?;
            require(
                local::currency_code(&source.unit),
                "请手动填写新账本的三位本位币代码。",
            )?;
            let mut name = provided.to_owned();
            let mut suffix = 0;
            while !names.insert(name.clone()) {
                suffix += 1;
                name = format!(
                    "{} · BeeCount {suffix}",
                    provided.chars().take(48).collect::<String>().trim_end()
                );
            }
            let mut book = LocalBook {
                id: source.id.clone(),
                name,
                first: source.first,
                currency: source.unit.clone(),
                categories: vec![],
                ..LocalBook::default()
            };
            for currency in &source.rates {
                if currency == &source.unit {
                    continue;
                }
                let value = self
                    .rates
                    .get(&format!("{currency}/{}", source.unit))
                    .ok_or("请补全正数汇率，最多四位小数。")?;
                book.rates.insert(
                    currency.clone(),
                    amount(value, 8).map_err(|_| "请补全正数汇率，最多四位小数。")?,
                );
            }
            let mut received = BTreeMap::new();
            for (&line, (_, value)) in &source.incoming {
                received.insert(
                    line,
                    amount(value, 10).map_err(|_| "跨币转账请核对原版账单，逐笔补填到账金额。")?,
                );
            }
            populate(&self.config, source, &mut book, &mut warnings)?;
            let Some(table) = &source.table else {
                require(
                    !items(&self.config, "ledgers").is_empty()
                        || !book.accounts.is_empty()
                        || !book.categories.is_empty()
                        || !book.tags.is_empty()
                        || !book.plans.is_empty()
                        || book.budget.is_some(),
                    EMPTY_YAML,
                )?;
                books.push(book);
                continue;
            };
            let batch = table.plan_with(&book, Some(&received))?;
            if batch.count + batch.skipped + batch.ignored != 0 {
                let lines = batch
                    .errors
                    .iter()
                    .map(|(line, what)| format!("第 {line} 行 {what}"))
                    .collect::<Vec<_>>();
                *error = format!("「{}」已阻止不完整迁移。{}", book.name, lines.join(" · "));
                return Err("请检查原版流水和账户资料。");
            }
            let mut skipped = 0usize;
            for (id, files) in &batch.attachments {
                skipped += files.len();
                if !self.images {
                    continue;
                }
                let mut selected: Option<local::Receipt> = None;
                for file in files {
                    let path = format!("ledgers/{}/images/{file}", source.folder);
                    if let Some(photo) = self
                        .photos
                        .get(&path)
                        .filter(|photo| photo.content.len() <= capacity)
                    {
                        match &mut selected {
                            Some(first) if first.extra.len() < 8 => first.extra.push(photo.clone()),
                            Some(_) => break,
                            None => selected = Some(photo.clone()),
                        }
                        capacity -= photo.content.len();
                        skipped -= 1;
                    }
                }
                if let Some(photo) = selected {
                    book.receipts.insert(id.clone(), photo);
                }
            }
            if skipped > 0 {
                warnings.insert(format!(
                    "「{}」有 {skipped} 个附件未带入，可能因缺失、格式、空间上限或同笔多图。",
                    book.name
                ));
            }
            batch.apply(&mut book)?;
            for ((kind, raw), label) in &source.unmatched {
                if label.is_empty() {
                    continue;
                }
                let direction = if kind == "income" {
                    Kind::Income
                } else {
                    Kind::Expense
                };
                require(book.category(direction, label).is_some(), BAD)?;
                if direction == Kind::Expense {
                    if let Some(cap) = book.limits.remove(raw) {
                        require(
                            book.limits.insert(label.clone(), cap).is_none(),
                            "同一分类不能绑定两个预算。",
                        )?;
                    }
                }
                for plan in &mut book.plans {
                    if plan.template.kind == direction && plan.template.category == *raw {
                        plan.template.category.clone_from(label);
                    }
                }
            }
            book.validate()?;
            books.push(book);
        }
        require(!books.is_empty(), "请选择需要迁移的账本。")?;
        Ok(Preview {
            books,
            warnings,
            confirmed: false,
        })
    }

    pub(super) fn ui(
        &mut self,
        ui: &mut Ui,
        active: &LocalBook,
        library: &local::Library,
    ) -> Result<Choice> {
        let known: BTreeSet<_> = std::iter::once(active)
            .chain(&library.others)
            .map(|b| b.id.as_str())
            .collect();
        let yaml = self.sources.first().is_some_and(|s| s.table.is_none());
        ui.label(format!(
            "已识别 {} 个账户、{} 个分类、{} 个标签、{} 个周期和 {} 项预算。",
            items(&self.config, "accounts").len(),
            items(&self.config, "categories").len(),
            items(&self.config, "tags").len(),
            items(&self.config, "recurring_transactions").len(),
            items(&self.config, "budgets").len()
        ));
        ui.weak(if yaml { "配置不含历史流水和小票。各新账本独立保留共用账户期初、分类和标签。仅按原名绑定预算和周期，周期一律暂停。" }
            else { "原版跨账本共用账户、期初余额、分类与标签。迁入后各自保留一份，余额按本账的流水计算。周期默认暂停。" });
        for hint in &self.hints {
            ui.label(hint);
        }
        if self.missing {
            ui.strong("原导出包标记了缺失文件，请保留原件并核对小票。");
        }
        let mut changed = false;
        let mut chosen = BTreeSet::new();
        ui.weak(if yaml {
            "请核对每月起算日。预算未指定时默认 1 日。"
        } else {
            "原版未导出当前账期起算日，请核对每月从哪天开始统计。"
        });
        for s in &mut self.sources {
            let existing = known.contains(s.id.as_str());
            if existing {
                s.selected = false;
            }
            let hint = if existing { " · 已迁移" } else { "" };
            let title = if let Some(t) = &s.table {
                format!("{} · {} · {} 笔{hint}", s.name, s.unit, t.rows.len())
            } else {
                format!(
                    "{} · {} · 无历史流水{hint}",
                    if s.name.is_empty() {
                        "共用配置"
                    } else {
                        &s.name
                    },
                    if s.unit.is_empty() {
                        "请填写本位币"
                    } else {
                        &s.unit
                    }
                )
            };
            changed |= ui
                .add_enabled(!existing, egui::Checkbox::new(&mut s.selected, title))
                .changed();
            if !s.selected {
                continue;
            }
            if let Some(name) = &mut s.custom_name {
                changed |= ui
                    .add(
                        TextEdit::singleline(name)
                            .char_limit(64)
                            .hint_text("独立新账本名称"),
                    )
                    .changed();
            }
            if s.manual_unit {
                ui.horizontal_wrapped(|ui| {
                    ui.label("本位币");
                    if ui
                        .add(
                            TextEdit::singleline(&mut s.unit)
                                .desired_width(90.)
                                .char_limit(3)
                                .hint_text("如 CNY"),
                        )
                        .changed()
                    {
                        s.unit.make_ascii_uppercase();
                        changed = true;
                    }
                });
            }
            changed |= ui
                .add(
                    egui::DragValue::new(&mut s.first)
                        .range(1..=28)
                        .prefix("每月起算日  "),
                )
                .changed();
            if !s.unmatched.is_empty() {
                ui.weak("以下预算或周期的分类与流水名称不一致，请按需关联。默认保留原名。");
                for ((kind, raw), linked) in &mut s.unmatched {
                    let current = if linked.is_empty() {
                        "保留原名"
                    } else {
                        linked.as_str()
                    };
                    egui::ComboBox::from_id_salt((&s.id, kind, raw))
                        .selected_text(format!("{raw} → {current}"))
                        .show_ui(ui, |ui| {
                            changed |= ui
                                .selectable_value(linked, String::new(), "保留原名")
                                .changed();
                            for label in &s.observed[kind] {
                                changed |= ui
                                    .selectable_value(linked, label.clone(), label.as_str())
                                    .changed();
                            }
                        });
                }
            }
            if local::currency_code(&s.unit) {
                for unit in &s.rates {
                    if unit != &s.unit {
                        chosen.insert(format!("{unit}/{}", s.unit));
                    }
                }
            }
            if !s.incoming.is_empty() {
                ui.weak("跨币转账缺少到账金额，请按原账单补填。");
                for (&line, (code, raw)) in s.incoming.iter_mut().skip(s.page * 5).take(5) {
                    let row = &s.table.as_ref().ok_or(BAD)?.rows[line - 2];
                    ui.horizontal_wrapped(|ui| {
                        ui.label(format!(
                            "第 {line} 行 · {} · {} → {} · {} {}",
                            row[9], row[6], row[7], row[3], row[4]
                        ));
                        changed |= ui
                            .add(
                                TextEdit::singleline(raw)
                                    .desired_width(140.)
                                    .char_limit(16)
                                    .hint_text(format!("实际到账 {code}")),
                            )
                            .changed();
                    });
                }
                if s.incoming.len() > 5 {
                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(s.page > 0, egui::Button::new("上页"))
                            .clicked()
                        {
                            s.page -= 1;
                        }
                        if ui
                            .add_enabled(
                                (s.page + 1) * 5 < s.incoming.len(),
                                egui::Button::new("下页"),
                            )
                            .clicked()
                        {
                            s.page += 1;
                        }
                    });
                }
            }
        }
        if !chosen.is_empty() {
            ui.label(if yaml {
                "请填写账户估值和计划的参考汇率，1 单位原币折合多少本位币。"
            } else {
                "原版没有逐笔折算值。请填写统一的估算汇率，1 单位原币折合多少本位币。"
            });
            for key in chosen {
                ui.horizontal(|ui| {
                    ui.label(&key);
                    let raw = self.rates.entry(key).or_default();
                    changed |= ui
                        .add(
                            TextEdit::singleline(raw)
                                .desired_width(125.)
                                .char_limit(14)
                                .hint_text("估算汇率"),
                        )
                        .changed();
                });
            }
        }
        if !yaml {
            changed |= ui
                .checkbox(
                    &mut self.images,
                    "带入小票，每笔最多九图，保留原图片及其元数据。",
                )
                .changed();
        }
        if changed {
            self.preview = None;
            self.error.clear();
        }
        let (check, cancel) = ui
            .horizontal(|ui| {
                (
                    ui.button("预览所选账本").clicked(),
                    ui.button("取消迁移").clicked(),
                )
            })
            .inner;
        if cancel {
            return Ok(Choice::Cancel);
        }
        if check {
            self.preview = None;
            let mut detail = String::new();
            let result = self.build(active, library, &mut detail);
            self.error = detail;
            self.preview = Some(result?);
        }
        if !self.error.is_empty() {
            ui.label(&self.error);
        }
        if let Some(preview) = self.preview.as_mut() {
            for book in &preview.books {
                ui.strong(format!(
                    "{} · {} · {} 笔 · {} 账户 · {} 分类 · {} 标签 · {} 周期 · {} 预算 · {} 小票",
                    book.name,
                    book.currency,
                    book.rows.len(),
                    book.accounts.len(),
                    book.categories.len(),
                    book.tags.len(),
                    book.plans.len(),
                    book.limits.len() + usize::from(book.budget.is_some()),
                    book.receipts
                        .values()
                        .map(|r| r.extra.len() + 1)
                        .sum::<usize>()
                ));
                for row in book.rows.iter().take(3) {
                    ui.label(format!(
                        "{}  {}  {}  {}  {}",
                        Zone::Local.show(row.at).format(FORMAT),
                        row.kind.label(),
                        row.amount_label(),
                        row.category_label(),
                        row.account_label()
                    ));
                }
            }
            for line in &preview.warnings {
                ui.label(line);
            }
            ui.label(if yaml { "以上为实际迁入数量。只新建独立账本，账户显示的是期初余额。无历史流水，周期暂停，未包含的预算和计划可稍后手动设置。云、AI、登录、外观及其他应用设置均已忽略。" }
                else { "请保留原始文件。原版流水按两位小数导出，未提供统计和预算排除标记、历史汇率或隐藏状态。分类显示名可能与内部名称不同。不会迁入连接、头像或图标。" });
            ui.checkbox(
                &mut preview.confirmed,
                "已核对差异，同意新增独立账本并切换到第一本。",
            );
            let title = format!("确认迁入 {} 个新账本", preview.books.len());
            if ui
                .add_enabled(preview.confirmed, egui::Button::new(title))
                .clicked()
            {
                preview.confirmed = false;
                return Ok(Choice::Store(preview.books.clone()));
            }
        }
        Ok(Choice::Stay)
    }
}

fn amount(raw: &str, digits: usize) -> Result<Amount> {
    let value = decimal(raw.trim(), 4, digits)?;
    require((1..local::MONEY_LIMIT).contains(&value), BAD)?;
    Ok(value)
}
fn account(
    item: &Item,
    defaults: Option<&Item>,
    warnings: &mut BTreeSet<String>,
) -> Result<local::Account> {
    let name = item.field("name");
    let mut account = local::Account::simple(name.to_owned(), item.currency()?);
    account.kind = match item.field("type") {
        "cash" => 0,
        "bank_card" => 1,
        "wechat" => 2,
        "alipay" => 3,
        "credit_card" => 4,
        "loan" => 7,
        "investment" => 8,
        "real_estate" => 10,
        "vehicle" => 11,
        "insurance" => 12,
        "social_fund" => 13,
        _ => 6,
    };
    account.icon = local::ACCOUNT_KINDS[usize::from(account.kind)]
        .chars()
        .take(1)
        .collect();
    account.default_expense =
        defaults.is_some_and(|s| s.field("default_expense_account_name") == name);
    account.default_income =
        defaults.is_some_and(|s| s.field("default_income_account_name") == name);
    if let Some(raw) = item.values.get("initial_balance") {
        let positive = decimal(raw.strip_prefix('-').unwrap_or(raw), 4, 10)
            .map_err(|_| "账户初始余额超出范围或精度。")?;
        account.opening = if raw.starts_with('-') {
            -positive
        } else {
            positive
        };
    }
    let mut warn = || {
        warnings.insert(format!(
            "账户「{name}」有资料超限，未带入不合规的银行、尾号、备注、额度或日号。"
        ));
    };
    if let Some(value) = item.values.get("bank_name").filter(|v| !v.is_empty()) {
        if local::valid_name(value) {
            account.bank = value.clone();
        } else {
            warn();
        }
    }
    if let Some(value) = item.values.get("card_last_four").filter(|v| !v.is_empty()) {
        if value.len() == 4 && value.bytes().all(|c| c.is_ascii_digit()) {
            account.last_four = value.clone();
        } else {
            warn();
        }
    }
    if let Some(value) = item.values.get("note") {
        if value.chars().count() <= 240 && !value.chars().any(|c| c.is_control() && c != '\n') {
            account.note = value.clone();
        } else {
            warn();
        }
    }
    if let Some(raw) = item.values.get("credit_limit") {
        match decimal(raw, 4, 10) {
            Ok(n) if n < local::MONEY_LIMIT => account.credit_limit = n,
            _ => warn(),
        }
    }
    let mut day = |key| match item.integer(key, 0) {
        Ok(n) if n <= 31 => n as u8,
        _ => {
            warn();
            0
        }
    };
    account.billing_day = day("billing_day");
    account.payment_due_day = day("payment_due_day");
    Ok(account)
}

fn period(item: &Item, book: &LocalBook) -> Result<local::Plan> {
    let at = bills::date(item.field("start_date"))?;
    let start = at.with_timezone(&Local).date_naive();
    let cycle: u8 = match item.field("frequency") {
        "daily" => 0,
        "weekly" => 1,
        "monthly" => 2,
        "yearly" => 3,
        _ => return Err(PERIOD),
    };
    let interval = item.integer("interval", 1)?;
    require((1..=365).contains(&interval), PERIOD)?;
    let (anchor, index) = match cycle {
        0 => (start, 0),
        1 => {
            let today = start.weekday().number_from_monday();
            let dow = item.integer("day_of_week", today)?;
            require((1..=7).contains(&dow), PERIOD)?;
            (
                start
                    .checked_add_days(Days::new(u64::from((dow + 7 - today) % 7)))
                    .ok_or(PERIOD)?,
                0,
            )
        }
        _ => {
            let step = if cycle == 2 { 1 } else { 12 };
            let month = if cycle == 2 {
                start.month()
            } else {
                item.integer("month_of_year", start.month())?
            };
            let nominal = if cycle == 3 && !item.values.contains_key("month_of_year") {
                start.day()
            } else {
                item.integer("day_of_month", start.day())?
            };
            require((1..=31).contains(&nominal), PERIOD)?;
            let mut base = NaiveDate::from_ymd_opt(start.year(), month, 1).ok_or(PERIOD)?;
            let candidate = (1..=nominal)
                .rev()
                .find_map(|day| base.with_day(day))
                .ok_or(PERIOD)?;
            if candidate < start {
                base = base.checked_add_months(Months::new(step)).ok_or(PERIOD)?;
            }
            // Preserve the requested 29/30/31 when the first due month is shorter.
            (0..=400)
                .find_map(|i| {
                    let month = base.checked_sub_months(Months::new(i * step * interval))?;
                    month
                        .with_day(nominal)
                        .filter(|d| d.year() >= 2)
                        .map(|d| (d, i))
                })
                .ok_or(PERIOD)?
        }
    };
    let until = if let Some(raw) = item.values.get("end_date") {
        Some(bills::date(raw)?.with_timezone(&Local).date_naive())
    } else {
        None
    };
    let kind = match item.field("type") {
        "income" => Kind::Income,
        "expense" => Kind::Expense,
        "transfer" => Kind::Transfer,
        _ => return Err(PERIOD),
    };
    let transfer = kind == Kind::Transfer;
    let input = item.field("account_name");
    let output = item.field("to_account_name");
    let from = book.account(input);
    require(input.is_empty() || from.is_some(), PERIOD)?;
    let currency = match item.field("currency_code") {
        "" => from.map_or_else(|| book.currency.clone(), |a| a.currency.clone()),
        c => c.to_ascii_uppercase(),
    };
    if transfer {
        require(
            book.account(output).is_some_and(|a| a.currency == currency),
            PERIOD,
        )?;
    }
    let value = amount(item.field("amount"), 10)?;
    let row = Row {
        id: local::id(),
        kind,
        amount: value,
        native: Some(book.convert(value, &currency)?),
        currency,
        at,
        category: if transfer {
            String::new()
        } else {
            item.field("category_name").into()
        },
        account: input.into(),
        to_account: output.into(),
        to_currency: String::new(),
        to_amount: transfer.then_some(value),
        tags: item.tags.clone(),
        note: item.values.get("note").cloned().unwrap_or_default(),
        no_stats: transfer,
        no_budget: transfer,
    };
    book.validate_row(&row)?;
    let plan = local::Plan {
        id: local::id(),
        template: row,
        cycle,
        interval,
        anchor,
        index,
        until,
        clock: at.with_timezone(&Local).format("%H:%M").to_string(),
        enabled: false,
    };
    require(plan.next().is_some(), PERIOD)?;
    Ok(plan)
}

fn populate(
    cfg: &Config,
    source: &Source,
    book: &mut LocalBook,
    warnings: &mut BTreeSet<String>,
) -> Result<()> {
    let yaml = source.table.is_none();
    let defaults = items(cfg, "app_settings").first();
    for item in items(cfg, "accounts") {
        book.accounts.push(account(item, defaults, warnings)?);
    }
    let mut tags = BTreeSet::new();
    for item in items(cfg, "tags") {
        let name = item.field("name");
        if tags.insert(name) {
            book.tags.push(local::Label {
                name: name.into(),
                color: 0,
            });
        } else if yaml {
            warnings.insert(format!("「{}」已合并同名标签。", book.name));
        }
    }
    let mut groups = items(cfg, "categories").iter().collect::<Vec<_>>();
    groups.sort_by_key(|c| {
        (
            c.integer("level", 1).unwrap_or(1),
            c.integer("sort_order", 0).unwrap_or(0),
        )
    });
    let mut registered = BTreeMap::new();
    for item in groups {
        let kind = match item.field("kind") {
            "expense" => Kind::Expense,
            "income" => Kind::Income,
            _ => continue,
        };
        let name = item.field("name");
        let parent = item.field("parent_name");
        if let Some(existing) = registered.insert((kind.label(), name), parent) {
            require(
                existing == parent,
                "同一收支类型含不同父级的同名子分类，请先在原版区分。",
            )?;
            if yaml {
                warnings.insert(format!("「{}」已合并同名同级分类。", book.name));
            }
            continue;
        }
        if !parent.is_empty() && !registered.contains_key(&(kind.label(), parent)) {
            registered.insert((kind.label(), parent), "");
            book.categories.push(local::Category {
                name: parent.into(),
                kind,
                parent: String::new(),
                color: 0,
                icon: parent.chars().take(1).collect(),
            });
        }
        book.categories.push(local::Category {
            name: name.into(),
            kind,
            parent: parent.into(),
            color: 0,
            icon: name.chars().take(1).collect(),
        });
    }
    let mut budgets: Vec<_> = items(cfg, "budgets")
        .iter()
        .filter(|item| item.field("ledger_name") == source.name)
        .collect();
    budgets.sort_by_key(|item| item.field("type") != "total");
    for item in budgets {
        let category = item.field("category_name");
        let cap = amount(item.field("amount"), 10).unwrap_or(0);
        if cap <= 0 {
            warnings.insert(format!("「{}」有金额无效的预算，已略过。", book.name));
            continue;
        }
        match item.field("type") {
            "total" if book.budget.is_none() => book.budget = Some(cap),
            "category"
                if !book.limits.contains_key(category)
                    && book.category(Kind::Expense, category).is_some() =>
            {
                book.limits.insert(category.into(), cap);
            }
            "category"
                if yaml
                    && local::valid_name(category)
                    && book.category(Kind::Expense, category).is_none() =>
            {
                book.categories.push(local::Category {
                    name: category.into(),
                    kind: Kind::Expense,
                    parent: String::new(),
                    color: 0,
                    icon: category.chars().take(1).collect(),
                });
                book.limits.insert(category.into(), cap);
                warnings.insert(format!(
                    "「{}」有预算仅提供分类名，已新建同名一级支出分类。",
                    book.name
                ));
            }
            _ => {
                warnings.insert(format!(
                    "「{}」有重复或无法对应分类的预算，已略过。",
                    book.name
                ));
                continue;
            }
        }
    }
    let mut missed = 0;
    for (index, item) in items(cfg, "recurring_transactions")
        .iter()
        .filter(|item| item.field("ledger_name") == source.name)
        .enumerate()
    {
        match period(item, book) {
            Ok(mut p) => {
                if yaml {
                    p.id = format!(
                        "YC-{}",
                        &bills::digest(format!("{}|{index}", source.id))[..40]
                    );
                }
                book.plans.push(p);
            }
            Err(_) => missed += 1,
        }
    }
    if missed > 0 {
        warnings.insert(format!(
            "「{}」已略过 {missed} 个无法匹配日期、账户或币种的周期。",
            book.name
        ));
    }
    book.adopt_labels()?;
    book.validate()
}
