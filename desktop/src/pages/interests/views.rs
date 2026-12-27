use super::*;
use egui::{Button, Color32, ComboBox, Frame, TextEdit};

fn accent(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(116, 218, 196)
    } else {
        Color32::from_rgb(16, 121, 105)
    }
}

fn card<R>(ui: &mut Ui, body: impl FnOnce(&mut Ui) -> R) -> R {
    let bg = if ui.visuals().dark_mode {
        ui.visuals().faint_bg_color
    } else {
        Color32::WHITE
    };
    Frame::new()
        .fill(bg)
        .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
        .inner_margin(12)
        .corner_radius(11)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            body(ui)
        })
        .inner
}

fn title(ui: &mut Ui, text: impl Into<String>) {
    ui.label(RichText::new(text).size(18.).strong());
}
fn chip(ui: &mut Ui, label: &str) {
    let color = accent(ui);
    Frame::new()
        .fill(color.gamma_multiply(0.11))
        .inner_margin(5)
        .corner_radius(8)
        .show(ui, |ui| {
            ui.label(RichText::new(label).color(color).size(13.0))
        });
}

pub(super) fn action(ui: &mut Ui, text: &str, enabled: bool) -> bool {
    ui.add_enabled(
        enabled,
        Button::new(RichText::new(text).color(Color32::WHITE).strong())
            .fill(Color32::from_rgb(16, 121, 105))
            .corner_radius(12)
            .min_size(egui::vec2(90., 32.)),
    )
    .clicked()
}

pub(super) fn page_range(
    ui: &mut Ui,
    page: &mut usize,
    count: usize,
    per_page: usize,
) -> std::ops::Range<usize> {
    let last = count.saturating_sub(1) / per_page;
    *page = (*page).min(last);
    if last > 0 {
        ui.horizontal_wrapped(|ui| {
            if ui.add_enabled(*page > 0, Button::new("上一页")).clicked() {
                *page -= 1;
            }
            ui.label(format!("{} / {} 页", *page + 1, last + 1));
            if ui
                .add_enabled(*page < last, Button::new("下一页"))
                .clicked()
            {
                *page += 1;
            }
        });
    }
    *page * per_page..((*page + 1) * per_page).min(count)
}

fn tile(ui: &mut Ui, item: &Item, label: &str, extra: &mut impl FnMut(&mut Ui, &Item)) -> bool {
    let mut clicked = false;
    ui.push_id(&item.key, |ui| {
        card(ui, |ui| {
            ui.horizontal_wrapped(|ui| {
                source_icon(ui, item.origin, 30.);
                ui.label(
                    RichText::new(item.origin.label())
                        .size(13.)
                        .strong()
                        .color(accent(ui)),
                );
                if item.missing {
                    ui.small("失效或不可见");
                }
                if item.fresh() {
                    chip(ui, "有新版本");
                }
                if !label.is_empty() {
                    ui.small(label);
                }
            });
            clicked |= ui
                .add(
                    Button::new(RichText::new(item.name()).size(17.).strong())
                        .frame(false)
                        .wrap(),
                )
                .clicked();
            if !item.caption.is_empty() {
                ui.label(limit(&item.caption, 96));
            }
            ui.horizontal_wrapped(|ui| {
                if !item.by.is_empty() {
                    ui.small(limit(&item.by, 30));
                }
                if !item.language.is_empty() {
                    ui.small(&item.language);
                }
                if let Some(n) = item.stars {
                    ui.small(format!("{n} Stars"));
                }
                for tag in item.topics.iter().chain(&item.folders).take(3) {
                    chip(ui, &limit(tag, 16));
                }
                clicked |= ui.link("查看详情").clicked();
                extra(ui, item);
            });
        });
    });
    clicked
}

fn tiles(ui: &mut Ui, rows: &[&Item], label: impl Fn(&Item) -> String) -> Option<Item> {
    tiles_with(ui, rows, label, |_, _| {})
}

fn tiles_with(
    ui: &mut Ui,
    rows: &[&Item],
    label: impl Fn(&Item) -> String,
    mut extra: impl FnMut(&mut Ui, &Item),
) -> Option<Item> {
    let mut clicked = None;
    let cols = if ui.available_width() >= 1120. {
        3
    } else if ui.available_width() >= 720. {
        2
    } else {
        1
    };
    for chunk in rows.chunks(cols) {
        ui.columns(cols, |uis| {
            for (column, row) in uis.iter_mut().zip(chunk) {
                if tile(column, row, &label(row), &mut extra) {
                    clicked = Some((*row).clone());
                }
            }
        });
    }
    clicked
}

fn saved_list(
    ui: &mut Ui,
    rows: &[&Item],
    date: impl Fn(&Item) -> String,
    mut subscribe: impl FnMut(&mut Ui, &Item),
) -> Option<Item> {
    let mut picked = None;
    if rows.is_empty() {
        return None;
    }
    card(ui, |ui| {
        ui.spacing_mut().item_spacing.y = 5.;
        for (i, &item) in rows.iter().enumerate() {
            if i > 0 {
                ui.separator();
            }
            ui.push_id(&item.key, |ui| {
                ui.horizontal(|ui| {
                    source_icon(ui, item.origin, 32.);
                    let w = (ui.available_width() - 99.).max(100.);
                    ui.allocate_ui_with_layout(
                        egui::vec2(w, 1.),
                        egui::Layout::top_down(egui::Align::Min),
                        |ui| {
                            ui.set_width(w);
                            ui.spacing_mut().item_spacing.y = 2.;
                            let label =
                                egui::Label::new(RichText::new(item.name()).size(16.).strong())
                                    .truncate()
                                    .sense(egui::Sense::click());
                            if ui.add(label).on_hover_text(item.name()).clicked() {
                                picked = Some(item.clone());
                            }
                            let mut info = vec![item.origin.label().to_string(), date(item)];
                            if item.missing {
                                info.push("失效或不可见".into());
                            }
                            if item.fresh() {
                                info.push("有新版本".into());
                            }
                            for text in [&item.language, &item.by] {
                                if !text.is_empty() {
                                    info.push(limit(text, 32));
                                }
                            }
                            if let Some(n) = item.stars {
                                info.push(format!("{n} Stars"));
                            }
                            info.extend(item.topics.iter().chain(&item.folders).take(3).cloned());
                            let detail = info.join("  ·  ");
                            ui.add(
                                egui::Label::new(
                                    RichText::new(&detail).size(13.).color(secondary_ink(ui)),
                                )
                                .truncate(),
                            )
                            .on_hover_text(detail);
                            if !item.caption.is_empty() {
                                ui.add(
                                    egui::Label::new(RichText::new(&item.caption).size(14.))
                                        .truncate(),
                                )
                                .on_hover_text(limit(&item.caption, 240));
                            }
                        },
                    );
                    ui.vertical(|ui| {
                        if ui.link("查看详情").clicked() {
                            picked = Some(item.clone());
                        }
                        subscribe(ui, item);
                    });
                });
            });
        }
    });
    picked
}

