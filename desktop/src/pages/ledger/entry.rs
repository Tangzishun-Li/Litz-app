//! Local input helpers. Cloud drafts continue to use the server dictionary and scope checks.
use super::{
    local::{day, id, Plan, Receipt, CYCLES, MONEY_LIMIT},
    model::*,
};
use base64::{engine::general_purpose::STANDARD, Engine};
use chrono::{NaiveDate, Utc};
use std::io::{Cursor, Read};

const IMAGE_ERROR: &str = "请选择不超过 4 MiB 且可解码的 PNG、JPEG 或 WebP 小票。";
const CALC_ERROR: &str = "请输入正数，或用加、减、乘、除计算金额。";
const LIMIT: usize = 4 * 1024 * 1024;

/// Checked integer math with four internal decimal places and standard operator precedence.
pub fn calculate(expression: &str, precision: usize) -> Result<Amount> {
    let raw = expression.trim().replace('×', "*").replace('÷', "/");
    require(raw.len() <= 150 && !raw.is_empty(), CALC_ERROR)?;
    if !raw.contains(['+', '-', '*', '/']) {
        let value = decimal(&raw, precision, 10).map_err(|_| "请核对币种和金额小数位数。")?;
        require(value > 0, "金额必须大于零。")?;
        return Ok(value);
    }
    let mut total: Amount = 0;
    let mut term: Amount = 0;
    let mut operator = '+';
    let mut start = 0;
    for (i, next) in raw.char_indices().chain(std::iter::once((raw.len(), '='))) {
        if !matches!(next, '+' | '-' | '*' | '/' | '=') {
            continue;
        }
        let n = decimal(raw[start..i].trim(), 4, 10).map_err(|_| CALC_ERROR)?;
        match operator {
            '+' | '-' => {
                total = total.checked_add(term).ok_or(CALC_ERROR)?;
                term = if operator == '+' { n } else { -n };
            }
            '*' => term = term.checked_mul(n).ok_or(CALC_ERROR)? / 10_000,
            '/' => {
                require(n != 0, "除数不能为零。")?;
                term = term.checked_mul(10_000).ok_or(CALC_ERROR)? / n;
            }
            _ => return Err(CALC_ERROR),
        }
        require(
            term.unsigned_abs() < (MONEY_LIMIT * MONEY_LIMIT) as u128,
            CALC_ERROR,
        )?;
        operator = next;
        start = i + 1;
    }
    let unit = 10_i128.pow((4 - precision) as u32);
    let value = total.checked_add(term).ok_or(CALC_ERROR)?;
    require(
        (1..MONEY_LIMIT).contains(&value),
        "计算结果应为正数且不超过十位整数。",
    )?;
    let rounded = ((value + unit / 2) / unit) * unit;
    require(
        (1..MONEY_LIMIT).contains(&rounded),
        "计算结果超出币种精度。",
    )?;
    Ok(rounded)
}

const RATE_UNIT: Amount = 10_000_000_000;

fn quoted(amount: Amount, rate: &str, precision: usize) -> Result<Amount> {
    let invalid = "请填写正汇率，整数和小数各最多十位。";
    let (whole, fraction) = rate.trim().split_once('.').unwrap_or((rate.trim(), ""));
    require(
        !whole.is_empty()
            && whole.len() <= 10
            && fraction.len() <= 10
            && whole
                .bytes()
                .chain(fraction.bytes())
                .all(|b| b.is_ascii_digit()),
        invalid,
    )?;
    let units = whole.parse::<Amount>().map_err(|_| invalid)? * RATE_UNIT
        + fraction.parse::<Amount>().unwrap_or_default() * 10_i128.pow(10 - fraction.len() as u32);
    require(units > 0, invalid)?;
    let step = 10_i128.pow((4 - precision) as u32);
    let div = step * RATE_UNIT;
    let rounded = (amount.checked_mul(units).ok_or(invalid)? + div / 2) / div * step;
    require(rounded > 0, "折算结果不足最小货币单位。")?;
    Ok(rounded)
}

