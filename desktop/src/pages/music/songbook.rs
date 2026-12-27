//! A playlist is its own view. Keep the wall alive underneath it, but give
//! scrolling, search and keyboard focus to just one list at a time.
use super::{
    bridge::{Matching, Song},
    landing::{self, ArtKind},
    library::{clock, fold},
    views::*,
    *,
};
use egui::{
    pos2, vec2, Align2, Button, Color32, FontId, Painter, Pos2, Rect, RichText, Sense, Shape,
    Stroke, Ui, Vec2,
};

#[derive(Default, PartialEq, Eq, Hash, Clone, Copy)]
enum Filter {
    #[default]
    All,
    Ready,
    Missing,
}

#[derive(Default)]
pub(super) struct SongView {
    query: String,
    filter: Filter,
    // Owned by the immutable snapshot. Reuse text hits while the player repaints,
    // but always apply the current mapping after a library change.
    hits: Option<(String, Vec<usize>)>,
    seconds: Option<u64>,
}

impl SongView {
    fn rows(&mut self, songs: &[Song], matched: &Matching) -> Vec<usize> {
        let query = fold(&self.query);
        let filter = self.filter;
        let accepts = |&i: &usize| match filter {
            Filter::All => true,
            Filter::Ready => matched.slots[i].is_some(),
            Filter::Missing => matched.slots[i].is_none(),
        };
        if query.is_empty() {
            self.hits = None;
            return (0..songs.len()).filter(accepts).collect();
        }
        if self.hits.as_ref().is_none_or(|(q, _)| *q != query) {
            let hits = songs
                .iter()
                .enumerate()
                .filter_map(|(i, song)| {
                    [&song.title, &song.artist, &song.album]
                        .iter()
                        .any(|v| fold(v).contains(&query))
                        .then_some(i)
                })
                .collect();
            self.hits = Some((query, hits));
        }
        self.hits
            .iter()
            .flat_map(|(_, hits)| hits.iter().copied())
            .filter(accepts)
            .collect()
    }
}

// Work in original row indices, never a title or audio ID. Duplicate recordings
// must still start at their own occurrence after filtering out missing tracks.
fn selection(rows: &[usize], matched: &Matching, start: usize) -> (Vec<String>, usize) {
    let mut index = 0;
    let mut ids = Vec::new();
    for &i in rows {
        if let Some(slot) = matched.slots[i] {
            if i == start {
                index = ids.len();
            }
            ids.push(matched.playable[slot].clone());
        }
    }
    (ids, index)
}

pub(super) fn line(p: &Painter, at: Pos2, width: f32, size: f32, ink: Color32, text: &str) {
    let mut job =
        egui::text::LayoutJob::simple_singleline(text.to_owned(), FontId::proportional(size), ink);
    job.wrap = egui::text::TextWrapping::truncate_at_width(width.max(1.));
    let galley = p.layout_job(job);
    p.galley(at - vec2(0., galley.size().y * 0.5), galley, ink);
}

pub(super) fn triangle(p: &Painter, center: Pos2, ink: Color32) {
    p.add(Shape::convex_polygon(
        vec![
            center + vec2(-3.5, -5.5),
            center + vec2(5.5, 0.),
            center + vec2(-3.5, 5.5),
        ],
        ink,
        Stroke::NONE,
    ));
}

struct Columns {
    title: f32,
    album: Option<f32>,
    duration: Option<f32>,
    action: f32,
    numbered: bool,
}

impl Columns {
    fn new(width: f32) -> Self {
        let numbered = width >= 425.;
        Self {
            title: if numbered { 98. } else { 60. },
            album: (width >= 630.).then_some(width * 0.53),
            duration: (width >= 470.).then_some(width - 174.),
            action: width - 78.,
            numbered,
        }
    }
}

pub(super) fn table_header(ui: &mut Ui) -> Rect {
    let (r, _) = ui.allocate_exact_size(vec2(ui.available_width(), 31.), Sense::hover());
    ui.painter().rect_filled(r, 7, ui.visuals().faint_bg_color);
    r
}

pub(super) fn heading(ui: &mut Ui) {
    let r = table_header(ui);
    let col = Columns::new(r.width());
    let ink = secondary(ui);
    let label = |x: f32, align: Align2, s: &str| {
        ui.painter().text(
            pos2(r.left() + x, r.center().y),
            align,
            s,
            FontId::proportional(13.),
            ink,
        );
    };
    if col.numbered {
        label(23., Align2::CENTER_CENTER, "#");
    }
    label(col.title, Align2::LEFT_CENTER, "歌曲");
    if let Some(x) = col.album {
        label(x, Align2::LEFT_CENTER, "专辑");
    }
    if let Some(x) = col.duration {
        label(x, Align2::LEFT_CENTER, "时长");
    }
    label(col.action, Align2::CENTER_CENTER, "播放");
}

