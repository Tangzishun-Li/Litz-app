mod player;

use super::{library::clock, tasks::Pick, views::*, *};
use egui::{pos2, vec2, Align, Color32, Label, Layout, RichText, Sense, Ui};

// Space on either side of the centered transport. Hidden controls move into
// the same options menu; keep these thresholds in sync with the visible bar.
const TOOLS_WIDTH: f32 = 198.;
const VOLUME_WIDTH: f32 = 320.;

pub(super) fn mini_byline(artist: &str, waiting: bool, running: bool, label: &str) -> String {
    let status = if waiting {
        "正在缓冲".to_string()
    } else if running {
        format!("播放中 · {label}")
    } else {
        format!("已暂停 · {label}")
    };
    if artist.is_empty() {
        status
    } else {
        format!("{artist}  ·  {status}")
    }
}

enum Glyph {
    Previous,
    Play,
    Pause,
    Next,
    Hide,
    Close,
}

fn icon(ui: &mut Ui, kind: Glyph, edge: f32) -> bool {
    let (rect, hit) = ui.allocate_exact_size(egui::Vec2::splat(edge), Sense::click());
    let label = match kind {
        Glyph::Play => "播放",
        Glyph::Pause => "暂停",
        Glyph::Next => "下一首",
        Glyph::Previous => "上一首",
        Glyph::Hide => "隐藏播放条，音乐继续播放",
        Glyph::Close => "关闭播放器并保留进度",
    };
    hit.widget_info(|| egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), label));
    let paint = ui.painter();
    let color = if matches!(kind, Glyph::Play | Glyph::Pause) {
        if edge > 40. {
            paint.circle_filled(rect.center(), edge * 0.56, accent(ui).gamma_multiply(0.10));
        }
        if hit.has_focus() {
            paint.circle_stroke(rect.center(), edge * 0.54, (1.5, accent(ui)));
        }
        paint.circle_filled(
            rect.center(),
            edge * 0.49,
            if hit.hovered() || hit.has_focus() {
                if ui.visuals().dark_mode {
                    Color32::from_rgb(175, 240, 218)
                } else {
                    Color32::from_rgb(9, 101, 91)
                }
            } else {
                accent(ui)
            },
        );
        if ui.visuals().dark_mode {
            Color32::from_rgb(17, 41, 55)
        } else {
            Color32::WHITE
        }
    } else {
        if hit.hovered() || hit.has_focus() {
            paint.circle_filled(rect.center(), edge * 0.49, soft(ui));
        }
        ui.visuals().text_color()
    };
    let pt = |x: f32, y: f32| pos2(rect.center().x + x * edge, rect.center().y + y * edge);
    let line = |a, b| paint.line_segment([a, b], (2., color));
    let triangle = |x: f32, w: f32| {
        paint.add(egui::Shape::convex_polygon(
            vec![pt(x, -0.21), pt(x + w, 0.), pt(x, 0.21)],
            color,
            egui::Stroke::NONE,
        ))
    };
    match kind {
        Glyph::Play => {
            triangle(-0.12, 0.35);
        }
        Glyph::Pause => {
            for x in [-0.14, 0.04] {
                paint.rect_filled(
                    egui::Rect::from_min_max(pt(x, -0.18), pt(x + 0.10, 0.18)),
                    2,
                    color,
                );
            }
        }
        Glyph::Previous | Glyph::Next => {
            let sign = if matches!(kind, Glyph::Previous) {
                -1.
            } else {
                1.
            };
            triangle(-0.17 * sign, 0.30 * sign);
            line(pt(0.18 * sign, -0.18), pt(0.18 * sign, 0.18));
        }
        Glyph::Hide => {
            line(pt(-0.21, -0.08), pt(0., 0.11));
            line(pt(0., 0.11), pt(0.21, -0.08));
        }
        Glyph::Close => {
            line(pt(-0.16, -0.16), pt(0.16, 0.16));
            line(pt(-0.16, 0.16), pt(0.16, -0.16));
        }
    }
    let hint = if matches!(kind, Glyph::Play | Glyph::Pause) && edge > 40. {
        format!("{label}  空格")
    } else {
        label.to_owned()
    };
    hit.on_hover_cursor(egui::CursorIcon::PointingHand)
        .on_hover_text(hint)
        .clicked()
}

