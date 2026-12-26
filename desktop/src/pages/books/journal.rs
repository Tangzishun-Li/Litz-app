//! Reading time and annotations stay in the existing local bookshelf.
use super::*;
use chrono::{Datelike, Days, Local, Months, NaiveDate};
use serde::{Deserialize, Serialize};
use state::Bookmark;
use std::{collections::BTreeMap, fmt::Write as _, io::Write as _};

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Activity {
    paused: bool,
    omitted: bool,
    last: i64,
    days: BTreeMap<NaiveDate, u64>,
}
impl Activity {
    pub(super) fn empty(&self) -> bool {
        !self.paused && !self.omitted && self.last == 0 && self.days.is_empty()
    }
}

impl Book {
    pub(super) fn record_time(&mut self, now: i64, elapsed: i64) -> bool {
        if !(1..=10).contains(&elapsed)
            || self.activity.paused
            || self.archived
            || self.hidden
            || now <= 0
        {
            return false;
        }
        let Some(end) = chrono::DateTime::from_timestamp_millis(now) else {
            return false;
        };
        let day = end.with_timezone(&Local).date_naive();
        // Attribute a tick straddling midnight to the correct local dates.
        let start = end - chrono::Duration::seconds(elapsed);
        let yesterday = start.with_timezone(&Local).date_naive();
        let mut earlier = 0;
        if yesterday != day {
            for n in 0..elapsed {
                if (start + chrono::Duration::seconds(n))
                    .with_timezone(&Local)
                    .date_naive()
                    == yesterday
                {
                    earlier += 1;
                }
            }
        }
        for (date, seconds) in [(yesterday, earlier), (day, elapsed as u64 - earlier)] {
            if seconds > 0 {
                let n = self.activity.days.entry(date).or_default();
                *n = n.saturating_add(seconds);
            }
        }
        self.seconds = self.seconds.saturating_add(elapsed as u64);
        self.activity.last = now;
        true
    }
    fn visible_in_journal(&self) -> bool {
        !self.archived && !self.hidden && !self.activity.omitted && self.local()
    }
}

fn duration(seconds: u64) -> String {
    match seconds {
        0..=59 => format!("{seconds} 秒"),
        60..=3599 => format!("{} 分钟", seconds / 60),
        _ => format!("{} 时 {} 分", seconds / 3600, (seconds % 3600) / 60),
    }
}

#[derive(Clone, Copy, Default, PartialEq)]
enum Page {
    #[default]
    Recent,
    Ranking,
    Calendar,
    Notes,
    Settings,
}

#[derive(Clone, Copy, Default, PartialEq)]
enum Period {
    #[default]
    All,
    Today,
    Week,
    Month,
    Year,
    Custom,
}

#[derive(Default)]
pub(super) struct Desk {
    page: Page,
    period: Period,
    from: String,
    until: String,
    calendar: Option<NaiveDate>,
    picked: Option<NaiveDate>,
    filter: String,
    pending: Option<(String, Bookmark)>,
    only_notes: bool,
    confirm: bool,
    limit: usize,
}

#[derive(Default)]
struct Totals {
    seconds: u64,
    active: usize,
    days: BTreeMap<NaiveDate, u64>,
    legacy: u64,
}

type Range = Option<(NaiveDate, NaiveDate)>;
impl Desk {
    fn range(&self, today: NaiveDate) -> Result<Range, &'static str> {
        let start = match self.period {
            Period::All => return Ok(None),
            Period::Today => today,
            Period::Week => today.checked_sub_days(Days::new(6)).unwrap_or(today),
            Period::Month => today.checked_sub_days(Days::new(29)).unwrap_or(today),
            Period::Year => today.with_ordinal(1).unwrap_or(today),
            Period::Custom => {
                let parse = |s: &str| {
                    NaiveDate::parse_from_str(s.trim(), "%Y-%m-%d")
                        .map_err(|_| "请按年-月-日填写有效日期")
                };
                let (lo, hi) = (parse(&self.from)?, parse(&self.until)?);
                if lo > hi {
                    return Err("开始日期不能晚于结束日期");
                }
                return Ok(Some((lo, hi)));
            }
        };
        Ok(Some((start, today)))
    }
    fn reset(&mut self) {
        self.confirm = false;
        self.limit = 0;
    }
}

