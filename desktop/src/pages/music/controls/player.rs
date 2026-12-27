//! One transport for the cover, lyrics and the in-place queue.
use super::*;
use egui::{CursorIcon, Key, Rect, UiBuilder, Vec2};
use songbook::secondary;

fn section_ui(ui: &mut Ui, id: &str, rect: Rect, layout: Layout) -> Ui {
    let mut child = ui.new_child(UiBuilder::new().id_salt(id).max_rect(rect).layout(layout));
    child.spacing_mut().item_spacing = vec2(6., 4.);
    child.spacing_mut().button_padding = vec2(8., 5.);
    child.visuals_mut().widgets.inactive.weak_bg_fill = Color32::TRANSPARENT;
    child.visuals_mut().widgets.inactive.bg_stroke = egui::Stroke::NONE;
    child
}

impl Music {
    pub(in crate::pages::music) fn now(&mut self, ui: &mut Ui) {
        let Some(t) = self.current_track().cloned() else {
            ui.vertical_centered(|ui| {
                ui.add_space(ui.available_height() * 0.36);
                ui.heading("播放队列还是空的");
                if primary(ui, "回到音乐").clicked() {
                    self.go(Tab::Home);
                }
            });
            return;
        };
        self.player_keys(ui, t.duration);
        let space = ui.available_size();
        let (stage, _) = ui.allocate_exact_size(space, Sense::hover());
        let dense = stage.width() < 600. || stage.height() < 400.;
        let inset = if dense { 12. } else { 22. };
        let footer = if dense { 88. } else { 100. };
        let tint = if ui.visuals().dark_mode {
            Color32::from_rgb(23, 52, 60)
        } else {
            Color32::from_rgb(227, 245, 240)
        };
        landing::gradient(ui.painter(), stage, 12., tint, ui.visuals().window_fill);
        let inner = stage.shrink2(vec2(inset, if dense { 6. } else { 14. }));
        let head = Rect::from_min_size(inner.min, vec2(inner.width(), 34.));
        let mut header = section_ui(ui, "now.header", head, Layout::left_to_right(Align::Center));
        self.player_header(&mut header, &t);
        let mut body = inner;
        body.min.y = head.bottom() + if dense { 4. } else { 10. };
        body.max.y = (stage.bottom() - footer - if dense { 6. } else { 18. }).max(body.top() + 1.);
        let focus = self.pane == PlayerPane::Focus;
        let compact = body.width() < 592. || body.height() < 288.;
        // On larger monitors the queue can stay beside the lyrics. Do not
        // create two queue views or reset its scroll anchor on a resize.
        let alongside = self.pane == PlayerPane::Queue && body.width() >= 970. && !compact;
        let mut queue = body;
        if alongside {
            queue.min.x = queue.right() - (body.width() * 0.28).clamp(270., 406.);
            body.max.x = queue.left() - 16.;
        }
        if !focus && compact {
            let h = if dense { 50. } else { 64. };
            let info = Rect::from_min_size(body.min, vec2(body.width(), h));
            self.track_info(ui, &t, info, true);
            body.min.y = (info.bottom() + if dense { 5. } else { 12. }).min(body.bottom());
        } else if !focus {
            let left = (body.width() * 0.45).min(556.);
            let side = (left * 0.80).min(body.height() - 94.).min(432.).floor();
            let center = pos2(body.left() + left * 0.5, body.center().y);
            let cover = Rect::from_center_size(center - vec2(side * 0.10, 42.), Vec2::splat(side));
            // A real jacket always occupies the full square. The record
            // peeks out behind it, without covering the art or the lyrics.
            let vinyl = cover.center() + vec2(side * 0.22, 0.);
            landing::disc(ui.painter(), vinyl, side * 0.96);
            let mut album = section_ui(ui, "now.album", cover, Layout::top_down(Align::Min));
            let shadow = egui::Shadow {
                offset: [0, 10],
                blur: 28,
                spread: 0,
                color: Color32::from_black_alpha(if ui.visuals().dark_mode { 86 } else { 39 }),
            };
            album.painter().add(shadow.as_shape(cover, 12));
            self.album_button(&mut album, &t, side);
            let edge = Rect::from_min_max(
                cover.right_top() + vec2(0., side * 0.10),
                cover.right_bottom() + vec2(side * 0.20, -side * 0.10),
            );
            let disc = ui.interact(edge, ui.id().with("now.vinyl"), Sense::click());
            disc.widget_info(|| {
                egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), "专注歌词")
            });
            if disc.hovered() || disc.has_focus() {
                ui.painter().rect_stroke(
                    cover.expand(2.),
                    12,
                    (1.7, accent(ui)),
                    egui::StrokeKind::Inside,
                );
            }
            if disc
                .on_hover_cursor(CursorIcon::PointingHand)
                .on_hover_text("专注歌词")
                .clicked()
            {
                self.pane = PlayerPane::Focus;
            }
            let info = Rect::from_center_size(
                pos2(center.x, cover.bottom() + 50.),
                vec2(side.max(left.min(280.)), 66.),
            );
            self.track_info(ui, &t, info, false);
            body.min.x += left + 8.;
        }
        if body.height() > 1. {
            let mut pane = section_ui(ui, "now.pane", body, Layout::top_down(Align::Min));
            pane.shrink_clip_rect(body);
            if self.pane != PlayerPane::Queue || alongside {
                self.lyrics(&mut pane, &t);
            }
            if self.pane == PlayerPane::Queue {
                self.queue_panel(ui, if alongside { queue } else { body });
            }
        }
        let mut controls = stage;
        controls.min.y = stage.bottom() - footer;
        self.player_bar(ui, controls, t.duration, dense);
        ui.painter().rect_stroke(
            stage,
            12,
            ui.visuals().window_stroke,
            egui::StrokeKind::Inside,
        );
    }

    fn player_header(&mut self, ui: &mut Ui, t: &Track) {
        if ui.available_width() >= 578. {
            if link(ui, "返回").on_hover_text("返回上一级  Esc").clicked() {
                self.back();
            }
            ui.add_space(6.);
        }
        let status = match self.player.as_ref() {
            Some(p) if p.paused() => "已暂停",
            Some(p) if p.waiting() => "正在缓冲",
            Some(_) => "正在播放",
            None => "等待播放",
        };
        let (eq, _) = ui.allocate_exact_size(vec2(21., 22.), Sense::hover());
        for (i, half) in [3., 7., 5., 8., 3.].into_iter().enumerate() {
            let c = eq.center() + vec2((i as f32 - 2.) * 4., 0.);
            ui.painter().rect_filled(
                Rect::from_center_size(c, vec2(2.4, half * 2.)),
                1,
                accent(ui),
            );
        }
        let small = ui.available_width() < 440.;
        if self.pane == PlayerPane::Focus {
            let reserved = if self.follow { 176. } else { 278. };
            let width = ui.available_width() - reserved;
            if width > 48. {
                ui.allocate_ui_with_layout(
                    vec2(width.min(400.), 30.),
                    Layout::left_to_right(Align::Center),
                    |ui| {
                        ui.add(Label::new(RichText::new(&t.title).strong().size(17.)).truncate())
                            .on_hover_text(&t.title);
                    },
                );
            }
        } else if !small || self.follow || self.pane == PlayerPane::Queue {
            ui.label(RichText::new(status).color(accent(ui)).size(15.).strong());
            if !small {
                let info = self.player.as_ref().and_then(Player::quality);
                let caption = match info {
                    Some(q) => format!("·  {}  ·  {q}", t.label()),
                    None => format!("·  {}", t.label()),
                };
                let w =
                    (ui.available_width() - if self.follow { 190. } else { 300. }).clamp(60., 450.);
                ui.allocate_ui_with_layout(
                    vec2(w, 24.),
                    Layout::left_to_right(Align::Center),
                    |ui| {
                        ui.add(
                            Label::new(RichText::new(&caption).size(14.).color(secondary(ui)))
                                .truncate(),
                        )
                        .on_hover_text(caption);
                    },
                );
            }
        }
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            if self.pane == PlayerPane::Queue {
                if link(ui, "返回歌词").clicked() {
                    self.pane = PlayerPane::Lyrics;
                }
                if ui.button("管理队列").clicked() {
                    self.go(Tab::Queue);
                }
                if !self.follow && ui.available_width() >= 118. && link(ui, "回到当前行").clicked()
                {
                    self.follow = true;
                }
            } else {
                self.lyric_settings(ui, t);
                let focus = self.pane == PlayerPane::Focus;
                if ui
                    .button(if focus {
                        "退出专注"
                    } else {
                        "专注歌词"
                    })
                    .clicked()
                {
                    self.pane = if focus {
                        PlayerPane::Lyrics
                    } else {
                        PlayerPane::Focus
                    };
                }
                if !self.follow && link(ui, "回到当前行").clicked() {
                    self.follow = true;
                }
            }
        });
    }

    fn album_button(&mut self, ui: &mut Ui, t: &Track, size: f32) {
        let hint = "专注歌词";
        let hit = self
            .cover(ui, t, size)
            .on_hover_cursor(CursorIcon::PointingHand)
            .on_hover_text(hint);
        hit.widget_info(|| egui::WidgetInfo::labeled(egui::WidgetType::Button, true, hint));
        if hit.hovered() || hit.has_focus() {
            ui.painter().rect_stroke(
                hit.rect.expand(2.),
                12,
                (1.7, accent(ui)),
                egui::StrokeKind::Inside,
            );
        }
        if hit.clicked() {
            self.pane = PlayerPane::Focus;
        }
    }

    fn track_info(&mut self, ui: &mut Ui, t: &Track, rect: Rect, compact: bool) {
        let mut info = section_ui(ui, "now.track", rect, Layout::left_to_right(Align::Center));
        info.spacing_mut().item_spacing.x = 4.;
        if compact {
            self.album_button(&mut info, t, rect.height());
            info.add_space(6.);
        }
        let available = info.available_rect_before_wrap();
        let mut actions = section_ui(
            &mut info,
            "actions",
            available,
            Layout::right_to_left(Align::Center),
        );
        actions.spacing_mut().item_spacing.x = 0.;
        if matches!(t.source, Source::Online) {
            if link(&mut actions, "切换版本").clicked() {
                self.push_panel(details::Panel::Browse(
                    details::Group::Version,
                    t.title.clone(),
                    t.artist.clone(),
                ));
            }
        } else {
            self.track_menu(&mut actions, t, None);
            self.star(&mut actions, t);
        }
        let mut text = available;
        text.max.x = (actions.min_rect().left() - 6.).max(text.left() + 1.);
        let mut labels = section_ui(&mut info, "title", text, Layout::top_down(Align::Min));
        labels.spacing_mut().item_spacing.y = if compact { 1. } else { 5. };
        if labels
            .add(
                Label::new(
                    RichText::new(&t.title)
                        .size(if compact { 20. } else { 28. })
                        .strong(),
                )
                .truncate()
                .sense(Sense::click()),
            )
            .on_hover_cursor(CursorIcon::PointingHand)
            .on_hover_text(format!("{} · 歌曲详情与离线", t.title))
            .clicked()
        {
            if matches!(t.source, Source::Online) {
                if let Some(s) = &self.online {
                    self.push_panel(details::Panel::Stream(s.song()));
                }
            } else {
                self.push_panel(details::Panel::Song(t.id.clone()));
            }
        }
        labels
            .add(
                Label::new(
                    RichText::new(t.byline())
                        .color(secondary(&labels))
                        .size(if compact { 14. } else { 16. }),
                )
                .truncate(),
            )
            .on_hover_text(t.byline());
    }

    fn player_keys(&mut self, ui: &Ui, duration: u64) {
        let ctx = ui.ctx();
        if !ui.is_enabled()
            || self.drag_ms.is_some()
            || ctx.wants_keyboard_input()
            || ctx.memory(|m| {
                m.any_popup_open()
                    || m.top_modal_layer().is_some()
                    || m.layer_ids()
                        .any(|id| id.order == egui::Order::Foreground && m.areas().is_visible(&id))
            })
            || ctx.is_context_menu_open()
            || ctx.dragged_id().is_some()
        {
            return;
        }
        let pressed = |key| {
            ctx.input_mut(|i| i.modifiers.is_none() && i.consume_key(egui::Modifiers::NONE, key))
        };
        if ctx.input(|i| {
            i.events.iter().any(|e| {
                matches!(
                    e,
                    egui::Event::Key {
                        key: Key::Space,
                        pressed: true,
                        repeat: false,
                        ..
                    }
                )
            })
        }) && pressed(Key::Space)
        {
            self.toggle();
        }
        if duration > 0 {
            if pressed(Key::ArrowLeft) {
                self.seek(self.active_queue().ms.saturating_sub(5000));
            }
            if pressed(Key::ArrowRight) {
                self.seek(self.active_queue().ms.saturating_add(5000));
            }
        }
    }

    fn queue_panel(&mut self, ui: &mut Ui, rect: Rect) {
        let mut pane = section_ui(ui, "now.playlist", rect, Layout::top_down(Align::Min));
        pane.shrink_clip_rect(rect);
        pane.painter()
            .rect_filled(rect, 10, ui.visuals().window_fill);
        pane.painter().rect_stroke(
            rect,
            10,
            ui.visuals().window_stroke,
            egui::StrokeKind::Inside,
        );
        let inset = rect.shrink(7.);
        let mut inner = section_ui(&mut pane, "items", inset, Layout::top_down(Align::Min));
        if rect.height() >= 176. {
            inner.horizontal(|ui| {
                ui.add_space(8.);
                ui.label(RichText::new("播放队列").strong().size(16.));
                let queue = self.active_queue();
                muted(
                    ui,
                    format!("{} / {} 首", queue.index + 1, queue.slots.len()),
                );
            });
            inner.separator();
        }
        self.inline_queue(&mut inner);
    }

    fn inline_queue(&mut self, ui: &mut Ui) {
        let index = self.active_queue().index;
        let n = self.active_queue().slots.len();
        let row = 50.;
        let step = row + ui.spacing().item_spacing.y;
        let salt = ("now.queue", self.view.value());
        let mut list = crate::scroll::vertical()
            .min_scrolled_height(0.)
            .id_salt(salt)
            .auto_shrink([false, false]);
        // Recenter only on opening or changing tracks; leave manual browsing alone.
        if self.queue_anchor.replace(index) != Some(index) {
            list = list.vertical_scroll_offset(
                ((index as f32 + 0.5) * step - ui.available_height() / 2.).max(0.),
            );
        }
        let mut selected = None;
        list.show_rows(ui, row, n, |ui, range| {
            for i in range {
                let track = if let Some(s) = &self.online {
                    s.row_track(i)
                } else {
                    self.db.tracks.get(&self.db.queue.slots[i].track).cloned()
                };
                let Some(track) = track else {
                    continue;
                };
                let (r, hit) =
                    ui.allocate_exact_size(vec2(ui.available_width(), row), Sense::click());
                let current = i == index;
                hit.widget_info(|| {
                    egui::WidgetInfo::labeled(egui::WidgetType::Button, true, &track.title)
                });
                let ink = if current {
                    accent(ui)
                } else {
                    ui.visuals().text_color()
                };
                let p = ui.painter_at(r);
                songbook::row_background(
                    ui,
                    &p,
                    r,
                    i,
                    hit.hovered() || hit.has_focus(),
                    current,
                    50.,
                );
                let small = egui::FontId::proportional(13.);
                p.text(
                    r.left_center() + vec2(25., 0.),
                    egui::Align2::CENTER_CENTER,
                    (i + 1).to_string(),
                    small.clone(),
                    if current { ink } else { secondary(ui) },
                );
                p.text(
                    r.right_center() - vec2(12., 0.),
                    egui::Align2::RIGHT_CENTER,
                    clock(track.duration),
                    small,
                    secondary(ui),
                );
                let width = r.width() - 120.;
                songbook::line(
                    &p,
                    r.left_center() + vec2(50., -10.),
                    width,
                    16.,
                    ink,
                    &track.title,
                );
                songbook::line(
                    &p,
                    r.left_center() + vec2(50., 11.),
                    width,
                    13.,
                    secondary(ui),
                    &track.byline(),
                );
                let hint = if current && self.running() {
                    "暂停"
                } else {
                    "播放"
                };
                if hit
                    .on_hover_cursor(CursorIcon::PointingHand)
                    .on_hover_text(format!("{hint} · {}", track.title))
                    .clicked()
                {
                    selected = Some(i);
                }
            }
        });
        if let Some(i) = selected {
            if i == index {
                self.toggle();
            } else if let Some(s) = &mut self.online {
                if s.queue.select(i) {
                    self.start_online(false);
                }
            } else if self.db.queue.select(i) {
                self.start();
                self.changed("queue");
            }
        }
    }

    fn lyrics(&mut self, ui: &mut Ui, t: &Track) {
        let online = matches!(t.source, Source::Online);
        if online {
            if let Some(s) = self
                .online
                .as_ref()
                .filter(|_| self.player.as_ref().is_some_and(Player::ready))
            {
                self.words.online(&t.id, s.request(self.db.music_ipv4));
            }
        } else {
            self.words
                .load(t, self.db.stats.get(&t.id), self.remote.profile.as_ref());
        }
        let bounds = ui.available_rect_before_wrap();
        let height = bounds.height();
        if self.words.lines.is_empty() {
            self.follow = true;
            if self.words.busy() {
                ui.ctx().request_repaint_after(Duration::from_millis(75));
            }
            ui.vertical_centered(|ui| {
                ui.add_space((height / 2. - 32.).max(0.));
                ui.label(
                    RichText::new(if online && !self.words.busy() {
                        self.words.error.unwrap_or("暂无在线歌词")
                    } else {
                        self.words.status()
                    })
                    .size(15.)
                    .color(secondary(ui)),
                );
                if !online && !self.words.busy() && link(ui, "选择歌词").clicked() {
                    self.tasks.open(Pick::Words(t.id.clone()));
                }
            });
            return;
        }
        let offset = self
            .db
            .stats
            .get(&t.id)
            .map_or(0, |s| s.lyrics_offset)
            .clamp(-120_000, 120_000);
        let offset = if online {
            self.online.as_ref().map_or(0, |s| s.offset)
        } else {
            offset
        };
        let pos = self.drag_ms.unwrap_or(self.active_queue().ms);
        let current = lyrics::current(&self.words.lines, pos, offset);
        let timed = self.words.lines[0].ms.is_some();
        let focus = self.pane == PlayerPane::Focus;
        let size = if focus {
            (height / 14.).clamp(19., 26.)
        } else if height < 240. {
            17.
        } else if bounds.width() < 390. {
            19.
        } else {
            22.
        };
        let size = (size + self.db.lyric_size.clamp(16, 32) as f32 - 21.).max(14.);
        if !timed {
            self.follow = true;
        }
        if timed
            && ui.rect_contains_pointer(bounds)
            && (ui.input(|i| i.raw_scroll_delta.y != 0.)
                || ui.ctx().dragged_id().is_some()
                    && ui.input(|i| i.pointer.press_origin().is_some_and(|p| bounds.contains(p))))
        {
            self.follow = false;
        }
        let mut seek = None;
        crate::scroll::vertical()
            .id_salt(("music.words", &t.id))
            .min_scrolled_height(0.)
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.with_layout(Layout::top_down(Align::Center), |ui| {
                    let pad = if timed {
                        (height * 0.5 - size).max(0.)
                    } else {
                        0.
                    };
                    ui.add_space(pad);
                    ui.spacing_mut().item_spacing.y = if height < 240. { 10. } else { 24. };
                    for (i, line) in self.words.lines.iter().enumerate() {
                        let active = current == Some(i);
                        let mut text = RichText::new(&line.words).size(size);
                        if active {
                            text = text
                                .size(size + if height < 200. { 3. } else { 6. })
                                .strong()
                                .color(accent(ui));
                        } else if timed {
                            let distance = current.map_or(0, |at| i.abs_diff(at));
                            let mut alpha = 1.;
                            if self.follow {
                                alpha -= (distance.saturating_sub(1) as f32 * 0.115).min(0.42);
                                // Fade partial rows at the edges, never a wrapped translation.
                                if !line.words.contains('\n')
                                    && line.words.chars().count() as f32 * size < bounds.width()
                                {
                                    let y = ui.next_widget_position().y + size * 0.56;
                                    let edge = (y - bounds.top()).min(bounds.bottom() - y);
                                    alpha *= (edge / size).clamp(0., 1.);
                                }
                            }
                            text = text.color(secondary(ui).gamma_multiply(alpha));
                        }
                        let hit = ui.add(Label::new(text).wrap().halign(Align::Center).sense(
                            if timed {
                                Sense::click()
                            } else {
                                Sense::hover()
                            },
                        ));
                        if self.follow && timed && current.unwrap_or(0) == i {
                            hit.scroll_to_me(Some(Align::Center));
                        }
                        if let Some(ms) = line.ms {
                            if hit.clicked() || hit.hovered() {
                                let ms = ms.saturating_add_signed(-offset);
                                if hit.clicked() {
                                    seek = Some(ms);
                                } else {
                                    hit.on_hover_cursor(CursorIcon::PointingHand)
                                        .on_hover_text_at_pointer(format!("跳至 {}", clock(ms)));
                                }
                            }
                        }
                    }
                    ui.add_space(pad);
                });
            });
        if let Some(ms) = seek {
            self.seek(ms);
        }
    }

    fn player_bar(&mut self, ui: &mut Ui, rect: Rect, duration: u64, dense: bool) {
        let corners = egui::CornerRadius {
            nw: 0,
            ne: 0,
            sw: 12,
            se: 12,
        };
        ui.painter()
            .rect_filled(rect, corners, ui.visuals().window_fill);
        ui.painter().line_segment(
            [rect.left_top(), rect.right_top()],
            ui.visuals().window_stroke,
        );
        let inner = rect.shrink2(vec2(if dense { 10. } else { 24. }, 0.));
        let seek_rect = Rect::from_min_size(
            inner.min + vec2(0., if dense { 1. } else { 7. }),
            vec2(inner.width(), 28.),
        );
        let mut progress = section_ui(ui, "now.progress", seek_rect, Layout::top_down(Align::Min));
        self.progress(&mut progress, duration);
        let y = rect.center().y + if dense { 11. } else { 13. };
        let middle = Rect::from_center_size(
            pos2(rect.center().x, y),
            vec2(if dense { 145. } else { 161. }, 55.),
        );
        let mut transport = section_ui(
            ui,
            "now.transport",
            middle,
            Layout::left_to_right(Align::Center),
        );
        transport.spacing_mut().item_spacing.x = if dense { 3. } else { 11. };
        self.transport(&mut transport, false);
        let left = Rect::from_min_max(pos2(inner.left(), y - 18.), pos2(middle.left(), y + 18.));
        let mut leading = section_ui(ui, "now.left", left, Layout::left_to_right(Align::Center));
        let width = left.width();
        let selected = self.pane == PlayerPane::Queue;
        if queue_button(
            &mut leading,
            width,
            self.active_queue().slots.len(),
            selected,
        ) {
            self.queue_anchor = None;
            self.pane = if selected {
                PlayerPane::Lyrics
            } else {
                PlayerPane::Queue
            };
        }
        if width >= TOOLS_WIDTH {
            self.mode_menu(&mut leading);
        }
        let right = Rect::from_min_max(pos2(middle.right(), y - 18.), pos2(inner.right(), y + 18.));
        let mut trailing = section_ui(ui, "now.right", right, Layout::right_to_left(Align::Center));
        self.play_options(&mut trailing, width);
        if width >= TOOLS_WIDTH {
            self.timer_menu(&mut trailing);
        }
        if width >= VOLUME_WIDTH {
            self.volume_control(&mut trailing);
        }
    }
}