// Keep the native slider's keyboard, focus and full-height pointer target.
// A zero-width handle lets the entire painted rail map to the value range.
fn rail(ui: &mut Ui, name: &str, value: &mut f64, max: f64, width: f32) -> egui::Response {
    let hit = ui
        .scope(|ui| {
            ui.spacing_mut().slider_width = width;
            ui.spacing_mut().interact_size.y = 26.;
            ui.set_opacity(0.);
            ui.add_enabled(
                max > 0.,
                egui::Slider::new(value, 0.0..=max.max(1.))
                    .handle_shape(egui::style::HandleShape::Rect { aspect_ratio: 0. })
                    .smart_aim(false)
                    .show_value(false),
            )
        })
        .inner;
    hit.widget_info(|| egui::WidgetInfo::slider(hit.enabled(), *value, name));
    let active = hit.enabled() && (hit.hovered() || hit.dragged() || hit.has_focus());
    let hover = ui
        .ctx()
        .animate_bool_with_time(hit.id.with("thumb"), active, 0.12);
    let track =
        egui::Rect::from_center_size(hit.rect.center(), vec2(hit.rect.width(), 3.5 + hover * 1.5));
    let ink = accent(ui);
    let paint = ui.painter();
    paint.rect_filled(track, 3, ui.visuals().window_stroke.color);
    if max > 0. {
        let x = egui::lerp(track.x_range(), (*value / max).clamp(0., 1.) as f32);
        paint.rect_filled(
            egui::Rect::from_min_max(track.min, pos2(x, track.bottom())),
            3,
            ink,
        );
        let tip = pos2(x, track.center().y);
        if hover > 0. {
            paint.circle_filled(tip, 10., ink.gamma_multiply(0.15 * hover));
        }
        paint.circle_filled(tip, 5. + 1.5 * hover, ink);
    }
    hit
}

