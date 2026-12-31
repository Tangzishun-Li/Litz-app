use super::toolbar::Icon;
use super::*;
use crate::desktop_ui::{art, Scene};
use egui::{Align, Layout, Pos2, Rect, Sense};
use std::collections::HashMap;

mod interaction;
mod rows;
mod tree;
mod workspace;
use interaction::Shortcut;

const MIN_LIST: f32 = 282.;
const MIN_READER: f32 = 442.;

pub(super) fn can_split(size: Vec2) -> bool {
    size.x >= MIN_LIST + MIN_READER
}

// Window choices and the browse cursor live only in this account's open view.
// Previewing a row must never mutate Library::last or construct a Reader.
#[derive(Default)]
pub(super) struct View {
    source_width: Option<f32>,
    stream_width: Option<f32>,
    split: bool,
    cursor: interaction::Cursor,
}

impl View {
    pub(super) fn reset_cursor(&mut self) {
        self.cursor = interaction::Cursor::default();
    }
}

const MIN_WIDTH: f32 = 380.;
const MAX_WIDTH: f32 = 2560.;

fn article_width(prefs: &state::Preferences, available: f32) -> f32 {
    let available = available.max(1.);
    if prefs.fit_width {
        available
    } else {
        prefs.width.clamp(MIN_WIDTH, MAX_WIDTH).min(available)
    }
}

fn column_widths(prefs: &state::Preferences, pane: f32) -> (f32, f32) {
    // Leave room for the surface margins and scrollbar, then center the text
    // between equal gutters in both preview and reading mode.
    let column = (pane - 38.).max(100.);
    (column, article_width(prefs, column - 26.))
}

pub(super) fn type_controls(ui: &mut Ui, prefs: &mut state::Preferences) -> bool {
    let mut changed = ui
        .add(egui::Slider::new(&mut prefs.font, 14.0..=34.).text("字号"))
        .changed();
    changed |= ui
        .add(egui::Slider::new(&mut prefs.spacing, 1.1..=2.2).text("行距"))
        .changed();
    ui.separator();
    changed |= ui.checkbox(&mut prefs.fit_width, "适应窗口宽度").changed();
    changed |= ui
        .add_enabled(
            !prefs.fit_width,
            egui::Slider::new(&mut prefs.width, MIN_WIDTH..=MAX_WIDTH)
                .fixed_decimals(0)
                .suffix(" px")
                .text("正文宽度"),
        )
        .on_hover_text("拖动滑块或点击数值输入宽度。窗口较窄时自动收缩。")
        .changed();
    changed
}

struct Loaded {
    body: Body,
    full: bool,
    key: Option<String>,
}

// Persist the same fraction of the fully expanded document that earlier
// versions used. A folded section removes a single contiguous vertical span.
#[derive(Clone, Copy, Default)]
struct Fold {
    start: f32,
    height: f32,
}

impl Fold {
    fn expanded(self, y: f32) -> f32 {
        if y >= self.start && y > 0. {
            y + self.height
        } else {
            y
        }
    }

    fn visible(self, y: f32) -> f32 {
        if y > self.start {
            (y - self.height).max(self.start)
        } else {
            y
        }
    }
}

pub(super) struct Reader {
    pub id: String,
    queue: Vec<String>,
    reveal_current: bool,
    body: Body,
    task: Option<Job<Loaded>>,
    summary_folded: bool,
    summary_height: Option<([f32; 3], f32)>,
    fold: Fold,
    full: bool,
    supplement: bool,
    status: String,
    seek: Option<f32>,
    extent: f32,
    layout: Option<[f32; 3]>,
    fraction: f32,
    saved: i64,
    find: Option<String>,
    focus_find: bool,
    anchor: Option<usize>,
    goto: bool,
    /// Keep image heights even after texture eviction to stop scroll jumps.
    shapes: HashMap<String, Vec2>,
    focus: Option<String>,
    pub speech: super::super::books::speech::Speech,
    visible_line: usize,
}

impl Reader {
    fn open(
        ctx: &egui::Context,
        entry: &Entry,
        queue: Vec<String>,
        cache: &Cache,
        requested_full: bool,
    ) -> Self {
        let mut reader = Self {
            id: entry.key.clone(),
            queue,
            reveal_current: true,
            body: Body::default(),
            task: None,
            summary_folded: false,
            summary_height: None,
            fold: Fold::default(),
            full: false,
            supplement: false,
            status: String::new(),
            seek: Some(entry.progress),
            extent: 0.,
            layout: None,
            fraction: entry.progress,
            saved: now_ms(),
            find: None,
            focus_find: false,
            anchor: None,
            goto: false,
            shapes: HashMap::new(),
            focus: None,
            speech: Default::default(),
            visible_line: 0,
        };
        reader.load(ctx, entry, cache, requested_full);
        reader
    }
    fn load(&mut self, ctx: &egui::Context, e: &Entry, cache: &Cache, prefer: bool) {
        self.speech.stop();
        let cache = cache.clone();
        let key = e.body.clone();
        let full = e.full.clone();
        self.status.clear();
        self.supplement = prefer;
        self.task = Some(Job::launch(ctx, move |cancel| {
            cancel.check()?;
            if prefer && !full.is_empty() {
                if let Ok(body) = Body::load(&cache, &full) {
                    return Ok(Loaded {
                        body,
                        full: true,
                        key: None,
                    });
                }
            }
            Ok(Loaded {
                body: Body::load(&cache, &key)?,
                full: false,
                key: None,
            })
        }));
    }

    fn fetch(&mut self, ctx: &egui::Context, e: &Entry, cache: &Cache) {
        let Some(url) = runtime::article(&e.link) else {
            self.status = "原文地址不可用，继续显示订阅内容".into();
            return;
        };
        let cache = cache.clone();
        let len = self.body.chars();
        self.status = "正在补全正文".into();
        self.supplement = false;
        self.task = Some(Job::launch(ctx, move |cancel| {
            let (url, raw) = runtime::get_article(&url, 3 << 20, &cancel)?;
            let body = parser::body(&decode(&raw)?, Some(&url), true);
            if body.chars() <= len || body.chars() < 60 {
                return Err("未找到更完整的正文，已保留订阅内容".into());
            }
            let key = body.cache(&cache, &cancel)?;
            cache.prune();
            Ok(Loaded {
                body,
                full: true,
                key: Some(key),
            })
        }));
    }