fn summary<'a>(shelf: &'a Shelf, query: &str, range: Range) -> (Totals, Vec<(&'a Book, u64)>) {
    let mut totals = Totals::default();
    let mut rows = vec![];
    for b in shelf
        .books
        .iter()
        .filter(|b| b.visible_in_journal() && matches_book(b, query))
    {
        let mut n = 0u64;
        for (date, &seconds) in &b.activity.days {
            if range.is_some_and(|(lo, hi)| *date < lo || *date > hi) || seconds == 0 {
                continue;
            }
            let day = totals.days.entry(*date).or_default();
            *day = day.saturating_add(seconds);
            n = n.saturating_add(seconds);
        }
        if range.is_none() {
            totals.legacy = totals.legacy.saturating_add(b.seconds.saturating_sub(n));
            n = b.seconds;
        }
        if n != 0 {
            totals.active += 1;
            totals.seconds = totals.seconds.saturating_add(n);
        }
        if n != 0 || range.is_none() && b.position.at > 0 {
            rows.push((b, n));
        }
    }
    (totals, rows)
}

fn matches_book(b: &Book, q: &str) -> bool {
    q.is_empty() || b.title.to_lowercase().contains(q) || b.author.to_lowercase().contains(q)
}

fn annotations<'a>(shelf: &'a Shelf, q: &str, only_notes: bool) -> Vec<(&'a Book, &'a Bookmark)> {
    let mut rows = vec![];
    for b in shelf.books.iter().filter(|b| b.visible_in_journal()) {
        let matched = matches_book(b, q);
        for mark in &b.marks {
            if only_notes && mark.note.trim().is_empty() {
                continue;
            }
            if matched
                || [&mark.note, &mark.excerpt, &mark.title]
                    .iter()
                    .any(|s| s.to_lowercase().contains(q))
            {
                rows.push((b, mark));
            }
        }
    }
    rows.sort_by_key(|(_, m)| std::cmp::Reverse(m.position.at));
    rows
}

fn text(rows: &[(&Book, &Bookmark)]) -> Result<String, &'static str> {
    let mut out = String::from("Litz · 书房摘记\n");
    for (b, m) in rows {
        let _ = writeln!(
            out,
            "\n《{}》  {}\n{}  ·  {}%",
            b.title, b.author, m.title, m.position.percent
        );
        if !m.excerpt.is_empty() {
            let _ = writeln!(out, "摘录  {}", m.excerpt);
        }
        if !m.note.is_empty() {
            let _ = writeln!(out, "笔记  {}", m.note);
        }
        if out.len() > 8 << 20 {
            return Err("超过 8 MiB，请缩小筛选范围再导出");
        }
    }
    Ok(out)
}

pub(super) fn export(path: &Path, content: &str) -> Result<(), &'static str> {
    if !path
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("txt"))
    {
        return Err("请选择一个新的 .txt 文件");
    }
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts
        .open(path)
        .map_err(|_| "未新建文件，请换个名称或确认目录可写")?;
    let done = file
        .write_all(content.as_bytes())
        .and_then(|_| file.sync_all());
    drop(file);
    if done.is_err() {
        let _ = std::fs::remove_file(path);
        return Err("导出未完成，请检查可用空间");
    }
    Ok(())
}

fn total_line(ui: &mut Ui, label: &str, value: &str) {
    ui.vertical(|ui| {
        ui.weak(label);
        ui.label(RichText::new(value).size(21.).color(accent(ui)).strong());
    });
}

fn cards(ui: &mut Ui, t: &Totals) {
    surface(ui).show(ui, |ui| {
        ui.set_width(ui.available_width());
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing.x = 28.;
            total_line(ui, "阅读时长", &duration(t.seconds));
            total_line(ui, "有记录的天数", &format!("{} 天", t.days.len()));
            total_line(ui, "阅读书目", &format!("{} 本", t.active));
        });
        if t.legacy > 0 {
            ui.weak(format!(
                "含 {} 旧版累计时长，未分配到具体日期。",
                duration(t.legacy)
            ));
        }
    });
}

