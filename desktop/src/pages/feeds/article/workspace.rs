//! The same stream drives both browsing and reading. Only the visible panes
//! change with window size. Each pane has its own stable scroll and focus IDs.
use super::*;
use egui::{vec2, UiBuilder};

#[derive(Clone, Copy)]
struct Columns {
    sources: f32,
    stream: f32,
    reader: bool,
}

fn columns(size: Vec2, reading: bool, focus: bool) -> Columns {
    if reading && (focus || !can_split(size)) {
        return Columns {
            sources: 0.,
            stream: 0.,
            reader: true,
        };
    }
    let sources = if size.x >= 952. {
        (size.x * 0.185).clamp(178., 246.).round()
    } else {
        0.
    };
    let reader = can_split(size);
    let stream = if reader {
        ((size.x - sources) * 0.365).clamp(282., 414.).round()
    } else {
        size.x
    };
    Columns {
        sources,
        stream,
        reader,
    }
}

fn pane(ui: &mut Ui, id: &str, area: Rect) -> Ui {
    let mut child = ui.new_child(
        UiBuilder::new()
            .id_salt(id)
            .max_rect(area.shrink2(vec2(9., 8.)))
            .layout(Layout::top_down(Align::Min)),
    );
    child.shrink_clip_rect(area);
    child.spacing_mut().item_spacing = vec2(5., 5.);
    child.spacing_mut().button_padding = vec2(7., 4.);
    child.spacing_mut().interact_size.y = 28.;
    child
}

fn take_column(ui: &Ui, area: &mut Rect, width: f32) -> Rect {
    let mut column = *area;
    column.max.x = column.min.x + width;
    area.min.x = column.right();
    ui.painter().line_segment(
        [column.right_top(), column.right_bottom()],
        ui.visuals().window_stroke,
    );
    column
}

impl Feeds {
    pub(in crate::pages::feeds) fn article_workspace(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if self.data.sources.is_empty() && self.reader.is_none() {
            crate::scroll::vertical().show(ui, |ui| {
                if let Some(panel) = welcome(ui) {
                    if panel == Panel::Settings {
                        self.connect.kind = Provider::Fresh;
                    }
                    self.panel = panel;
                }
            });
            return;
        }
        let size = ui.available_size();
        let layout = columns(size, self.reader.is_some(), self.hide_queue);
        let (mut area, _) = ui.allocate_exact_size(size, Sense::hover());
        ui.painter().rect_filled(area, 10, ui.visuals().window_fill);
        if layout.sources > 0. {
            let tree = take_column(ui, &mut area, layout.sources);
            ui.painter()
                .rect_filled(tree.shrink(1.), 9, ui.visuals().faint_bg_color);
            self.source_nav(&mut pane(ui, "rss.sources", tree));
            if self.panel != Panel::Articles {
                return;
            }
        }
        let mut indices = Vec::new();
        if layout.stream > 0. {
            let list = if layout.reader {
                take_column(ui, &mut area, layout.stream)
            } else {
                area
            };
            let mut stream = pane(ui, "rss.stream", list);
            indices = self.article_list(&mut stream, cx, layout.sources > 0.);
        }
        if layout.reader && self.panel == Panel::Articles {
            let mut reader = pane(ui, "rss.reader", area);
            if self.reader.is_some() {
                self.article_ui(&mut reader, cx, can_split(size));
            } else {
                self.preview_article(&mut reader, cx.store, &indices);
            }
        }
    }

