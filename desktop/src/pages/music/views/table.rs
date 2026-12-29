//! The heading and the virtual rows use the same column measurements. The
//! action strip never belongs to the play target, even on a narrow screen.
use super::*;
use egui::{pos2, Align2, CursorIcon, FontId, Rect, UiBuilder};

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Kind {
    Library,
    Queue,
    Nas,
    Frequent,
}

struct Columns {
    numbered: bool,
    title: f32,
    album: Option<f32>,
    source: Option<f32>,
    duration: Option<f32>,
    actions: f32,
}

impl Columns {
    fn new(width: f32, kind: Kind) -> Self {
        let actions = width
            - if matches!(kind, Kind::Nas | Kind::Queue) {
                152.
            } else {
                102.
            };
        let numbered = actions >= 335.;
        let title = if numbered {
            98.
        } else if actions >= 135. {
            60.
        } else {
            8.
        };
        let duration = (actions >= 288.).then_some(actions - 68.);
        let source = (actions >= 399.).then_some(actions - 130.);
        let album = (actions >= 540.).then_some(title + (actions - 130. - title) * 0.55);
        Self {
            numbered,
            title,
            album,
            source,
            duration,
            actions,
        }
    }

    fn title_width(&self) -> f32 {
        self.album
            .or(self.source)
            .or(self.duration)
            .unwrap_or(self.actions)
            - self.title
            - 8.
    }

    fn heading(ui: &mut Ui, kind: Kind) {
        if ui.available_width() < 420. {
            return;
        }
        let r = songbook::table_header(ui);
        let col = Self::new(r.width(), kind);
        let label = |x, align, text: &str| {
            ui.painter().text(
                pos2(r.left() + x, r.center().y),
                align,
                text,
                FontId::proportional(13.),
                songbook::secondary(ui),
            );
        };
        if col.numbered {
            label(23., Align2::CENTER_CENTER, "#");
        }
        label(col.title, Align2::LEFT_CENTER, "歌曲 / 歌手");
        if let Some(x) = col.album {
            label(x, Align2::LEFT_CENTER, "专辑");
        }
        if let Some(x) = col.source {
            label(x, Align2::LEFT_CENTER, "来源");
        }
        if let Some(x) = col.duration {
            label(x, Align2::LEFT_CENTER, "时长");
        }
        label(
            (col.actions + r.width()) / 2.,
            Align2::CENTER_CENTER,
            "操作",
        );
    }
}

impl Music {
    pub(in crate::pages::music) fn nas_table(&mut self, ui: &mut Ui, ids: &[String]) {
        let salt = ui.make_persistent_id((
            "music.nas.tracks",
            self.view.value(),
            self.remote.query.section.label(),
            self.remote.query.index,
            ids.first(),
            ids.len(),
        ));
        self.track_table(ui, ids, Kind::Nas, salt);
    }

    pub(super) fn track_table(
        &mut self,
        ui: &mut Ui,
        ids: &[String],
        kind: Kind,
        salt: impl std::hash::Hash,
    ) {
        ui.scope(|ui| {
            ui.spacing_mut().item_spacing.y = 0.;
            Columns::heading(ui, kind);
            crate::scroll::vertical()
                .id_salt(salt)
                .auto_shrink([false, false])
                .show_rows(ui, songbook::HEIGHT, ids.len(), |ui, range| {
                    for i in range {
                        if let Some(track) = self.db.tracks.get(&ids[i]).cloned() {
                            ui.push_id((i, &ids[i]), |ui| self.row(ui, &track, i, ids, kind));
                        }
                    }
                });
        });
    }