impl Desk {
    fn header(&mut self, ui: &mut Ui, today: NaiveDate) {
        let before = (self.page, self.period);
        ui.horizontal_wrapped(|ui| {
            for (p, title) in [
                (Page::Recent, "最近阅读"),
                (Page::Ranking, "阅读排行"),
                (Page::Calendar, "日历"),
                (Page::Notes, "书签与笔记"),
                (Page::Settings, "记录设置"),
            ] {
                ui.selectable_value(&mut self.page, p, title);
            }
        });
        ui.horizontal_wrapped(|ui| {
            let hint = if self.page == Page::Notes {
                "搜书名、作者、章节、摘录或笔记"
            } else {
                "搜索书名或作者"
            };
            let field = egui::TextEdit::singleline(&mut self.filter)
                .hint_text(hint)
                .char_limit(100)
                .margin(egui::vec2(12., 9.))
                .desired_width((ui.available_width() - 46.).clamp(120., 410.));
            if runtime::confidential(ui, field).changed() {
                self.reset();
            }
            if !self.filter.is_empty() && ui.button("清除").clicked() {
                self.filter.clear();
                self.reset();
            }
            if matches!(self.page, Page::Ranking | Page::Recent) {
                for (p, label) in [
                    (Period::All, "累计"),
                    (Period::Today, "今天"),
                    (Period::Week, "近 7 天"),
                    (Period::Month, "近 30 天"),
                    (Period::Year, "今年"),
                    (Period::Custom, "指定日期"),
                ] {
                    ui.selectable_value(&mut self.period, p, label);
                }
            }
        });
        if (self.page, self.period) != before {
            self.reset();
        }
        if matches!(self.page, Page::Ranking | Page::Recent) && self.period == Period::Custom {
            if before.1 != Period::Custom && self.from.is_empty() && self.until.is_empty() {
                self.from = today.with_day(1).unwrap_or(today).to_string();
                self.until = today.to_string();
            }
            ui.horizontal_wrapped(|ui| {
                for (label, date) in [("从", &mut self.from), ("至", &mut self.until)] {
                    ui.label(label);
                    ui.add(
                        egui::TextEdit::singleline(date)
                            .char_limit(10)
                            .desired_width(115.)
                            .margin(egui::vec2(8., 6.))
                            .hint_text("年-月-日"),
                    );
                }
            });
        }
    }

