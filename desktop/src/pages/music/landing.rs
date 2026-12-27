//! Desktop music landing page. Keep a compact browse shelf above the fold
//! and use local illustrations only when a real cover is unavailable.
use super::{netease::CloudItem, tasks::Pick, views::*, *};
use crate::desktop_ui::{art as scene_art, Scene};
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

// Keep captions on an opaque section, then blend the illustration into
// that edge. Contrast is independent of the brightness of the cover.
fn scenic_edge(ui: &Ui, p: &Painter, r: Rect, scene: Scene, base: Color, start: f32) {
    let picture = Rect::from_min_max(pos2(start, r.top()), r.max);
    scene_art(ui, picture, scene, 12);
    let seam = start + 13.;
    p.rect_filled(
        Rect::from_min_max(picture.min, pos2(seam, r.bottom())),
        0,
        base,
    );
    let end = (seam + picture.width() * 0.28).min(r.right() - 12.);
    let mut mesh = Mesh::default();
    for (x, color) in [(seam, base), (end, Color::TRANSPARENT)] {
        mesh.colored_vertex(pos2(x, r.top()), color);
        mesh.colored_vertex(pos2(x, r.bottom()), color);
    }
    mesh.add_triangle(0, 1, 2);
    mesh.add_triangle(2, 1, 3);
    p.add(Shape::mesh(mesh));
}

fn feature(ui: &mut Ui, left: bool, status: &str, h: f32, cover: Option<TextureHandle>) -> bool {
    let (title, source, scene, base, sub) = if left {
        (
            "我喜欢的音乐",
            "网易云",
            Scene::Sound,
            rgb(84, 40, 48),
            rgb(255, 213, 184),
        )
    } else {
        (
            "飞牛音乐",
            "音乐服务器",
            Scene::Night,
            rgb(12, 49, 66),
            rgb(174, 234, 223),
        )
    };
    let (r, hit) = tap(ui, h, title);
    let p = ui.painter_at(r);
    p.rect_filled(r, 12, base);
    let tight = r.width() < 375.;
    let pad = if tight { 15. } else { 21. };
    let x = r.left() + pad;
    let y = r.center().y;
    let text_area = if tight { 158. } else { 182. };
    let mut text_width = (r.width() - pad * 2.).min(text_area);
    if let Some(tex) = cover {
        let edge = (r.width() - 2. * pad - text_area).min(h * 0.76).max(44.);
        let frame =
            Rect::from_center_size(pos2(r.right() - edge * 0.72 - pad, y), Vec2::splat(edge));
        text_width = text_width.min(frame.left() - x - 8.);
        disc(&p, frame.center() + vec2(edge * 0.24, 0.), edge * 0.96);
        let dim = tex.size_vec2();
        let uv = Rect::from_center_size(pos2(0.5, 0.5), Vec2::splat(dim.x.min(dim.y)) / dim);
        p.rect_filled(
            frame.translate(vec2(2., 4.)).expand(2.),
            10,
            Color::from_black_alpha(44),
        );
        p.add(egui::epaint::RectShape::filled(frame, 9, Color::WHITE).with_texture(tex.id(), uv));
        p.rect_stroke(
            frame,
            9,
            (1., Color::from_white_alpha(65)),
            StrokeKind::Inside,
        );
    } else if r.width() >= 244. {
        scenic_edge(ui, &p, r, scene, base, x + text_area - 12.);
    }
    let at = pos2(x + 10., r.top() + h * 0.23);
    if left {
        p.circle_filled(at, 11., rgb(255, 221, 194));
        heart(&p, at, 14.);
    } else {
        nas_mark(&p, at, 18.);
    }
    text(&p, pos2(x + 29., at.y), 14., sub, source);
    super::songbook::line(
        &p,
        pos2(x, y + 2.),
        text_width,
        if tight { 21. } else { 25. },
        Color::WHITE,
        title,
    );
    super::songbook::line(
        &p,
        pos2(x, r.bottom() - h * 0.22),
        text_width,
        13.,
        sub,
        status,
    );
    keyline(&p, r, 12, sub, hit.hovered() || hit.has_focus());
    hit.on_hover_text(format!("{title} · {status}"))
        .on_hover_cursor(egui::CursorIcon::PointingHand)
        .clicked()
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
    let (r, hit) = tap(ui, 62., title);
    let p = ui.painter_at(r);
    let bg = ui.visuals().window_fill;
    p.rect_filled(r, 10, bg);
    p.rect_stroke(r, 10, ui.visuals().window_stroke, StrokeKind::Inside);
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
    keyline(&p, r, 10, color, hit.hovered() || hit.has_focus());
    hit.on_hover_cursor(egui::CursorIcon::PointingHand)
        .clicked()
}

