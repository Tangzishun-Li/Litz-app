mod batch;
use super::*;
pub(super) use batch::Organizer;

impl Books {
    pub(super) fn direct_import(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let ctx = ui.ctx().clone();
        ui.add_space(7.);
        ui.collapsing("通过电子书直链导入", |ui| {
            ui.horizontal_wrapped(|ui| {
                runtime::confidential(
                    ui,
                    egui::TextEdit::singleline(&mut self.direct)
                        .desired_width(300.)
                        .hint_text("可直接下载的 HTTPS 电子书网址")
                        .char_limit(2048),
                );
                if ui.button("下载并入架").clicked() {
                    if let Some(url) = address(self.direct.trim(), None) {
                        if cx.store.is_preview() {
                            self.message = "预览中不访问电子书地址".into();
                            return;
                        }
                        let Some(dir) = self.cache.clone() else {
                            return;
                        };
                        self.direct.clear();
                        self.start(&ctx, "导入电子书", move |cancel| {
                            let (end, bytes) = get(&url, 32 << 20, &cancel)?;
                            let name = end
                                .path_segments()
                                .and_then(|mut p| p.next_back())
                                .ok_or("网址缺少文件名")?;
                            let book = prepare(&dir, name, &bytes, None, &cancel)?;
                            Ok(Event::Imports(vec![book], 0))
                        });
                    } else {
                        self.message = "请使用不含登录信息的公开 HTTPS 地址".into();
                    }
                }
            });
            ui.weak("仅下载有权使用的文件，限 32 MiB。网址应带有书籍扩展名。");
        });
    }

