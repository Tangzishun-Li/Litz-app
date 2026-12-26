//! Image reading uses the real page index for bookmarks, resume and focus changes.
use super::*;
use egui::{Rect, Sense, Ui};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(in crate::pages::books) struct Options {
    mode: u8,
    pub(super) rtl: bool,
    cover: bool,
    zoom: u16,
    tap: bool,
}
impl Default for Options {
    fn default() -> Self {
        Self {
            mode: 0,
            rtl: false,
            cover: true,
            zoom: 100,
            tap: true,
        }
    }
}
impl Options {
    pub(in crate::pages::books) fn plain(&self) -> bool {
        *self == Self::default()
    }
    fn stride(self, width: f32, height: f32) -> usize {
        let pair = match self.mode {
            0 => width >= 820. && width > height * 1.17,
            2 => width >= 600.,
            _ => false,
        };
        if pair {
            2
        } else {
            1
        }
    }
    fn span(self, stride: usize, at: usize, total: usize) -> usize {
        let count = if self.cover && at == 0 { 1 } else { stride };
        count.min(total.saturating_sub(at))
    }
    fn neighbor(self, stride: usize, at: usize, total: usize, dir: i32) -> Option<usize> {
        if dir > 0 {
            let next = at + self.span(stride, at, total);
            (next < total).then_some(next)
        } else if at > 0 {
            // Preserve the opening cover as its own spread. A manually opened even
            // page goes back to page two before reaching the cover.
            let start = usize::from(self.cover);
            Some(if at <= start {
                0
            } else {
                at.saturating_sub(stride).max(start)
            })
        } else {
            None
        }
    }
}
pub(super) fn applies(b: &Book) -> bool {
    matches!(b.kind.as_str(), "CBZ" | "PDF")
}
#[derive(Default)]
pub(super) struct Viewer {
    pub(super) enabled: bool,
    pub(super) ready: bool,
    options: Options,
    stride: usize,
    input: flow::Flow,
}

const MODES: [&str; 4] = ["自动单双页", "适应整页", "双页", "适应宽度"];
pub(super) fn toolbar(ui: &mut Ui, book: &mut Book, changes: &mut Changes) {
    let p = &mut book.illustrated;
    let before = *p;
    if ui.available_size_before_wrap().x < 128. {
        ui.end_row();
    }
    egui::ComboBox::from_id_salt("illustrated-view")
        .width(116.)
        .selected_text(MODES.get(p.mode as usize).copied().unwrap_or(MODES[0]))
        .show_ui(ui, |ui| {
            for (i, mode) in MODES.iter().enumerate() {
                ui.selectable_value(&mut p.mode, i as u8, *mode);
            }
        });
    if ui.available_size_before_wrap().x < 145. {
        ui.end_row();
    }
    if ui.button("−").on_hover_text("缩小").clicked() {
        p.zoom = p.zoom.saturating_sub(10);
    }
    p.zoom = p.zoom.clamp(60, 300);
    if ui
        .button(format!("{}%", p.zoom))
        .on_hover_text("重置缩放")
        .clicked()
    {
        p.zoom = 100;
    }
    if ui.button("＋").on_hover_text("放大").clicked() {
        p.zoom = (p.zoom + 10).min(300);
    }
    changes.dirty |= before != *p;
}
pub(super) fn panel(ui: &mut Ui, book: &mut Book, prefs: &mut Preferences, changes: &mut Changes) {
    let p = &mut book.illustrated;
    let before = *p;
    crate::scroll::vertical()
        .id_salt("illustrated-prefs")
        .show(ui, |ui| {
            ui.strong("本书显示");
            ui.horizontal_wrapped(|ui| {
                for (i, name) in MODES.iter().enumerate() {
                    ui.selectable_value(&mut p.mode, i as u8, *name);
                }
            });
            ui.add(
                egui::Slider::new(&mut p.zoom, 60..=300)
                    .suffix("%")
                    .text("缩放"),
            );
            ui.checkbox(&mut p.cover, "双页时单独显示封面");
            ui.checkbox(&mut p.rtl, "从右往左读");
            ui.checkbox(&mut p.tap, "点按画面两侧翻页");
            ui.weak("窄窗自动显示单页。放大后可拖动画面。右向左阅读会交换左右方向键和点按区域。");
            if ui.button("恢复本书看图设置").clicked() {
                *p = Options::default();
            }
            ui.separator();
            ui.strong("阅读快捷操作");
            ui.checkbox(&mut prefs.keys, "方向键与翻页器");
            ui.checkbox(&mut prefs.wheel, "整页时滚轮翻页");
            ui.add(
                egui::Slider::new(&mut prefs.auto_turn, 0..=120)
                    .suffix(" 秒")
                    .text("自动翻页"),
            );
            ui.weak("0 秒关闭自动翻页。图片加载期间暂停计时。");
        });
    changes.dirty |= before != *p;
}