fn secondary_ink(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(174, 195, 210)
    } else {
        Color32::from_rgb(84, 105, 126)
    }
}

fn stars_notes(ui: &mut Ui) {
    let muted = secondary_ink(ui);
    Frame::new()
        .fill(ui.visuals().panel_fill)
        .corner_radius(14)
        .inner_margin(20)
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.spacing_mut().item_spacing.y = 5.;
            ui.label(RichText::new("公开访问").size(17.).strong());
            ui.label(RichText::new("无需令牌，每次最多读取 50 页。").color(muted));
            ui.add_space(8.);
            ui.label(RichText::new("收藏空间").size(17.).strong());
            ui.label(
                RichText::new("首次保存会关联本机空间。\n更换用户名后，收藏会存入独立空间。")
                    .color(muted),
            );
        });
}

fn space_label(user: &str) -> &str {
    if user.is_empty() {
        "本机"
    } else {
        user
    }
}

impl Interests {
    pub(super) fn open_add(&mut self, source: Source) {
        self.source = source;
        self.view = View::Add;
        self.message.clear();
        self.user = self.atlas.current.clone();
    }

    pub(super) fn add(&mut self, ui: &mut Ui) -> Result<(), String> {
        let compact = ui.available_width() < 560.;
        let frame = Frame::new()
            .fill(ui.visuals().window_fill())
            .corner_radius(18)
            .inner_margin(if compact { 16 } else { 28 });
        frame.show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().interact_size.y = 38.;
                ui.spacing_mut().button_padding.x = if compact { 10. } else { 18. };
                ui.spacing_mut().item_spacing.x = 6.;
                for (source, label) in [
                    (Source::Local, "粘贴与文件"),
                    (Source::Github, "GitHub"),
                    (Source::Bili, "B 站"),
                ] {
                    let text = RichText::new(label).size(16.).strong();
                    ui.selectable_value(&mut self.source, source, text);
                }
            });
            ui.add_space(4.);
            ui.separator();
            ui.add_space(if compact { 6. } else { 14. });
            match self.source {
                Source::Local => {
                    ui.add(
                        TextEdit::multiline(&mut self.paste)
                            .id_salt(("interest-import", &self.atlas.current))
                            .desired_rows(7)
                            .desired_width(f32::INFINITY)
                            .char_limit(MAX_BYTES)
                            .hint_text("在此粘贴 GitHub 仓库、B 站视频、小红书分享或清单"),
                    );
                    ui.small("离线解析 UTF-8 文本、CSV、TSV、JSON。每份最多 8 MiB、一万条。短链保留原样。");
                    ui.horizontal_wrapped(|ui| {
                        if action(ui, "本机预览", !self.paste.trim().is_empty()) {
                            self.start(Task::Paste(self.paste.clone()));
                        }
                        if ui
                            .add_enabled(!self.preview_mode, Button::new("选择清单"))
                            .clicked()
                        {
                            if let Some(path) = rfd::FileDialog::new()
                                .add_filter("收藏清单", &["json", "csv", "tsv", "txt"])
                                .pick_file()
                            {
                                self.start(Task::File(path));
                            }
                        }
                        if ui.button("清空输入").clicked() {
                            self.paste.clear();
                        }
                    });
                }
                Source::Github => {
                    if self.stars_import(ui) {
                        self.start(Task::Collect(self.user.clone(), true));
                    }
                }
                Source::Bili => {
                    title(ui, "公开收藏夹");
                    ui.add(
                        TextEdit::singleline(&mut self.folder)
                            .id_salt(("interest-folder", &self.atlas.current))
                            .desired_width(f32::INFINITY)
                            .hint_text("编号或含 fid 的收藏夹地址"),
                    );
                    ui.small(
                        "仅读取访客可见的视频，每次最多 150 页。遇到访问限制可改用自己的导出清单。",
                    );
                    if action(ui, "预览公开收藏夹", !self.folder.trim().is_empty()) {
                        self.start(Task::Collect(self.folder.clone(), false));
                    }
                }
            }
        });
        Ok(())
    }

    fn stars_import(&mut self, ui: &mut Ui) -> bool {
        let width = ui.available_width();
        if width < 900. {
            let preview = self.stars_form(ui);
            ui.add_space(12.);
            stars_notes(ui);
            return preview;
        }
        ui.horizontal_top(|ui| {
            let gap = 36.;
            let notes = (width * 0.34).clamp(350., 480.);
            ui.spacing_mut().item_spacing.x = gap;
            let preview = ui
                .vertical(|ui| {
                    ui.set_width(width - gap - notes);
                    self.stars_form(ui)
                })
                .inner;
            ui.vertical(|ui| {
                ui.set_width(notes);
                stars_notes(ui);
            });
            preview
        })
        .inner
    }

    fn stars_form(&mut self, ui: &mut Ui) -> bool {
        let width = ui.available_width();
        let muted = secondary_ink(ui);
        ui.horizontal(|ui| {
            ui.spacing_mut().item_spacing.x = 14.;
            if width >= 300. {
                let (r, _) = ui.allocate_exact_size(egui::vec2(56., 56.), egui::Sense::hover());
                let tile = if ui.visuals().dark_mode {
                    ui.visuals().selection.bg_fill
                } else {
                    NAVY
                };
                ui.painter().rect_filled(r, 15., tile);
                ui.painter().text(
                    r.center(),
                    egui::Align2::CENTER_CENTER,
                    "★",
                    egui::FontId::proportional(32.),
                    MINT,
                );
            }
            ui.vertical(|ui| {
                ui.set_width(ui.available_width());
                ui.spacing_mut().item_spacing.y = 5.;
                ui.label(RichText::new("导入 GitHub Stars").size(24.).strong());
                ui.label(
                    RichText::new("先预览公开仓库，确认后再保存到本机。")
                        .size(16.)
                        .color(muted),
                );
            });
        });
        ui.add_space(14.);
        let label = ui.label(RichText::new("GitHub 用户名").size(17.).strong());
        let inline = width >= 480.;
        let button_width = if inline { 164. } else { width };
        let controls = |ui: &mut Ui| {
            let field_width = if inline {
                width - button_width - ui.spacing().item_spacing.x
            } else {
                width
            };
            let edit = TextEdit::singleline(&mut self.user)
                // Keep the same edit field and focus when the form changes columns.
                .id(egui::Id::new(("interest-user", &self.atlas.current)))
                .hint_text(RichText::new("输入公开用户名").color(muted))
                .font(egui::FontId::proportional(18.))
                .margin(egui::Margin::symmetric(14, 8))
                .min_size(egui::vec2(0., 50.))
                .vertical_align(egui::Align::Center)
                .desired_width(f32::INFINITY);
            ui.add_sized([field_width, 50.], edit).labelled_by(label.id);
            let (bg, fg) = if ui.visuals().dark_mode {
                (MINT, NAVY)
            } else {
                (accent(ui), Color32::WHITE)
            };
            ui.add_enabled(
                !self.user.trim().is_empty(),
                Button::new(RichText::new("预览公开 Stars").size(17.).color(fg).strong())
                    .fill(bg)
                    .corner_radius(11)
                    .min_size(egui::vec2(button_width, 50.)),
            )
            .clicked()
        };
        ui.spacing_mut().item_spacing.x = 12.;
        if inline {
            ui.horizontal(controls).inner
        } else {
            ui.vertical_centered(controls).inner
        }
    }

    pub(super) fn preview(&mut self, ui: &mut Ui, store: &mut Store) -> Result<(), String> {
        let review = self.review.as_mut().ok_or("请重新读取清单")?;
        let batch = &review.batch;
        let report = &batch.report;
        let count = batch.rows.len();
        let mut save = false;
        card(ui, |ui| {
            title(ui, format!("{}  ·  {} 条可选", batch.label, count));
            let notes = [
                ("重复", report.total.saturating_sub(count + report.skipped)),
                ("跳过", report.skipped),
                ("已有", review.existing.len()),
                (
                    "缺日期",
                    batch.rows.values().filter(|r| r.saved.is_none()).count(),
                ),
            ]
            .into_iter()
            .filter(|(_, n)| *n > 0)
            .map(|(label, n)| format!("{label} {n}"))
            .collect::<Vec<_>>();
            if !notes.is_empty() {
                ui.label(format!("原始 {}  ·  {}", report.total, notes.join("  ·  ")));
            }
            if report.partial() {
                ui.label(format!("只合并已选内容，保留未见项目。{}", report.gap));
            }
            if review.missing > 0 && review.selected.len() == count {
                ui.label(format!(
                    "本次完整读取少了 {} 项。保存后将它们标为不可见并暂停检查，保留本机备注。",
                    review.missing
                ));
            }
            if ui
                .push_id(("interest-preview-search", &self.atlas.current), |ui| {
                    let width = ui.available_width();
                    crate::desktop_ui::search(ui, &mut review.search, "筛选预览清单", width)
                })
                .inner
                .changed()
            {
                review.page = 0;
            }
        });
        let term = review.search.trim().to_lowercase();
        let matching = batch
            .rows
            .values()
            .filter(|item| item.matches(&term, ""))
            .collect::<Vec<_>>();
        ui.horizontal_wrapped(|ui| {
            if ui.button("全选").clicked() {
                review.selected = batch.rows.keys().cloned().collect();
            }
            if ui.button("仅新增").clicked() {
                review.selected = batch
                    .rows
                    .keys()
                    .filter(|k| !review.existing.contains(*k))
                    .cloned()
                    .collect();
            }
            if ui.button("仅选匹配").clicked() {
                review.selected = matching.iter().map(|r| r.key.clone()).collect();
            }
            if ui.button("全不选").clicked() {
                review.selected.clear();
            }
            let label = if count == 0 {
                "确认更新状态".to_string()
            } else {
                format!("保存 {} 条", review.selected.len())
            };
            save = action(ui, &label, !review.selected.is_empty() || count == 0);
        });
        let range = page_range(ui, &mut review.page, matching.len(), 40);
        card(ui, |ui| {
            for row in &matching[range] {
                let mut checked = review.selected.contains(&row.key);
                let status = if review.existing.contains(&row.key) {
                    "已有"
                } else {
                    "新增"
                };
                if ui
                    .checkbox(
                        &mut checked,
                        format!(
                            "{}  ·  {}  ·  {}  ·  {}",
                            row.name(),
                            row.origin.label(),
                            day(row.saved),
                            status
                        ),
                    )
                    .changed()
                {
                    if checked {
                        review.selected.insert(row.key.clone());
                    } else {
                        review.selected.remove(&row.key);
                    }
                }
            }
        });
        if save {
            self.save_review(store)?;
        }
        Ok(())
    }

    pub(super) fn sources(&mut self, ui: &mut Ui, store: &mut Store) -> Result<(), String> {
        let mut switch = None;
        let mut read = None;
        card(ui, |ui| {
            title(ui, "收藏空间");
            ui.horizontal_wrapped(|ui| {
                for name in self.atlas.spaces.keys() {
                    if ui
                        .selectable_label(name == &self.atlas.current, space_label(name))
                        .clicked()
                        && name != &self.atlas.current
                    {
                        switch = Some(name.clone());
                    }
                }
            });
            ui.small("切换空间保留原收藏。同步只针对已授权的当前空间。");
            if ui.button("添加公开来源").clicked() {
                self.open_add(Source::Github);
            }
        });
        title(ui, "最近读取");
        if self.atlas.active().reports.is_empty() {
            ui.label("保存清单后，这里会显示读取结果。");
        }
        for (name, r) in &self.atlas.active().reports {
            card(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    chip(ui, if r.partial() { "部分" } else { "完整" });
                    ui.label(name);
                    if let Some((source, key)) = name.split_once(" · ") {
                        if ui.button("重新预览").clicked() {
                            read = Some(Task::Collect(key.to_string(), source == "GitHub"));
                        }
                    }
                });
                ui.label(format!(
                    "{}  ·  {} 页  ·  {} 条  ·  跳过 {} 条",
                    day(from_ms(r.when)),
                    r.pages,
                    r.total,
                    r.skipped
                ));
                if r.partial() {
                    if !r.gap.is_empty() {
                        ui.label(&r.gap);
                    }
                    if let Some(t) = r.last_full {
                        ui.small(format!("上次完整读取  {}", day(from_ms(t))));
                    }
                }
            });
        }
        if let Some(name) = switch {
            let mut next = self.atlas.clone();
            next.current = name;
            self.commit(store, next, true)?;
            self.reset_browser();
        } else if let Some(task) = read {
            self.start(task);
        }
        Ok(())
    }

    pub(super) fn saved(
        &mut self,
        ui: &mut Ui,
        global: &str,
        store: &mut Store,
    ) -> Result<(), String> {
        let space = self.atlas.active();
        if space.rows.is_empty() {
            if let Some(source) = welcome(ui) {
                self.open_add(source);
            }
            return Ok(());
        }
        let previous = self.filter.clone();
        let list_available = ui.available_width() >= 470.;
        ui.horizontal_wrapped(|ui| {
            title(ui, "我的收藏");
            if list_available {
                ui.selectable_value(&mut self.cards, false, "列表");
                ui.selectable_value(&mut self.cards, true, "卡片");
            }
        });
        card(ui, |ui| {
            let input = ui
                .push_id(("interest-filter", &self.atlas.current), |ui| {
                    let width = ui.available_width();
                    crate::desktop_ui::search(
                        ui,
                        &mut self.filter.query,
                        "搜索标题、作者、仓库、语言、专题或备注",
                        width,
                    )
                })
                .inner;
            if ui.is_enabled()
                && ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F))
            {
                input.request_focus();
                input.scroll_to_me(Some(egui::Align::Min));
            }
            ui.horizontal_wrapped(|ui| {
                ui.selectable_value(&mut self.filter.origin, None, "全部");
                for source in [Origin::Github, Origin::Bili, Origin::Red] {
                    ui.selectable_value(&mut self.filter.origin, Some(source), source.label());
                }
                ui.toggle_value(&mut self.advanced, "筛选与排序");
                if self.filter != Filter::default() && ui.button("清除筛选").clicked() {
                    self.filter = Filter::default();
                }
            });
            if self.advanced {
                filters(ui, &mut self.filter, space, &self.history);
            } else if !self.history.profiles.is_empty() {
                ui.horizontal_wrapped(|ui| {
                    for p in self.history.profiles.iter().take(6) {
                        let mut selected = self.filter.topic == p.name;
                        if ui.toggle_value(&mut selected, limit(&p.name, 12)).changed() {
                            self.filter.topic = if selected {
                                p.name.clone()
                            } else {
                                String::new()
                            };
                            self.filter.visible_dates = false;
                        }
                    }
                });
            }
        });
        if self.filter != previous {
            self.page = 0;
        }
        let rows = self.filter.apply(space, &self.history, global);
        ui.horizontal_wrapped(|ui| {
            chip(ui, space_label(&self.atlas.current));
            if rows.len() == space.rows.len() {
                ui.label(format!("{} 条收藏", rows.len()));
            } else if !rows.is_empty() {
                ui.label(format!("{} / {} 条", rows.len(), space.rows.len()));
            }
            if !self.filter.topic.is_empty() {
                chip(ui, &self.filter.topic);
            }
            if let Some(year) = self.filter.year {
                chip(
                    ui,
                    &if year == 0 {
                        "日期未知".into()
                    } else {
                        format!("{year} 年")
                    },
                );
            }
            if let Some(month) = self.filter.month {
                chip(ui, &format!("{month} 月"));
            }
        });
        if rows.is_empty() {
            ui.label("没有匹配的收藏，请调整筛选或搜索。");
        }
        let range = page_range(ui, &mut self.page, rows.len(), 24);
        let mut toggle = None;
        let date = |i: &Item| {
            if self.filter.imported {
                format!("导入 {}", day(i.stamp(true)))
            } else {
                day(i.saved)
            }
        };
        let subscription = |ui: &mut Ui, item: &Item| {
            if item.origin == Origin::Github
                && (item.watch || !item.missing && import::repo_valid(&item.title))
                && ui
                    .selectable_label(item.watch, if item.watch { "已订阅" } else { "订阅" })
                    .on_hover_text("在 GitHub 动态中跟踪该仓库的开放 PR 和正式版本，仅影响本机。")
                    .clicked()
            {
                toggle = Some(item.key.clone());
            }
        };
        let picked = if list_available && !self.cards {
            saved_list(ui, &rows[range], date, subscription)
        } else {
            tiles_with(ui, &rows[range], date, subscription)
        };
        if let Some(key) = toggle {
            self.toggle_subscription(store, &key)?;
        } else if let Some(item) = picked {
            self.edit(item);
        }
        Ok(())
    }

    pub(super) fn discover(&mut self, ui: &mut Ui) -> Result<(), String> {
        card(ui, |ui| {
            title(ui, "探索 GitHub 公开项目");
            let width = (ui.available_width() - 322.).clamp(200., 620.);
            ui.horizontal_wrapped(|ui| {
                ui.push_id(("interest-discover", &self.atlas.current), |ui| {
                    crate::desktop_ui::search_limited(
                        ui,
                        &mut self.query,
                        "项目关键词",
                        width,
                        100,
                    );
                });
                ui.selectable_value(&mut self.recent, false, "星标最多");
                ui.selectable_value(&mut self.recent, true, "最近推送");
                if action(ui, "搜索 GitHub", !self.query.trim().is_empty()) {
                    self.start(Task::Discover(self.query.clone(), self.recent));
                }
            });
            ui.horizontal_wrapped(|ui| {
                for (name, term) in [
                    ("家庭影音", "media server"),
                    ("自托管", "self-hosted"),
                    ("阅读", "epub reader"),
                    ("音乐", "music player"),
                    ("效率", "productivity"),
                ] {
                    if ui.selectable_label(self.query == term, name).clicked() {
                        self.query = term.to_string();
                    }
                }
            });
            ui.small("仅在点击搜索时发送关键词。保存到本机不会改变 GitHub 上的 Star。");
        });
        if let Some((rows, label)) = &self.found {
            if rows.is_empty() {
                ui.label("没有匹配的项目，请更换关键词。");
                return Ok(());
            }
            ui.label(format!("{label}  ·  {} 项", rows.len()));
            let saved = &self.atlas.active().rows;
            let index = Index::of(saved);
            let rows = rows.iter().collect::<Vec<_>>();
            if let Some(item) = tiles(ui, &rows, |item| {
                if index.find(saved, item).is_some() {
                    "已收藏".into()
                } else {
                    String::new()
                }
            }) {
                self.edit(item);
            }
        }
        Ok(())
    }

    pub(super) fn detail(&mut self, ui: &mut Ui, store: &mut Store) -> Result<(), String> {
        let d = self.detail.as_mut().ok_or("请重新打开条目")?;
        let row = &mut d.item;
        let mut save = false;
        let mut remove = false;
        card(ui, |ui| {
            title(ui, row.name());
            ui.horizontal_wrapped(|ui| {
                chip(ui, row.origin.label());
                if row.missing {
                    chip(ui, "失效或不可见");
                }
                if !row.by.is_empty() {
                    ui.label(&row.by);
                }
                if !row.language.is_empty() {
                    ui.label(&row.language);
                }
                if let Some(n) = row.stars {
                    ui.label(format!("{n} Stars"));
                }
                if !row.license.is_empty() {
                    ui.label(&row.license);
                }
                if !self.preview_mode
                    && !row.missing
                    && import::link(&row.url, 0).is_some_and(|x| x.url == row.url)
                {
                    ui.hyperlink_to("打开原文", &row.url);
                }
            });
            if !row.caption.is_empty() {
                ui.label(&row.caption);
            }
            if d.prior.is_some() {
                ui.small(format!(
                    "收藏 {}  ·  导入 {}",
                    day(row.saved),
                    day(from_ms(row.imported))
                ));
            }
            if let Some(published) = row.published {
                ui.small(format!("发布于 {published}"));
            }
            if let Some(updated) = row.updated {
                ui.small(format!("更新于 {updated}"));
            }
            ui.horizontal_wrapped(|ui| {
                for tag in row.folders.iter().chain(&row.words) {
                    chip(ui, tag);
                }
            });
            if row.origin == Origin::Github {
                ui.checkbox(&mut row.watch, "订阅开放 PR 和正式版本")
                    .on_hover_text(
                    "在收藏页查看 GitHub 动态，最多跟踪 12 个项目。不会改变 GitHub 上的关注状态。",
                );
            } else {
                ui.add(
                    TextEdit::singleline(&mut row.custom)
                        .id_salt(("interest-custom", &self.atlas.current, &row.key))
                        .char_limit(180)
                        .hint_text("本机标题")
                        .desired_width(f32::INFINITY),
                );
            }
            ui.add(
                TextEdit::singleline(&mut d.topics)
                    .id_salt(("interest-topics", &self.atlas.current, &row.key))
                    .hint_text("专题，用逗号隔开")
                    .desired_width(f32::INFINITY),
            );
            ui.add(
                TextEdit::multiline(&mut row.note)
                    .id_salt(("interest-note", &self.atlas.current, &row.key))
                    .desired_rows(4)
                    .hint_text("本机备注")
                    .desired_width(f32::INFINITY),
            );
            if d.remove {
                ui.label("确认移除这条收藏及本机备注？已授权的同步空间也会收到删除。原平台不变。");
                ui.horizontal_wrapped(|ui| {
                    remove = ui.button("确认移除").clicked();
                    if ui.button("取消").clicked() {
                        d.remove = false;
                    }
                });
            } else {
                ui.horizontal_wrapped(|ui| {
                    save = action(
                        ui,
                        if d.prior.is_some() {
                            "保存更改"
                        } else {
                            "收藏到本机"
                        },
                        true,
                    );
                    if d.prior.is_some() && ui.button("移除收藏").clicked() {
                        d.remove = true;
                    }
                });
            }
        });
        if save || remove {
            self.save_item(store, remove)?;
        }
        Ok(())
    }

    pub(super) fn news(&mut self, ui: &mut Ui, store: &mut Store) -> Result<(), String> {
        let space = self.atlas.active();
        let mut rows = space.rows.values().filter(|i| i.watch).collect::<Vec<_>>();
        if rows.is_empty() {
            card(ui, |ui| {
                title(ui, "追踪正式版本");
                ui.label("在收藏页管理订阅，或在 GitHub 仓库详情里开启订阅，最多 12 个项目。");
                ui.horizontal_wrapped(|ui| {
                    if action(ui, "去发现", true) {
                        self.shelf = Shelf::Discover;
                    }
                    if space.rows.values().any(|i| i.origin == Origin::Github)
                        && ui.button("从收藏中挑选").clicked()
                    {
                        self.filter = Filter {
                            origin: Some(Origin::Github),
                            ..Default::default()
                        };
                        self.shelf = Shelf::Saved;
                        self.page = 0;
                    }
                });
            });
            return Ok(());
        }
        rows.sort_by_key(|item| {
            std::cmp::Reverse((item.fresh(), item.release.as_ref().and_then(|e| e.day)))
        });
        let count = rows.iter().filter(|i| i.fresh()).count();
        let check = rows
            .iter()
            .filter(|row| !row.missing)
            .map(|row| (*row).clone())
            .collect::<Vec<_>>();
        let mut read = false;
        let mut refresh = false;
        card(ui, |ui| {
            if count == 0 {
                title(ui, format!("已跟踪 {} 个项目", rows.len()));
            } else {
                title(ui, format!("{count} 个新版本  ·  跟踪 {} / 12", rows.len()));
            }
            if let Some(stamp) = space.checked {
                ui.label(format!("{}  ·  {}", day(from_ms(stamp)), space.update_info));
            }
            ui.small("仅手动查询选中项目的最新正式版，首次检查建立基线。");
            ui.horizontal_wrapped(|ui| {
                refresh = action(ui, "检查动态", !check.is_empty());
                if count > 0 {
                    read = ui.button("全部已读").clicked();
                }
            });
        });
        let picked = tiles(ui, &rows, |item| match &item.release {
            Some(rel) => format!(
                "{}  {}  ·  {}",
                rel.tag,
                limit(&rel.label, 40),
                day(rel.day)
            ),
            None => "尚无版本记录".to_string(),
        });
        if refresh {
            self.start(Task::Releases(check));
        } else if read {
            let mut next = self.atlas.clone();
            for row in next.edit().rows.values_mut() {
                if let Some(rel) = row.release.as_mut() {
                    rel.unseen = false;
                }
            }
            self.commit(store, next, true)?;
        } else if let Some(item) = picked {
            self.edit(item);
        }
        Ok(())
    }

    pub(super) fn time(&mut self, ui: &mut Ui, store: &mut Store) -> Result<(), String> {
        let mut browse = None;
        let today = Local::now().date_naive();
        let space = self.atlas.active();
        let h = &self.history;
        let mut analyze = !space.analysis_off;
        let mut restore = false;
        let mut hide = None;
        navy(ui, |ui| {
            if h.dated == 0 {
                title(ui, "按收藏日期回顾");
                if space.rows.is_empty() {
                    ui.label("添加带日期的收藏后，这里会按月展示收藏记录。");
                } else {
                    ui.label("这些收藏缺少有效日期，可在收藏页按导入日期筛选。");
                }
                return;
            }
            let years = h
                .months
                .keys()
                .map(|(year, _)| *year)
                .collect::<BTreeSet<_>>();
            ui.horizontal_wrapped(|ui| {
                title(ui, "按收藏日期回顾");
                if ui
                    .selectable_value(&mut self.year, None, "近十二个月")
                    .clicked()
                {
                    self.month = None;
                }
                for year in years.into_iter().rev() {
                    if ui
                        .selectable_value(&mut self.year, Some(year), year.to_string())
                        .clicked()
                    {
                        self.month = None;
                    }
                }
            });
            let end = self
                .year
                .map_or(today.year() * 12 + today.month0() as i32, |y| y * 12 + 11);
            let months = (end - 11..=end)
                .map(|offset| {
                    let m = (offset / 12, (offset % 12 + 1) as u32);
                    (m, h.months.get(&m).copied().unwrap_or_default())
                })
                .collect::<Vec<_>>();
            chart(ui, &months, &mut self.month);
            ui.horizontal_wrapped(|ui| {
                if let Some((year, month)) = self.month {
                    let n = h.months.get(&(year, month)).copied().unwrap_or_default();
                    chip(ui, &format!("{year} 年 {month} 月  ·  {n} 条"));
                    if n > 0 && ui.button("查看本月").clicked() {
                        browse = Some(Filter {
                            year: Some(year),
                            month: Some(month),
                            visible_dates: true,
                            ..Default::default()
                        });
                    }
                }
                if h.missing > 0 {
                    ui.small(format!(
                        "历史可用 {} 条  ·  日期未知或异常 {} 条",
                        h.dated, h.missing
                    ));
                } else {
                    ui.small(format!("共 {} 条收藏记录", h.dated));
                }
            });
            if h.limited {
                ui.label("来源有缺口，仅显示已见记录，暂停判断回归或升温。");
            }
        });
        ui.horizontal_wrapped(|ui| {
            title(ui, "兴趣变化");
            ui.checkbox(&mut analyze, "本机分析");
            if !space.hidden.is_empty() {
                restore = ui
                    .button(format!("恢复隐藏主题（{}）", space.hidden.len()))
                    .clicked();
            }
        });
        if !analyze {
            ui.label("本机分析已关闭，收藏与日期仍可检索。");
        } else if h.profiles.is_empty() {
            if h.dated > 0 {
                ui.label("加入带日期和标题的收藏，即可在这里查看主题变化。");
            }
        } else {
            let range = page_range(ui, &mut self.profile_page, h.profiles.len(), 12);
            let columns = if ui.available_width() >= 760. { 2 } else { 1 };
            for chunk in h.profiles[range].chunks(columns) {
                ui.columns(columns, |uis| {
                    for (col, p) in uis.iter_mut().zip(chunk) {
                        card(col, |ui| {
                            ui.horizontal_wrapped(|ui| {
                                title(ui, &p.name);
                                chip(ui, p.label);
                            });
                            ui.label(format!("{} 个收藏日  ·  涉及 {} 年", p.days, p.years));
                            ui.small(format!(
                                "30 天 {} 条  ·  90 天 {} 条  ·  一年 {} 条",
                                p.counts[0], p.counts[1], p.counts[2]
                            ));
                            ui.add(
                                egui::ProgressBar::new(p.confidence as f32 / 100.)
                                    .fill(accent(ui))
                                    .text(format!("置信度 {} / 100", p.confidence)),
                            );
                            ui.horizontal_wrapped(|ui| {
                                if ui.link("查看依据").clicked() {
                                    browse = Some(Filter {
                                        topic: p.name.clone(),
                                        visible_dates: true,
                                        ..Default::default()
                                    });
                                }
                                if ui.button("隐藏").clicked() {
                                    hide = Some(p.name.clone());
                                }
                            });
                        });
                    }
                });
            }
        }
        let mut detail = None;
        if !h.memories.is_empty() {
            title(
                ui,
                if h.anniversary {
                    "那年今日"
                } else {
                    "旧日回顾"
                },
            );
            let rows = h
                .memories
                .iter()
                .filter_map(|k| space.rows.get(k))
                .collect::<Vec<_>>();
            detail = tiles(ui, &rows, |i| day(i.saved));
        }
        if analyze == space.analysis_off || restore || hide.is_some() {
            let mut next = self.atlas.clone();
            let edit = next.edit();
            edit.analysis_off = !analyze;
            if restore {
                edit.hidden.clear();
            }
            if let Some(topic) = hide {
                edit.hidden.insert(topic);
            }
            self.commit(store, next, true)?;
        } else if let Some(filter) = browse {
            self.filter = filter;
            self.shelf = Shelf::Saved;
            self.page = 0;
        } else if let Some(item) = detail {
            self.edit(item);
        }
        Ok(())
    }
}