pub fn ratio(source: Amount, target: Amount) -> String {
    if source <= 0 || target <= 0 {
        return "—".into();
    }
    let Some(scaled) = target
        .checked_mul(RATE_UNIT)
        .and_then(|v| v.checked_add(source / 2))
    else {
        return "—".into();
    };
    let value = scaled / source;
    if value == 0 {
        return "<0.0000000001".into();
    }
    format!("{}.{:010}", value / RATE_UNIT, value % RATE_UNIT)
        .trim_end_matches('0')
        .trim_end_matches('.')
        .to_owned()
}

fn thumbnail(data: &[u8]) -> Result<egui::ColorImage> {
    require(data.len() <= LIMIT, IMAGE_ERROR)?;
    let mut reader = image::ImageReader::new(Cursor::new(data))
        .with_guessed_format()
        .map_err(|_| IMAGE_ERROR)?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(7000);
    limits.max_image_height = Some(7000);
    limits.max_alloc = Some(72 << 20);
    reader.limits(limits);
    let img = reader
        .decode()
        .map_err(|_| IMAGE_ERROR)?
        .thumbnail(900, 900)
        .into_rgba8();
    let size = [img.width() as usize, img.height() as usize];
    require(size[0] != 0 && size[1] != 0, IMAGE_ERROR)?;
    Ok(egui::ColorImage::from_rgba_unmultiplied(size, img.as_raw()))
}

impl Receipt {
    pub fn images(&self) -> impl Iterator<Item = &Receipt> {
        std::iter::once(self).chain(self.extra.iter())
    }

    pub fn count(&self) -> usize {
        1 + self.extra.len()
    }

    pub fn pick(remaining: usize) -> Result<Vec<Self>> {
        require(remaining > 0, "每笔最多添加 9 张小票。")?;
        let Some(files) = rfd::FileDialog::new()
            .add_filter("小票", &["jpg", "jpeg", "png", "webp"])
            .pick_files()
        else {
            return Ok(Vec::new());
        };
        require(files.len() <= remaining, "每笔最多添加 9 张小票。")?;
        files.into_iter().map(Self::read).collect()
    }

    fn read(file: std::path::PathBuf) -> Result<Self> {
        let mut data = Vec::new();
        let file = std::fs::File::open(file).map_err(|_| IMAGE_ERROR)?;
        require(file.metadata().is_ok_and(|m| m.is_file()), IMAGE_ERROR)?;
        file.take((LIMIT + 1) as u64)
            .read_to_end(&mut data)
            .map_err(|_| IMAGE_ERROR)?;
        let format = match image::guess_format(&data).map_err(|_| IMAGE_ERROR)? {
            image::ImageFormat::Jpeg => "jpg",
            image::ImageFormat::Png => "png",
            image::ImageFormat::WebP => "webp",
            _ => return Err(IMAGE_ERROR),
        };
        thumbnail(&data)?;
        Ok(Self {
            format: format.into(),
            content: STANDARD.encode(data),
            extra: Vec::new(),
        })
    }

    pub fn image(&self, ctx: &egui::Context) -> Result<egui::TextureHandle> {
        let bytes = STANDARD.decode(&self.content).map_err(|_| IMAGE_ERROR)?;
        let thumb = thumbnail(&bytes)?;
        Ok(ctx.load_texture("private-receipt", thumb, egui::TextureOptions::LINEAR))
    }
}

#[derive(Default)]
pub struct Entry {
    pub currency: String,
    pub to: String,
    pub to_currency: String,
    pub to_amount: String,
    pub to_rate: String,
    pub by_rate: bool,
    pub rate: String,
    pub imported_digits: usize,
    pub received_digits: usize,
    pub tags: Vec<String>,
    pub receipt: Option<Receipt>,
    pub picture_index: usize,
    pub preview: Option<egui::TextureHandle>,
    pub plan: Option<String>,
    pub repeat: bool,
    pub until: String,
    pub cycle: u8,
    pub interval: String,
    pub keep_writing: bool,
    pub error: Option<&'static str>,
}

