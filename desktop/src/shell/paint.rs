use super::pages::Page;
use egui::{vec2, Color32 as C, FontId, Pos2, Rect, Stroke, Ui};
use std::sync::Arc;

const LOGO: &[u8] = include_bytes!("../../../docs/brand/Litz.png");
const COAST: &[u8] = include_bytes!("../../../app/src/main/res/drawable-nodpi/art_coast.jpg");
const WENKAI: &[u8] = include_bytes!("../../../app/src/main/res/font/lxgw_wenkai_regular.ttf");

pub(super) const INK: C = C::from_rgb(25, 42, 64);
pub(super) const SEA: C = C::from_rgb(16, 121, 105);
pub(super) const MINT: C = C::from_rgb(133, 224, 198);
pub(super) const CLOUD: C = C::from_rgb(243, 245, 248);
pub(super) const NAVY: C = C::from_rgb(17, 41, 64);

pub(crate) fn icon() -> egui::IconData {
    let icon = image::load_from_memory(LOGO)
        .expect("packaged Litz icon")
        .thumbnail(128, 128)
        .into_rgba8();
    egui::IconData {
        width: icon.width(),
        height: icon.height(),
        rgba: icon.into_raw(),
    }
}

pub(super) struct Art {
    pub logo: egui::TextureHandle,
    pub coast: egui::TextureHandle,
}

impl Art {
    pub fn load(ctx: &egui::Context) -> Self {
        let logo = icon();
        let logo = egui::ColorImage::from_rgba_unmultiplied(
            [logo.width as usize, logo.height as usize],
            &logo.rgba,
        );
        let rgba = image::load_from_memory(COAST)
            .expect("packaged coast")
            .into_rgba8();
        let (w, h) = rgba.dimensions();
        let mut coast =
            egui::ColorImage::from_rgba_unmultiplied([w as usize, h as usize], rgba.as_raw());
        // The Android pairing banner uses a navy scrim. Fade it to transparent
        // behind the lighthouse, keeping the text edge dark in both themes.
        for (i, color) in coast.pixels.iter_mut().enumerate() {
            let x = (i % w as usize) as f32 / w as f32;
            let ramp = (0.99 - (x - 0.06).max(0.).powf(1.6) * 1.56).clamp(0.05, 0.99);
            *color = color.lerp_to_gamma(C::from_rgb(14, 49, 55), ramp);
        }
        Self {
            logo: ctx.load_texture("Litz", logo, egui::TextureOptions::LINEAR),
            coast: ctx.load_texture("coast", coast, egui::TextureOptions::LINEAR),
        }
    }
}

pub(crate) fn configure(ctx: &egui::Context) {
    use egui::{FontFamily as Family, TextStyle as T};
    let mut fonts = egui::FontDefinitions::default();
    fonts
        .font_data
        .insert("LXGW".into(), Arc::new(egui::FontData::from_static(WENKAI)));
    for family in [Family::Proportional, Family::Monospace] {
        fonts
            .families
            .entry(family)
            .or_default()
            .push("LXGW".into());
    }
    ctx.set_fonts(fonts);
    for theme in [egui::Theme::Light, egui::Theme::Dark] {
        ctx.style_mut_of(theme, |style| {
            let dark = theme == egui::Theme::Dark;
            for (kind, size) in [
                (T::Heading, 26.),
                (T::Body, 16.),
                (T::Button, 15.),
                (T::Small, 13.),
            ] {
                style.text_styles.insert(kind, FontId::proportional(size));
            }
            style.spacing.item_spacing = vec2(10., 9.);
            style.spacing.button_padding = vec2(12., 7.);
            style.spacing.interact_size = vec2(38., 32.);
            style.spacing.combo_width = 110.;
            let v = &mut style.visuals;
            let ink = if dark {
                C::from_rgb(226, 235, 244)
            } else {
                INK
            };
            let accent = if dark { MINT } else { SEA };
            let border = if dark {
                C::from_rgb(54, 72, 88)
            } else {
                C::from_rgb(218, 226, 233)
            };
            let soft = if dark {
                C::from_rgb(39, 60, 76)
            } else {
                C::from_rgb(231, 239, 243)
            };
            v.panel_fill = if dark { C::from_rgb(16, 26, 37) } else { CLOUD };
            v.window_fill = if dark {
                C::from_rgb(25, 39, 53)
            } else {
                C::WHITE
            };
            v.extreme_bg_color = v.window_fill;
            v.window_corner_radius = 16.into();
            v.menu_corner_radius = 11.into();
            v.window_stroke = Stroke::new(1.0f32, border);
            v.faint_bg_color = if dark {
                C::from_rgb(31, 48, 64)
            } else {
                C::from_rgb(235, 241, 245)
            };
            v.hyperlink_color = accent;
            v.selection.bg_fill = if dark {
                C::from_rgb(37, 83, 80)
            } else {
                C::from_rgb(203, 239, 229)
            };
            v.selection.stroke = Stroke::new(1.5f32, accent);
            v.widgets.noninteractive.fg_stroke = Stroke::new(1.0f32, ink);
            v.widgets.noninteractive.bg_stroke = v.window_stroke;
            for state in [
                &mut v.widgets.inactive,
                &mut v.widgets.hovered,
                &mut v.widgets.active,
                &mut v.widgets.open,
            ] {
                state.corner_radius = 9.into();
                state.bg_stroke = Stroke::new(1.0f32, border);
                state.fg_stroke = Stroke::new(1.5f32, ink);
                state.weak_bg_fill = soft;
                state.bg_fill = soft;
                state.expansion = 0.;
            }
            v.widgets.hovered.weak_bg_fill = v.selection.bg_fill;
            v.widgets.hovered.bg_stroke = v.selection.stroke;
            v.widgets.active.weak_bg_fill = v.selection.bg_fill;
            v.widgets.active.bg_stroke = v.selection.stroke;
        });
    }
}