    pub fn back(&mut self) -> bool {
        if self.focus.take().is_some() {
            true
        } else if self.find.take().is_some() {
            self.anchor = None;
            true
        } else {
            false
        }
    }
    fn next(&self, offset: isize) -> Option<String> {
        let i = self.queue.iter().position(|k| *k == self.id)?;
        self.queue.get(i.checked_add_signed(offset)?).cloned()
    }

    fn progress_line(&self, ui: &mut Ui) {
        let (bar, hit) =
            ui.allocate_exact_size(Vec2::new(ui.available_width(), 3.), Sense::hover());
        ui.painter()
            .rect_filled(bar, 2, ui.visuals().faint_bg_color);
        let distance = self.extent - self.fold.height;
        if distance > 0. {
            let position = self.fold.visible(self.extent * self.fraction);
            let progress = (position / distance).clamp(0., 1.);
            let filled =
                Rect::from_min_size(bar.min, Vec2::new(bar.width() * progress, bar.height()));
            ui.painter().rect_filled(filled, 2, accent(ui));
            let label = format!("阅读进度 {:.0}%", progress * 100.);
            hit.widget_info(|| {
                egui::WidgetInfo::labeled(egui::WidgetType::Label, ui.is_enabled(), &label)
            });
            hit.on_hover_text(label);
        }
    }

    fn search(&mut self, ui: &mut Ui) {
        let Some(q) = self.find.as_mut() else {
            return;
        };
        let mut close = false;
        ui.horizontal_wrapped(|ui| {
            let width = (ui.available_width() - 340.).clamp(178., 420.);
            let input = crate::desktop_ui::search_limited(ui, q, "查找正文", width, 128);
            if self.focus_find {
                input.request_focus();
                self.focus_find = false;
            }
            let text = q.trim().to_lowercase();
            let hits: Vec<_> = if text.is_empty() {
                vec![]
            } else {
                self.body
                    .lines
                    .iter()
                    .enumerate()
                    .filter(|(_, line)| line.to_lowercase().contains(&text))
                    .map(|(i, _)| i)
                    .collect()
            };
            if input.changed() || self.anchor.is_none() && !hits.is_empty() {
                self.anchor = hits.first().copied();
                self.goto = true;
            }
            let current = self.anchor.and_then(|i| hits.iter().position(|h| *h == i));
            ui.weak(format!("{} / {}", current.map_or(0, |i| i + 1), hits.len()));
            if !hits.is_empty() {
                if ui.button("上一个").clicked() {
                    self.anchor = Some(hits[(current.unwrap_or(0) + hits.len() - 1) % hits.len()]);
                    self.goto = true;
                }
                let enter = input.enabled()
                    && input.lost_focus()
                    && ui.input(|i| {
                        i.key_pressed(egui::Key::Enter)
                            && !i.events.iter().any(|e| matches!(e, egui::Event::Ime(_)))
                    });
                if enter {
                    input.request_focus();
                }
                if ui.button("下一个").clicked() || enter {
                    self.anchor = Some(hits[current.map_or(0, |i| (i + 1) % hits.len())]);
                    self.goto = true;
                }
            }
            close = ui.button("完成").clicked();
        });
        if self.goto {
            self.speech.stop();
        }
        if close {
            self.find = None;
            self.anchor = None;
        }
    }
}

// Allocate from the article column, not the whole desktop (the sidebar can collapse).
fn preview_size(width: f32) -> Option<Vec2> {
    if width <= 330. {
        return None;
    }
    let w = (width * 0.24).clamp(112., 248.);
    Some(Vec2::new(w, (w * 0.60).max(83.)))
}

#[test]
fn article_preview_keeps_room_for_text_and_scales_on_desktop() {
    assert_eq!(preview_size(330.), None);
    let compact = preview_size(340.).unwrap();
    assert_eq!(preview_size(400.), Some(compact));
    let wide = preview_size(1080.).unwrap();
    assert!(340. - compact.x - 14. >= 210.);
    assert!(wide.x > 210. && wide.y > 130.);
    assert_eq!(Some(wide), preview_size(2200.));
}

fn thumb(
    ui: &Ui,
    images: &mut Pictures,
    cache: Option<&Cache>,
    src: &str,
    title: &str,
    rect: Rect,
) {
    if !ui.is_rect_visible(rect) {
        return;
    }
    let tex = cache.and_then(|dir| {
        let url = media(src, None)?;
        images.load(
            ui.ctx(),
            &digest(url.as_str().as_bytes()),
            false,
            Picture::Online(url, dir.child("media")),
        )
    });
    if let Some(tex) = tex {
        let ts = tex.size_vec2();
        let crop = (rect.width() / ts.x).max(rect.height() / ts.y);
        let uv = Rect::from_center_size(Pos2::new(0.5, 0.5), rect.size() / (ts * crop));
        egui::Image::new((tex.id(), rect.size()))
            .uv(uv)
            .corner_radius(9)
            .paint_at(ui, rect);
    } else {
        let color = accent(ui);
        ui.painter()
            .rect_filled(rect, 9, color.gamma_multiply(0.10));
        ui.painter().text(
            rect.center(),
            egui::Align2::CENTER_CENTER,
            title.chars().next().unwrap_or('●'),
            egui::FontId::proportional(15.),
            color,
        );
    }
}

