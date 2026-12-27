use super::*;
use chrono::{DateTime, Local};
use egui::{Button, Color32, Frame, RichText, TextEdit};

pub(super) fn accent(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(130, 221, 207)
    } else {
        Color32::from_rgb(16, 121, 105)
    }
}

pub(super) fn card<R>(ui: &mut Ui, contents: impl FnOnce(&mut Ui) -> R) -> R {
    let fill = if ui.visuals().dark_mode {
        ui.visuals().faint_bg_color
    } else {
        Color32::WHITE
    };
    Frame::new()
        .corner_radius(11)
        .inner_margin(13)
        .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
        .fill(fill)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            contents(ui)
        })
        .inner
}

pub(super) fn primary(ui: &mut Ui, text: &str, enabled: bool) -> bool {
    ui.add_enabled(
        enabled,
        Button::new(RichText::new(text).color(Color32::WHITE).strong())
            .fill(Color32::from_rgb(16, 121, 105))
            .corner_radius(12)
            .min_size(egui::vec2(90., 32.)),
    )
    .clicked()
}

pub(super) fn heading(ui: &mut Ui, text: &str) {
    ui.label(RichText::new(text).strong().size(18.));
}

fn document_rows(
    ui: &mut Ui,
    rows: &[&Article],
    remote: bool,
    independent: bool,
) -> Option<Article> {
    let mut selected = None;
    let section = if remote {
        "站点文档"
    } else {
        "本机副本"
    };
    heading(ui, &format!("{section}  ·  {}", rows.len()));
    if rows.is_empty() {
        ui.small("暂无匹配的文档");
        return None;
    }
    let mut list = |ui: &mut Ui| {
        card(ui, |ui| {
            ui.spacing_mut().item_spacing.y = 5.;
            for (index, &row) in rows.iter().enumerate() {
                if index > 0 {
                    ui.separator();
                }
                ui.push_id((remote, &row.local), |ui| {
                    let details = if remote {
                        format!(
                            "{}  ·  第 {} 版",
                            if row.published { "已发布" } else { "草稿" },
                            row.version
                        )
                    } else {
                        let date = DateTime::from_timestamp_millis(row.updated)
                            .map(|at| {
                                at.with_timezone(&Local)
                                    .format("%Y-%m-%d %H:%M")
                                    .to_string()
                            })
                            .unwrap_or_default();
                        format!("{date}  ·  {} 字", row.body.chars().count())
                    };
                    let wide = ui.available_width() >= 455.;
                    let action = if remote {
                        "读取站点版本"
                    } else {
                        "继续编辑"
                    };
                    let mut open = false;
                    let mut summary = |ui: &mut Ui| {
                        ui.spacing_mut().item_spacing.y = 3.;
                        open |= ui
                            .add(
                                egui::Label::new(RichText::new(row.name()).strong().size(17.))
                                    .truncate()
                                    .sense(egui::Sense::click()),
                            )
                            .on_hover_text(row.name())
                            .clicked();
                        ui.horizontal_wrapped(|ui| {
                            ui.label(
                                RichText::new(row.label())
                                    .color(accent(ui))
                                    .strong()
                                    .size(13.),
                            );
                            ui.small(&details);
                        });
                        if !row.folder.is_empty() || !row.slug.is_empty() {
                            let path = format!("{}/{}", row.folder.trim_end_matches('/'), row.slug);
                            ui.add(
                                egui::Label::new(RichText::new(&path).weak().small()).truncate(),
                            )
                            .on_hover_text(path);
                        }
                        if !remote && !row.site.is_empty() {
                            ui.add(egui::Label::new(RichText::new(&row.site).small()).truncate())
                                .on_hover_text(&row.site);
                        }
                    };
                    if wide {
                        let width = ui.available_width() - 142.;
                        let clicked = ui
                            .horizontal(|ui| {
                                ui.allocate_ui_with_layout(
                                    egui::vec2(width, 1.),
                                    egui::Layout::top_down(egui::Align::Min),
                                    |ui| {
                                        ui.set_width(width);
                                        summary(ui);
                                    },
                                );
                                ui.with_layout(
                                    egui::Layout::right_to_left(egui::Align::Center),
                                    |ui| ui.button(action).clicked(),
                                )
                                .inner
                            })
                            .inner;
                        open |= clicked;
                    } else {
                        summary(ui);
                        open |= ui.link(action).clicked();
                    }
                    if open {
                        selected = Some(row.clone());
                    }
                });
            }
        });
    };
    if independent {
        crate::scroll::vertical()
            .id_salt(("blog-documents", remote))
            .auto_shrink([false, false])
            .show(ui, list);
    } else {
        list(ui);
    }
    selected
}