pub(super) const HEIGHT: f32 = 62.;

pub(super) fn secondary(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(164, 185, 201)
    } else {
        Color32::from_rgb(90, 111, 134)
    }
}

pub(super) fn row_background(
    ui: &Ui,
    p: &Painter,
    r: Rect,
    i: usize,
    active: bool,
    current: bool,
    title: f32,
) {
    if current || active {
        p.rect_filled(
            r.shrink2(vec2(0., 1.)),
            8,
            if current {
                soft(ui)
            } else {
                ui.visuals().faint_bg_color
            },
        );
    } else if i != 0 {
        p.line_segment(
            [
                pos2(r.left() + title, r.top()),
                pos2(r.right() - 12., r.top()),
            ],
            (1., ui.visuals().faint_bg_color),
        );
    }
    if current {
        p.rect_filled(
            Rect::from_center_size(r.left_center() + vec2(2., 0.), vec2(3., 30.)),
            2,
            accent(ui),
        );
    }
}

pub(super) fn number(ui: &Ui, p: &Painter, center: Pos2, i: usize, current: bool, preview: bool) {
    if preview {
        triangle(p, center, accent(ui));
    } else if current {
        for (k, h) in [8., 16., 11.].into_iter().enumerate() {
            p.rect_filled(
                Rect::from_center_size(center + vec2((k as f32 - 1.) * 5., 0.), vec2(2.5, h)),
                1,
                accent(ui),
            );
        }
    } else {
        p.text(
            center,
            Align2::CENTER_CENTER,
            format!("{:02}", i + 1),
            FontId::proportional(13.),
            secondary(ui),
        );
    }
}

pub(super) fn cover(p: &Painter, at: Pos2, texture: Option<egui::TextureHandle>, seed: &str) {
    let art = Rect::from_center_size(at, Vec2::splat(42.));
    if let Some(tex) = texture {
        let dim = tex.size_vec2();
        let uv = Rect::from_center_size(pos2(0.5, 0.5), Vec2::splat(dim.x.min(dim.y)) / dim);
        p.add(egui::epaint::RectShape::filled(art, 7, Color32::WHITE).with_texture(tex.id(), uv));
    } else {
        landing::paper_sleeve(&p.with_clip_rect(art), art, landing::art_palette(seed));
    }
}

#[derive(Debug, PartialEq, Eq)]
pub(super) enum SongAction {
    Play,
    Details,
}