fn filters(ui: &mut Ui, f: &mut Filter, space: &Space, h: &History) {
    let mut years = BTreeSet::new();
    let mut topics = BTreeSet::new();
    for item in space.rows.values() {
        if let Some(day) = item.stamp(f.imported) {
            years.insert(day.year());
        }
        topics.extend(item.topics.iter().chain(&item.folders).map(String::as_str));
    }
    topics.extend(h.themes.values().map(String::as_str));
    ui.horizontal_wrapped(|ui| {
        if ui.checkbox(&mut f.imported, "按导入日期").changed() {
            f.year = None;
            f.month = None;
            f.visible_dates = false;
        }
        ui.checkbox(&mut f.oldest, "从早到晚");
        ui.checkbox(&mut f.missing, "只看失效或不可见");
        if f.visible_dates {
            ui.checkbox(&mut f.visible_dates, "仅回顾范围");
        }
    });
    let layout = if ui.available_width() < 480. {
        egui::Layout::top_down(egui::Align::Min)
    } else {
        egui::Layout::left_to_right(egui::Align::Center).with_main_wrap(true)
    };
    ui.with_layout(layout, |ui| {
        ComboBox::from_id_salt("interest-year")
            .width(84.)
            .selected_text(match f.year {
                None => "全部年份".into(),
                Some(0) => "日期未知".into(),
                Some(y) => format!("{y} 年"),
            })
            .show_ui(ui, |ui| {
                ui.selectable_value(&mut f.year, None, "全部年份");
                if !f.imported
                    && ui
                        .selectable_value(&mut f.year, Some(0), "日期未知")
                        .clicked()
                {
                    f.month = None;
                    f.visible_dates = false;
                }
                for y in years.into_iter().rev() {
                    ui.selectable_value(&mut f.year, Some(y), format!("{y} 年"));
                }
            });
        ComboBox::from_id_salt("interest-month")
            .width(84.)
            .selected_text(
                f.month
                    .map_or("全部月份".to_string(), |m| format!("{m} 月")),
            )
            .show_ui(ui, |ui| {
                ui.selectable_value(&mut f.month, None, "全部月份");
                for m in 1..=12 {
                    if ui
                        .selectable_value(&mut f.month, Some(m), format!("{m} 月"))
                        .clicked()
                        && f.year == Some(0)
                    {
                        f.year = None;
                    }
                }
            });
        ComboBox::from_id_salt("interest-topic")
            .width(148.)
            .truncate()
            .selected_text(if f.topic.is_empty() {
                "全部主题".into()
            } else {
                limit(&f.topic, 10)
            })
            .show_ui(ui, |ui| {
                ui.selectable_value(&mut f.topic, String::new(), "全部主题");
                for topic in topics {
                    if ui
                        .selectable_value(&mut f.topic, topic.to_string(), topic)
                        .clicked()
                    {
                        f.visible_dates = false;
                    }
                }
            });
    });
}

