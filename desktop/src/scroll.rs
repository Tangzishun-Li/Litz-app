//! Mouse input for desktop scroll areas.
//! On Windows a primary-button drag belongs to controls or text selection,
//! never to a touch-style pan of the surrounding page.

pub(crate) fn vertical() -> egui::ScrollArea {
    egui::ScrollArea::vertical().drag_to_scroll(!cfg!(windows))
}

pub(crate) fn both() -> egui::ScrollArea {
    egui::ScrollArea::both().drag_to_scroll(!cfg!(windows))
}

// Take wheel notches before egui spreads them over multiple frames.
// Leave pixel-precise trackpad events and wheel zoom with egui.
#[cfg(windows)]
pub(crate) fn take_wheel(input: &mut egui::RawInput) -> egui::Vec2 {
    let mut lines = egui::Vec2::ZERO;
    input.events.retain(|event| {
        if let egui::Event::MouseWheel {
            unit: egui::MouseWheelUnit::Line,
            delta,
            modifiers,
        } = event
        {
            if !modifiers.ctrl && !modifiers.command && !modifiers.mac_cmd {
                if modifiers.shift {
                    lines.x += delta.x + delta.y;
                } else {
                    lines += *delta;
                }
                return false;
            }
        }
        true
    });
    lines
}

#[cfg(windows)]
pub(crate) fn apply_wheel(ctx: &egui::Context, lines: egui::Vec2) {
    if lines == egui::Vec2::ZERO {
        return;
    }
    let points = lines * ctx.options(|o| o.line_scroll_speed);
    ctx.input_mut(|input| {
        input.raw_scroll_delta += points;
        input.smooth_scroll_delta += points;
    });
    // ScrollArea updates its offset after laying out the current pass.
    ctx.request_repaint();
}

#[cfg(all(test, windows))]
mod tests {
    use egui::{pos2, vec2, Event, Modifiers, MouseWheelUnit, PointerButton, RawInput, Rect, Vec2};

    fn button(x: f32, y: f32, pressed: bool) -> Event {
        Event::PointerButton {
            pos: pos2(x, y),
            button: PointerButton::Primary,
            pressed,
            modifiers: Modifiers::NONE,
        }
    }

    #[test]
    fn wheel_keeps_shift_horizontal_and_leaves_zoom_and_pixel_input_alone() {
        let wheel = |unit, modifiers| Event::MouseWheel {
            unit,
            modifiers,
            delta: vec2(0., -1.),
        };
        let mut input = RawInput::default();
        let zoom = wheel(MouseWheelUnit::Line, Modifiers::CTRL);
        let pixel = wheel(MouseWheelUnit::Point, Modifiers::NONE);
        input.events = vec![
            wheel(MouseWheelUnit::Line, Modifiers::SHIFT),
            zoom.clone(),
            pixel.clone(),
        ];
        assert_eq!(super::take_wheel(&mut input), vec2(-1., 0.));
        assert_eq!(input.events, vec![zoom, pixel]);
    }

    #[test]
    fn mouse_drag_is_reserved_for_controls_but_scrollbars_and_wheel_still_work() {
        for area in [super::vertical, super::both] {
            let ctx = egui::Context::default();
            let frame = |events| {
                let mut offset = Vec2::ZERO;
                let mut input = RawInput {
                    screen_rect: Some(Rect::from_min_size(pos2(0., 0.), vec2(240., 180.))),
                    events,
                    ..Default::default()
                };
                let mut lines = super::take_wheel(&mut input);
                let _ = ctx.run(input, |ctx| {
                    super::apply_wheel(ctx, std::mem::take(&mut lines));
                    egui::CentralPanel::default()
                        .frame(egui::Frame::NONE)
                        .show(ctx, |ui| {
                            offset = area()
                                .show(ui, |ui| ui.set_min_size(vec2(800., 800.)))
                                .state
                                .offset;
                        });
                });
                offset
            };
            // Let the scrollbar appear before hit testing.
            for _ in 0..12 {
                frame(vec![]);
            }
            frame(vec![
                Event::PointerMoved(pos2(150., 130.)),
                button(150., 130., true),
            ]);
            assert_eq!(frame(vec![Event::PointerMoved(pos2(60., 40.))]), Vec2::ZERO);
            frame(vec![button(60., 40., false)]);
            assert_eq!(frame(vec![]), Vec2::ZERO);

            frame(vec![
                Event::PointerMoved(pos2(239., 12.)),
                button(239., 12., true),
            ]);
            let dragged = frame(vec![Event::PointerMoved(pos2(239., 64.))]);
            assert!(dragged.y > 0.);
            frame(vec![button(239., 64., false)]);
            let wheeled = frame(vec![
                Event::PointerMoved(pos2(100., 90.)),
                Event::MouseWheel {
                    unit: MouseWheelUnit::Line,
                    delta: vec2(0., -1.),
                    modifiers: Modifiers::NONE,
                },
            ]);
            assert_eq!(wheeled.y, dragged.y + ctx.options(|o| o.line_scroll_speed));
            assert_eq!(frame(vec![]), wheeled);
        }
    }
}