fn password(ui: &mut Ui, input: &mut String, id: &'static str) -> egui::Id {
    let mut field = TextEdit::singleline(input)
        .id_salt(id)
        .password(true)
        .desired_width(f32::INFINITY)
        .show(ui);
    let id = field.response.id;
    field.state.clear_undoer();
    field.state.store(ui.ctx(), id);
    id
}

impl Blog {
    pub(super) fn login_form(&mut self, ui: &mut Ui) -> Result<(), String> {
        let mut login = false;
        crate::scroll::vertical()
            .id_salt("blog-login")
            .show(ui, |ui| {
                ui.set_max_width(ui.available_width().min(610.));
                card(ui, |ui| {
                    ui.spacing_mut().item_spacing.y = 10.;
                    heading(ui, "登录博客工作室");
                    ui.label("站点首页");
                    ui.add(
                        TextEdit::singleline(&mut self.site)
                            .hint_text("https://")
                            .desired_width(f32::INFINITY),
                    );
                    ui.label("工作室密码");
                    password(ui, &mut self.password, "studio-password");
                    ui.label("动态码（若启用）");
                    password(ui, &mut self.otp, "studio-code");
                    ui.small("密码与动态码只发给你填写的站点。会话仅存在内存，停用博客后清除。");
                    if let Some(origin) = self.topics.recovery_site() {
                        ui.label(format!(
                            "本次暂存的选题输入只可在 {origin} 恢复。登录其他站点将清除这些输入。"
                        ));
                    }
                    let valid =
                        !self.preview && !self.site.trim().is_empty() && !self.password.is_empty();
                    login = primary(ui, "登录站点", valid);
                });
            });
        if login {
            self.login()?;
        }
        Ok(())
    }