fn chart(ui: &mut Ui, months: &[((i32, u32), usize)], picked: &mut Option<(i32, u32)>) {
    if picked.is_none() {
        *picked = months
            .iter()
            .rev()
            .find(|(_, n)| *n > 0)
            .or_else(|| months.last())
            .map(|(key, _)| *key);
    }
    let peak = months.iter().map(|(_, n)| *n).max().unwrap_or(1).max(1) as f32;
    let (rect, _) =
        ui.allocate_exact_size(egui::vec2(ui.available_width(), 130.), egui::Sense::hover());
    let width = rect.width() / 12.;
    let base = rect.bottom() - 22.;
    for (i, &(key, n)) in months.iter().enumerate() {
        let center = rect.left() + (i as f32 + 0.5) * width;
        let hit = egui::Rect::from_center_size(
            egui::pos2(center, rect.center().y),
            egui::vec2(width, rect.height()),
        );
        let response = ui
            .interact(hit, ui.id().with(("month", key)), egui::Sense::click())
            .on_hover_text(format!("{} 年 {} 月  ·  {n} 条", key.0, key.1));
        if response.clicked() {
            *picked = Some(key);
        }
        let selected = *picked == Some(key);
        let color = if selected {
            PEACH
        } else if n == 0 {
            Color32::from_rgb(93, 115, 138)
        } else {
            MINT
        };
        let top = base - 4. - 80. * n as f32 / peak;
        let radius = (width * 0.32).min(26.);
        ui.painter().rect_filled(
            egui::Rect::from_min_max(
                egui::pos2(center - radius, top),
                egui::pos2(center + radius, base),
            ),
            4.,
            color,
        );
        if width > 24. || i % 3 == 0 {
            ui.painter().text(
                egui::pos2(center, base + 4.),
                egui::Align2::CENTER_TOP,
                key.1.to_string(),
                egui::FontId::proportional(13.),
                ui.visuals().text_color(),
            );
        }
        if n > 0 && (width > 42. || selected) {
            ui.painter().text(
                egui::pos2(center, top - 4.),
                egui::Align2::CENTER_BOTTOM,
                n.to_string(),
                egui::FontId::proportional(13.),
                ui.visuals().text_color(),
            );
        }
    }
}