fn fit(size: Vec2, area: Vec2, p: Options) -> Vec2 {
    let sx = (area.x / size.x.max(1.)).max(0.01);
    let sy = (area.y / size.y.max(1.)).max(0.01);
    size * (if p.mode == 3 { sx } else { sx.min(sy) }) * (p.zoom.clamp(60, 300) as f32 / 100.)
}

impl Session {
    pub(super) fn flip_images(&mut self, dir: i32) -> bool {
        let v = &self.images;
        let Some(index) =
            v.options
                .neighbor(v.stride.max(1), self.page, self.doc.chapters.len(), dir)
        else {
            return false;
        };
        self.show_page(index, if dir < 0 { 1. } else { 0. });
        self.images.ready = false;
        true
    }
    pub(super) fn image_footer(
        &mut self,
        ui: &mut Ui,
        book: &Book,
        shown: &Position,
        toggle: &mut bool,
    ) {
        let n = self.doc.chapters.len();
        let count = book
            .illustrated
            .span(self.images.stride.max(1), self.page, n);
        let mut shift = 0;
        if ui
            .add_enabled(self.page > 0, egui::Button::new("上一页"))
            .clicked()
        {
            shift = -1;
        }
        let at = if count > 1 {
            format!("{}–{}", self.page + 1, self.page + count)
        } else {
            (self.page + 1).to_string()
        };
        let percent = if book.position.finished {
            100
        } else {
            shown.percent
        };
        ui.colored_label(accent(ui), format!("第 {at} / {n} 页   ·   {percent}%"));
        if self.page + count < n {
            if ui.button("下一页").clicked() {
                shift = 1;
            }
        } else if ui
            .button(if book.position.finished {
                "重读"
            } else {
                "标记读完"
            })
            .clicked()
        {
            *toggle = true;
        }
        if !self.focus && n > 1 {
            if ui.available_size_before_wrap().x < 165. {
                ui.end_row();
            }
            ui.add(
                egui::DragValue::new(&mut self.jump_chapter)
                    .range(1..=n)
                    .suffix(" 页"),
            );
            if ui.button("前往").clicked() {
                self.show_page(self.jump_chapter - 1, 0.);
            }
        }
        if shift != 0 {
            self.flip_images(shift);
        }
    }

