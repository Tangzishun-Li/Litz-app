//! Windows keeps the native frame while the store opens. When the workspace
//! is ready its header can take over navigation and the window controls.
use super::{
    pages::Page,
    paint::{accent, label, quiet},
    Shell,
};
use egui::{
    pos2, vec2, viewport::ResizeDirection as Edge, Color32, Context, CursorIcon, PointerButton,
    Pos2, Rect, Response, Sense, Stroke, StrokeKind, Ui, ViewportCommand as Cmd,
};

fn edge(screen: Rect, point: Pos2) -> Option<Edge> {
    if !screen.contains(point) {
        return None;
    }
    let left = point.x - screen.left();
    let right = screen.right() - point.x;
    let top = point.y - screen.top();
    let bottom = screen.bottom() - point.y;
    if left.min(right).min(top).min(bottom) > 5. {
        return None;
    }
    match (left < 11., right < 11., top < 11., bottom < 11.) {
        (true, _, true, _) => Some(Edge::NorthWest),
        (true, _, _, true) => Some(Edge::SouthWest),
        (_, true, true, _) => Some(Edge::NorthEast),
        (_, true, _, true) => Some(Edge::SouthEast),
        (true, ..) => Some(Edge::West),
        (_, true, ..) => Some(Edge::East),
        (_, _, true, _) => Some(Edge::North),
        _ => Some(Edge::South),
    }
}

fn resize(ctx: &Context) {
    if ctx.memory(|m| m.top_modal_layer().is_some() || m.any_popup_open()) {
        return;
    }
    let (direction, pressed) = ctx.input(|i| {
        let at = i
            .pointer
            .hover_pos()
            .and_then(|point| edge(i.screen_rect(), point));
        (at, i.pointer.primary_pressed())
    });
    if let Some(dir) = direction {
        ctx.set_cursor_icon(match dir {
            Edge::North | Edge::South => CursorIcon::ResizeVertical,
            Edge::West | Edge::East => CursorIcon::ResizeHorizontal,
            Edge::NorthWest | Edge::SouthEast => CursorIcon::ResizeNwSe,
            Edge::SouthWest | Edge::NorthEast => CursorIcon::ResizeNeSw,
        });
        if pressed {
            ctx.send_viewport_cmd(Cmd::BeginResize(dir));
        }
    }
}

fn target(ui: &mut Ui, rect: Rect, name: &str) -> Response {
    let frame = ui.ctx().input(|i| {
        if i.viewport().maximized.unwrap_or(false) || i.viewport().fullscreen.unwrap_or(false) {
            i.screen_rect()
        } else {
            i.screen_rect().shrink(5.)
        }
    });
    let id = match name {
        "还原窗口" | "最大化" => "maximize",
        "收起侧栏" | "展开侧栏" => "toggle_sidebar",
        _ => name,
    };
    let hit = ui.interact(rect.intersect(frame), ui.id().with(id), Sense::click());
    hit.widget_info(|| egui::WidgetInfo::labeled(egui::WidgetType::Button, true, name));
    hit.on_hover_text(name)
}