const NAVY: Color32 = Color32::from_rgb(24, 40, 60);
const MINT: Color32 = Color32::from_rgb(133, 222, 198);
const PEACH: Color32 = Color32::from_rgb(255, 192, 153);

fn navy(ui: &mut Ui, body: impl FnOnce(&mut Ui)) {
    Frame::new()
        .fill(NAVY)
        .inner_margin(20)
        .corner_radius(18)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let visuals = ui.visuals_mut();
            visuals.dark_mode = true;
            visuals.override_text_color = Some(Color32::from_rgb(228, 238, 251));
            visuals.widgets.inactive.weak_bg_fill = Color32::from_rgb(49, 67, 86);
            visuals.widgets.hovered.weak_bg_fill = Color32::from_rgb(64, 85, 103);
            visuals.widgets.active.weak_bg_fill = Color32::from_rgb(37, 83, 80);
            visuals.selection.bg_fill = Color32::from_rgb(31, 95, 88);
            visuals.widgets.noninteractive.fg_stroke.color = Color32::from_rgb(216, 230, 247);
            body(ui);
        });
}

fn source_icon(ui: &mut Ui, origin: Origin, size: f32) {
    use egui::{vec2, Rect, Shape, Stroke};
    let (r, _) = ui.allocate_exact_size(vec2(size, size), egui::Sense::hover());
    let (bg, ink) = match origin {
        Origin::Github => (
            Color32::from_rgb(230, 236, 251),
            Color32::from_rgb(61, 88, 166),
        ),
        Origin::Bili => (
            Color32::from_rgb(216, 243, 236),
            Color32::from_rgb(16, 121, 105),
        ),
        Origin::Red => (
            Color32::from_rgb(253, 232, 220),
            Color32::from_rgb(169, 76, 38),
        ),
    };
    let draw = ui.painter_at(r);
    let p = |x: f32, y: f32| r.center() + vec2(x, y) * (size / 40.);
    let stroke = Stroke::new(2_f32, ink);
    draw.rect_filled(r, 10., bg);
    match origin {
        Origin::Github => {
            for x in [-5., 5.] {
                for y in [-5., 5.] {
                    draw.rect_stroke(
                        Rect::from_min_max(p(x - 3.8, y - 3.8), p(x + 3.8, y + 3.8)),
                        2.,
                        stroke,
                        egui::StrokeKind::Inside,
                    );
                }
            }
        }
        Origin::Bili => {
            draw.add(Shape::convex_polygon(
                vec![p(-6., -8.), p(8., 0.), p(-6., 8.)],
                ink,
                Stroke::NONE,
            ));
        }
        Origin::Red => {
            draw.rect_stroke(
                Rect::from_min_max(p(-8., -9.), p(8., 9.)),
                2.,
                stroke,
                egui::StrokeKind::Inside,
            );
            for y in [-4., 0., 4.] {
                draw.line_segment([p(-4., y), p(if y < 4. { 4. } else { 1. }, y)], stroke);
            }
        }
    }
}