impl Entry {
    pub fn new(book: &LocalBook) -> Self {
        Self {
            currency: book.currency.clone(),
            cycle: 2,
            interval: "1".into(),
            ..Default::default()
        }
    }

    pub fn edit(book: &LocalBook, row: &Row, copy: bool) -> (Draft, Self) {
        let mut d = Draft::edit(row);
        d.tag.clear();
        if copy {
            d.editing = None;
            d.at = Zone::Local.show(Utc::now()).format(FORMAT).to_string();
        }
        let extra = Entry {
            currency: row.currency.clone(),
            to: row.to_account.clone(),
            to_currency: row.to_currency.clone(),
            to_amount: row
                .to_amount
                .map(|n| number(n, row.received_places()))
                .unwrap_or_default(),
            imported_digits: row.places(),
            received_digits: row.received_places(),
            tags: row.tags.clone(),
            receipt: if copy {
                None
            } else {
                book.receipts.get(&row.id).cloned()
            },
            cycle: 2,
            interval: "1".into(),
            ..Default::default()
        };
        (d, extra)
    }

    pub fn apply_default(&mut self, draft: &mut Draft, book: &LocalBook) {
        if let Some(a) = book.accounts.iter().find(|a| {
            !a.hidden
                && match draft.kind {
                    Kind::Expense => a.default_expense,
                    Kind::Income => a.default_income,
                    Kind::Transfer => false,
                }
        }) {
            draft.account.clone_from(&a.name);
            self.currency.clone_from(&a.currency);
        }
    }

    fn interval(&self) -> Result<u32> {
        self.interval
            .trim()
            .parse::<u32>()
            .ok()
            .filter(|n| (1..=365).contains(n))
            .ok_or("周期间隔请填 1 至 365 的整数。")
    }

    pub fn precision(&self) -> usize {
        self.imported_digits.max(scale(&self.currency))
    }

    pub fn incoming_precision(&self) -> usize {
        self.received_digits.max(scale(&self.to_currency))
    }

    pub fn reset_target(&mut self) {
        self.to.clear();
        self.to_amount.clear();
        self.to_rate.clear();
        self.received_digits = 0;
        self.by_rate = false;
    }

    /// A row keeps the actual received amount. Quotes are input aids, never reapplied to old rows.
    pub fn incoming(&self, outgoing: Amount) -> Result<Amount> {
        if self.by_rate {
            quoted(outgoing, &self.to_rate, self.incoming_precision())
        } else {
            calculate(&self.to_amount, self.incoming_precision())
                .map_err(|_| "请核对实际到账金额。")
        }
    }

