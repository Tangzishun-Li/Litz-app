use super::{
    library::{self, clock, fold, Source},
    tasks::Pick,
    *,
};
use egui::{
    vec2, Align, Button, Color32, Frame, Label, Layout, Response, RichText, ScrollArea, Sense,
    TextureHandle, Ui, Vec2,
};

pub(super) fn accent(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(135, 222, 196)
    } else {
        Color32::from_rgb(16, 121, 105)
    }
}
pub(super) fn soft(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(34, 66, 68)
    } else {
        Color32::from_rgb(222, 242, 236)
    }
}
pub(super) fn card(ui: &Ui) -> Frame {
    Frame::new()
        .fill(if ui.visuals().dark_mode {
            Color32::from_rgb(39, 47, 57)
        } else {
            Color32::WHITE
        })
        .corner_radius(16)
        .inner_margin(15)
}
pub(super) fn primary(ui: &mut Ui, title: &str) -> Response {
    ui.add(
        Button::new(RichText::new(title).strong().color(Color32::WHITE))
            .fill(Color32::from_rgb(16, 111, 99))
            .corner_radius(14)
            .min_size(vec2(68., 32.)),
    )
}
pub(super) fn link(ui: &mut Ui, title: &str) -> Response {
    ui.add(
        Button::new(RichText::new(title).color(accent(ui)).strong())
            .frame(false)
            .min_size(vec2(12., 30.)),
    )
}
pub(super) fn muted(ui: &mut Ui, title: impl Into<String>) -> Response {
    ui.add(Label::new(RichText::new(title).weak().size(13.)).truncate())
}
pub(super) fn section(ui: &mut Ui, title: &str) {
    ui.add_space(9.);
    ui.label(RichText::new(title).size(19.).strong());
    ui.add_space(4.);
}
pub(super) fn tab(ui: &mut Ui, title: &str, chosen: bool) -> Response {
    let text = RichText::new(title)
        .color(if chosen {
            accent(ui)
        } else {
            ui.visuals().text_color()
        })
        .strong();
    ui.add(
        Button::new(text)
            .fill(if chosen {
                soft(ui)
            } else {
                Color32::TRANSPARENT
            })
            .stroke(egui::Stroke::NONE)
            .min_size(vec2(55., 32.))
            .corner_radius(11),
    )
}
pub(super) fn sleeve(ui: &mut Ui, id: &str, tex: Option<TextureHandle>, side: f32) -> Response {
    if let Some(tex) = tex {
        let dim = tex.size_vec2();
        let min_dim = dim.x.min(dim.y);
        let centered = egui::Rect::from_center_size(
            egui::pos2(0.5, 0.5),
            vec2(min_dim / dim.x, min_dim / dim.y),
        );
        ui.add(
            egui::Image::new((tex.id(), Vec2::splat(side)))
                .uv(centered)
                .corner_radius((side * 0.13).round() as u8)
                .sense(Sense::click()),
        )
    } else {
        let (rect, response) = ui.allocate_exact_size(Vec2::splat(side), Sense::click());
        let i = id.bytes().fold(0usize, |a, b| a + usize::from(b)) % 4;
        let tint = [
            (183, 213, 212),
            (232, 195, 179),
            (179, 196, 226),
            (226, 211, 184),
        ][i];
        let brush = ui.painter();
        let c = rect.center();
        brush.rect_filled(
            rect,
            (side * 0.13).round() as u8,
            Color32::from_rgb(tint.0, tint.1, tint.2),
        );
        brush.circle_filled(c, 0.36 * side, Color32::from_rgb(28, 45, 61));
        for fraction in [0.21, 0.245, 0.28, 0.315] {
            brush.circle_stroke(c, fraction * side, (0.6, Color32::from_white_alpha(38)));
        }
        brush.circle_filled(c, 0.125 * side, Color32::from_rgb(137, 222, 199));
        brush.circle_filled(c, 0.033 * side, Color32::WHITE);
        response
    }
}
impl Music {
    pub(super) fn cover(&mut self, ui: &mut Ui, t: &Track, size: f32) -> Response {
        let p = if self.db.nas_art {
            self.remote.profile.as_ref()
        } else {
            None
        };
        let tex = if ui.is_rect_visible(egui::Rect::from_min_size(
            ui.next_widget_position(),
            Vec2::splat(size),
        )) {
            self.art.track(t, self.db.stats.get(&t.id), p, size > 150.)
        } else {
            None
        };
        let r = sleeve(ui, &t.id, tex, size);
        if self.art_busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
        r
    }
    fn art_busy(&self) -> bool {
        self.art.busy()
    }