    fn calendar_ui(&mut self, ui: &mut Ui, days: &BTreeMap<NaiveDate, u64>, today: NaiveDate) {
        let month = self.calendar.unwrap_or(today).with_day(1).unwrap();
        let next = month.checked_add_months(Months::new(1));
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹ 上月").clicked() {
                self.calendar = month.checked_sub_months(Months::new(1));
                self.picked = None;
            }
            ui.label(
                RichText::new(month.format("%Y 年 %m 月").to_string())
                    .strong()
                    .size(18.),
            );
            if ui
                .add_enabled(
                    next.is_some_and(|n| n <= today),
                    egui::Button::new("下月 ›"),
                )
                .clicked()
            {
                self.calendar = next;
                self.picked = None;
            }
            if ui.button("今天").clicked() {
                self.calendar = Some(today);
                self.picked = Some(today);
            }
        });
        let gap = 4.;
        let width = ((ui.available_width() - gap * 6.) / 7.).clamp(22., 105.);
        let tall = width > 65.;
        let rows = (0..42).map(|i| i as usize);
        let offset = month.weekday().num_days_from_monday() as usize;
        let last = next
            .and_then(|n| n.pred_opt())
            .map_or(31, |d| d.day() as usize);
        ui.scope(|ui| {
            ui.spacing_mut().item_spacing = egui::vec2(gap, gap);
            ui.spacing_mut().button_padding = egui::vec2(1., 2.);
            ui.horizontal(|ui| {
                for s in ["一", "二", "三", "四", "五", "六", "日"] {
                    ui.allocate_ui_with_layout(
                        egui::vec2(width, 25.),
                        egui::Layout::centered_and_justified(egui::Direction::LeftToRight),
                        |ui| {
                            ui.weak(s);
                        },
                    );
                }
            });
            let h = if tall { 54. } else { 34. };
            for start in rows.step_by(7).take((offset + last).div_ceil(7)) {
                ui.horizontal(|ui| {
                    for x in 0..7 {
                        let i = start + x;
                        if !(offset..offset + last).contains(&i) {
                            ui.allocate_exact_size(egui::vec2(width, h), egui::Sense::hover());
                            continue;
                        }
                        let date = month.with_day((i - offset + 1) as u32).unwrap();
                        let seconds = days.get(&date).copied().unwrap_or(0);
                        let chosen = self.picked == Some(date);
                        let (r, hit) =
                            ui.allocate_exact_size(egui::vec2(width, h), egui::Sense::click());
                        let mut color = if seconds == 0 {
                            ui.visuals().faint_bg_color
                        } else {
                            let factor = (seconds as f32 / 3600.).sqrt().clamp(0.1, 1.);
                            accent(ui).gamma_multiply(0.1 + 0.24 * factor)
                        };
                        if chosen {
                            color = accent(ui);
                        }
                        ui.painter().rect_filled(r, 6, color);
                        if date == today || hit.hovered() {
                            ui.painter().rect_stroke(
                                r,
                                6,
                                (1., accent(ui)),
                                egui::StrokeKind::Inside,
                            );
                        }
                        let ink = if chosen {
                            if ui.visuals().dark_mode {
                                Color32::BLACK
                            } else {
                                Color32::WHITE
                            }
                        } else {
                            ui.visuals().text_color()
                        };
                        let label = if tall && seconds > 0 {
                            format!("{}\n{}", date.day(), duration(seconds))
                        } else {
                            date.day().to_string()
                        };
                        ui.painter().text(
                            r.center(),
                            egui::Align2::CENTER_CENTER,
                            label,
                            egui::FontId::proportional(14.),
                            ink,
                        );
                        if hit
                            .on_hover_text(format!("{date}   {}", duration(seconds)))
                            .on_hover_cursor(egui::CursorIcon::PointingHand)
                            .clicked()
                        {
                            self.picked = (!chosen).then_some(date);
                            self.limit = 0;
                        }
                    }
                });
            }
        });
    }

    fn books(&mut self, ui: &mut Ui, shelf: &Shelf, today: NaiveDate) -> Option<String> {
        let q = self.filter.trim().to_lowercase();
        let (totals, mut rows) = if self.page == Page::Calendar {
            let all = summary(shelf, &q, None).0;
            surface(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                self.calendar_ui(ui, &all.days, today);
            });
            let date = self.calendar.unwrap_or(today);
            let start = date.with_day(1).unwrap();
            let end = start
                .checked_add_months(Months::new(1))
                .and_then(|d| d.pred_opt())
                .unwrap_or(date);
            let range = if let Some(day) = self.picked {
                ui.strong(format!("{day}   阅读记录"));
                (day, day)
            } else {
                ui.strong("本月阅读记录");
                (start, end)
            };
            summary(shelf, &q, Some(range))
        } else {
            let range = match self.range(today) {
                Ok(r) => r,
                Err(e) => {
                    ui.weak(e);
                    return None;
                }
            };
            summary(shelf, &q, range)
        };
        cards(ui, &totals);
        if self.page == Page::Ranking {
            rows.retain(|(_, seconds)| *seconds > 0);
            rows.sort_by_key(|(_, n)| std::cmp::Reverse(*n));
        } else {
            rows.sort_by_key(|(b, _)| std::cmp::Reverse(b.activity.last.max(b.position.at)));
        }
        let mut open = None;
        if rows.is_empty() {
            ui.weak("该范围内没有阅读记录。");
        }
        let max = rows.first().map_or(1, |(_, n)| (*n).max(1));
        for (i, (b, n)) in rows.iter().enumerate().take(self.limit + 40) {
            ui.push_id(&b.id, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        if self.page == Page::Ranking {
                            ui.colored_label(accent(ui), format!("{:02}", i + 1));
                        }
                        if ui
                            .link(RichText::new(trim_title(&b.title, 32)).strong().size(17.))
                            .clicked()
                        {
                            open = Some(b.id.clone());
                        }
                        ui.weak(trim_title(&b.author, 20));
                        ui.label(duration(*n));
                        ui.weak(b.summary());
                        if self.page == Page::Recent {
                            let last = b.activity.last.max(b.position.at);
                            if last > 0 {
                                ui.weak(runtime::time_label(last));
                            }
                        }
                    });
                    if self.page == Page::Ranking {
                        ui.add(
                            egui::ProgressBar::new(*n as f32 / max as f32)
                                .desired_height(5.)
                                .fill(accent(ui)),
                        );
                    }
                });
            });
        }
        self.more(ui, rows.len());
        open
    }
    fn more(&mut self, ui: &mut Ui, items: usize) {
        if items > self.limit + 40
            && ui
                .button(format!("显示更多 · 还有 {} 项", items - self.limit - 40))
                .clicked()
        {
            self.limit += 40;
        }
    }
}

