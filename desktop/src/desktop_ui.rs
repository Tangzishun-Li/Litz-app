//! Shared controls and illustrations for the native desktop workspace.
//! These helpers operate on the current Ui. The ledger owns its own visual rules.
use egui::{
    pos2, vec2, Align, Color32 as C, Context, FontId, Id, Layout, Margin, Rect, Response, RichText,
    Sense, Shape, Stroke, StrokeKind, TextEdit, TextureHandle, Ui,
};

#[derive(Clone, Copy)]
pub(crate) enum Scene {
    Books,
    Sound,
    News,
    Sketch,
    Night,
    Rail,
}

fn scenes(ctx: &Context) -> TextureHandle {
    let id = Id::new("litz.coastal-atlas");
    if let Some(handle) = ctx.data(|d| d.get_temp::<TextureHandle>(id)) {
        return handle;
    }
    // Do not hold egui's data lock while decoding or uploading the shared texture.
    let rgba = image::load_from_memory(include_bytes!("../art/coastal-atlas.png"))
        .expect("bundled coastal illustrations")
        .into_rgba8();
    let image = egui::ColorImage::from_rgba_unmultiplied(
        [rgba.width() as usize, rgba.height() as usize],
        rgba.as_raw(),
    );
    let handle = ctx.load_texture("coastal-atlas", image, egui::TextureOptions::LINEAR);
    ctx.data_mut(|d| d.insert_temp(id, handle.clone()));
    handle
}

impl Scene {
    // Texture coordinates stay inside the edges to prevent bilinear bleed at fractional DPI.
    fn uv(self, aspect: f32) -> Rect {
        let (col, row, fx, fy) = match self {
            Self::Books => (0., 0., 0.66, 0.70),
            Self::Sound => (1., 0., 0.42, 0.64),
            Self::News => (0., 1., 0.58, 0.38),
            Self::Sketch => (1., 1., 0.60, 0.64),
            Self::Night => (0., 2., 0.45, 0.46),
            Self::Rail => (1., 2., 0.42, 0.63),
        };
        let extent = vec2(1. / 2. - 6. / 1536., 1. / 3. - 6. / 1024.);
        let ratio = (aspect / (1.5 * extent.x / extent.y)).max(0.01);
        let visible = extent * vec2(ratio.min(1.), ratio.recip().min(1.));
        let start = pos2(col * 0.5 + 3. / 1536., row / 3. + 3. / 1024.);
        let spare = extent - visible;
        let shift = (extent * vec2(fx, fy) - visible * 0.5).clamp(egui::Vec2::ZERO, spare);
        Rect::from_min_size(start + shift, visible)
    }
}

pub(crate) fn art(ui: &Ui, rect: Rect, scene: Scene, radius: u8) {
    if !rect.is_positive() || !ui.is_rect_visible(rect) {
        return;
    }
    let handle = scenes(ui.ctx());
    egui::Image::new((handle.id(), rect.size()))
        .uv(scene.uv(rect.aspect_ratio()))
        .corner_radius(radius)
        .paint_at(ui, rect);
}

pub(crate) fn canvas(dark: bool) -> C {
    if dark {
        C::from_rgb(15, 26, 35)
    } else {
        C::from_rgb(241, 246, 246)
    }
}

pub(crate) fn theme(ui: &mut Ui) {
    let dark = ui.visuals().dark_mode;
    let style = ui.style_mut();
    style.spacing.item_spacing = vec2(9., 8.);
    style.spacing.button_padding = vec2(12., 8.);
    style.spacing.interact_size.y = 34.;
    style.spacing.icon_width = 17.;
    style.spacing.slider_rail_height = 6.;
    style.spacing.icon_spacing = 6.;
    style.spacing.menu_margin = Margin::same(7);
    style.spacing.scroll.dormant_handle_opacity = 0.24;
    style.spacing.scroll.floating_width = 5.;
    style.animation_time = 0.14;
    style.interaction.selectable_labels = true;
    let v = &mut style.visuals;
    let choose = |light, night| if dark { night } else { light };
    let ink = choose(C::from_rgb(29, 49, 63), C::from_rgb(223, 236, 242));
    let accent = choose(C::from_rgb(8, 109, 98), C::from_rgb(125, 228, 204));
    let border = choose(C::from_rgb(207, 221, 223), C::from_rgb(59, 80, 92));
    let surface = choose(C::WHITE, C::from_rgb(26, 42, 53));
    let tint = choose(C::from_rgb(212, 240, 232), C::from_rgb(32, 76, 77));
    let hover = choose(C::from_rgb(231, 247, 242), C::from_rgb(36, 65, 70));
    v.panel_fill = canvas(dark);
    v.window_fill = surface;
    v.extreme_bg_color = choose(C::from_rgb(253, 254, 255), C::from_rgb(16, 31, 42));
    v.faint_bg_color = choose(C::from_rgb(232, 240, 241), C::from_rgb(34, 53, 65));
    v.window_stroke = Stroke::new(1_f32, border);
    v.menu_corner_radius = 12.into();
    v.popup_shadow = shadow(dark);
    v.hyperlink_color = accent;
    v.selection.bg_fill = tint;
    v.selection.stroke = Stroke::new(1.5_f32, accent);
    v.widgets.noninteractive.fg_stroke = Stroke::new(1_f32, ink);
    v.widgets.noninteractive.bg_stroke = v.window_stroke;
    for (state, fill, line, fg) in [
        (&mut v.widgets.inactive, surface, border, ink),
        (
            &mut v.widgets.hovered,
            hover,
            accent.lerp_to_gamma(border, 0.4),
            accent,
        ),
        (&mut v.widgets.active, tint, accent, accent),
        (&mut v.widgets.open, tint, accent, accent),
    ] {
        state.corner_radius = 9.into();
        state.weak_bg_fill = fill;
        state.bg_fill = fill;
        state.bg_stroke = Stroke::new(1_f32, line);
        state.fg_stroke = Stroke::new(1.5_f32, fg);
        state.expansion = 0.;
    }
    // Buttons use weak_bg_fill. Sliders draw the inactive rail straight on the panel.
    v.widgets.inactive.bg_fill = choose(C::from_rgb(201, 221, 223), C::from_rgb(61, 86, 98));
    v.slider_trailing_fill = true;
}

