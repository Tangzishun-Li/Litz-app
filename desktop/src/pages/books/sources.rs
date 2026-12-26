use super::*;

fn in_group(source: &Source, group: &str) -> bool {
    group.is_empty() || source.group.split([',', '，']).any(|g| g.trim() == group)
}

fn groups(ui: &mut Ui, group: &mut String, source: &[Source]) -> bool {
    let labels: BTreeSet<_> = source
        .iter()
        .flat_map(|s| s.group.split([',', '，']))
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    let old = group.clone();
    if !group.is_empty() && !labels.contains(group.as_str()) {
        group.clear();
    }
    egui::ComboBox::from_id_salt("source-group")
        .selected_text(if group.is_empty() {
            "全部分组"
        } else {
            group.as_str()
        })
        .show_ui(ui, |ui| {
            ui.selectable_value(group, String::new(), "全部分组");
            for label in labels {
                ui.selectable_value(group, label.into(), label);
            }
        });
    old != *group
}

impl Books {
    pub(super) fn search_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let ctx = ui.ctx().clone();
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                let input = ui.add(
                    egui::TextEdit::singleline(&mut self.search_term)
                        .hint_text("书名或作者")
                        .desired_width(205.)
                        .char_limit(128),
                );
                groups(ui, &mut self.search_group, &self.shelf.rules);
                let mut chosen: Vec<_> = self
                    .shelf
                    .rules
                    .iter()
                    .filter(|s| s.enabled && in_group(s, &self.search_group))
                    .collect();
                chosen.sort_by_key(|s| std::cmp::Reverse(s.score));
                ui.checkbox(&mut self.all_sources, "多源搜索");
                chosen.truncate(if self.all_sources { 12 } else { 1 });
                if action(ui, "搜索").clicked()
                    || input.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter))
                {
                    let q = self.search_term.trim().to_owned();
                    if chosen.is_empty() {
                        self.message = "请先到书源页导入并启用一个书源".into();
                    } else if cx.store.is_preview() {
                        self.message = "预览中不访问在线书源".into();
                    } else if !q.is_empty() {
                        let sources: Vec<_> = chosen.iter().copied().cloned().collect();
                        self.results.clear();
                        self.start(&ctx, "查找书籍", move |cancel| {
                            let mut list = vec![];
                            let mut skipped = 0;
                            for s in sources {
                                cancel.check()?;
                                match s.search(&q, &cancel) {
                                    Ok(hits) => list.extend(hits),
                                    Err(_) => skipped += 1,
                                }
                            }
                            Ok(Event::Results(list, skipped))
                        });
                    }
                } else if !chosen.is_empty() {
                    ui.weak(format!(
                        "关键词将发送至 {}",
                        chosen
                            .iter()
                            .map(|s| s.name.as_str())
                            .collect::<Vec<_>>()
                            .join("、")
                    ));
                }
            });
            if self.shelf.rules.is_empty() {
                ui.horizontal_wrapped(|ui| {
                    ui.label("有书源文件或网址？");
                    if ui.link("管理书源").clicked() {
                        self.tab = Tab::Sources;
                    }
                });
            }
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
        });
        ui.add_space(12.);
        let mut open = None;
        crate::scroll::vertical()
            .id_salt("results")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                for hit in &self.results {
                    let Some(source) = self
                        .shelf
                        .rules
                        .iter()
                        .find(|s| s.base == hit.source && s.enabled)
                    else {
                        continue;
                    };
                    surface(ui).show(ui, |ui| {
                        ui.set_width(ui.available_width());
                        ui.horizontal_wrapped(|ui| {
                            ui.vertical(|ui| {
                                ui.label(RichText::new(&hit.title).strong().size(17.));
                                ui.weak(format!("{} · {}", hit.author, source.name));
                            });
                            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                if ui.button("加入书架并阅读").clicked() {
                                    open = Some((source.clone(), hit.clone()));
                                }
                            });
                        });
                    });
                    ui.add_space(6.);
                }
            });
        if let Some((source, hit)) = open {
            self.start(&ctx, "读取目录", move |cancel| {
                let serial = source.serial(&hit.detail, &cancel)?;
                let hash = digest(format!("serial:{}|{}", serial.base, serial.address).as_bytes());
                Ok(Event::Follow(Book {
                    id: hash[..32].into(),
                    kind: "连载".into(),
                    title: hit.title,
                    author: hit.author,
                    web: Some(serial),
                    added: now_ms(),
                    ..Default::default()
                }))
            });
        }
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
                        .desired_width(180.)
                        .hint_text("搜索书源"),
                )
                .changed();
            if groups(ui, &mut self.source_group, &self.shelf.rules) || typed {
                self.source_page = 0;
            }
            if action(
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
                self.grouping(ui);
                if self.shelf.rules.is_empty() {
                    return;
                }
                let q = self.source_query.trim().to_lowercase();
                let filtered: Vec<_> = self
                    .shelf
                    .rules
                    .iter()
                    .enumerate()
                    .filter(|(_, s)| {
                        in_group(s, &self.source_group)
                            && [&s.name, &s.group, &s.base]
                                .iter()
                                .any(|t| t.to_lowercase().contains(&q))
                    })
                    .map(|(i, _)| i)
                    .collect();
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
                for &i in filtered.iter().skip(self.source_page * 40).take(40) {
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
                    self.shelf.rules.remove(i);
                    self.changes.dirty = true;
                    self.remove_source = None;
                }
            });
    }
}
