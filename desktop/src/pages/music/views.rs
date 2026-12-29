mod navigation;
mod table;

use super::{
    library::{self, clock, fold, Source},
    tasks::Pick,
    *,
};
use egui::{
    vec2, Align, Button, Color32, Frame, Label, Layout, Response, RichText, Sense, TextureHandle,
    Ui, Vec2,
};

pub(super) const DETAIL_MAX_WIDTH: f32 = 760.;
pub(super) const CLOUD_WALL_GAP: f32 = 14.;

pub(super) fn detail_width(width: f32) -> f32 {
    width.max(1.).min(DETAIL_MAX_WIDTH)
}

pub(super) fn cloud_wall_grid(width: f32, count: usize) -> (usize, f32) {
    packed_grid(width - 16., 140., 220., count, CLOUD_WALL_GAP)
}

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
        .fill(ui.visuals().window_fill)
        .stroke(ui.visuals().window_stroke)
        .corner_radius(11)
        .inner_margin(14)
}
pub(super) fn primary(ui: &mut Ui, title: &str) -> Response {
    let hit = ui
        .add(
            Button::new(RichText::new(title).strong().color(Color32::WHITE))
                .fill(Color32::from_rgb(16, 111, 99))
                .stroke(egui::Stroke::NONE)
                .corner_radius(8)
                .min_size(vec2(68., 34.)),
        )
        .on_hover_cursor(egui::CursorIcon::PointingHand);
    if hit.hovered() || hit.has_focus() {
        ui.painter().rect_stroke(
            hit.rect.expand(2.),
            10,
            (1.5, accent(ui)),
            egui::StrokeKind::Inside,
        );
    }
    hit
}

pub(super) fn play_button(ui: &mut Ui, title: &str) -> Response {
    let label = ui.painter().layout_no_wrap(
        title.to_owned(),
        egui::FontId::proportional(15.),
        Color32::WHITE,
    );
    let (r, hit) = ui.allocate_exact_size(vec2(label.size().x + 45., 35.), Sense::click());
    hit.widget_info(|| egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), title));
    let p = ui.painter_at(r.expand(3.));
    let fill = if hit.hovered() || hit.is_pointer_button_down_on() {
        Color32::from_rgb(5, 93, 85)
    } else {
        Color32::from_rgb(9, 113, 99)
    };
    p.rect_filled(r, 9, fill);
    if hit.has_focus() {
        p.rect_stroke(
            r.expand(2.),
            11,
            (1.5, accent(ui)),
            egui::StrokeKind::Inside,
        );
    }
    songbook::triangle(&p, r.left_center() + vec2(17., 0.), Color32::WHITE);
    p.galley(
        r.left_center() + vec2(29., -label.size().y * 0.5),
        label,
        Color32::WHITE,
    );
    hit.on_hover_cursor(egui::CursorIcon::PointingHand)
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

/// Shared responsive grid math: cells keep a readable minimum width and the
/// grid never stretches a few covers across the whole window with huge gaps.
pub(super) fn packed_grid(
    width: f32,
    min_cell: f32,
    max_cell: f32,
    count: usize,
    gap: f32,
) -> (usize, f32) {
    let width = width.max(1.);
    let min_cell = min_cell.max(1.);
    let gap = gap.max(0.);
    let cols = (((width + gap) / (min_cell + gap)).floor() as usize).clamp(1, count.max(1));
    let cell =
        ((width - gap * (cols.saturating_sub(1)) as f32) / cols as f32).clamp(1., max_cell.max(1.));
    (cols, cell)
}

