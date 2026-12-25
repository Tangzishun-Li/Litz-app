use super::{library::clock, tasks::Pick, views::*, *};
use egui::{pos2, vec2, Align, Color32, Label, Layout, RichText, ScrollArea, Sense, Ui};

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
        paint.circle_filled(
            rect.center(),
            edge * 0.49,
            if hit.hovered() {
                Color32::from_rgb(20, 130, 110)
            } else {
                Color32::from_rgb(23, 43, 63)
            },
        );
        Color32::from_rgb(131, 220, 195)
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
    hit.on_hover_text(label).clicked()
}

impl Music {
    fn transport(&mut self, ui: &mut Ui, mini: bool) {
        let step = if mini { 31. } else { 40. };
        if icon(ui, Glyph::Previous, step) {
            self.advance(true, false);
        }
        let state = if self.running() {
            Glyph::Pause
        } else {
            Glyph::Play
        };
        if icon(ui, state, if mini { 40. } else { 53. }) {
            self.toggle();
        }
        if icon(ui, Glyph::Next, step) {
            self.advance(false, false);
        }
    }
    pub(super) fn gain(&mut self, ui: &mut Ui) {
        let color = accent(ui);
        ui.visuals_mut().selection.bg_fill = color;
        ui.spacing_mut().slider_width = 88.;
        if ui
            .add(
                egui::Slider::new(&mut self.db.volume, 0.0..=1.0)
                    .show_value(false)
                    .trailing_fill(true),
            )
            .on_hover_text(format!("音量 {:.0}%", self.db.volume * 100.))
            .changed()
        {
            if let Some(p) = self.player.as_ref() {
                p.volume(self.db.volume);
            }
            self.dirty = true;
        }
    }
    fn progress(&mut self, ui: &mut Ui, duration: u64) {
        let mut position = self.drag_ms.unwrap_or(self.db.queue.ms);
        ui.horizontal(|ui| {
            // Reserve both clocks so dragging does not move the seek target.
            let clock_width = if duration.max(position) >= 3_600_000 {
                67.
            } else {
                44.
            };
            let length =
                (ui.available_width() - 2. * (clock_width + ui.spacing().item_spacing.x)).max(32.);
            let color = accent(ui);
            ui.visuals_mut().selection.bg_fill = color;
            let time = |ui: &mut Ui, value: String| {
                ui.add_sized(
                    vec2(clock_width, 18.),
                    Label::new(RichText::new(value).size(13.)).truncate(),
                );
            };
            time(ui, clock(position));
            ui.spacing_mut().slider_width = length;
            let hit = ui.add_enabled(
                duration > 0,
                egui::Slider::new(&mut position, 0..=duration.max(1))
                    .show_value(false)
                    .trailing_fill(true)
                    .step_by(1.0),
            );
            let commit = hit.drag_stopped() || hit.changed() && !hit.dragged();
            if hit.dragged() {
                self.drag_ms = Some(position);
            }
            if commit {
                self.drag_ms = None;
                self.seek(position);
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

    pub fn mini(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        // The full player already owns a set of controls. The shell draws
        // mini before the current page, so leaving it clears this on next pass.
        if std::mem::take(&mut self.player_page) {
            return;
        }
        if self.db.hidden || self.player.is_none() {
            return;
        }
        let Some(t) = self.db.current().cloned() else {
            return;
        };
        let line = ui.visuals().widgets.noninteractive.bg_stroke;
        let top = ui.max_rect().top();
        ui.painter().hline(ui.max_rect().x_range(), top + 0.5, line);
        egui::Frame::new()
            .inner_margin(egui::Margin::symmetric(16, 8))
            .show(ui, |ui| {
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
                            self.tell("音乐继续播放，可在音乐页恢复播放条");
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
                RichText::new(format!("队列 {}", self.db.queue.slots.len()))
                    .color(accent(ui))
                    .strong(),
            )
            .fill(soft(ui))
            .corner_radius(16),
        )
        .clicked()
    }

    fn volume_control(&mut self, ui: &mut Ui) {
        // Keep the volume axis left-to-right even in the trailing controls.
        ui.allocate_ui_with_layout(
            vec2(134., 32.),
            Layout::left_to_right(Align::Center),
            |ui| {
                ui.label(RichText::new("音量").size(13.));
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

    pub(super) fn now(&mut self, ui: &mut Ui) {
        let Some(t) = self.db.current().cloned() else {
            ui.label("播放队列还是空的");
            if primary(ui, "回到音乐").clicked() {
                self.go(Tab::Home);
            }
            return;
        };
        let status = match self.player.as_ref() {
            Some(p) if p.paused() => "已暂停",
            Some(p) if p.waiting() => "正在缓冲",
            Some(_) => "正在播放",
            None => "等待播放",
        };
        let narrow = ui.available_width() < 570.;
        if !self.focus_words {
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new(&t.title).size(21.).strong());
                self.star(ui, &t);
                self.track_menu(ui, &t, None);
                if ui.add(filter_button(ui, "歌曲详情与离线", true)).clicked() {
                    self.panel = Some(details::Panel::Song(t.id.clone()));
                }
                muted(ui, format!("{}  ·  {status}", t.label()));
            });
            muted(ui, t.byline());
        }
        let remaining = (ui.available_height() - if narrow { 172. } else { 133. }).max(127.);
        if narrow || self.focus_words {
            self.lyrics(ui, &t, remaining);
        } else {
            ui.allocate_ui_with_layout(
                vec2(ui.available_width(), remaining),
                Layout::left_to_right(Align::Center),
                |ui| {
                    let size = (ui.available_width() * 0.38).min(remaining - 8.).min(430.);
                    if self.cover(ui, &t, size).on_hover_text("专注歌词").clicked() {
                        self.focus_words = true;
                    }
                    ui.add_space(11.);
                    ui.allocate_ui_with_layout(
                        vec2(ui.available_width(), remaining),
                        Layout::top_down(Align::Min),
                        |ui| {
                            self.lyrics(ui, &t, remaining);
                        },
                    );
                },
            );
        }
        self.progress(ui, t.duration);
        let width = ui.available_width();
        if width < 670. {
            ui.horizontal_wrapped(|ui| {
                self.transport(ui, false);
                self.mode_menu(ui);
                if self.queue_button(ui) {
                    self.go(Tab::Queue);
                }
                self.timer_menu(ui);
                self.play_options(ui, true);
            });
        } else {
            ui.spacing_mut().item_spacing.x = 8.;
            let side = (width - 165.) * 0.5;
            ui.allocate_ui_with_layout(
                vec2(width, 53.),
                Layout::left_to_right(Align::Center),
                |ui| {
                    ui.allocate_ui_with_layout(
                        vec2(side, 53.),
                        Layout::left_to_right(Align::Center),
                        |ui| {
                            ui.set_width(side);
                            self.mode_menu(ui);
                            if self.queue_button(ui) {
                                self.go(Tab::Queue);
                            }
                        },
                    );
                    self.transport(ui, false);
                    ui.allocate_ui_with_layout(
                        vec2(side, 53.),
                        Layout::right_to_left(Align::Center),
                        |ui| {
                            self.play_options(ui, side < 365.);
                            self.timer_menu(ui);
                            if side >= 365. {
                                self.volume_control(ui);
                            }
                        },
                    );
                },
            );
        }
    }

    fn play_options(&mut self, ui: &mut Ui, narrow: bool) {
        ui.menu_button("播放选项", |ui| {
            if ui.button("播放与网络设置").clicked() {
                self.panel = Some(details::Panel::Preferences);
                ui.close_menu();
            }
            if narrow {
                ui.horizontal(|ui| {
                    ui.label("音量");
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
        });
    }

    fn lyrics(&mut self, ui: &mut Ui, t: &Track, height: f32) {
        self.words
            .load(t, self.db.stats.get(&t.id), self.remote.profile.as_ref());
        let mut offset = self
            .db
            .stats
            .get(&t.id)
            .map_or(0, |s| s.lyrics_offset)
            .clamp(-120000, 120000);
        ui.horizontal_wrapped(|ui| {
            if link(
                ui,
                if self.focus_words {
                    "退出专注"
                } else {
                    "专注歌词"
                },
            )
            .clicked()
            {
                self.focus_words = !self.focus_words;
            }
            if !self.follow && link(ui, "回到当前行").clicked() {
                self.follow = true;
            }
            ui.menu_button("歌词设置", |ui| {
                muted(ui, format!("校准 {:+.1} 秒", offset as f64 / 1000.));
                ui.horizontal(|ui| {
                    for (label, delta) in [("提前 0.1", 100), ("延后 0.1", -100), ("重置", 0)]
                    {
                        if ui.button(label).clicked() {
                            offset = if delta == 0 {
                                0
                            } else {
                                (offset + delta).clamp(-120_000, 120_000)
                            };
                            self.db.stats.entry(t.id.clone()).or_default().lyrics_offset = offset;
                            self.dirty = true;
                        }
                    }
                });
                if ui.button("重新加载").clicked() {
                    self.words = Default::default();
                    ui.close_menu();
                }
                if ui.button("使用本地歌词").clicked() {
                    self.tasks.open(Pick::Words(t.id.clone()));
                    ui.close_menu();
                }
            });
        });
        let height = (height - 46.).max(76.);
        if self.words.lines.is_empty() {
            if self.words.busy() {
                ui.ctx().request_repaint_after(Duration::from_millis(75));
            }
            ui.allocate_ui_with_layout(
                vec2(ui.available_width(), height),
                Layout::top_down(Align::Center),
                |ui| {
                    ui.add_space(height * 0.32);
                    muted(ui, self.words.status());
                    if !self.words.busy() && link(ui, "选择歌词").clicked() {
                        self.tasks.open(Pick::Words(t.id.clone()));
                    }
                },
            );
            return;
        }
        let pos = self.drag_ms.unwrap_or(self.db.queue.ms);
        let current = lyrics::current(&self.words.lines, pos, offset);
        let mut seek = None;
        // Keep translations intact. Scroll to the active block unless the
        // user chose to explore other verses with the wheel or touchpad.
        let area = ScrollArea::vertical()
            .id_salt(("music.words", &t.id))
            .max_height(height)
            .min_scrolled_height(height)
            .auto_shrink([false, false])
            .show(ui, |ui| {
                for (i, row) in self.words.lines.iter().enumerate() {
                    let active = Some(i) == current;
                    let font = if self.focus_words { 25. } else { 20. };
                    let text = RichText::new(&row.words).size(font);
                    let text = if active {
                        text.strong().color(accent(ui))
                    } else if row.ms.is_some() {
                        text.weak()
                    } else {
                        text
                    };
                    let label = ui.add(Label::new(text).wrap().sense(if row.ms.is_some() {
                        Sense::click()
                    } else {
                        Sense::hover()
                    }));
                    if active && self.follow {
                        label.scroll_to_me(Some(Align::Center));
                    }
                    if label.clicked() {
                        seek = row.ms.map(|value| value.saturating_add_signed(-offset));
                    }
                    ui.add_space(if self.focus_words { 12. } else { 8. });
                }
            });
        if ui.rect_contains_pointer(area.inner_rect)
            && ui.input(|i| i.raw_scroll_delta.y.abs() > 0. || i.pointer.is_decidedly_dragging())
        {
            self.follow = false;
        }
        if let Some(ms) = seek {
            self.seek(ms);
        }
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
