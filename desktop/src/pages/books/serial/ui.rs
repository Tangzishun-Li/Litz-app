use super::*;
impl Books {
    pub(in crate::pages::books) fn update_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let preview = cx.store.is_preview();
        let mut check = None;
        let mut open = None;
        let mut select = None;
        let mut acknowledge = false;
        let active: BTreeSet<_> = self
            .shelf
            .books
            .iter()
            .filter(|b| b.web.is_some() && !b.archived)
            .map(|b| b.id.clone())
            .collect();
        let before = self.tracker.picked.len();
        self.tracker.picked.retain(|id| active.contains(id));
        if before != self.tracker.picked.len() {
            self.tracker.cache.reset_plan();
        }
        let tab_id = self.tracker.tab;
        let render = |ui: &mut Ui| {
            let d = &mut self.tracker;
            let books = &mut self.shelf.books;
            ui.horizontal_wrapped(|ui| {
                ui.selectable_value(&mut d.tab, 0, "连载查更");
                ui.selectable_value(&mut d.tab, 1, "离线缓存");
                ui.weak(format!(
                    "{} 本连载  ·  {} 本有新章  ·  {} 本待重试",
                    active.len(),
                    books
                        .iter()
                        .filter(|b| active.contains(&b.id) && b.track.added > 0)
                        .count(),
                    books
                        .iter()
                        .filter(|b| active.contains(&b.id) && !b.track.failure.is_empty())
                        .count()
                ));
                if d.cache.busy() && d.tab != 1 && ui.button("查看缓存任务").clicked() {
                    d.tab = 1;
                }
            });
            ui.add_space(6.);
            let labels: BTreeSet<_> = books
                .iter()
                .filter(|b| active.contains(&b.id))
                .flat_map(shelf_ui::groups)
                .map(str::to_owned)
                .collect();
            if !labels.contains(&d.group) {
                d.group.clear();
            }
            surface(ui).show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .add(
                            egui::TextEdit::singleline(&mut d.query)
                                .desired_width(188.)
                                .char_limit(120)
                                .hint_text("书名、作者或来源"),
                        )
                        .changed()
                    {
                        d.current_page = 0;
                    }
                    if ui.available_size_before_wrap().x < 132. {
                        ui.end_row();
                    }
                    egui::ComboBox::from_id_salt("serial-groups")
                        .width(128.)
                        .truncate()
                        .selected_text(if d.group.is_empty() {
                            "全部分组"
                        } else {
                            &d.group
                        })
                        .show_ui(ui, |ui| {
                            if ui
                                .selectable_value(&mut d.group, String::new(), "全部分组")
                                .changed()
                            {
                                d.current_page = 0;
                            }
                            for label in &labels {
                                if ui
                                    .selectable_value(&mut d.group, label.clone(), label)
                                    .changed()
                                {
                                    d.current_page = 0;
                                }
                            }
                        });
                    for (i, label) in ["全部", "有新章", "查更失败", "已暂停"].iter().enumerate()
                    {
                        if ui
                            .selectable_value(&mut d.filter, i as u8, *label)
                            .changed()
                        {
                            d.current_page = 0;
                        }
                    }
                });
                if d.tab == 0 {
                    ui.horizontal_wrapped(|ui| {
                        if ui
                            .checkbox(&mut self.shelf.serial.daily, "自动查更")
                            .changed()
                        {
                            self.changes.dirty = true;
                            d.next = 0;
                        }
                        if !d.group.is_empty() {
                            let mut muted = self.shelf.serial.muted.contains(&d.group);
                            if ui.checkbox(&mut muted, "本组不自动查更").changed() {
                                if muted {
                                    self.shelf.serial.muted.insert(d.group.clone());
                                } else {
                                    self.shelf.serial.muted.remove(&d.group);
                                }
                                self.changes.dirty = true;
                            }
                        }
                        ui.weak("开启后约每 8 小时检查。跳过读完、仅本机、归档和暂停的书。");
                    });
                }
            });
            ui.add_space(8.);
            let q = d.query.trim().to_lowercase();
            let mut rows: Vec<_> = books
                .iter()
                .enumerate()
                .filter(|(_, b)| {
                    active.contains(&b.id)
                        && (d.group.is_empty() || shelf_ui::groups(b).any(|g| g == d.group))
                        && (q.is_empty()
                            || [
                                b.title.as_str(),
                                b.author.as_str(),
                                shelf_ui::source(b, &self.shelf.rules),
                            ]
                            .iter()
                            .any(|s| s.to_lowercase().contains(&q)))
                        && match d.filter {
                            1 => b.track.added > 0,
                            2 => !b.track.failure.is_empty(),
                            3 => b.track.paused,
                            _ => true,
                        }
                })
                .map(|(idx, _)| idx)
                .collect();
            rows.sort_by_key(|&i| {
                std::cmp::Reverse((books[i].track.added > 0, books[i].track.updated))
            });
            let tab = d.tab;
            let ids: Vec<_> = rows.iter().map(|&i| books[i].id.clone()).collect();
            let list_running = d.checks.busy();
            if list_running {
                let stats = &d.checks;
                let done = stats.success + stats.errors + stats.skipped;
                ui.horizontal_wrapped(|ui| {
                    ui.spinner();
                    ui.label(format!(
                        "已查 {done} / {} 本  ·  新增 {} 章  ·  失败 {} 本",
                        stats.count, stats.added, stats.errors
                    ));
                });
                if ui.button("停止查更").clicked() {
                    d.checks = Checks::default();
                    d.next = now_ms().saturating_add(CHECK_EVERY);
                }
            }
            if tab == 0 {
                ui.horizontal_wrapped(|ui| {
                    let ready = !preview && !list_running && !ids.is_empty();
                    if ui
                        .add_enabled(
                            ready,
                            egui::Button::new(format!("检查当前范围  {} 本", ids.len())),
                        )
                        .clicked()
                    {
                        check = Some(ids.clone());
                    }
                    if ui
                        .add_enabled(
                            !preview && !list_running && !active.is_empty(),
                            egui::Button::new("检查全部连载"),
                        )
                        .clicked()
                    {
                        check = Some(active.iter().cloned().collect());
                    }
                    let retry: Vec<_> = rows
                        .iter()
                        .filter_map(|&i| {
                            (!books[i].track.failure.is_empty()).then_some(books[i].id.clone())
                        })
                        .collect();
                    if ui
                        .add_enabled(ready && !retry.is_empty(), egui::Button::new("重试失败项"))
                        .clicked()
                    {
                        check = Some(retry);
                    }
                    if ui.button("清除本页新章提示").clicked() {
                        acknowledge = true;
                    }
                });
            } else {
                ui.horizontal_wrapped(|ui| {
                    if ui.button("全选当前范围").clicked() {
                        d.picked.extend(ids.iter().cloned());
                        d.cache.reset_plan();
                    }
                    if ui.button("清空选择").clicked() {
                        d.picked.clear();
                        d.cache.reset_plan();
                    }
                    ui.weak("切换筛选条件会保留已选书。");
                });
                self.cache_controls(ui, preview);
            }
            ui.add_space(8.);
            if active.is_empty() {
                ui.label("还没有连载。可以先找书，选好版本后加入书架。");
                if ui.button("去找书").clicked() {
                    self.tab = Tab::Search;
                }
                return;
            }
            if rows.is_empty() {
                ui.weak("当前条件没有匹配的书。");
                return;
            }
            let d = &mut self.tracker;
            let pages = rows.len().div_ceil(32).max(1);
            d.current_page = d.current_page.min(pages - 1);
            if pages > 1 {
                ui.horizontal_wrapped(|ui| {
                    if d.current_page > 0 && ui.button("上一页").clicked() {
                        d.current_page -= 1;
                    }
                    ui.label(format!("{} / {pages}", d.current_page + 1));
                    if d.current_page + 1 < pages && ui.button("下一页").clicked() {
                        d.current_page += 1;
                    }
                });
            }
            for &idx in rows.iter().skip(d.current_page * 32).take(32) {
                let b = &mut self.shelf.books[idx];
                if acknowledge {
                    b.track.added = 0;
                    self.changes.dirty = true;
                }
                let summary = b.summary();
                let Some(web) = &b.web else {
                    continue;
                };
                let source = self.shelf.rules.iter().find(|s| s.base == web.base);
                let available = source.is_some_and(|s| s.enabled);
                ui.push_id(&b.id, |ui| {
                    surface(ui).show(ui, |ui| {
                        ui.set_min_width(ui.available_width());
                        ui.horizontal_wrapped(|ui| {
                            if tab == 1 {
                                let mut on = d.picked.contains(&b.id);
                                if ui
                                    .checkbox(
                                        &mut on,
                                        RichText::new(trim_title(&b.title, 36)).size(17.).strong(),
                                    )
                                    .changed()
                                {
                                    if on {
                                        d.picked.insert(b.id.clone());
                                    } else {
                                        d.picked.remove(&b.id);
                                    }
                                    d.cache.reset_plan();
                                }
                            } else {
                                ui.label(
                                    RichText::new(trim_title(&b.title, 38)).size(18.).strong(),
                                );
                            }
                            if b.track.added > 0 {
                                ui.colored_label(accent(ui), format!("新增 {} 章", b.track.added));
                            }
                            ui.weak(format!(
                                "{}  ·  {} 章  ·  {}",
                                source.map_or("书源已移除", |s| s.name.as_str()),
                                web.list.len(),
                                summary
                            ));
                            if !available {
                                ui.weak("仅可读已缓存章节");
                            }
                        });
                        if let Some((last, _)) = web.list.last() {
                            ui.label(format!("最新章  {}", trim_title(last, 68)));
                        }
                        if !b.track.failure.is_empty() {
                            ui.label(&b.track.failure);
                        }
                        ui.horizontal_wrapped(|ui| {
                            if ui.button("继续阅读").clicked() {
                                open = Some(b.id.clone());
                            }
                            if tab == 0 {
                                if ui
                                    .add_enabled(
                                        !preview && !list_running && available,
                                        egui::Button::new(if b.track.failure.is_empty() {
                                            "查更"
                                        } else {
                                            "重试查更"
                                        }),
                                    )
                                    .clicked()
                                {
                                    check = Some(vec![b.id.clone()]);
                                }
                                if ui.button("缓存…").clicked() {
                                    select = Some(b.id.clone());
                                }
                                self.changes.dirty |=
                                    ui.checkbox(&mut b.track.paused, "暂停自动查更").changed();
                                if b.track.added > 0 && ui.small_button("已知晓").clicked() {
                                    b.track.added = 0;
                                    self.changes.dirty = true;
                                }
                                if b.track.updated > 0 {
                                    ui.weak(format!(
                                        "上次查更成功  {}",
                                        runtime::time_label(b.track.updated)
                                    ));
                                }
                            }
                        });
                    });
                });
                ui.add_space(9.);
            }
        };
        crate::scroll::vertical()
            .id_salt(("serial-queue", tab_id))
            .auto_shrink([false, false])
            .show(ui, render);
        if let Some(ids) = check {
            self.check_serials(ids, false);
            ui.ctx().request_repaint();
        }
        if let Some(id) = select {
            self.select_serial(&id);
        }
        if let Some(id) = open {
            self.open(ui.ctx(), cx, &id);
        }
    }
    pub(in crate::pages::books) fn back_serial(&mut self) -> bool {
        if self.tracker.cache.back() {
            return true;
        }
        if self.tracker.tab != 0 {
            self.tracker.tab = 0;
            return true;
        }
        false
    }
}
