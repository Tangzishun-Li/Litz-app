use super::{
    landing::{art_tile, ArtKind},
    library::{self, clock, List},
    nas::{Query, Section},
    tasks::Pick,
    views::*,
    *,
};
use egui::{Align, Button, Label, Layout, RichText, Sense, TextEdit, Ui};

fn entry(ui: &mut Ui, title: &str, sub: &str) -> bool {
    ui.vertical(|ui| {
        let a = ui.add(
            Label::new(RichText::new(title).size(16.).strong())
                .truncate()
                .sense(egui::Sense::click()),
        );
        let b = muted(ui, sub).interact(egui::Sense::click());
        a.clicked() || b.clicked()
    })
    .inner
}

fn nas_group_info(ui: &mut Ui, group: &super::nas::Group, max_width: f32) {
    ui.set_max_width(max_width.max(80.));
    ui.add(Label::new(RichText::new(&group.title).size(21.).strong()).wrap());
    let kind = if group.album { "专辑" } else { "歌单" };
    if group.by.trim().is_empty() {
        muted(ui, kind);
    } else {
        muted(ui, format!("{} · {}", group.by, kind));
    }
    if group.count > 0 {
        muted(ui, format!("{} 首", group.count));
    }
}

// egui's password mode hides glyphs but the widget normally retains undo
// history in Context. Do not let another account recover an old field.
pub(super) fn private_field(ui: &mut Ui, name: &str, value: &mut String, masked: bool) -> egui::Id {
    ui.label(name);
    let mut out = TextEdit::singleline(value)
        .id_salt(("music.nas", name))
        .password(masked)
        .char_limit(if masked { 4096 } else { 512 })
        .desired_width(450.)
        .show(ui);
    out.state.clear_undoer();
    out.state.store(ui.ctx(), out.response.id);
    out.response.id
}

impl Music {
    pub(super) fn nas_settings(&mut self, ui: &mut Ui, store: &mut Store) {
        crate::scroll::vertical().id_salt(("music.nas.connection", self.view.value())).show(ui,|ui|{
            ui.set_max_width(ui.available_width().min(680.));
            section(ui,"连接飞牛音乐");
            card(ui).show(ui,|ui|{
                ui.set_min_width(ui.available_width());
                if self.remote.profile.is_some(){
                    ui.horizontal_wrapped(|ui|{
                        muted(ui,"已连接 · 更换前会验证新账号");
                        if link(ui,"返回飞牛").clicked(){self.open_nas();}
                    });
                }
                ui.label("使用电脑自己的 Subsonic 地址和音乐凭据。只填写服务根地址，不带 rest 接口路径。");
                if ui.add_enabled_ui(self.remote.verify.is_none(),|ui|{
                    let p=&mut self.remote.edit;
                    private_field(ui,"服务地址",&mut p.address,false);
                    private_field(ui,"音乐账号（使用 API 密钥时留空）",&mut p.user,false);
                    private_field(ui,"密码或 API 密钥",&mut p.password,true);
                    if ui.checkbox(&mut p.relay,"使用 Litz 专用中转").changed()&&!p.relay{p.gate.zeroize();}
                    if p.relay{
                        private_field(ui,"中转访问口令",&mut p.gate,true);
                        p.lan=false;
                    }else if p.address.trim().starts_with("http://"){
                        ui.checkbox(&mut p.lan,"仅此家庭内网使用 HTTP，已知传输未经加密");
                    }
                    if self.db.nas_account.is_some(){
                        ui.checkbox(&mut self.remote.replace,"同意更换账号时清除旧飞牛曲目索引和队列中的对应歌曲");
                    }
                    primary(ui,"验证并连接").clicked()
                }).inner{self.verify();}
                if self.remote.verify.is_some(){
                    ui.horizontal(|ui|{
                        ui.spinner();muted(ui,"正在验证…");
                        if link(ui,"取消").clicked(){self.remote.verify=None;}
                    });
                }
            });
            if self.db.nas_account.is_some(){
                section(ui,"本机连接");
                if ui.checkbox(&mut self.db.nas_art,"从飞牛读取专辑和歌曲封面").changed(){
                    self.art=Default::default();self.dirty=true;
                }
                if self.remote.disconnect{
                    ui.label("移除凭据及此账号的曲目索引、相关收藏和队列项。本机音频文件和服务器原件会保留。");
                    ui.horizontal(|ui|{
                        if ui.button("保留连接").clicked(){self.remote.disconnect=false;}
                        if ui.button("确认移除").clicked(){
                            if let Err(e)=self.connection(store,None){self.tell(e);}
                        }
                    });
                }else if ui.button("移除连接").clicked(){self.remote.disconnect=true;}
            }
        });
    }

