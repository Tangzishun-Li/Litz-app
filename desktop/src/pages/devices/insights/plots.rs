use super::*;
pub(super) fn chart(
    ui: &mut Ui,
    points: &[(i64, f64)],
    chosen: &mut Option<i64>,
    unit: &str,
    caption: &str,
    gap: i64,
) {
    let foam = Color32::from_rgb(126, 232, 207);
    let soft = Color32::from_rgb(185, 209, 222);
    Frame::new()
        .corner_radius(16)
        .fill(Color32::from_rgb(19, 47, 69))
        .inner_margin(18)
        .show(ui, |ui| {
            ui.set_width(ui.available_width().max(1.));
            ui.colored_label(soft, caption);
            let Some(&(start, _)) = points.first() else {
                ui.add_space(16.);
                ui.colored_label(Color32::WHITE, "此时段尚未记录该指标");
                ui.add_space(16.);
                return;
            };
            let end = points.last().unwrap().0;
            let min = points.iter().map(|p| p.1).fold(f64::INFINITY, f64::min);
            let max = points.iter().map(|p| p.1).fold(0., f64::max);
            let avg = points.iter().map(|p| p.1).sum::<f64>() / points.len() as f64;
            let ceil = if unit == "%" {
                100.
            } else {
                (max * 1.12).max(0.1)
            };
            let active = chosen
                .and_then(|t| points.iter().find(|p| p.0 == t))
                .unwrap_or_else(|| points.last().unwrap());
            let fmt = |n: f64| {
                if unit == "×/核" {
                    format!("{n:.2}{unit}")
                } else {
                    format!("{n:.1}{unit}")
                }
            };
            ui.horizontal_wrapped(|ui| {
                ui.label(
                    RichText::new(fmt(active.1))
                        .size(29.)
                        .strong()
                        .color(Color32::WHITE),
                );
                ui.colored_label(soft, stamp(active.0));
            });
            let (rect, resp) = ui.allocate_exact_size(
                vec2(ui.available_width(), 127.),
                egui::Sense::click_and_drag(),
            );
            let r = rect.shrink(5.);
            let draw = ui.painter_at(rect);
            let pos = |&(at, n): &(i64, f64)| {
                egui::pos2(
                    r.left() + (at - start) as f32 / (end - start).max(1) as f32 * r.width(),
                    r.bottom() - r.height() * (n / ceil).clamp(0., 1.) as f32,
                )
            };
            for i in 0..=4 {
                draw.hline(
                    r.x_range(),
                    r.top() + r.height() * i as f32 / 4.,
                    (1., soft.gamma_multiply(0.13)),
                );
            }
            for (i, p) in points.iter().enumerate() {
                if i > 0 && p.0 - points[i - 1].0 <= gap {
                    draw.line_segment([pos(&points[i - 1]), pos(p)], (2., foam));
                }
                if points.len() < 65 || i == 0 || p.0 - points[i - 1].0 > gap {
                    draw.circle_filled(pos(p), 2.6, foam);
                }
            }
            if let Some(mouse) = resp.interact_pointer_pos() {
                *chosen = points
                    .iter()
                    .min_by(|a, b| {
                        (pos(a).x - mouse.x)
                            .abs()
                            .total_cmp(&(pos(b).x - mouse.x).abs())
                    })
                    .map(|p| p.0);
                ui.ctx().request_repaint();
            }
            draw.vline(pos(active).x, r.y_range(), (1., soft.gamma_multiply(0.6)));
            draw.circle_filled(pos(active), 4., Color32::WHITE);
            if start < end {
                let ticks = if end - start < 86400 {
                    "%H:%M"
                } else {
                    "%m/%d %H:%M"
                };
                let tick = |at| {
                    DateTime::from_timestamp(at, 0)
                        .map(|t| t.with_timezone(&Local).format(ticks).to_string())
                        .unwrap_or_default()
                };
                ui.horizontal(|ui| {
                    ui.label(RichText::new(tick(start)).size(13.).color(soft));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        ui.label(RichText::new(tick(end)).size(13.).color(soft));
                    });
                });
            }
            ui.horizontal_wrapped(|ui| {
                for (title, v) in [("最低", min), ("平均", avg), ("最高", max)] {
                    ui.colored_label(soft, format!("{title}  {}    ", fmt(v)));
                }
            });
        });
}
