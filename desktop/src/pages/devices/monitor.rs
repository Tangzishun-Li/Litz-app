//! Layout of the desktop monitoring page. Only display measurements supplied by the gateway.
use super::{
    accent, gateway::Host, mark_icon, matched, primary, stamp, sub, title, Context, Mark, Report,
};
use egui::{vec2, Align, Color32, Frame, Layout, RichText, Ui};

pub(super) fn secondary(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(162, 185, 203)
    } else {
        Color32::from_rgb(87, 107, 128)
    }
}

fn detail(ui: &mut Ui, text: impl Into<String>) {
    ui.label(RichText::new(text).size(13.).color(secondary(ui)));
}

// Keep the action next to the data it updates, even with many rows of devices.
pub(super) fn heading(ui: &mut Ui, generated: i64, enabled: bool) -> bool {
    let mut refresh = false;
    let mut actions = |ui: &mut Ui| {
        refresh = ui.add_enabled(enabled, egui::Button::new("刷新")).clicked();
        detail(ui, format!("上次读取  {}", stamp(generated)));
    };
    if ui.available_width() >= 430. {
        ui.horizontal(|ui| {
            title(ui, "设备监控");
            ui.with_layout(Layout::right_to_left(Align::Center), &mut actions);
        });
    } else {
        title(ui, "设备监控");
        ui.horizontal_wrapped(&mut actions);
    }
    refresh
}

pub(super) fn local_panel(ui: &mut Ui, preview: bool, unpaired: bool) -> bool {
    let ink = accent(ui);
    let plate = if ui.visuals().dark_mode {
        Color32::from_rgb(24, 58, 62)
    } else {
        Color32::from_rgb(222, 244, 237)
    };
    let action = |ui: &mut Ui| {
        if preview {
            detail(ui, "合成预览已暂停本机采样");
            false
        } else {
            primary(ui, "开始本地采样")
        }
    };
    let description = "每 2 秒采集 CPU、内存、磁盘和网速，默认仅保留在本机。";
    Frame::new()
        .fill(plate)
        .corner_radius(10)
        .inner_margin(16)
        .show(ui, |ui| {
            ui.set_width(ui.available_width().max(1.));
            if unpaired && ui.available_width() >= 640. {
                return ui
                    .horizontal(|ui| {
                        let width = (ui.available_width() * 0.35).min(284.);
                        let (rect, _) =
                            ui.allocate_exact_size(vec2(width, width / 2.25), egui::Sense::hover());
                        crate::desktop_ui::art(ui, rect, crate::desktop_ui::Scene::Night, 9);
                        ui.add_space(5.);
                        ui.vertical(|ui| {
                            sub(ui, "这台电脑");
                            detail(ui, description);
                            action(ui)
                        })
                        .inner
                    })
                    .inner;
            }
            if ui.available_width() < 566. {
                ui.horizontal(|ui| {
                    mark_icon(ui, Mark::Screen, ink);
                    sub(ui, "这台电脑");
                });
                detail(ui, description);
                return action(ui);
            }
            ui.horizontal(|ui| {
                mark_icon(ui, Mark::Screen, ink);
                let caption = ui.vertical(|ui| {
                    ui.spacing_mut().item_spacing.y = 4.;
                    sub(ui, "这台电脑");
                    detail(ui, description);
                });
                let space = ui.available_width() - if preview { 160. } else { 130. };
                if space >= 180. && ui.is_rect_visible(caption.response.rect) {
                    let center = caption.response.rect.right_center() + vec2(space * 0.5, 0.);
                    contours(ui, center, space.min(360.), ink);
                }
                ui.with_layout(Layout::right_to_left(Align::Center), action)
                    .inner
            })
            .inner
        })
        .inner
}

// A fine wave motif in the empty space between the description and the button.
fn contours(ui: &Ui, center: egui::Pos2, width: f32, ink: Color32) {
    let pen = egui::Stroke::new(1.0_f32, ink.gamma_multiply(0.22));
    for row in -4..=4 {
        let points = (0..=56)
            .map(|i| {
                let t = i as f32 / 56.;
                let phase = t * std::f32::consts::PI;
                let y = (phase * 3. + row as f32 * 0.21).sin() * 16. + row as f32 * 3.;
                center + vec2((t - 0.5) * width, y * phase.sin())
            })
            .collect();
        ui.painter().add(egui::Shape::line(points, pen));
    }
}