pub(crate) fn shadow(dark: bool) -> egui::epaint::Shadow {
    egui::epaint::Shadow {
        offset: [0, 10],
        blur: 32,
        spread: 1,
        color: if dark {
            C::from_black_alpha(118)
        } else {
            C::from_rgba_unmultiplied(17, 45, 55, 45)
        },
    }
}

pub(crate) fn field(buffer: &mut dyn egui::TextBuffer) -> TextEdit<'_> {
    TextEdit::singleline(buffer)
        .margin(Margin::symmetric(10, 5))
        .min_size(vec2(0., 34.))
        .vertical_align(Align::Center)
}

pub(crate) fn editor(buffer: &mut dyn egui::TextBuffer) -> TextEdit<'_> {
    TextEdit::multiline(buffer).margin(Margin::symmetric(10, 8))
}

/// Keep the platform popup, keyboard focus, choice ids and selected value. The affordance
/// turns upward while the list is open, with a divider separating it from long values.
pub(crate) fn select(id: impl std::hash::Hash) -> egui::ComboBox {
    egui::ComboBox::from_id_salt(id)
        .truncate()
        .icon(|ui, rect, state, open, _| {
            let mid = rect.center();
            let c = if open {
                ui.visuals().hyperlink_color
            } else {
                state.fg_stroke.color
            };
            let d = if open { -1. } else { 1. };
            let p = ui.painter();
            p.line_segment(
                [mid - vec2(11., 7.), mid + vec2(-11., 7.)],
                ui.visuals().window_stroke,
            );
            p.add(Shape::line(
                vec![
                    mid - vec2(4., 2. * d),
                    mid + vec2(0., 2. * d),
                    mid + vec2(4., -2. * d),
                ],
                Stroke::new(1.7_f32, c),
            ));
        })
}

pub(crate) fn lens(ui: &Ui, at: egui::Pos2, size: f32, color: C) {
    let stroke = Stroke::new((size * 0.1).max(1.4), color);
    ui.painter()
        .circle_stroke(at - vec2(0.1, 0.1) * size, 0.32 * size, stroke);
    ui.painter().line_segment(
        [at + vec2(0.14, 0.14) * size, at + vec2(0.41, 0.41) * size],
        stroke,
    );
}

pub(crate) fn search(ui: &mut Ui, draft: &mut String, hint: &str, width: f32) -> Response {
    search_limited(ui, draft, hint, width, usize::MAX)
}

pub(crate) fn search_limited(
    ui: &mut Ui,
    draft: &mut String,
    hint: &str,
    width: f32,
    limit: usize,
) -> Response {
    search_box(ui, draft, hint, width, limit, false)
}