pub(super) fn quiet(ui: &Ui) -> C {
    if ui.visuals().dark_mode {
        C::from_rgb(162, 185, 203)
    } else {
        C::from_rgb(87, 107, 128)
    }
}

pub(super) fn accent(ui: &Ui) -> C {
    ui.visuals().hyperlink_color
}

pub(super) fn label(ui: &Ui, point: Pos2, max: f32, size: f32, color: C, text: &str) {
    let content: String = text
        .chars()
        .take(256)
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    let mut job =
        egui::text::LayoutJob::simple_singleline(content, FontId::proportional(size), color);
    job.wrap.max_width = max.max(1.);
    job.wrap.max_rows = 1;
    job.wrap.break_anywhere = true;
    let galley = ui.fonts(|f| f.layout_job(job));
    ui.painter()
        .galley(point - vec2(0., galley.size().y / 2.), galley, color);
}

pub(super) fn button(ui: &mut Ui, w: f32, h: f32, title: &str) -> (Rect, egui::Response) {
    let (r, response) = ui.allocate_exact_size(vec2(w.max(1.), h), egui::Sense::click());
    response.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), title)
    });
    (r, response.on_hover_cursor(egui::CursorIcon::PointingHand))
}

pub(super) fn tone(page: Page, dark: bool) -> C {
    use Page::*;
    let (r, g, b) = match page {
        Music | Ledger => (176, 81, 42),
        Interests | Blog => (123, 81, 161),
        Feeds | Devices | Tools => (44, 102, 167),
        Ai | Sync => (54, 99, 145),
        _ => (16, 121, 105),
    };
    let base = C::from_rgb(r, g, b);
    if dark {
        base.lerp_to_gamma(C::WHITE, 0.48)
    } else {
        base
    }
}

