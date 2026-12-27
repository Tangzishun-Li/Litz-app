//! The wall and detail view use the same jacket. Only visible tiles request
//! artwork and they reuse the library's small cover cache.
use super::{
    landing::{self, ArtKind},
    songbook,
    views::*,
};
use egui::{pos2, vec2, Color32, FontId, Painter, Rect, Sense, TextureHandle, Ui, Vec2};

fn jacket(
    p: &Painter,
    art: Rect,
    key: &str,
    kind: ArtKind,
    texture: Option<TextureHandle>,
    hot: bool,
) {
    let side = art.width();
    let centre = art.center() + vec2(side * if hot { 0.255 } else { 0.20 }, 0.);
    landing::disc(p, centre, side * 0.95);
    for (offset, opacity) in [(3., 14), (1.5, 21)] {
        p.rect_filled(
            art.translate(vec2(offset, offset)).expand(offset * 0.45),
            (side * 0.12).min(12.) as u8,
            Color32::from_black_alpha(opacity),
        );
    }
    let p = p.with_clip_rect(art);
    let tone = landing::art_palette(key);
    if let Some(texture) = texture {
        let size = texture.size_vec2();
        let uv = Rect::from_center_size(pos2(0.5, 0.5), Vec2::splat(size.x.min(size.y)) / size);
        p.add(
            egui::epaint::RectShape::filled(art, (side * 0.10).min(11.) as u8, Color32::WHITE)
                .with_texture(texture.id(), uv),
        );
    } else if kind == ArtKind::Heart || tone == 0 {
        landing::playlist_cover(&p, art, key, kind);
    } else {
        landing::paper_sleeve(&p, art, tone);
    }
}

pub(super) struct Tile<'a> {
    pub key: &'a str,
    pub title: &'a str,
    pub source: &'a str,
    pub kind: ArtKind,
    pub count: String,
    pub busy: bool,
    pub loading: bool,
}

impl Tile<'_> {
    // Keep actions out of the "open" target. A click on Manage or Heart
    // should never open a playlist or start a second request.
    pub(super) fn show(
        self,
        ui: &mut Ui,
        width: f32,
        texture: impl FnOnce() -> Option<TextureHandle>,
        action: Option<impl FnOnce(&mut Ui)>,
    ) -> bool {
        let side = (width / 1.24).floor();
        let footer = !self.source.is_empty() || action.is_some();
        let (r, _) = ui.allocate_exact_size(
            vec2(width, side + if footer { 62. } else { 42. }),
            Sense::hover(),
        );
        if !ui.is_rect_visible(r) {
            return false;
        }
        let surface = Rect::from_min_max(r.min, r.max - vec2(0., if footer { 28. } else { 8. }));
        let hit = ui.interact(
            surface,
            ui.id().with("open"),
            if self.busy {
                Sense::hover()
            } else {
                Sense::click()
            },
        );
        hit.widget_info(|| {
            egui::WidgetInfo::labeled(egui::WidgetType::Button, !self.busy, self.title)
        });
        let hot = !self.busy && (hit.hovered() || hit.has_focus());
        let p = ui.painter_at(r);
        let art = Rect::from_min_size(r.min + vec2(1., 2.), Vec2::splat(side));
        jacket(&p, art, self.key, self.kind, texture(), hot);
        if hot {
            p.rect_stroke(art, 10, (1.5, accent(ui)), egui::StrokeKind::Inside);
        }
        if self.loading {
            let at = art.center();
            p.circle_filled(at, 22., Color32::from_black_alpha(160));
            egui::Spinner::new()
                .color(Color32::WHITE)
                .paint_at(ui, Rect::from_center_size(at, Vec2::splat(24.)));
        } else if !self.count.is_empty() {
            let text = p.layout_no_wrap(
                self.count.clone(),
                FontId::proportional(12.),
                Color32::WHITE,
            );
            let badge = Rect::from_min_size(
                art.left_bottom() + vec2(8., -29.),
                vec2((text.size().x + 16.).min(side - 12.), 21.),
            );
            p.rect_filled(badge, 6, Color32::from_black_alpha(165));
            p.with_clip_rect(badge).galley(
                badge.center() - text.size() * 0.5,
                text,
                Color32::WHITE,
            );
        }
        songbook::line(
            &p,
            art.left_bottom() + vec2(0., 18.),
            width - 2.,
            16.,
            if hot {
                accent(ui)
            } else {
                ui.visuals().strong_text_color()
            },
            self.title,
        );
        let mut width = width - 2.;
        if let Some(action) = action {
            let rect = Rect::from_min_max(r.right_bottom() - vec2(54., 27.), r.max);
            let mut corner = ui.new_child(
                egui::UiBuilder::new()
                    .max_rect(rect)
                    .layout(egui::Layout::right_to_left(egui::Align::Center)),
            );
            corner.spacing_mut().button_padding = vec2(4., 2.);
            action(&mut corner);
            width -= 56.;
        }
        if footer {
            songbook::line(
                &p,
                r.left_bottom() + vec2(1., -13.),
                width,
                13.,
                songbook::secondary(ui),
                self.source,
            );
        }
        let hit = hit.on_hover_text(format!("{}\n{}  {}", self.title, self.source, self.count));
        !self.busy
            && hit
                .on_hover_cursor(egui::CursorIcon::PointingHand)
                .clicked()
    }
}