    fn navigation(&mut self, ui: &mut Ui) {
        ui.horizontal_wrapped(|ui| {
            if self.tab != Tab::Home && link(ui, "返回").clicked() {
                self.back();
            }
            ui.label(RichText::new("音乐").size(26.).strong());
            ui.add_space(10.);
            card(ui).inner_margin(3).show(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.spacing_mut().item_spacing.x = 3.;
                    for (page, title) in [
                        (Tab::Home, "首页"),
                        (Tab::All, "曲库"),
                        (Tab::Lists, "歌单"),
                        (Tab::Nas, "飞牛"),
                        (Tab::Handoff, "接续"),
                    ] {
                        if tab(ui, title, self.tab == page).clicked() {
                            if page == Tab::Nas {
                                self.open_nas();
                            } else {
                                self.go(page);
                            }
                        }
                    }
                });
            });
            if self.db.current().is_some() {
                if link(ui, "播放页").clicked() {
                    self.go(Tab::Player);
                }
                if link(ui, &format!("队列 {}", self.db.queue.slots.len())).clicked() {
                    self.go(Tab::Queue);
                }
                if self.db.hidden && ui.button("显示播放条").clicked() {
                    self.db.hidden = false;
                    self.dirty = true;
                }
            }
            self.import_menu(ui);
        });
        ui.add_space(9.);
        if self.tasks.busy() {
            ui.horizontal(|ui| {
                ui.spinner();
                muted(
                    ui,
                    format!("正在选择或扫描文件 · 已读取 {} 项", self.tasks.count()),
                );
                if link(ui, "取消").clicked() {
                    self.tasks = Default::default();
                }
            });
        }
        if self.incoming.pending.contains_key("queue")
            && !matches!(self.tab, Tab::Handoff | Tab::Match(_) | Tab::Player)
        {
            ui.horizontal_wrapped(|ui| {
                muted(ui, "另一台设备有新进度，当前队列会继续播放");
                if link(ui, "查看接续").clicked() {
                    self.go(Tab::Match("queue".into()));
                }
            });
        }
    }

    fn import_menu(&mut self, ui: &mut Ui) {
        ui.add_enabled_ui(!self.tasks.busy(), |ui| {
            ui.menu_button("导入", |ui| {
                for (title, kind) in [
                    ("音乐文件", Pick::Files),
                    ("整个文件夹", Pick::Folder),
                    ("网易云歌单 JSON", Pick::Playlist),
                ] {
                    if ui.button(title).clicked() {
                        self.tasks.open(kind);
                        ui.close_menu();
                    }
                }
            });
        });
    }
    pub(super) fn open_nas(&mut self) {
        if self.remote.profile.is_none() {
            self.go(Tab::Settings);
            return;
        }
        self.go(Tab::Nas);
        if self.remote.page.is_none() && self.remote.load.is_none() {
            self.browse(self.remote.query.clone());
        }
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        self.restore(cx.store);
        if self.unreadable {
            ui.label(
                "暂时读不到这台电脑的音乐资料。已保留原曲库及待接续记录，请检查应用版本后重试。",
            );
            if primary(ui, "重新读取").clicked() {
                self.loaded = false;
                self.unreadable = false;
            }
            return;
        }
        ui.spacing_mut().item_spacing = vec2(8., 7.);
        let global = cx.query.trim();
        if !global.is_empty() {
            section(ui, "搜索音乐");
            self.tracks(ui, self.db.sort_ids.clone(), global);
        } else {
            if !self.focus_words {
                self.navigation(ui);
            }
            match self.tab.clone() {
                Tab::All
                | Tab::Hearts
                | Tab::Recent
                | Tab::Frequent
                | Tab::List(_)
                | Tab::Queue => self.catalog(ui),
                Tab::Home => self.home(ui),
                Tab::Nas => self.nas_view(ui),
                Tab::Settings => self.nas_settings(ui, cx.store),
                Tab::Lists => self.lists(ui),
                Tab::Player => self.now(ui),
                Tab::Handoff => self.handoff(ui),
                Tab::Match(key) => self.match_view(ui, &key),
            }
        }
        self.player_page = global.is_empty() && self.tab == Tab::Player;
        self.save(cx);
    }

    fn home(&mut self, ui: &mut Ui) {
        ScrollArea::vertical()
            .id_salt("music.home")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let n = self.db.tracks.len();
                let liked = self.db.hearts.len();
                ui.columns(2, |cols| {
                    let c = &mut cols[0];
                    card(c).fill(soft(c)).show(c, |ui| {
                        ui.set_min_width(ui.available_width());
                        muted(
                            ui,
                            if self.remote.profile.is_some() {
                                "已连接 · Subsonic"
                            } else {
                                "独立连接你的音乐库"
                            },
                        );
                        if link(ui, "飞牛音乐").clicked() {
                            self.open_nas();
                        }
                    });
                    let c = &mut cols[1];
                    card(c).show(c, |ui| {
                        ui.set_min_width(ui.available_width());
                        let mut likes = self
                            .imports
                            .iter()
                            .filter(|(_, s)| s.title == "我喜欢的音乐");
                        let one = likes
                            .next()
                            .filter(|_| likes.next().is_none())
                            .map(|(k, s)| (k.clone(), s.songs.len()));
                        if let Some((key, count)) = one {
                            muted(ui, format!("网易云 · 已导入 {count} 首"));
                            if ui
                                .add(
                                    Button::new(
                                        RichText::new("♥  我喜欢的音乐")
                                            .strong()
                                            .color(Color32::from_rgb(213, 52, 82)),
                                    )
                                    .frame(false)
                                    .min_size(vec2(24., 30.)),
                                )
                                .clicked()
                            {
                                self.go(Tab::Match(key));
                            }
                        } else {
                            muted(ui, format!("{liked} 首 · 关联已有音频"));
                            if link(ui, "本机收藏").clicked() {
                                self.go(Tab::Hearts);
                            }
                        }
                    });
                });
                ui.add_space(6.);
                card(ui).show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        if primary(ui, "添加文件夹").clicked() {
                            self.tasks.open(Pick::Folder);
                        }
                        if link(ui, "选择音乐").clicked() {
                            self.tasks.open(Pick::Files);
                        }
                        if link(ui, "导入网易云歌单").clicked() {
                            self.tasks.open(Pick::Playlist);
                        }
                        if link(ui, &format!("本机收藏 {liked}")).clicked() {
                            self.go(Tab::Hearts);
                        }
                        if link(ui, "连接设置").clicked() {
                            self.go(Tab::Settings);
                        }
                    });
                    if n == 0 {
                        ui.label("先选一首歌、添加本机音乐文件夹，或连接飞牛。原文件会留在原处。");
                    } else {
                        muted(
                            ui,
                            format!("曲库 {n} 首 · {} 张歌单", self.db.playlists.len()),
                        );
                    }
                });
                let recent = self.db.recent(false);
                if !recent.is_empty() {
                    self.preview_section(ui, "最近播放", Tab::Recent, &recent);
                    let frequent = self.db.recent(true);
                    if self.db.stats.values().any(|s| s.played > 0) {
                        self.preview_section(ui, "常听音乐", Tab::Frequent, &frequent);
                    }
                } else if n > 0 {
                    self.preview_section(ui, "我的曲库", Tab::All, &self.db.sort_ids.clone());
                }
                if !self.incoming.pending.is_empty() {
                    ui.add_space(4.);
                    if link(
                        ui,
                        &format!("查看 {} 条待接续或待匹配记录", self.incoming.pending.len()),
                    )
                    .clicked()
                    {
                        self.go(Tab::Handoff);
                    }
                }
            });
    }

    fn preview_section(&mut self, ui: &mut Ui, title: &str, tab: Tab, ids: &[String]) {
        ui.push_id(&tab, |ui| {
            ui.horizontal(|ui| {
                section(ui, title);
                if link(ui, "查看全部").clicked() {
                    self.go(tab.clone());
                }
            });
            if tab == Tab::Frequent {
                for (i, id) in ids.iter().take(4).enumerate() {
                    if let Some(t) = self.db.tracks.get(id).cloned() {
                        ui.push_id(i, |ui| self.row(ui, &t, i, ids));
                    }
                }
                return;
            }
            let count = ids
                .len()
                .min(((ui.available_width() / 142.) as usize).clamp(1, 6));
            if count == 0 {
                return;
            }
            ui.columns(count, |cols| {
                for (index, c) in cols.iter_mut().enumerate() {
                    let Some(t) = self.db.tracks.get(&ids[index]).cloned() else {
                        continue;
                    };
                    let width = c.available_width().min(188.);
                    let hit = self
                        .cover(c, &t, width)
                        .on_hover_text(format!("播放 {}", t.title));
                    let label = c.add(
                        Label::new(RichText::new(&t.title).strong().size(16.))
                            .truncate()
                            .sense(Sense::click()),
                    );
                    muted(c, t.byline());
                    if hit.clicked() || label.clicked() {
                        self.play_list(ids.to_vec(), index);
                    }
                }
            });
        });
    }

    fn catalog(&mut self, ui: &mut Ui) {
        let (title, ids) = match &self.tab {
            Tab::Queue => ("播放队列".to_string(), self.db.queue.ids()),
            Tab::Recent => ("最近播放".into(), self.db.recent(false)),
            Tab::Frequent => ("常听音乐".into(), self.db.recent(true)),
            Tab::Hearts => ("本机收藏".into(), self.db.hearts.clone()),
            Tab::List(key) => match self.db.playlists.get(key) {
                Some(p) => (p.title.clone(), p.songs.clone()),
                None => {
                    self.go(Tab::Lists);
                    return;
                }
            },
            _ => ("我的曲库".into(), self.db.sort_ids.clone()),
        };
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new(title).size(19.).strong());
            muted(ui, format!("{} 首", ids.len()));
            if self.tab == Tab::Queue {
                self.mode_menu(ui);
                if self.undo.is_some() && link(ui, "撤销移除").clicked() {
                    if let Some(item) = self.undo.take() {
                        self.db.queue.undo(item);
                        self.changed("queue");
                    }
                }
                self.clear_menu(ui);
            } else {
                ui.add(
                    egui::TextEdit::singleline(&mut self.search)
                        .desired_width(174.)
                        .hint_text("歌曲、歌手、专辑"),
                );
                if self.tab == Tab::All {
                    if link(ui, "最近").clicked() {
                        self.go(Tab::Recent);
                    }
                    if link(ui, "常听").clicked() {
                        self.go(Tab::Frequent);
                    }
                    if link(ui, "收藏").clicked() {
                        self.go(Tab::Hearts);
                    }
                }
            }
        });
        self.tracks(ui, ids, &self.search.clone());
    }

    pub(super) fn tracks(&mut self, ui: &mut Ui, mut ids: Vec<String>, search: &str) {
        let query = fold(search);
        ids.retain(|key| self.db.tracks.get(key).is_some_and(|t| t.matches(&query)));
        if ids.is_empty() {
            muted(
                ui,
                if query.is_empty() {
                    "这里还没有歌曲"
                } else {
                    "没有匹配的歌曲"
                },
            );
            return;
        }
        if self.tab != Tab::Queue || !query.is_empty() {
            ui.horizontal_wrapped(|ui| {
                if primary(ui, "播放全部").clicked() {
                    self.play_list(ids.clone(), 0);
                }
                if link(ui, "加入队尾").clicked() {
                    let mut added = 0;
                    for id in &ids {
                        if !self.db.queue.add(id.clone(), false) {
                            break;
                        }
                        added += 1;
                    }
                    self.changed("queue");
                    self.tell(format!("已加入 {added} 首"));
                }
            });
        }
        let selected = self.tab.clone();
        let height = ui.text_style_height(&egui::TextStyle::Body).max(20.) * 2. + 16.;
        ScrollArea::vertical()
            .id_salt(("music.rows", &selected, query.as_str()))
            .auto_shrink([false, false])
            .show_rows(ui, height, ids.len(), |ui, range| {
                for i in range {
                    if let Some(track) = self.db.tracks.get(&ids[i]).cloned() {
                        ui.push_id(i, |ui| {
                            ui.allocate_ui_with_layout(
                                vec2(ui.available_width(), height),
                                Layout::left_to_right(Align::Center),
                                |ui| {
                                    self.row(ui, &track, i, &ids);
                                },
                            );
                        });
                    }
                }
            });
    }

    fn row(&mut self, ui: &mut Ui, t: &Track, i: usize, ids: &[String]) {
        let queued = self.tab == Tab::Queue && self.db.queue.slots.len() == ids.len();
        let on = if queued {
            self.db.queue.index == i
        } else {
            self.db.current().is_some_and(|item| item.id == t.id)
        };
        let wide = ui.available_width() >= 485.;
        let mut play = false;
        ui.horizontal(|ui| {
            play |= self.cover(ui, t, 44.).on_hover_text("播放").clicked();
            let w = (ui.available_width() - if wide { 231. } else { 120. }).max(52.);
            ui.allocate_ui_with_layout(vec2(w, 48.), Layout::top_down(Align::Min), |ui| {
                ui.set_max_width(w);
                ui.spacing_mut().item_spacing.y = 3.;
                let title = RichText::new(&t.title).size(16.).strong().color(if on {
                    accent(ui)
                } else {
                    ui.visuals().text_color()
                });
                play |= ui
                    .add(Label::new(title).truncate().sense(Sense::click()))
                    .on_hover_text(&t.title)
                    .clicked();
                let detail = if self.tab == Tab::Frequent {
                    format!(
                        "{} · 累计 {}",
                        t.artist,
                        clock(self.db.stats.get(&t.id).map_or(0, |s| s.played))
                    )
                } else {
                    t.byline()
                };
                play |= ui
                    .add(
                        Label::new(RichText::new(detail).weak().size(13.))
                            .truncate()
                            .sense(Sense::click()),
                    )
                    .clicked();
            });
            if wide {
                ui.add_sized(
                    vec2(40., 30.),
                    Label::new(RichText::new(t.label()).weak().size(13.)),
                );
                ui.add_sized(
                    vec2(58., 30.),
                    Label::new(RichText::new(clock(t.duration)).weak().size(13.)),
                );
            }
            self.star(ui, t);
            if queued && ui.small_button("移除").clicked() {
                self.remove_slot(i);
            }
            self.track_menu(ui, t, if queued { Some(i) } else { None });
        });
        if play {
            if queued {
                self.db.queue.select(i);
                self.start();
                self.changed("queue");
            } else {
                self.play_list(ids.to_vec(), i);
            }
        }
    }

    pub(super) fn star(&mut self, ui: &mut Ui, t: &Track) {
        let liked = self.db.hearts.contains(&t.id);
        if ui
            .add(
                Button::new(
                    RichText::new(if liked { "★" } else { "☆" })
                        .size(21.)
                        .color(if liked {
                            accent(ui)
                        } else {
                            ui.visuals().weak_text_color()
                        }),
                )
                .frame(false)
                .min_size(vec2(28., 30.)),
            )
            .on_hover_text(if liked {
                "移出本机收藏"
            } else {
                "加入本机收藏"
            })
            .clicked()
        {
            if self.incoming.pending.contains_key("favorites") {
                self.tell("先在接续中确认待匹配的收藏");
                return;
            }
            self.db.like(&t.id);
            self.changed("favorites");
        }
    }

    pub(super) fn track_menu(&mut self, ui: &mut Ui, t: &Track, queued: Option<usize>) {
        ui.menu_button("更多", |ui| {
            for (title, next) in [("下一首播放", true), ("加入队尾", false)] {
                if ui.button(title).clicked() {
                    if self.db.queue.add(t.id.clone(), next) {
                        self.changed("queue");
                        self.tell("已加入播放队列");
                    } else {
                        self.tell("播放队列已满");
                    }
                    ui.close_menu();
                }
            }
            if let Some(i) = queued {
                for (title, j) in [("置顶", 0), ("上移", i.saturating_sub(1)), ("下移", i + 1)]
                {
                    if ui
                        .add_enabled(i != j && j < self.db.queue.slots.len(), Button::new(title))
                        .clicked()
                    {
                        self.db.queue.shift(i, j);
                        self.changed("queue");
                        ui.close_menu();
                    }
                }
            }
            ui.menu_button("添加到歌单", |ui| {
                if ui.button("新建歌单").clicked() {
                    self.go(Tab::Lists);
                    self.creating_for = Some(t.id.clone());
                    ui.close_menu();
                }
                let mut add = None;
                ScrollArea::vertical().max_height(208.).show(ui, |ui| {
                    for (key, list) in &self.db.playlists {
                        if ui.button(&list.title).clicked() {
                            add = Some(key.clone());
                        }
                    }
                });
                if let Some(key) = add {
                    if self.incoming.pending.contains_key(&key) {
                        self.tell("先在接续中处理待匹配的歌单");
                    } else if let Some(list) = self.db.playlists.get_mut(&key) {
                        if list.songs.len() >= library::LIMIT {
                            self.tell("歌单已满");
                        } else if list.songs.contains(&t.id) {
                            self.tell("已在这个歌单中");
                        } else {
                            list.songs.push(t.id.clone());
                            self.changed(&key);
                            self.tell("已添加到歌单");
                        }
                    }
                    ui.close_menu();
                }
            });
            if let Tab::List(key) = self.tab.clone() {
                if self.incoming.pending.contains_key(&key) {
                    muted(ui, "接续中有待匹配的歌单");
                } else if ui.button("从歌单移除").clicked() {
                    if let Some(p) = self.db.playlists.get_mut(&key) {
                        if let Some(i) = p.songs.iter().position(|s| s == &t.id) {
                            p.songs.remove(i);
                        }
                    }
                    self.changed(&key);
                    ui.close_menu();
                }
            }
            ui.separator();
            self.media_menu(ui, t);
            if matches!(t.source, Source::Local(_)) {
                ui.menu_button("移出曲库", |ui| {
                    ui.label("同时移出电脑上的歌单和队列，原文件保留");
                    if ui.button("确认移除").clicked() {
                        if self.db.current().is_some_and(|cur| cur.id == t.id) {
                            self.cancel_player();
                        }
                        self.db.remove(&t.id);
                        self.matched = None;
                        self.undo = None;
                        self.dirty = true;
                        ui.close_menu();
                    }
                });
            }
        });
    }
    pub(super) fn media_menu(&mut self, ui: &mut Ui, t: &Track) {
        if ui.button("选择本机歌词").clicked() {
            self.tasks.open(Pick::Words(t.id.clone()));
            ui.close_menu();
        }
        if ui.button("选择本机封面").clicked() {
            self.tasks.open(Pick::Cover(t.id.clone()));
            ui.close_menu();
        }
        if self
            .db
            .stats
            .get(&t.id)
            .is_some_and(|v| v.lyrics_file.is_some() || v.picture_file.is_some())
            && ui.button("恢复自动识别").clicked()
        {
            if let Some(s) = self.db.stats.get_mut(&t.id) {
                s.lyrics_file = None;
                s.picture_file = None;
            }
            self.words = Default::default();
            self.art = Default::default();
            self.dirty = true;
            ui.close_menu();
        }
    }
}
