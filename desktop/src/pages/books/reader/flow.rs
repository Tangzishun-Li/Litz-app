//! A page is a sequence of measured paragraph fragments. Do not split text at
//! estimated character counts: proportional fonts, CJK breaks and zoom all matter.
use super::*;
use egui::{pos2, text::LayoutJob, vec2, Align2, FontId, Rect, Sense, Stroke, TextFormat};
use std::sync::Arc;

pub(super) type Anchor = (usize, usize);

#[derive(Clone, Copy, PartialEq)]
struct Size {
    chapter: usize,
    count: usize,
    width: f32,
    height: f32,
    columns: usize,
    font: f32,
    indent: bool,
    tracking: f32,
    leading: f32,
    paragraph: f32,
    justify: bool,
    scale: f32,
}

#[derive(Default)]
pub(super) struct Flow {
    size: Option<Size>,
    leaves: Vec<Vec<Piece>>,
    first: usize,
    scroll: f32,
    last_wheel: f64,
}

#[derive(Clone, Debug)]
struct Piece {
    anchor: Anchor,
    y: f32,
    source_y: f32,
    height: f32,
}

pub(super) fn paragraph(
    line: &str,
    p: &Preferences,
    width: f32,
    ink: Color32,
    mark: Color32,
) -> LayoutJob {
    let mut job = LayoutJob::default();
    job.wrap.max_width = width;
    job.justify = p.justify;
    job.append(
        line,
        if p.indent { p.font * 2. } else { 0. },
        TextFormat {
            font_id: FontId::proportional(p.font),
            line_height: Some(p.font * p.leading),
            extra_letter_spacing: p.tracking,
            color: ink,
            background: mark,
            ..Default::default()
        },
    );
    job
}

pub(super) fn measure(
    ui: &egui::Ui,
    line: &str,
    p: &Preferences,
    width: f32,
    ink: Color32,
    mark: Color32,
) -> Arc<egui::Galley> {
    let layout = |w| ui.painter().layout_job(paragraph(line, p, w, ink, mark));
    let first = layout(width);
    // A full-width comma can fall at the start of a soft-wrapped line.
    // Try one character less without changing text or bookmark byte offsets.
    let breaks = |galley: &egui::Galley| {
        galley
            .rows
            .windows(2)
            .filter(|pair| {
                !pair[0].ends_with_newline
                    && pair[1]
                        .glyphs
                        .first()
                        .is_some_and(|g| "，？：；！）”’％".contains(g.chr))
            })
            .count()
    };
    if first.rows.len() >= 2 && line.len() <= 4096 && width >= 12. * p.font {
        let count = breaks(&first);
        if count > 0 {
            let alternate = layout(width - p.font - p.tracking);
            if breaks(&alternate) < count {
                return alternate;
            }
        }
    }
    first
}

fn arrange(ui: &egui::Ui, lines: &[String], p: &Preferences, size: Size) -> Vec<Vec<Piece>> {
    let mut pages = vec![vec![]];
    let mut y = 0.;
    for (i, text) in lines.iter().enumerate() {
        let galley = measure(
            ui,
            text,
            p,
            size.width,
            Color32::WHITE,
            Color32::TRANSPARENT,
        );
        let mut byte = 0;
        let rows = &galley.rows;
        let mut first_on_sheet = 0;
        for (row_idx, row) in rows.iter().enumerate() {
            let h = row.rect.height();
            // Keep short paragraphs together. For longer ones avoid a single
            // isolated line at either edge if a full pair fits the next page.
            let pair = rows
                .get(row_idx + 1)
                .map_or(h, |next| h + next.rect.height());
            let keep_pair = pair <= size.height
                && y + pair > size.height + 0.1
                && (row_idx == 0 || row_idx + 2 == rows.len() && row_idx >= first_on_sheet + 2);
            let keep_short = row_idx == 0
                && rows.len() <= 3
                && galley.size().y <= size.height
                && y + galley.size().y > size.height + 0.1;
            if y > 0. && (y + h > size.height + 0.1 || keep_short || keep_pair) {
                first_on_sheet = row_idx;
                pages.push(Vec::new());
                y = 0.;
            }
            let leaf: &mut Vec<Piece> = pages.last_mut().unwrap();
            if let Some(piece) = leaf.last_mut().filter(|v| v.anchor.0 == i) {
                piece.height = row.rect.bottom() - piece.source_y;
            } else {
                leaf.push(Piece {
                    anchor: (i, byte),
                    y,
                    source_y: row.rect.top(),
                    height: h,
                });
            }
            byte += row.glyphs.iter().map(|g| g.chr.len_utf8()).sum::<usize>()
                + usize::from(row.ends_with_newline);
            y += h;
        }
        y += p.font * p.paragraph;
    }
    pages
}

