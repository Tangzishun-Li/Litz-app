use super::{library::clock, tasks::Pick, views::*, *};
use egui::{Label, RichText, Ui};

#[derive(Clone)]
pub(super) enum Panel {
    Song(String),
    Missing(bridge::Song),
    Stream(bridge::Song),
    Preferences,
    Browse(Group, String, String),
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(super) enum Group {
    Artist,
    Album,
    Version,
}

impl Group {
    fn label(self) -> &'static str {
        match self {
            Self::Artist => "歌手详情",
            Self::Album => "专辑详情",
            Self::Version => "查找其他版本",
        }
    }
}

fn title_root(title: &str) -> String {
    let normal = library::fold(title);
    let stem = normal
        .split(['（', '(', '[', '【'])
        .next()
        .unwrap_or_default()
        .trim();
    let stem = stem.split(" - ").next().unwrap_or_default();
    if stem.is_empty() {
        normal
    } else {
        stem.to_owned()
    }
}

fn related(db: &Library, group: Group, name: &str, artist: &str, query: &str) -> Vec<String> {
    let term = library::fold(name);
    let root = title_root(name);
    let singer = library::fold(artist);
    let query = library::fold(query);
    let mut ids: Vec<_> = db
        .sort_ids
        .iter()
        .filter_map(|id| {
            let t = db.tracks.get(id)?;
            if !t.accessible(db.nas_account.as_deref()) || !t.matches(&query) {
                return None;
            }
            let same = library::fold(&t.artist) == singer;
            let include = match group {
                Group::Artist => library::fold(&t.artist) == term,
                Group::Album => library::fold(&t.album) == term && (same || singer.is_empty()),
                Group::Version => {
                    title_root(&t.title) == root
                        || (!query.is_empty() && library::fold(&t.title).contains(&query))
                }
            };
            include.then_some((!same, id.clone()))
        })
        .collect();
    ids.sort_by_key(|(other, _)| *other);
    ids.into_iter().map(|(_, id)| id).collect()
}

impl Music {
    pub(super) fn push_panel(&mut self, next: Panel) {
        if let Some(old) = self.panel.replace(next) {
            if self.panel_history.len() >= 10 {
                self.panel_history.remove(0);
            }
            self.panel_history.push(old);
        }
        self.related_search.clear();
    }

    pub(super) fn explore(&mut self, ui: &mut Ui, title: &str, artist: &str, album: &str) {
        ui.horizontal_wrapped(|ui| {
            for (group, name) in [
                (Group::Artist, artist),
                (Group::Album, album),
                (Group::Version, title),
            ] {
                if !name.trim().is_empty()
                    && ui
                        .add(filter_button(ui, group.label(), false))
                        .on_hover_text(name)
                        .clicked()
                {
                    self.push_panel(Panel::Browse(group, name.into(), artist.into()));
                }
            }
        });
    }

