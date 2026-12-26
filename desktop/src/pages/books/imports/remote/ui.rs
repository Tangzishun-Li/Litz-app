use super::*;

fn field(ui: &mut Ui, label: &str, value: &mut String, hint: &str, len: usize, mask: bool) {
    ui.label(label);
    let field = egui::TextEdit::singleline(value)
        .hint_text(hint)
        .password(mask)
        .char_limit(len)
        .desired_width((ui.available_width() - 24.).clamp(100., 650.))
        .margin(egui::vec2(12., 9.));
    runtime::confidential(ui, field);
}
impl Browser {
    pub(in crate::pages::books::imports) fn show(
        &mut self,
        ui: &mut Ui,
        preview: bool,
    ) -> Option<Command> {
        if preview {
            ui.weak("预览模式不读取书库连接，也不会访问网络。本机导入仍然可用。");
            return None;
        }
        if self.corrupt {
            ui.weak("无法读取已保存的连接，原设置已保留。可以临时打开其他书库。");
        }
        if !self.warn.is_empty() {
            ui.label(&self.warn);
        }
        if self.current.is_none() {
            return self.editor(ui);
        }
        self.browse(ui)
    }

    fn editor(&mut self, ui: &mut Ui) -> Option<Command> {
        let mut cmd = None;
        if let Some(list) = &self.saved {
            for (i, c) in list.iter().enumerate() {
                ui.push_id(i, |ui| {
                    surface(ui).show(ui, |ui| {
                        ui.set_width(ui.available_width());
                        ui.horizontal_wrapped(|ui| {
                            ui.strong(trim_title(&c.name, 34));
                            ui.weak(if c.opds { "OPDS" } else { "WebDAV" });
                            if ui.button("打开书库").clicked() {
                                cmd = Some(Command::Connect(i));
                            }
                            if self.remove == Some(i) {
                                if ui.button("确认移除本机连接").clicked() {
                                    cmd = Some(Command::Forget(i));
                                }
                                if ui.button("取消").clicked() {
                                    self.remove = None;
                                }
                            } else if ui.button("移除").clicked() {
                                self.remove = Some(i);
                            }
                        });
                    });
                });
            }
        }
        surface(ui).show(ui,|ui|{
            ui.set_width(ui.available_width());
            ui.heading("连接远程书库");
            ui.horizontal_wrapped(|ui|{
                ui.selectable_value(&mut self.entry.opds,false,"WebDAV");
                ui.selectable_value(&mut self.entry.opds,true,"OPDS");
            });
            field(ui,"书库名称",&mut self.entry.name,"便于下次识别的名称",64,false);
            let label=if self.entry.opds{"HTTPS 目录地址 · Atom 或 JSON"}else{"HTTPS 文件夹地址"};
            field(ui,label,&mut self.entry.root,"完整地址，不含账号和密码",2048,false);
            field(ui,"账号（可选）",&mut self.entry.user,"公开书库留空",160,false);
            field(ui,"应用专用密码（可选）",&mut self.entry.password,"仅使用书库提供的只读凭据",2048,true);
            ui.checkbox(&mut self.entry.lan,"允许访问我填写的局域网书库");
            ui.weak("只在点击后访问指定 HTTPS 站点，不跟随重定向。验证后可选择是否保存连接，本机导入不会修改服务器文件。");
            ui.add_space(6.);
            ui.horizontal_wrapped(|ui|{
                if action(ui,"验证并打开").clicked(){
                    match self.entry.home(){
                        Ok(url)=>cmd=Some(Command::List(vec![(self.entry.name.clone(),url)])),
                        Err(e)=>self.warn=e,
                    }
                }
                if ui.button("清空输入").clicked(){self.disconnect();}
            });
        });
        cmd
    }

