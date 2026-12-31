//! The same stream drives both browsing and reading. Only the visible panes
//! change with window size. Each pane has its own stable scroll and focus IDs.
use super::*;
use egui::{vec2, UiBuilder};

#[derive(Clone, Copy)]
enum Divider {
    Sources,
    List,
}

impl Divider {
    // Constrain the effective widths, keeping the requested widths intact
    // so restoring a maximized window also restores the user's layout.
    fn width(self, available: f32, requested: Option<f32>) -> f32 {
        let (default, min, max) = match self {
            Self::Sources => (
                (available * 0.185).clamp(178., 246.),
                178.,
                (available - MIN_LIST - MIN_READER).min(344.),
            ),
            Self::List => (
                (available * 0.365).clamp(MIN_LIST, 414.),
                MIN_LIST,
                (available - MIN_READER).min(620.),
            ),
        };
        requested
            .unwrap_or(default.round())
            .clamp(min, max.max(min))
    }
}

fn pane(ui: &mut Ui, id: &str, area: Rect) -> Ui {
    let inset = (area.width() * 0.035).clamp(9., 14.);
    let mut child = ui.new_child(
        UiBuilder::new()
            .id_salt(id)
            .max_rect(area.shrink2(vec2(inset, 11.)))
            .layout(Layout::top_down(Align::Min)),
    );
    child.shrink_clip_rect(area);
    child.spacing_mut().item_spacing = vec2(5., 5.);
    child.spacing_mut().button_padding = vec2(7., 4.);
    child.spacing_mut().interact_size.y = 28.;
    child
}