fn welcome(ui: &mut Ui) -> Option<Panel> {
    let mut destination = None;
    let blue = if ui.visuals().dark_mode {
        Color32::from_rgb(30, 52, 70)
    } else {
        Color32::from_rgb(232, 245, 251)
    };
    surface(ui)
        .inner_margin(14)
        .corner_radius(12)
        .fill(blue)
        .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
        .show(ui, |ui| {
            let width = ui.available_width();
            let side_by_side = width >= 610.;
            let image_width = if side_by_side {
                (width * 0.48).min(664.)
            } else {
                width
            };
            let plane = |ui: &mut Ui| {
                let h = image_width / 2.25;
                let size = Vec2::new(image_width, if side_by_side { h } else { h.min(170.) });
                let (r, _) = ui.allocate_exact_size(size, Sense::hover());
                art(ui, r, Scene::News, 9);
            };
            let mut connect = |ui: &mut Ui| {
                ui.label(RichText::new("从喜欢的站点开始").strong().size(21.));
                ui.add_space(3.);
                ui.label("添加订阅链接，导入 OPML，或接续已有阅读账号。");
                ui.add_space(9.);
                ui.horizontal_wrapped(|ui| {
                    if action(ui, "管理订阅源").clicked() {
                        destination = Some(Panel::Subscriptions);
                    }
                    if ui.button("连接 FreshRSS").clicked() {
                        destination = Some(Panel::Settings);
                    }
                });
            };
            if side_by_side {
                ui.horizontal(|ui| {
                    ui.add_space(6.);
                    let text = (ui.available_width() - image_width - ui.spacing().item_spacing.x)
                        .max(180.);
                    ui.allocate_ui_with_layout(
                        Vec2::new(text, 1.),
                        Layout::top_down(Align::Min),
                        |ui| {
                            ui.set_width(text);
                            connect(ui);
                        },
                    );
                    plane(ui);
                });
            } else {
                plane(ui);
                ui.add_space(6.);
                connect(ui);
            }
        });
    destination
}

const DISCOVERY: &str = "GitHub 仓库发现";
const LEGACY_DISCOVERY: &str = "GitHub 项目雷达";

fn display_name(source: &Source) -> &str {
    match source.title.trim() {
        DISCOVERY | LEGACY_DISCOVERY => DISCOVERY,
        _ => &source.title,
    }
}

fn source_matches(source: &Source, term: &str) -> bool {
    source.title.to_lowercase().contains(term)
        || (display_name(source) == DISCOVERY
            && [DISCOVERY, LEGACY_DISCOVERY]
                .iter()
                .any(|title| title.to_lowercase().contains(term)))
}

// The list excerpt is just the first 220 characters of the same body. Only
// publisher-supplied, delimited sections can be folded without guessing.
#[derive(Clone, Copy)]
struct SourceSummary {
    heading: &'static str,
    end: usize,
}

fn heading_text(line: &str) -> &str {
    line.trim().trim_end_matches([':', '：']).trim_end()
}

fn source_summary(body: &Body) -> Option<SourceSummary> {
    let heading = match heading_text(body.lines.first()?) {
        "摘要" | "来源摘要" => "来源摘要",
        title if title.eq_ignore_ascii_case("Summary") => "来源摘要",
        "AI 摘要" | "AI摘要" => "AI 摘要",
        title if title.eq_ignore_ascii_case("AI Summary") => "AI Summary",
        _ => return None,
    };
    let end = body.lines.iter().position(|line| {
        let title = heading_text(line);
        matches!(title, "正文" | "全文" | "中文译文" | "译文" | "原文")
            || ["Article", "Full text", "Original"]
                .iter()
                .any(|label| title.eq_ignore_ascii_case(label))
    })?;
    // Keep illustrations at their original anchors, including lead images.
    (end > 1 && end + 1 < body.lines.len() && !body.pictures.iter().any(|p| p.0 < end))
        .then_some(SourceSummary { heading, end })
}

fn paragraph(text: &str, prefs: &state::Preferences) -> RichText {
    RichText::new(text)
        .size(prefs.font)
        .line_height(Some(prefs.font * prefs.spacing))
}

fn paragraph_gap(prefs: &state::Preferences) -> f32 {
    (prefs.font * 0.42).clamp(6., 13.)
}

impl Reader {
    // A resize while folded invalidates the measured height. Lay out only
    // text geometry in a separate child, without painting hidden paragraphs
    // or adding invisible targets to the selection and accessibility trees.
    fn measure_summary(
        &self,
        ui: &mut Ui,
        prefs: &state::Preferences,
        end: usize,
        start: f32,
    ) -> f32 {
        let mut probe = ui.new_child(
            egui::UiBuilder::new()
                .id_salt("rss.summary.measure")
                .max_rect(ui.available_rect_before_wrap())
                .layout(Layout::top_down(Align::Min)),
        );
        for i in 1..end {
            let text = egui::WidgetText::from(paragraph(&self.body.lines[i], prefs));
            let galley = text.into_galley(
                &probe,
                Some(egui::TextWrapMode::Wrap),
                probe.available_width(),
                egui::TextStyle::Body,
            );
            probe.allocate_space(galley.size());
            probe.add_space(paragraph_gap(prefs));
        }
        (probe.min_rect().bottom() - start).max(0.)
    }

    fn paragraph_ui(
        &self,
        ui: &mut Ui,
        prefs: &state::Preferences,
        index: usize,
        heading: bool,
        speaking_jump: Option<usize>,
        first: &mut Option<usize>,
    ) {
        let mut text = paragraph(&self.body.lines[index], prefs);
        if heading {
            text = text.strong();
        }
        if self.anchor == Some(index) || self.speech.paragraph() == Some(index) {
            text = text.background_color(accent(ui).gamma_multiply(0.2));
        }
        let response = ui.add(egui::Label::new(text).wrap().selectable(true));
        if first.is_none() && ui.is_rect_visible(response.rect) {
            *first = Some(index);
        }
        if self.goto && self.anchor == Some(index) || speaking_jump == Some(index) {
            response.scroll_to_me(Some(Align::Center));
        }
        ui.add_space(paragraph_gap(prefs));
    }