pub(super) fn song_row(
    ui: &mut Ui,
    i: usize,
    song: &Song,
    texture: Option<egui::TextureHandle>,
    ready: bool,
    current: bool,
) -> Option<SongAction> {
    let (r, _) = ui.allocate_exact_size(vec2(ui.available_width(), HEIGHT), Sense::hover());
    let mut body = r;
    body.max.x -= 42.;
    let hit = ui
        .interact(body, ui.id().with("song"), Sense::click())
        .on_hover_cursor(egui::CursorIcon::PointingHand);
    let info = ui
        .interact(
            Rect::from_min_max(body.right_top(), r.max),
            ui.id().with("details"),
            Sense::click(),
        )
        .on_hover_cursor(egui::CursorIcon::PointingHand)
        .on_hover_text("歌曲详情与离线");
    info.widget_info(|| {
        egui::WidgetInfo::labeled(egui::WidgetType::Button, true, "歌曲详情与离线")
    });
    let p = ui.painter_at(r);
    let col = Columns::new(r.width());
    let x = r.left();
    let y = r.center().y;
    let ink = ui.visuals().text_color();
    let subtle = secondary(ui);
    let active = hit.hovered() || hit.has_focus() || info.hovered() || info.has_focus();
    row_background(ui, &p, r, i, active, current, col.title);
    if col.numbered {
        number(ui, &p, pos2(x + 23., y), i, current, false);
    }
    cover(
        &p,
        pos2(x + col.title - 33., y),
        texture,
        if song.album.is_empty() {
            &song.title
        } else {
            &song.album
        },
    );
    let title_w = col.album.or(col.duration).unwrap_or(col.action - 32.) - col.title - 14.;
    let artist = if song.artist.is_empty() {
        "未知歌手"
    } else {
        &song.artist
    };
    let artist_album = if col.album.is_none() && !song.album.is_empty() {
        format!("{artist} · {}", song.album)
    } else {
        artist.to_string()
    };
    line(
        &p,
        pos2(x + col.title, y - 10.),
        title_w,
        16.,
        if current { accent(ui) } else { ink },
        &song.title,
    );
    line(
        &p,
        pos2(x + col.title, y + 11.),
        title_w,
        13.,
        subtle,
        &artist_album,
    );
    if let (Some(a), Some(d)) = (col.album, col.duration) {
        line(
            &p,
            pos2(x + a, y),
            d - a - 16.,
            14.,
            subtle,
            if song.album.is_empty() {
                "—"
            } else {
                &song.album
            },
        );
    }
    if let Some(d) = col.duration {
        line(
            &p,
            pos2(x + d, y),
            60.,
            13.5,
            subtle,
            &if song.seconds > 0 {
                clock(song.seconds * 1000)
            } else {
                "—".into()
            },
        );
    }
    let at = pos2(x + col.action, y);
    let detail = format!("{}\n{artist} · {}", song.title, song.album);
    let more = pos2(r.right() - 21., y);
    if info.hovered() || info.has_focus() {
        p.circle_filled(more, 15., soft(ui));
    }
    for dx in [-5., 0., 5.] {
        p.circle_filled(more + vec2(dx, 0.), 1.65, subtle);
    }
    if info.clicked() {
        return Some(SongAction::Details);
    }
    if ready {
        if active || current {
            p.circle_filled(at, 15., Color32::from_rgb(16, 111, 99));
        }
        triangle(
            &p,
            at,
            if active || current {
                Color32::WHITE
            } else {
                subtle
            },
        );
        hit.widget_info(|| {
            egui::WidgetInfo::labeled(
                egui::WidgetType::Button,
                true,
                format!("播放 {}", song.title),
            )
        });
        hit.on_hover_text(detail)
            .clicked()
            .then_some(SongAction::Play)
    } else {
        p.rect_filled(
            Rect::from_center_size(at, vec2(56., 24.)),
            12,
            ui.visuals().faint_bg_color,
        );
        p.text(
            at,
            Align2::CENTER_CENTER,
            "待匹配",
            FontId::proportional(12.5),
            subtle,
        );
        hit.widget_info(|| {
            egui::WidgetInfo::labeled(
                egui::WidgetType::Button,
                true,
                format!("为 {} 查找版本", song.title),
            )
        });
        hit.on_hover_text(format!("{detail}\n没有唯一匹配的音频，点击查找版本。"))
            .clicked()
            .then_some(SongAction::Details)
    }
}

pub(super) struct Recordings<'a> {
    pub online: bool,
    pub active_row: Option<usize>,
    pub panel: &'a mut Option<details::Panel>,
    pub db: &'a Library,
    pub matched: &'a Matching,
    pub art: &'a mut art::Art,
    pub profile: Option<&'a Profile>,
}