    pub fn preview(&self, d: &Draft, book: &LocalBook) -> Result<Row> {
        let currency = if self.currency.is_empty() {
            &book.currency
        } else {
            &self.currency
        };
        let amount = calculate(&d.amount, self.imported_digits.max(scale(currency)))?;
        let original = d
            .editing
            .as_ref()
            .and_then(|key| book.rows.iter().find(|r| r.id == *key));
        let native = if currency != &book.currency && !self.rate.trim().is_empty() {
            quoted(amount, &self.rate, 4)?
        } else if let Some(r) = original.filter(|r| r.currency == *currency && r.amount == amount) {
            r.base(&book.currency)
        } else {
            book.convert(amount, currency)?
        };
        require(native > 0, "折算金额过小，请核对汇率。")?;
        let transfer = d.kind == Kind::Transfer;
        let cross = transfer && !self.to_currency.is_empty() && self.to_currency != *currency;
        require(
            transfer
                || !d.category.trim().is_empty()
                || original.is_some_and(|r| r.kind == d.kind && r.category.is_empty()),
            "请选择分类。",
        )?;
        require(
            !self.repeat || self.receipt.is_none(),
            "周期计划不能重复使用同一张小票。",
        )?;
        require(
            d.note.encode_utf16().count() <= 1024 || original.is_some_and(|r| r.note == d.note),
            "备注最多 1024 字。",
        )?;
        let mut tags = self.tags.clone();
        for name in d
            .tag
            .split([',', '，', '、'])
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            if !tags.iter().any(|tag| tag == name) {
                tags.push(name.to_owned());
            }
        }
        let row = Row {
            id: d.editing.clone().unwrap_or_else(id),
            kind: d.kind,
            amount,
            currency: currency.clone(),
            native: Some(native),
            at: match original {
                Some(r) if Zone::Local.show(r.at).format(FORMAT).to_string() == d.at.trim() => r.at,
                _ => Zone::Local.parse(&d.at)?,
            },
            category: if transfer {
                "转账".to_owned()
            } else {
                d.category.trim().to_owned()
            },
            account: d.account.trim().to_owned(),
            to_account: if transfer {
                self.to.trim().to_owned()
            } else {
                String::new()
            },
            to_currency: if cross {
                self.to_currency.clone()
            } else {
                String::new()
            },
            to_amount: if cross {
                Some(self.incoming(amount)?)
            } else {
                None
            },
            note: d.note.trim().to_owned(),
            tags,
            no_stats: transfer || d.no_stats,
            no_budget: transfer || d.no_budget,
        };
        let prior = original.or_else(|| {
            self.plan
                .as_ref()
                .and_then(|id| book.plans.iter().find(|p| &p.id == id).map(|p| &p.template))
        });
        for (name, old) in [
            (&row.account, prior.map(|r| &r.account)),
            (&row.to_account, prior.map(|r| &r.to_account)),
        ] {
            require(
                !book.account(name).is_some_and(|a| a.hidden) || old == Some(name),
                "该账户已隐藏，请先恢复或改选其他账户。",
            )?;
        }
        book.validate_row(&row)?;
        if self.repeat {
            self.interval()?;
            self.end(Zone::Local.show(row.at).date())?;
        }
        Ok(row)
    }

    fn end(&self, start: NaiveDate) -> Result<Option<NaiveDate>> {
        if self.until.trim().is_empty() {
            return Ok(None);
        }
        let until = day(&self.until)?;
        require(until >= start, "结束日期不能早于下次入账日期。")?;
        Ok(Some(until))
    }

    pub fn save_plan(&self, local: &mut LocalBook, template: Row) -> Result<()> {
        let start = Zone::Local.show(template.at);
        require((self.cycle as usize) < CYCLES.len(), CHANGED)?;
        let mut plan = Plan {
            id: id(),
            cycle: self.cycle,
            interval: self.interval()?,
            anchor: start.date(),
            until: self.end(start.date())?,
            clock: start.format("%H:%M").to_string(),
            template,
            index: 0,
            enabled: true,
        };
        require(plan.next().is_some(), WHEN)?;
        if let Some(key) = &self.plan {
            let old = local
                .plans
                .iter_mut()
                .find(|p| p.id == *key)
                .ok_or(CHANGED)?;
            // Moving the cursor or changing frequency must not let the same
            // plan post another copy of a day it has already settled.
            plan.id.clone_from(&old.id);
            if old.next() == Some(plan.anchor)
                && old.cycle == plan.cycle
                && old.interval == plan.interval
            {
                plan.index = old.index;
                plan.anchor = old.anchor;
            }
            plan.enabled = old.enabled;
            *old = plan;
        } else {
            local.plans.push(plan);
        }
        local.adopt_labels()?;
        Ok(())
    }
}

/// A plan is started only after the user supplies an amount and confirms a preview.
pub struct Suggested {
    pub repeat: bool,
    pub category: String,
    pub note: String,
    pub due: Option<NaiveDate>,
}
