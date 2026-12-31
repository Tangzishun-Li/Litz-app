use super::*;
use runtime::confidential;

fn time_setting(ui: &mut Ui, n: &mut u32) -> bool {
    let old = *n;
    let mut on = old > 0;
    ui.horizontal_wrapped(|ui| {
        if ui.checkbox(&mut on, "自动更新").changed() {
            *n = if on { old.max(30) } else { 0 };
        }
        if on {
            ui.label("每");
            ui.add(egui::DragValue::new(n).range(1..=43_200).suffix(" 分钟"));
        } else {
            ui.weak("仅手动刷新");
        }
    });
    *n != old
}

impl Feeds {
    fn connect_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        ui.strong("添加或重新登录");
        ui.add_space(6.);
        ui.horizontal_wrapped(|ui| {
            for kind in [Provider::Local, Provider::Fresh, Provider::Google] {
                if ui
                    .selectable_label(self.connect.kind == kind, kind.label())
                    .clicked()
                    && self.connect.kind != kind
                {
                    self.connect = Connect::default();
                    self.connect.kind = kind;
                }
            }
        });
        let local = self.connect.kind == Provider::Local;
        ui.add_space(6.);
        let width = ui.available_width().min(450.);
        if local {
            ui.weak("账号名与手机一致时，同一来源的同一文章可交换已读和星标。");
        } else {
            ui.weak(if self.connect.kind == Provider::Fresh {
                "开启 FreshRSS 的 API 访问，使用专用 API 密码。"
            } else {
                "使用兼容 Google Reader 的 ClientLogin API 根地址。"
            });
            ui.weak("请核对站点。只向这个站点提交登录信息，授权保存在系统凭据保护的本机资料中。");
            confidential(
                ui,
                crate::desktop_ui::field(&mut self.connect.url)
                    .desired_width(width)
                    .hint_text("HTTPS 站点或 API 地址")
                    .char_limit(2048),
            );
        }
        confidential(
            ui,
            crate::desktop_ui::field(&mut self.connect.name)
                .desired_width(width)
                .hint_text(if local {
                    "本地账号名"
                } else {
                    "用户名"
                })
                .char_limit(256),
        );
        if !local {
            confidential(
                ui,
                crate::desktop_ui::field(&mut self.connect.password)
                    .desired_width(width)
                    .hint_text("API 密码")
                    .password(true)
                    .char_limit(4096),
            );
        }
        ui.add_space(4.);
        if self.jobs.is_none()
            && action(
                ui,
                if local {
                    "打开账号"
                } else {
                    "验证并连接"
                },
            )
            .clicked()
        {
            let account =
                match direct::account(self.connect.kind, &self.connect.url, &self.connect.name) {
                    Ok(a) => a,
                    Err(e) => {
                        self.message = e;
                        return;
                    }
                };
            if local {
                let mut accounts = self.accounts.clone();
                if let Err(e) = accounts
                    .add(account)
                    .and_then(|_| self.load(accounts, cx.store, None, None))
                {
                    self.message = e;
                }
            } else if cx.store.is_preview() {
                self.message = "预览模式不发送登录请求".into();
            } else {
                let pw = zeroize::Zeroizing::new(std::mem::take(&mut self.connect.password));
                self.start(ui.ctx(), "正在验证阅读账号", move |cancel| {
                    let (token, dir) = direct::sign_in(&account, pw, &cancel)?;
                    Ok(Update::NewAccount(account, token, dir))
                });
            }
        }
    }

    fn review(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if !self.remote() {
            return;
        }
        let edits = self.data.entries.iter().filter(|e| e.edited()).count();
        ui.horizontal_wrapped(|ui| {
            if edits == 0 {
                ui.weak("已读与星标可在本机修改，确认后才写回服务。");
                self.pending = None;
            } else {
                ui.label(format!("{edits} 篇文章有本机标记"));
                if ui.button("核对写回内容").clicked() {
                    self.pending = Some(direct::changes(&self.data));
                }
            }
        });
        if let Some(targets) = self.pending.as_ref() {
            let Some(first) = targets.first() else {
                return;
            };
            let label = match (first.flag, first.value) {
                (Flag::Read, true) => "标为已读",
                (Flag::Read, false) => "标为未读",
                (Flag::Star, true) => "添加星标",
                (Flag::Star, false) => "移除星标",
            };
            ui.strong(format!("将 {} 篇文章{label}", targets.len()));
            ui.weak(
                "每次核对一组同类标记，最多 20 篇。其他 Litz 设备传入的标记不自动写回订阅服务。",
            );
            for target in targets {
                if let Some(e) = self.data.row(&target.key) {
                    ui.label(&e.title);
                }
            }
            ui.horizontal_wrapped(|ui| {
                if self.jobs.is_none() && action(ui, "确认写回").clicked() {
                    self.submit(ui.ctx(), cx.store);
                }
                if ui.button("取消").clicked() {
                    self.pending = None;
                }
            });
        }
    }
    pub(super) fn settings_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        crate::scroll::vertical().auto_shrink([false,false]).id_salt("rss-settings").show(ui,|ui|{
            surface(ui).show(ui,|ui|{
                ui.set_width(ui.available_width());
                ui.strong("阅读账号");
                for account in self.accounts.list.clone(){
                    let id=account.id();
                    let active=id==self.accounts.current;
                    ui.horizontal_wrapped(|ui|{
                        if ui.selectable_label(active,format!("{} · {}",account.provider.label(),account.user)).clicked()&&!active{
                            let mut accounts=self.accounts.clone();accounts.current=id.clone();
                            if let Err(e)=self.load(accounts,cx.store,None,None){self.message=e;}
                        }
                        if account.remote(){ui.weak(&account.endpoint);}
                        if self.confirm_login.as_ref()==Some(&id){
                            ui.label("移除本机登录并保留离线资料？");
                            if ui.button("确认移除").clicked(){
                                let mut accounts=self.accounts.clone();
                                accounts.list.retain(|a|a!=&account);
                                if accounts.current==id{accounts.current=accounts.list[0].id();}
                                if let Err(e)=self.load(accounts,cx.store,None,None).and_then(|_|cx.store.set_secret(&account.secret(),None)){
                                    self.message=e;
                                }
                                self.confirm_login=None;
                            }
                            if ui.button("取消").clicked(){self.confirm_login=None;}
                        }else if account!=Account::local("本地")&&self.accounts.list.len()>1&&ui.small_button("移除").clicked(){
                            self.confirm_login=Some(id);
                        }
                    });
                }
                ui.add_space(6.);
                self.review(ui,cx);
                ui.separator();
                self.connect_ui(ui,cx);
            });
            ui.add_space(10.);
            surface(ui).show(ui,|ui|{
                ui.set_width(ui.available_width());
                ui.strong("同步与提醒");
                self.dirty|=time_setting(ui,&mut self.data.prefs.minutes);
                ui.weak(if self.remote(){"Litz 在运行且 RSS 模块启用时刷新当前账号。"}
                    else{"Litz 在运行时按当前账号设置更新。每个来源可在订阅源中单独设定。"});
                if ui.link("设置设备间同步").clicked(){cx.navigate=Some("sync".into());}
                ui.add_space(12.);
                ui.strong("图文阅读");
                self.dirty|=ui.checkbox(&mut self.data.prefs.images,"显示来源图标、缩略图与正文插图").changed();
                self.dirty|=ui.checkbox(&mut self.data.prefs.supplement,"打开短文时自动补全正文").changed();
                ui.weak("图片和补全会直接访问原站，不携带阅读账号的授权。关闭后可继续阅读已保存的文字。");
                self.dirty|=ui.checkbox(&mut self.data.prefs.mark,"打开文章时标为已读").changed();
                self.dirty|=ui.checkbox(&mut self.data.prefs.summaries,"列表显示摘要").changed();
                ui.add_space(8.);
                self.dirty|=article::type_controls(ui,&mut self.data.prefs);
                if ui.button("恢复阅读偏好").clicked(){
                    self.data.prefs=state::Preferences{minutes:self.data.prefs.minutes,..Default::default()};self.dirty=true;
                }
                if !self.data.prefs.images{self.pictures.reset();}
            });
        });
    }

    fn import_opml(&mut self, ui: &mut Ui) {
        let Some(path) = rfd::FileDialog::new()
            .add_filter("OPML", &["opml", "xml"])
            .pick_file()
        else {
            return;
        };
        let account = self.accounts.current.clone();
        self.start(ui.ctx(), "正在读取 OPML", move |cancel| {
            let doc = decode(&read_binary(&path, parser::FEED_LIMIT)?)?;
            cancel.check()?;
            let (entries, total) = parser::opml(&doc, &account)?;
            Ok(Update::Preview(entries, total))
        });
    }
    fn export_opml(&mut self, ui: &mut Ui) {
        let Some(path) = rfd::FileDialog::new()
            .add_filter("OPML", &["opml"])
            .set_file_name("subscriptions.opml")
            .save_file()
        else {
            return;
        };
        let sources = self.data.sources.clone();
        self.start(ui.ctx(), "正在保存 OPML", move |cancel| {
            let (out, skipped) = parser::export(&sources);
            if skipped == sources.len() {
                return Err("没有可直接导出的公开订阅地址".into());
            }
            runtime::persist(&path, out.as_bytes(), &cancel)?;
            Ok(Update::Export(sources.len() - skipped, skipped))
        });
    }
    fn import_preview(&mut self, ui: &mut Ui) {
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("待导入 {} 个", self.selected.len()));
            if ui.button("清空选择").clicked() {
                self.selected.clear();
            }
            if ui.button("选择全部新来源").clicked() {
                self.selected = self
                    .preview
                    .iter()
                    .filter(|s| self.data.sources.iter().all(|r| r.id != s.id))
                    .map(|s| s.id.clone())
                    .collect();
            }
            if !self.selected.is_empty() && action(ui, "确认导入").clicked() {
                let added = self.data.add_sources(
                    std::mem::take(&mut self.preview)
                        .into_iter()
                        .filter(|s| self.selected.contains(&s.id))
                        .collect(),
                );
                self.message = format!("已添加 {added} 个来源。刷新后可阅读新文章");
                self.selected.clear();
                self.dirty = true;
            }
            if ui.button("取消").clicked() {
                self.preview.clear();
                self.selected.clear();
            }
        });
        ui.weak("添加后按本账号更新策略访问所选来源。每个账号最多保留 1200 个本地来源。");
        let old: BTreeSet<_> = self.data.sources.iter().map(|s| s.id.as_str()).collect();
        crate::scroll::vertical()
            .id_salt("opml")
            .auto_shrink([false, false])
            .show_rows(ui, 30., self.preview.len(), |ui, range| {
                for i in range {
                    let source = &self.preview[i];
                    let mut selected = self.selected.contains(&source.id);
                    ui.horizontal(|ui| {
                        if ui
                            .add_enabled(
                                !old.contains(source.id.as_str()),
                                egui::Checkbox::new(&mut selected, ""),
                            )
                            .changed()
                        {
                            if selected {
                                self.selected.insert(source.id.clone());
                            } else {
                                self.selected.remove(&source.id);
                            }
                        }
                        let host = address(&source.url, None)
                            .map(|u| parser::site_title(&u))
                            .unwrap_or_default();
                        ui.add(
                            egui::Label::new(format!(
                                "{}  ·  {}  {}",
                                source.title, host, source.group
                            ))
                            .truncate(),
                        );
                    });
                }
            });
    }

    fn source_details(&mut self, ui: &mut Ui) {
        let Some(s) = self.edit.as_mut() else {
            return;
        };
        let mut finish = false;
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                ui.label("名称");
                ui.add(
                    crate::desktop_ui::field(&mut s.title)
                        .char_limit(180)
                        .desired_width(150.),
                );
                ui.label("分组");
                ui.add(
                    crate::desktop_ui::field(&mut s.group)
                        .char_limit(80)
                        .desired_width(125.),
                );
            });
            let mut own = s.minutes.is_some();
            if ui.checkbox(&mut own, "单独设置更新间隔").changed() {
                s.minutes = own.then_some(self.data.prefs.minutes);
            }
            if let Some(n) = s.minutes.as_mut() {
                time_setting(ui, n);
            }
            ui.horizontal_wrapped(|ui| {
                if action(ui, "保存").clicked() && !s.title.trim().is_empty() {
                    if let Some(row) = self.data.sources.iter_mut().find(|row| row.id == s.id) {
                        row.title = s.title.trim().to_owned();
                        row.group = s.group.trim().to_owned();
                        row.minutes = s.minutes;
                        self.group.clear();
                        self.view.reset_cursor();
                        self.dirty = true;
                    }
                    finish = true;
                }
                if ui.button("取消").clicked() {
                    finish = true;
                }
                if self.remove.as_deref() == Some(&s.id) {
                    ui.label("移除订阅及本机列表中的文章？");
                    if ui.button("确认移除").clicked() {
                        self.data.sources.retain(|row| row.id != s.id);
                        self.data.entries.retain(|entry| entry.source != s.id);
                        self.queue.retain(|id| *id != s.id);
                        if self.from == s.id {
                            self.from.clear();
                            self.view.reset_cursor();
                        }
                        self.dirty = true;
                        finish = true;
                    }
                } else if ui.button("移除订阅").clicked() {
                    self.remove = Some(s.id.clone());
                }
            });
        });
        if finish {
            self.edit = None;
            self.remove = None;
        }
    }

    pub(super) fn subscriptions_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if !self.preview.is_empty() {
            self.import_preview(ui);
            return;
        }
        let remote = self.remote();
        if !remote {
            ui.horizontal_wrapped(|ui| {
                confidential(
                    ui,
                    crate::desktop_ui::field(&mut self.url)
                        .char_limit(2048)
                        .desired_width(280.)
                        .hint_text("HTTPS 订阅地址"),
                );
                if action(ui, "添加订阅").clicked() {
                    if let Some(link) = address(self.url.trim(), None) {
                        let title = parser::site_title(&link);
                        let source = Source::local(
                            &self.accounts.current,
                            link.as_str(),
                            &title,
                            &self.source_group,
                        );
                        let id = source.id.clone();
                        if self.data.add_sources(vec![source]) == 0 {
                            self.message = "来源已存在或已达 1200 个上限".into();
                        } else {
                            self.url.clear();
                            self.dirty = true;
                            if !cx.store.is_preview() && self.jobs.is_none() {
                                self.start_local(ui.ctx(), vec![id]);
                            }
                        }
                    } else {
                        self.message = "请选择公开的 HTTPS 订阅地址".into();
                    }
                }
                if self.jobs.is_none() && ui.button("导入 OPML").clicked() {
                    self.import_opml(ui);
                }
            });
            ui.weak("支持 RSS、Atom 和 JSON Feed。添加后会请求该来源。");
        } else {
            ui.weak("订阅目录随服务更新。如需增删，请在原服务中管理。");
        }
        self.source_details(ui);
        ui.add_space(6.);
        let search_width = (ui.available_width() - 380.).clamp(182., 480.);
        ui.horizontal_wrapped(|ui| {
            let input = crate::desktop_ui::search(
                ui,
                &mut self.source_filter,
                "查找来源或分组",
                search_width,
            );
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F)) {
                input.request_focus();
            }
            let labels: BTreeSet<_> = self
                .data
                .sources
                .iter()
                .map(|s| s.group.as_str())
                .filter(|s| !s.is_empty())
                .collect();
            if ui.available_size_before_wrap().x < 160. {
                ui.end_row();
            }
            crate::desktop_ui::select("feed-groups")
                .width(148.)
                .truncate()
                .selected_text(if self.source_group.is_empty() {
                    "全部分组"
                } else {
                    self.source_group.as_str()
                })
                .show_ui(ui, |ui| {
                    ui.selectable_value(&mut self.source_group, String::new(), "全部分组");
                    for g in labels {
                        ui.selectable_value(&mut self.source_group, g.to_owned(), g);
                    }
                });
            ui.weak(format!("共 {} 个", self.data.sources.len()));
            if !self.data.sources.is_empty()
                && self.jobs.is_none()
                && ui
                    .button("导出 OPML")
                    .on_hover_text("导出来源名称和订阅网址，跳过带查询参数的地址。请妥善保管文件")
                    .clicked()
            {
                self.export_opml(ui);
            }
        });
        let q = self.source_filter.trim().to_lowercase();
        let rows: Vec<_> = self
            .data
            .sources
            .iter()
            .enumerate()
            .filter(|(_, s)| {
                (self.source_group.is_empty() || self.source_group == s.group)
                    && (s.title.to_lowercase().contains(&q) || s.group.to_lowercase().contains(&q))
            })
            .map(|(i, _)| i)
            .collect();
        ui.add_space(8.);
        crate::scroll::vertical()
            .id_salt("feed-source-list")
            .auto_shrink([false, false])
            .show_rows(ui, 68., rows.len(), |ui, range| {
                for i in range {
                    let s = &self.data.sources[rows[i]];
                    let mut refresh = None;
                    ui.push_id(&s.id, |ui| {
                        ui.horizontal(|ui| {
                            let w =
                                (ui.available_width() - if remote { 20. } else { 160. }).max(88.);
                            ui.allocate_ui(Vec2::new(w, 60.), |ui| {
                                ui.set_max_width(w);
                                ui.vertical(|ui| {
                                    ui.set_max_width(w);
                                    let text = RichText::new(&s.title).size(16.).strong();
                                    if ui
                                        .add(
                                            egui::Label::new(text)
                                                .truncate()
                                                .sense(egui::Sense::click()),
                                        )
                                        .clicked()
                                    {
                                        self.group.clear();
                                        self.from = s.id.clone();
                                        self.panel = Panel::Articles;
                                        self.filter = Filter::All;
                                        self.query.clear();
                                        self.view.reset_cursor();
                                        self.shown = 40;
                                    }
                                    let time = if s.issue.is_empty() {
                                        if remote {
                                            time_label(self.data.refreshed)
                                        } else {
                                            time_label(s.last)
                                        }
                                    } else {
                                        s.issue.clone()
                                    };
                                    let label = if s.group.is_empty() {
                                        time
                                    } else {
                                        format!("{} · {time}", s.group)
                                    };
                                    ui.add(
                                        egui::Label::new(RichText::new(&label).weak().size(13.))
                                            .truncate(),
                                    )
                                    .on_hover_text(label);
                                });
                            });
                            if !remote {
                                if ui.button("编辑").clicked() {
                                    self.edit = Some(s.clone());
                                    self.remove = None;
                                }
                                if self.jobs.is_none()
                                    && !cx.store.is_preview()
                                    && ui.button("刷新").clicked()
                                {
                                    refresh = Some(s.id.clone());
                                }
                            }
                        });
                        ui.separator();
                    });
                    if let Some(id) = refresh {
                        self.start_local(ui.ctx(), vec![id]);
                    }
                }
            });
    }
}
