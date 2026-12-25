use super::{library::clock, tasks::Pick, views::*, *};
use egui::{Label, RichText, ScrollArea, Ui};

#[derive(Clone)]
pub(super) enum Panel {
    Song(String),
    Missing(bridge::Song),
    Preferences,
}

impl Music {
    pub(super) fn music_panel(&mut self, ui: &mut Ui) {
        let Some(panel) = self.panel.clone() else {
            return;
        };
        let prefs = matches!(panel, Panel::Preferences);
        let mut back = false;
        ui.horizontal_wrapped(|ui| {
            back = ui.add(filter_button(ui, "返回", true)).clicked();
            ui.label(
                RichText::new(if prefs {
                    "播放与网络设置"
                } else {
                    "歌曲详情与离线"
                })
                .size(23.)
                .strong(),
            );
        });
        if back {
            self.back();
            return;
        }
        ui.add_space(5.);
        ui.spacing_mut().item_spacing.y = 12.;
        ScrollArea::vertical()
            .id_salt(("music.panel", self.view.value(), prefs))
            .auto_shrink([false, false])
            .show(ui, |ui| match panel {
                Panel::Preferences => self.preferences(ui),
                Panel::Song(id) => self.track_details(ui, &id),
                Panel::Missing(song) => self.missing_details(ui, &song),
            });
    }

    fn missing_details(&mut self, ui: &mut Ui, song: &bridge::Song) {
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal(|ui|{
                let (art,_)=ui.allocate_exact_size(egui::Vec2::splat(80.),egui::Sense::hover());
                landing::paper_sleeve(&ui.painter_at(art),art,landing::art_palette(&song.album));
                ui.vertical(|ui|{
                    ui.add(Label::new(RichText::new(&song.title).strong().size(20.)).wrap());
                    ui.add(Label::new(format!("{} · {}",song.artist,song.album)).wrap());
                    muted(ui,clock(song.seconds*1000));
                });
            });
            ui.add_space(8.);
            ui.colored_label(accent(ui),"待匹配");
            ui.label("歌单里只有曲目信息。本机和飞牛曲库中没有找到唯一对应的录音，暂时无法播放或离线保存。");
            ui.horizontal_wrapped(|ui|{
                if primary(ui,"在曲库找版本").clicked(){
                    self.go(Tab::All);
                    self.search=song.title.clone();
                }
                if self.remote.profile.is_some() && link(ui,"在飞牛中搜索").clicked() {
                    self.go(Tab::Nas);
                    self.remote.search=song.title.clone();
                    self.remote.parent=Some(nas::Query::default());
                    self.browse(nas::Query{section:nas::Section::Search(song.title.clone()),index:0});
                }
                if link(ui,"导入本机音乐").clicked(){
                    self.tasks.open(Pick::Files);
                    self.panel=None;
                }
            });
        });
    }

    pub(super) fn track_details(&mut self, ui: &mut Ui, id: &str) {
        let Some(t) = self.db.tracks.get(id).cloned() else {
            self.panel = None;
            return;
        };
        let current = self.db.current().is_some_and(|track| track.id == id);
        let active = current && self.running();
        let mut play = false;
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let narrow = ui.available_width() < 500.;
            let size = if narrow { 78. } else { 152. };
            ui.horizontal(|ui| {
                play = self
                    .cover(ui, &t, size)
                    .on_hover_text(if active { "暂停" } else { "播放" })
                    .clicked();
                ui.add_space(8.);
                ui.vertical(|ui| {
                    ui.set_max_width(ui.available_width());
                    ui.add(Label::new(RichText::new(&t.title).strong().size(22.)).wrap());
                    ui.add(
                        Label::new(if t.artist.is_empty() {
                            "未知歌手"
                        } else {
                            &t.artist
                        })
                        .wrap(),
                    );
                    if !t.album.is_empty() {
                        ui.add(Label::new(RichText::new(&t.album).size(14.).weak()).wrap());
                    }
                    ui.colored_label(
                        accent(ui),
                        format!("{}  ·  {}", t.label(), clock(t.duration)),
                    );
                    if !narrow {
                        play |= self.detail_actions(ui, &t, active);
                    }
                });
            });
            if narrow {
                play |= self.detail_actions(ui, &t, active);
            }
        });
        if play {
            if current {
                self.toggle();
            } else {
                let next = (self.db.queue.index + 1).min(self.db.queue.slots.len());
                if self.db.queue.add(id.to_owned(), true) {
                    self.db.queue.select(next);
                    self.start();
                    self.changed("queue");
                } else {
                    self.tell("播放队列已满");
                }
            }
        }
        if ui.available_width() >= 690. {
            ui.columns(2, |cols| {
                self.offline_card(&mut cols[0], &t);
                self.history_card(&mut cols[1], id);
            });
        } else {
            self.offline_card(ui, &t);
            self.history_card(ui, id);
        }
    }

    fn detail_actions(&mut self, ui: &mut Ui, t: &Track, active: bool) -> bool {
        let mut play = false;
        ui.horizontal_wrapped(|ui| {
            play |= primary(ui, if active { "暂停" } else { "播放" }).clicked();
            self.star(ui, t);
            if ui.add(filter_button(ui, "加入队尾", true)).clicked() {
                if self.db.queue.add(t.id.clone(), false) {
                    self.changed("queue");
                    self.tell("已加入播放队列");
                } else {
                    self.tell("播放队列已满");
                }
            }
            self.track_menu(ui, t, None);
        });
        play
    }

    fn offline_card(&mut self, ui: &mut Ui, t: &Track) {
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.set_min_height(120.);
            ui.label(RichText::new("离线副本").strong().size(18.));
            self.offline_ui(ui, t);
        });
    }

    fn history_card(&mut self, ui: &mut Ui, id: &str) {
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.set_min_height(120.);
            ui.label(RichText::new("听歌记录").strong().size(18.));
            let stats = self.db.stats.get(id);
            ui.label(format!(
                "播放 {} 次     ·     累计 {}",
                stats.map_or(0, |s| s.count),
                clock(stats.map_or(0, |s| s.played))
            ));
            ui.horizontal_wrapped(|ui| {
                if ui.add(filter_button(ui, "选择封面", true)).clicked() {
                    self.tasks.open(Pick::Cover(id.into()));
                }
                if ui.add(filter_button(ui, "选择歌词", true)).clicked() {
                    self.tasks.open(Pick::Words(id.into()));
                }
                if link(ui, "播放设置").clicked() {
                    self.panel = Some(Panel::Preferences);
                }
            });
        });
    }

    fn preferences(&mut self, ui: &mut Ui) {
        if ui.available_width() >= 790. {
            ui.columns(2, |cols| {
                self.playback_settings(&mut cols[0]);
                self.network_settings(&mut cols[1]);
            });
        } else {
            self.playback_settings(ui);
            self.network_settings(ui);
        }
        if let Some(t) = self.db.current().cloned() {
            card(ui).show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal(|ui| {
                    let hit = self.cover(ui, &t, 58.);
                    ui.vertical(|ui| {
                        ui.add(Label::new(RichText::new(&t.title).strong().size(17.)).truncate());
                        if link(ui, "歌曲详情与离线").clicked() || hit.clicked() {
                            self.panel = Some(Panel::Song(t.id));
                        }
                    });
                });
            });
        }
    }

    fn playback_settings(&mut self, ui: &mut Ui) {
        card(ui).show(ui, |ui| {
            ui.set_min_height(230.);
            ui.set_min_width(ui.available_width());
            ui.label(RichText::new("播放顺序").strong().size(18.));
            ui.horizontal_wrapped(|ui| {
                for mode in Mode::OPTIONS {
                    if tab(ui, mode.label(), mode == self.db.queue.mode).clicked() {
                        self.db.queue.set_mode(mode);
                        self.changed("queue");
                    }
                }
            });
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                ui.label("音量");
                self.gain(ui);
                ui.label(format!("{:.0}%", self.db.volume * 100.));
            });
            ui.horizontal_wrapped(|ui| {
                ui.label("定时停止");
                self.timer_menu(ui);
            });
            if self.db.current().is_some() && switch(ui, "隐藏底部播放条", &mut self.db.hidden)
            {
                self.dirty = true;
            }
        });
    }
    fn network_settings(&mut self, ui: &mut Ui) {
        card(ui).show(ui, |ui| {
            ui.set_min_height(230.);
            ui.set_min_width(ui.available_width());
            ui.label(RichText::new("网络与记录").strong().size(18.));
            if switch(ui, "从飞牛读取列表封面", &mut self.db.nas_art) {
                self.art = Default::default();
                self.dirty = true;
            }
            let mut record = !self.db.skip_history;
            if switch(ui, "记录听歌次数和时长", &mut record) {
                self.db.skip_history = !record;
                self.dirty = true;
            }
            ui.label(
                RichText::new(
                    "关闭后保留已有记录，停止新增听歌历史。播放队列和跨设备进度仍会更新。",
                )
                .size(13.)
                .color(songbook::secondary(ui)),
            );
            ui.horizontal_wrapped(|ui| {
                if ui.add(filter_button(ui, "飞牛播放连接", true)).clicked() {
                    self.go(Tab::Settings);
                }
                if ui.add(filter_button(ui, "已离线", true)).clicked() {
                    self.go(Tab::Offline);
                }
                if link(ui, "跨设备接续").clicked() {
                    self.go(Tab::Handoff);
                }
            });
        });
    }
}