    fn summary_ui(
        &mut self,
        ui: &mut Ui,
        prefs: &state::Preferences,
        summary: SourceSummary,
        document_top: f32,
        speaking_jump: Option<usize>,
        first: &mut Option<usize>,
    ) -> Fold {
        if self.goto && self.anchor.is_some_and(|i| i < summary.end)
            || speaking_jump.is_some_and(|i| i < summary.end)
        {
            self.summary_folded = false;
        }
        let tint = accent(ui);
        let mut fold = Fold::default();
        let background = ui.visuals().window_fill.lerp_to_gamma(tint, 0.08);
        let block = egui::Frame::new()
            .inner_margin(egui::Margin::symmetric(14, 9))
            .corner_radius(8)
            .fill(background)
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                let hint = if self.summary_folded {
                    "展开"
                } else {
                    "收起"
                };
                let mut heading = RichText::new(format!("{}  ·  {hint}", summary.heading))
                    .color(tint)
                    .strong();
                if self.anchor == Some(0) || self.speech.paragraph() == Some(0) {
                    heading = heading.background_color(tint.gamma_multiply(0.2));
                }
                let toggle = ui
                    .add(egui::Button::new(heading).frame(false))
                    .on_hover_text(&self.body.lines[0]);
                if toggle.clicked() {
                    self.summary_folded = !self.summary_folded;
                }
                if self.goto && self.anchor == Some(0) || speaking_jump == Some(0) {
                    toggle.scroll_to_me(Some(Align::Center));
                }
                let start = ui.min_rect().bottom();
                let layout = [ui.available_width(), prefs.font, prefs.spacing];
                if self.summary_folded {
                    let height = self
                        .summary_height
                        .filter(|(key, _)| *key == layout)
                        .map(|(_, height)| height)
                        .unwrap_or_else(|| self.measure_summary(ui, prefs, summary.end, start));
                    self.summary_height = Some((layout, height));
                    fold = Fold {
                        start: (start - document_top).max(0.),
                        height,
                    };
                } else {
                    if ui.is_rect_visible(toggle.rect) {
                        *first = Some(0);
                    }
                    for i in 1..summary.end {
                        self.paragraph_ui(ui, prefs, i, false, speaking_jump, first);
                    }
                    self.summary_height = Some((layout, (ui.min_rect().bottom() - start).max(0.)));
                }
            })
            .response
            .rect;
        let rule = Rect::from_min_size(
            block.min + egui::vec2(0., 6.),
            egui::vec2(3., block.height() - 12.),
        );
        ui.painter().rect_filled(rule, 2, tint);
        ui.add_space(12.);
        fold
    }
}

fn describe(response: egui::Response, label: &str) -> egui::Response {
    response.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Button, response.enabled(), label)
    });
    response.on_hover_text(label)
}

// The preview and the opened article share the same title, measure and byline.
// Only the preview title acts as an open button. The full title is selectable.
fn headline(
    ui: &mut Ui,
    row: &Entry,
    source: Option<&Source>,
    prefs: &state::Preferences,
    preview: bool,
) -> bool {
    let size = prefs.font + if ui.available_width() < 480. { 7. } else { 10. };
    ui.add_space(12.);
    let title = egui::Label::new(
        RichText::new(&row.title)
            .size(size)
            .line_height(Some(size * 1.3))
            .strong(),
    )
    .wrap();
    let open = if preview {
        ui.add(title.sense(Sense::click()))
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .on_hover_text("阅读文章")
            .clicked()
    } else {
        ui.add(title.selectable(true));
        false
    };
    ui.add_space(7.);
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing = egui::vec2(12., 3.);
        ui.add(
            egui::Label::new(
                RichText::new(source.map_or("RSS", display_name))
                    .strong()
                    .size(15.)
                    .color(accent(ui)),
            )
            .wrap(),
        );
        if row.date > 0 {
            ui.label(
                RichText::new(time_label(row.date))
                    .size(14.)
                    .color(rows::muted(ui)),
            );
        }
        if !row.author.is_empty() {
            ui.add(
                egui::Label::new(RichText::new(&row.author).size(14.).color(rows::muted(ui)))
                    .wrap(),
            );
        }
    });
    ui.add_space(19.);
    open
}

fn matching(feeds: &Feeds, q: &str) -> Vec<usize> {
    let filter = feeds.filter;
    let source_names: HashMap<_, _> = feeds.data.sources.iter().map(|s| (&s.id, s)).collect();
    let local = feeds.query.trim().to_lowercase();
    let global = q.trim().to_lowercase();
    feeds
        .data
        .entries
        .iter()
        .enumerate()
        .filter(|(_, e)| {
            if (filter == Filter::Stars && !e.starred) || (filter == Filter::Unread && e.read) {
                return false;
            }
            if !feeds.from.is_empty() && e.source != feeds.from {
                return false;
            }
            let Some(source) = source_names.get(&e.source) else {
                return false;
            };
            if !feeds.group.is_empty() && source.group != feeds.group {
                return false;
            }
            [&local, &global].into_iter().all(|q| {
                q.is_empty()
                    || source_matches(source, q)
                    || [&e.title, &e.author, &e.summary]
                        .iter()
                        .any(|t| t.to_lowercase().contains(q))
            })
        })
        .map(|(i, _)| i)
        .collect()
}

impl Feeds {
    // Apply directory removals and cache eviction to the snapshot even when
    // the stream is hidden. Read/star changes never reorder the snapshot.
    pub(super) fn reconcile_queue(&mut self) {
        let Some(mut reader) = self.reader.take() else {
            return;
        };
        let live: std::collections::HashSet<_> =
            self.data.entries.iter().map(|e| e.key.as_str()).collect();
        if live.contains(reader.id.as_str()) {
            reader.queue.retain(|key| live.contains(key.as_str()));
            self.reader = Some(reader);
            return;
        }
        // Refresh removed the article itself. New arrivals and changed filters
        // can make a numeric row stale. Prefer a surviving neighbor of the
        // open article in its original queue, without opening or marking it.
        let list = matching(self, &self.workspace_query);
        let slots: HashMap<_, _> = list
            .iter()
            .enumerate()
            .map(|(slot, &row)| (self.data.entries[row].key.as_str(), slot))
            .collect();
        let index = reader
            .queue
            .iter()
            .position(|key| key == &reader.id)
            .unwrap_or(0);
        let (before, rest) = reader.queue.split_at(index);
        let next = rest
            .iter()
            .skip(1)
            .chain(before.iter().rev())
            .find_map(|key| slots.get(key.as_str()).copied());
        if let Some(slot) = next.or_else(|| list.len().checked_sub(1).map(|last| index.min(last))) {
            self.view
                .cursor
                .select(&self.data.entries[list[slot]].key, slot, true);
        } else {
            self.view.reset_cursor();
        }
    }

    pub(super) fn leave_article(&mut self) {
        if let Some(reader) = self.reader.take() {
            let index = reader
                .queue
                .iter()
                .position(|k| *k == reader.id)
                .unwrap_or(0);
            self.view.cursor.select(&reader.id, index, true);
            if let Some(row) = self.data.row_mut(&reader.id) {
                row.progress = reader.fraction;
                self.dirty = true;
            }
        }
    }
    pub(super) fn open_article(
        &mut self,
        ctx: &egui::Context,
        store: &mut Store,
        key: &str,
        queue: Vec<String>,
    ) {
        let Some(index) = self.data.entries.iter().position(|row| row.key == key) else {
            self.message = "该文章已移出当前账号".into();
            return;
        };
        let Some(cache) = self.cache.clone() else {
            return;
        };
        self.leave_article();
        let e = &self.data.entries[index];
        self.reader = Some(Reader::open(
            ctx,
            e,
            queue,
            &cache,
            self.data.prefs.supplement,
        ));
        if self.data.prefs.mark && !e.read {
            self.mark(store, key, Flag::Read, true);
        }
        self.data.last = key.to_owned();
        self.dirty = true;
    }

