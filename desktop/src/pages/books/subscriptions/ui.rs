use super::*;
impl Books {
    pub(in crate::pages::books) fn list_ui(&mut self, ui: &mut Ui, preview: bool) {
        if self.subs.preview.is_some() {
            self.preview_list(ui);
            return;
        }
        let mut fetch = None;
        let mut search = BTreeSet::new();
        let mut latest = false;
        let mut remove = None;
        let mut rename = None;
        let mut undo = false;
        let busy = self.subs.running.is_some();
        let body = |ui: &mut Ui| {
            ui.horizontal_wrapped(|ui| {
                ui.heading("书源订阅");
                ui.weak(format!(
                    "{} 份  ·  {} 个已装书源",
                    self.shelf.library.feeds.len(),
                    self.shelf.rules.len()
                ));
                if self.subs.editing.is_none() && action(ui, "添加订阅").clicked() {
                    self.subs.editing = Some(String::new());
                    self.subs.name.clear();
                    self.subs.url.clear();
                }
                if ui.button("文件或粘贴导入").clicked() {
                    self.tab = Tab::Sources;
                    self.show_import = true;
                }
            });
            ui.add_space(6.);
            if self.subs.editing.is_some() || self.shelf.library.feeds.is_empty() {
                let renaming = self.subs.editing.as_ref().is_some_and(|s| !s.is_empty());
                surface(ui).show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    ui.strong(if renaming {
                        "修改订阅名称"
                    } else {
                        "添加阅读书源清单"
                    });
                    ui.add_space(4.);
                    ui.add(
                        egui::TextEdit::singleline(&mut self.subs.name)
                            .hint_text("订阅名，可留空")
                            .desired_width(ui.available_width().min(450.))
                            .char_limit(80)
                            .margin(8.0_f32),
                    );
                    if !renaming {
                        ui.add_space(3.);
                        runtime::confidential(
                            ui,
                            egui::TextEdit::singleline(&mut self.subs.url)
                                .desired_width((ui.available_width() - 20.).clamp(170., 780.))
                                .margin(8.0_f32)
                                .hint_text("HTTPS 书源清单或 legado 导入链接")
                                .char_limit(4200),
                        );
                        ui.weak(
                            "仅限有权使用的公开清单。地址保存在这台电脑，更新前可检查新增和冲突。",
                        );
                    }
                    ui.horizontal_wrapped(|ui| {
                        let save = if renaming {
                            action(ui, "保存名称").clicked()
                        } else {
                            ui.button("仅保存").clicked()
                        };
                        let load = !renaming
                            && ui
                                .add_enabled(!preview && !busy, egui::Button::new("保存并预览"))
                                .clicked();
                        if save || load {
                            let res = if renaming {
                                let id = self.subs.editing.clone().unwrap();
                                match self.shelf.library.edit(&id) {
                                    Some(feed) if !self.subs.name.trim().is_empty() => {
                                        feed.name = self.subs.name.trim().into();
                                        Ok(id)
                                    }
                                    _ => Err("请填写订阅名".into()),
                                }
                            } else {
                                self.shelf.library.add(&self.subs.url, &self.subs.name)
                            };
                            match res {
                                Ok(id) => {
                                    self.changes.dirty = true;
                                    self.subs.editing = None;
                                    self.subs.name.clear();
                                    self.subs.url.clear();
                                    if load {
                                        fetch = Some(id);
                                    }
                                }
                                Err(e) => self.message = e,
                            }
                        }
                        if ui.button("取消").clicked() {
                            self.subs.editing = None;
                            self.subs.name.clear();
                            self.subs.url.clear();
                        }
                    });
                });
                ui.add_space(10.);
            }
            if busy {
                ui.horizontal_wrapped(|ui| {
                    ui.spinner();
                    ui.weak("正在读取清单");
                    if ui.button("取消读取").clicked() {
                        self.subs.running = None;
                    }
                });
            }
            if !self.shelf.library.feeds.is_empty() {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .add_enabled(
                            !self.subs.selected.is_empty(),
                            egui::Button::new(format!("合并搜书  {}", self.subs.selected.len())),
                        )
                        .clicked()
                    {
                        search = self.subs.selected.clone();
                    }
                    if !self.subs.selected.is_empty() && ui.button("取消选择").clicked() {
                        self.subs.selected.clear();
                    }
                    if !self.subs.latest.is_empty() && ui.button("只搜上次导入").clicked() {
                        latest = true;
                    }
                    if self.subs.undo.is_some() && ui.button("撤销最近一批").clicked() {
                        undo = true;
                    }
                });
                ui.weak("每天检查默认关闭。启用后只更新这份订阅负责且本机未修改的兼容书源。新增和冲突需自己核对。");
            }
            ui.add_space(8.);
            let enabled: BTreeSet<_> = self
                .shelf
                .rules
                .iter()
                .filter(|s| s.enabled)
                .map(|s| id_for(&s.base))
                .collect();
            for sub in &mut self.shelf.library.feeds {
                ui.push_id(&sub.id, |ui| {
                    surface(ui).show(ui, |ui| {
                        ui.set_min_width(ui.available_width());
                        ui.horizontal_wrapped(|ui| {
                            let mut on = self.subs.selected.contains(&sub.id);
                            if ui
                                .checkbox(
                                    &mut on,
                                    RichText::new(trim_title(&sub.name, 36)).strong().size(18.),
                                )
                                .changed()
                            {
                                if on {
                                    self.subs.selected.insert(sub.id.clone());
                                } else {
                                    self.subs.selected.remove(&sub.id);
                                }
                            }
                            let n = sub.linked.intersection(&enabled).count();
                            ui.colored_label(
                                accent(ui),
                                format!("{} / {} 可搜", n, sub.linked.len()),
                            );
                            if ui
                                .add_enabled(n > 0, egui::Button::new("搜这批书源"))
                                .clicked()
                            {
                                search.insert(sub.id.clone());
                            }
                            if ui
                                .add_enabled(!preview && !busy, egui::Button::new("检查与预览"))
                                .clicked()
                            {
                                fetch = Some(sub.id.clone());
                            }
                            if ui.checkbox(&mut sub.daily, "每天检查").changed() {
                                self.changes.dirty = true;
                            }
                            if ui.small_button("改名").clicked() {
                                rename = Some((sub.id.clone(), sub.name.clone()));
                            }
                            if ui.small_button("移除").clicked() {
                                self.subs.confirm = Some(sub.id.clone());
                            }
                        });
                        ui.horizontal_wrapped(|ui| {
                            if let Some(url) = parse_link(&sub.url) {
                                ui.weak(url.host_str().unwrap_or("订阅"));
                            }
                            if sub.checked > 0 {
                                let ago = now_ms().saturating_sub(sub.checked).max(0) / 60000;
                                ui.weak(if ago < 60 {
                                    format!("{ago} 分钟前确认")
                                } else {
                                    format!("{} 小时前确认", ago / 60)
                                });
                            }
                            if !sub.notice.is_empty() {
                                ui.weak(&sub.notice);
                            }
                        });
                        if self.subs.confirm.as_deref() == Some(&sub.id) {
                            ui.horizontal_wrapped(|ui| {
                                ui.label("移除订阅后保留已装书源和书籍。");
                                if ui.button("确认移除").clicked() {
                                    remove = Some(sub.id.clone());
                                }
                                if ui.button("保留").clicked() {
                                    self.subs.confirm = None;
                                }
                            });
                        }
                    });
                });
                ui.add_space(9.);
            }
        };
        crate::scroll::vertical()
            .id_salt("book-lists")
            .auto_shrink([false, false])
            .show(ui, body);
        if let Some((id, name)) = rename {
            self.subs.editing = Some(id);
            self.subs.name = name;
            self.subs.url.clear();
        }
        if let Some(id) = remove {
            if self.subs.running.as_ref().is_some_and(|j| j.id == id) {
                self.subs.running = None;
            }
            self.shelf.library.remove(&id);
            if self.subs.latest_feed == id {
                self.subs.latest.clear();
            }
            self.subs.selected.remove(&id);
            self.subs.confirm = None;
            self.changes.dirty = true;
        }
        if undo {
            self.undo_list();
        }
        if let Some(id) = fetch {
            self.request_list(ui.ctx(), &id, false, preview);
        }
        if !search.is_empty() {
            self.discover_lists(search);
        }
        if latest {
            self.discover_sources(self.subs.latest.clone());
        }
    }

    fn preview_list(&mut self, ui: &mut Ui) {
        let Some(review) = self.subs.preview.as_mut() else {
            return;
        };
        let mut apply = false;
        let mut exit = false;
        let mut search = false;
        let source = &self.shelf.library;
        let Some(feed) = source.subscription(&review.id) else {
            self.subs.preview = None;
            return;
        };
        let mut status = Vec::new();
        let mut remaining = feed.linked.clone();
        let index: BTreeMap<_, _> = self
            .shelf
            .rules
            .iter()
            .map(|s| (s.base.as_str(), s))
            .collect();
        for entry in &review.batch.entries {
            let key = id_for(&entry.base);
            remaining.remove(&key);
            status.push(source.state(&review.id, index.get(entry.base.as_str()).copied(), &key));
        }
        let id = review.id.clone();
        let body = |ui: &mut Ui| {
            ui.horizontal_wrapped(|ui| {
                if ui.button("返回订阅").clicked() {
                    exit = true;
                }
                ui.heading(trim_title(&feed.name, 36));
                ui.weak(format!(
                    "{} 个兼容，跳过 {} 个重复或不兼容源",
                    status.len(),
                    review.batch.skipped
                ));
            });
            ui.add_space(7.);
            surface(ui).show(ui,|ui|{
                ui.set_min_width(ui.available_width());
                ui.horizontal_wrapped(|ui|{
                    ui.colored_label(accent(ui),format!("已选 {} 个",review.selected.len()));
                    if ui.add_enabled(!review.selected.is_empty(),egui::Button::new("导入所选")).clicked(){apply=true;}
                    if ui.add_enabled(!review.selected.is_empty(),egui::Button::new("导入并搜这批")).clicked(){apply=true;search=true;}
                    ui.weak(format!("清单缺少 {} 个原关联，不自动移除",remaining.len()));
                });
                let opt=&mut review.policy;
                ui.collapsing("导入选项",|ui|{
                    ui.horizontal_wrapped(|ui|{
                        ui.checkbox(&mut opt.keep_name,"沿用本机名称");
                        ui.checkbox(&mut opt.keep_groups,"保留并追加分组");
                        ui.checkbox(&mut opt.keep_enabled,"保留启停");
                        ui.add(egui::TextEdit::singleline(&mut opt.group).hint_text("另加分组").desired_width(138.).char_limit(120));
                    });
                    ui.checkbox(&mut opt.takeover,"将选中的已有书源改由这份订阅更新");
                    ui.weak("默认仅关联已有手动书源和其他订阅负责的书源。本机改过的条目默认不选，勾选后会更新规则。");
                });
                ui.horizontal_wrapped(|ui|{
                    if ui.add(egui::TextEdit::singleline(&mut review.q).hint_text("名称、站点或分组").desired_width(186.).char_limit(120)).changed(){review.page=0;}
                    for(i,name) in ["全部","新增","可更新","本机已改","仅关联"].iter().enumerate(){
                        if ui.selectable_value(&mut review.category,i as u8,*name).changed(){review.page=0;}
                    }
                });
            });
            let q = review.q.trim().to_lowercase();
            let visible: Vec<_> = review
                .batch
                .entries
                .iter()
                .enumerate()
                .filter(|(i, row)| {
                    let wanted = match review.category {
                        1 => status[*i] == State::New,
                        2 => status[*i] == State::Owned,
                        3 => status[*i] == State::Edited,
                        4 => matches!(status[*i], State::Link | State::Unowned),
                        _ => true,
                    };
                    wanted
                        && (q.is_empty()
                            || [&row.name, &row.base, &row.group]
                                .iter()
                                .any(|s| s.to_lowercase().contains(&q)))
                })
                .collect();
            let pages = visible.len().div_ceil(40).max(1);
            review.page = review.page.min(pages - 1);
            ui.horizontal_wrapped(|ui| {
                if ui.button("全选结果").clicked() {
                    review
                        .selected
                        .extend(visible.iter().map(|(_, s)| s.base.clone()));
                }
                if ui.button("清空选择").clicked() {
                    review.selected.clear();
                }
                if review.page > 0 && ui.button("上一页").clicked() {
                    review.page -= 1;
                }
                ui.label(format!(
                    "{} / {pages} 页  ·  {} 项",
                    review.page + 1,
                    visible.len()
                ));
                if review.page + 1 < pages && ui.button("下一页").clicked() {
                    review.page += 1;
                }
            });
            for &(i, row) in visible.iter().skip(review.page * 40).take(40) {
                ui.push_id(i, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        let mut checked = review.selected.contains(&row.base);
                        if ui
                            .checkbox(&mut checked, trim_title(&row.name, 28))
                            .changed()
                        {
                            if checked {
                                review.selected.insert(row.base.clone());
                            } else {
                                review.selected.remove(&row.base);
                            }
                        }
                        ui.colored_label(accent(ui), status[i].label());
                        if let Some(url) = address(&row.base, None) {
                            ui.label(trim_title(url.host_str().unwrap_or(""), 36));
                        }
                        if !row.group.is_empty() {
                            ui.weak(trim_title(&row.group, 35));
                        }
                    });
                    ui.separator();
                });
            }
        };
        crate::scroll::vertical()
            .id_salt("list-preview")
            .auto_shrink([false, false])
            .show(ui, body);
        if exit {
            self.subs.preview = None;
        } else if apply {
            self.confirm_list();
            if search && self.subs.preview.is_none() {
                self.discover_lists(BTreeSet::from([id]));
            }
        }
    }
}