impl Recordings<'_> {
    pub(super) fn table(
        &mut self,
        ui: &mut Ui,
        salt: impl std::hash::Hash,
        songs: &[Song],
        rows: &[usize],
    ) -> Option<usize> {
        self.draw_table(ui, salt, songs, rows, false)
    }

    fn draw_table(
        &mut self,
        ui: &mut Ui,
        salt: impl std::hash::Hash,
        songs: &[Song],
        rows: &[usize],
        page_scroll: bool,
    ) -> Option<usize> {
        // A playlist may contain the same recording more than once. Highlight
        // only the active occurrence, even if preceding rows were unmatched.
        let selected = self.db.current().and_then(|track| {
            let mut first = None;
            for (index, (i, id)) in rows
                .iter()
                .filter_map(|&i| {
                    self.matched.slots[i].map(|slot| (i, &self.matched.playable[slot]))
                })
                .enumerate()
            {
                if *id == track.id {
                    if index == self.db.queue.index {
                        return Some(i);
                    }
                    first.get_or_insert(i);
                }
            }
            first
        });
        let mut clicked = None;
        ui.scope(|ui| {
            ui.spacing_mut().item_spacing.y = 0.;
            if !page_scroll && ui.available_width() >= 425. {
                heading(ui);
            }
            let mut draw = |ui: &mut Ui, visible: std::ops::Range<usize>| {
                for &i in &rows[visible] {
                    let track = self.matched.slots[i]
                        .and_then(|slot| self.db.tracks.get(&self.matched.playable[slot]));
                    let texture = track.and_then(|t| {
                        self.art
                            .track(t, self.db.stats.get(&t.id), self.profile, false)
                    });
                    let current = if self.online {
                        self.active_row == Some(i)
                    } else {
                        selected == Some(i)
                    };
                    ui.push_id(i, |ui| {
                        match song_row(
                            ui,
                            i,
                            &songs[i],
                            texture,
                            self.online || track.is_some(),
                            current,
                        ) {
                            Some(SongAction::Play) => clicked = Some(i),
                            Some(SongAction::Details) => {
                                *self.panel = Some(match track {
                                    Some(t) => details::Panel::Song(t.id.clone()),
                                    None if self.online => details::Panel::Stream(songs[i].clone()),
                                    None => details::Panel::Missing(songs[i].clone()),
                                });
                            }
                            None => {}
                        }
                    });
                }
            };
            if page_scroll {
                // The surrounding viewport owns the wheel and the scrollbar.
                // Skip both unseen stretches without fetching their artwork.
                let top = ui.next_widget_position().y;
                let clip = ui.clip_rect();
                let start = (((clip.top() - top) / HEIGHT).floor() as usize).min(rows.len());
                let end =
                    (((clip.bottom() - top) / HEIGHT).ceil() as usize).clamp(start, rows.len());
                ui.set_min_height(HEIGHT * rows.len() as f32);
                ui.add_space(start as f32 * HEIGHT);
                ui.skip_ahead_auto_ids(start);
                draw(ui, start..end);
            } else {
                crate::scroll::vertical()
                    .id_salt(salt)
                    .auto_shrink([false, false])
                    .show_rows(ui, HEIGHT, rows.len(), draw);
            }
            if self.art.busy() {
                ui.ctx().request_repaint_after(Duration::from_millis(80));
            }
        });
        clicked
    }
}

impl Music {
    pub(super) fn cloud_open_ui(&mut self, ui: &mut Ui, store: &Store) {
        // Reserve room for the first track even with the mini player open.
        // Short windows scroll the entire detail page, never two nested lists.
        if ui.available_height() < 400. {
            let Some(open) = self.cloud.open.as_ref() else {
                return;
            };
            let id =
                ui.make_persistent_id(("music.cloud.flow", self.cloud.view.value(), &open.key));
            crate::scroll::vertical()
                .id_salt(id)
                .min_scrolled_height(0.)
                .auto_shrink([false, false])
                .show(ui, |ui| self.cloud_detail(ui, store, true));
        } else {
            self.cloud_detail(ui, store, false);
        }
    }

