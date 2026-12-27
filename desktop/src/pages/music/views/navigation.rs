//! A fixed library index beside the page. Both the index and the page scroll
//! independently. Keep the page's id stable when a resize folds the index.
use super::*;
use egui::{pos2, Align2, CursorIcon, FontId, Rect, UiBuilder};

impl Music {
    pub(super) fn browser_body(&mut self, ui: &mut Ui, split: bool) -> Ui {
        let (mut page, _) = ui.allocate_exact_size(ui.available_size(), Sense::hover());
        if split {
            let mut index = page;
            index.max.x = index.left() + (page.width() * 0.17).clamp(168., 212.);
            page.min.x = index.right() + 16.;
            ui.painter()
                .rect_filled(index, 11, ui.visuals().window_fill);
            ui.painter().rect_stroke(
                index,
                11,
                ui.visuals().window_stroke,
                egui::StrokeKind::Inside,
            );
            let mut rail = ui.new_child(
                UiBuilder::new()
                    .id_salt("music.index")
                    .max_rect(index.shrink(9.)),
            );
            rail.shrink_clip_rect(index.shrink(3.));
            rail.spacing_mut().item_spacing.y = 3.;
            crate::scroll::vertical()
                .id_salt(("music.index.scroll", self.view.value()))
                .auto_shrink([false, false])
                .show(&mut rail, |ui| self.library_links(ui, false));
        }
        let mut body = ui.new_child(UiBuilder::new().id_salt("music.content").max_rect(page));
        body.shrink_clip_rect(page.expand(1.));
        body
    }

    pub(super) fn choose_source(&mut self, page: Tab) {
        match page {
            Tab::Listen if self.remote.profile.is_some() => self.open_nas(),
            Tab::Cloud if self.tab == Tab::Cloud => {
                // Only an explicit click on the current source returns to its
                // wall. Returning here from another source restores its view.
                self.cloud.catalog = None;
                self.cloud.backup = None;
                if self.cloud.close() {
                    self.matched = None;
                }
            }
            dest => self.go(dest),
        }
    }

    pub(super) fn library_links(&mut self, ui: &mut Ui, menu: bool) {
        let mut destination = None;
        let selected = match &self.tab {
            Tab::Nas | Tab::Settings => &Tab::Listen,
            Tab::Match(id) if self.imports.contains_key(id) => &Tab::Cloud,
            Tab::Match(_) => &Tab::Handoff,
            other => other,
        };
        for (group, entries) in [
            (
                "音乐库",
                &[
                    (Tab::Home, "歌单与下载", None),
                    (Tab::Local, "本机音乐", None),
                    (Tab::All, "全部曲库", Some(self.db.tracks.len())),
                    (Tab::Hearts, "本机收藏", Some(self.db.hearts.len())),
                    (Tab::Recent, "最近播放", None),
                    (Tab::Frequent, "常听音乐", None),
                    (Tab::Offline, "已离线", None),
                ][..],
            ),
            (
                "歌单与设备",
                &[
                    (Tab::Lists, "自建歌单", Some(self.db.playlists.len())),
                    (Tab::Cloud, "网易云歌单", None),
                    (Tab::Listen, "飞牛音乐", None),
                    (
                        Tab::Handoff,
                        "手机接续",
                        Some(self.incoming.pending.len()).filter(|n| *n > 0),
                    ),
                ][..],
            ),
        ] {
            if !menu {
                group_label(ui, group);
            }
            for (dest, title, count) in entries {
                let chosen = selected == dest;
                let open = if menu {
                    ui.selectable_label(chosen, *title).clicked()
                } else {
                    source_link(ui, title, *count, chosen)
                };
                if open {
                    destination = Some(dest.clone());
                }
            }
        }
        if !menu && !self.db.playlists.is_empty() {
            group_label(ui, "我的歌单");
            let mut lists = self.db.playlists.iter().collect::<Vec<_>>();
            lists.sort_by(|a, b| a.1.title.cmp(&b.1.title));
            for (id, list) in lists {
                let chosen = matches!(selected, Tab::List(key) if key == id);
                if ui
                    .push_id(id, |ui| {
                        source_link(ui, &list.title, Some(list.songs.len()), chosen)
                    })
                    .inner
                {
                    destination = Some(Tab::List(id.clone()));
                }
            }
        }
        if let Some(dest) = destination {
            self.choose_source(dest);
            if menu {
                ui.close_menu();
            }
        }
    }
}

fn group_label(ui: &mut Ui, name: &str) {
    ui.add_space(6.);
    ui.horizontal(|ui| {
        ui.add_space(11.);
        ui.label(
            RichText::new(name)
                .size(13.)
                .strong()
                .color(songbook::secondary(ui)),
        );
    });
    ui.add_space(2.);
}

fn source_link(ui: &mut Ui, title: &str, count: Option<usize>, chosen: bool) -> bool {
    let (rect, hit) = ui.allocate_exact_size(vec2(ui.available_width(), 34.), Sense::click());
    hit.widget_info(|| {
        egui::WidgetInfo::selected(
            egui::WidgetType::SelectableLabel,
            ui.is_enabled(),
            chosen,
            title,
        )
    });
    let p = ui.painter_at(rect);
    let ink = if chosen {
        accent(ui)
    } else {
        ui.visuals().text_color()
    };
    if chosen || hit.hovered() || hit.has_focus() {
        p.rect_filled(
            rect,
            8,
            if chosen {
                soft(ui)
            } else {
                ui.visuals().faint_bg_color
            },
        );
    }
    if chosen {
        p.rect_filled(
            Rect::from_center_size(rect.left_center() + vec2(4., 0.), vec2(3., 16.)),
            2,
            ink,
        );
    }
    if hit.has_focus() {
        p.rect_stroke(rect, 8, (1.5, accent(ui)), egui::StrokeKind::Inside);
    }
    let mut end = rect.right() - 10.;
    if let Some(n) = count {
        end = p
            .text(
                pos2(end, rect.center().y),
                Align2::RIGHT_CENTER,
                n.to_string(),
                FontId::proportional(13.),
                songbook::secondary(ui),
            )
            .left()
            - 8.;
    }
    songbook::line(
        &p,
        rect.left_center() + vec2(13., 0.),
        end - rect.left() - 13.,
        15.,
        ink,
        title,
    );
    hit.on_hover_cursor(CursorIcon::PointingHand)
        .on_hover_text(title)
        .clicked()
}
