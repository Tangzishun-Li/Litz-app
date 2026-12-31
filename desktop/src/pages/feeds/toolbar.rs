//! Quiet controls shared by RSS navigation and the article toolbar.
use super::*;
use egui::{
    vec2, Align, Align2, Button, FontId, Layout, Pos2, Response, Stroke, WidgetInfo, WidgetType,
};

pub(super) fn flat(ui: &mut Ui) {
    ui.spacing_mut().button_padding = vec2(7., 4.);
    ui.spacing_mut().interact_size.y = 30.;
    ui.spacing_mut().item_spacing = vec2(4., 4.);
    let widgets = &mut ui.visuals_mut().widgets;
    widgets.inactive.weak_bg_fill = Color32::TRANSPARENT;
    widgets.inactive.bg_stroke = Stroke::NONE;
}

fn tab(ui: &mut Ui, text: &str, active: bool) -> Response {
    let mut name = RichText::new(text).size(16.);
    if active {
        name = name.strong().color(accent(ui));
    }
    let hit = ui.button(name);
    hit.widget_info(|| WidgetInfo::selected(WidgetType::RadioButton, hit.enabled(), active, text));
    if active {
        let rect = hit.rect.shrink2(vec2(7., 0.));
        ui.painter().line_segment(
            [rect.left_bottom(), rect.right_bottom()],
            Stroke::new(2., accent(ui)),
        );
    }
    hit
}

pub(super) enum Icon {
    Refresh,
    Previous,
    Next,
    Star(bool),
}

pub(super) fn star(ui: &Ui, at: Pos2, starred: bool, normal: Color32) {
    let gold = if ui.visuals().dark_mode {
        Color32::from_rgb(252, 201, 99)
    } else {
        Color32::from_rgb(156, 95, 10)
    };
    ui.painter().text(
        at,
        Align2::CENTER_CENTER,
        if starred { "★" } else { "☆" },
        FontId::proportional(19.),
        if starred { gold } else { normal },
    );
}

pub(super) fn icon(ui: &mut Ui, icon: Icon, hint: &str, enabled: bool) -> Response {
    let hit = ui.add_enabled(enabled, Button::new("").min_size(Vec2::splat(30.)));
    hit.widget_info(|| WidgetInfo::labeled(WidgetType::Button, hit.enabled(), hint));
    let at = hit.rect.center();
    let ink = if !hit.enabled() {
        ui.visuals().text_color().gamma_multiply(0.4)
    } else if hit.hovered() || hit.has_focus() {
        accent(ui)
    } else {
        ui.visuals().text_color()
    };
    let stroke = Stroke::new(1.7, ink);
    match icon {
        Icon::Refresh => {
            let arc = (0..=24)
                .map(|i| {
                    let a = 0.48 + 5.25 * i as f32 / 24.;
                    at + vec2(a.cos(), a.sin()) * 7.
                })
                .collect::<Vec<_>>();
            let tip = arc[24];
            ui.painter().line(arc, stroke);
            ui.painter()
                .line(vec![tip - vec2(4.5, 0.), tip, tip - vec2(0., 4.5)], stroke);
        }
        Icon::Previous | Icon::Next => {
            let y = if matches!(icon, Icon::Next) { 3. } else { -3. };
            ui.painter().line(
                vec![at + vec2(-5., -y), at + vec2(0., y), at + vec2(5., -y)],
                stroke,
            );
        }
        Icon::Star(starred) => star(ui, at, starred, ink),
    }
    hit.on_hover_text(hint)
}

impl Feeds {
    pub(super) fn header(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let account = if self.accounts.list.len() > 1 || self.remote() {
            self.accounts
                .active()
                .map(|a| a.user.as_str())
                .unwrap_or_default()
        } else {
            "本地"
        };
        let account = parser::clean(account, 10);
        ui.horizontal_wrapped(|ui| {
            flat(ui);
            // The shell title bar already names the RSS module.
            if tab(ui, "最新文章", self.panel == Panel::Articles).clicked() {
                self.panel = Panel::Articles;
                self.leave_article();
            }
            if tab(ui, "订阅源", self.panel == Panel::Subscriptions).clicked() {
                self.panel = Panel::Subscriptions;
            }
            if ui.available_size_before_wrap().x < 100. {
                ui.end_row();
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                // Account switching and reader preferences share one destination.
                let space = ui.available_width();
                let limit = ((space - 110.) / 16.).clamp(0., 10.) as usize;
                let label = if limit < 2 || account.is_empty() {
                    "设置".to_owned()
                } else {
                    format!("{} · 设置", account.chars().take(limit).collect::<String>())
                };
                if tab(ui, &label, self.panel == Panel::Settings)
                    .on_hover_text(format!("账号与设置 · {account}"))
                    .clicked()
                {
                    self.panel = Panel::Settings;
                }
                if self.panel != Panel::Settings && self.jobs.is_none() {
                    let hint = format!("刷新 · 上次更新 {}", time_label(self.data.refreshed));
                    if icon(ui, Icon::Refresh, &hint, true).clicked() {
                        self.refresh(
                            ui.ctx(),
                            cx.store,
                            false,
                            self.filter == Filter::Stars && self.panel == Panel::Articles,
                        );
                    }
                }
            });
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn header_keeps_navigation_and_one_settings_destination_at_both_widths() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut feeds = Feeds::unread_fixture(&mut store);
        let mut cx = Context {
            store: &mut store,
            query: "",
            notice: None,
            navigate: None,
        };
        for (width, wide) in [(278., false), (1100., true)] {
            let input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(Pos2::ZERO, vec2(width, 200.))),
                ..Default::default()
            };
            let frame = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    crate::desktop_ui::theme(ui);
                    feeds.header(ui, &mut cx);
                });
            });
            let labels: Vec<_> = frame
                .shapes
                .iter()
                .filter_map(|s| match &s.shape {
                    egui::Shape::Text(t) => Some(t.galley.text()),
                    _ => None,
                })
                .collect();
            assert!(labels.contains(&"最新文章") && labels.contains(&"订阅源"));
            assert!(!labels.contains(&"RSS 阅读"));
            assert_eq!(labels.iter().filter(|s| s.ends_with("设置")).count(), 1);
            if wide {
                assert!(labels.contains(&"本地 · 设置"));
            }
        }
    }
}