impl Desk {
    fn notes(
        &mut self,
        ui: &mut Ui,
        shelf: &Shelf,
        preview: bool,
        message: &mut String,
    ) -> Option<(String, Bookmark)> {
        if ui
            .checkbox(&mut self.only_notes, "只看写过笔记的书签")
            .changed()
        {
            self.reset();
        }
        let rows = annotations(shelf, &self.filter.trim().to_lowercase(), self.only_notes);
        ui.horizontal_wrapped(|ui| {
            ui.weak(format!("共 {} 条", rows.len()));
            if ui
                .add_enabled(
                    !preview && !rows.is_empty(),
                    egui::Button::new("导出当前结果"),
                )
                .clicked()
            {
                self.confirm = true;
            }
            if preview {
                ui.weak("预览模式下不能导出文件。");
            }
        });
        if self.confirm && !preview && !rows.is_empty() {
            surface(ui).show(ui, |ui| {
                ui.label(format!(
                    "将筛选出的 {} 条书签、摘录和笔记写入新的明文 TXT 文件。请选择私人目录。",
                    rows.len()
                ));
                ui.horizontal_wrapped(|ui| {
                    if action(ui, "选择保存位置").clicked() {
                        self.confirm = false;
                        match text(&rows) {
                            Err(e) => *message = e.into(),
                            Ok(content) => {
                                if let Some(path) = rfd::FileDialog::new()
                                    .add_filter("纯文本", &["txt"])
                                    .set_file_name("Litz-书房摘记.txt")
                                    .save_file()
                                {
                                    *message = match export(&path, &content) {
                                        Ok(()) => format!("已导出 {} 条摘记", rows.len()),
                                        Err(e) => e.into(),
                                    };
                                }
                            }
                        }
                    }
                    if ui.button("取消").clicked() {
                        self.confirm = false;
                    }
                });
            });
        }
        if rows.is_empty() {
            ui.weak("暂无匹配的书签或笔记。阅读时按 Ctrl+D 添加书签，也可以选中文字后右键摘录。");
        }
        let mut jump = None;
        for (i, (book, mark)) in rows.iter().take(self.limit + 40).enumerate() {
            ui.push_id(i, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        if ui
                            .link(
                                RichText::new(trim_title(&book.title, 36))
                                    .size(17.)
                                    .strong(),
                            )
                            .on_hover_text("回到原文")
                            .clicked()
                        {
                            jump = Some((book.id.clone(), (*mark).clone()));
                        }
                        ui.weak(trim_title(&mark.title, 40));
                        ui.weak(format!("{}%", mark.position.percent));
                        if ui.button("回到原文").clicked() {
                            jump = Some((book.id.clone(), (*mark).clone()));
                        }
                    });
                    if !mark.excerpt.is_empty() {
                        ui.label(trim_title(&mark.excerpt, 260));
                    }
                    if !mark.note.is_empty() {
                        ui.colored_label(
                            accent(ui),
                            format!("笔记    {}", trim_title(&mark.note, 260)),
                        );
                    }
                });
            });
        }
        self.more(ui, rows.len());
        jump
    }

    fn settings(&mut self, ui: &mut Ui, shelf: &mut Shelf, changes: &mut Changes) {
        ui.weak("暂停记录会保留历史时长。取消显示会把这本书从足迹和摘记汇总中隐藏，书内仍能查看笔记。已归档或设置为“仅在本机保留后续更改”的书不计时，也不参与汇总。");
        let q = self.filter.trim().to_lowercase();
        let mut count = 0;
        for b in shelf
            .books
            .iter_mut()
            .filter(|b| !b.archived && !b.hidden && b.local() && matches_book(b, &q))
        {
            count += 1;
            if count > self.limit + 40 {
                continue;
            }
            ui.push_id(&b.id, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        ui.strong(trim_title(&b.title, 36));
                        let (mut enabled, mut visible) = (!b.activity.paused, !b.activity.omitted);
                        if ui.checkbox(&mut enabled, "记录阅读时长").changed() {
                            b.activity.paused = !enabled;
                            changes.dirty = true;
                        }
                        if ui.checkbox(&mut visible, "在足迹显示").changed() {
                            b.activity.omitted = !visible;
                            changes.dirty = true;
                        }
                    });
                });
            });
        }
        if count == 0 {
            ui.weak("没有符合条件的书。");
        }
        self.more(ui, count);
    }

    fn show(
        &mut self,
        ui: &mut Ui,
        shelf: &mut Shelf,
        changes: &mut Changes,
        preview: bool,
        message: &mut String,
        today: NaiveDate,
    ) -> Option<(String, Option<Bookmark>)> {
        self.header(ui, today);
        ui.add_space(6.);
        crate::scroll::vertical()
            .id_salt(("study-journal", self.page as u8, self.period as u8))
            .auto_shrink([false, false])
            .show(ui, |ui| match self.page {
                Page::Settings => {
                    self.settings(ui, shelf, changes);
                    None
                }
                Page::Notes => self
                    .notes(ui, shelf, preview, message)
                    .map(|(id, m)| (id, Some(m))),
                _ => self.books(ui, shelf, today).map(|id| (id, None)),
            })
            .inner
    }
}