fn welcome(ui: &mut Ui) -> Option<Source> {
    let mut selected = None;
    navy(ui, |ui| {
        let width = ui.available_width();
        let art = width >= 400.;
        let corner = ui.next_widget_position();
        if art {
            let center = corner + egui::vec2(width - 68., 58.);
            for (degrees, color) in [
                (-21f32, Color32::from_rgb(165, 183, 254)),
                (-7., PEACH),
                (12., MINT),
            ] {
                let rotate = egui::emath::Rot2::from_angle(degrees.to_radians());
                let p = |x: f32, y: f32| center + rotate * egui::vec2(x, y);
                let draw = ui.painter();
                let corners =
                    egui::Rect::from_min_max(egui::pos2(-34., -44.), egui::pos2(34., 44.));
                let points = [
                    corners.left_top(),
                    corners.right_top(),
                    corners.right_bottom(),
                    corners.left_bottom(),
                ];
                draw.add(egui::Shape::convex_polygon(
                    points.map(|v| p(v.x, v.y)).to_vec(),
                    color,
                    egui::Stroke::new(7_f32, color),
                ));
                if degrees > 0. {
                    draw.circle_filled(p(15., -25.), 5., NAVY);
                    let green = Color32::from_rgb(16, 121, 105);
                    for points in [
                        [(-28., 0.), (-11., -20.), (8., 0.)],
                        [(-10., 0.), (9., -13.), (27., 0.)],
                    ] {
                        draw.add(egui::Shape::convex_polygon(
                            points.map(|(x, y)| p(x, y)).to_vec(),
                            green,
                            egui::Stroke::NONE,
                        ));
                    }
                    for y in [13., 24.] {
                        draw.line_segment(
                            [p(-25., y), p(if y > 20. { 0. } else { 20. }, y)],
                            egui::Stroke::new(3_f32, NAVY),
                        );
                    }
                }
            }
        }
        ui.scope(|ui| {
            ui.set_min_height(116.);
            if art {
                ui.set_max_width(width - 148.);
            }
            ui.label(
                RichText::new("收藏项目、视频和笔记")
                    .size(23.)
                    .strong()
                    .color(Color32::WHITE),
            );
            ui.label("粘贴小红书、B 站或 GitHub 链接，预览后再保存。");
            ui.add_space(5.);
            if ui
                .add(
                    Button::new(RichText::new("粘贴链接或导入清单").strong().color(NAVY))
                        .fill(MINT)
                        .corner_radius(12),
                )
                .clicked()
            {
                selected = Some(Source::Local);
            }
        });
    });
    ui.add_space(6.);
    title(ui, "导入公开收藏");
    let items = [
        (
            Source::Github,
            Origin::Github,
            "GitHub Stars",
            "按加星时间读取公开项目",
        ),
        (
            Source::Bili,
            Origin::Bili,
            "B 站收藏",
            "读取公开收藏夹内的视频",
        ),
    ];
    let columns = if ui.available_width() >= 490. { 2 } else { 1 };
    for group in items.chunks(columns) {
        ui.columns(columns, |uis| {
            for (column, &(source, origin, name, caption)) in uis.iter_mut().zip(group) {
                let response = Frame::new()
                    .fill(column.visuals().window_fill())
                    .inner_margin(16)
                    .corner_radius(16)
                    .show(column, |ui| {
                        ui.set_min_width(ui.available_width());
                        ui.horizontal_wrapped(|ui| {
                            source_icon(ui, origin, 42.);
                            title(ui, name);
                        });
                        ui.small(caption);
                    })
                    .response
                    .interact(egui::Sense::click())
                    .on_hover_cursor(egui::CursorIcon::PointingHand);
                if response.hovered() || response.has_focus() {
                    column.painter().rect_stroke(
                        response.rect,
                        16.,
                        egui::Stroke::new(1.5_f32, accent(column)),
                        egui::StrokeKind::Inside,
                    );
                }
                if response.clicked() {
                    selected = Some(source);
                }
            }
        });
    }
    selected
}