impl Music {
    fn transport(&mut self, ui: &mut Ui, mini: bool) {
        let step = if mini { 31. } else { 42. };
        if icon(ui, Glyph::Previous, step) {
            self.advance(true, false);
        }
        let state = if self.running() {
            Glyph::Pause
        } else {
            Glyph::Play
        };
        if icon(ui, state, if mini { 40. } else { 55. }) {
            self.toggle();
        }
        if icon(ui, Glyph::Next, step) {
            self.advance(false, false);
        }
    }
    pub(super) fn gain(&mut self, ui: &mut Ui) {
        self.gain_sized(ui, 88.);
    }
    pub(super) fn gain_sized(&mut self, ui: &mut Ui, width: f32) {
        let mut volume = f64::from(self.db.volume);
        let hit = rail(ui, "音量", &mut volume, 1., width);
        if hit
            .on_hover_text(format!("音量 {:.0}%", volume * 100.))
            .changed()
        {
            self.set_volume(volume as f32);
        }
    }
    fn set_volume(&mut self, volume: f32) {
        if volume == 0. && self.db.volume > 0. {
            self.unmuted_volume = Some(self.db.volume);
        }
        self.db.volume = volume;
        if let Some(p) = self.player.as_ref() {
            p.volume(volume);
        }
        self.dirty = true;
    }
    fn speaker(&mut self, ui: &mut Ui) {
        let muted = self.db.volume == 0.;
        let hint = if muted { "取消静音" } else { "静音" };
        let (r, hit) = ui.allocate_exact_size(egui::Vec2::splat(30.), Sense::click());
        hit.widget_info(|| {
            egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), hint)
        });
        let c = r.center();
        let p = ui.painter();
        let ink = if hit.has_focus() || hit.hovered() {
            accent(ui)
        } else {
            ui.visuals().text_color()
        };
        let pt = |x, y| c + vec2(x, y);
        p.add(egui::Shape::closed_line(
            vec![
                pt(-9., -3.),
                pt(-5., -3.),
                pt(0., -7.),
                pt(0., 7.),
                pt(-5., 3.),
                pt(-9., 3.),
            ],
            (1.6, ink),
        ));
        if muted {
            for dy in [-2.5, 2.5] {
                p.line_segment([pt(4., dy), pt(9., -dy)], (1.6, ink));
            }
        } else {
            for radius in [5., 9.] {
                if radius > 5. && self.db.volume < 0.5 {
                    break;
                }
                let arc = (-5..=5)
                    .map(|i| c + egui::Vec2::angled(i as f32 * 0.14) * radius)
                    .collect();
                p.add(egui::Shape::line(arc, (1.6, ink)));
            }
        }
        if hit
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .on_hover_text(hint)
            .clicked()
        {
            self.set_volume(if muted {
                self.unmuted_volume.unwrap_or(0.65)
            } else {
                0.
            });
        }
    }
    fn progress(&mut self, ui: &mut Ui, duration: u64) {
        let position = self.drag_ms.unwrap_or(self.active_queue().ms);
        ui.horizontal(|ui| {
            // Reserve both clocks so dragging does not move the seek target.
            let clock_width = if duration.max(position) >= 3_600_000 {
                67.
            } else {
                44.
            };
            let length =
                (ui.available_width() - 2. * (clock_width + ui.spacing().item_spacing.x)).max(32.);
            let time = |ui: &mut Ui, value: String| {
                ui.add_sized(
                    vec2(clock_width, 18.),
                    Label::new(RichText::new(value).size(13.)).truncate(),
                );
            };
            time(ui, clock(position));
            let mut value = position as f64;
            let hit = rail(ui, "播放进度", &mut value, duration as f64, length);
            if duration > 0 {
                // Preview while dragging, then seek once, even for a network track.
                if hit.drag_stopped() || hit.changed() && !hit.dragged() {
                    self.drag_ms = None;
                    self.seek(value.round() as u64);
                } else if hit.dragged() {
                    self.drag_ms = Some(value.round() as u64);
                } else {
                    self.drag_ms = None;
                }
                if let Some(cursor) = hit.hover_pos() {
                    let fraction = ((cursor.x - hit.rect.left()) / hit.rect.width()).clamp(0., 1.);
                    hit.on_hover_text_at_pointer(clock((fraction as f64 * duration as f64) as u64));
                }
            }
            time(
                ui,
                if duration > 0 {
                    clock(duration)
                } else {
                    "未知".into()
                },
            );
        });
    }

    pub fn mini(&mut self, ctx: &egui::Context, cx: &mut Context<'_>, in_music: bool) {
        // The page below is laid out after this panel. Use the current route
        // so backing out of the full player restores controls immediately.
        let full_player = in_music
            && self.tab == Tab::Player
            && self.panel.is_none()
            && cx.query.trim().is_empty();
        if full_player || self.db.hidden || !self.player_session {
            return;
        }
        let Some(t) = self.current_track().cloned() else {
            return;
        };
        egui::TopBottomPanel::bottom("player")
            .default_height(90.)
            .show_separator_line(true)
            .frame(
                egui::Frame::NONE
                    .fill(ctx.style().visuals.window_fill)
                    .inner_margin(egui::Margin::symmetric(16, 8)),
            )
            .show(ctx, |ui| {
                if let Some(tab) = self.mini_controls(ui, &t) {
                    self.go(tab);
                    cx.navigate = Some("music".into());
                }
            });
        self.save(cx);
    }

    fn mini_controls(&mut self, ui: &mut Ui, t: &Track) -> Option<Tab> {
        let mut target = None;
        ui.spacing_mut().item_spacing = vec2(6., 3.);
        let width = ui.available_width();
        let compact = width < 440.;
        let side = (width - 126.) * 0.5;
        let height = 48.;
        ui.allocate_ui_with_layout(
            vec2(width, height),
            Layout::left_to_right(Align::Center),
            |ui| {
                let mut open = !compact && self.cover(ui, t, height).clicked();
                let text_width = (side - if compact { 0. } else { height + 6. }).max(32.);
                ui.allocate_ui_with_layout(
                    vec2(text_width, 44.),
                    Layout::top_down(Align::Min),
                    |ui| {
                        ui.set_width(text_width);
                        open |= ui
                            .add(
                                Label::new(RichText::new(&t.title).size(16.).strong())
                                    .truncate()
                                    .sense(Sense::click()),
                            )
                            .on_hover_text(&t.title)
                            .clicked();
                        let byline = mini_byline(
                            &t.artist,
                            self.player.as_ref().is_some_and(Player::waiting),
                            self.running(),
                            t.label(),
                        );
                        open |= muted(ui, byline)
                            .interact(Sense::click())
                            .on_hover_text(t.byline())
                            .clicked();
                    },
                );
                if open {
                    target = Some(Tab::Player);
                }
                self.transport(ui, true);
                ui.allocate_ui_with_layout(
                    vec2(side, height),
                    Layout::right_to_left(Align::Center),
                    |ui| {
                        if icon(ui, Glyph::Close, 30.) {
                            self.cancel_player();
                            self.timer = Timer::Off;
                            self.changed("queue");
                        }
                        if icon(ui, Glyph::Hide, 30.) {
                            self.db.hidden = true;
                            self.dirty = true;
                            self.tell("已隐藏播放条，可在音乐页恢复");
                        }
                        if !compact && self.queue_button(ui) {
                            target = Some(Tab::Queue);
                        }
                        if side >= 320. {
                            self.volume_control(ui);
                        }
                    },
                );
            },
        );
        self.progress(ui, t.duration);
        target
    }

    fn queue_button(&self, ui: &mut Ui) -> bool {
        ui.add(
            egui::Button::new(
                RichText::new(format!("队列 {}", self.active_queue().slots.len()))
                    .color(accent(ui))
                    .strong(),
            )
            .fill(soft(ui))
            .corner_radius(8),
        )
        .clicked()
    }

    fn volume_control(&mut self, ui: &mut Ui) {
        // Keep the volume axis left-to-right even in the trailing controls.
        ui.allocate_ui_with_layout(
            vec2(134., 32.),
            Layout::left_to_right(Align::Center),
            |ui| {
                self.speaker(ui);
                self.gain(ui);
            },
        );
    }

    pub(super) fn mode_menu(&mut self, ui: &mut Ui) {
        ui.menu_button(self.db.queue.mode.label(), |ui| {
            for mode in Mode::OPTIONS {
                if ui
                    .selectable_label(mode == self.db.queue.mode, mode.label())
                    .clicked()
                {
                    self.db.queue.set_mode(mode);
                    if let Some(s) = &mut self.online {
                        s.queue.set_mode(mode);
                    }
                    self.changed("queue");
                    ui.close_menu();
                }
            }
        });
    }

    pub(super) fn clear_menu(&mut self, ui: &mut Ui) {
        ui.menu_button("清空队列", |ui| {
            ui.label("本次播放将结束，曲库和歌单会保留。");
            if ui.button("停止并清空").clicked() {
                self.clear();
                ui.close_menu();
            }
        });
    }

    pub(super) fn timer_menu(&mut self, ui: &mut Ui) {
        let title = match self.timer {
            Timer::Off => "定时".into(),
            Timer::End => "本曲后停止".into(),
            Timer::At(deadline) => format!(
                "剩余 {} 分",
                deadline
                    .saturating_duration_since(Instant::now())
                    .as_secs()
                    .div_ceil(60)
            ),
        };
        ui.menu_button(title, |ui| {
            for minutes in [15, 30, 45, 60, 90] {
                if ui.button(format!("{minutes} 分钟后暂停")).clicked() {
                    self.timer = Timer::At(Instant::now() + Duration::from_secs(minutes * 60));
                    ui.close_menu();
                }
            }
            if ui.button("播完本曲后停止").clicked() {
                self.timer = Timer::End;
                ui.close_menu();
            }
            if ui.button("取消定时").clicked() {
                self.timer = Timer::Off;
                ui.close_menu();
            }
        });
    }

    fn play_options(&mut self, ui: &mut Ui, width: f32) {
        ui.menu_button(
            if width < 88. {
                "选项"
            } else {
                "播放选项"
            },
            |ui| {
                if let Some(t) = self.current_track().cloned() {
                    if ui.button("切换版本").clicked() {
                        self.push_panel(details::Panel::Browse(
                            details::Group::Version,
                            t.title,
                            t.artist,
                        ));
                        ui.close_menu();
                    }
                }
                if ui.button("播放与网络设置").clicked() {
                    self.panel = Some(details::Panel::Preferences);
                    ui.close_menu();
                }
                if width < TOOLS_WIDTH {
                    self.mode_menu(ui);
                    self.timer_menu(ui);
                }
                if width < VOLUME_WIDTH {
                    ui.horizontal(|ui| {
                        self.speaker(ui);
                        self.gain(ui);
                    });
                }
                if ui
                    .button(if self.db.hidden {
                        "显示播放条"
                    } else {
                        "隐藏播放条"
                    })
                    .clicked()
                {
                    self.db.hidden = !self.db.hidden;
                    self.player_session = true;
                    self.dirty = true;
                    ui.close_menu();
                }
                if ui.button("停止并保留进度").clicked() {
                    self.cancel_player();
                    self.timer = Timer::Off;
                    self.changed("queue");
                    ui.close_menu();
                }
                self.clear_menu(ui);
            },
        );
    }

    fn lyric_settings(&mut self, ui: &mut Ui, t: &Track) {
        let mut offset = self
            .db
            .stats
            .get(&t.id)
            .map_or(0, |s| s.lyrics_offset)
            .clamp(-120000, 120000);
        let online = matches!(t.source, Source::Online);
        if online {
            offset = self.online.as_ref().map_or(0, |s| s.offset);
        }
        ui.menu_button("歌词设置", |ui| {
            ui.horizontal(|ui| {
                ui.label("字号");
                let mut scale = (self.db.lyric_size.clamp(16, 32) - 16) as f64;
                if rail(ui, "歌词字号", &mut scale, 16., 126.).changed() {
                    self.db.lyric_size = 16 + scale.round() as u8;
                    self.dirty = true;
                }
                ui.label(format!("{} pt", self.db.lyric_size));
            });
            muted(ui, format!("校准 {:+.1} 秒", offset as f64 / 1000.));
            ui.horizontal(|ui| {
                for (label, delta) in [("提前 0.1", 100), ("延后 0.1", -100), ("重置", 0)] {
                    if ui.button(label).clicked() {
                        offset = if delta == 0 {
                            0
                        } else {
                            (offset + delta).clamp(-120_000, 120_000)
                        };
                        if online {
                            if let Some(s) = &mut self.online {
                                s.offset = offset;
                            }
                        } else {
                            self.db.stats.entry(t.id.clone()).or_default().lyrics_offset = offset;
                            self.dirty = true;
                        }
                    }
                }
            });
            if ui.button("重新加载").clicked() {
                self.words = Default::default();
                ui.close_menu();
            }
            if !online && ui.button("使用本地歌词").clicked() {
                self.tasks.open(Pick::Words(t.id.clone()));
                ui.close_menu();
            }
        });
    }
}