// The right-hand grooves are decorative. Reserve no column for them on
// small windows so a long title can use all the remaining width.
pub(super) fn banner(
    ui: &mut Ui,
    key: &str,
    title: &str,
    kind: ArtKind,
    texture: Option<TextureHandle>,
    metadata: &str,
) {
    let compact = ui.available_width() < 530. || ui.available_height() < 370.;
    let height = if compact { 76. } else { 108. };
    let (r, hit) = ui.allocate_exact_size(vec2(ui.available_width(), height), Sense::hover());
    hit.on_hover_text(format!("{title}\n{metadata}"));
    let p = ui.painter_at(r);
    let rgb = Color32::from_rgb;
    let (start, end) = if kind == ArtKind::Heart {
        (rgb(84, 41, 63), rgb(166, 73, 89))
    } else {
        match landing::art_palette(key) {
            0 | 1 => (rgb(18, 51, 58), rgb(28, 106, 98)),
            2 => (rgb(23, 40, 72), rgb(64, 99, 143)),
            3 => (rgb(76, 43, 47), rgb(145, 76, 62)),
            4 => (rgb(46, 39, 72), rgb(107, 77, 116)),
            _ => (rgb(33, 54, 52), rgb(80, 108, 77)),
        }
    };
    landing::gradient(&p, r, 11., start, end);
    if !compact {
        let centre = r.right_center() + vec2(16., height * 0.16);
        for i in 0..13 {
            p.circle_stroke(
                centre,
                40. + 6. * i as f32,
                (
                    1.,
                    Color32::from_white_alpha(if i % 5 == 0 { 45 } else { 21 }),
                ),
            );
        }
    }
    let inset = if compact { 10. } else { 13. };
    let side = height - inset * 2.;
    let art = Rect::from_min_size(r.min + Vec2::splat(inset), Vec2::splat(side));
    jacket(&p, art, key, kind, texture, false);
    let x = art.right() + side * 0.20 + inset;
    let width = detail_width(r.right() - x - if compact { 12. } else { 132. });
    let y = r.center().y;
    songbook::line(
        &p,
        pos2(x, y - if compact { 11. } else { 14. }),
        width,
        if compact { 20. } else { 28. },
        Color32::WHITE,
        title,
    );
    songbook::line(
        &p,
        pos2(x, y + if compact { 15. } else { 20. }),
        width,
        if compact { 12.5 } else { 14. },
        Color32::from_white_alpha(218),
        metadata,
    );
}

pub(super) fn metadata(source: &str, count: usize, seconds: u64) -> String {
    // Partial durations must not look like the length of the entire playlist.
    let mut label = format!("{source}  ·  {count} 首");
    if seconds != 0 {
        let duration = super::library::clock(seconds.saturating_mul(1000));
        label.push_str(&format!("  ·  {duration}"));
    }
    label
}

pub(super) fn total_seconds(mut durations: impl Iterator<Item = u64>) -> u64 {
    durations
        .try_fold(0_u64, |sum, n| (n > 0).then(|| sum.saturating_add(n)))
        .unwrap_or(0)
}