pub(super) fn home_cover_grid(width: f32, count: usize) -> (usize, f32) {
    packed_grid(width, 132., 200., count, 12.)
}
pub(super) fn section(ui: &mut Ui, title: &str) {
    ui.add_space(9.);
    ui.label(RichText::new(title).size(19.).strong());
    ui.add_space(4.);
}
pub(super) fn filter_button(ui: &Ui, title: &str, chosen: bool) -> Button<'static> {
    Button::new(RichText::new(title.to_owned()).size(14.).color(if chosen {
        accent(ui)
    } else {
        ui.visuals().text_color()
    }))
    .fill(if chosen {
        soft(ui)
    } else {
        Color32::TRANSPARENT
    })
    .stroke(if chosen {
        egui::Stroke::NONE
    } else {
        ui.visuals().window_stroke
    })
    .corner_radius(8)
    .min_size(vec2(46., 32.))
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
            .min_size(vec2(
                if ui.max_rect().width() < 360. {
                    49.
                } else {
                    55.
                },
                32.,
            ))
            .corner_radius(8),
    )
    .on_hover_cursor(egui::CursorIcon::PointingHand)
}
/// Leaves submission to the caller. Only a deliberate clear should leave a NAS results page.
pub(super) struct SearchAction {
    pub submitted: bool,
    pub cleared: bool,
    pub field: Response,
}