// One 24-point stroke family. Each clickable icon also has a text label.
pub(super) fn glyph(ui: &Ui, page: Page, at: Pos2, color: C) {
    use Page::*;
    let p = ui.painter();
    let v = |x: f32, y: f32| at + vec2(x - 12., y - 12.);
    let stroke = Stroke::new(1.75f32, color);
    let line = |points: &[(f32, f32)]| {
        p.add(egui::Shape::line(
            points.iter().map(|&(x, y)| v(x, y)).collect(),
            stroke,
        ));
    };
    let rect = |x: f32, y: f32, w: f32, h: f32| {
        p.rect_stroke(
            Rect::from_min_size(v(x, y), vec2(w, h)),
            2,
            stroke,
            egui::StrokeKind::Middle,
        );
    };
    let ring = |x: f32, y: f32, r: f32| {
        p.circle_stroke(v(x, y), r, stroke);
    };
    let dot = |x: f32, y: f32, r: f32| {
        p.circle_filled(v(x, y), r, color);
    };
    match page {
        Home => {
            line(&[(2., 11.), (12., 3.), (22., 11.)]);
            line(&[
                (5., 9.),
                (5., 21.),
                (10., 21.),
                (10., 15.),
                (14., 15.),
                (14., 21.),
                (19., 21.),
                (19., 9.),
            ]);
        }
        Library => {
            for x in [3., 14.] {
                for y in [3., 14.] {
                    rect(x, y, 7., 7.);
                }
            }
        }
        Books => {
            line(&[
                (12., 6.),
                (7., 4.),
                (2., 4.),
                (2., 18.),
                (7., 18.),
                (12., 20.),
                (17., 18.),
                (22., 18.),
                (22., 4.),
                (17., 4.),
                (12., 6.),
                (12., 20.),
            ]);
        }
        Music => {
            line(&[(9., 17.), (9., 6.), (20., 3.), (20., 14.)]);
            dot(6., 17.5, 3.5);
            dot(17., 14.5, 3.5);
        }
        Feeds => {
            dot(5., 19., 2.);
            for r in [9., 16.] {
                let points: Vec<_> = (0..=12)
                    .map(|i| {
                        let a = i as f32 * std::f32::consts::FRAC_PI_2 / 12.;
                        (4. + a.sin() * r, 20. - a.cos() * r)
                    })
                    .collect();
                line(&points);
            }
        }
        Interests => {
            line(&[
                (12., 21.),
                (3., 12.),
                (2., 8.),
                (4., 5.),
                (8., 4.),
                (12., 7.),
                (16., 4.),
                (20., 5.),
                (22., 8.),
                (21., 12.),
                (12., 21.),
            ]);
        }
        Blog => {
            line(&[
                (4., 20.),
                (5., 15.),
                (17., 3.),
                (21., 7.),
                (9., 19.),
                (4., 20.),
            ]);
            line(&[(14., 6.), (18., 10.)]);
            line(&[(13., 20.), (21., 20.)]);
        }
        Ledger => {
            rect(4., 3., 16., 18.);
            line(&[(8., 7.), (16., 7.)]);
            for y in [12., 16.] {
                for x in [8., 12., 16.] {
                    dot(x, y, 1.);
                }
            }
        }
        Devices => {
            rect(2., 4., 20., 13.);
            line(&[(12., 17.), (12., 21.)]);
            line(&[(7., 21.), (17., 21.)]);
            line(&[
                (5., 11.),
                (9., 11.),
                (11., 8.),
                (13., 13.),
                (15., 10.),
                (19., 10.),
            ]);
        }
        Ai => {
            for (x, y, r) in [(10., 13., 8.5), (19., 5., 3.5)] {
                line(&[
                    (x - r, y),
                    (x - r * 0.28, y - r * 0.28),
                    (x, y - r),
                    (x + r * 0.28, y - r * 0.28),
                    (x + r, y),
                    (x + r * 0.28, y + r * 0.28),
                    (x, y + r),
                    (x - r * 0.28, y + r * 0.28),
                    (x - r, y),
                ]);
            }
        }
        Nodes => {
            for (x, y) in [(12., 5.), (5., 18.), (19., 18.)] {
                ring(x, y, 3.);
            }
            line(&[(10., 8.), (6., 15.)]);
            line(&[(14., 8.), (18., 15.)]);
            line(&[(8., 18.), (16., 18.)]);
        }
        Tools => {
            line(&[
                (13., 4.),
                (16., 2.5),
                (17.5, 2.5),
                (14., 6.),
                (18., 10.),
                (21.5, 6.5),
                (21.5, 9.),
                (19., 13.),
                (14., 13.5),
                (7., 21.),
                (4., 21.),
                (2.5, 19.),
                (3., 16.5),
                (10.5, 10.),
                (11., 6.),
                (13., 4.),
            ]);
            dot(5.5, 18.5, 1.);
        }
        Settings => {
            for (y, x) in [(6., 8.), (12., 16.), (18., 10.)] {
                line(&[(3., y), (x - 2., y)]);
                line(&[(x + 2., y), (21., y)]);
                ring(x, y, 2.);
            }
        }
        Sync => {
            line(&[
                (3., 11.),
                (5., 7.),
                (9., 4.),
                (15., 4.),
                (20., 8.),
                (20., 3.),
            ]);
            line(&[(15., 8.), (20., 8.)]);
            line(&[
                (21., 13.),
                (19., 17.),
                (15., 20.),
                (9., 20.),
                (4., 16.),
                (4., 21.),
            ]);
            line(&[(4., 16.), (9., 16.)]);
        }
    }
}
