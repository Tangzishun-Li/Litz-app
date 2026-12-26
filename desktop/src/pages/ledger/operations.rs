//! Private local tools. Previews and receipt textures live only for the current sheet.
mod change;
mod inspect;
mod panel;
mod picture;
mod poster;
pub(super) mod report;
mod search;

use super::{
    local::{self, exact_money as money, Library},
    ui::{button, card, input, muted, pair, primary, select, title},
    *,
};
use chrono::{Datelike, Days, Local};
use egui::Ui;
pub(super) use search::Criteria;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, PartialEq, Eq)]
pub(super) enum Facet {
    Category(Kind, String),
    Tag(String),
}

impl Facet {
    fn name(&self) -> &str {
        match self {
            Self::Category(_, name) | Self::Tag(name) => name,
        }
    }

    fn label(&self) -> String {
        match self {
            Self::Category(kind, name) => format!("{}分类 · {name}", kind.label()),
            Self::Tag(name) => format!("标签 · #{name}"),
        }
    }

    fn available(&self, book: &LocalBook) -> bool {
        match self {
            Self::Category(kind, name) => book.category(*kind, name).is_some(),
            Self::Tag(name) => book.tags.iter().any(|t| t.name == *name),
        }
    }

    fn has(&self, book: &LocalBook, row: &Row, children: bool) -> bool {
        match self {
            Self::Category(kind, name) => {
                row.kind == *kind
                    && (row.category == *name
                        || (children
                            && book
                                .category(*kind, &row.category)
                                .is_some_and(|c| c.parent == *name)))
            }
            Self::Tag(name) => row.tags.contains(name),
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum TaskKind {
    Edit,
    Copy,
    Move,
}

pub(super) enum Run {
    Batch(TaskKind),
    MoveOne(String),
    Inspect(Facet),
    Migrate(Facet),
    Preview,
    Commit,
    Original,
    Slide(usize),
    SaveOriginal,
    Preset(Facet),
    Repeat(String),
    Dated(NaiveDate),
    ReportMonth(NaiveDate),
    Poster(bool),
    SavePoster,
}

#[derive(Default)]
pub(super) struct Tools {
    source: String,
    origin: Sheet,
    edit: Option<change::Changes>,
    review: Option<change::Review>,
    inspect: Option<inspect::Details>,
    picture: Option<picture::Original>,
    poster: Option<poster::Poster>,
    page: usize,
    confirmed: bool,
}

pub(super) fn draw(
    ui: &mut Ui,
    tools: &mut Tools,
    book: &LocalBook,
    shelf: &Library,
    a: &mut Action,
) {
    if book.private || tools.source != book.id {
        muted(ui, "请返回原账本后再操作。");
        return;
    }
    if let Some(poster) = &mut tools.poster {
        poster.show(ui, a);
    } else if let Some(image) = &mut tools.picture {
        image.show(ui, a);
    } else if let Some(review) = &tools.review {
        panel::review(ui, review, &mut tools.page, &mut tools.confirmed, a);
    } else if let Some(draft) = &mut tools.edit {
        panel::options(ui, draft, book, shelf, a);
    } else if let Some(data) = &mut tools.inspect {
        data.show(ui, book, a);
    }
}

fn export_local(filename: &str, extension: &str, bytes: &[u8]) -> Result<bool> {
    use std::io::Write;
    const WRITE: &str = "无法保存图片。请检查保存目录可用空间和写入权限。";
    let Some(path) = rfd::FileDialog::new()
        .add_filter("图片", &[extension])
        .set_file_name(filename)
        .save_file()
    else {
        return Ok(false);
    };
    require(
        path.extension()
            .and_then(|v| v.to_str())
            .is_some_and(|s| s.eq_ignore_ascii_case(extension)),
        "请保留建议的图片扩展名。",
    )?;
    let mut output =
        tempfile::NamedTempFile::new_in(path.parent().ok_or(WRITE)?).map_err(|_| WRITE)?;
    output.write_all(bytes).map_err(|_| WRITE)?;
    output.as_file().sync_all().map_err(|_| WRITE)?;
    output
        .persist_noclobber(path)
        .map_err(|_| "文件已存在或不可写，请另选一个新文件名。")?;
    Ok(true)
}

impl Ledger {
    fn selected_album(&self, sheet: Sheet) -> Result<&local::Receipt> {
        match sheet {
            Sheet::Detail => self
                .form
                .row
                .as_ref()
                .and_then(|r| self.local.receipts.get(&r.id)),
            Sheet::Edit | Sheet::Preview => self.form.entry.receipt.as_ref(),
            _ => None,
        }
        .ok_or(CHANGED)
    }

    pub(super) fn tools_back(&mut self) -> bool {
        let tools = &mut self.form.tools;
        if tools.review.take().is_some() {
            tools.confirmed = false;
            tools.page = 0;
        } else if tools.edit.take().is_some() && tools.inspect.is_some() {
            // Returning from a migration reopens the same drill-down.
        } else {
            let origin = tools.origin;
            *tools = Tools::default();
            if origin == Sheet::Main {
                return false;
            }
            self.sheet = origin;
        }
        true
    }

    pub(super) fn flow_tool(
        &mut self,
        ctx: &egui::Context,
        store: &mut Store,
        op: Run,
    ) -> Result<()> {
        require(
            self.current()?.context.is_none() && !self.local.private && store.enabled("ledger"),
            DENIED,
        )?;
        let mut tools = Tools {
            source: self.local.id.clone(),
            origin: self.sheet,
            ..Default::default()
        };
        match op {
            Run::Poster(annual) => {
                require(self.sheet == Sheet::Main, CHANGED)?;
                tools.poster = Some(poster::Poster::new(
                    ctx,
                    &self.local,
                    self.current()?.window,
                    annual,
                )?);
            }
            Run::SavePoster => {
                require(
                    !self.synthetic
                        && self.sheet == Sheet::Tools
                        && self.form.tools.source == self.local.id,
                    DENIED,
                )?;
                if self.form.tools.poster.as_mut().ok_or(CHANGED)?.save()? {
                    self.status = Some("分享卡已保存到本机。");
                }
                return Ok(());
            }
            Run::Original => {
                let album = self.selected_album(self.sheet)?;
                tools.picture = Some(picture::Original::load(
                    ctx,
                    album,
                    self.form.entry.picture_index,
                )?);
            }
            Run::Slide(index) => {
                require(
                    self.sheet == Sheet::Tools
                        && self.form.tools.picture.is_some()
                        && self.form.tools.source == self.local.id,
                    CHANGED,
                )?;
                let album = self.selected_album(self.form.tools.origin)?;
                let next = picture::Original::load(ctx, album, index)?;
                let preview = if self.form.entry.preview.is_some() {
                    Some(album.images().nth(index).ok_or(CHANGED)?.image(ctx)?)
                } else {
                    None
                };
                self.form.entry.preview = preview;
                self.form.entry.picture_index = index;
                self.form.tools.picture = Some(next);
                return Ok(());
            }
            Run::SaveOriginal => {
                require(
                    !self.synthetic
                        && self.sheet == Sheet::Tools
                        && self.form.tools.source == self.local.id,
                    DENIED,
                )?;
                let image = self.form.tools.picture.as_ref().ok_or(CHANGED)?;
                let album = self.selected_album(self.form.tools.origin)?;
                if image.save(album)? {
                    self.status = Some("所选小票原图已另存到本机。");
                }
                return Ok(());
            }
            Run::Inspect(facet) => {
                require(facet.available(&self.local), CHANGED)?;
                if self.sheet == Sheet::Tools {
                    tools.origin = self.form.tools.origin;
                }
                tools.inspect = Some(inspect::Details::new(facet, self.current()?.window));
            }
            Run::Batch(kind) => {
                require(
                    self.sheet == Sheet::Main && !self.desk.selected.is_empty(),
                    CHANGED,
                )?;
                tools.edit = Some(change::Changes::batch(
                    &self.local,
                    kind,
                    self.desk.selected.clone(),
                )?);
            }
            Run::MoveOne(id) => {
                require(matches!(self.sheet, Sheet::Detail | Sheet::Main), CHANGED)?;
                tools.edit = Some(change::Changes::batch(
                    &self.local,
                    TaskKind::Move,
                    BTreeSet::from([id]),
                )?);
            }
            Run::Migrate(facet) => {
                require(facet.available(&self.local), CHANGED)?;
                let edit = change::Changes::migration(facet);
                if self.sheet == Sheet::Tools {
                    require(
                        self.form.tools.inspect.is_some() && self.form.tools.edit.is_none(),
                        CHANGED,
                    )?;
                    self.form.tools.edit = Some(edit);
                    return Ok(());
                }
                tools.edit = Some(edit);
            }
            Run::ReportMonth(month) => {
                require(
                    self.sheet == Sheet::Main
                        && self.desk.panel == Panel::Stats
                        && month.day() == 1
                        && (2..=9997).contains(&month.year()),
                    CHANGED,
                )?;
                let mut query = self.current()?.query.clone();
                query.month = Some(month);
                self.show_local(query)?;
                return Ok(());
            }
            Run::Dated(date) => {
                require((2..=9997).contains(&date.year()), WHEN)?;
                let mut draft = Draft::new(Zone::Local);
                let mut extra = entry::Entry::new(&self.local);
                extra.apply_default(&mut draft, &self.local);
                if date != Local::now().date_naive() {
                    draft.at = format!("{date} 12:00");
                }
                self.form.draft = Some(draft);
                self.form.entry = extra;
                self.form.tools = Tools::default();
                self.sheet = Sheet::Edit;
                return Ok(());
            }
            Run::Preset(facet) => {
                require(facet.available(&self.local), CHANGED)?;
                let mut draft = Draft::new(Zone::Local);
                let mut extra = entry::Entry::new(&self.local);
                match facet {
                    Facet::Category(kind, name) => {
                        draft.kind = kind;
                        draft.category = name;
                    }
                    Facet::Tag(name) => extra.tags.push(name),
                }
                extra.apply_default(&mut draft, &self.local);
                self.form.draft = Some(draft);
                self.form.entry = extra;
                self.form.tools = Tools::default();
                self.sheet = Sheet::Edit;
                return Ok(());
            }
            Run::Repeat(id) => {
                let row = self.local.rows.iter().find(|r| r.id == id).ok_or(CHANGED)?;
                let (mut draft, mut extra) = entry::Entry::edit(&self.local, row, true);
                // A copied schedule is a new instruction. Avoid triggering it at the time of the original receipt.
                let now = Local::now().date_naive();
                draft.at = format!(
                    "{} {}",
                    now.checked_add_days(Days::new(1)).ok_or(WHEN)?,
                    Zone::Local.show(row.at).format("%H:%M")
                );
                extra.repeat = true;
                self.form.entry = extra;
                self.form.draft = Some(draft);
                self.form.tools = Tools::default();
                self.sheet = Sheet::Edit;
                return Ok(());
            }
            Run::Preview | Run::Commit => {
                let state = &self.form.tools;
                require(
                    self.sheet == Sheet::Tools && state.source == self.local.id,
                    CHANGED,
                )?;
                let draft = state.edit.as_ref().ok_or(CHANGED)?;
                let committing = matches!(op, Run::Commit);
                if committing {
                    require(
                        state.confirmed && state.review.is_some(),
                        "请先核对预演结果。",
                    )?;
                }
                let changed = draft.prepare(&self.local, &self.library)?;
                if !committing {
                    self.form.tools.review = Some(changed.review);
                    self.form.tools.confirmed = false;
                    self.form.tools.page = 0;
                    return Ok(());
                }
                require(
                    state.review.as_ref() == Some(&changed.review),
                    "资料已改变，请返回后重新预演。",
                )?;
                let query = self.current()?.query.clone();
                let message = changed.review.done;
                if let Some(shelf) = changed.shelf {
                    let view = Loaded::local(&changed.book, query)?;
                    vault::save_library(store, &changed.book, &shelf)?;
                    self.library = shelf;
                    self.local = changed.book;
                    self.exchange = Default::default();
                    self.mirror = Default::default();
                    self.set_view(Box::new(view));
                } else {
                    self.save_local(store, changed.book, query)?;
                }
                self.status = Some(message);
                return Ok(());
            }
        }
        self.form.tools = tools;
        self.sheet = Sheet::Tools;
        Ok(())
    }
}