#[derive(Default, PartialEq, Clone, Copy)]
enum Availability {
    #[default]
    All,
    Online,
    Unconfirmed,
}

#[derive(Default)]
pub(super) struct Filters {
    query: String,
    availability: Availability,
}

impl Filters {
    pub fn reset(&mut self) -> bool {
        let active = !self.query.is_empty() || self.availability != Availability::All;
        *self = Self::default();
        active
    }
}

pub(super) fn dashboard(
    ui: &mut Ui,
    cx: &mut Context<'_>,
    report: &Report,
    insights: &super::Insights,
    filters: &mut Filters,
) -> Option<String> {
    let mut opened = None;
    let time = report.reference();
    let query = super::filters(
        ui,
        &mut filters.query,
        cx.query,
        "查找设备名称",
        |ui| {
            ui.selectable_value(&mut filters.availability, Availability::All, "全部");
            ui.selectable_value(&mut filters.availability, Availability::Online, "在线");
            ui.selectable_value(
                &mut filters.availability,
                Availability::Unconfirmed,
                "未确认在线",
            );
        },
    );
    let visible: Vec<_> = report
        .nodes
        .iter()
        .filter(|h| matched(&query, &h.name))
        .filter(|h| match filters.availability {
            Availability::All => true,
            Availability::Online => !report.cached && h.live(time),
            Availability::Unconfirmed => report.cached || !h.live(time),
        })
        .collect();
    let online = visible.iter().filter(|h| h.live(time)).count();
    ui.add_space(5.);
    let wide = ui.available_width() >= 630.;
    let mut extras = |ui: &mut Ui| {
        if !report.subscriptions.is_empty()
            && cx.store.enabled("ai")
            && ui.button("查看 AI 额度").clicked()
        {
            cx.navigate = Some("ai".into());
        }
        if let Some(total) = report.rss_unread {
            ui.label(
                RichText::new(format!("RSS 未读  {total}"))
                    .size(14.)
                    .color(secondary(ui)),
            );
        }
    };
    ui.horizontal_wrapped(|ui| {
        sub(ui, "设备详情");
        if report.cached {
            detail(ui, "断网或刷新失败 · 缓存已过期");
        } else if !visible.is_empty() {
            let color = if online == 0 {
                secondary(ui)
            } else {
                accent(ui)
            };
            Frame::new()
                .fill(color.gamma_multiply(0.10))
                .corner_radius(12)
                .inner_margin(egui::Margin::symmetric(9, 4))
                .show(ui, |ui| {
                    ui.label(
                        RichText::new(format!("{online} / {} 在线", visible.len()))
                            .size(14.)
                            .color(color)
                            .strong(),
                    );
                });
        }
        if wide {
            ui.with_layout(Layout::right_to_left(Align::Center), &mut extras);
        } else {
            extras(ui);
        }
    });
    if visible.is_empty() {
        detail(
            ui,
            if report.nodes.is_empty() {
                "网关尚无监控设备"
            } else {
                "没有匹配的设备"
            },
        );
        return None;
    }

    ui.scope(|ui| {
        ui.spacing_mut().item_spacing = vec2(14., 14.);
        let columns = (((ui.available_width() + 14.) / 310.).floor() as usize)
            .clamp(1, 3)
            .min(visible.len());
        for row in visible.chunks(columns) {
            ui.columns(columns, |cols| {
                for (col, host) in cols.iter_mut().zip(row) {
                    if col
                        .push_id(&host.id, |ui| {
                            host_card(
                                ui,
                                host,
                                time,
                                report.cached,
                                insights.host_status(&host.id),
                            )
                        })
                        .inner
                    {
                        opened = Some(host.id.clone());
                    }
                }
            });
        }
    });
    ui.add_space(6.);
    opened
}