    fn cloud_detail(&mut self, ui: &mut Ui, store: &Store, compact: bool) {
        let view = self.cloud.view.value();
        let available = !self.cloud.streams.is_empty();
        let paired = self.cloud.has_identity();
        let Some(open) = self.cloud.open.as_mut() else {
            return;
        };
        let snapshot = &open.snapshot;
        let songs = &snapshot.songs;
        let matched = self
            .matched
            .get_or_insert_with(|| snapshot.mapping(&self.db));
        let heart = netease::is_heart_name(&snapshot.title)
            || self.db.heart_entry.as_ref() == Some(&open.key);
        let state = &mut open.songs;
        let seconds = *state
            .seconds
            .get_or_insert_with(|| playlist_ui::total_seconds(songs.iter().map(|s| s.seconds)));
        let metadata = playlist_ui::metadata("网易云歌单", songs.len(), seconds);
        if compact {
            ui.spacing_mut().item_spacing.y = 4.;
        } else {
            let texture = matched.playable.first().and_then(|id| {
                self.art.track(
                    self.db.tracks.get(id)?,
                    self.db.stats.get(id),
                    self.remote.profile.as_ref().filter(|_| self.db.nas_art),
                    false,
                )
            });
            playlist_ui::banner(
                ui,
                &open.key,
                &snapshot.title,
                if heart {
                    ArtKind::Heart
                } else {
                    ArtKind::Bound
                },
                texture,
                &metadata,
            );
        }
        let mut batch = false;
        let mut backup = false;
        if compact || available || paired {
            ui.horizontal_wrapped(|ui| {
                if compact {
                    ui.spacing_mut().button_padding.x = 7.;
                    let routes = if available { 248. } else { 0. };
                    let actions = routes + if paired { 96. } else { 0. };
                    let stacked = actions > 0. && ui.available_width() < actions + 132.;
                    let width = ui.available_width() - if stacked { 0. } else { actions };
                    let (r, hit) = ui.allocate_exact_size(vec2(width, 35.), Sense::hover());
                    line(
                        ui.painter(),
                        r.left_center() - vec2(0., 8.),
                        width,
                        17.,
                        ui.visuals().strong_text_color(),
                        &snapshot.title,
                    );
                    line(
                        ui.painter(),
                        r.left_center() + vec2(0., 10.),
                        width,
                        12.,
                        secondary(ui),
                        &metadata,
                    );
                    hit.on_hover_text(format!("{}\n{metadata}", snapshot.title));
                    if stacked {
                        ui.end_row();
                    }
                }
                if available {
                    if online::route_picker(ui, &mut self.db.music_route) {
                        self.dirty = true;
                        state.filter = Filter::All;
                    }
                }
                if paired {
                    backup = ui
                        .add(filter_button(ui, "飞牛备份", false))
                        .on_hover_text("查看每首歌的入库情况，选曲补入或整单补齐")
                        .clicked();
                }
            });
        }
        if backup {
            self.cloud.backup = Some(Default::default());
            return;
        }
        let online = available && self.db.music_route != online::Route::Library;
        let end_online = self.online.is_some() && self.db.music_route == online::Route::Library;
        let mut play = None;
        let mut save = false;
        let mut rows = Vec::new();
        let margin = if compact { 6 } else { 12 };
        card(ui).inner_margin(margin).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let width = ui.available_width();
            let search_width = if compact && width >= 418. {
                (width - 196.).min(360.)
            } else if width < 562. {
                width
            } else if width < 946. {
                (width - 345.).min(430.)
            } else {
                (width - 704.).min(440.)
            };
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing.x = 4.;
                ui.spacing_mut().button_padding.x = 8.;
                let search = search_box(
                    ui,
                    ("music.cloud.find", view, &open.key),
                    &mut state.query,
                    "歌曲、歌手、专辑",
                    search_width,
                    100,
                );
                if compact && search.field.gained_focus() {
                    search.field.scroll_to_me(Some(egui::Align::Center));
                }
                for (mode, label, n) in [
                    (Filter::All, "全部", songs.len()),
                    (
                        Filter::Ready,
                        if online { "已匹配" } else { "可播放" },
                        matched.playable.len(),
                    ),
                    (
                        Filter::Missing,
                        if online { "仅在线" } else { "待匹配" },
                        matched.missing(),
                    ),
                ] {
                    let text = if compact || width < 355. {
                        label.to_string()
                    } else {
                        format!("{label} {n}")
                    };
                    if ui
                        .add(filter_button(ui, &text, state.filter == mode))
                        .on_hover_text(format!("{label} {n} 首"))
                        .clicked()
                    {
                        state.filter = mode;
                    }
                }
                rows = state.rows(songs, matched);
                let local = rows.iter().filter(|&&i| matched.slots[i].is_some()).count();
                let ready = if online { rows.len() } else { local };
                let mut buttons = |ui: &mut Ui| {
                    ui.spacing_mut().item_spacing.x = 8.;
                    if ready > 0 {
                        if play_button(ui, &format!("播放 {ready} 首"))
                            .on_hover_text("按歌单顺序播放筛选结果中的歌曲")
                            .clicked()
                        {
                            play = rows
                                .iter()
                                .copied()
                                .find(|&i| online || matched.slots[i].is_some());
                        }
                        if local == 0 {
                            return;
                        }
                        save = ui
                            .add(
                                Button::new(
                                    RichText::new("另存为歌单").size(14.).color(accent(ui)),
                                )
                                .fill(soft(ui))
                                .stroke(Stroke::NONE)
                                .corner_radius(8)
                                .min_size(vec2(64., 32.)),
                            )
                            .on_hover_text(format!(
                                "将当前结果中的 {local} 首已匹配歌曲存为本机歌单"
                            ))
                            .clicked();
                        batch = ui
                            .add(filter_button(
                                ui,
                                if width < 400. {
                                    "离线"
                                } else {
                                    "批量离线"
                                },
                                false,
                            ))
                            .on_hover_text(format!("把当前结果中 {local} 首已匹配的录音保存到本机"))
                            .clicked();
                    }
                };
                if width >= 946. && ready > 0 {
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        buttons(ui)
                    });
                } else if ready > 0 {
                    ui.end_row();
                    buttons(ui);
                }
            });
            if rows.is_empty() {
                ui.add_space(16.);
                ui.label(if songs.is_empty() {
                    "这个歌单还没有歌曲"
                } else {
                    "没有符合条件的歌曲"
                });
                if !songs.is_empty() && link(ui, "清除筛选").clicked() {
                    *state = Default::default();
                }
                return;
            }
            if !online && !rows.iter().any(|&i| matched.slots[i].is_some()) {
                ui.label(RichText::new("当前筛选中暂无匹配录音").weak().size(13.));
            }
            let mut recordings = Recordings {
                online,
                active_row: self.online.as_ref().and_then(|s| s.active_row(&open.key)),
                panel: &mut self.panel,
                db: &self.db,
                matched,
                art: &mut self.art,
                profile: self.remote.profile.as_ref().filter(|_| self.db.nas_art),
            };
            let salt = (
                "music.cloud.open",
                view,
                &open.key,
                state.filter,
                &state.query,
            );
            if let Some(i) = recordings.draw_table(ui, salt, songs, &rows, compact) {
                play = Some(i);
            }
        });
        if end_online {
            self.cancel_player();
            return;
        }
        if batch {
            let (ids, _) = selection(&rows, matched, 0);
            if ids.is_empty() {
                self.tell("当前结果没有可离线的曲库录音");
            } else {
                self.batch_save(&ids);
            }
        } else if let Some(start) = play {
            if online {
                self.play_cloud_rows(store, &rows, start);
                return;
            }
            let (ids, index) = selection(&rows, matched, start);
            self.play_list(ids, index);
        } else if save {
            let (ids, _) = selection(&rows, matched, 0);
            let title = snapshot.title.clone();
            self.new_list(title, ids);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use egui::{CentralPanel, Event, PointerButton, RawInput};
    use serde_json::json;

    fn sample() -> Snapshot {
        let tracks = ["合成第一首", "星河", "星河", "星河"].map(|title| {
            json!({
                "name":title,"ar":[{"name":"演唱者"}],"al":{"name":"Dawn Sky"},"dt":193000
            })
        });
        Snapshot::netease_cloud("合成歌单", &tracks, 1).unwrap()
    }

    #[test]
    fn filtered_rows_keep_original_occurrences_and_refresh_matches() {
        let s = sample();
        let mut matched = Matching {
            slots: vec![Some(0), None, Some(1), Some(2)],
            playable: vec!["a".into(), "b".into(), "b".into()],
        };
        let mut state = SongView::default();
        state.query = "  DAWN   sky ".into();
        assert_eq!(state.rows(&s.songs, &matched), [0, 1, 2, 3]);
        state.query = "演唱".into();
        assert_eq!(state.rows(&s.songs, &matched), [0, 1, 2, 3]);
        state.query = "星河".into();
        let rows = state.rows(&s.songs, &matched);
        assert_eq!(rows, [1, 2, 3]);
        assert_eq!(
            selection(&rows, &matched, 3),
            (vec!["b".into(), "b".into()], 1)
        );
        state.filter = Filter::Ready;
        assert_eq!(state.rows(&s.songs, &matched), [2, 3]);
        state.filter = Filter::Missing;
        assert_eq!(state.rows(&s.songs, &matched), [1]);
        matched.slots[1] = Some(1);
        assert!(state.rows(&s.songs, &matched).is_empty());
    }

    #[test]
    fn row_body_plays_and_missing_rows_or_more_open_details() {
        let s = sample();
        for width in [360., 970.] {
            for (x, ready, want) in [
                (100., true, SongAction::Play),
                (width - 86., true, SongAction::Play),
                (100., false, SongAction::Details),
                (width - 28., true, SongAction::Details),
            ] {
                let ctx = egui::Context::default();
                let mut clicked = None;
                let pos = pos2(x, 38.);
                for press in [None, Some(true), Some(false)] {
                    let mut raw = RawInput {
                        screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(width, 120.))),
                        ..Default::default()
                    };
                    raw.events.push(Event::PointerMoved(pos));
                    if let Some(pressed) = press {
                        raw.events.push(Event::PointerButton {
                            pos,
                            button: PointerButton::Primary,
                            pressed,
                            modifiers: Default::default(),
                        });
                    }
                    let _ = ctx.run(raw, |ctx| {
                        CentralPanel::default().show(ctx, |ui| {
                            clicked = song_row(ui, 1, &s.songs[1], None, ready, false);
                        });
                    });
                }
                assert_eq!(clicked, Some(want), "width {width}, click {x}");
            }
        }
    }
}