    pub(super) fn row(&mut self, ui: &mut Ui, t: &Track, i: usize, ids: &[String], kind: Kind) {
        let queued = kind == Kind::Queue;
        let current = if queued {
            self.db.queue.index == i
        } else {
            self.current_track().is_some_and(|item| item.id == t.id)
        };
        let (r, _) =
            ui.allocate_exact_size(vec2(ui.available_width(), songbook::HEIGHT), Sense::hover());
        let col = Columns::new(r.width(), kind);
        let x = r.left();
        let y = r.center().y;
        let body = Rect::from_min_max(r.min, pos2(x + col.actions, r.bottom()));
        let hit = ui.interact(body, ui.id().with("play"), Sense::click());
        hit.widget_info(|| {
            egui::WidgetInfo::labeled(
                egui::WidgetType::Button,
                ui.is_enabled(),
                format!("播放 {}，{}", t.title, t.byline()),
            )
        });
        let p = ui.painter_at(r);
        let hot = hit.hovered() || hit.has_focus();
        let muted = songbook::secondary(ui);
        songbook::row_background(
            ui,
            &p,
            r,
            i,
            hot || hit.context_menu_opened(),
            current,
            col.title,
        );
        if hit.has_focus() {
            p.rect_stroke(
                body.shrink(1.),
                7,
                (1.4, accent(ui)),
                egui::StrokeKind::Inside,
            );
        }
        if col.numbered {
            songbook::number(ui, &p, pos2(x + 23., y), i, current, hot);
        }
        if col.title >= 60. && ui.is_rect_visible(r) {
            let tex = self.art.track(
                t,
                self.db.stats.get(&t.id),
                self.remote.profile.as_ref().filter(|_| self.db.nas_art),
                false,
            );
            songbook::cover(
                &p,
                pos2(x + col.title - 33., y),
                tex,
                if t.album.is_empty() {
                    &t.title
                } else {
                    &t.album
                },
            );
            if self.art.busy() {
                ui.ctx().request_repaint_after(Duration::from_millis(80));
            }
        }
        let artist = if t.artist.is_empty() {
            "未知歌手"
        } else {
            &t.artist
        };
        let detail = if kind == Kind::Frequent {
            format!(
                "{} · 累计 {}",
                artist,
                clock(self.db.stats.get(&t.id).map_or(0, |s| s.played))
            )
        } else if col.album.is_some() {
            artist.to_owned()
        } else {
            t.byline()
        };
        songbook::line(
            &p,
            pos2(x + col.title, y - 10.),
            col.title_width(),
            16.,
            if current {
                accent(ui)
            } else {
                ui.visuals().text_color()
            },
            &t.title,
        );
        songbook::line(
            &p,
            pos2(x + col.title, y + 11.),
            col.title_width(),
            13.,
            muted,
            &detail,
        );
        if let (Some(a), Some(s)) = (col.album, col.source) {
            songbook::line(
                &p,
                pos2(x + a, y),
                s - a - 10.,
                14.,
                muted,
                if t.album.is_empty() { "—" } else { &t.album },
            );
        }
        if let Some(s) = col.source {
            songbook::line(&p, pos2(x + s, y), 55., 13., muted, t.label());
        }
        let length = if t.duration > 0 {
            clock(t.duration)
        } else {
            "—".to_owned()
        };
        if let Some(d) = col.duration {
            songbook::line(&p, pos2(x + d, y), 65., 13.5, muted, &length);
        }
        hit.context_menu(|ui| self.track_actions(ui, t, queued.then_some(i)));
        let play = hit
            .on_hover_cursor(CursorIcon::PointingHand)
            .on_hover_text(format!(
                "{}\n{} · {} · {}\n单击播放，右键查看更多操作",
                t.title,
                t.byline(),
                t.label(),
                length
            ))
            .clicked();
        let mut actions = ui.new_child(
            UiBuilder::new()
                .id_salt("actions")
                .max_rect(Rect::from_min_max(body.right_top(), r.max))
                .layout(Layout::right_to_left(Align::Center)),
        );
        actions.spacing_mut().button_padding.x = 6.;
        actions.spacing_mut().item_spacing.x = 5.;
        self.track_menu(&mut actions, t, queued.then_some(i));
        if queued && actions.small_button("移除").clicked() {
            self.remove_slot(i);
        }
        self.star(&mut actions, t);
        if kind == Kind::Nas
            && actions
                .add(Button::new(RichText::new("详情").size(13.)).frame(false))
                .clicked()
        {
            self.remote.selected = Some(t.id.clone());
        }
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
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn columns_leave_room_for_the_song_and_separate_row_actions() {
        for kind in [Kind::Library, Kind::Frequent, Kind::Queue, Kind::Nas] {
            for width in [276., 320., 440., 520., 645., 740., 960., 2140.] {
                let col = Columns::new(width, kind);
                assert!(col.title_width() >= 65.);
                assert!(width - col.actions >= 100.);
                if width > 740. {
                    assert!(col.numbered);
                    assert!(col.album.unwrap() + 85. < col.source.unwrap());
                    assert!(col.source.unwrap() + 50. < col.duration.unwrap());
                    assert!(col.duration.unwrap() + 65. < col.actions);
                }
            }
        }
    }
}