    pub(super) fn article_tick(&mut self, ctx: &egui::Context, store: &Store) {
        let Some(r) = self.reader.as_mut() else {
            return;
        };
        let Some(row) = self.data.row_mut(&r.id) else {
            return;
        };
        if let Some(result) = r.task.as_ref().and_then(Job::poll) {
            r.task = None;
            match result {
                Ok(done) => {
                    if let Some(hash) = done.key {
                        row.full = hash;
                        self.dirty = true;
                    }
                    r.speech.stop();
                    if r.summary_folded {
                        r.seek = Some(r.fraction);
                    }
                    r.body = done.body;
                    r.summary_folded = false;
                    r.summary_height = None;
                    r.full = done.full;
                    r.status.clear();
                    r.anchor = None;
                    if !r.full
                        && r.supplement
                        && (r.body.truncated || r.body.chars() < 700)
                        && !row.link.is_empty()
                        && !store.is_preview()
                    {
                        if let Some(cache) = self.cache.as_ref() {
                            r.fetch(ctx, row, cache);
                        }
                    }
                }
                Err(message) => {
                    r.status = if r.body.lines.is_empty() {
                        "离线正文暂不可用，请刷新订阅或查看原文".into()
                    } else {
                        message
                    };
                    if r.body.lines.is_empty()
                        && r.supplement
                        && !row.link.is_empty()
                        && !store.is_preview()
                    {
                        if let Some(cache) = self.cache.as_ref() {
                            r.fetch(ctx, row, cache);
                        }
                    }
                }
            }
        }
        let now = now_ms();
        if now - r.saved >= 1250 && (row.progress - r.fraction).abs() > 0.003 {
            row.progress = r.fraction;
            self.dirty = true;
            r.saved = now;
        }
    }

    pub(super) fn reader_back(&mut self) {
        if let Some(reader) = self.reader.as_mut() {
            if reader.back() {
                return;
            }
            if self.hide_queue && self.view.split {
                self.hide_queue = false;
                reader.reveal_current = true;
                return;
            }
        }
        self.leave_article();
    }

    pub(super) fn reset_stream(&mut self) {
        self.leave_article();
        self.view.reset_cursor();
        self.shown = 40;
    }

    pub(super) fn filtered(&self) -> bool {
        self.filter != Filter::All
            || !self.from.is_empty()
            || !self.group.is_empty()
            || !self.query.is_empty()
            || !self.nav_query.is_empty()
    }

    pub(super) fn clear_filters(&mut self) {
        self.reset_stream();
        self.filter = Filter::All;
        self.from.clear();
        self.group.clear();
        self.query.clear();
        self.nav_query.clear();
    }

    // Source selection is a view operation. Keep the progress and cancel
    // in-flight article work before rebuilding a different reading queue.
    fn select_scope(&mut self, group: &str, source: &str) {
        if self.group != group || self.from != source {
            self.reset_stream();
            self.group = group.to_owned();
            self.from = source.to_owned();
        }
    }