    pub(super) fn shelf(&mut self, ui: &mut Ui, global: &str) -> Result<(), String> {
        let mut refresh = false;
        let mut logout = false;
        let mut local = None;
        let mut remote = None;
        let independent = ui.available_width() >= 790.
            && ui.available_height() >= 420.
            && (self.session.is_some() || !self.local.is_empty());
        let mut workspace = |ui: &mut Ui| {
            ui.spacing_mut().item_spacing.y = 7.;
            if self.session.is_none() && self.local.is_empty() {
                if let Some(kind) = welcome(ui, self.preview) {
                    if kind == "login" {
                        self.login = true;
                        self.message.clear();
                    } else {
                        self.create(kind);
                    }
                }
                return;
            }
            card(ui, |ui| {
                if let Some(session) = &self.session {
                    ui.horizontal_wrapped(|ui| {
                        heading(ui, &session.site);
                        ui.colored_label(accent(ui), "工作室已连接");
                        refresh = ui.button("刷新站点文档").clicked();
                        logout = ui
                            .button(if self.topics.recovery_site().is_some() {
                                "退出登录并清除暂存选题"
                            } else {
                                "退出登录"
                            })
                            .clicked();
                    });
                    if !self.documents_loaded {
                        ui.small("尚未读取站点文档。可点「刷新站点文档」重试。");
                    }
                } else {
                    ui.horizontal_wrapped(|ui| {
                        heading(ui, "本机写作");
                        if ui
                            .add_enabled(!self.preview, Button::new("登录站点"))
                            .clicked()
                        {
                            self.login = true;
                            self.message.clear();
                        }
                    });
                }
            });
            if self.local.is_empty() && self.remote.is_empty() {
                return;
            }
            let width = (ui.available_width() - 258.).clamp(195., 580.);
            ui.horizontal_wrapped(|ui| {
                let search =
                    crate::desktop_ui::search(ui, &mut self.query, "搜索标题、链接名或目录", width);
                if ui.is_enabled()
                    && ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F))
                {
                    search.request_focus();
                    search.scroll_to_me(Some(egui::Align::Min));
                }
                ui.selectable_value(&mut self.kind_filter, None, "全部");
                ui.selectable_value(&mut self.kind_filter, Some("post"), "文章");
                ui.selectable_value(&mut self.kind_filter, Some("wiki"), "知识库");
            });
            let query = self.query.trim().to_lowercase();
            let global = global.trim().to_lowercase();
            let matched = |a: &&Article| {
                self.kind_filter.is_none_or(|kind| a.kind == kind)
                    && a.matches(&query)
                    && a.matches(&global)
            };
            let mut drafts = self.local.values().filter(matched).collect::<Vec<_>>();
            drafts.sort_by_key(|a| std::cmp::Reverse(a.updated));
            let site = self.remote.iter().filter(matched).collect::<Vec<_>>();
            let show_remote =
                self.session.is_some() && (self.documents_loaded || !self.remote.is_empty());
            if show_remote && independent {
                ui.columns(2, |columns| {
                    local = document_rows(&mut columns[0], &drafts, false, true);
                    remote = document_rows(&mut columns[1], &site, true, true);
                });
            } else {
                local = document_rows(ui, &drafts, false, independent);
                if show_remote {
                    remote = document_rows(ui, &site, true, false);
                }
            }
        };
        if independent {
            workspace(ui);
        } else {
            crate::scroll::vertical()
                .auto_shrink([false, false])
                .id_salt("blog-shelf")
                .show(ui, workspace);
        }
        if logout {
            self.logout()?;
        } else if let Some(row) = local {
            self.editor = Some(Editor::new(row));
            self.message.clear();
        } else if let Some(session) = self.session.clone() {
            if let Some(row) = remote {
                self.begin(Job::Read(session, row))?;
            } else if refresh {
                self.begin(Job::List(session))?;
            }
        }
        Ok(())
    }

    pub(super) fn edit(&mut self, ui: &mut Ui, store: &mut Store) -> Result<(), String> {
        let mut save = false;
        let mut versions = false;
        let mut restore = None;
        let mut submit = None;
        let editor = self.editor.as_mut().ok_or("请重新打开草稿")?;
        let allowed = self
            .session
            .as_ref()
            .filter(|s| editor.draft.site.is_empty() || s.site == editor.draft.site);
        let site = allowed.map_or("", |s| s.site.as_str());
        let row = &editor.draft;
        if let Some(confirm) = editor.confirm {
            let (label, detail) = match confirm {
                Confirm::Discard => ("移除本机副本", "只移除当前副本，站点文档会保留。"),
                Confirm::Save => ("存为站点草稿", "访客仍可看到上次公开的版本。"),
                Confirm::Publish => ("发布到网站", "确认后此版本将公开。"),
            };
            let mut cancel = false;
            crate::scroll::vertical()
                .id_salt("blog-confirm")
                .show(ui, |ui| {
                    card(ui, |ui| {
                        heading(ui, label);
                        ui.label(row.name());
                        if confirm != Confirm::Discard {
                            ui.label(site);
                        }
                        ui.label(detail);
                        ui.horizontal_wrapped(|ui| {
                            if primary(ui, label, confirm == Confirm::Discard || allowed.is_some())
                            {
                                submit = Some(confirm);
                            }
                            cancel = ui.button("取消").clicked();
                        });
                    });
                });
            if cancel {
                editor.confirm = None;
            }
        } else if let Some(history) = &editor.versions {
            let mut close = false;
            crate::scroll::vertical()
                .id_salt("blog-history")
                .show(ui, |ui| {
                    card(ui, |ui| {
                        heading(ui, "读取为独立副本");
                        ui.small("保留当前草稿与站点链接。历史正文与元数据将存入新的本机副本。");
                        if history.is_empty() {
                            ui.label("没有更早的版本");
                        }
                        for (id, version) in history {
                            if ui.button(format!("第 {version} 版")).clicked() {
                                restore = Some(*id);
                            }
                        }
                        close = ui.button("返回编辑").clicked();
                    });
                });
            if close {
                editor.versions = None;
            }
        } else {
            let can_split = ui.available_width() >= 860. && row.body.len() <= 256 * 1024;
            ui.horizontal_wrapped(|ui| {
                ui.selectable_value(&mut editor.mode, Mode::Write, "正文");
                ui.selectable_value(&mut editor.mode, Mode::Preview, "排版预览");
                ui.selectable_value(&mut editor.mode, Mode::Details, "文档设置");
                if can_split && editor.mode == Mode::Write {
                    ui.toggle_value(&mut editor.live_preview, "并排预览")
                        .on_hover_text("边写边查看排版，两栏可独立滚动");
                }
                ui.separator();
                save = ui.button("存本机").on_hover_text("Ctrl / ⌘ + S").clicked();
                if allowed.is_some() {
                    let enabled = !row.title.trim().is_empty();
                    if ui.add_enabled(enabled, Button::new("存到站点")).clicked() {
                        editor.confirm = Some(Confirm::Save);
                    }
                    if primary(ui, "发布", enabled) {
                        editor.confirm = Some(Confirm::Publish);
                    }
                    if !row.id.is_empty() {
                        versions = ui.button("历史版本").clicked();
                    }
                }
                if ui.button("移除副本").clicked() {
                    editor.confirm = Some(Confirm::Discard);
                }
            });
            if self.pending.is_none()
                && ui.input_mut(|input| input.consume_key(egui::Modifiers::COMMAND, egui::Key::S))
            {
                save = true;
            }
            if allowed.is_none() && !row.site.is_empty() {
                ui.small(format!("登录原站点 {} 后可同步", row.site));
            }
            ui.add_space(8.);
            if editor.confirm.is_none() {
                edit_content(ui, editor, can_split);
            }
        }
        if let Some(action) = submit {
            self.perform(store, action)?;
        } else if save {
            self.save_local(store)?;
            self.message = "本机副本已保存".into();
        } else if versions || restore.is_some() {
            self.save_local(store)?;
            let session = self.session.clone().ok_or("请重新登录工作室")?;
            let draft = self.editor.as_ref().ok_or("请重新打开草稿")?.draft.clone();
            if let Some(id) = restore {
                self.begin(Job::Restore(session, draft, id))?;
            } else {
                self.begin(Job::Versions(session, draft))?;
            }
        }
        Ok(())
    }
}