pub(super) fn search_box(
    ui: &mut Ui,
    salt: impl std::hash::Hash,
    value: &mut String,
    hint: &str,
    width: f32,
    limit: usize,
) -> SearchAction {
    let id = ui.make_persistent_id(salt);
    let width = width.min(ui.max_rect().width()).max(96.);
    let shortcut = if cfg!(target_os = "macos") {
        "⌘F"
    } else {
        "Ctrl+F"
    };
    if ui.is_enabled()
        && !ui.ctx().is_context_menu_open()
        && !ui.memory(|m| m.any_popup_open() || m.top_modal_layer().is_some())
        && ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F))
    {
        ui.memory_mut(|m| m.request_focus(id));
    }
    let (rect, surface) = ui.allocate_exact_size(vec2(width, 36.), Sense::click());
    let p = ui.painter_at(rect);
    let bg = p.add(egui::Shape::Noop);
    let center = rect.center();
    let cue = width >= 330. && value.is_empty() && !ui.memory(|m| m.has_focus(id));
    let edit_rect = egui::Rect::from_min_max(
        rect.min + vec2(34., 0.),
        rect.max - vec2(if cue { 61. } else { 33. }, 0.),
    );
    let mut inner = ui.new_child(
        egui::UiBuilder::new()
            .max_rect(edit_rect)
            .layout(Layout::left_to_right(Align::Center)),
    );
    inner.shrink_clip_rect(edit_rect);
    let mut field = inner.add(
        egui::TextEdit::singleline(value)
            .id(id)
            .frame(false)
            .margin(egui::Margin::ZERO)
            .font(egui::FontId::proportional(14.5))
            .char_limit(limit)
            .hint_text(
                RichText::new(hint)
                    .size(14.)
                    .color(if ui.visuals().dark_mode {
                        Color32::from_rgb(166, 184, 202)
                    } else {
                        Color32::from_rgb(93, 111, 134)
                    }),
            )
            .desired_width(inner.available_width()),
    );
    if surface.clicked() {
        field.request_focus();
    }
    let hover = field.hovered() || surface.hovered();
    let ink = if field.has_focus() || hover {
        accent(ui)
    } else {
        songbook::secondary(ui)
    };
    let stroke = if field.has_focus() {
        egui::Stroke::new(1.5_f32, ink)
    } else if hover {
        egui::Stroke::new(
            1_f32,
            ink.lerp_to_gamma(ui.visuals().window_stroke.color, 0.45),
        )
    } else {
        ui.visuals().window_stroke
    };
    p.set(
        bg,
        egui::Shape::rect_filled(rect, 9, ui.visuals().extreme_bg_color),
    );
    p.rect_stroke(rect, 9, stroke, egui::StrokeKind::Inside);
    let lens = egui::pos2(rect.left() + 18., center.y - 1.);
    p.circle_stroke(lens, 6., (1.6, ink));
    p.line_segment([lens + vec2(4.3, 4.3), lens + vec2(8., 8.)], (1.6, ink));
    let mut cleared = false;
    if !value.is_empty() {
        let c = egui::pos2(rect.right() - 19., center.y);
        let x = ui
            .interact(
                egui::Rect::from_center_size(c, Vec2::splat(28.)),
                id.with("clear"),
                Sense::click(),
            )
            .on_hover_cursor(egui::CursorIcon::PointingHand)
            .on_hover_text("清除搜索");
        x.widget_info(|| {
            egui::WidgetInfo::labeled(egui::WidgetType::Button, ui.is_enabled(), "清除搜索")
        });
        p.circle_filled(
            c,
            10.,
            if x.hovered() || x.has_focus() {
                soft(ui)
            } else {
                ui.visuals().faint_bg_color
            },
        );
        for dy in [-3.5, 3.5] {
            p.line_segment([c - vec2(3.5, dy), c + vec2(3.5, dy)], (1.5, ink));
        }
        if x.clicked() {
            value.clear();
            field.mark_changed();
            field.request_focus();
            cleared = true;
        }
    } else if cue && !field.has_focus() {
        let key = egui::Rect::from_center_size(rect.right_center() - vec2(32., 0.), vec2(48., 22.));
        p.rect_filled(key, 5, ui.visuals().faint_bg_color);
        p.text(
            key.center(),
            egui::Align2::CENTER_CENTER,
            shortcut,
            egui::FontId::proportional(12.),
            songbook::secondary(ui),
        );
    }
    SearchAction {
        submitted: field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)),
        cleared,
        field,
    }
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
                .corner_radius((side * 0.13).round().min(12.) as u8)
                .sense(Sense::click()),
        )
    } else {
        let (rect, response) = ui.allocate_exact_size(Vec2::splat(side), Sense::click());
        landing::playlist_cover(ui, rect, id, landing::ArtKind::Playlist);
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
        let r = sleeve(
            ui,
            if t.album.is_empty() {
                &t.title
            } else {
                &t.album
            },
            tex,
            size,
        );
        if self.art_busy() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
        r
    }
    fn art_busy(&self) -> bool {
        self.art.busy()
    }

    fn navigation(&mut self, ui: &mut Ui, wide: bool) {
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing.x = 6.;
            ui.spacing_mut().button_padding.x = if wide { 11. } else { 7. };
            if self.tab != Tab::Home {
                let (r, hit) = ui.allocate_exact_size(Vec2::splat(34.), Sense::click());
                hit.widget_info(|| {
                    egui::WidgetInfo::labeled(egui::WidgetType::Button, true, "返回")
                });
                let c = r.center();
                ui.painter().rect_filled(
                    r,
                    8,
                    if hit.hovered() || hit.has_focus() {
                        soft(ui)
                    } else {
                        ui.visuals().window_fill
                    },
                );
                ui.painter().add(egui::Shape::line(
                    vec![c + vec2(2., -6.), c - vec2(4., 0.), c + vec2(2., 6.)],
                    (1.8, ui.visuals().text_color()),
                ));
                let back = if self.tab == Tab::Cloud && self.cloud.open.is_some() {
                    "返回歌单列表"
                } else {
                    "返回"
                };
                if hit
                    .on_hover_cursor(egui::CursorIcon::PointingHand)
                    .on_hover_text(back)
                    .clicked()
                {
                    self.back();
                }
            }
            ui.label(RichText::new("音乐").size(25.).strong());
            if wide {
                ui.add_space(8.);
                muted(
                    ui,
                    format!(
                        "曲库 {} 首   ·   歌单 {} 张",
                        self.db.tracks.len(),
                        self.db.playlists.len()
                    ),
                );
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    self.music_actions(ui)
                });
            } else {
                self.music_actions(ui);
            }
        });
        if !wide {
            self.music_tabs(ui);
        }
        ui.add_space(3.);
        self.import_status(ui);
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

    fn music_tabs(&mut self, ui: &mut Ui) {
        card(ui).inner_margin(3).show(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing.x = 3.;
                ui.spacing_mut().button_padding.x = 6.;
                let selected = match self.tab {
                    Tab::Listen | Tab::Nas | Tab::Settings => Tab::Listen,
                    Tab::Local
                    | Tab::All
                    | Tab::Offline
                    | Tab::Hearts
                    | Tab::Recent
                    | Tab::Frequent => Tab::Local,
                    _ => Tab::Home,
                };
                for (page, title) in [
                    (Tab::Home, "歌单与下载"),
                    (Tab::Local, "本机"),
                    (Tab::Listen, "在线听"),
                ] {
                    if tab(ui, title, selected == page).clicked() {
                        self.choose_source(page);
                    }
                }
                ui.menu_button("更多", |ui| self.library_links(ui, true));
            });
        });
    }

    fn music_actions(&mut self, ui: &mut Ui) {
        if ui
            .add(filter_button(ui, "播放设置", false).fill(ui.visuals().window_fill))
            .clicked()
        {
            self.panel = Some(details::Panel::Preferences);
        }
        if self.current_track().is_some() {
            if tab(ui, "播放页", self.tab == Tab::Player).clicked() {
                self.go(Tab::Player);
            }
            if tab(
                ui,
                &format!("队列 {}", self.active_queue().slots.len()),
                self.tab == Tab::Queue,
            )
            .clicked()
            {
                self.go(Tab::Queue);
            }
            if self.db.hidden && ui.button("显示播放条").clicked() {
                self.player_session = true;
                self.db.hidden = false;
                self.dirty = true;
            }
        }
        if self.tab != Tab::Player && self.tab != Tab::Cloud {
            self.import_menu(ui);
        }
    }

    fn import_status(&mut self, ui: &mut Ui) {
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
    }

    fn import_menu(&mut self, ui: &mut Ui) {
        ui.add_enabled_ui(!self.tasks.busy(), |ui| {
            ui.menu_button("导入", |ui| {
                if ui.button("网易云歌单").clicked() {
                    self.go(Tab::Cloud);
                    ui.close_menu();
                }
                for (title, kind) in [("音乐文件", Pick::Files), ("整个文件夹", Pick::Folder)]
                {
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
        self.sync_view_auth(cx.store);
        if self.cloud.sync_auth(cx.store) {
            self.matched = None;
        }
        self.sync_cloud_state();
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
        let has_global = !cx.query.trim().is_empty();
        ui.scope(|ui| {
            ui.set_width(ui.available_width());
            if self.panel.is_some() {
                self.music_panel(ui, cx.store);
            } else if has_global {
                section(ui, "搜索音乐");
                self.tracks(ui, self.db.sort_ids.clone(), cx.query.trim());
            } else {
                let wide = ui.available_width() >= 862. && ui.available_height() >= 380.;
                if self.tab != Tab::Player {
                    self.navigation(ui, wide);
                } else {
                    self.import_status(ui);
                }
                let split = wide && self.tab != Tab::Player;
                let mut body = self.browser_body(ui, split);
                let ui = &mut body;
                match self.tab.clone() {
                    Tab::Queue if self.online.is_some() => self.session_queue(ui),
                    Tab::Local
                    | Tab::All
                    | Tab::Offline
                    | Tab::Hearts
                    | Tab::Recent
                    | Tab::Frequent
                    | Tab::List(_)
                    | Tab::Queue => self.catalog(ui, split),
                    Tab::Home => self.home(ui, split),
                    Tab::Listen => self.listen(ui),
                    Tab::Cloud => self.cloud_page(ui, cx),
                    Tab::Nas => self.nas_view(ui),
                    Tab::Settings => self.nas_settings(ui, cx.store),
                    Tab::Lists => self.lists(ui),
                    Tab::Player => self.now(ui),
                    Tab::Handoff => self.handoff(ui),
                    Tab::Match(key) => self.match_view(ui, &key),
                }
            }
        });
        self.save(cx);
    }

    pub(super) fn preview_section(&mut self, ui: &mut Ui, title: &str, tab: Tab, ids: &[String]) {
        ui.push_id(&tab, |ui| {
            ui.horizontal(|ui| {
                section(ui, title);
                muted(ui, format!("{} 首", ids.len()));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if link(ui, "查看全部").clicked() {
                        self.go(tab.clone());
                    }
                });
            });
            if tab == Tab::Frequent {
                for (i, id) in ids.iter().take(4).enumerate() {
                    if let Some(t) = self.db.tracks.get(id).cloned() {
                        ui.push_id(i, |ui| self.row(ui, &t, i, ids, table::Kind::Frequent));
                    }
                }
                return;
            }
            if ids.is_empty() {
                return;
            }
            let width = (ui.available_width() - 12.).max(160.);
            let gap = 12.;
            let (cols, cell) = home_cover_grid(width, ids.len());
            let row_height = cell + 58.;
            let mut play = None;
            // The shelf is a preview. Clicking a cover still queues the full
            // ordered collection, including tracks beyond the visible row.
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = gap;
                for index in 0..cols {
                    let Some(id) = ids.get(index) else {
                        continue;
                    };
                    let Some(t) = self.db.tracks.get(id).cloned() else {
                        continue;
                    };
                    ui.allocate_ui_with_layout(
                        vec2(cell, row_height),
                        Layout::top_down(Align::Min),
                        |ui| {
                            ui.set_width(cell);
                            let hit = self
                                .cover(ui, &t, cell)
                                .on_hover_cursor(egui::CursorIcon::PointingHand)
                                .on_hover_text(format!("播放 {}", t.title));
                            hit.widget_info(|| {
                                egui::WidgetInfo::labeled(
                                    egui::WidgetType::Button,
                                    ui.is_enabled(),
                                    format!("播放 {}", t.title),
                                )
                            });
                            if hit.hovered() || hit.has_focus() {
                                let at = hit.rect.right_bottom() - vec2(24., 24.);
                                ui.painter()
                                    .circle_filled(at, 17., Color32::from_rgb(16, 111, 99));
                                songbook::triangle(ui.painter(), at, Color32::WHITE);
                            }
                            let label = ui
                                .add(
                                    Label::new(RichText::new(&t.title).strong().size(15.))
                                        .truncate()
                                        .sense(Sense::click()),
                                )
                                .on_hover_text(&t.title);
                            muted(ui, t.byline());
                            if hit.clicked() || label.clicked() {
                                play = Some(index);
                            }
                        },
                    );
                }
            });
            if let Some(index) = play {
                self.play_list(ids.to_vec(), index);
            }
        });
    }

    fn listen(&mut self, ui: &mut Ui) {
        ui.label(RichText::new("在线听").size(22.).strong());
        let connected = self.remote.profile.is_some();
        let server = |ui: &mut Ui| {
            card(ui)
                .show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    ui.label(RichText::new("飞牛曲库").size(18.).strong());
                    ui.label("浏览服务器上的专辑和歌单，按歌曲、歌手或专辑搜索。");
                    ui.add_space(5.);
                    primary(
                        ui,
                        if connected {
                            "浏览飞牛曲库"
                        } else {
                            "连接服务器"
                        },
                    )
                    .clicked()
                })
                .inner
        };
        let cloud = |ui: &mut Ui| {
            card(ui)
                .show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    ui.label(RichText::new("网易云歌单").size(18.).strong());
                    ui.label("使用已匹配的曲库录音。设备获得播放权限后，还可以在线播放。");
                    ui.add_space(5.);
                    ui.add(filter_button(ui, "网易云歌单点播", true)).clicked()
                })
                .inner
        };
        let (nas, playlists) = crate::scroll::vertical()
            .id_salt(("music.listen", self.view.value()))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                if ui.available_width() >= 660. {
                    ui.columns(2, |cols| (server(&mut cols[0]), cloud(&mut cols[1])))
                } else {
                    (server(ui), cloud(ui))
                }
            })
            .inner;
        if nas {
            self.open_nas();
        } else if playlists {
            self.go(Tab::Cloud);
        }
    }

    pub(super) fn local_tracks(&mut self) -> Vec<String> {
        let copies = self
            .offline
            .library(&self.db)
            .0
            .iter()
            .collect::<std::collections::HashSet<_>>();
        self.db
            .sort_ids
            .iter()
            .filter(|key| {
                copies.contains(*key)
                    || self
                        .db
                        .tracks
                        .get(*key)
                        .is_some_and(|t| matches!(&t.source, Source::Local(_)))
            })
            .cloned()
            .collect()
    }

    fn catalog(&mut self, ui: &mut Ui, split: bool) {
        let (title, ids) = match &self.tab {
            Tab::Local => {
                self.dropped_files(ui);
                ("本机音乐".into(), self.local_tracks())
            }
            Tab::Queue => ("播放队列".to_string(), self.db.queue.ids()),
            Tab::Offline => {
                let (ids, bytes) = self.offline.library(&self.db);
                (
                    format!("已离线 · {:.1} MB", *bytes as f64 / 1048576.),
                    ids.clone(),
                )
            }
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
        let list = if let Tab::List(key) = &self.tab {
            let texture = ids.first().and_then(|id| {
                self.art.track(
                    self.db.tracks.get(id)?,
                    self.db.stats.get(id),
                    self.remote.profile.as_ref().filter(|_| self.db.nas_art),
                    false,
                )
            });
            let source = if self.db.playlists.get(key).is_some_and(|l| l.netease) {
                "手机歌单"
            } else {
                "自建歌单"
            };
            let kind = if self.db.heart_entry.as_ref() == Some(key) {
                landing::ArtKind::Heart
            } else {
                landing::ArtKind::Playlist
            };
            let seconds = playlist_ui::total_seconds(
                ids.iter()
                    .map(|id| self.db.tracks.get(id).map_or(0, |t| t.duration / 1000)),
            );
            playlist_ui::banner(
                ui,
                key,
                &title,
                kind,
                texture,
                &playlist_ui::metadata(source, ids.len(), seconds),
            );
            true
        } else {
            false
        };
        let width = ui.available_width();
        ui.horizontal_wrapped(|ui| {
            if !list {
                ui.add(Label::new(RichText::new(&title).size(21.).strong()).wrap());
                muted(ui, format!("{} 首", ids.len()));
            }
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
                let search_width = if list || width < 495. {
                    width.min(450.)
                } else {
                    (width - 258.).clamp(196., 412.)
                };
                let search_id = ("music.rows.query", self.view.value(), self.tab.clone());
                if width >= 495. && !list {
                    ui.add_space((ui.available_size_before_wrap().x - search_width - 1.).max(0.));
                }
                search_box(
                    ui,
                    search_id,
                    &mut self.search,
                    "歌曲、歌手、专辑",
                    search_width,
                    usize::MAX,
                );
            }
        });
        if !split && matches!(self.tab, Tab::All | Tab::Local) && width >= 510. {
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().button_padding.x = 8.;
                if self.tab == Tab::Local && tab(ui, "全部曲库", false).clicked() {
                    self.go(Tab::All);
                }
                if tab(ui, "已离线", false).clicked() {
                    self.go(Tab::Offline);
                }
                if tab(ui, "最近", false).clicked() {
                    self.go(Tab::Recent);
                }
                if tab(ui, "常听", false).clicked() {
                    self.go(Tab::Frequent);
                }
                if tab(ui, "收藏", false).clicked() {
                    self.go(Tab::Hearts);
                }
            });
        }
        if self.tab == Tab::Local && ids.is_empty() {
            let height = ui.available_height().clamp(146., 226.);
            self.local_card(ui, height);
            return;
        }
        if self.tab == Tab::Offline {
            self.downloads(ui);
        }
        if self.tab == Tab::Hearts {
            ui.add(Label::new(RichText::new("收藏在本机写入，离线可用。开启收藏同步后，匹配的歌曲可跨设备同步。这里的操作不会改动网易云红心。").weak().size(13.)).wrap());
        }
        card(ui).inner_margin(12).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            self.tracks(ui, ids, &self.search.clone());
        });
    }

    pub(super) fn tracks(&mut self, ui: &mut Ui, mut ids: Vec<String>, search: &str) {
        let query = fold(search);
        ids.retain(|key| self.db.tracks.get(key).is_some_and(|t| t.matches(&query)));
        if ids.is_empty() {
            muted(
                ui,
                if query.is_empty() {
                    if self.tab == Tab::Offline {
                        "在歌曲详情中保存离线副本，就能在这里播放。"
                    } else {
                        "这里还没有歌曲"
                    }
                } else {
                    "没有匹配的歌曲"
                },
            );
            return;
        }
        let queue = self.panel.is_none() && self.tab == Tab::Queue && query.is_empty();
        if !queue {
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().button_padding.x = 9.;
                if play_button(ui, "播放全部").clicked() {
                    self.play_list(ids.clone(), 0);
                }
                if ui.add(filter_button(ui, "加入队尾", true)).clicked() {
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
                if !matches!(self.tab, Tab::Offline | Tab::Local)
                    && ui
                        .add(filter_button(ui, "批量离线", false))
                        .on_hover_text("把当前筛选结果保存到本机，自动跳过已有副本")
                        .clicked()
                {
                    self.batch_save(&ids);
                }
                if self.offline.busy() && link(ui, "任务进度").clicked() {
                    self.go(Tab::Offline);
                }
                if !query.is_empty() {
                    muted(ui, format!("匹配 {} 首", ids.len()));
                }
            });
        }
        let kind = if queue {
            table::Kind::Queue
        } else if self.tab == Tab::Frequent {
            table::Kind::Frequent
        } else {
            table::Kind::Library
        };
        self.track_table(
            ui,
            &ids,
            kind,
            (
                "music.rows",
                self.view.value(),
                self.tab.clone(),
                query.as_str(),
            ),
        );
    }

    pub(super) fn star(&mut self, ui: &mut Ui, t: &Track) {
        let liked = self.db.hearts.contains(&t.id);
        let star = ui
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
            .on_hover_cursor(egui::CursorIcon::PointingHand);
        let verb = if liked {
            "移出本机收藏"
        } else {
            "加入本机收藏"
        };
        star.widget_info(|| {
            egui::WidgetInfo::selected(
                egui::WidgetType::SelectableLabel,
                ui.is_enabled(),
                liked,
                format!("{} · {}", verb, t.title),
            )
        });
        if star
            .on_hover_text(format!(
                "{verb}。本机写入，离线可用。开启收藏同步后匹配项可跨设备同步，不改动网易云红心。"
            ))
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
        ui.menu_button("更多", |ui| self.track_actions(ui, t, queued));
    }

    fn track_actions(&mut self, ui: &mut Ui, t: &Track, queued: Option<usize>) {
        if !matches!(self.panel, Some(details::Panel::Song(_)))
            && self.remote.selected.is_none()
            && ui.button("歌曲详情与离线").clicked()
        {
            self.push_panel(details::Panel::Song(t.id.clone()));
            ui.close_menu();
        }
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
            for (title, j) in [("置顶", 0), ("上移", i.saturating_sub(1)), ("下移", i + 1)] {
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
            crate::scroll::vertical().max_height(208.).show(ui, |ui| {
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
        if let (None, Tab::List(key)) = (&self.panel, self.tab.clone()) {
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
                ui.label("同时移出电脑上的歌单和队列，清除离线副本，保留原文件。");
                if ui.button("确认移除").clicked() {
                    if let Err(e) = self.offline.remove(t) {
                        self.tell(e);
                        return;
                    }
                    if self.current_track().is_some_and(|cur| cur.id == t.id) {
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
