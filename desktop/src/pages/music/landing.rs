//! Desktop music landing page. The two featured sources keep the same order,
//! colors and meaning as the phone. Generated illustrations are used only
//! when a real cover is unavailable.
use super::{netease::CloudItem, tasks::Pick, views::*, *};
use egui::{
    pos2, vec2, Align2, Color32, FontId, Mesh, Painter, Pos2, Rect, Response, Sense, Shape, Stroke,
    StrokeKind, TextureHandle, Ui, Vec2,
};
use std::f32::consts::{FRAC_PI_2, TAU};

type Color = Color32;
fn rgb(r: u8, g: u8, b: u8) -> Color {
    Color::from_rgb(r, g, b)
}

fn line(p: &Painter, a: Pos2, b: Pos2, color: Color, w: f32) {
    p.line_segment([a, b], (w, color));
}
fn text(p: &Painter, at: Pos2, size: f32, color: Color, caption: &str) {
    p.text(
        at,
        Align2::LEFT_CENTER,
        caption,
        FontId::proportional(size),
        color,
    );
}

fn blend(a: Color, b: Color, t: f32) -> Color {
    let byte = |a: u8, b: u8| ((1. - t) * f32::from(a) + t * f32::from(b)).round() as u8;
    rgb(byte(a.r(), b.r()), byte(a.g(), b.g()), byte(a.b(), b.b()))
}
pub(super) fn gradient(p: &Painter, r: Rect, radius: f32, a: Color, b: Color) {
    let mut mesh = Mesh::default();
    let middle = r.shrink(radius);
    mesh.colored_vertex(r.center(), blend(a, b, 0.5));
    for (corner, c) in [
        middle.right_bottom(),
        middle.left_bottom(),
        middle.left_top(),
        middle.right_top(),
    ]
    .iter()
    .enumerate()
    {
        for i in 0..=12 {
            let angle = FRAC_PI_2 * (corner as f32 + i as f32 / 12.);
            let point = *c + Vec2::angled(angle) * radius;
            let t = ((point.x - r.left()) / r.width() * 0.68
                + (point.y - r.top()) / r.height() * 0.32)
                .clamp(0., 1.);
            mesh.colored_vertex(point, blend(a, b, t));
        }
    }
    let n = mesh.vertices.len() as u32 - 1;
    for i in 1..=n {
        mesh.add_triangle(0, i, if i == n { 1 } else { i + 1 });
    }
    p.add(Shape::mesh(mesh));
}

fn heart(p: &Painter, c: Pos2, size: f32) {
    let mut mesh = Mesh::default();
    let color = rgb(218, 48, 70);
    mesh.colored_vertex(c, color);
    for i in 0..64 {
        let t = i as f32 * TAU / 64.;
        let x = 16. * t.sin().powi(3);
        let y = 13. * t.cos() - 5. * (2. * t).cos() - 2. * (3. * t).cos() - (4. * t).cos();
        mesh.colored_vertex(c + vec2(x, -y - 2.) * (size / 32.), color);
    }
    for i in 1..=64 {
        mesh.add_triangle(0, i, if i == 64 { 1 } else { i + 1 });
    }
    p.add(Shape::mesh(mesh));
}
fn nas_mark(p: &Painter, c: Pos2, size: f32) {
    let pale = rgb(218, 249, 241);
    for k in [-0.225, 0.225] {
        let origin = c + vec2(0., size * k);
        let rect = Rect::from_center_size(origin, vec2(size, size * 0.34));
        p.rect_stroke(rect, 4, Stroke::new(size * 0.084, pale), StrokeKind::Middle);
        p.circle_filled(origin - vec2(size * 0.29, 0.), size * 0.05, pale);
        line(
            p,
            origin + vec2(size * 0.055, 0.),
            origin + vec2(size * 0.31, 0.),
            pale,
            size * 0.06,
        );
    }
}

fn tap(ui: &mut Ui, height: f32, title: &str) -> (Rect, Response) {
    let (r, hit) = ui.allocate_exact_size(vec2(ui.available_width(), height), Sense::click());
    hit.widget_info(|| egui::WidgetInfo::labeled(egui::WidgetType::Button, true, title));
    (r, hit)
}