fn queue_button(ui: &mut Ui, space: f32, n: usize, selected: bool) -> bool {
    let title = format!("队列 {n}");
    let label = if space < 120. { "队列" } else { &title };
    let font = egui::FontId::proportional(15.);
    let ink = if selected {
        accent(ui)
    } else {
        ui.visuals().text_color()
    };
    let text = ui.painter().layout_no_wrap(label.to_string(), font, ink);
    let (r, hit) = ui.allocate_exact_size(vec2(text.size().x + 40., 34.), Sense::click());
    hit.widget_info(|| {
        egui::WidgetInfo::selected(egui::WidgetType::SelectableLabel, true, selected, &title)
    });
    let p = ui.painter();
    if selected || hit.hovered() || hit.has_focus() {
        p.rect_filled(r, 10, soft(ui));
    }
    let c = r.left_center() + vec2(16., 0.);
    for dy in [-5., 0., 5.] {
        p.line_segment(
            [
                c + vec2(-8., dy),
                c + vec2(if dy < 0. { 8. } else { 1. }, dy),
            ],
            (1.6, ink),
        );
    }
    p.add(egui::Shape::convex_polygon(
        vec![c + vec2(4., -1.), c + vec2(10., 2.5), c + vec2(4., 6.)],
        ink,
        egui::Stroke::NONE,
    ));
    p.galley(r.left_center() + vec2(32., -text.size().y / 2.), text, ink);
    hit.on_hover_cursor(CursorIcon::PointingHand)
        .on_hover_text("切换歌词和播放队列")
        .clicked()
}