    fn browse(&mut self, ui: &mut Ui) -> Option<Command> {
        let mut cmd = None;
        let mut close = false;
        let list = self.current.as_ref()?;
        let mut more = false;
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹ 断开").clicked() {
                close = true;
            }
            ui.label(RichText::new(&self.entry.name).size(21.).strong());
            ui.weak(if self.entry.opds { "OPDS" } else { "WebDAV" });
            if list.stack.len() > 1 && ui.button("上一级").clicked() {
                cmd = Some(Command::List(list.stack[..list.stack.len() - 1].to_vec()));
            }
            if ui.button("刷新").clicked() {
                cmd = Some(Command::List(list.stack.clone()));
            }
            if !self.corrupt
                && !self
                    .saved
                    .as_ref()
                    .is_some_and(|items| items.contains(&self.entry))
                && ui
                    .button("保存连接到本机")
                    .on_hover_text("在本机加密保存地址、账号和密码，可随时从连接列表移除")
                    .clicked()
            {
                cmd = Some(Command::Save);
            }
        });
        if list.stack.len() > 1 {
            ui.weak(
                list.stack
                    .iter()
                    .skip(1)
                    .map(|(s, _)| trim_title(s, 28))
                    .collect::<Vec<_>>()
                    .join("   /   "),
            );
        }
        if close {
            self.disconnect();
            return None;
        }
        if let Some(row) = &self.pick {
            let mut cancel = false;
            surface(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.heading("确认导入这本书");
                ui.strong(&row.name);
                ui.label(format!("{}    {}", row.by, details(row)));
                ui.weak("原书保留在服务器。本机会保存加密副本，书目与进度沿用设备同步设置。");
                ui.horizontal_wrapped(|ui| {
                    if action(ui, "下载并加入书架").clicked() {
                        cmd = Some(Command::Download);
                    }
                    if ui.button("取消").clicked() {
                        cancel = true;
                    }
                });
            });
            if cancel {
                self.pick = None;
            }
            return cmd;
        }
        ui.horizontal_wrapped(|ui| {
            let f = egui::TextEdit::singleline(&mut self.filter)
                .hint_text("筛选当前目录的书名、作者或格式")
                .margin(egui::vec2(10., 9.))
                .char_limit(100)
                .desired_width((ui.available_width() - 24.).clamp(120., 440.));
            if runtime::confidential(ui, f).changed() {
                self.limit = 0;
            }
            ui.weak(format!(
                "{} 项可用    已跳过 {} 项",
                list.rows.len(),
                list.skipped
            ));
        });
        let q = self.filter.trim().to_lowercase();
        let rows = list.rows.iter().filter(|r| {
            matches(&r.name, &r.by, &q) || r.format.as_ref().is_some_and(|f| f.contains(&q))
        });
        let mut count = 0;
        for row in rows {
            count += 1;
            if count > self.limit + 40 {
                more = true;
                break;
            }
            ui.push_id(count, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        ui.colored_label(accent(ui), details(row));
                        ui.label(RichText::new(trim_title(&row.name, 48)).strong().size(17.))
                            .on_hover_text(&row.name);
                        if !row.by.is_empty() {
                            ui.weak(trim_title(&row.by, 30));
                        }
                        if row.format.is_some() {
                            if ui.button("导入").clicked() {
                                self.pick = Some(row.clone());
                            }
                        } else if ui.button("打开 ›").clicked() {
                            let mut stack = list.stack.clone();
                            stack.push((row.name.clone(), row.url.clone()));
                            cmd = Some(Command::List(stack));
                        }
                    });
                });
            });
        }
        if count == 0 {
            ui.weak("没有匹配的目录或支持的书籍。检查筛选条件、文件格式和读取权限。");
        }
        if more && ui.button("显示更多").clicked() {
            self.limit += 40;
        }
        cmd
    }
}
fn details(row: &Item) -> String {
    match &row.format {
        Some(f) => match row.size {
            Some(n) => format!("{}   {:.1} MiB", f.to_uppercase(), n as f64 / 1048576.),
            None => f.to_uppercase(),
        },
        None => "目录".into(),
    }
}