fn keyline(p: &Painter, r: Rect, radius: u8, color: Color, hot: bool) {
    if hot {
        p.rect_stroke(r, radius, Stroke::new(1.5_f32, color), StrokeKind::Inside);
    }
}

pub(super) fn feature_background(p: &Painter, r: Rect, left: bool, dark: bool) -> (Color, Color) {
    let h = r.height();
    let (a, b, fg, sub, ring) = match (left, dark) {
        (true, false) => (
            rgb(255, 232, 222),
            rgb(255, 197, 194),
            rgb(104, 34, 48),
            rgb(138, 64, 66),
            Color::from_white_alpha(90),
        ),
        (true, true) => (
            rgb(86, 51, 66),
            rgb(133, 57, 73),
            rgb(255, 239, 231),
            rgb(255, 206, 203),
            Color::from_white_alpha(26),
        ),
        (false, _) => (
            rgb(17, 68, 69),
            rgb(42, 119, 105),
            Color::WHITE,
            rgb(196, 234, 224),
            Color::from_white_alpha(28),
        ),
    };
    gradient(p, r, 19., a, b);
    let center = r.right_top() + vec2(-9., 9.);
    for i in 0..=5 {
        let radius = h * (0.17 + 0.081 * i as f32);
        let arc = (0..=30)
            .map(|j| center + Vec2::angled(FRAC_PI_2 + j as f32 * FRAC_PI_2 / 30.) * radius)
            .collect();
        p.add(Shape::line(arc, (1.4, ring)));
    }
    (fg, sub)
}

pub(super) fn source_tile(
    ui: &mut Ui,
    heart_tile: bool,
    title: &str,
    subtitle: &str,
    action: Option<&str>,
) -> bool {
    let (r, hit) = tap(ui, 106., title);
    let p = ui.painter_at(r);
    let (fg, sub) = feature_background(&p, r, heart_tile, ui.visuals().dark_mode);
    let at = r.left_top() + vec2(29., 28.);
    if heart_tile {
        heart(&p, at, 24.);
    } else {
        nas_mark(&p, at, 23.);
    }
    text(&p, at + vec2(23., 0.), 19., fg, title);
    songbook::line(
        &p,
        r.left_top() + vec2(18., 58.),
        r.width() - 34.,
        13.5,
        sub,
        subtitle,
    );
    if let Some(label) = action {
        text(&p, r.left_bottom() + vec2(18., -21.), 13., fg, label);
        keyline(&p, r, 19, fg, hit.hovered() || hit.has_focus());
        hit.on_hover_cursor(egui::CursorIcon::PointingHand)
            .on_hover_text(subtitle)
            .clicked()
    } else {
        hit.on_hover_text(subtitle);
        false
    }
}

fn feature(ui: &mut Ui, left: bool, status: &str, h: f32, cover: Option<TextureHandle>) -> bool {
    let title = if left {
        "我喜欢的音乐"
    } else {
        "飞牛音乐"
    };
    let (r, hit) = tap(ui, h, title);
    let p = ui.painter_at(r);
    let (fg, sub) = feature_background(&p, r, left, ui.visuals().dark_mode);
    let tiny = r.width() < 257.;
    let pad = if tiny { 16. } else { 22. };
    let x = r.left() + pad;
    let top = r.top() + h * 0.247;
    let icon = if tiny { 24. } else { 30. };
    let at = pos2(x + icon * 0.5, top);
    if left {
        heart(&p, at, icon)
    } else {
        nas_mark(&p, at, icon * 0.92)
    }
    text(
        &p,
        pos2(x + icon + 10., top),
        if tiny { 14. } else { 16. },
        fg,
        if left { "网易云" } else { "音乐服务器" },
    );
    text(
        &p,
        pos2(x, r.top() + h * 0.575),
        if tiny { 21. } else { 25. },
        fg,
        title,
    );
    text(
        &p,
        pos2(x, r.top() + h * 0.805),
        if tiny { 12.5 } else { 14. },
        sub,
        status,
    );
    if let Some(tex) = cover.filter(|_| r.width() >= 317.) {
        let edge = (r.width() - 226.).clamp(64., h * 0.65);
        let frame = Rect::from_center_size(
            pos2(r.right() - edge * 0.5 - pad, r.center().y + 5.),
            Vec2::splat(edge),
        );
        let dim = tex.size_vec2();
        let uv = Rect::from_center_size(
            pos2(0.5, 0.5),
            vec2(dim.x.min(dim.y) / dim.x, dim.x.min(dim.y) / dim.y),
        );
        p.rect_filled(
            frame.translate(vec2(1., 4.)).expand(2.),
            13,
            Color::from_black_alpha(28),
        );
        p.add(egui::epaint::RectShape::filled(frame, 12, Color::WHITE).with_texture(tex.id(), uv));
    } else {
        let center = pos2(r.right() - pad - 5., r.top() + h * 0.6);
        p.add(Shape::line(
            vec![
                center - vec2(3.5, 5.),
                center + vec2(1.5, 0.),
                center + vec2(-3.5, 5.),
            ],
            (1.8, sub),
        ));
    }
    keyline(&p, r, 19, fg, hit.hovered() || hit.has_focus());
    hit.clicked()
}