#[cfg(test)]
mod tests {
    use super::*;
    use egui::{Event, Modifiers, PointerButton, Pos2, RawInput};

    fn track_page() -> Music {
        let mut page = Music::default();
        let mut t = library::fixture("合成曲目");
        t.source = Source::Local("absent-test-track/file.wav".into());
        page.index_tracks(vec![t.clone()]);
        page.db
            .queue
            .replace(vec![t.id.clone(), t.id], 0, 25_000, &[]);
        page.go(Tab::Player);
        page
    }

    fn draw(ctx: &egui::Context, page: &mut Music, events: Vec<Event>) -> egui::FullOutput {
        ctx.run(
            RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(980., 620.))),
                focused: true,
                events,
                ..Default::default()
            },
            |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| page.now(ui));
            },
        )
    }

    fn mouse(pos: Pos2, pressed: bool) -> Vec<Event> {
        vec![
            Event::PointerMoved(pos),
            Event::PointerButton {
                pos,
                button: PointerButton::Primary,
                pressed,
                modifiers: Modifiers::NONE,
            },
        ]
    }

    fn click(ctx: &egui::Context, page: &mut Music, label: &str) {
        let out = draw(ctx, page, vec![]);
        let pos = out
            .shapes
            .iter()
            .find_map(|s| match &s.shape {
                egui::Shape::Text(t)
                    if t.galley.text() == label
                        && s.clip_rect.intersects(t.visual_bounding_rect()) =>
                {
                    Some(t.visual_bounding_rect().center())
                }
                _ => None,
            })
            .unwrap_or_else(|| panic!("Missing {label}"));
        draw(ctx, page, mouse(pos, true));
        draw(ctx, page, mouse(pos, false));
    }

    #[test]
    fn focus_queue_and_details_do_not_restart_the_current_song() {
        let ctx = egui::Context::default();
        crate::shell::configure(&ctx);
        let mut page = track_page();
        click(&ctx, &mut page, "专注歌词");
        assert!(page.pane == PlayerPane::Focus && page.back());
        click(&ctx, &mut page, "合成曲目");
        assert!(matches!(page.panel, Some(details::Panel::Song(_))) && page.back());
        click(&ctx, &mut page, "队列 2");
        assert!(page.pane == PlayerPane::Queue && page.back());
        assert!(page.tab == Tab::Player && page.pane == PlayerPane::Lyrics);
        assert_eq!(page.db.queue.ms, 25_000);
        assert!(page.player.is_none());
        let ids = page.db.queue.ids();
        click(&ctx, &mut page, "队列 2");
        click(&ctx, &mut page, "2");
        assert_eq!(page.db.queue.ids(), ids);
        assert_eq!(page.db.queue.index, 1);
        assert_eq!(page.db.queue.ms, 0);
    }

    #[test]
    fn scrub_previews_then_commits_and_shortcuts_respect_focus() {
        let ctx = egui::Context::default();
        let mut page = track_page();
        let key = || {
            vec![Event::Key {
                key: Key::ArrowRight,
                pressed: true,
                repeat: false,
                physical_key: None,
                modifiers: Modifiers::NONE,
            }]
        };
        draw(&ctx, &mut page, key());
        assert_eq!(page.db.queue.ms, 30_000);
        ctx.memory_mut(|m| m.request_focus(egui::Id::new("search")));
        draw(&ctx, &mut page, key());
        assert_eq!(page.db.queue.ms, 30_000);
        let out = draw(&ctx, &mut page, vec![]);
        let y = out
            .shapes
            .iter()
            .find_map(|s| match &s.shape {
                egui::Shape::Text(t) if t.galley.text() == "0:30" => {
                    Some(t.visual_bounding_rect().center().y)
                }
                _ => None,
            })
            .unwrap();
        draw(&ctx, &mut page, mouse(pos2(300., y), true));
        draw(&ctx, &mut page, vec![Event::PointerMoved(pos2(490., y))]);
        assert_eq!(page.db.queue.ms, 30_000);
        assert!(page.drag_ms.is_some_and(|ms| ms.abs_diff(95_500) < 500));
        draw(&ctx, &mut page, mouse(pos2(490., y), false));
        assert!(page.db.queue.ms.abs_diff(95_500) < 500);
        assert!(page.drag_ms.is_none() && page.follow && page.player.is_none());
    }
}