    fn import_sources(&mut self, ui: &mut Ui, preview: bool) {
        let ctx = ui.ctx().clone();
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.label("导入已获授权的书源");
            ui.weak("支持阅读格式的 HTTPS 和 CSS 规则。不执行脚本或登录请求。");
            if self.preview.is_empty() {
                runtime::confidential(
                    ui,
                    egui::TextEdit::multiline(&mut self.rule_input)
                        .desired_rows(2)
                        .desired_width(f32::INFINITY)
                        .hint_text("粘贴 JSON 或书源清单的 HTTPS 地址"),
                );
                ui.horizontal_wrapped(|ui| {
                    if action(ui, "预览清单").clicked() {
                        let input = std::mem::take(&mut self.rule_input);
                        self.start(&ctx, "解析清单", move |cancel| {
                            let text = if let Some(link) = address(input.trim(), None) {
                                if preview {
                                    return Err("预览中不访问书源清单".into());
                                }
                                let (_, bytes) = get(&link, 6 << 20, &cancel)?;
                                decode(&bytes)?
                            } else {
                                input
                            };
                            let (entries, skipped) = catalog::parse_sources(&text)?;
                            Ok(Event::Sources(entries, skipped))
                        });
                    }
                    if ui.button("选择 JSON 文件").clicked() {
                        if let Some(path) = rfd::FileDialog::new()
                            .add_filter("书源", &["json", "txt"])
                            .pick_file()
                        {
                            self.start(&ctx, "解析书源", move |cancel| {
                                cancel.check()?;
                                let text = decode(&read_binary(&path, 6 << 20)?)?;
                                let (entries, n) = catalog::parse_sources(&text)?;
                                Ok(Event::Sources(entries, n))
                            });
                        }
                    }
                });
            } else {
                ui.horizontal_wrapped(|ui| {
                    if ui.button("全选").clicked() {
                        self.selected = self.preview.iter().map(|s| s.base.clone()).collect();
                    }
                    if ui.button("清空选择").clicked() {
                        self.selected.clear();
                    }
                    ui.add(
                        egui::TextEdit::singleline(&mut self.rule_group)
                            .hint_text("追加分组")
                            .char_limit(60),
                    );
                    if action(ui, &format!("导入 {} 个", self.selected.len())).clicked()
                        && !self.selected.is_empty()
                    {
                        let selected = std::mem::take(&mut self.preview)
                            .into_iter()
                            .filter(|s| self.selected.contains(&s.base))
                            .collect();
                        catalog::merge(
                            &mut self.shelf.rules,
                            selected,
                            &self.shelf.groups,
                            &self.rule_group,
                        );
                        self.changes.dirty = true;
                        self.selected.clear();
                        self.show_import = false;
                        self.message = format!(
                            "已更新，现有 {} 个书源。已保留同址书源的评分与开关",
                            self.shelf.rules.len()
                        );
                        self.source_page = 0;
                    }
                });
                crate::scroll::vertical()
                    .id_salt("preview")
                    .max_height(210.)
                    .show_rows(ui, 24., self.preview.len(), |ui, rows| {
                        for i in rows {
                            let s = &self.preview[i];
                            let mut selected = self.selected.contains(&s.base);
                            if ui
                                .checkbox(
                                    &mut selected,
                                    format!("{}    {}    {}", s.name, s.group, s.base),
                                )
                                .changed()
                            {
                                if selected {
                                    self.selected.insert(s.base.clone());
                                } else {
                                    self.selected.remove(&s.base);
                                }
                            }
                        }
                    });
            }
        });
    }

    fn grouping(&mut self, ui: &mut Ui) {
        ui.collapsing("按名称或网址自动分组", |ui| {
            let mut remove = None;
            for (i, rule) in self.shelf.groups.iter().enumerate() {
                ui.horizontal_wrapped(|ui| {
                    ui.strong(&rule.name);
                    ui.monospace(&rule.expression);
                    if ui.small_button("移除规则").clicked() {
                        remove = Some(i);
                    }
                });
            }
            if let Some(i) = remove {
                self.shelf.groups.remove(i);
                self.changes.dirty = true;
            }
            ui.horizontal_wrapped(|ui| {
                ui.add(
                    egui::TextEdit::singleline(&mut self.new_rule.name)
                        .desired_width(125.)
                        .char_limit(60)
                        .hint_text("分组名"),
                );
                ui.add(
                    egui::TextEdit::singleline(&mut self.new_rule.expression)
                        .desired_width(195.)
                        .char_limit(160)
                        .hint_text("正则表达式"),
                );
                if ui.button("添加规则").clicked() {
                    match self.new_rule.compile() {
                        Err(error) => self.message = error,
                        Ok(_) if self.shelf.groups.len() >= 20 => {
                            self.message = "最多添加 20 条规则".into()
                        }
                        Ok(_) => {
                            self.shelf.groups.push(std::mem::take(&mut self.new_rule));
                            self.changes.dirty = true;
                        }
                    }
                }
                if ui.button("应用到已有书源").clicked() {
                    catalog::apply_groups(&mut self.shelf.rules, &self.shelf.groups, "");
                    self.changes.dirty = true;
                    self.message = "已更新分组".into();
                }
                ui.weak("导入时自动应用，移除规则后保留已有分组。");
            });
        });
    }
    pub(super) fn source_ui(&mut self, ui: &mut Ui, preview: bool) {
        ui.horizontal_wrapped(|ui| {
            let typed = ui
                .add(
                    egui::TextEdit::singleline(&mut self.source_query)
                        .desired_width(187.)
                        .margin(egui::Margin::symmetric(9, 7))
                        .hint_text("搜索书源或站点"),
                )
                .changed();
            if self
                .organizer
                .filters(ui, &self.shelf.rules, &mut self.source_group)
                || typed
            {
                self.source_page = 0;
            }
            if !self.show_import && !self.shelf.rules.is_empty() && self.organizer.switch(ui) {
                self.remove_source = None;
                self.source_page = 0;
            }
            if !self.organizer.open
                && action(
                    ui,
                    if self.show_import {
                        "关闭预览"
                    } else {
                        "导入书源"
                    },
                )
                .clicked()
            {
                self.show_import = !self.show_import;
                self.rule_input.clear();
                self.selected.clear();
                self.preview.clear();
            }
            ui.weak(format!(
                "{} 个已启用 / 共 {} 个",
                self.shelf.rules.iter().filter(|s| s.enabled).count(),
                self.shelf.rules.len()
            ));
        });
        crate::scroll::vertical()
            .id_salt("sources")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                if self.show_import {
                    self.import_sources(ui, preview);
                }
                if !self.organizer.open {
                    self.grouping(ui);
                }
                if self.shelf.rules.is_empty() {
                    return;
                }
                let filtered = self.organizer.filter(&self.shelf.rules, &self.source_query);
                if self.organizer.open {
                    if self.organizer.controls(
                        ui,
                        &mut self.shelf,
                        &filtered,
                        &mut self.changes,
                        &mut self.source_page,
                    ) {
                        return;
                    }
                } else if self.organizer.can_undo() && ui.small_button("撤销上次批量修改").clicked()
                {
                    self.message = self.organizer.undo(&mut self.shelf, &mut self.changes);
                }
                if filtered.is_empty() {
                    ui.weak("没有匹配的书源，可调整筛选或搜索词。");
                    return;
                }
                let pages = filtered.len().div_ceil(40).max(1);
                self.source_page = self.source_page.min(pages - 1);
                if pages > 1 {
                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(self.source_page > 0, egui::Button::new("上一页"))
                            .clicked()
                        {
                            self.source_page -= 1;
                        }
                        ui.label(format!("{} / {pages} 页", self.source_page + 1));
                        if ui
                            .add_enabled(self.source_page + 1 < pages, egui::Button::new("下一页"))
                            .clicked()
                        {
                            self.source_page += 1;
                        }
                    });
                }
                let mut remove = None;
                for (row, &i) in filtered
                    .iter()
                    .enumerate()
                    .skip(self.source_page * 40)
                    .take(40)
                {
                    if self.organizer.open {
                        self.organizer.row(ui, &self.shelf.rules, &filtered, row);
                        continue;
                    }
                    let s = &mut self.shelf.rules[i];
                    ui.push_id(i, |ui| {
                        ui.horizontal_wrapped(|ui| {
                            self.changes.dirty |= ui.checkbox(&mut s.enabled, "").changed();
                            ui.strong(&s.name).on_hover_text(&s.base);
                            self.changes.dirty |= ui
                                .add(
                                    egui::TextEdit::singleline(&mut s.group)
                                        .desired_width(135.)
                                        .hint_text("分组")
                                        .char_limit(500),
                                )
                                .changed();
                            for (value, label) in [(1, "赞"), (-1, "踩")] {
                                if ui.selectable_label(value == s.score, label).clicked() {
                                    s.score = if s.score == value { 0 } else { value };
                                    self.changes.dirty = true;
                                }
                            }
                            if self.remove_source.as_deref() == Some(&s.base) {
                                if ui.button("确定移除").clicked() {
                                    remove = Some(i);
                                }
                                if ui.button("取消").clicked() {
                                    self.remove_source = None;
                                }
                            } else if ui.small_button("移除").clicked() {
                                self.remove_source = Some(s.base.clone());
                            }
                        });
                        ui.separator();
                    });
                }
                if let Some(i) = remove {
                    let old = self.shelf.rules.remove(i);
                    self.shelf.library.unlink(&old.base);
                    self.changes.dirty = true;
                    self.remove_source = None;
                }
            });
    }
}
