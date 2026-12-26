use super::*;
use crate::pages::books::runtime::{accent, action, confidential, surface};
use egui::{RichText, Ui};

enum Request {
    Listen(Choice),
    Toggle,
    Restore,
    Remove(String),
}
fn short(s: &str, limit: usize) -> String {
    let mut iter = s.chars();
    let text = iter.by_ref().take(limit).collect::<String>();
    if iter.next().is_some() {
        format!("{text}…")
    } else {
        text
    }
}
impl Rack {
    fn reset_ui(&mut self) {
        self.query.clear();
        self.limit = 0;
        self.picking = None;
        self.confirm = None;
        self.remove = None;
        self.adding = false;
        self.message.clear();
    }
    fn stage(&mut self, db: &Library, id: &str, index: Option<usize>) {
        match self.choose(db, id, index) {
            Ok(choice) => self.confirm = Some(choice),
            Err(e) => self.message = e.into(),
        }
    }
    fn more(&mut self, ui: &mut Ui, count: usize) {
        if count > self.limit + 40
            && ui
                .button(format!("显示更多 · 剩余 {} 项", count - self.limit - 40))
                .clicked()
        {
            self.limit += 40;
        }
    }
    fn filter(&mut self, ui: &mut Ui, hint: &str) -> String {
        let f = egui::TextEdit::singleline(&mut self.query)
            .char_limit(100)
            .hint_text(hint)
            .desired_width((ui.available_width() - 22.).clamp(120., 480.))
            .margin(egui::vec2(10., 8.));
        if confidential(ui, f).changed() {
            self.limit = 0;
        }
        self.query.trim().to_lowercase()
    }
    fn add(&mut self, ui: &mut Ui, db: &Library) {
        ui.strong("选一张已有歌单放进书房");
        ui.weak("只关联歌单，不复制音频。可选由本机或飞牛录音组成的歌单。没有合适的歌单时，可先在音乐里创建。");
        let q = self.filter(ui, "筛选歌单名");
        let rows: Vec<_> = db
            .playlists
            .iter()
            .filter(|(_, p)| p.title.to_lowercase().contains(&q))
            .collect();
        if rows.is_empty() {
            ui.weak("没有匹配的歌单。");
        }
        let mut add = None;
        for (id, list) in rows.iter().copied().take(self.limit + 40) {
            ui.push_id(id, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        ui.strong(short(&list.title, 36));
                        ui.weak(format!("{} 集", list.songs.len()));
                        if self.books.contains_key(id) {
                            ui.colored_label(accent(ui), "已加入");
                        } else if ui
                            .add_enabled(
                                !list.songs.is_empty() && list.songs.len() <= library::LIMIT,
                                egui::Button::new("放入书房"),
                            )
                            .clicked()
                        {
                            add = Some(id.clone());
                        }
                    });
                });
            });
        }
        self.more(ui, rows.len());
        if let Some(id) = add {
            self.books.insert(id, Mark::default());
            self.dirty = true;
            self.reset_ui();
            self.message = "有声书已加入，可选择第一集开始听。".into();
        }
    }
    fn episodes(&mut self, ui: &mut Ui, db: &Library, id: &str) {
        let Some(list) = db.playlists.get(id) else {
            ui.weak(NO_LIST);
            return;
        };
        ui.label(RichText::new(short(&list.title, 52)).size(20.).strong());
        let q = self.filter(ui, "搜索集数、标题、作者");
        let rows: Vec<_> = list
            .songs
            .iter()
            .enumerate()
            .filter_map(|(i, key)| {
                let track = db.tracks.get(key)?;
                (q.is_empty() || (i + 1).to_string().contains(&q) || track.matches(&q))
                    .then_some((i, track))
            })
            .collect();
        let current = self
            .books
            .get(id)
            .filter(|m| !m.track.is_empty())
            .and_then(|m| m.resume(list).ok());
        ui.weak(format!(
            "共 {} 集，匹配 {} 集",
            list.songs.len(),
            rows.len()
        ));
        for (i, track) in rows.iter().copied().take(self.limit + 40) {
            surface(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(accent(ui), format!("{:02}", i + 1));
                    ui.strong(short(&track.title, 44));
                    ui.weak(short(&track.artist, 28));
                    if track.duration > 0 {
                        ui.weak(library::clock(track.duration));
                    }
                    if let Some((_, t)) = current.filter(|(n, _)| *n == i) {
                        if ui
                            .button(format!("从 {} 续听", library::clock(t)))
                            .clicked()
                        {
                            self.stage(db, id, None);
                        }
                    }
                    if ui.button("从头听").clicked() {
                        self.stage(db, id, Some(i));
                    }
                });
            });
        }
        self.more(ui, rows.len());
    }
    fn library(&mut self, ui: &mut Ui, db: &Library, playing: bool) -> Option<Request> {
        let mut request = None;
        if self.books.is_empty() {
            surface(ui).show(ui,|ui|{
                ui.set_width(ui.available_width());
                ui.heading("从一张歌单开始听书");
                ui.label("选一张有声读物歌单放入书房。每本书单独记住听到的那一集和位置，重开应用可手动续听。");
                if action(ui,"选择歌单").clicked(){self.adding=true;}
            });
            return None;
        }
        let q = self.filter(ui, "筛选有声书");
        let mut rows: Vec<_> = self
            .books
            .keys()
            .filter_map(|id| {
                let title = db
                    .playlists
                    .get(id)
                    .map_or("歌单已移除", |l| l.title.as_str());
                title
                    .to_lowercase()
                    .contains(&q)
                    .then_some((title, id.clone()))
            })
            .collect();
        rows.sort_by_key(|(t, k)| {
            (
                !self.active.as_ref().is_some_and(|a| a.list == *k),
                t.to_lowercase(),
            )
        });
        if rows.is_empty() {
            ui.weak("没有匹配的有声书。");
        }
        for (title, id) in rows.iter().take(self.limit + 40) {
            let active = self.active.as_ref().is_some_and(|a| &a.list == id);
            ui.push_id(id, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        ui.label(RichText::new(short(title, 40)).size(19.).strong());
                        if active {
                            ui.colored_label(accent(ui), if playing { "正在听" } else { "已暂停" });
                        }
                        if let Some(l) = db.playlists.get(id) {
                            ui.weak(format!("{} 集", l.songs.len()));
                        }
                    });
                    if let Some(list) = db.playlists.get(id) {
                        let mark = &self.books[id];
                        let resume = mark.resume(list);
                        let label = if mark.finished {
                            "重新听"
                        } else if mark.track.is_empty() {
                            "开始听"
                        } else {
                            "续听"
                        };
                        match resume {
                            Ok((i, ms)) => {
                                if let Some(track) =
                                    list.songs.get(i).and_then(|t| db.tracks.get(t))
                                {
                                    if mark.finished {
                                        ui.weak("已听完");
                                    }
                                    ui.horizontal_wrapped(|ui| {
                                        ui.strong(format!("第 {} 集", i + 1));
                                        ui.label(short(&track.title, 50));
                                        ui.weak(format!(
                                            "{} / {}",
                                            library::clock(ms),
                                            library::clock(track.duration)
                                        ));
                                    });
                                    let fraction = if track.duration > 0 {
                                        ms as f32 / track.duration as f32
                                    } else {
                                        0.
                                    };
                                    let progress = if mark.finished {
                                        1.
                                    } else {
                                        (i as f32 + fraction.clamp(0., 1.))
                                            / list.songs.len() as f32
                                    };
                                    ui.add(
                                        egui::ProgressBar::new(progress)
                                            .desired_height(5.)
                                            .fill(accent(ui)),
                                    );
                                }
                            }
                            Err(e) => {
                                ui.weak(e);
                            }
                        }
                        ui.horizontal_wrapped(|ui| {
                            if active && !self.books[id].finished {
                                if action(ui, if playing { "暂停" } else { "继续播放" }).clicked()
                                {
                                    request = Some(Request::Toggle);
                                }
                            } else if resume.is_ok() && action(ui, label).clicked() {
                                self.stage(db, id, None);
                            }
                            if ui.button("选集").clicked() {
                                self.reset_ui();
                                self.picking = Some(id.clone());
                            }
                            if ui.button("移出书房").clicked() {
                                self.remove = Some(id.clone());
                            }
                        });
                    } else {
                        ui.weak(NO_LIST);
                        if ui.button("移除记录").clicked() {
                            self.remove = Some(id.clone());
                        }
                    }
                    if self.remove.as_ref() == Some(id) {
                        ui.label(
                            "移除这本书的续听记录？正在听的这本会停止播放，原歌单与音频保留。",
                        );
                        ui.horizontal_wrapped(|ui| {
                            if ui.button("确认移除").clicked() {
                                request = Some(Request::Remove(id.clone()));
                            }
                            if ui.button("取消").clicked() {
                                self.remove = None;
                            }
                        });
                    }
                });
            });
        }
        self.more(ui, rows.len());
        request
    }

    fn show(
        &mut self,
        ui: &mut Ui,
        db: &Library,
        playing: bool,
        stream: bool,
        preview: bool,
    ) -> Option<Request> {
        let mut req = None;
        ui.horizontal_wrapped(|ui| {
            if self.adding || self.picking.is_some() || self.confirm.is_some() {
                if ui.button("‹ 我的有声书").clicked() {
                    self.reset_ui();
                }
            } else {
                if ui.button("＋ 添加有声书").clicked() {
                    self.reset_ui();
                    self.adding = true;
                }
                ui.weak(format!("共 {} 本", self.books.len()));
            }
            if self.controls(db, stream) && ui.button("恢复之前的音乐队列").clicked() {
                req = Some(Request::Restore);
            }
        });
        if !self.message.is_empty() {
            ui.weak(&self.message);
        }
        let kind = if self.confirm.is_some() {
            3
        } else if self.adding {
            2
        } else if self.picking.is_some() {
            1
        } else {
            0
        };
        crate::scroll::vertical().id_salt(("listen-books",kind)).auto_shrink([false,false]).show(ui,|ui|{
            if let Some(ask)=self.confirm.clone(){
                let Some(list)=db.playlists.get(&ask.list)else{self.confirm=None;self.message=NO_LIST.into();return;};
                if order(&list.songs)!=ask.order{self.confirm=None;self.message=CHANGED.into();return;}
                let Some(t)=list.songs.get(ask.index).and_then(|id|db.tracks.get(id))else{self.confirm=None;self.message=CHANGED.into();return;};
                surface(ui).show(ui,|ui|{
                    ui.set_width(ui.available_width());
                    ui.heading("切换到听书队列");
                    ui.strong(short(&list.title,48));
                    ui.label(format!("第 {} 集   {}    从 {} 开始",ask.index+1,short(&t.title,50),library::clock(ask.ms)));
                    ui.weak("会按顺序播放整张歌单。续听书签仅保存在本机，播放队列和历史沿用音乐同步设置。编辑队列前可以恢复之前的音乐队列。");
                    if stream{ui.weak("正在试听的单曲会停止，恢复时只恢复原音乐队列。");}
                    if preview{ui.weak("预览模式不启动播放。");}
                    ui.horizontal_wrapped(|ui|{
                        if ui.add_enabled(!preview,egui::Button::new("确认播放")).clicked(){req=Some(Request::Listen(ask));}
                        if ui.button("取消").clicked(){self.confirm=None;}
                    });
                });
            }else if self.adding{
                self.add(ui,db);
            }else if let Some(id)=self.picking.clone(){
                self.episodes(ui,db,&id);
            }else if let Some(r)=self.library(ui,db,playing){
                req=Some(r);
            }
        });
        req
    }
}
impl Music {
    pub(crate) fn audiobooks_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if self.unreadable || self.audio.invalid {
            ui.weak("音乐库或续听记录暂时无法读取，已保留原资料。");
            return;
        }
        if !cx.store.enabled("books") || !cx.store.enabled("music") {
            return;
        }
        self.audio.load(cx.store);
        let playing = self.running();
        let cmd = self.audio.show(
            ui,
            &self.db,
            playing,
            self.online.is_some(),
            cx.store.is_preview(),
        );
        let clicked = cmd.is_some();
        match cmd {
            Some(Request::Listen(choice)) => self.listen_to(choice, cx),
            Some(Request::Restore) => self.restore_music(),
            Some(Request::Toggle) if !cx.store.is_preview() => self.toggle(),
            Some(Request::Remove(id)) => {
                if self.audio.active.as_ref().is_some_and(|r| r.list == id) {
                    self.restore_music();
                }
                self.audio.books.remove(&id);
                self.audio.dirty = true;
                self.audio.reset_ui();
            }
            _ => {}
        }
        if clicked || self.audio.dirty && self.audio.active.is_none() {
            self.audio.persist(cx, true);
        }
    }
}