#[test]
fn playback_controls_fit_long_tracks_in_both_themes() {
    let ctx = egui::Context::default();
    let mut page = Music::default();
    let mut t = library::fixture(&"Track name / 长歌名 ".repeat(20));
    t.duration = 3_605_000;
    t.artist = "A very long artist name ".repeat(12);
    page.index_tracks(vec![t.clone()]);
    page.db.queue.replace(vec![t.id.clone()], 0, 3_600_000, &[]);
    for dark in [false, true] {
        ctx.set_visuals(if dark {
            egui::Visuals::dark()
        } else {
            egui::Visuals::light()
        });
        for width in [380., 460., 570., 685., 790., 980., 1240.] {
            let screen = egui::Rect::from_min_size(egui::Pos2::ZERO, vec2(width, 690.));
            let _ = ctx.run(
                egui::RawInput {
                    screen_rect: Some(screen),
                    ..Default::default()
                },
                |ctx| {
                    egui::TopBottomPanel::bottom("test.player").show(ctx, |ui| {
                        assert!(page.mini_controls(ui, &t).is_none());
                        assert!(
                            ui.min_rect().right() <= width + 1.,
                            "mini {width}: {:?}",
                            ui.min_rect()
                        );
                        assert!(ui.min_rect().height() < 100.);
                    });
                    egui::CentralPanel::default().show(ctx, |ui| {
                        page.now(ui);
                        assert!(
                            ui.min_rect().right() <= width + 1.,
                            "player {width}: {:?}",
                            ui.min_rect()
                        );
                    });
                },
            );
        }
    }
}

#[test]
fn rail_click_and_drag_clamp_to_the_visible_range() {
    let ctx = egui::Context::default();
    let mut volume = 65.0;
    let mut rect = egui::Rect::NOTHING;
    let mut frame = |events: Vec<egui::Event>| {
        let _ = ctx.run(
            egui::RawInput {
                events,
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    rect = rail(ui, "音量", &mut volume, 100., 200.).rect;
                });
            },
        );
        (rect, volume.round() as u64)
    };
    let (r, _) = frame(vec![]);
    let point = r.center() + vec2(0., 8.);
    let button = |pos, pressed| egui::Event::PointerButton {
        pos,
        button: egui::PointerButton::Primary,
        pressed,
        modifiers: Default::default(),
    };
    frame(vec![egui::Event::PointerMoved(point), button(point, true)]);
    assert_eq!(frame(vec![button(point, false)]).1, 50);
    frame(vec![button(point, true)]);
    let end = point + vec2(122., 0.);
    assert_eq!(frame(vec![egui::Event::PointerMoved(end)]).1, 100);
    let start = point - vec2(121., 0.);
    assert_eq!(frame(vec![egui::Event::PointerMoved(start)]).1, 0);
    frame(vec![button(start, false)]);
}