fn edit_content(ui: &mut Ui, editor: &mut Editor, can_split: bool) {
    // Keep the editing pane in the same widget path across window resizes.
    // Large documents still have the explicit preview without re-rendering
    // a second, full copy of their Markdown on every keystroke.
    let split = can_split && editor.live_preview && editor.mode == Mode::Write;
    let size = ui.available_size();
    let width = if split {
        (size.x - ui.spacing().item_spacing.x) * 0.5
    } else {
        size.x
    };
    let layout = egui::Layout::top_down(egui::Align::Min);
    let changed = ui
        .horizontal_top(|ui| {
            let changed = ui
                .allocate_ui_with_layout(egui::vec2(width, size.y), layout, |ui| {
                    ui.set_width(width);
                    document_pane(ui, &mut editor.draft, editor.mode)
                })
                .inner;
            if split {
                ui.allocate_ui_with_layout(egui::vec2(width, size.y), layout, |ui| {
                    ui.set_width(width);
                    document_pane(ui, &mut editor.draft, Mode::Preview);
                });
            }
            changed
        })
        .inner;
    if changed {
        editor.dirty = Some(Instant::now());
        ui.ctx().request_repaint_after(AUTO_DELAY);
    }
}

fn document_pane(ui: &mut Ui, row: &mut Article, mode: Mode) -> bool {
    let mut changed = false;
    let rows = (ui.available_height() / ui.text_style_height(&egui::TextStyle::Body)).clamp(5., 60.)
        as usize;
    crate::scroll::vertical()
        .auto_shrink([false, false])
        .id_salt(("blog-document", &row.local, mode as u8))
        .show(ui, |ui| {
            ui.spacing_mut().item_spacing.y = 10.;
            card(ui, |ui| match mode {
                Mode::Write => {
                    changed |= ui
                        .add(
                            TextEdit::singleline(&mut row.title)
                                .id_salt(("blog-title", &row.local))
                                .hint_text("标题")
                                .font(egui::TextStyle::Heading)
                                .desired_width(f32::INFINITY),
                        )
                        .changed();
                    changed |= ui
                        .add(
                            TextEdit::multiline(&mut row.body)
                                .id_salt(("blog-body", &row.local))
                                .hint_text("正文 · Markdown")
                                .desired_width(f32::INFINITY)
                                .desired_rows(rows.saturating_sub(4).max(5)),
                        )
                        .changed();
                }
                Mode::Preview => {
                    heading(ui, row.name());
                    ui.separator();
                    markdown(ui, &row.body);
                }
                Mode::Details => {
                    if row.id.is_empty() {
                        ui.horizontal_wrapped(|ui| {
                            changed |= ui
                                .selectable_value(&mut row.kind, "post".to_string(), "文章")
                                .changed();
                            changed |= ui
                                .selectable_value(&mut row.kind, "wiki".to_string(), "知识库")
                                .changed();
                        });
                    }
                    ui.label("链接名");
                    changed |= ui
                        .add_enabled(
                            !row.published,
                            TextEdit::singleline(&mut row.slug)
                                .id_salt(("blog-slug", &row.local))
                                .desired_width(f32::INFINITY),
                        )
                        .changed();
                    ui.label("目录");
                    changed |= ui
                        .add_enabled(
                            !row.published,
                            TextEdit::singleline(&mut row.folder)
                                .id_salt(("blog-folder", &row.local))
                                .desired_width(f32::INFINITY),
                        )
                        .changed();
                    ui.small(if row.published {
                        "已发布，目录和链接名固定。"
                    } else {
                        "保存时保留标签和其他元数据。"
                    });
                    if row.meta.as_object().is_some_and(|m| !m.is_empty()) {
                        ui.collapsing("元数据", |ui| {
                            ui.label(row.meta.to_string());
                        });
                    }
                }
            });
        });
    changed
}