    fn browse_group(&mut self, ui: &mut Ui, group: Group, name: &str, artist: &str, store: &Store) {
        let ids = related(&self.db, group, name, artist, &self.related_search);
        let tracks = ids.iter().filter_map(|id| self.db.tracks.get(id));
        let total = tracks.clone().map(|t| t.duration).sum();
        let albums = tracks
            .clone()
            .filter(|t| !t.album.is_empty())
            .map(|t| &t.album)
            .collect::<BTreeSet<_>>()
            .len();
        let cover = tracks.clone().next().cloned();
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal(|ui| {
                if let Some(t) = cover {
                    self.cover(ui, &t, 82.);
                }
                ui.vertical(|ui| {
                    ui.add(Label::new(RichText::new(name).size(22.).strong()).wrap());
                    if group != Group::Artist && !artist.is_empty() {
                        muted(ui, artist);
                    }
                    ui.colored_label(
                        accent(ui),
                        format!("{} 首  ·  {albums} 张专辑  ·  {}", ids.len(), clock(total)),
                    );
                });
            });
            ui.horizontal_wrapped(|ui| {
                search_box(
                    ui,
                    ("related", self.view.value(), group, name),
                    &mut self.related_search,
                    if group == Group::Version {
                        "搜索其他歌名或版本"
                    } else {
                        "筛选相关歌曲"
                    },
                    ui.available_width().min(320.),
                    100,
                );
                if self.remote.profile.is_some() && link(ui, "在飞牛中搜索").clicked() {
                    self.search_nas(if self.related_search.is_empty() {
                        name.to_owned()
                    } else {
                        self.related_search.clone()
                    });
                }
            });
        });
        self.cloud_related(ui, group, name, artist, store);
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            if group != Group::Version {
                ui.push_id((group, name), |ui| self.tracks(ui, ids, ""));
                return;
            }
            muted(
                ui,
                "按歌名查找，优先显示同歌手录音。切换只影响当前播放，不修改原歌单。",
            );
            if ids.is_empty() {
                ui.label("曲库暂无候选版本，可以调整搜索词或导入音频。");
            }
            crate::scroll::vertical()
                .id_salt(("versions", name))
                .show_rows(ui, 62., ids.len(), |ui, range| {
                    for i in range {
                        let t = self.db.tracks[&ids[i]].clone();
                        let current = self.current_track().is_some_and(|c| c.id == t.id);
                        ui.horizontal(|ui| {
                            if self.cover(ui, &t, 50.).clicked() {
                                self.push_panel(Panel::Song(t.id.clone()));
                            }
                            ui.vertical(|ui| {
                                ui.set_width((ui.available_width() - 105.).max(50.));
                                ui.add(
                                    Label::new(RichText::new(&t.title).strong().size(16.))
                                        .truncate(),
                                );
                                ui.add(
                                    Label::new(format!(
                                        "{} · {} · {}",
                                        t.byline(),
                                        t.label(),
                                        clock(t.duration)
                                    ))
                                    .truncate(),
                                )
                                .on_hover_text(t.byline());
                            });
                            if current {
                                ui.colored_label(accent(ui), "当前版本");
                            } else if primary(ui, "切换播放").clicked() {
                                self.switch_version(&t, name);
                            }
                        });
                    }
                });
        });
    }

    fn cloud_related(
        &mut self,
        ui: &mut Ui,
        group: Group,
        name: &str,
        artist: &str,
        store: &Store,
    ) {
        if self.cloud.streams.is_empty() || self.db.music_route == online::Route::Library {
            return;
        }
        let Some(open) = self.cloud.open.as_ref() else {
            return;
        };
        let term = library::fold(name);
        let singer = library::fold(artist);
        let root = title_root(name);
        let query = library::fold(&self.related_search);
        let songs = &open.snapshot.songs;
        let rows: Vec<_> = songs
            .iter()
            .enumerate()
            .filter_map(|(i, t)| {
                let include = match group {
                    Group::Artist => library::fold(&t.artist) == term,
                    Group::Album => {
                        library::fold(&t.album) == term
                            && (singer.is_empty() || library::fold(&t.artist) == singer)
                    }
                    Group::Version => {
                        title_root(&t.title) == root
                            || (!query.is_empty() && library::fold(&t.title).contains(&query))
                    }
                };
                (include
                    && (query.is_empty()
                        || [&t.title, &t.artist, &t.album]
                            .iter()
                            .any(|v| library::fold(v).contains(&query))))
                .then_some(i)
            })
            .collect();
        if rows.is_empty() {
            return;
        }
        let mut play = None;
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            muted(ui, format!("来自当前网易云歌单 · {} 首", rows.len()));
            ui.spacing_mut().item_spacing.y = 0.;
            crate::scroll::vertical()
                .id_salt(("cloud.related", group, name))
                .max_height(158.)
                .show_rows(ui, songbook::HEIGHT, rows.len(), |ui, range| {
                    for &row in &rows[range] {
                        ui.push_id(("related", row), |ui| {
                            let active = self.online.as_ref().and_then(|s| s.active_row(&open.key))
                                == Some(row);
                            match songbook::song_row(ui, row, &songs[row], None, true, active) {
                                Some(songbook::SongAction::Play) => play = Some(row),
                                Some(songbook::SongAction::Details) => {
                                    self.panel = Some(Panel::Stream(songs[row].clone()))
                                }
                                _ => {}
                            }
                        });
                    }
                });
        });
        if let Some(row) = play {
            self.play_cloud_rows(store, &rows, row);
        }
    }

    fn search_nas(&mut self, query: String) {
        self.go(Tab::Nas);
        self.remote.search = query.clone();
        self.remote.parent = Some(nas::Query::default());
        self.browse(nas::Query {
            section: nas::Section::Search(query),
            index: 0,
        });
    }

    fn switch_version(&mut self, t: &Track, original: &str) {
        if let Some(s) = self
            .online
            .as_mut()
            .filter(|s| title_root(&s.track.title) == title_root(original))
        {
            s.switch_local(t.id.clone());
            self.start_online(false);
            self.panel = Some(Panel::Song(t.id.clone()));
            return;
        }
        if self.online.is_none()
            && self
                .db
                .current()
                .is_some_and(|old| title_root(&old.title) == title_root(original))
        {
            let queue = &mut self.db.queue;
            queue.slots[queue.index].track = t.id.clone();
            queue.ms = 0;
        } else {
            let next = (self.db.queue.index + 1).min(self.db.queue.slots.len());
            if !self.db.queue.add(t.id.clone(), true) {
                self.tell("播放队列已满");
                return;
            }
            self.db.queue.select(next);
        }
        self.start();
        self.changed("queue");
        self.panel = Some(Panel::Song(t.id.clone()));
    }
}

