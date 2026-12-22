use super::{
    library::{self, clock, List},
    nas::{Query, Section},
    tasks::Pick,
    views::*,
    *,
};
use egui::{Label, RichText, ScrollArea, TextEdit, Ui};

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
        ScrollArea::vertical().id_salt("music.nas.connection").show(ui,|ui|{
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
                    self.remote.parent = None;
                    self.browse(Query {
                        section: group,
                        index: 0,
                    });
                }
            }
            if link(ui, "连接设置").clicked() {
                self.go(Tab::Settings);
            }
        });
        ui.horizontal_wrapped(|ui| {
            let field = ui.add(
                TextEdit::singleline(&mut self.remote.search)
                    .char_limit(100)
                    .hint_text("在飞牛里搜索歌曲")
                    .desired_width(210.),
            );
            if link(ui, "搜索").clicked()
                || field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter))
            {
                let term = self.remote.search.trim().to_string();
                if !term.is_empty() {
                    self.remote.parent = None;
                    self.browse(Query {
                        section: Section::Search(term),
                        index: 0,
                    });
                }
            }
            if link(ui, "刷新").clicked() {
                self.art = Default::default();
                self.browse(self.remote.query.clone());
            }
            let page = self.remote.query.index;
            if page > 0 || self.remote.page.as_ref().is_some_and(|p| p.more) {
                if page > 0 && link(ui, "上一页").clicked() {
                    self.browse(Query {
                        section: self.remote.query.section.clone(),
                        index: page - 1,
                    });
                }
                muted(ui, format!("第 {} 页", page + 1));
                if self.remote.page.as_ref().is_some_and(|p| p.more) && link(ui, "下一页").clicked()
                {
                    self.browse(Query {
                        section: self.remote.query.section.clone(),
                        index: page.saturating_add(1),
                    });
                }
            }
        });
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
        let Some(page) = self.remote.page.as_ref() else {
            ui.label("尚无结果，点刷新重试");
            return;
        };
        if !page.tracks.is_empty() {
            let ids = page.tracks.iter().map(|t| t.id.clone()).collect();
            if let Section::Group(g) = &self.remote.query.section {
                section(ui, &g.title);
            }
            self.tracks(ui, ids, "");
            return;
        }
        if page.groups.is_empty() {
            ui.label("这一页没有音乐");
            return;
        }
        let mut open = None;
        let Some(profile) = self.remote.profile.as_ref() else {
            return;
        };
        ScrollArea::vertical()
            .id_salt((
                "music.nas",
                self.remote.query.section.label(),
                self.remote.query.index,
            ))
            .auto_shrink([false, false])
            .show_rows(ui, 63., page.groups.len(), |ui, range| {
                for i in range {
                    let group = &page.groups[i];
                    ui.push_id(i, |ui| {
                        ui.horizontal(|ui| {
                            let image = if self.db.nas_art {
                                self.art.group(group, profile)
                            } else {
                                None
                            };
                            let hit = sleeve(ui, &group.id, image, 53.);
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
                            if entry(ui, &group.title, &parts.join("  ·  ")) || hit.clicked() {
                                open = Some(group.clone());
                            }
                        });
                    });
                }
            });
        if self.art.busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
        if let Some(group) = open {
            self.remote.parent = Some(self.remote.query.clone());
            self.browse(Query {
                section: Section::Group(group),
                index: 0,
            });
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
        ScrollArea::vertical()
            .id_salt("music.playlists")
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
        ScrollArea::vertical()
            .id_salt("music.handoff")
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
        ScrollArea::vertical()
            .id_salt(("music.match", key))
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