    fn article_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>, shortcut: Shortcut) {
        let Some(r) = self.reader.as_mut() else {
            return;
        };
        let Some(row) = self.data.entries.iter().find(|e| e.key == r.id) else {
            self.reader = None;
            return;
        };
        let Some(cache) = self.cache.as_ref() else {
            return;
        };
        let source = self.data.sources.iter().find(|s| s.id == row.source);
        let mut close = false;
        let mut jump = if let Shortcut::Jump(step) = shortcut {
            r.next(step)
        } else {
            None
        };
        let position = r
            .queue
            .iter()
            .position(|key| *key == r.id)
            .map_or(0, |i| i + 1);
        let counter = format!("{} / {}", position, r.queue.len());
        let mut mark = None;
        let mut request_body = false;
        let mut request_full = false;
        let prefs = &mut self.data.prefs;
        let preview = cx.store.is_preview();
        ui.horizontal_wrapped(|ui| {
            toolbar::flat(ui);
            close = ui.button("‹  返回").on_hover_text("返回文章列表").clicked();
            let toggle = if self.hide_queue {
                "显示列表"
            } else {
                "专注"
            };
            if self.view.split
                && ui
                    .selectable_label(self.hide_queue, toggle)
                    .on_hover_text("收起或恢复阅读列表")
                    .clicked()
            {
                self.hide_queue = !self.hide_queue;
                r.reveal_current = !self.hide_queue;
            }
            if r.task.is_none() {
                r.speech.toolbar(ui, &r.body.lines, r.visible_line, preview);
            }
            if ui.available_size_before_wrap().x < 178. + counter.len() as f32 * 7. {
                ui.end_row();
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                let more = ui.menu_button("•••", |ui| {
                    if ui
                        .button(if row.read {
                            "标为未读"
                        } else {
                            "标为已读"
                        })
                        .clicked()
                    {
                        mark = Some(Flag::Read);
                        ui.close_menu();
                    }
                    if ui.button("查找正文").clicked() {
                        r.find = Some(String::new());
                        r.anchor = None;
                        r.focus_find = true;
                        ui.close_menu();
                    }
                    if let Some(url) = runtime::article(&row.link).filter(|_| !preview) {
                        if ui.button("在浏览器中打开原文").clicked() {
                            ui.ctx().open_url(egui::OpenUrl::new_tab(url.to_string()));
                            ui.close_menu();
                        }
                        if ui.button("复制文章链接").clicked() {
                            ui.ctx().copy_text(url.to_string());
                            ui.close_menu();
                        }
                        ui.separator();
                        if r.full {
                            if ui.button("显示订阅内容").clicked() {
                                request_body = true;
                                ui.close_menu();
                            }
                        } else if !row.full.is_empty() && ui.button("显示已保存全文").clicked()
                        {
                            r.load(ui.ctx(), row, cache, true);
                            ui.close_menu();
                        }
                        if ui.button("从原站更新正文").clicked() {
                            request_full = true;
                            ui.close_menu();
                        }
                    }
                });
                describe(more.response, "更多文章操作");
                let type_menu = ui.menu_button("Aa", |ui| {
                    self.dirty |= type_controls(ui, prefs);
                });
                describe(type_menu.response, "字号、行距与正文宽度");
                let hint = if row.starred {
                    "移除星标"
                } else {
                    "添加星标"
                };
                if toolbar::icon(ui, Icon::Star(row.starred), hint, true).clicked() {
                    mark = Some(Flag::Star);
                }
                if toolbar::icon(ui, Icon::Next, "下一篇  ·  Alt + ↓", r.next(1).is_some())
                    .clicked()
                {
                    jump = r.next(1);
                }
                ui.label(RichText::new(&counter).size(13.5).strong())
                    .on_hover_text("当前篇目 / 队列总数");
                if toolbar::icon(
                    ui,
                    Icon::Previous,
                    "上一篇  ·  Alt + ↑",
                    r.next(-1).is_some(),
                )
                .clicked()
                {
                    jump = r.next(-1);
                }
            });
        });
        r.progress_line(ui);
        r.speech.feedback(ui);
        if request_full {
            r.speech.stop();
            r.fetch(ui.ctx(), row, cache);
        }
        if request_body {
            r.speech.stop();
            r.load(ui.ctx(), row, cache, false);
        }
        if shortcut == Shortcut::Find {
            r.find.get_or_insert_with(String::new);
            r.focus_find = true;
        }
        r.search(ui);
        if !r.status.is_empty() {
            ui.weak(&r.status);
        }
        let pics = if prefs.images && !preview {
            Some(cache)
        } else {
            None
        };
        if r.body.lines.is_empty() && r.body.pictures.is_empty() && r.task.is_some() {
            ui.spinner();
            let key = row.key.clone();
            let change = mark.map(|flag| (flag, !row.value(flag)));
            let queue = jump.as_ref().map(|_| r.queue.clone());
            if let Some((flag, value)) = change {
                self.mark(cx.store, &key, flag, value);
            }
            if close {
                self.leave_article();
            } else if let Some((id, q)) = jump.zip(queue) {
                self.open_article(ui.ctx(), cx.store, &id, q);
            }
            return;
        }
        let mut first = None;
        let speaking_jump = r.speech.jump();
        let (column, width) = column_widths(prefs, ui.available_width());
        // Reflow changes the document height. Keep the existing reading fraction
        // through the layout pass, without overriding a search or speech jump.
        let layout = [width, prefs.font, prefs.spacing];
        if r.layout.replace(layout).is_some_and(|old| old != layout)
            && !r.goto
            && speaking_jump.is_none()
            && r.seek.is_none()
        {
            r.seek = Some(r.fraction);
        }
        let summary = source_summary(&r.body);
        let mut fold = Fold::default();
        let content = surface(ui)
            .fill(ui.visuals().window_fill)
            .show(ui, |ui| {
                let mut scroll = crate::scroll::vertical()
                    .auto_shrink([false, false])
                    .id_salt(("article", &r.id));
                if let Some(seek) = r.seek {
                    scroll = scroll.vertical_scroll_offset(r.fold.visible(seek * r.extent));
                }
                let page = ui.available_height().max(1.) * 0.86;
                scroll.show(ui, |ui| {
                    if let Shortcut::Turn(direction) = shortcut {
                        if !r.goto && speaking_jump.is_none() {
                            ui.scroll_with_delta(egui::vec2(0., -page * f32::from(direction)));
                        }
                    }
                    let document_top = ui.max_rect().top();
                    ui.set_width(column);
                    ui.vertical_centered(|ui| {
                        ui.set_width(width);
                        ui.with_layout(Layout::top_down(Align::Min), |ui| {
                            headline(ui, row, source, prefs, false);
                            if let Some(section) = summary {
                                fold = r.summary_ui(
                                    ui,
                                    prefs,
                                    section,
                                    document_top,
                                    speaking_jump,
                                    &mut first,
                                );
                            }
                            let mut figures = r.body.pictures.iter().peekable();
                            // Retain source indices for image anchors, search and speech.
                            let start = summary.map_or(0, |s| s.end);
                            for line_number in start..=r.body.lines.len() {
                                while figures.peek().is_some_and(|p| p.0 == line_number) {
                                    let Some((_, url, alt)) = figures.next() else {
                                        break;
                                    };
                                    if let Some(cache) = pics {
                                        let w = ui.available_width().max(1.);
                                        let former = r
                                            .shapes
                                            .get(url)
                                            .copied()
                                            .unwrap_or(Vec2::new(w, 174.));
                                        let size = former * (w / former.x.max(1.)).min(1.);
                                        let rect =
                                            Rect::from_min_size(ui.next_widget_position(), size);
                                        let nearby = ui.clip_rect().expand(100.).intersects(rect);
                                        let texture = if nearby {
                                            media(url, None).and_then(|link| {
                                                self.pictures.load(
                                                    ui.ctx(),
                                                    &digest(url.as_bytes()),
                                                    true,
                                                    Picture::Online(link, cache.child("media")),
                                                )
                                            })
                                        } else {
                                            None
                                        };
                                        if let Some(image) = texture {
                                            let pixels = image.size_vec2();
                                            r.shapes.insert(url.clone(), pixels);
                                            let dims = pixels * (w / pixels.x.max(1.)).min(1.);
                                            if ui
                                                .add(
                                                    egui::Image::new((image.id(), dims))
                                                        .corner_radius(8)
                                                        .sense(Sense::click()),
                                                )
                                                .on_hover_text("查看大图")
                                                .clicked()
                                            {
                                                r.focus = Some(url.clone());
                                            }
                                        } else {
                                            let (rect, _) =
                                                ui.allocate_exact_size(size, Sense::hover());
                                            if nearby {
                                                ui.painter().rect_filled(
                                                    rect,
                                                    8,
                                                    ui.visuals().faint_bg_color,
                                                );
                                            }
                                        }
                                        if !alt.is_empty() {
                                            ui.weak(alt);
                                        }
                                        ui.add_space(6.);
                                    }
                                }
                                if line_number < r.body.lines.len() {
                                    r.paragraph_ui(
                                        ui,
                                        prefs,
                                        line_number,
                                        summary.is_some() && line_number == start,
                                        speaking_jump,
                                        &mut first,
                                    );
                                }
                            }
                            if r.body.truncated {
                                ui.weak("文章较长，在更多菜单中可查看原文。");
                            }
                            if r.body.lines.is_empty() && r.body.pictures.is_empty() {
                                ui.add(
                                    egui::Label::new(paragraph(&row.summary, prefs))
                                        .wrap()
                                        .selectable(true),
                                );
                            }
                            ui.add_space(18.);
                            if let Some(next) = r
                                .next(1)
                                .filter(|id| self.data.entries.iter().any(|e| &e.key == id))
                            {
                                if ui.link("下一篇  →").clicked() {
                                    jump = Some(next);
                                }
                            }
                            ui.add_space(30.);
                        });
                    });
                })
            })
            .inner;
        if let Some(i) = first {
            r.visible_line = i;
        }
        let extent = (content.content_size.y + fold.height - content.inner_rect.height()).max(0.);
        let needs_reflow = r.seek.is_some_and(|seek| {
            (r.fold.visible(seek * r.extent) - fold.visible(seek * extent)).abs() > 1.
        });
        if needs_reflow && !r.goto && speaking_jump.is_none() {
            ui.ctx().request_repaint();
        } else {
            r.seek = None;
            r.fraction = if extent > 0. {
                (fold.expanded(content.state.offset.y) / extent).clamp(0., 1.)
            } else {
                0.
            };
        }
        r.extent = extent;
        r.fold = fold;
        r.goto = false;
        if let Some(url) = r.focus.as_ref().and_then(|u| media(u, None)) {
            let mut open = true;
            egui::Window::new("查看插图")
                .collapsible(false)
                .open(&mut open)
                .show(ui.ctx(), |ui| {
                    if let Some(tex) = self.pictures.load(
                        ui.ctx(),
                        &digest(url.as_str().as_bytes()),
                        true,
                        Picture::Online(url, cache.child("media")),
                    ) {
                        crate::scroll::both()
                            .max_height(ui.ctx().screen_rect().height() * 0.76)
                            .show(ui, |ui| {
                                ui.image((tex.id(), tex.size_vec2()));
                            });
                    } else {
                        ui.spinner();
                    }
                });
            if !open {
                r.focus = None;
            }
        }
        let key = row.key.clone();
        let change = mark.map(|flag| (flag, !row.value(flag)));
        let queue = jump.as_ref().map(|_| r.queue.clone());
        if let Some((flag, value)) = change {
            self.mark(cx.store, &key, flag, value);
        }
        if close {
            self.leave_article();
        } else if let Some((id, q)) = jump.zip(queue) {
            self.open_article(ui.ctx(), cx.store, &id, q);
        }
    }
}