impl Books {
    pub(super) fn journal_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let busy = self.job.is_some();
        let target = ui
            .add_enabled_ui(!busy, |ui| {
                self.journal.show(
                    ui,
                    &mut self.shelf,
                    &mut self.changes,
                    cx.store.is_preview(),
                    &mut self.message,
                    Local::now().date_naive(),
                )
            })
            .inner;
        if let Some((id, mark)) = target {
            self.open(ui.ctx(), cx, &id);
            self.journal.pending = mark.map(|m| (id, m));
        }
    }

    pub(super) fn follow_journal_mark(&mut self) {
        if self.reader.is_none() && self.job.is_some() {
            return;
        }
        let Some((id, mark)) = self.journal.pending.take() else {
            return;
        };
        let (Some(r), Some(book)) = (&mut self.reader, self.shelf.book(&id)) else {
            return;
        };
        if r.id == id
            && book.visible_in_journal()
            && book
                .marks
                .iter()
                .any(|m| m.position == mark.position && m.title == mark.title)
        {
            r.go_to_bookmark(book, &mark);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::TimeZone;

    pub(super) fn sample() -> (Shelf, NaiveDate) {
        let today = NaiveDate::from_ymd_opt(2026, 4, 26).unwrap();
        let mut shelf = Shelf::default();
        for (i, (title, author, chapter, quote, note)) in [
            (
                "雾港的航线",
                "林光",
                "第三章  灯船",
                "穿过厚雾，第一束灯光落在甲板上。",
                "记得对照书中那张航海图。",
            ),
            (
                "林间札记",
                "杜青",
                "第十二章  春分",
                "清晨的露水沿着叶脉滑向土壤。",
                "春分与惊蛰的观察记录可以对读。",
            ),
            (
                "一座城的散步",
                "章园",
                "城南小巷",
                "街角的修表铺比我们记忆中的更小一些。",
                "",
            ),
        ]
        .into_iter()
        .enumerate()
        {
            let mut b = Book {
                id: (i + 1).to_string().repeat(32),
                hash: (i + 1).to_string().repeat(64),
                title: title.into(),
                author: author.into(),
                ..Book::default()
            };
            for (index, day) in [2, 3, 6, 9, 12, 17, 20, 21, 24, 25, 26]
                .into_iter()
                .enumerate()
            {
                let seconds = (index as u64 + 1) * (i as u64 + 1) * 93;
                b.activity
                    .days
                    .insert(today.with_day(day).unwrap(), seconds);
                b.seconds += seconds;
            }
            b.position.percent = (21 + i * 29) as u8;
            b.position.at = Local
                .with_ymd_and_hms(2026, 4, 26, 15 - i as u32, 30, 0)
                .single()
                .unwrap()
                .timestamp_millis();
            b.marks.push(Bookmark {
                title: chapter.into(),
                position: b.position.clone(),
                note: note.into(),
                excerpt: quote.into(),
                ..Bookmark::default()
            });
            shelf.books.push(b);
        }
        (shelf, today)
    }

    #[test]
    fn old_totals_have_no_invented_dates_and_midnight_splits_elapsed_time() {
        let mut b: Book = serde_json::from_str(r#"{"hash":"a","seconds":60}"#).unwrap();
        assert!(!serde_json::to_value(&b)
            .unwrap()
            .as_object()
            .unwrap()
            .contains_key("activity"));
        let now = Local
            .with_ymd_and_hms(2026, 1, 3, 0, 0, 2)
            .single()
            .unwrap();
        let today = now.date_naive();
        assert!(b.record_time(now.timestamp_millis(), 5));
        assert_eq!(b.seconds, 65);
        let mut shelf = Shelf::default();
        shelf
            .books
            .push(serde_json::from_str(&serde_json::to_string(&b).unwrap()).unwrap());
        let all = summary(&shelf, "", None).0;
        assert_eq!((all.legacy, all.seconds, all.days.len()), (60, 65, 2));
        assert_eq!(summary(&shelf, "", Some((today, today))).0.seconds, 2);
        assert_eq!(all.days[&today.pred_opt().unwrap()], 3);
        assert!(!b.record_time(now.timestamp_millis(), 11));
        b.activity.paused = true;
        assert!(!b.record_time(now.timestamp_millis(), 3));
        assert_eq!(b.seconds, 65);
    }
    #[test]
    fn intervals_share_days_and_privacy_choices_exclude_books_and_notes() {
        let (mut shelf, today) = sample();
        let mut desk = Desk {
            period: Period::Week,
            ..Desk::default()
        };
        let (week, rows) = summary(&shelf, "", desk.range(today).unwrap());
        assert_eq!((week.days.len(), week.active, rows.len()), (5, 3, 3));
        desk.period = Period::Custom;
        desk.from = "2026-04-26".into();
        desk.until = "2026-04-25".into();
        assert!(desk.range(today).is_err());
        desk.until = desk.from.clone();
        assert_eq!(
            summary(&shelf, "林光", desk.range(today).unwrap())
                .0
                .seconds,
            11 * 93
        );
        shelf.books[0].activity.omitted = true;
        shelf.books[1].archived = true;
        shelf.books[2].hidden = true;
        assert!(annotations(&shelf, "", false).is_empty());
        assert_eq!(summary(&shelf, "", None).0.seconds, 0);
    }
    #[test]
    fn export_only_filtered_notes_to_new_text_file() {
        let (shelf, _) = sample();
        assert_eq!(annotations(&shelf, "", true).len(), 2);
        assert_eq!(annotations(&shelf, "叶脉", false).len(), 1);
        let result = text(&annotations(&shelf, "航海图", false)).unwrap();
        assert!(result.contains("灯船") && result.contains("厚雾") && !result.contains("札记"));
        let path = std::env::temp_dir().join(format!("litz-note-{}.txt", uuid::Uuid::new_v4()));
        assert!(export(&path.with_extension("bin"), &result).is_err());
        export(&path, &result).unwrap();
        assert!(export(&path, "overwrite").is_err());
        assert_eq!(std::fs::read_to_string(&path).unwrap(), result);
        std::fs::remove_file(path).unwrap();
    }
}