impl Flow {
    pub(super) fn active(&self) -> bool {
        self.size.is_some()
    }
    pub(super) fn reset(&mut self) {
        *self = Self::default();
    }
    pub(super) fn anchor(&self) -> Option<Anchor> {
        self.leaves.get(self.first)?.first().map(|p| p.anchor)
    }
    fn columns(&self) -> usize {
        self.size.map_or(1, |v| v.columns)
    }
    pub(super) fn has_next(&self) -> bool {
        self.first < self.last()
    }
    fn last(&self) -> usize {
        self.leaves.len().saturating_sub(1) / self.columns() * self.columns()
    }
    fn locate(&self, anchor: Anchor) -> usize {
        let page = self
            .leaves
            .partition_point(|leaf| leaf.first().is_some_and(|piece| piece.anchor <= anchor))
            .saturating_sub(1);
        page / self.columns() * self.columns()
    }
    pub(super) fn advance(&mut self, dir: i32) -> bool {
        let old = self.first;
        if dir < 0 {
            self.first = self.first.saturating_sub(self.columns());
        } else {
            self.first = (self.first + self.columns()).min(self.last());
        }
        old != self.first
    }
    pub(super) fn label(&self) -> String {
        if self.columns() == 1 || self.first + 1 == self.leaves.len() {
            format!("第 {} / {} 页", self.first + 1, self.leaves.len())
        } else {
            format!(
                "第 {}–{} / {} 页",
                self.first + 1,
                self.first + 2,
                self.leaves.len()
            )
        }
    }
    pub(super) fn wheel(&mut self, ui: &egui::Ui, r: Rect, enabled: bool) -> i32 {
        if !enabled
            || !ui.rect_contains_pointer(r)
            || ui.ctx().wants_keyboard_input()
            || ui.ctx().memory(|m| m.any_popup_open())
        {
            self.scroll = 0.;
            return 0;
        }
        let (delta, t) = ui.input(|i| {
            (
                if i.modifiers.is_none() {
                    -i.raw_scroll_delta.y
                } else {
                    0.
                },
                i.time,
            )
        });
        if t - self.last_wheel > 0.48 {
            self.scroll = 0.;
        }
        if delta == 0. || t - self.last_wheel < 0.19 {
            return 0;
        }
        if self.scroll.signum() != delta.signum() {
            self.scroll = 0.;
        }
        self.scroll += delta;
        if self.scroll.abs() < 22. {
            return 0;
        }
        self.scroll = 0.;
        self.last_wheel = t;
        if delta > 0. {
            1
        } else {
            -1
        }
    }
}