fn draw_control(ui: &mut Ui, rect: Rect, index: usize, maximized: bool) {
    let name = match index {
        0 => "最小化",
        1 if maximized => "还原窗口",
        1 => "最大化",
        _ => "关闭窗口",
    };
    let hit = target(ui, rect, name);
    let active = hit.hovered() || hit.has_focus();
    let c = rect.center();
    let p = ui.painter();
    if active {
        let fill = if index == 2 {
            Color32::from_rgb(195, 44, 58)
        } else {
            ui.visuals().widgets.hovered.bg_fill
        };
        p.rect_filled(rect, 0, fill);
    }
    let ink = if active && index == 2 {
        Color32::WHITE
    } else {
        ui.visuals().strong_text_color()
    };
    let pen = Stroke::new(1.2_f32, ink);
    match index {
        0 => {
            p.line_segment([c - vec2(5.5, 0.), c + vec2(5.5, 0.)], pen);
        }
        1 if maximized => {
            p.add(egui::Shape::line(
                vec![
                    c + vec2(-2., -3.),
                    c + vec2(-2., -5.5),
                    c + vec2(5.5, -5.5),
                    c + vec2(5.5, 2.),
                    c + vec2(3., 2.),
                ],
                pen,
            ));
            p.rect_stroke(
                Rect::from_center_size(c + vec2(-1.2, 1.2), vec2(8., 8.)),
                1,
                pen,
                StrokeKind::Middle,
            );
        }
        1 => {
            p.rect_stroke(
                Rect::from_center_size(c, vec2(10., 10.)),
                1,
                pen,
                StrokeKind::Middle,
            );
        }
        _ => {
            for d in [vec2(5., 5.), vec2(5., -5.)] {
                p.line_segment([c - d, c + d], pen);
            }
        }
    }
    if hit.clicked() {
        ui.ctx().send_viewport_cmd(match index {
            0 => Cmd::Minimized(true),
            1 => Cmd::Maximized(!maximized),
            _ => Cmd::Close,
        });
    }
}