// A non-executing native outline. Never load Markdown images, embeds or scripts.
fn markdown(ui: &mut Ui, body: &str) {
    let mut code = false;
    for line in body.lines() {
        if line.starts_with("~~~") || line.starts_with("```") {
            code = !code;
            continue;
        }
        if code {
            ui.label(RichText::new(line).monospace().code());
        } else if matches!(line, "---" | "***") {
            ui.separator();
        } else if let Some(s) = line.strip_prefix("# ") {
            ui.label(RichText::new(s).strong().size(25.));
        } else if let Some(s) = line.strip_prefix("## ") {
            ui.label(RichText::new(s).strong().size(21.));
        } else if let Some(s) = line.strip_prefix("### ") {
            heading(ui, s);
        } else if let Some(s) = line.strip_prefix("> ") {
            ui.label(RichText::new(s).italics().color(accent(ui)));
        } else if let Some(s) = line.strip_prefix("- ").or_else(|| line.strip_prefix("* ")) {
            ui.label(format!("•  {s}"));
        } else if line.trim().is_empty() {
            ui.add_space(6.);
        } else {
            ui.label(line);
        }
    }
}

#[test]
fn password_and_one_time_code_have_no_undo_or_redo_state() {
    let ctx = egui::Context::default();
    let _ = ctx.run(Default::default(), |ctx| {
        egui::CentralPanel::default().show(ctx, |ui| {
            for salt in ["studio-password", "studio-code"] {
                let id = password(ui, &mut "synthetic".to_string(), salt);
                let state = TextEdit::load_state(ctx, id).unwrap();
                let empty = (
                    egui::text::CCursorRange::one(Default::default()),
                    String::new(),
                );
                assert!(!state.undoer().has_undo(&empty));
                assert!(!state.undoer().has_redo(&empty));
                assert!(!state.undoer().is_in_flux());
            }
        });
    });
}