    fn filters(&mut self, ui: &mut Ui, has_tree: bool) {
        ui.horizontal_wrapped(|ui| {
            if !has_tree {
                let source = self.data.sources.iter().find(|s| s.id == self.from);
                let name = source.map(display_name).unwrap_or(&self.group);
                let label = if name.is_empty() {
                    "来源".to_owned()
                } else {
                    parser::clean(name, 6)
                };
                let height = (ui.ctx().screen_rect().height() * 0.55).clamp(180., 460.);
                ui.menu_button(label, |ui| {
                    ui.set_width(235.);
                    ui.set_max_height(height);
                    if self.source_nav(ui) {
                        ui.close_menu();
                    }
                })
                .response
                .on_hover_text("筛选来源或分组");
            }
            for (filter, label) in [
                (Filter::All, "全部"),
                (Filter::Unread, "未读"),
                (Filter::Stars, "星标"),
            ] {
                if ui
                    .selectable_value(&mut self.filter, filter, label)
                    .changed()
                {
                    self.leave_article();
                    self.shown = 40;
                }
            }
        });
        let field = ui
            .push_id(("rss-article-query", &self.accounts.current), |ui| {
                let width = ui.available_width();
                crate::desktop_ui::search_limited(
                    ui,
                    &mut self.query,
                    "搜索标题、来源或摘要",
                    width,
                    120,
                )
            })
            .inner;
        if self.reader.is_none()
            && ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F))
        {
            field.request_focus();
        }
        if field.changed() {
            self.leave_article();
            self.shown = 40;
        }
    }

    fn stream_indices(&mut self, global: &str) -> Vec<usize> {
        let Some(r) = self.reader.as_mut() else {
            return matching(self, global);
        };
        // Opening an unread item may mark it read. Keep that snapshot until
        // the user changes filters or goes back. Refresh can remove old keys.
        let lookup: HashMap<_, _> = self
            .data
            .entries
            .iter()
            .enumerate()
            .map(|(i, e)| (&e.key, i))
            .collect();
        r.queue.retain(|key| lookup.contains_key(key));
        r.queue
            .iter()
            .filter_map(|key| lookup.get(key).copied())
            .collect()
    }

    fn open_from_list(
        &mut self,
        ui: &Ui,
        store: &mut Store,
        indices: &[usize],
        key: &str,
        reveal: bool,
    ) {
        let mut queue: Vec<_> = indices
            .iter()
            .map(|&i| self.data.entries[i].key.clone())
            .collect();
        if !queue.iter().any(|id| id == key) {
            queue.insert(0, key.to_owned());
        }
        self.open_article(ui.ctx(), store, key, queue);
        if let Some(reader) = self.reader.as_mut() {
            reader.reveal_current = reveal;
        }
    }

    fn article_list(&mut self, ui: &mut Ui, cx: &mut Context<'_>, has_tree: bool) -> Vec<usize> {
        self.filters(ui, has_tree);
        let indices = self.stream_indices(cx.query);
        let reading = self.reader.is_some();
        let current = self
            .reader
            .as_ref()
            .and_then(|r| r.queue.iter().position(|k| k == &r.id));
        let mut resume = None;
        let mut review = false;
        ui.horizontal_wrapped(|ui| {
            if let Some(i) = current {
                ui.weak(format!("阅读列表  {} / {}", i + 1, indices.len()));
            } else {
                let unread = indices
                    .iter()
                    .filter(|&&i| !self.data.entries[i].read)
                    .count();
                ui.weak(format!("当前 {} 篇 · 未读 {} 篇", indices.len(), unread));
                if let Some(last) = self.data.row(&self.data.last) {
                    if ui.link("继续阅读").on_hover_text(&last.title).clicked() {
                        resume = Some(last.key.clone());
                    }
                }
            }
            if self.remote() && self.data.entries.iter().any(Entry::edited) {
                review = ui.link("核对标记").clicked();
            }
        });
        if review {
            self.leave_article();
            self.panel = Panel::Settings;
            self.pending = Some(direct::changes(&self.data));
            return indices;
        }
        if let Some(key) = resume {
            self.open_from_list(ui, cx.store, &indices, &key, true);
            return indices;
        }

        let summaries = self.data.prefs.summaries;
        let height = rows::height(summaries);
        ui.spacing_mut().item_spacing.y = 2.;
        let mut scroll = crate::scroll::vertical()
            .id_salt((
                "rss-stream",
                &self.accounts.current,
                self.filter as u8,
                &self.from,
                &self.group,
                &self.query,
                cx.query,
            ))
            .auto_shrink([false, false]);
        if let (Some(r), Some(i)) = (&mut self.reader, current) {
            self.shown = self.shown.max(i + 1);
            if std::mem::take(&mut r.reveal_current) {
                let top = i as f32 * (height + ui.spacing().item_spacing.y);
                scroll =
                    scroll.vertical_scroll_offset((top - ui.available_height() * 0.32).max(0.));
            }
        }
        let visible = if reading {
            indices.len()
        } else {
            self.shown.max(40).min(indices.len())
        };
        let local_more = visible < indices.len();
        let cursor = if self.filter == Filter::Stars {
            &self.star_cursor
        } else {
            &self.cursor
        };
        let remote_more = !reading && !cursor.is_empty() && self.jobs.is_none();
        let mut more = false;
        let mut intent = None;
        let sources: HashMap<_, _> = self.data.sources.iter().map(|s| (&s.id, s)).collect();
        let pics = if self.data.prefs.images && !cx.store.is_preview() {
            self.cache.as_ref()
        } else {
            None
        };
        if indices.is_empty() {
            ui.add_space(12.);
            if self.data.entries.is_empty() {
                ui.strong("还没有文章，刷新后在这里阅读。");
            } else {
                ui.strong("目前没有符合条件的文章");
            }
        }
        let count = visible + usize::from(local_more || remote_more);
        scroll.show_rows(ui, height, count, |ui, range| {
            for i in range {
                if i == visible {
                    if local_more {
                        if ui
                            .button(format!("显示更多 · 还有 {} 篇", indices.len() - visible))
                            .clicked()
                        {
                            self.shown = visible + 40;
                        }
                    } else {
                        more = ui.button("读取较早的文章").clicked();
                    }
                    continue;
                }
                let index = indices[i];
                let row = &self.data.entries[index];
                let Some(source) = sources.get(&row.source) else {
                    continue;
                };
                let action = ui.push_id(&row.key, |ui| {
                    rows::article(
                        ui,
                        &mut self.pictures,
                        pics,
                        row,
                        source,
                        summaries,
                        current == Some(i),
                    )
                });
                if let Some(choice) = action.inner {
                    intent = Some((index, choice));
                }
            }
        });
        if more {
            self.refresh(ui.ctx(), cx.store, true, self.filter == Filter::Stars);
        }
        if let Some((index, choice)) = intent {
            let e = &self.data.entries[index];
            let key = e.key.clone();
            match choice {
                rows::Intent::Read if self.reader.as_ref().is_none_or(|r| r.id != key) => {
                    self.open_from_list(ui, cx.store, &indices, &key, false);
                }
                rows::Intent::Read => {}
                rows::Intent::Source => {
                    let source = e.source.clone();
                    self.select_scope("", &source);
                    return self.stream_indices(cx.query);
                }
                rows::Intent::Mark(flag) => self.mark(cx.store, &key, flag, !e.value(flag)),
            }
        }
        indices
    }

    fn preview_article(&mut self, ui: &mut Ui, store: &mut Store, indices: &[usize]) {
        let Some(&first) = indices.first() else {
            return;
        };
        // Excerpts are already local. Do not fetch, start audio, mark read or
        // replace the resume position until the reader chooses an article.
        let index = indices
            .iter()
            .copied()
            .find(|&i| self.data.entries[i].key == self.data.last)
            .unwrap_or(first);
        let entry = &self.data.entries[index];
        let resume = entry.key == self.data.last;
        let source = self.data.sources.iter().find(|s| s.id == entry.source);
        let mut open = false;
        crate::scroll::vertical()
            .id_salt(("rss.preview", &entry.key))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                egui::Frame::new().inner_margin(22).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.add_space(18.);
                    byline(ui, entry, source);
                    ui.add_space(10.);
                    open = ui
                        .add(
                            egui::Label::new(RichText::new(&entry.title).size(26.).strong())
                                .wrap()
                                .sense(Sense::click()),
                        )
                        .on_hover_text("阅读文章")
                        .clicked();
                    if self.data.prefs.summaries && !entry.summary.is_empty() {
                        ui.add_space(12.);
                        ui.add(
                            egui::Label::new(
                                RichText::new(&entry.summary)
                                    .size(17.)
                                    .line_height(Some(28.)),
                            )
                            .wrap()
                            .selectable(true),
                        );
                    }
                    ui.add_space(18.);
                    open |= action(
                        ui,
                        if resume {
                            "继续阅读"
                        } else {
                            "开始阅读"
                        },
                    )
                    .clicked();
                });
            });
        if open {
            let key = entry.key.clone();
            self.open_from_list(ui, store, indices, &key, true);
        }
    }
}