fn host_card(ui: &mut Ui, host: &Host, time: i64, cached: bool, inspection: Option<&str>) -> bool {
    let live = !cached && host.live(time);
    let quiet = secondary(ui);
    let ink = if live { accent(ui) } else { quiet };
    let status = host.state(time, cached);
    let status_ink = if live || status == "未知" {
        ink
    } else {
        super::insights::warn(ui)
    };
    let memory = if ui.visuals().dark_mode {
        Color32::from_rgb(136, 185, 253)
    } else {
        Color32::from_rgb(56, 106, 185)
    };
    let card = Frame::new()
        .fill(ui.visuals().window_fill)
        .stroke(ui.visuals().window_stroke)
        .corner_radius(10)
        .inner_margin(16)
        .show(ui, |ui| {
            ui.set_width(ui.available_width().max(1.));
            ui.spacing_mut().item_spacing = vec2(9., 7.);
            ui.spacing_mut().interact_size.y = 20.;
            ui.style_mut().interaction.selectable_labels = false;
            ui.horizontal(|ui| {
                mark_icon(ui, Mark::Server, ink);
                let name_width = (ui.available_width() - 98.).max(1.);
                ui.allocate_ui(vec2(name_width, 24.), |ui| {
                    ui.add(
                        egui::Label::new(RichText::new(&host.name).size(17.).strong()).truncate(),
                    );
                });
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    ui.spacing_mut().item_spacing.x = 5.;
                    ui.label(RichText::new(status).size(14.).color(status_ink));
                    let (dot, _) = ui.allocate_exact_size(vec2(12., 12.), egui::Sense::hover());
                    let painter = ui.painter_at(dot);
                    painter.circle_filled(dot.center(), 6., status_ink.gamma_multiply(0.15));
                    if live {
                        painter.circle_filled(dot.center(), 3.4, status_ink);
                    } else {
                        painter.circle_stroke(dot.center(), 3.4, (1.5, status_ink));
                    }
                });
            });
            if let Some(status) = inspection {
                ui.colored_label(
                    if status == "巡检正常" {
                        accent(ui)
                    } else {
                        super::insights::warn(ui)
                    },
                    RichText::new(status).size(14.),
                );
            }
            ui.add_space(3.);
            let load_color = |color: Color32| {
                if live {
                    color
                } else {
                    quiet.lerp_to_gamma(color, 0.28)
                }
            };
            metric(ui, "CPU", host.cpu_percent, load_color(accent(ui)));
            metric(ui, "内存", host.memory_percent, load_color(memory));
            ui.horizontal(|ui| {
                detail(
                    ui,
                    host.measured_at
                        .map_or_else(|| "尚无采样".into(), |t| format!("上次采样  {}", stamp(t))),
                );
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    ui.label(RichText::new("详情 ›").size(13.).color(ink));
                });
            });
        })
        .response
        .interact(egui::Sense::click())
        .on_hover_cursor(egui::CursorIcon::PointingHand);
    card.widget_info(|| {
        egui::WidgetInfo::labeled(
            egui::WidgetType::Button,
            ui.is_enabled(),
            format!("{} · 设备详情", host.name),
        )
    });
    if card.hovered() || card.has_focus() {
        ui.painter()
            .rect_stroke(card.rect, 10, (1.5, accent(ui)), egui::StrokeKind::Inside);
    }
    card.clicked()
}

pub(super) fn metric(ui: &mut Ui, label: &str, percent: Option<f64>, color: Color32) {
    ui.horizontal(|ui| {
        let bounds = ui.available_rect_before_wrap();
        ui.label(RichText::new(label).size(15.));
        let value = percent.map_or_else(|| "未提供".into(), |v| format!("{v:.1}%"));
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ui.label(
                RichText::new(value)
                    .size(16.)
                    .strong()
                    .color(if percent.is_some() {
                        color
                    } else {
                        secondary(ui)
                    }),
            );
        });
        let width = bounds.width() - 105.;
        if width > 1. {
            let mut track = egui::Rect::from_min_size(
                egui::pos2(bounds.left() + 41., bounds.center().y - 3.5),
                vec2(width, 7.),
            );
            ui.painter()
                .rect_filled(track, 4., ui.visuals().faint_bg_color);
            if let Some(n) = percent.filter(|n| *n > 0.) {
                track.set_width((width * n as f32 / 100.).max(1.));
                ui.painter().rect_filled(track, 4., color);
            }
            // Subtle quarter marks give both resource rows the same scale.
            if width > 100. {
                for i in 1..4 {
                    let x = track.left() + width * i as f32 / 4.;
                    ui.painter()
                        .vline(x, track.y_range(), (1.5, ui.visuals().window_fill));
                }
            }
        }
    });
}