#[derive(Clone, Copy)]
enum Quick {
    Library,
    Bookmark,
    Downloads,
    Handoff,
}
fn shortcut(ui: &mut Ui, kind: Quick, sub: &str) -> bool {
    let (title, color) = match kind {
        Quick::Library => (
            "网易云歌单",
            if ui.visuals().dark_mode {
                rgb(248, 166, 155)
            } else {
                rgb(158, 69, 61)
            },
        ),
        Quick::Bookmark => ("自建歌单", accent(ui)),
        Quick::Downloads => (
            "下载管理",
            if ui.visuals().dark_mode {
                rgb(255, 198, 138)
            } else {
                rgb(156, 88, 25)
            },
        ),
        Quick::Handoff => (
            "手机接续",
            if ui.visuals().dark_mode {
                rgb(178, 199, 250)
            } else {
                rgb(62, 90, 153)
            },
        ),
    };
    let (r, hit) = tap(ui, 71., title);
    let p = ui.painter_at(r);
    let bg = if ui.visuals().dark_mode {
        rgb(39, 47, 57)
    } else {
        Color::WHITE
    };
    p.rect_filled(r, 15, bg);
    let tight = r.width() < 180.;
    let c = pos2(r.left() + if tight { 21. } else { 31. }, r.center().y);
    if !tight {
        p.circle_filled(c, 19., color.linear_multiply(0.09));
    }
    let pen = Stroke::new(1.8_f32, color);
    match kind {
        Quick::Library => {
            for y in [-6., 0., 6.] {
                line(
                    &p,
                    c + vec2(-9., y),
                    c + vec2(if y > 0. { -3. } else { 1. }, y),
                    color,
                    1.8,
                );
            }
            line(&p, c + vec2(6., -9.), c + vec2(6., 5.), color, 2.);
            line(&p, c + vec2(5., -8.), c + vec2(10., -6.), color, 2.);
            p.circle_filled(c + vec2(3.5, 5.5), 3.6, color);
        }
        Quick::Bookmark => {
            p.add(Shape::closed_line(
                vec![
                    c + vec2(-7., 9.),
                    c + vec2(-7., -9.),
                    c + vec2(7., -9.),
                    c + vec2(7., 9.),
                    c + vec2(0., 4.5),
                ],
                pen,
            ));
        }
        Quick::Downloads => {
            line(&p, c + vec2(0., -9.), c + vec2(0., 4.), color, 1.8);
            p.add(Shape::line(
                vec![c + vec2(-5., -1.), c + vec2(0., 4.), c + vec2(5., -1.)],
                pen,
            ));
            p.add(Shape::line(
                vec![
                    c + vec2(-9., 4.),
                    c + vec2(-9., 9.),
                    c + vec2(9., 9.),
                    c + vec2(9., 4.),
                ],
                pen,
            ));
        }
        Quick::Handoff => {
            p.rect_stroke(
                Rect::from_center_size(c + vec2(-2., 0.), vec2(13., 20.)),
                3,
                pen,
                StrokeKind::Middle,
            );
            line(&p, c + vec2(-4., 7.), c + vec2(0., 7.), color, 1.5);
            p.circle_filled(c + vec2(6., -1.), 6., color);
            p.add(Shape::line(
                vec![c + vec2(4., -4.), c + vec2(7., -1.), c + vec2(4., 2.)],
                (1.5, bg),
            ));
        }
    }
    let x = c.x + if tight { 18. } else { 30. };
    text(
        &p,
        pos2(x, c.y - 10.),
        if tight { 14. } else { 16. },
        ui.visuals().text_color(),
        title,
    );
    text(
        &p,
        pos2(x, c.y + 12.),
        if tight { 12. } else { 13. },
        color,
        sub,
    );
    keyline(&p, r, 15, color, hit.hovered() || hit.has_focus());
    hit.clicked()
}