pub(crate) fn search_box(
    ui: &mut Ui,
    draft: &mut String,
    hint: &str,
    width: f32,
    limit: usize,
    large: bool,
) -> Response {
    let dark = ui.visuals().dark_mode;
    let h = if large { 52. } else { 36. };
    let width = width.min(ui.available_width()).max(38.);
    let (frame, surface) = ui.allocate_exact_size(vec2(width, h), Sense::click());
    let accent = ui.visuals().hyperlink_color;
    let muted = if dark {
        C::from_rgb(157, 182, 196)
    } else {
        C::from_rgb(97, 119, 133)
    };
    let show_lens = width >= 96.;
    let left = if !show_lens {
        7.
    } else if large {
        48.
    } else {
        35.
    };
    let right = if !draft.is_empty() && width >= 82. {
        if large {
            46.
        } else {
            34.
        }
    } else {
        7.
    };
    let id = surface.id.with("search-input");
    let area = Rect::from_min_max(frame.min + vec2(left, 0.), frame.max - vec2(right, 0.));
    let bg = ui.painter().add(Shape::Noop);
    let mut inside = ui.new_child(
        egui::UiBuilder::new()
            .max_rect(area)
            .layout(Layout::left_to_right(Align::Center)),
    );
    inside.shrink_clip_rect(area);
    let font = FontId::proportional(if large { 18. } else { 14.5 });
    let mut output = TextEdit::singleline(draft)
        .id(id)
        .char_limit(limit)
        .frame(false)
        .margin(Margin::ZERO)
        .hint_text(RichText::new(hint).font(font.clone()).color(muted))
        .font(font)
        .desired_width(area.width())
        .show(&mut inside);
    let mut response = output.response;
    if surface.clicked() {
        response.request_focus();
    }
    if !draft.is_empty() && right > 7. {
        let center = frame.right_center() - vec2(right * 0.5, 0.);
        let clear = ui
            .interact(
                Rect::from_center_size(center, vec2(29., 29.)),
                id.with("clear"),
                Sense::click(),
            )
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .on_hover_text("清除搜索");
        clear.widget_info(|| {
            egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), "清除搜索")
        });
        if clear.hovered() || clear.has_focus() {
            ui.painter()
                .circle_filled(center, 11., ui.visuals().selection.bg_fill);
        }
        let line = Stroke::new(1.5_f32, if clear.hovered() { accent } else { muted });
        for dir in [-1., 1.] {
            let delta = vec2(4., dir * 4.);
            ui.painter()
                .line_segment([center - delta, center + delta], line);
        }
        if clear.clicked() {
            draft.clear();
            response.mark_changed();
            response.request_focus();
            ui.ctx().request_repaint();
        }
    }
    // A query must never be recoverable in a different account, vault or session via Undo.
    output.state.clear_undoer();
    output.state.store(ui.ctx(), id);
    let focused = response.has_focus();
    let hover = surface.hovered() || response.hovered();
    let fill = if focused {
        ui.visuals().extreme_bg_color
    } else {
        ui.visuals().window_fill
    };
    let border = ui.visuals().window_stroke.color;
    let ink = if focused {
        accent
    } else if hover {
        accent.lerp_to_gamma(border, 0.4)
    } else {
        border
    };
    let rounding = if large { 14 } else { 10 };
    ui.painter().set(
        bg,
        egui::epaint::RectShape::new(
            frame,
            rounding,
            fill,
            Stroke::new(if focused { 1.5 } else { 1_f32 }, ink),
            StrokeKind::Inside,
        ),
    );
    if focused {
        ui.painter().rect_stroke(
            frame.expand(1.5),
            rounding + 1,
            Stroke::new(2_f32, accent.gamma_multiply(0.13)),
            StrokeKind::Middle,
        );
    }
    if show_lens {
        lens(
            ui,
            frame.left_center() + vec2(left * 0.52, 0.),
            if large { 22. } else { 17. },
            if focused { accent } else { muted },
        );
    }
    response.rect = frame;
    response
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn desktop_controls_fit_their_column_and_scene_sampling_never_crosses_cells() {
        let ctx = Context::default();
        let _ = ctx.run(Default::default(), |ctx| {
            egui::CentralPanel::default().show(ctx, |ui| {
                let before = ui.style().clone();
                ui.scope(|ui| {
                    theme(ui);
                    assert_ne!(
                        ui.visuals().widgets.inactive.bg_fill,
                        ui.visuals().window_fill
                    );
                    ui.set_width(190.);
                    let mut draft = String::new();
                    let response = search(ui, &mut draft, "筛选", 280.);
                    assert_eq!(response.rect.height(), 36.);
                    assert!(response.rect.width() <= 190.);
                    let available = ui.available_rect_before_wrap();
                    let output = field(&mut draft).desired_width(400.).show(ui);
                    assert!(output.response.rect.right() <= available.right());
                    assert!(ui.next_widget_position().y - available.top() >= 34.);
                    let pick = select("choice")
                        .width(112.)
                        .selected_text("全部分组")
                        .show_ui(ui, |ui| ui.label("全部分组"));
                    assert!(pick.response.rect.height() >= 30.);
                    assert!(pick.response.rect.right() <= available.right() + 1.);
                });
                assert_eq!(ui.style().spacing, before.spacing);
            });
        });
        for (i, scene) in [
            Scene::Books,
            Scene::Sound,
            Scene::News,
            Scene::Sketch,
            Scene::Night,
            Scene::Rail,
        ]
        .into_iter()
        .enumerate()
        {
            for aspect in [0.45, 1., 2.25, 6.5] {
                let uv = scene.uv(aspect);
                let x = (i % 2) as f32 / 2.;
                let y = (i / 2) as f32 / 3.;
                assert!(uv.left() > x && uv.right() < x + 0.5);
                assert!(uv.top() > y && uv.bottom() < y + 1. / 3.);
                assert!((uv.aspect_ratio() * 1.5 - aspect).abs() < 0.001);
            }
        }
    }
}