fn columns(mode: u8, w: f32, h: f32, p: &Preferences) -> usize {
    let (left, right) = p.sides();
    let (above, below) = p.vertical();
    let min = (p.font * 10.).max(288.) + left + right;
    if h < (p.font * p.leading * 2. + above + below + 10.).max(226.) || w < min {
        return 0;
    }
    match mode {
        0 if w >= 1020_f32.max(2. * min + 16.) => 2,
        2 => 1,
        3 if w >= 2. * min + 16. => 2,
        3 => 1,
        _ => 0,
    }
}
impl Session {
    pub(super) fn paged(
        &mut self,
        ui: &mut egui::Ui,
        book: &Book,
        p: &Preferences,
        height: f32,
        fill: Color32,
        ink: Color32,
        dark: bool,
    ) -> bool {
        let width = ui.available_width();
        let page = &self.doc.chapters[self.page];
        let columns = columns(p.mode, width, height, p);
        // The scroll reader interleaves archive pictures with the original lines.
        // Avoid building a second layout of unusually large unsplit chapters.
        if columns == 0
            || !page.pictures.is_empty()
            || page.lines.is_empty()
            || page.lines.len() > 8000
            || page.lines.iter().map(String::len).sum::<usize>() > 256 * 1024
        {
            if self.flow.active() {
                if self.jump.is_none() {
                    self.jump = self.flow.anchor().map(|a| a.0);
                }
                self.flow.reset();
                self.pending = Some(self.fraction);
                self.extent = 0.;
            }
            return false;
        }
        let gap = 14.;
        let sheet = ((width - gap * (columns - 1) as f32) / columns as f32).floor();
        let (inside, outside) = p.sides();
        let (above, below) = p.vertical();
        let body = (sheet - inside - outside).min(p.width).floor();
        let size = Size {
            chapter: self.page,
            count: page.lines.len(),
            width: body,
            height: (height - above - below).floor(),
            columns,
            font: p.font,
            indent: p.indent,
            tracking: p.tracking,
            leading: p.leading,
            paragraph: p.paragraph,
            justify: p.justify,
            scale: ui.ctx().pixels_per_point(),
        };
        let reflow = self.flow.size != Some(size);
        let mut target = self.jump.map(|i| (i, self.jump_byte));
        if let Some(line) = self.speech.jump() {
            target = Some((line, 0));
        }
        let restoring = self.pending.is_some();
        if reflow {
            if target.is_none() {
                target = self.flow.anchor().or_else(|| {
                    (self.pending.is_none() && self.extent > 0.).then_some((self.visible_line, 0))
                });
            }
            self.flow.leaves = arrange(ui, &page.lines, p, size);
            self.flow.size = Some(size);
        }
        if let Some(a) = target {
            self.flow.first = self.flow.locate(a);
        } else if reflow || self.pending.is_some() {
            self.flow.first = ((self.fraction.clamp(0., 1.) * (self.flow.last() / columns) as f32)
                .round() as usize
                * columns)
                .min(self.flow.last());
        }
        self.jump = None;
        self.jump_byte = 0;
        self.pending = None;
        self.delta = 0.;
        self.extent = self.flow.last() as f32;
        let (r, _) = ui.allocate_exact_size(vec2(width, height), Sense::hover());
        let wheel = self.flow.wheel(ui, r, p.wheel);
        if wheel != 0 && !self.flow.advance(wheel) {
            self.deferred_turn = wheel;
        }
        self.visible_line = self.flow.anchor().unwrap_or_default().0;
        self.fraction = if self.flow.last() == 0 {
            0.
        } else {
            self.flow.first as f32 / self.flow.last() as f32
        };
        self.reflowed = (reflow || restoring) && wheel == 0;
        let muted = ink.gamma_multiply(0.67);
        let hairline = ink.gamma_multiply(0.14);
        for col in 0..columns {
            let idx = self.flow.first + col;
            let left = r.min.x + col as f32 * (sheet + gap);
            let rect = Rect::from_min_size(pos2(left, r.top()), vec2(sheet, height));
            let x = left + (sheet - body + inside - outside) / 2.;
            let painter = ui.painter().with_clip_rect(rect.intersect(ui.clip_rect()));
            painter.rect_filled(rect, 14, fill);
            if p.header != 4 {
                let rule = r.top() + above - p.title_gap;
                painter.line_segment(
                    [pos2(x, rule), pos2(x + body, rule)],
                    Stroke::new(1.0_f32, hairline),
                );
                let title = p.header_title(col, &book.title, &page.title);
                let font = p.title_size;
                painter
                    .with_clip_rect(
                        Rect::from_min_max(pos2(x, r.top()), pos2(x + body, rule))
                            .intersect(ui.clip_rect()),
                    )
                    .text(
                        pos2(x, rule - font * 0.6 - 8.),
                        Align2::LEFT_CENTER,
                        trim_title(&title, (body / (font + 1.)).floor() as usize),
                        FontId::proportional(font),
                        if col == 0 { ink } else { muted },
                    );
            }
            let Some(leaf) = self.flow.leaves.get(idx) else {
                painter.text(
                    rect.center(),
                    Align2::CENTER_CENTER,
                    if self.page + 1 == self.doc.chapters.len() {
                        "全书完"
                    } else {
                        "本章完"
                    },
                    FontId::proportional(17.),
                    muted,
                );
                continue;
            };
            let footer = p.footer(
                idx + 1,
                self.flow.leaves.len(),
                self.page,
                self.doc.chapters.len(),
            );
            if !footer.is_empty() {
                painter.text(
                    pos2(rect.center().x, rect.bottom() - p.below - 12.),
                    Align2::CENTER_CENTER,
                    footer,
                    FontId::proportional(14.),
                    muted,
                );
            }
            for part in leaf {
                let line = part.anchor.0;
                let text = &page.lines[line];
                let mark = self.notes.marker(
                    line,
                    self.speech.paragraph() == Some(line)
                        || self.find.and_then(|n| self.hits.get(n)) == Some(&(self.page, line)),
                    dark,
                );
                let galley = measure(ui, text, p, body, ink, mark);
                let top = r.top() + above + part.y;
                let clip = Rect::from_min_size(pos2(x - 2., top), vec2(body + 4., part.height))
                    .intersect(ui.clip_rect());
                let bounds =
                    Rect::from_min_size(pos2(x, top - part.source_y), vec2(body, galley.size().y));
                // Reuse the original galley for both sides of a split paragraph:
                // rows keep their measured breaks and text remains selectable.
                let mut block = ui.new_child(
                    egui::UiBuilder::new()
                        .id_salt(("leaf", idx, line))
                        .max_rect(bounds)
                        .layout(Layout::top_down(Align::Min)),
                );
                block.set_clip_rect(clip);
                let hit = block.add(egui::Label::new(galley).selectable(true));
                if notes::paragraph_menu(&hit, text) {
                    self.excerpt = Some(part.anchor);
                }
            }
            p.ruler_at(
                ui,
                Rect::from_min_size(pos2(x, r.top() + above), vec2(body, size.height)),
                dark,
            );
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pages::books::content::Chapter;
    fn sample() -> (Book, Document) {
        let book = Book {
            title: "测试书".into(),
            kind: "TXT".into(),
            id: "1".repeat(32),
            ..Default::default()
        };
        let doc = Document {
            chapters: vec![
                Chapter {
                    title: "第一节".into(),
                    lines: (0..22)
                        .map(|i| format!("{i} {}", "Long text and 字句 ".repeat(39)))
                        .collect(),
                    ..Default::default()
                },
                Chapter {
                    title: "下一节".into(),
                    lines: vec!["短段落".into()],
                    ..Default::default()
                },
            ],
            ..Default::default()
        };
        (book, doc)
    }
    fn frame(
        ctx: &egui::Context,
        reader: &mut Session,
        book: &mut Book,
        prefs: &mut Preferences,
        w: f32,
        events: Vec<egui::Event>,
    ) {
        let raw = egui::RawInput {
            screen_rect: Some(Rect::from_min_size(pos2(0., 0.), vec2(w, 673.))),
            events,
            ..Default::default()
        };
        let _ = ctx.run(raw, |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| {
                let mut settings = Settings {
                    common: prefs.clone(),
                    ..Default::default()
                };
                reader.ui(
                    ui,
                    book,
                    &mut settings,
                    &mut Pictures::default(),
                    &mut Changes::default(),
                    true,
                );
                *prefs = settings.common;
                assert!(ui.min_rect().right() <= w + 1., "{w} {:?}", ui.min_rect());
            });
        });
    }
    fn key(k: Key, m: egui::Modifiers) -> Vec<egui::Event> {
        vec![egui::Event::Key {
            key: k,
            physical_key: None,
            pressed: true,
            repeat: false,
            modifiers: m,
        }]
    }
    #[test]
    fn short_paragraph_is_not_stranded_across_two_pages() {
        let ctx = egui::Context::default();
        let _ = ctx.run(Default::default(), |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| {
                let style = Preferences {
                    paragraph: 0.,
                    ..Default::default()
                };
                let lines = vec![
                    "One".to_owned(),
                    "Two".to_owned(),
                    "Three\nFour\nFive".to_owned(),
                ];
                let row = measure(
                    ui,
                    "One",
                    &style,
                    400.,
                    Color32::WHITE,
                    Color32::TRANSPARENT,
                )
                .size()
                .y;
                let size = Size {
                    chapter: 0,
                    count: lines.len(),
                    width: 400.,
                    height: 4.1 * row,
                    columns: 1,
                    font: style.font,
                    indent: false,
                    tracking: 0.,
                    leading: style.leading,
                    paragraph: 0.,
                    justify: false,
                    scale: 1.,
                };
                let pages = arrange(ui, &lines, &style, size);
                assert_eq!(pages.len(), 2);
                assert_eq!(pages[0].len(), 2);
                assert_eq!(pages[1][0].anchor, (2, 0));
            });
        });
    }

    #[test]
    fn page_fragments_never_skip_long_lines_or_break_a_character() {
        let (mut book, doc) = sample();
        let mut r = Session::open(&book, doc);
        let ctx = egui::Context::default();
        let mut p = Preferences {
            mode: 3,
            indent: true,
            justify: true,
            ..Default::default()
        };
        frame(&ctx, &mut r, &mut book, &mut p, 1290., vec![]);
        assert_eq!(r.flow.columns(), 2);
        assert!(r.flow.leaves.len() > 4);
        let mut end = vec![0_f32; r.doc.chapters[0].lines.len()];
        let mut pieces = 0;
        let mut last = None;
        for (idx, leaf) in r.flow.leaves.iter().enumerate() {
            for piece in leaf {
                let (line, byte) = piece.anchor;
                assert!(last.is_none_or(|prior| prior < piece.anchor));
                last = Some(piece.anchor);
                assert!(r.doc.chapters[0].lines[line].is_char_boundary(byte));
                assert_eq!(r.flow.locate(piece.anchor), idx / 2 * 2);
                assert!((end[line] - piece.source_y).abs() < 1.);
                end[line] = piece.source_y + piece.height;
                assert!(piece.y + piece.height <= r.flow.size.unwrap().height + 1.);
                pieces += 1;
            }
        }
        assert!(end.iter().all(|n| *n > 0.) && pieces > end.len());
        let _ = ctx.run(egui::RawInput::default(), |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| {
                for (i, line) in r.doc.chapters[0].lines.iter().enumerate() {
                    let galley = measure(
                        ui,
                        line,
                        &p,
                        r.flow.size.unwrap().width,
                        Color32::WHITE,
                        Color32::TRANSPARENT,
                    );
                    assert!((galley.size().y - end[i]).abs() <= 1.);
                }
            });
        });
        frame(
            &ctx,
            &mut r,
            &mut book,
            &mut p,
            1290.,
            key(Key::PageDown, egui::Modifiers::NONE),
        );
        assert_eq!(r.flow.first, 2);
        let a = book.position.anchor.unwrap();
        p.font = 25.;
        frame(&ctx, &mut r, &mut book, &mut p, 611., vec![]);
        assert_eq!(r.flow.columns(), 1);
        assert_eq!(r.flow.first, r.flow.locate(a));
        assert_eq!(book.position.anchor, Some(a));
        let (_, doc) = sample();
        let mut again = Session::open(&book, doc);
        frame(&ctx, &mut again, &mut book, &mut p, 1220., vec![]);
        assert_eq!(again.flow.first, again.flow.locate(a));
        assert!(again.turn(1, 400.));
        again.flow.first = again.flow.last();
        assert!(again.turn(1, 400.));
        assert_eq!(again.page, 1);
        frame(&ctx, &mut again, &mut book, &mut p, 1220., vec![]);
        assert!(again.turn(-1, 400.));
        frame(&ctx, &mut again, &mut book, &mut p, 1220., vec![]);
        assert_eq!(again.page, 0);
        assert_eq!(again.flow.first, again.flow.last());
    }

    #[test]
    fn focus_quick_mark_search_and_illustrated_fallback() {
        let (mut b, doc) = sample();
        let mut r = Session::open(&b, doc);
        let ctx = egui::Context::default();
        let mut p = Preferences::default();
        frame(
            &ctx,
            &mut r,
            &mut b,
            &mut p,
            1350.,
            key(Key::F11, egui::Modifiers::NONE),
        );
        assert!(r.focus && r.flow.columns() == 2);
        assert!(r.back());
        assert!(!r.focus);
        r.hits = vec![(0, 12)];
        r.find(0);
        frame(&ctx, &mut r, &mut b, &mut p, 1350., vec![]);
        assert_eq!(r.flow.first, r.flow.locate((12, 0)));
        frame(
            &ctx,
            &mut r,
            &mut b,
            &mut p,
            1350.,
            key(Key::D, egui::Modifiers::COMMAND),
        );
        assert_eq!(b.marks.len(), 1);
        assert!(r.panel == Panel::Marks);
        for panel in [
            Panel::Marks,
            Panel::Chapters,
            Panel::Display,
            Panel::Search,
            Panel::Closed,
        ] {
            r.panel = panel;
            frame(&ctx, &mut r, &mut b, &mut p, 402., vec![]);
        }
        r.doc.chapters[0]
            .pictures
            .push((0, "illustration".into(), "图".into()));
        frame(&ctx, &mut r, &mut b, &mut p, 1300., vec![]);
        assert!(!r.flow.active());
    }
}