impl Music {
    pub(super) fn music_panel(&mut self, ui: &mut Ui, store: &Store) {
        let Some(panel) = self.panel.clone() else {
            return;
        };
        let prefs = matches!(panel, Panel::Preferences);
        let mut back = false;
        ui.horizontal_wrapped(|ui| {
            back = ui.add(filter_button(ui, "返回", true)).clicked();
            ui.label(
                RichText::new(if let Panel::Browse(group, _, _) = &panel {
                    group.label()
                } else if prefs {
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
        if let Panel::Browse(group, name, artist) = &panel {
            self.browse_group(ui, *group, name, artist, store);
            return;
        }
        crate::scroll::vertical()
            .id_salt((
                "music.panel",
                self.view.value(),
                prefs,
                self.panel_history.len(),
            ))
            .auto_shrink([false, false])
            .show(ui, |ui| match panel {
                Panel::Browse(..) => unreachable!(),
                Panel::Preferences => self.preferences(ui),
                Panel::Song(id) => self.track_details(ui, &id),
                Panel::Stream(song) => {
                    card(ui).show(ui, |ui| {
                        ui.set_min_width(ui.available_width());
                        ui.label(RichText::new(&song.title).size(22.).strong());
                        ui.label(format!(
                            "{}   ·   {}   ·   {}",
                            song.artist,
                            song.album,
                            clock(song.seconds * 1000)
                        ));
                        ui.colored_label(accent(ui), "在线音频 · 仅串流播放");
                        if self
                            .online
                            .as_ref()
                            .is_some_and(|s| s.matches_title(&song.title))
                        {
                            if let Some(q) = self.player.as_ref().and_then(Player::quality) {
                                ui.label(q);
                            }
                        }
                        self.explore(ui, &song.title, &song.artist, &song.album);
                        muted(ui, "可选择个人曲库里的对应录音保存到这台电脑。");
                    });
                }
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
                self.explore(ui,&song.title,&song.artist,&song.album);
                if self.remote.profile.is_some() && link(ui,"在飞牛中搜索").clicked() {
                    self.search_nas(song.title.clone());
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
        let current = self.current_track().is_some_and(|track| track.id == id);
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
            self.explore(ui, &t.title, &t.artist, &t.album);
            if current {
                if let Some(quality) = self.player.as_ref().and_then(Player::quality) {
                    ui.colored_label(accent(ui), quality);
                }
            }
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
                    self.push_panel(Panel::Preferences);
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
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            self.routes(ui);
        });
        if let Some(t) = self
            .current_track()
            .filter(|t| !matches!(t.source, Source::Online))
            .cloned()
        {
            card(ui).show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal(|ui| {
                    let hit = self.cover(ui, &t, 58.);
                    ui.vertical(|ui| {
                        ui.add(Label::new(RichText::new(&t.title).strong().size(17.)).truncate());
                        if link(ui, "歌曲详情与离线").clicked() || hit.clicked() {
                            self.push_panel(Panel::Song(t.id));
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
                        if let Some(s) = &mut self.online {
                            s.queue.set_mode(mode);
                        }
                        self.changed("queue");
                    }
                }
            });
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                ui.label("音量");
                let width = (ui.available_width() - 73.).clamp(94., 340.);
                self.gain_sized(ui, width);
                ui.add_sized(
                    egui::vec2(48., 24.),
                    Label::new(
                        RichText::new(format!("{:.0}%", self.db.volume * 100.))
                            .size(14.)
                            .color(accent(ui)),
                    )
                    .truncate(),
                );
            });
            ui.horizontal_wrapped(|ui| {
                ui.label("定时停止");
                self.timer_menu(ui);
            });
            if self.current_track().is_some() && switch(ui, "隐藏底部播放条", &mut self.db.hidden)
            {
                self.player_session = true;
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

#[test]
fn related_versions_prefer_same_artist_and_disambiguate_albums() {
    let mut db = Library::default();
    let a = library::fixture("Title");
    let b = library::fixture("Title （Live）");
    let mut c = library::fixture("Title [Edit]");
    c.artist = "Another".into();
    for t in [a.clone(), b.clone(), c.clone()] {
        db.upsert(t);
    }
    db.sort_ids = vec![c.id.clone(), b.id.clone(), a.id.clone()];
    let ids = related(&db, Group::Version, "Title", &a.artist, "");
    assert_eq!(ids.last(), Some(&c.id));
    assert_eq!(ids.len(), 3);
    assert_eq!(related(&db, Group::Album, &a.album, &a.artist, "").len(), 2);
    assert_eq!(
        related(&db, Group::Artist, &a.artist, &a.artist, "live"),
        vec![b.id]
    );
}