fn switch(ui: &mut Ui, title: &str, enabled: &mut bool) -> bool {
    use egui::{vec2, Align2, FontId, Rect, Sense};
    let (rect, hit) = ui.allocate_exact_size(vec2(ui.available_width(), 32.), Sense::click());
    let hit = hit.on_hover_cursor(egui::CursorIcon::PointingHand);
    if hit.clicked() {
        *enabled = !*enabled;
    }
    hit.widget_info(|| {
        egui::WidgetInfo::selected(egui::WidgetType::Checkbox, true, *enabled, title)
    });
    let center = rect.right_center() - vec2(22., 0.);
    let pill = Rect::from_center_size(center, vec2(42., 24.));
    let p = ui.painter();
    p.text(
        rect.left_center(),
        Align2::LEFT_CENTER,
        title,
        FontId::proportional(15.),
        ui.visuals().text_color(),
    );
    p.rect_filled(
        pill,
        12,
        if *enabled {
            egui::Color32::from_rgb(16, 121, 105)
        } else {
            ui.visuals().weak_text_color()
        },
    );
    let step = ui.ctx().animate_bool(hit.id, *enabled);
    p.circle_filled(center + vec2(18. * step - 9., 0.), 9., egui::Color32::WHITE);
    if hit.has_focus() || hit.hovered() {
        p.rect_stroke(
            pill.expand(2.),
            13,
            egui::Stroke::new(1_f32, accent(ui)),
            egui::StrokeKind::Outside,
        );
    }
    hit.clicked()
}