#[cfg(test)]
mod width_tests {
    use super::*;

    #[test]
    fn folded_progress_uses_the_expanded_document_and_reflows_in_both_directions() {
        let folded = Fold {
            start: 120.,
            height: 600.,
        };
        let visible_extent = 1000.;
        let extent = visible_extent + folded.height;
        assert_eq!(folded.expanded(0.), 0.);
        assert_eq!(folded.expanded(72.), 72.);
        let progress = folded.expanded(400.) / extent;
        assert_eq!(progress, 0.625);
        // Reopening expands the summary, while narrowing the window leaves it folded.
        assert_eq!(Fold::default().visible(progress * extent), 1000.);
        let narrow = Fold {
            start: 180.,
            height: 900.,
        };
        let y = narrow.visible(progress * 2400.);
        assert_eq!(y, 600.);
        assert_eq!(narrow.expanded(y) / 2400., progress);
        assert_eq!(folded.visible(narrow.expanded(y) / 2400. * extent), 400.);
        assert_eq!(folded.expanded(visible_extent) / extent, 1.);
    }

    #[test]
    fn refresh_prunes_a_hidden_queue_and_a_stale_jump_keeps_the_reader() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut feeds = Feeds::default();
        feeds.initialize(&mut store).unwrap();
        let scope = &feeds.accounts.current;
        let keep = Source::local(scope, "https://example.org/keep", "Kept", "");
        let removed = Source::local(scope, "https://example.org/remove", "Removed", "");
        let body = Body::default()
            .cache(feeds.cache.as_ref().unwrap(), &Cancel::default())
            .unwrap();
        let mut queue = Vec::new();
        for (id, source) in [("a", &keep), ("b", &removed), ("c", &keep)] {
            let key = state::article_key(scope, id);
            feeds.data.entries.push(Entry {
                key: key.clone(),
                id: id.into(),
                source: source.id.clone(),
                body: body.clone(),
                ..Default::default()
            });
            queue.push(key);
        }
        feeds.data.sources = vec![keep.clone(), removed];
        feeds.open_article(&ctx, &mut store, &queue[0], queue.clone());
        feeds.hide_queue = true;
        let batch = direct::Batch {
            directory: vec![keep],
            rows: Vec::new(),
            cursor: String::new(),
        };
        feeds
            .receive(Update::Remote(batch, false), &mut store)
            .unwrap();
        let reader = feeds.reader.as_ref().unwrap();
        assert_eq!(reader.queue.len(), 2);
        assert_eq!(reader.next(1).as_ref(), Some(&queue[2]));
        feeds.open_article(&ctx, &mut store, &queue[1], queue.clone());
        assert_eq!(feeds.reader.as_ref().unwrap().id, queue[0]);
        assert_eq!(feeds.data.last, queue[0]);
    }

    #[test]
    fn refresh_of_the_open_article_previews_a_surviving_queue_neighbor() {
        for (hide_next, expected) in [(false, "c"), (true, "a")] {
            let ctx = egui::Context::default();
            let mut store = Store::memory();
            let mut feeds = Feeds::unread_fixture(&mut store);
            let scope = feeds.accounts.current.clone();
            let keep = feeds.data.sources[0].clone();
            let removed = Source::local(&scope, "https://example.org/b", "Removed", "");
            feeds.data.entries[1].source = removed.id.clone();
            feeds.data.sources.push(removed);
            feeds.data.prefs.mark = false;
            let queue: Vec<_> = feeds.data.entries.iter().map(|e| e.key.clone()).collect();
            feeds.view.cursor.select(&queue[0], 0, true);
            feeds.view.cursor.reveal = false;
            feeds.open_article(&ctx, &mut store, &queue[1], queue.clone());
            feeds.hide_queue = true;
            feeds.data.entries[2].read = hide_next;
            let rows = ["new-1", "new-2"]
                .into_iter()
                .map(|id| Entry {
                    source: keep.id.clone(),
                    key: state::article_key(&scope, id),
                    id: id.into(),
                    date: 100,
                    ..Default::default()
                })
                .collect();
            let batch = direct::Batch {
                directory: vec![keep],
                rows,
                cursor: String::new(),
            };
            feeds
                .receive(Update::Remote(batch, false), &mut store)
                .unwrap();
            let list = matching(&feeds, "");
            let slot = feeds.view.cursor.position(&feeds.data, &list).unwrap();
            assert_eq!(feeds.data.entries[list[slot]].id, expected);
            assert!(feeds.view.cursor.reveal);
            assert!(feeds.reader.is_none());
            assert!(feeds.data.last.is_empty());
            assert!(store.pending().is_empty());
        }
    }

    #[test]
    fn queue_follows_the_open_snapshot_only_when_there_is_room() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut cx = Context {
            store: &mut store,
            query: "",
            navigate: None,
            notice: None,
        };
        let mut feeds = Feeds::default();
        feeds.tick(&ctx, &mut cx);
        let account = &feeds.accounts.current;
        let source = Source::local(account, "https://example.org/rss", "Example", "");
        let body = Body::default()
            .cache(feeds.cache.as_ref().unwrap(), &Cancel::default())
            .unwrap();
        let mut queue = vec![];
        for title in ["First", "QueueSibling"] {
            let key = state::article_key(account, title);
            feeds.data.entries.push(Entry {
                key: key.clone(),
                id: title.into(),
                title: title.into(),
                source: source.id.clone(),
                body: body.clone(),
                ..Default::default()
            });
            queue.push(key);
        }
        feeds.data.sources.push(source);
        feeds.filter = Filter::Unread;
        feeds.data.prefs.mark = true;
        let preview = ctx.run(
            egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, Vec2::new(1280., 720.))),
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| feeds.ui(ui, &mut cx));
            },
        );
        assert!(preview
            .shapes
            .iter()
            .any(|s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text() == "开始阅读"),));
        assert!(feeds.reader.is_none());
        assert!(feeds.data.last.is_empty());
        assert_eq!(feeds.data.unread(), 2);
        assert!(cx.store.pending().is_empty());
        let first = queue[0].clone();
        feeds.open_article(&ctx, cx.store, &first, queue);
        assert_eq!(matching(&feeds, ""), [1]);
        for (width, hidden, visible) in [
            (1280., false, true),
            (820., false, true),
            (620., false, false),
            (1280., true, false),
            (1280., false, true),
        ] {
            feeds.hide_queue = hidden;
            let out = ctx.run(
                egui::RawInput {
                    screen_rect: Some(Rect::from_min_size(Pos2::ZERO, Vec2::new(width, 720.))),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| feeds.ui(ui, &mut cx));
                },
            );
            let sibling = out.shapes.iter().any(
                |s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text() == "QueueSibling"),
            );
            assert_eq!(sibling, visible, "width={width} hidden={hidden}");
            let tree = out
                .shapes
                .iter()
                .any(|s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text() == "全部来源"));
            assert_eq!(tree, width == 1280. && !hidden);
            let reader = feeds.reader.as_ref().unwrap();
            assert_eq!(reader.id, first);
            assert_eq!(reader.queue.len(), 2);
        }
        assert!(feeds.back());
        assert!(feeds.reader.is_none());
        assert_eq!(matching(&feeds, ""), [1]);
        assert_eq!(feeds.data.last, first);
    }

    #[test]
    fn only_fold_explicit_source_sections_with_a_body_boundary() {
        let body = |lines: &[&str]| Body {
            lines: lines.iter().map(|v| v.to_string()).collect(),
            ..Default::default()
        };
        let summary_end = |body: &Body| source_summary(body).map(|section| section.end);
        for (heading, label) in [
            ("摘要：", "来源摘要"),
            ("AI摘要:", "AI 摘要"),
            ("AI SUMMARY:", "AI Summary"),
        ] {
            let section = source_summary(&body(&[heading, "概述", "译文：", "内容"])).unwrap();
            assert_eq!(section.heading, label);
            assert_eq!(section.end, 2);
        }
        for boundary in ["Article", "FULL TEXT:", "original", "全文："] {
            let section = source_summary(&body(&["SuMmArY:", "Brief", boundary, "Text"])).unwrap();
            assert_eq!((section.heading, section.end), ("来源摘要", 2));
        }
        assert_eq!(
            summary_end(&body(&["摘要", "概述", "正文", "内容"])),
            Some(2)
        );
        assert_eq!(
            summary_end(&body(&[
                "AI 摘要",
                "段一",
                "段二",
                "中文译文",
                "译文",
                "原文",
                "Text"
            ])),
            Some(3)
        );
        for lines in [
            vec!["摘要", "内容"],
            vec!["摘要", "正文", "内容"],
            vec!["摘要", "概述", "正文"],
            vec!["摘要：普通段落", "说明", "正文", "内容"],
        ] {
            assert_eq!(summary_end(&body(&lines)), None);
        }
        let mut illustrated = body(&["摘要", "概述", "正文", "内容"]);
        illustrated
            .pictures
            .push((1, "https://example.org/photo.png".into(), "图".into()));
        assert_eq!(summary_end(&illustrated), None);
    }

    #[test]
    fn existing_width_survives_window_changes_and_fit_toggle() {
        let mut prefs: state::Preferences = serde_json::from_str(r#"{"width":740}"#).unwrap();
        assert_eq!(article_width(&prefs, 2240.), 740.);
        prefs.width = 1580.;
        assert_eq!(article_width(&prefs, 2240.), 1580.);
        assert_eq!(article_width(&prefs, 310.), 310.);
        prefs.fit_width = true;
        let saved = serde_json::to_vec(&prefs).unwrap();
        let mut restored: state::Preferences = serde_json::from_slice(&saved).unwrap();
        assert_eq!(article_width(&restored, 3340.), 3340.);
        restored.fit_width = false;
        assert_eq!(article_width(&restored, 2240.), 1580.);
    }
}