    pub(super) fn draw_images(
        &mut self,
        ui: &mut Ui,
        book: &Book,
        prefs: &Preferences,
        pictures: &mut Pictures,
        height: f32,
        fill: Color32,
    ) {
        let viewport = Vec2::new(
            (ui.available_width() - 16.).max(60.),
            (height - 16.).max(60.),
        );
        let opt = book.illustrated;
        let step = opt.stride(viewport.x, viewport.y);
        let count = opt.span(step, self.page, self.doc.chapters.len());
        let gap = if count > 1 { 6. } else { 0. };
        let slot = Vec2::new((viewport.x - gap) / count.max(1) as f32, viewport.y);
        let mut pages = vec![];
        let mut missing = None;
        self.images.options = opt;
        self.images.stride = step;
        if self.doc.pdf.is_some() || self.doc.archive.is_some() {
            for i in self.page..self.page + count {
                let Some((_, member, _)) = self.doc.chapters[i].pictures.first() else {
                    continue;
                };
                let key = format!("{}:{member}", self.id);
                let source = if let Some(pdf) = self.doc.pdf.as_ref() {
                    Picture::Pdf(pdf.clone(), i)
                } else if let Some(archive) = self.doc.archive.as_ref() {
                    Picture::Archive(archive.clone(), member.clone())
                } else {
                    continue;
                };
                let tex = pictures.load(ui.ctx(), &key, true, source);
                if let Some(tex) = tex {
                    let size = fit(tex.size_vec2(), slot, opt);
                    pages.push((tex, size));
                } else if pictures.unreadable(&key) {
                    missing = Some((i, key));
                }
            }
        }
        self.images.ready = pages.len() == count && count > 0;
        if !self.images.ready {
            ui.allocate_ui_with_layout(
                viewport,
                egui::Layout::centered_and_justified(egui::Direction::LeftToRight),
                |ui| {
                    if let Some((i, key)) = missing {
                        if ui
                            .button(format!("第 {} 页无法显示，点此重试", i + 1))
                            .clicked()
                        {
                            pictures.retry(&key);
                        }
                    } else if self.doc.archive.is_none() && self.doc.pdf.is_none() {
                        ui.weak("请重新打开原书。");
                    } else {
                        ui.spinner();
                    }
                },
            );
            return;
        }
        if opt.rtl {
            pages.reverse();
        }
        let width = pages.iter().map(|(_, s)| s.x).sum::<f32>() + gap;
        let high = pages.iter().map(|(_, s)| s.y).fold(0., f32::max);
        let canvas = Vec2::new(width.max(viewport.x), high.max(viewport.y));
        let overflow = (high - viewport.y).max(0.);
        let mut shift = 0;
        let scroll = egui::Frame::default()
            .fill(fill)
            .corner_radius(12)
            .inner_margin(8)
            .show(ui, |ui| {
                ui.set_width(viewport.x);
                let mut area = crate::scroll::both()
                    .id_salt(("image-pages", &book.id, self.page))
                    .auto_shrink([false, false])
                    .max_width(viewport.x)
                    .max_height(viewport.y)
                    .drag_to_scroll(width > viewport.x + 1. || overflow > 1.);
                if let Some(at) = self.pending {
                    area = area.vertical_scroll_offset(at * overflow);
                    if opt.rtl {
                        area = area.horizontal_scroll_offset((width - viewport.x).max(0.));
                    }
                } else if (overflow - self.extent).abs() > 1. {
                    area = area.vertical_scroll_offset(self.fraction * overflow);
                }
                area.show(ui, |ui| {
                    if self.delta != 0. {
                        ui.scroll_with_delta(Vec2::new(0., -self.delta));
                    }
                    let (rect, hit) = ui.allocate_exact_size(
                        canvas,
                        if opt.tap {
                            Sense::click()
                        } else {
                            Sense::hover()
                        },
                    );
                    let mut x = rect.left() + (canvas.x - width) * 0.5;
                    for (tex, size) in &pages {
                        let r = Rect::from_min_size(
                            egui::pos2(x, rect.center().y - size.y * 0.5),
                            *size,
                        );
                        ui.painter().image(
                            tex.id(),
                            r,
                            Rect::from_min_max(egui::Pos2::ZERO, egui::pos2(1., 1.)),
                            Color32::WHITE,
                        );
                        x += size.x + gap;
                    }
                    let clip = rect.intersect(ui.clip_rect());
                    if opt.tap && hit.clicked() {
                        if let Some(at) = hit.interact_pointer_pos() {
                            let ratio = (at.x - clip.left()) / clip.width().max(1.);
                            if !(0.24..=0.76).contains(&ratio) {
                                shift = if (ratio < 0.5) ^ opt.rtl { -1 } else { 1 };
                            }
                        }
                    }
                    if overflow < 1. && width <= viewport.x + 1. && shift == 0 {
                        shift = self.images.input.wheel(ui, clip, prefs.wheel);
                    }
                })
            })
            .inner;
        self.pending = None;
        self.delta = 0.;
        self.extent = (scroll.content_size.y - scroll.inner_rect.height()).max(0.);
        self.fraction = if self.extent <= 1. {
            0.
        } else {
            (scroll.state.offset.y / self.extent).clamp(0., 1.)
        };
        if shift != 0 {
            self.deferred_turn = shift;
            ui.ctx().request_repaint();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn spreads_keep_the_cover_and_every_page_and_return_to_the_same_place() {
        for cover in [true, false] {
            let options = Options {
                cover,
                ..Options::default()
            };
            for total in 1..24 {
                let mut seen = vec![];
                let mut i = 0;
                loop {
                    seen.extend(i..i + options.span(2, i, total));
                    let Some(next) = options.neighbor(2, i, total, 1) else {
                        break;
                    };
                    assert_eq!(options.neighbor(2, next, total, -1), Some(i));
                    i = next;
                }
                assert_eq!(seen, (0..total).collect::<Vec<_>>());
            }
        }
    }
    #[test]
    fn automatic_layout_uses_reading_area_and_rtl_keeps_original_page_ids() {
        let mut options = Options::default();
        assert_eq!(options.stride(1600., 880.), 2);
        assert_eq!(options.stride(690., 900.), 1);
        options.mode = 2;
        assert_eq!(options.stride(540., 640.), 1);
        let next = options.neighbor(2, 3, 8, 1);
        options.rtl = true;
        assert_eq!(options.neighbor(2, 3, 8, 1), next);
        let mut b = Book::default();
        b.illustrated = options;
        let bytes = serde_json::to_vec(&b).unwrap();
        let book: Book = serde_json::from_slice(&bytes).unwrap();
        assert!(book.illustrated.rtl);
        let old: Book = serde_json::from_str("{}").unwrap();
        assert!(old.illustrated.plain());
    }
    #[test]
    fn full_fit_width_mode_and_zoom_preserve_aspect_ratio() {
        let mut p = Options::default();
        let page = Vec2::new(600., 1200.);
        let slot = Vec2::new(500., 700.);
        assert_eq!(fit(page, slot, p), Vec2::new(350., 700.));
        p.mode = 3;
        assert_eq!(fit(page, slot, p), Vec2::new(500., 1000.));
        p.zoom = 150;
        assert_eq!(fit(page, slot, p), Vec2::new(750., 1500.));
    }
}