    pub(super) fn nas_view(&mut self, ui: &mut Ui) {
        if self.remote.profile.is_none() {
            self.go(Tab::Settings);
            return;
        }
        let width = ui.available_width();
        let mut switch: Option<Section> = None;
        let mut refresh = false;
        let mut submit_search = false;
        let mut clear_search = false;
        let mut page_target: Option<usize> = None;
        let mut back = false;
        let query_snapshot = self.remote.query.clone();
        let more_snapshot = self.remote.page.as_ref().is_some_and(|p| p.more);
        let parent_snapshot = self.remote.parent.is_some();
        let connected = self
            .remote
            .profile
            .as_ref()
            .map(|p| {
                if p.relay {
                    "中转连接"
                } else if p.lan {
                    "家庭直连"
                } else {
                    "HTTPS 直连"
                }
            })
            .unwrap_or("已连接");
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("飞牛音乐").size(22.).strong());
            ui.label(RichText::new(connected).weak().size(13.));
            if link(ui, "刷新").clicked() {
                refresh = true;
            }
            if link(ui, "连接设置").clicked() {
                self.go(Tab::Settings);
            }
        });
        ui.horizontal_wrapped(|ui| {
            for group in [
                Section::Albums,
                Section::Playlists,
                Section::Likes,
                Section::Songs,
            ] {
                let active = std::mem::discriminant(&group)
                    == std::mem::discriminant(&self.remote.query.section);
                if tab(ui, group.label(), active).clicked() {
                    switch = Some(group);
                }
            }
        });
        card(ui).inner_margin(12).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let narrow = width < 540.;
            if narrow {
                let field = ui.add(
                    TextEdit::singleline(&mut self.remote.search)
                        .char_limit(100)
                        .hint_text("搜索飞牛歌曲、专辑或歌手")
                        .desired_width(ui.available_width()),
                );
                if field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                    submit_search = true;
                }
            } else {
                ui.horizontal(|ui| {
                    let field = ui.add(
                        TextEdit::singleline(&mut self.remote.search)
                            .char_limit(100)
                            .hint_text("搜索飞牛歌曲、专辑或歌手")
                            .desired_width(360.),
                    );
                    if field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                        submit_search = true;
                    }
                });
            }
            ui.horizontal_wrapped(|ui| {
                if primary(ui, "搜索").clicked() {
                    submit_search = true;
                }
                if !self.remote.search.is_empty() && link(ui, "清除").clicked() {
                    clear_search = true;
                }
                if link(ui, "刷新列表").clicked() {
                    refresh = true;
                }
                muted(
                    ui,
                    if matches!(query_snapshot.section, Section::Search(_)) {
                        "每页最多 120 首歌"
                    } else {
                        "每页最多 40 张专辑 / 120 首歌"
                    },
                );
            });
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                let page = query_snapshot.index;
                if ui
                    .add_enabled(
                        page > 0,
                        Button::new(RichText::new("上一页").size(13.))
                            .min_size(egui::vec2(76., 30.)),
                    )
                    .clicked()
                {
                    page_target = Some(page - 1);
                }
                ui.label(RichText::new(format!("第 {} 页", page + 1)).strong());
                if ui
                    .add_enabled(
                        more_snapshot,
                        Button::new(RichText::new("下一页").size(13.))
                            .min_size(egui::vec2(76., 30.)),
                    )
                    .clicked()
                {
                    page_target = Some(page.saturating_add(1));
                }
                if more_snapshot {
                    muted(ui, "还有更多内容");
                } else if page > 0 {
                    muted(ui, "已到末页");
                }
            });
        });
        if let Some(section) = switch {
            self.remote.parent = None;
            self.remote.selected = None;
            self.browse(Query { section, index: 0 });
        }
        if clear_search {
            self.remote.search.clear();
            if matches!(self.remote.query.section, Section::Search(_)) {
                self.back();
            }
        }
        if submit_search {
            let term = self.remote.search.trim().to_string();
            if !term.is_empty() {
                self.remote.parent = Some(Query {
                    section: Section::Albums,
                    index: 0,
                });
                self.remote.selected = None;
                self.browse(Query {
                    section: Section::Search(term),
                    index: 0,
                });
            }
        }
        if refresh {
            self.art = Default::default();
            self.remote.selected = None;
            self.browse(self.remote.query.clone());
        }
        if let Some(index) = page_target {
            self.remote.selected = None;
            self.browse(Query {
                section: self.remote.query.section.clone(),
                index,
            });
        }
        if self.remote.load.is_some() {
            ui.horizontal(|ui| {
                ui.spinner();
                muted(ui, "正在读取飞牛曲库…");
                if link(ui, "取消").clicked() {
                    self.remote.load = None;
                }
            });
            return;
        }
        if let Some(selected) = self.remote.selected.clone() {
            if self.db.tracks.contains_key(&selected) {
                self.nas_detail(ui, &selected);
                return;
            }
            self.remote.selected = None;
        }
        let Some(page) = self.remote.page.as_ref() else {
            ui.label("尚无结果，点刷新重试");
            return;
        };
        let tracks = page.tracks.clone();
        let groups = page.groups.clone();
        let query = self.remote.query.clone();
        let profile = self.remote.profile.clone();
        let art_enabled = self.db.nas_art;
        if let Section::Group(group) = query.section.clone() {
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add(Button::new(RichText::new("返回上一级").size(13.)).frame(false))
                    .clicked()
                {
                    back = true;
                }
                muted(
                    ui,
                    if group.album {
                        "专辑详情"
                    } else {
                        "歌单详情"
                    },
                );
            });
            if back {
                self.back();
                return;
            }
            self.nas_group_header(ui, &group, profile.as_ref(), art_enabled);
            if tracks.is_empty() {
                muted(ui, "这个专辑或歌单没有曲目");
                return;
            }
            let ids = tracks.iter().map(|track| track.id.clone()).collect();
            self.nas_tracks(ui, ids);
            return;
        }
        if !tracks.is_empty() {
            ui.horizontal_wrapped(|ui| {
                ui.label(RichText::new(query.section.label()).size(19.).strong());
                muted(ui, format!("{} 首", tracks.len()));
                if parent_snapshot
                    && ui
                        .add(Button::new(RichText::new("返回上一级").size(13.)).frame(false))
                        .clicked()
                {
                    back = true;
                }
            });
            if back {
                self.back();
                return;
            }
            let ids = tracks.iter().map(|track| track.id.clone()).collect();
            self.nas_tracks(ui, ids);
            return;
        }
        if groups.is_empty() {
            ui.horizontal_wrapped(|ui| {
                ui.label("这一页没有音乐");
                if parent_snapshot
                    && ui
                        .add(Button::new(RichText::new("返回上一级").size(13.)).frame(false))
                        .clicked()
                {
                    back = true;
                }
            });
            if back {
                self.back();
            }
            return;
        }
        let mut open = None;
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new(query.section.label()).size(19.).strong());
            muted(ui, format!("{} 张", groups.len()));
            if parent_snapshot
                && ui
                    .add(Button::new(RichText::new("返回上一级").size(13.)).frame(false))
                    .clicked()
            {
                back = true;
            }
        });
        if back {
            self.back();
            return;
        }
        let gap = 14.;
        let grid_width = (ui.available_width() - 16.).max(200.);
        let (max_cols, _) = packed_grid(grid_width, 148., 220., 6, gap);
        let cols = max_cols.max(1);
        let cell =
            ((grid_width - gap * (cols.saturating_sub(1)) as f32) / cols as f32).clamp(1., 220.);
        let row_height = cell + 66.;
        let rows = (groups.len() + cols - 1) / cols;
        crate::scroll::vertical()
            .id_salt((
                "music.nas",
                self.view.value(),
                query.section.label(),
                query.index,
            ))
            .auto_shrink([false, false])
            .show_rows(ui, row_height, rows, |ui, range| {
                for row in range {
                    ui.push_id(row, |ui| {
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = gap;
                            for col in 0..cols {
                                let index = row * cols + col;
                                let Some(group) = groups.get(index) else {
                                    continue;
                                };
                                ui.allocate_ui_with_layout(
                                    egui::vec2(cell, row_height),
                                    egui::Layout::top_down(Align::Min),
                                    |ui| {
                                        ui.set_width(cell);
                                        let image = if art_enabled {
                                            profile.as_ref().and_then(|p| self.art.group(group, p))
                                        } else {
                                            None
                                        };
                                        let hit =
                                            art_tile(ui, &group.id, image, cell, ArtKind::Playlist);
                                        let title = ui
                                            .add(
                                                Label::new(
                                                    RichText::new(&group.title).strong().size(15.),
                                                )
                                                .truncate()
                                                .sense(Sense::click()),
                                            )
                                            .on_hover_text(&group.title);
                                        let mut parts = Vec::new();
                                        if !group.by.is_empty() {
                                            parts.push(group.by.clone());
                                        }
                                        if group.count > 0 {
                                            parts.push(format!("{} 首", group.count));
                                        }
                                        parts.push(if group.album {
                                            "专辑".into()
                                        } else {
                                            "歌单".into()
                                        });
                                        muted(ui, parts.join(" · "));
                                        if hit.clicked() || title.clicked() {
                                            open = Some(group.clone());
                                        }
                                    },
                                );
                            }
                        });
                    });
                }
            });
        if self.art.busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
        if let Some(group) = open {
            self.remote.parent = Some(query);
            self.remote.selected = None;
            self.browse(Query {
                section: Section::Group(group),
                index: 0,
            });
        }
    }

    fn nas_group_header(
        &mut self,
        ui: &mut Ui,
        group: &super::nas::Group,
        profile: Option<&super::nas::Profile>,
        art_enabled: bool,
    ) {
        let width = ui.available_width();
        let side = if width < 420. { 86. } else { 112. };
        let image = if art_enabled {
            profile.and_then(|p| self.art.group(group, p))
        } else {
            None
        };
        if width < 360. {
            let _ = art_tile(ui, &group.id, image, side, ArtKind::Playlist);
            nas_group_info(ui, group, width);
        } else {
            ui.horizontal(|ui| {
                let _ = art_tile(ui, &group.id, image, side, ArtKind::Playlist);
                ui.vertical(|ui| {
                    nas_group_info(ui, group, (width - side - 16.).max(120.));
                });
            });
        }
        if self.art.busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
    }

    fn nas_detail(&mut self, ui: &mut Ui, id: &str) {
        let Some(track) = self.db.tracks.get(id).cloned() else {
            self.remote.selected = None;
            return;
        };
        let width = ui.available_width();
        let mut back = false;
        let mut play = false;
        let mut queue = false;
        ui.horizontal_wrapped(|ui| {
            if ui
                .add(Button::new(RichText::new("返回曲目列表").size(13.)).frame(false))
                .clicked()
            {
                back = true;
            }
            muted(ui, "曲目详情");
        });
        if back {
            self.remote.selected = None;
            return;
        }
        let cover = if width < 420. { 100. } else { 168. };
        ui.horizontal(|ui| {
            let hit = self.cover(ui, &track, cover);
            if hit.clicked() {
                play = true;
            }
            ui.vertical(|ui| {
                ui.set_max_width((width - cover - 20.).max(100.));
                ui.add(Label::new(RichText::new(&track.title).size(21.).strong()).wrap());
                let artist = if track.artist.trim().is_empty() {
                    "未知歌手"
                } else {
                    track.artist.as_str()
                };
                ui.add(Label::new(RichText::new(artist).size(15.)).wrap());
                if !track.album.trim().is_empty() {
                    let album = format!("专辑 · {}", track.album);
                    muted(ui, album);
                }
                muted(
                    ui,
                    format!("{} · {} · 飞牛曲库", clock(track.duration), track.label()),
                );
                ui.horizontal_wrapped(|ui| {
                    if primary(ui, "播放").clicked() {
                        play = true;
                    }
                    if link(ui, "加入队尾").clicked() {
                        queue = true;
                    }
                    self.star(ui, &track);
                });
            });
        });
        if self.art.busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
        if play {
            self.play_list(vec![track.id.clone()], 0);
        }
        if queue {
            if self.db.queue.add(track.id.clone(), false) {
                self.changed("queue");
                self.tell("已加入播放队列");
            } else {
                self.tell("播放队列已满");
            }
        }
    }

    fn nas_tracks(&mut self, ui: &mut Ui, ids: Vec<String>) {
        if ids.is_empty() {
            muted(ui, "这里还没有曲目");
            return;
        }
        let mut play_all = false;
        let mut add_all = false;
        ui.horizontal_wrapped(|ui| {
            ui.label(
                RichText::new(format!("{} 首", ids.len()))
                    .strong()
                    .size(16.),
            );
            if primary(ui, "播放全部").clicked() {
                play_all = true;
            }
            if link(ui, "加入队尾").clicked() {
                add_all = true;
            }
        });
        if play_all {
            self.play_list(ids.clone(), 0);
        }
        if add_all {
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
        let width = (ui.available_width() - 14.).max(180.);
        let compact = width < 420.;
        let cover = if compact {
            34.
        } else if width < 540. {
            40.
        } else {
            44.
        };
        let duration = if compact {
            38.
        } else if width < 540. {
            44.
        } else {
            52.
        };
        let detail = 30.;
        let star = 28.;
        let menu = 52.;
        let gap = if compact { 4. } else { 6. };
        let text = (width - cover - duration - detail - star - menu - gap * 5.).max(48.);
        let row_height = if compact { 52. } else { 56. };
        let mut detail_id: Option<String> = None;
        let mut play: Option<usize> = None;
        crate::scroll::vertical()
            .id_salt(("music.nas.tracks", self.view.value(), ids.len()))
            .auto_shrink([false, false])
            .show_rows(ui, row_height, ids.len(), |ui, range| {
                for i in range {
                    let Some(track) = self.db.tracks.get(&ids[i]).cloned() else {
                        continue;
                    };
                    ui.push_id(i, |ui| {
                        ui.allocate_ui_with_layout(
                            egui::vec2(ui.available_width(), row_height),
                            Layout::left_to_right(Align::Center),
                            |ui| {
                                ui.spacing_mut().item_spacing.x = gap;
                                let hit = self
                                    .cover(ui, &track, cover)
                                    .on_hover_text(format!("播放 {}", track.title));
                                if hit.clicked() {
                                    play = Some(i);
                                }
                                ui.allocate_ui_with_layout(
                                    egui::vec2(text, row_height - 8.),
                                    Layout::top_down(Align::Min),
                                    |ui| {
                                        ui.set_width(text);
                                        let title = ui
                                            .add(
                                                Label::new(
                                                    RichText::new(&track.title).strong().size(15.),
                                                )
                                                .truncate()
                                                .sense(Sense::click()),
                                            )
                                            .on_hover_text(&track.title);
                                        if title.clicked() {
                                            play = Some(i);
                                        }
                                        muted(ui, track.byline());
                                    },
                                );
                                ui.allocate_ui_with_layout(
                                    egui::vec2(duration, 28.),
                                    Layout::right_to_left(Align::Center),
                                    |ui| {
                                        ui.label(
                                            RichText::new(clock(track.duration)).weak().size(12.5),
                                        );
                                    },
                                );
                                if ui
                                    .add(
                                        Button::new(RichText::new("详情").size(12.))
                                            .frame(false)
                                            .min_size(egui::vec2(detail, 28.)),
                                    )
                                    .clicked()
                                {
                                    detail_id = Some(track.id.clone());
                                }
                                self.star(ui, &track);
                                ui.allocate_ui_with_layout(
                                    egui::vec2(menu, 28.),
                                    Layout::right_to_left(Align::Center),
                                    |ui| {
                                        ui.spacing_mut().item_spacing.x = 0.;
                                        self.track_menu(ui, &track, None);
                                    },
                                );
                            },
                        );
                    });
                }
            });
        if self.art.busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
        if let Some(id) = detail_id {
            self.remote.selected = Some(id);
        }
        if let Some(index) = play {
            self.play_list(ids, index);
        }
    }

    pub(super) fn new_list(&mut self, title: String, songs: Vec<String>) {
        if self.db.playlists.len() >= 256 {
            self.tell("歌单已满，请先整理已有歌单");
            return;
        }
        let title = library::label(&title).chars().take(80).collect::<String>();
        if title.is_empty() {
            self.tell("请填写歌单名");
            return;
        }
        let key = format!("playlist-{}", library::fresh());
        self.db.playlists.insert(
            key.clone(),
            List {
                title,
                songs,
                netease: false,
            },
        );
        self.changed(&key);
        self.go(Tab::List(key));
    }
    pub(super) fn lists(&mut self, ui: &mut Ui) {
        crate::scroll::vertical()
            .id_salt(("music.playlists", self.view.value()))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                section(ui, "我的歌单");
                if let Some(track) = self
                    .creating_for
                    .as_ref()
                    .and_then(|id| self.db.tracks.get(id))
                {
                    muted(ui, format!("新歌单会包含《{}》", track.title));
                }
                ui.horizontal_wrapped(|ui| {
                    let field = ui.add(
                        TextEdit::singleline(&mut self.list_title)
                            .hint_text("给歌单起名")
                            .desired_width(180.)
                            .char_limit(80),
                    );
                    if primary(ui, "新建歌单").clicked()
                        || field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter))
                    {
                        let ids = self
                            .creating_for
                            .iter()
                            .filter(|id| self.db.tracks.contains_key(*id))
                            .cloned()
                            .collect();
                        self.new_list(self.list_title.clone(), ids);
                    }
                    if self.db.current().is_some() && link(ui, "将队列存为歌单").clicked() {
                        self.new_list(self.list_title.clone(), self.db.queue.ids());
                    }
                    if link(ui, "本机收藏").clicked() {
                        self.go(Tab::Hearts);
                    }
                });
                if self.db.playlists.is_empty() {
                    ui.label("在歌曲的「更多」里添加到歌单，或直接把播放队列存下来。");
                }
                let mut open = None;
                let mut remove = None;
                for (id, list) in &self.db.playlists {
                    ui.push_id(id, |ui| {
                        card(ui).inner_margin(10).show(ui, |ui| {
                            ui.set_min_width(ui.available_width());
                            ui.horizontal_wrapped(|ui| {
                                if link(ui, &list.title).clicked() {
                                    open = Some(id.clone());
                                }
                                muted(ui, format!("{} 首", list.songs.len()));
                                ui.menu_button("管理", |ui| {
                                    ui.label("删除会同步至关联设备，音频文件会保留");
                                    if ui.button("确认删除歌单").clicked() {
                                        remove = Some(id.clone());
                                        ui.close_menu();
                                    }
                                });
                            });
                        });
                    });
                }
                if let Some(id) = open {
                    self.go(Tab::List(id));
                }
                if let Some(id) = remove {
                    if self.incoming.pending.contains_key(&id) {
                        self.tell("请先处理接续里同一歌单的待匹配版本");
                    } else {
                        self.db.playlists.remove(&id);
                        self.changed(&id);
                    }
                }
                section(ui, "网易云歌单");
                card(ui).show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    if primary(ui, "打开网易云歌单").clicked() {
                        self.go(Tab::Cloud);
                    }
                    muted(ui, "导入公开链接，或查看从手机同步的歌单");
                });
            });
    }

    pub(super) fn handoff(&mut self, ui: &mut Ui) {
        section(ui, "跨设备接续");
        ui.label("收到的队列等你确认后再替换。收藏、歌单和历史在曲库唯一匹配后自动合并，音频文件和连接信息留在原设备。");
        ui.horizontal_wrapped(|ui| {
            if link(ui, "添加本地曲库").clicked() {
                self.tasks.open(Pick::Folder);
            }
            if link(ui, "从飞牛查找").clicked() {
                self.open_nas();
            }
            if self.db.current().is_some() && link(ui, "更新队列进度").clicked() {
                if self.incoming.pending.contains_key("queue") {
                    self.tell("请先查看另一台设备的队列");
                } else {
                    self.changed("queue");
                }
            }
        });
        if self.incoming.pending.is_empty() {
            muted(ui, "暂无待确认的内容，设备授权和同步范围可在同步页调整。");
            return;
        }
        let mut open = None;
        crate::scroll::vertical()
            .id_salt(("music.handoff", self.view.value()))
            .show(ui, |ui| {
                let mut items = self.incoming.pending.iter().collect::<Vec<_>>();
                items.sort_by_key(|(key, p)| {
                    (key.as_str() != "queue", std::cmp::Reverse(p.modified))
                });
                for (id, snap) in items {
                    ui.push_id(id, |ui| {
                        card(ui).show(ui, |ui| {
                            ui.set_min_width(ui.available_width());
                            let detail = if id == "queue" {
                                format!(
                                    "{} · {} / {} 首 · {}",
                                    snap.songs.get(snap.index).map_or("", |s| s.title.as_str()),
                                    snap.index + 1,
                                    snap.songs.len(),
                                    clock(snap.ms)
                                )
                            } else if snap.played != 0 {
                                "播放历史 · 等待匹配".into()
                            } else {
                                format!("{} 首 · 等待匹配", snap.songs.len())
                            };
                            if entry(ui, &snap.title, &detail) {
                                open = Some(id.to_string());
                            }
                        });
                    });
                }
            });
        if let Some(id) = open {
            self.go(Tab::Match(id));
        }
    }

    pub(super) fn match_view(&mut self, ui: &mut Ui, key: &str) {
        let imported = self.imports.contains_key(key);
        let Some(snapshot) = self
            .imports
            .get(key)
            .or_else(|| self.incoming.pending.get(key))
        else {
            self.back();
            return;
        };
        let matched = self
            .matched
            .get_or_insert_with(|| snapshot.mapping(&self.db));
        let count = matched.playable.len();
        let missed = matched.missing();
        let title = snapshot.title.clone();
        section(ui, &title);
        muted(
            ui,
            format!(
                "共 {} 首 · 可播放 {count} 首 · 缺少音频或版本不唯一 {missed} 首",
                snapshot.songs.len()
            ),
        );
        if key == "queue"
            && matched
                .slots
                .get(snapshot.index)
                .is_some_and(Option::is_none)
        {
            ui.label("原曲未匹配，接续将跳到下一首可用歌曲并从头开始。");
        }
        let mut accept = false;
        let mut dismiss = false;
        let mut store_list = false;
        let mut play = None;
        ui.horizontal_wrapped(|ui| {
            if count > 0 {
                if key == "queue" {
                    let action = if missed > 0 {
                        "跳过未匹配项，替换为此队列"
                    } else {
                        "接续到本机，替换当前队列"
                    };
                    accept = primary(ui, action)
                        .on_hover_text("停止当前播放，替换后点播放继续")
                        .clicked();
                } else {
                    if primary(ui, "播放已匹配曲目").clicked() {
                        play = Some(0);
                    }
                    if imported {
                        store_list = link(ui, "已匹配曲目存为歌单").clicked();
                    }
                }
            }
            ui.menu_button(
                if imported {
                    "移除导入"
                } else {
                    "忽略此次接续"
                },
                |ui| {
                    ui.label("仅从本机待处理列表移除");
                    if ui.button("确认移除").clicked() {
                        dismiss = true;
                        ui.close_menu();
                    }
                },
            );
        });
        crate::scroll::vertical()
            .id_salt(("music.match", self.view.value(), key))
            .show_rows(ui, 49., snapshot.songs.len(), |ui, range| {
                for i in range {
                    let s = &snapshot.songs[i];
                    let by = format!("{} · {}", s.artist, s.album);
                    ui.push_id(i, |ui| {
                        ui.horizontal(|ui| {
                            if let Some(slot) = matched.slots[i] {
                                if key == "queue" {
                                    if snapshot.index == i {
                                        ui.label(
                                            RichText::new(clock(snapshot.ms))
                                                .strong()
                                                .color(accent(ui)),
                                        );
                                    } else {
                                        muted(ui, "已匹配");
                                    }
                                } else if link(ui, "播放").clicked() {
                                    play = Some(slot);
                                }
                            } else {
                                muted(ui, "待匹配");
                            }
                            if key == "queue" {
                                ui.vertical(|ui| {
                                    ui.add(Label::new(RichText::new(&s.title).strong()).truncate());
                                    muted(ui, &by);
                                });
                            } else if entry(ui, &s.title, &by) {
                                if let Some(index) = matched.slots[i] {
                                    play = Some(index);
                                }
                            }
                        });
                    });
                }
            });
        if accept {
            if let Some(q) = snapshot.queue(matched) {
                self.cancel_player();
                self.timer = Timer::Off;
                self.db.queue = q;
                self.undo = None;
                self.db.hidden = false;
                self.incoming.pending.remove(key);
                self.dirty = true;
                self.go(Tab::Player);
            }
        } else if dismiss {
            self.imports.remove(key);
            self.incoming.pending.remove(key);
            self.dirty = true;
            self.back();
        } else if let Some(index) = play {
            let ids = matched.playable.clone();
            self.play_list(ids, index);
        } else if store_list {
            let ids = matched.playable.clone();
            self.new_list(title, ids);
        }
    }
}