fn welcome(ui: &mut Ui, preview: bool) -> Option<&'static str> {
    use egui::{vec2, Rect, Stroke};
    const NAVY: Color32 = Color32::from_rgb(24, 40, 60);
    const MINT: Color32 = Color32::from_rgb(133, 222, 198);
    const PAPER: Color32 = Color32::from_rgb(236, 243, 251);
    let mut choice = None;
    Frame::new()
        .fill(NAVY)
        .corner_radius(18)
        .inner_margin(22)
        .show(ui, |ui| {
            let width = ui.available_width();
            ui.set_min_width(width);
            let art = width >= 460.;
            if art {
                let center = ui.next_widget_position() + vec2(width - 82., 65.);
                let p = |x: f32, y: f32| center + vec2(x, y);
                let draw = ui.painter();
                let shape = Rect::from_min_max(p(-50., -50.), p(32., 50.));
                draw.rect_filled(shape.translate(vec2(-12., -6.)), 8., MINT);
                draw.rect_filled(shape, 8., PAPER);
                draw.rect_filled(Rect::from_min_max(p(-37., -35.), p(-8., -27.)), 2., NAVY);
                for row in 0..5 {
                    let y = -13. + row as f32 * 11.;
                    draw.line_segment(
                        [p(-37., y), p(if row == 4 { -8. } else { 17. }, y)],
                        Stroke::new(2_f32, Color32::from_rgb(117, 144, 169)),
                    );
                }
                let nib = p(8., 37.);
                let end = p(48., -20.);
                draw.line_segment(
                    [nib, end],
                    Stroke::new(12_f32, Color32::from_rgb(255, 191, 146)),
                );
                draw.circle_filled(end, 6., Color32::from_rgb(251, 166, 114));
                draw.line_segment([nib, nib + vec2(-5., 7.)], Stroke::new(4_f32, NAVY));
            }
            ui.scope(|ui| {
                if art {
                    ui.set_max_width(width - 154.);
                }
                ui.set_min_height(130.);
                ui.label(
                    RichText::new("本机写作")
                        .size(24.)
                        .strong()
                        .color(Color32::WHITE),
                );
                ui.label(RichText::new("离线编辑 Markdown，草稿自动保存在本机。").color(PAPER));
                ui.add_space(5.);
                if ui
                    .add(
                        Button::new(RichText::new("写新文章").strong().color(NAVY))
                            .fill(MINT)
                            .corner_radius(12)
                            .min_size(vec2(112., 34.)),
                    )
                    .clicked()
                {
                    choice = Some("post");
                }
            });
        });
    ui.add_space(6.);
    let templates = [
        ("wiki", "新建知识库", "按目录整理笔记与参考资料"),
        ("login", "登录站点", "管理站点草稿与发布文章"),
    ];
    let n = if ui.available_width() >= 540. { 2 } else { 1 };
    for chunk in templates.chunks(n) {
        ui.columns(n, |cols| {
            for (column, &(kind, title, subtitle)) in cols.iter_mut().zip(chunk) {
                let enabled = kind != "login" || !preview;
                let response = Frame::new()
                    .corner_radius(16)
                    .inner_margin(16)
                    .fill(column.visuals().window_fill())
                    .show(column, |ui| {
                        ui.set_min_width(ui.available_width());
                        if !enabled {
                            ui.disable();
                        }
                        ui.horizontal_wrapped(|ui| {
                            let (r, _) =
                                ui.allocate_exact_size(vec2(40., 40.), egui::Sense::hover());
                            let p = |x: f32, y: f32| r.center() + vec2(x, y);
                            let (bg, ink) = if kind == "login" {
                                (
                                    Color32::from_rgb(255, 233, 219),
                                    Color32::from_rgb(175, 79, 41),
                                )
                            } else {
                                (
                                    Color32::from_rgb(226, 240, 250),
                                    Color32::from_rgb(66, 87, 164),
                                )
                            };
                            let draw = ui.painter_at(r);
                            draw.rect_filled(r, 10., bg);
                            if kind == "login" {
                                let line = Stroke::new(1.8_f32, ink);
                                draw.circle_stroke(r.center(), 11., line);
                                draw.add(egui::Shape::ellipse_stroke(
                                    r.center(),
                                    vec2(5., 11.),
                                    line,
                                ));
                                draw.line_segment([p(-11., 0.), p(11., 0.)], line);
                            } else {
                                for x in [-9., -3., 3.] {
                                    draw.rect_filled(
                                        Rect::from_min_max(p(x, -8.), p(x + 4., 8.)),
                                        1.,
                                        ink,
                                    );
                                }
                                draw.line_segment(
                                    [p(9., -6.), p(12., 7.)],
                                    Stroke::new(3_f32, ink),
                                );
                            }
                            heading(ui, title);
                        });
                        ui.small(subtitle);
                    })
                    .response;
                if enabled {
                    let response = response
                        .interact(egui::Sense::click())
                        .on_hover_cursor(egui::CursorIcon::PointingHand);
                    if response.hovered() || response.has_focus() {
                        column.painter().rect_stroke(
                            response.rect,
                            16.,
                            Stroke::new(1.5_f32, accent(column)),
                            egui::StrokeKind::Inside,
                        );
                    }
                    if response.clicked() {
                        choice = Some(kind);
                    }
                }
            }
        });
    }
    choice
}