impl Shell {
    pub(super) fn windows_header(&mut self, ctx: &Context) {
        let integrated = self.integrated_title();
        if integrated != self.custom_frame {
            ctx.send_viewport_cmd(Cmd::Decorations(!integrated));
            self.custom_frame = integrated;
        }
        if !integrated {
            return;
        }
        let maximized = ctx.input(|i| i.viewport().maximized.unwrap_or(false));
        let full = ctx.input(|i| i.viewport().fullscreen.unwrap_or(false));
        let h = if self.prefs.roomy_title { 48. } else { 40. };
        egui::TopBottomPanel::top("windows_header")
            .exact_height(h)
            .show_separator_line(false)
            .frame(egui::Frame::NONE.fill(ctx.style().visuals.window_fill))
            .show(ctx, |ui| {
                let (bar, _) =
                    ui.allocate_exact_size(vec2(ui.available_width(), h), Sense::hover());
                let width = bar.width();
                let compact = self.prefs.compact || width < 980.;
                let rail = if compact { 72. } else { 204. };
                let y = bar.center().y;
                let slot = |x: f32, w: f32| {
                    Rect::from_center_size(pos2(bar.left() + x + w / 2., y), vec2(w, h))
                };
                let brand = slot(0., rail);
                ui.painter().rect_filled(brand, 0, super::navigation::RAIL);
                let mark = slot(10., if compact { 52. } else { 96. });
                let logo = Rect::from_center_size(pos2(bar.left() + 36., y), vec2(27., 27.));
                egui::Image::new((self.art.logo.id(), logo.size())).paint_at(ui, logo);
                if !compact {
                    label(
                        ui,
                        pos2(bar.left() + 59., y),
                        47.,
                        18.,
                        Color32::WHITE,
                        "Litz",
                    );
                }
                if target(ui, mark, "Litz · 工作台").clicked() {
                    self.go(Page::Home);
                }

                if width >= 980. {
                    let switch = slot(if compact { rail + 4. } else { rail - 44. }, 32.);
                    let hit = target(
                        ui,
                        switch,
                        if compact {
                            "展开侧栏"
                        } else {
                            "收起侧栏"
                        },
                    );
                    let pen = Stroke::new(
                        1.4_f32,
                        if !compact {
                            if hit.hovered() {
                                Color32::WHITE
                            } else {
                                Color32::from_rgb(162, 208, 206)
                            }
                        } else if hit.hovered() {
                            accent(ui)
                        } else {
                            quiet(ui)
                        },
                    );
                    let c = switch.center();
                    ui.painter().rect_stroke(
                        Rect::from_center_size(c, vec2(16., 13.)),
                        3,
                        pen,
                        StrokeKind::Middle,
                    );
                    ui.painter()
                        .line_segment([c + vec2(-2.5, -6.), c + vec2(-2.5, 6.)], pen);
                    if hit.clicked() {
                        self.prefs.compact = !self.prefs.compact;
                    }
                }

                let back = slot(rail + if width >= 980. && compact { 42. } else { 8. }, 32.);
                let hit = target(ui, back, "返回  Alt+←");
                let ink = if hit.hovered() { accent(ui) } else { quiet(ui) };
                let c = back.center();
                ui.painter().add(egui::Shape::line(
                    vec![c + vec2(3., -6.), c - vec2(3., 0.), c + vec2(3., 6.)],
                    Stroke::new(1.8_f32, ink),
                ));
                if hit.clicked() {
                    self.back();
                }

                let control_w = if width < 670. { 38. } else { 46. };
                let actions = width - control_w * 3.;
                for i in 0..3 {
                    draw_control(
                        ui,
                        slot(actions + control_w * i as f32, control_w),
                        i,
                        maximized,
                    );
                }
                let clear = !self.query.is_empty();
                let right = actions - if clear { 62. } else { 12. };
                if clear {
                    let r = slot(actions - 59., 44.);
                    label(
                        ui,
                        r.left_center() + vec2(6., 0.),
                        37.,
                        13.,
                        accent(ui),
                        "清除",
                    );
                    if target(ui, r, "清除搜索").clicked() {
                        self.query.clear();
                    }
                }
                let available = right - (back.right() - bar.left());
                let icon = self.prefs.search_icon || available < 354.;
                let search_width = if icon {
                    32.
                } else {
                    (available * 0.47).clamp(180., 368.)
                };
                let search = Rect::from_center_size(
                    pos2(bar.left() + right - search_width / 2., y),
                    vec2(search_width, (h - 8.).min(36.)),
                );
                let hit = target(ui, search, "全局搜索  Ctrl+K");
                let ink = if hit.hovered() { accent(ui) } else { quiet(ui) };
                ui.painter().rect_filled(search, 9, ui.visuals().panel_fill);
                ui.painter().rect_stroke(
                    search,
                    9,
                    if hit.hovered() {
                        ui.visuals().selection.stroke
                    } else {
                        ui.visuals().window_stroke
                    },
                    StrokeKind::Inside,
                );
                crate::desktop_ui::lens(ui, search.left_center() + vec2(16., 0.), 16., ink);
                if !icon {
                    label(
                        ui,
                        search.left_center() + vec2(32., 0.),
                        search_width - 101.,
                        13.,
                        ink,
                        if clear {
                            &self.query
                        } else if search_width < 206. {
                            "搜索"
                        } else {
                            "搜索模块与内容"
                        },
                    );
                    super::navigation::keycap(
                        ui,
                        Rect::from_center_size(
                            search.right_center() - vec2(33., 0.),
                            vec2(51., 22.),
                        ),
                        "Ctrl+K",
                        hit.hovered(),
                    );
                }
                if hit.clicked() {
                    self.start_search();
                }

                let free =
                    Rect::from_min_max(back.right_top(), pos2(search.left() - 5., bar.bottom()));
                let path = if free.width() > 365. && self.current.is_module() {
                    format!("{}   /   {}", self.current.section(), self.current.title())
                } else {
                    self.current.title().to_owned()
                };
                label(
                    ui,
                    free.left_center() + vec2(7., 0.),
                    free.width() - 18.,
                    14.,
                    ui.visuals().strong_text_color(),
                    &path,
                );
                let drag_zone = if maximized || full {
                    free
                } else {
                    free.intersect(ctx.screen_rect().shrink(5.))
                };
                let drag = ui.interact(
                    drag_zone,
                    ui.id().with("window-drag"),
                    Sense::click_and_drag(),
                );
                if drag.double_clicked_by(PointerButton::Primary) {
                    ctx.send_viewport_cmd(Cmd::Maximized(!maximized));
                } else if drag.drag_started_by(PointerButton::Primary) {
                    ctx.send_viewport_cmd(Cmd::StartDrag);
                }
                let border = ui.visuals().window_stroke;
                ui.painter()
                    .hline(brand.right()..=bar.right(), bar.bottom() - 0.5, border);
            });
        if !maximized && !full {
            resize(ctx);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shared::Store;
    use egui::{Event, Modifiers, RawInput, ViewportId};

    #[test]
    fn grips_have_four_edges_four_corners_and_no_interior() {
        let bounds = Rect::from_min_size(Pos2::ZERO, vec2(720., 480.));
        for (x, y, dir) in [
            (1., 2., Edge::NorthWest),
            (719., 3., Edge::NorthEast),
            (2., 479., Edge::SouthWest),
            (719., 479., Edge::SouthEast),
            (80., 1., Edge::North),
            (80., 478., Edge::South),
            (1., 64., Edge::West),
            (719., 230., Edge::East),
        ] {
            assert_eq!(edge(bounds, pos2(x, y)), Some(dir));
        }
        assert!(edge(bounds, pos2(30., 18.)).is_none());
        assert!(edge(bounds, pos2(-1., 1.)).is_none());
    }

    fn draw(ctx: &Context, app: &mut Shell, events: Vec<Event>, maximized: bool) -> Vec<Cmd> {
        let mut raw = RawInput {
            screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(1000., 600.))),
            events,
            focused: true,
            ..Default::default()
        };
        raw.viewports.get_mut(&ViewportId::ROOT).unwrap().maximized = Some(maximized);
        let out = ctx.run(raw, |ctx| app.windows_header(ctx));
        out.viewport_output[&ViewportId::ROOT].commands.clone()
    }