/// Dark vinyl, a pair of reflected bands and a paper centre label. Below
/// thumbnail size the grooves collapse to a single printed ring.
pub(super) fn disc(p: &Painter, c: Pos2, edge: f32) {
    let radius = edge * 0.5;
    p.circle_filled(
        c + vec2(0., edge * 0.018),
        radius,
        Color::from_black_alpha(54),
    );
    p.circle_filled(c, radius, rgb(12, 22, 35));
    p.circle_stroke(c, radius * 0.986, (1., rgb(56, 72, 82)));
    if edge >= 54. {
        let mut surface = Mesh::default();
        surface.colored_vertex(c, Color::TRANSPARENT);
        for step in 0..64 {
            let angle = step as f32 * TAU / 64.;
            let shine = (angle + 0.46).cos().powi(16);
            surface.colored_vertex(
                c + Vec2::angled(angle) * radius * 0.95,
                Color::from_white_alpha((shine * 69.) as u8),
            );
        }
        for i in 1..=64 {
            surface.add_triangle(0, i, if i == 64 { 1 } else { i + 1 });
        }
        p.add(Shape::mesh(surface));
        let grooves = (edge / 12.).clamp(4., 13.) as usize;
        for i in 0..grooves {
            let scale = 0.42 + i as f32 / grooves as f32 * 0.52;
            p.circle_stroke(c, radius * scale, (0.7, Color::from_white_alpha(32)));
        }
    } else {
        p.circle_stroke(c, radius * 0.78, (0.7, Color::from_white_alpha(45)));
    }
    p.circle_filled(c, radius * 0.35, rgb(247, 150, 85));
    p.circle_filled(c, radius * 0.24, rgb(246, 184, 106));
    p.circle_filled(c, radius * 0.077, rgb(21, 36, 49));
}

// Small table cells need a simple silhouette instead of a miniature
// landscape. Use the same deterministic sleeve colour for one album.
pub(super) fn paper_sleeve(p: &Painter, r: Rect, tone: usize) {
    let paper = [
        rgb(237, 185, 145),
        rgb(139, 201, 193),
        rgb(163, 194, 220),
        rgb(229, 156, 138),
        rgb(184, 169, 201),
        rgb(178, 192, 161),
    ][tone % 6];
    let edge = r.width();
    let radius = (edge * 0.14).clamp(3., 10.) as u8;
    p.rect_filled(r, radius, paper);
    let spine = r.left() + edge * 0.115;
    line(
        p,
        pos2(spine, r.top() + 1.),
        pos2(spine, r.bottom() - 1.),
        Color::from_black_alpha(43),
        (edge * 0.023).max(1.),
    );
    disc(p, r.center() + vec2(edge * 0.04, 0.), edge * 0.69);
    p.rect_stroke(
        r,
        radius,
        (1., Color::from_black_alpha(18)),
        StrokeKind::Inside,
    );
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

/// A local, illustrated jacket is only painted when no image is available.
/// It does not fetch remote media or turn a fallback into a cached cover.
pub(super) fn playlist_cover(ui: &Ui, r: Rect, seed: &str, kind: ArtKind) {
    if !ui.is_rect_visible(r) {
        return;
    }
    let p = ui.painter_at(r);
    let tone = art_palette(seed);
    if r.width() < 50. {
        paper_sleeve(&p, r, tone);
        return;
    }
    let scene = if kind == ArtKind::Heart {
        Scene::Sound
    } else {
        [
            Scene::Rail,
            Scene::Night,
            Scene::Sketch,
            Scene::Sound,
            Scene::News,
            Scene::Books,
        ][tone]
    };
    let radius = (r.width() * 0.095).clamp(6., 11.) as u8;
    scene_art(ui, r, scene, radius);
    // A narrow spine gives the illustrated jacket a physical edge, leaving
    // the artwork and the number of tracks unobstructed.
    let spine = r.left() + r.width() * 0.075;
    let pad = 1.;
    for (offset, tint) in [
        (0., Color::from_black_alpha(55)),
        (1.5, Color::from_white_alpha(68)),
    ] {
        line(
            &p,
            pos2(spine + offset, r.top() + pad),
            pos2(spine + offset, r.bottom() - pad),
            tint,
            1.1,
        );
    }
    p.rect_stroke(
        r,
        radius,
        (1., Color::from_white_alpha(42)),
        StrokeKind::Inside,
    );
    if kind == ArtKind::Heart {
        let center = r.right_top() + vec2(-17., 17.);
        p.circle_filled(center, 11., rgb(255, 235, 218));
        heart(&p, center, 14.);
    }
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
        playlist_cover(ui, r, id, kind);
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
        p.rect_filled(r, 11, ui.visuals().window_fill);
        p.rect_stroke(r, 11, ui.visuals().window_stroke, StrokeKind::Inside);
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
            p.rect_filled(
                cover.translate(vec2(edge * 0.22, -edge * 0.08)),
                9,
                rgb(72, 134, 132),
            );
            p.rect_filled(
                cover.translate(vec2(edge * 0.12, -edge * 0.04)),
                9,
                rgb(151, 199, 184),
            );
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
            keyline(&p, r, 11, accent(ui), true);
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

    pub(super) fn home(&mut self, ui: &mut Ui, split: bool) {
        self.dropped_files(ui);
        self.catalog_shortcut(ui);
        let h = (ui.available_width() * 0.18).clamp(124., 172.);
        crate::scroll::vertical()
            .id_salt(("music.home", self.view.value()))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing = vec2(13., 12.);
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
                if !split {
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
                                        vec2(cell, 62.),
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
                }
                ui.spacing_mut().item_spacing = vec2(9., 7.);
                if self.db.tracks.is_empty() {
                    self.local_card(ui, if split { 186. } else { 146. });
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