fn take_column(ui: &Ui, area: &mut Rect, divider: Divider, preference: &mut Option<f32>) -> Rect {
    let name = match divider {
        Divider::Sources => "订阅源宽度",
        Divider::List => "文章列表宽度",
    };
    let initial = divider.width(area.width(), *preference);
    let grip = Rect::from_center_size(
        area.left_center() + vec2(initial, 0.),
        vec2(10., area.height()),
    );
    let hit = ui
        .interact(
            grip,
            ui.id().with(("rss.divider", name)),
            Sense::click_and_drag(),
        )
        .on_hover_cursor(egui::CursorIcon::ResizeHorizontal)
        .on_hover_text(format!("{name} · 拖动调整，双击复位"));
    hit.widget_info(|| egui::WidgetInfo::slider(hit.enabled(), f64::from(initial), name));
    if hit.double_clicked() {
        *preference = None;
    } else if hit.dragged() {
        ui.ctx().set_cursor_icon(egui::CursorIcon::ResizeHorizontal);
        if let Some(pos) = hit.interact_pointer_pos() {
            *preference = Some(divider.width(area.width(), Some((pos.x - area.left()).round())));
        }
    } else if hit.enabled()
        && hit.has_focus()
        && !ui
            .ctx()
            .memory(|m| m.any_popup_open() || m.top_modal_layer().is_some())
    {
        // Keep repeated adjustments on the divider. Tab still moves focus on.
        ui.memory_mut(|m| {
            m.set_focus_lock_filter(
                hit.id,
                egui::EventFilter {
                    horizontal_arrows: true,
                    ..Default::default()
                },
            );
        });
        let pressed = |key| {
            ui.input_mut(|i| i.modifiers.is_none() && i.consume_key(egui::Modifiers::NONE, key))
        };
        if pressed(egui::Key::Home) {
            *preference = None;
        } else if pressed(egui::Key::ArrowLeft) {
            *preference = Some(divider.width(area.width(), Some(initial - 12.)));
        } else if pressed(egui::Key::ArrowRight) {
            *preference = Some(divider.width(area.width(), Some(initial + 12.)));
        }
    }
    let mut column = *area;
    column.max.x = column.min.x + divider.width(area.width(), *preference);
    area.min.x = column.right();
    let active = hit.hovered() || hit.dragged() || hit.has_focus();
    let stroke = if active {
        ui.visuals().selection.stroke
    } else {
        ui.visuals().window_stroke
    };
    ui.painter()
        .line_segment([column.right_top(), column.right_bottom()], stroke);
    let grip = Rect::from_center_size(column.right_center(), vec2(3., 30.));
    ui.painter()
        .rect_filled(grip, 2, if active { accent(ui) } else { stroke.color });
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
        self.view.split = can_split(size);
        let show_stream = self.reader.is_none() || self.view.split && !self.hide_queue;
        let show_sources = show_stream && size.x >= 952.;
        let shortcut = interaction::shortcut(ui, self.reader.as_ref());
        let (mut area, _) = ui.allocate_exact_size(size, Sense::hover());
        ui.painter().rect_filled(area, 10, ui.visuals().window_fill);
        if show_sources {
            let tree = take_column(ui, &mut area, Divider::Sources, &mut self.view.source_width);
            let tint = ui
                .visuals()
                .window_fill
                .lerp_to_gamma(ui.visuals().faint_bg_color, 0.56);
            ui.painter().rect_filled(tree.shrink(1.), 9, tint);
            self.source_nav(&mut pane(ui, "rss.sources", tree));
            if self.panel != Panel::Articles {
                return;
            }
        }
        let mut indices = Vec::new();
        if show_stream {
            let list = if self.view.split {
                take_column(ui, &mut area, Divider::List, &mut self.view.stream_width)
            } else {
                area
            };
            let mut stream = pane(ui, "rss.stream", list);
            indices = self.article_list(&mut stream, cx, show_sources, shortcut);
        }
        if (self.view.split || !show_stream) && self.panel == Panel::Articles {
            let mut reader = pane(ui, "rss.reader", area);
            if self.reader.is_some() {
                self.article_ui(&mut reader, cx, shortcut);
            } else {
                self.preview_article(&mut reader, cx.store, &indices);
            }
        }
    }

    fn filters(&mut self, ui: &mut Ui, has_tree: bool, shortcut: Shortcut) {
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().interact_size.y = 30.;
            ui.spacing_mut().item_spacing.x = 4.;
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
                    self.reset_stream();
                }
            }
            if self.filtered() {
                let label = if ui.available_size_before_wrap().x >= 68. {
                    "清除筛选"
                } else {
                    "清除"
                };
                if ui
                    .link(label)
                    .on_hover_text("清除本页搜索、来源、分组和状态筛选")
                    .clicked()
                {
                    self.clear_filters();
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
        if self.reader.is_none() && shortcut == Shortcut::Find {
            field.request_focus();
        }
        if field.changed() {
            self.reset_stream();
        }
    }

    fn stream_indices(&self, global: &str) -> Vec<usize> {
        let Some(r) = self.reader.as_ref() else {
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

    fn article_list(
        &mut self,
        ui: &mut Ui,
        cx: &mut Context<'_>,
        has_tree: bool,
        shortcut: Shortcut,
    ) -> Vec<usize> {
        self.filters(ui, has_tree, shortcut);
        if self.panel != Panel::Articles {
            return vec![];
        }
        let indices = self.stream_indices(cx.query);
        let reading = self.reader.is_some();
        let current = self
            .reader
            .as_ref()
            .and_then(|r| r.queue.iter().position(|k| k == &r.id));
        let preview = if reading {
            None
        } else {
            self.view.cursor.position(&self.data, &indices).map(|i| {
                let slot = if let Shortcut::Preview(step) = shortcut {
                    i.saturating_add_signed(step).min(indices.len() - 1)
                } else {
                    i
                };
                let row = &self.data.entries[indices[slot]];
                self.view
                    .cursor
                    .select(&row.key, slot, matches!(shortcut, Shortcut::Preview(_)));
                slot
            })
        };
        let mut resume = None;
        let mut review = false;
        ui.horizontal_wrapped(|ui| {
            if let Some(reader) = self.reader.as_mut() {
                if ui
                    .link("定位当前")
                    .on_hover_text("滚动到正在阅读的文章")
                    .clicked()
                {
                    reader.reveal_current = true;
                }
                ui.weak(format!("共 {} 篇", indices.len()));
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
        if let Some(i) = current.or(preview) {
            self.shown = self.shown.max((i / 40 + 1) * 40);
            let reveal = if let Some(r) = &mut self.reader {
                std::mem::take(&mut r.reveal_current)
            } else {
                std::mem::take(&mut self.view.cursor.reveal)
            };
            if reveal {
                let offset = self.view.cursor.reveal_row(
                    i,
                    height,
                    ui.spacing().item_spacing.y,
                    ui.available_height(),
                );
                scroll = scroll.vertical_scroll_offset(offset);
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
        let mut intent = preview
            .filter(|_| shortcut == Shortcut::Open)
            .map(|i| (indices[i], rows::Intent::Read));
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
        let output = scroll.show_rows(ui, height, count, |ui, range| {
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
                        if current == Some(i) {
                            rows::State::Reading
                        } else if preview == Some(i) {
                            rows::State::Preview
                        } else {
                            rows::State::Idle
                        },
                    )
                });
                if let Some(choice) = action.inner {
                    intent = Some((index, choice));
                }
            }
        });
        self.view.cursor.offset = output.state.offset.y;
        if more {
            self.refresh(ui.ctx(), cx.store, true, self.filter == Filter::Stars);
        }
        if let Some((index, choice)) = intent {
            let e = &self.data.entries[index];
            let key = e.key.clone();
            match choice {
                rows::Intent::Read if self.reader.as_ref().is_none_or(|r| r.id != key) => {
                    self.open_from_list(ui, cx.store, &indices, &key, shortcut == Shortcut::Open);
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
        let Some(slot) = self.view.cursor.position(&self.data, indices) else {
            return;
        };
        // Excerpts are already local. Do not fetch, start audio, mark read or
        // replace the resume position until the reader chooses an article.
        let entry = &self.data.entries[indices[slot]];
        let resume = entry.key == self.data.last;
        let source = self.data.sources.iter().find(|s| s.id == entry.source);
        let prefs = &self.data.prefs;
        let w = ui.available_width();
        let (column, width) = column_widths(prefs, w);
        let mut open = false;
        ui.horizontal(|ui| {
            ui.set_min_height(30.);
            ui.add_space(7.);
            ui.label(RichText::new("预览").strong().color(accent(ui)));
            ui.weak(format!("{} / {}", slot + 1, indices.len()));
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                ui.weak("J / K 切换")
                    .on_hover_text("上下键也可选择，按 Enter 阅读");
            });
        });
        let (bar, _) = ui.allocate_exact_size(vec2(w, 3.), Sense::hover());
        ui.painter().line_segment(
            [bar.left_center(), bar.right_center()],
            ui.visuals().window_stroke,
        );
        surface(ui).fill(ui.visuals().window_fill).show(ui, |ui| {
            crate::scroll::vertical()
                .id_salt(("rss.preview", &entry.key))
                .auto_shrink([false, false])
                .show(ui, |ui| {
                    ui.set_width(column);
                    ui.vertical_centered(|ui| {
                        ui.set_width(width);
                        ui.with_layout(Layout::top_down(Align::Min), |ui| {
                            open = headline(ui, entry, source, prefs, true);
                            if prefs.summaries && !entry.summary.is_empty() {
                                ui.add(
                                    egui::Label::new(paragraph(&entry.summary, prefs))
                                        .wrap()
                                        .selectable(true),
                                );
                                ui.add_space(18.);
                            }
                            open |= action(
                                ui,
                                if resume {
                                    "继续阅读"
                                } else {
                                    "开始阅读"
                                },
                            )
                            .on_hover_text("按 Enter 打开文章")
                            .clicked();
                        });
                    });
                });
        });
        if open {
            let key = entry.key.clone();
            self.open_from_list(ui, store, indices, &key, true);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use egui::{Event, Key, Modifiers};

    #[test]
    fn dragging_never_squeezes_the_reader_or_forgets_a_wide_layout() {
        let requested = Some(580.);
        for available in [724., 800., 952., 1200., 1920.] {
            let tree = if available >= 952. {
                Divider::Sources.width(available, Some(350.))
            } else {
                0.
            };
            let list = Divider::List.width(available - tree, requested);
            assert!(list >= MIN_LIST);
            assert!(available - tree - list >= MIN_READER);
            assert!(tree <= 344.);
        }
        assert_eq!(Divider::List.width(724., requested), MIN_LIST);
        assert_eq!(Divider::List.width(1500., requested), 580.);
        assert_eq!(Divider::List.width(1500., None), 414.);
    }

    impl Feeds {
        pub(crate) fn unread_fixture(store: &mut Store) -> Self {
            let mut feeds = Feeds::default();
            feeds.initialize(store).unwrap();
            let scope = &feeds.accounts.current;
            let source = Source::local(scope, "https://example.org/rss", "Example", "");
            let body = Body::default()
                .cache(feeds.cache.as_ref().unwrap(), &Cancel::default())
                .unwrap();
            for id in ["a", "b", "c"] {
                feeds.data.entries.push(Entry {
                    key: state::article_key(scope, id),
                    id: id.into(),
                    title: id.into(),
                    source: source.id.clone(),
                    body: body.clone(),
                    ..Default::default()
                });
            }
            feeds.data.sources.push(source);
            feeds.data.prefs.supplement = false;
            feeds.data.prefs.images = false;
            feeds.data.prefs.mark = true;
            feeds.filter = Filter::Unread;
            feeds
        }
    }

    #[test]
    fn keyboard_preview_stays_local_and_enter_opens_only_outside_search() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut feeds = Feeds::unread_fixture(&mut store);
        let frame = |feeds: &mut Feeds, store: &mut Store, key, modifiers| {
            let input = egui::RawInput {
                screen_rect: Some(Rect::from_min_size(Pos2::ZERO, vec2(1280., 720.))),
                focused: true,
                modifiers,
                events: [true, false]
                    .map(|pressed| Event::Key {
                        key,
                        physical_key: None,
                        pressed,
                        repeat: false,
                        modifiers,
                    })
                    .to_vec(),
                ..Default::default()
            };
            let mut cx = Context {
                store,
                query: "",
                navigate: None,
                notice: None,
            };
            let _ = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| feeds.ui(ui, &mut cx));
            });
        };
        frame(&mut feeds, &mut store, Key::J, Modifiers::NONE);
        assert_eq!(feeds.view.cursor.slot, 1);
        frame(&mut feeds, &mut store, Key::F, Modifiers::COMMAND);
        frame(&mut feeds, &mut store, Key::Enter, Modifiers::NONE);
        assert!(feeds.reader.is_none());
        assert!(feeds.data.last.is_empty());
        assert_eq!(feeds.data.unread(), 3);
        assert!(store.pending().is_empty());
        frame(&mut feeds, &mut store, Key::Enter, Modifiers::NONE);
        assert_eq!(feeds.reader.as_ref().unwrap().id, feeds.data.entries[1].key);
        assert_eq!(feeds.data.unread(), 2);
        feeds.hide_queue = true;
        assert!(feeds.back());
        assert!(feeds.reader.is_some() && !feeds.hide_queue);
        assert!(feeds.back());
        assert!(feeds.reader.is_none());
        let list = matching(&feeds, "");
        assert_eq!(list, [0, 2]);
        assert_eq!(feeds.view.cursor.position(&feeds.data, &list), Some(1));
        feeds.nav_query = "example".into();
        feeds.query = "a".into();
        feeds.workspace_query = "shared".into();
        assert!(feeds.back());
        assert!(!feeds.filtered());
        assert_eq!(feeds.workspace_query, "shared");
    }
}