    fn press(pos: Pos2, pressed: bool) -> Event {
        Event::PointerButton {
            pos,
            button: PointerButton::Primary,
            pressed,
            modifiers: Modifiers::NONE,
        }
    }

    #[test]
    fn window_actions_drag_resize_and_restore_native_title() {
        let ctx = Context::default();
        let mut app = Shell::new(&ctx, Store::memory());
        let init = draw(&ctx, &mut app, vec![], false);
        assert!(init.iter().any(|c| matches!(c, Cmd::Decorations(false))));
        let grip = pos2(997., 310.);
        let commands = draw(
            &ctx,
            &mut app,
            vec![Event::PointerMoved(grip), press(grip, true)],
            false,
        );
        assert!(commands
            .iter()
            .any(|c| matches!(c, Cmd::BeginResize(Edge::East))));
        draw(&ctx, &mut app, vec![press(grip, false)], false);
        let start = pos2(423., 20.);
        let end = pos2(450., 20.);
        draw(
            &ctx,
            &mut app,
            vec![Event::PointerMoved(start), press(start, true)],
            false,
        );
        let drag = draw(&ctx, &mut app, vec![Event::PointerMoved(end)], false);
        assert!(drag.iter().any(|c| matches!(c, Cmd::StartDrag)));
        draw(&ctx, &mut app, vec![press(end, false)], false);
        for (x, max, expected) in [
            (885., false, Cmd::Minimized(true)),
            (931., false, Cmd::Maximized(true)),
            (931., true, Cmd::Maximized(false)),
            (978., false, Cmd::Close),
        ] {
            let pos = pos2(x, 20.);
            draw(
                &ctx,
                &mut app,
                vec![Event::PointerMoved(pos), press(pos, true)],
                max,
            );
            let click = draw(&ctx, &mut app, vec![press(pos, false)], max);
            assert!(click.contains(&expected), "{click:?} at {x}");
        }
        // egui measures consecutive click times globally, even when they
        // target different widgets. Start a new gesture after the button tests.
        let ctx = Context::default();
        draw(&ctx, &mut app, vec![], false);
        let pt = pos2(420., 20.);
        for double in [false, true] {
            draw(
                &ctx,
                &mut app,
                vec![Event::PointerMoved(pt), press(pt, true)],
                false,
            );
            let clicks = draw(&ctx, &mut app, vec![press(pt, false)], false);
            assert_eq!(clicks.contains(&Cmd::Maximized(true)), double);
        }
        app.prefs.native_title = true;
        let native = draw(&ctx, &mut app, vec![], false);
        assert!(native.contains(&Cmd::Decorations(true)));
        assert!(draw(&ctx, &mut app, vec![], false).is_empty());
    }
}