pub(super) fn disc(p: &Painter, c: Pos2, edge: f32) {
    p.circle_filled(c, edge * 0.5, rgb(25, 45, 65));
    for i in 0..9 {
        p.circle_stroke(
            c,
            edge * (0.20 + i as f32 * 0.033),
            (0.7, Color::from_white_alpha(45)),
        );
    }
    p.circle_filled(c, edge * 0.16, rgb(125, 218, 188));
    p.circle_filled(c, edge * 0.035, rgb(239, 245, 241));
}

// A geometric sleeve for empty state and missing art. No placeholder titles,
// no imitation of a real album or network lookup for an unrecognised song.
pub(super) fn paper_sleeve(p: &Painter, r: Rect, tone: usize) {
    let (a, b, ink) = match tone % 6 {
        0 => (rgb(255, 237, 192), rgb(255, 222, 171), rgb(37, 120, 115)),
        1 => (rgb(29, 82, 87), rgb(38, 135, 141), rgb(255, 214, 159)),
        2 => (rgb(23, 51, 83), rgb(89, 124, 164), rgb(255, 212, 150)),
        3 => (rgb(248, 218, 195), rgb(218, 139, 128), rgb(131, 61, 63)),
        4 => (rgb(73, 66, 102), rgb(147, 113, 152), rgb(255, 208, 190)),
        _ => (rgb(71, 92, 80), rgb(152, 169, 120), rgb(255, 226, 161)),
    };
    let edge = r.width();
    gradient(p, r, edge * 0.14, a, b);
    // Small unillustrated albums use the record, waves and arches from the phone shelves.
    if tone % 3 == 0 {
        disc(p, r.center(), edge * 0.76);
        for n in 0..3 {
            let pt = r.center() + vec2(0., (n as f32 - 1.) * edge * 0.12);
            line(p, pt, pt + vec2(edge * 0.46, 0.), b, edge * 0.07);
        }
        return;
    }
    if tone % 3 == 1 {
        p.circle_filled(
            r.left_top() + vec2(edge * 0.31, edge * 0.30),
            edge * 0.17,
            ink,
        );
        for n in 0..4 {
            let wave = (0..=24)
                .map(|i| {
                    let t = i as f32 / 24.;
                    r.left_top()
                        + edge * vec2(t, 0.60 + 0.068 * n as f32 + 0.083 * (t * TAU - 1.75).cos())
                })
                .collect();
            p.add(Shape::line(wave, (edge * 0.029, ink)));
        }
        return;
    }
    let c = r.left_top() + vec2(edge * 0.72, edge * 0.30);
    p.circle_filled(c, edge * 0.13, rgb(255, 246, 215));
    let points = [
        (0., 0.69),
        (0.2, 0.5),
        (0.48, 0.68),
        (0.76, 0.54),
        (1., 0.63),
    ];
    for (i, w) in points.windows(2).enumerate() {
        let start = r.left_top() + vec2(w[0].0, w[0].1) * edge;
        let stop = r.left_top() + vec2(w[1].0, w[1].1) * edge;
        let color = if i < 2 {
            ink.linear_multiply(0.70)
        } else {
            ink.linear_multiply(0.45)
        };
        p.add(Shape::convex_polygon(
            vec![
                start,
                stop,
                pos2(stop.x, r.bottom() - edge * 0.22),
                pos2(start.x, r.bottom() - edge * 0.22),
            ],
            color,
            Stroke::NONE,
        ));
    }
    for row in 0..4 {
        let y = r.top() + edge * (0.78 + row as f32 * 0.042);
        let pad = if row < 3 { 0. } else { edge * 0.01 };
        line(
            p,
            pos2(r.left() + pad, y),
            pos2(r.right() - pad, y),
            ink.linear_multiply(0.54),
            edge * 0.022,
        );
    }
    if edge > 70. {
        for i in 0..3 {
            let at = r.left_top() + vec2(edge * 0.25, edge * (0.23 + i as f32 * 0.039));
            let dx = edge * 0.043;
            p.add(Shape::line(
                vec![at - vec2(dx, dx * 0.27), at, at + vec2(dx, -dx * 0.27)],
                (1.25, ink),
            ));
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum ArtKind {
    Playlist,
    Heart,
    Bound,
}

/// Deterministic palette selection for local playlist artwork. No network,
/// cover URL or private id is needed to paint a missing cover.
pub(super) fn art_palette(seed: &str) -> usize {
    let hash = seed.bytes().fold(2166136261u32, |h, byte| {
        (h ^ u32::from(byte)).wrapping_mul(16777619)
    });
    (hash as usize) % 6
}

pub(super) fn playlist_cover(p: &Painter, r: Rect, seed: &str, kind: ArtKind) {
    let palettes = [
        (rgb(39, 83, 85), rgb(131, 194, 164), rgb(237, 244, 224)),
        (rgb(72, 63, 112), rgb(179, 150, 203), rgb(252, 231, 200)),
        (rgb(118, 55, 53), rgb(222, 145, 111), rgb(255, 238, 200)),
        (rgb(31, 73, 108), rgb(111, 173, 205), rgb(245, 236, 197)),
        (rgb(77, 86, 52), rgb(174, 186, 112), rgb(251, 241, 208)),
        (rgb(65, 50, 60), rgb(177, 127, 137), rgb(247, 220, 188)),
    ];
    let (a, b, ink) = palettes[art_palette(seed)];
    gradient(p, r, r.width() * 0.11, a, b);
    let edge = r.width();
    let center = r.left_top() + vec2(edge * 0.72, edge * 0.29);
    p.circle_filled(center, edge * 0.15, ink);
    for i in 0..4 {
        let y = r.top() + edge * (0.57 + i as f32 * 0.087);
        let inset = edge * (0.04 + i as f32 * 0.012);
        line(
            p,
            pos2(r.left() - inset, y + edge * 0.08),
            pos2(r.right() + inset, y - edge * 0.11),
            a.linear_multiply(0.55),
            edge * 0.036,
        );
    }
    let origin = r.left_bottom() + vec2(edge * 0.10, -edge * 0.06);
    for i in 0..4 {
        let radius = edge * (0.16 + i as f32 * 0.105);
        let arc = (0..=24)
            .map(|j| origin + Vec2::angled(-FRAC_PI_2 + j as f32 * FRAC_PI_2 / 24.) * radius)
            .collect();
        p.add(Shape::line(arc, (edge * 0.019, ink.linear_multiply(0.75))));
    }
    match kind {
        ArtKind::Heart => heart(p, r.center() + vec2(-edge * 0.06, 0.), edge * 0.27),
        ArtKind::Bound => nas_mark(p, r.center() + vec2(-edge * 0.06, 0.), edge * 0.24),
        ArtKind::Playlist => {
            let center = r.center() + vec2(-edge * 0.06, 0.);
            p.circle_stroke(center, edge * 0.135, Stroke::new(edge * 0.026, ink));
            p.circle_filled(center, edge * 0.042, ink);
            for i in [-0.08, 0., 0.08] {
                line(
                    p,
                    center + vec2(edge * 0.18, edge * i),
                    center + vec2(edge * 0.305, edge * (i - 0.025)),
                    ink,
                    edge * 0.026,
                );
            }
        }
    }
    keyline(
        p,
        r,
        (edge * 0.13).round().clamp(4., 20.) as u8,
        Color::from_white_alpha(28),
        false,
    );
}

/// Local cover tile used by playlist walls. Real artwork is drawn when
/// available; otherwise a vector sleeve is painted from the stable local id.
pub(super) fn art_tile(
    ui: &mut Ui,
    id: &str,
    tex: Option<TextureHandle>,
    side: f32,
    kind: ArtKind,
) -> Response {
    let (r, hit) = ui.allocate_exact_size(Vec2::splat(side.max(1.)), Sense::click());
    let p = ui.painter_at(r);
    if let Some(tex) = tex {
        let dim = tex.size_vec2();
        let ratio = dim.x.max(1.) / dim.y.max(1.);
        let uv = if ratio > 1. {
            Rect::from_min_size(pos2((1. - 1. / ratio) * 0.5, 0.), vec2(1. / ratio, 1.))
        } else {
            Rect::from_min_size(pos2(0., (1. - ratio) * 0.5), vec2(1., ratio))
        };
        p.add(
            egui::epaint::RectShape::filled(
                r,
                (side * 0.12).round().clamp(2., 22.) as u8,
                Color::WHITE,
            )
            .with_texture(tex.id(), uv),
        );
    } else {
        playlist_cover(&p, r, id, kind);
    }
    hit.on_hover_cursor(egui::CursorIcon::PointingHand)
}

impl Music {
    fn leading_cover(&mut self, entry: Option<&CloudItem>, nas: bool) -> Option<TextureHandle> {
        let t = if nas {
            self.db
                .sort_ids
                .iter()
                .rev()
                .filter_map(|k| self.db.tracks.get(k))
                .find(|t| matches!(&t.source, Source::Nas { .. }))
        } else {
            match &entry?.destination {
                Tab::List(id) => self
                    .db
                    .playlists
                    .get(id)?
                    .songs
                    .first()
                    .and_then(|id| self.db.tracks.get(id)),
                _ => None,
            }
        }?;
        let p = if self.db.nas_art {
            self.remote.profile.as_ref()
        } else {
            None
        };
        self.art.track(t, self.db.stats.get(&t.id), p, false)
    }

    pub(super) fn local_card(&mut self, ui: &mut Ui, height: f32) {
        let width = ui.available_width();
        let tight = width < 515.;
        let draw = width > 395.;
        let (r, _) = ui.allocate_exact_size(vec2(width, height), Sense::hover());
        let p = ui.painter_at(r);
        let bg = if ui.visuals().dark_mode {
            rgb(39, 47, 57)
        } else {
            Color::WHITE
        };
        p.rect_filled(r, 18, bg);
        let edge = (height * 0.65).min(width * 0.195);
        let center = r.center();
        let x = if draw {
            center.x - edge * 0.23
        } else {
            r.left() + 18.
        };
        if draw {
            let sleeve_center = pos2(x - edge * 1.13, center.y);
            let cover = Rect::from_center_size(sleeve_center, Vec2::splat(edge));
            disc(&p, sleeve_center + vec2(edge * 0.41, 0.), edge * 0.94);
            p.rect_filled(
                cover.translate(vec2(-2., 5.)),
                (edge * 0.09) as u8,
                Color::from_black_alpha(17),
            );
            paper_sleeve(&p, cover, 0);
        }
        text(
            &p,
            pos2(x, center.y - 39.),
            if tight { 18. } else { 22. },
            ui.visuals().text_color(),
            "本地音乐",
        );
        let hint = if tight {
            "拖入音乐文件或文件夹"
        } else {
            "将音乐文件或文件夹拖到这里"
        };
        text(&p, pos2(x, center.y - 8.), 14., accent(ui), hint);
        let region = Rect::from_min_max(
            pos2(x, center.y + 13.),
            pos2(r.right() - 5., center.y + 45.),
        );
        ui.scope_builder(
            egui::UiBuilder::new()
                .max_rect(region)
                .layout(egui::Layout::left_to_right(egui::Align::Center)),
            |ui| {
                if self.tasks.busy() {
                    ui.disable();
                }
                if primary(ui, "添加文件夹").clicked() {
                    self.tasks.open(Pick::Folder);
                }
                if link(ui, "选择音乐").clicked() {
                    self.tasks.open(Pick::Files);
                }
            },
        );
        if ui.input(|i| !i.raw.hovered_files.is_empty()) {
            keyline(&p, r, 18, accent(ui), true);
        }
    }

    pub(super) fn dropped_files(&mut self, ui: &Ui) {
        let dropped = ui.input(|i| {
            i.raw
                .dropped_files
                .iter()
                .filter_map(|f| f.path.clone())
                .collect::<Vec<_>>()
        });
        self.tasks.dropped(dropped);
    }

    pub(super) fn home(&mut self, ui: &mut Ui) {
        self.dropped_files(ui);
        let h = (ui.available_width() * 0.207).clamp(127., 178.);
        crate::scroll::vertical()
            .id_salt(("music.home", self.view.value()))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing = vec2(13., 14.);
                self.catalog_shortcut(ui);
                let items = self.cloud_items();
                let entry = self.heart(&items);
                let status = entry
                    .map(|e| format!("{} · {} 首", e.place, e.count))
                    .unwrap_or_else(|| {
                        if items.is_empty() {
                            "打开网易云歌单".into()
                        } else {
                            "选择一张歌单".into()
                        }
                    });
                let server = if self.remote.profile.is_some() {
                    "在线听 · 浏览已入库歌曲"
                } else {
                    "连接我的音乐库"
                };
                let left = self.leading_cover(entry, false);
                let right = self.leading_cover(None, true);
                if self.art.busy() {
                    ui.ctx().request_repaint_after(Duration::from_millis(80));
                }
                let available_width = ui.available_width();
                if available_width < 600. {
                    if feature(ui, true, &status, h, left) {
                        self.go(entry.map_or(Tab::Cloud, |e| e.destination.clone()));
                    }
                    ui.add_space(2.);
                    if feature(ui, false, server, h, right) {
                        self.open_nas();
                    }
                } else {
                    ui.columns(2, |cols| {
                        if feature(&mut cols[0], true, &status, h, left) {
                            self.go(entry.map_or(Tab::Cloud, |e| e.destination.clone()));
                        }
                        if feature(&mut cols[1], false, server, h, right) {
                            self.open_nas();
                        }
                    });
                }
                let list = if items.is_empty() {
                    "链接或编号".to_string()
                } else {
                    format!("{} 张歌单", items.len())
                };
                let waiting = self.incoming.pending.len();
                let sync = if waiting == 0 {
                    "队列与进度".to_string()
                } else {
                    format!("{waiting} 条待确认")
                };
                let shortcuts = [
                    (Quick::Library, list, Tab::Cloud),
                    (
                        Quick::Bookmark,
                        format!("{} 张歌单", self.db.playlists.len()),
                        Tab::Lists,
                    ),
                    (Quick::Downloads, "本机离线副本".into(), Tab::Offline),
                    (Quick::Handoff, sync, Tab::Handoff),
                ];
                let cols: usize = if available_width >= 760. {
                    4
                } else if available_width >= 304. {
                    2
                } else {
                    1
                };
                let gap = 12.;
                let cell = ((available_width - gap * (cols.saturating_sub(1)) as f32)
                    / cols as f32)
                    .max(1.);
                let mut click = None;
                for (row, chunk) in shortcuts.chunks(cols).enumerate() {
                    ui.push_id(("music.shortcuts", row), |ui| {
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = gap;
                            for (kind, sub, dest) in chunk {
                                ui.allocate_ui_with_layout(
                                    vec2(cell, 71.),
                                    egui::Layout::left_to_right(egui::Align::Center),
                                    |ui| {
                                        ui.set_width(cell);
                                        if shortcut(ui, *kind, sub) {
                                            click = Some(dest.clone());
                                        }
                                    },
                                );
                            }
                        });
                    });
                }
                if let Some(dest) = click {
                    self.go(dest);
                }
                ui.spacing_mut().item_spacing = vec2(9., 7.);
                if self.db.tracks.is_empty() {
                    ui.horizontal_wrapped(|ui| {
                        muted(ui, "可在「本机」添加音乐文件，或直接拖到这里。");
                        if link(ui, "本地音乐").clicked() {
                            self.go(Tab::Local);
                        }
                    });
                    return;
                }
                let recent = self.db.recent(false);
                if !recent.is_empty() {
                    self.preview_section(ui, "最近播放", Tab::Recent, &recent);
                    if self.db.stats.values().any(|s| s.played > 0) {
                        self.preview_section(ui, "常听音乐", Tab::Frequent, &self.db.recent(true));
                    }
                } else {
                    self.preview_section(ui, "我的曲库", Tab::All, &self.db.sort_ids.clone());
                }
            });
    }
}
