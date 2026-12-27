use super::super::views::{accent, card, heading, primary};
use super::model::{Edit, Fields, Source, Stage, Topic};
use super::{input, Action, Tab, Workbench};
use chrono::Local;
use egui::{Button, RichText, Ui};

// egui keeps text undo history separately from the input strings. Remove it
// when retiring an editor, including after a permission change.
#[derive(Default)]
pub(super) struct Inputs {
    ctx: Option<egui::Context>,
    pub(super) ids: Vec<egui::Id>,
}

impl Drop for Inputs {
    fn drop(&mut self) {
        if let Some(ctx) = &self.ctx {
            ctx.data_mut(|data| {
                for &id in &self.ids {
                    data.remove::<egui::text_edit::TextEditState>(id);
                }
            });
        }
    }
}

fn page_range(ui: &mut Ui, page: &mut usize, len: usize) -> std::ops::Range<usize> {
    const PER_PAGE: usize = 16;
    let pages = len.div_ceil(PER_PAGE).max(1);
    *page = (*page).min(pages - 1);
    if pages > 1 {
        ui.horizontal_wrapped(|ui| {
            if ui.add_enabled(*page > 0, Button::new("上一页")).clicked() {
                *page -= 1;
            }
            ui.label(format!("{} / {pages}", *page + 1));
            if ui
                .add_enabled(*page + 1 < pages, Button::new("下一页"))
                .clicked()
            {
                *page += 1;
            }
        });
    }
    *page * PER_PAGE..((*page + 1) * PER_PAGE).min(len)
}

impl Workbench {
    pub(super) fn ui(
        &mut self,
        ui: &mut Ui,
        site: Option<&str>,
        preview: bool,
    ) -> Result<(Action, bool), String> {
        let mut action = Action::None;
        let mut changed = false;
        ui.horizontal_wrapped(|ui| {
            if let Some(site) = site {
                ui.label(RichText::new(site).color(accent(ui)).strong());
                if ui.button("刷新选题").clicked() {
                    action = Action::Refresh;
                }
            } else if preview {
                ui.label("合成预览仅支持本机整理，不会连接站点。");
            } else {
                ui.label("可先在本机整理，登录工作室后才能读取和保存。");
                if ui.button("登录站点").clicked() {
                    action = Action::Login;
                }
            }
        });
        let key = self.edit.as_ref().map(|e| e.key);
        let loaded = self.rows.is_some();
        let result = ui
            .push_id(self.scope, |ui| {
                crate::scroll::vertical()
                    .auto_shrink([false, false])
                    .id_salt(("repo-topics", self.tab, self.page, key))
                    .show(ui, |ui| -> Result<(), String> {
                        ui.spacing_mut().item_spacing.y = 9.;
                        if let Some(hold) = self.recovery.as_mut() {
                            let mut restore = false;
                            let mut forget = false;
                            card(ui, |ui| {
                                heading(ui, "本次选题输入已暂存");
                                ui.label("只在本次运行中保留改过的字段。退出登录、登录其他站点或停用博客会清除这些输入。");
                                if loaded && site == Some(hold.site.as_str()) {
                                    ui.label("已重新取得权限。请核对输入和最新选题，恢复操作不会保存到站点。");
                                } else {
                                    ui.label("请用原站点的授权刷新选题，核对后再恢复。");
                                }
                                ui.horizontal_wrapped(|ui| {
                                    if hold.discard {
                                        forget = ui.button("确认清除暂存输入").clicked();
                                        if ui.button("取消").clicked() { hold.discard = false; }
                                    } else {
                                        restore = primary(ui, "恢复并核对", loaded && site == Some(hold.site.as_str()));
                                        hold.discard = ui.button("放弃暂存输入").clicked();
                                    }
                                });
                            });
                            if restore {
                                self.restore(site.ok_or("请先登录原工作室。")?)?;
                            } else if forget {
                                self.recovery = None;
                            }
                            changed = restore || forget;
                            return Ok(());
                        }
                        if let Some(edit) = self.edit.as_mut() {
                            let mut discard = false;
                            let edit_action = ui
                                .push_id(edit.key, |ui| {
                                    editor(ui, edit, site, loaded, &mut discard)
                                })
                                .inner?;
                            if discard {
                                self.edit = None;
                                changed = true;
                            }
                            if !matches!(edit_action, Action::None) {
                                action = edit_action;
                            }
                            return Ok(());
                        }
                        let old_tab = self.tab;
                        let next = self
                            .rows
                            .iter()
                            .flatten()
                            .filter(|row| row.fields.selected)
                            .count();
                        ui.horizontal_wrapped(|ui| {
                            ui.selectable_value(&mut self.tab, Tab::All, "全部");
                            ui.selectable_value(
                                &mut self.tab,
                                Tab::Next,
                                if loaded {
                                    format!("下期 · {next}")
                                } else {
                                    "下期".into()
                                },
                            );
                            ui.selectable_value(&mut self.tab, Tab::Published, "往期提及");
                            ui.selectable_value(&mut self.tab, Tab::Archived, "归档");
                            ui.selectable_value(&mut self.tab, Tab::Add, "＋ 手动添加");
                            ui.selectable_value(&mut self.tab, Tab::Radar, "粘贴雷达");
                        });
                        if old_tab != self.tab {
                            self.page = 0;
                            changed = true;
                        }
                        match self.tab {
                            Tab::Add => card(ui, |ui| -> Result<(), String> {
                                heading(ui, "添加一个 GitHub 仓库");
                                let label = ui.label("仓库名或 HTTPS 地址");
                                ui.add(
                                    crate::desktop_ui::field(&mut self.manual)
                                        .id_salt("manual")
                                        .hint_text("Owner/Repo")
                                        .desired_width(f32::INFINITY),
                                )
                                .labelled_by(label.id);
                                ui.small(
                                    "只带入仓库名，链接参数不会保存。已收录的仓库会打开原选题。",
                                );
                                if primary(ui, "打开选题", !self.manual.trim().is_empty()) {
                                    let name = input::repo(&self.manual)
                                        .ok_or("请填写 owner/name 或 GitHub 仓库的 HTTPS 地址。")?
                                        .to_owned();
                                    self.pick(name, Source::Manual)?;
                                    changed = true;
                                }
                                Ok(())
                            })?,
                            Tab::Radar => {
                                if let Some(repo) = self.radar_view(ui)? {
                                    self.pick(repo, Source::Radar)?;
                                    changed = true;
                                }
                            }
                            _ => {
                                if let Some((repo, source)) = self.list_view(ui, site.is_some()) {
                                    self.pick(repo, source)?;
                                    changed = true;
                                }
                            }
                        }
                        ui.add_space(14.);
                        Ok(())
                    })
                    .inner
            })
            .inner;
        result?;
        Ok((action, changed))
    }

    fn radar_view(&mut self, ui: &mut Ui) -> Result<Option<String>, String> {
        let mut pick = None;
        card(ui, |ui| -> Result<(), String> {
            heading(ui, "从项目雷达中挑选");
            let label = ui.label("粘贴含 GitHub 链接的雷达正文，或每行一个 owner/name。");
            if ui
                .add(
                    crate::desktop_ui::editor(&mut self.radar)
                        .id_salt("radar")
                        .desired_width(f32::INFINITY)
                        .desired_rows(5)
                        .char_limit(65_536)
                        .hint_text("在此粘贴，原文只在本机解析"),
                )
                .labelled_by(label.id)
                .changed()
            {
                self.candidates.clear();
                self.page = 0;
            }
            ui.small("最多 65,536 字。仅保存逐个选中并确认的仓库，原文不会发送到工作室。");
            if primary(ui, "本机提取", !self.radar.trim().is_empty()) {
                self.candidates = input::radar(&self.radar);
                if self.candidates.is_empty() {
                    return Err("没有识别到仓库。请检查 GitHub 链接或每行填写一个仓库名。".into());
                }
                self.radar.clear();
                self.page = 0;
            }
            if !self.candidates.is_empty() {
                ui.horizontal_wrapped(|ui| {
                    ui.label(format!("{} 个仓库，已去重", self.candidates.len()));
                    if ui.button("清空候选").clicked() {
                        self.candidates.clear();
                    }
                });
                let range = page_range(ui, &mut self.page, self.candidates.len());
                for repo in &self.candidates[range] {
                    let known = self
                        .rows
                        .iter()
                        .flatten()
                        .any(|r| r.repo.eq_ignore_ascii_case(repo));
                    ui.horizontal_wrapped(|ui| {
                        if ui.button(if known { "查看已有" } else { "选取" }).clicked() {
                            pick = Some(repo.clone());
                        }
                        ui.label(repo);
                    });
                }
            }
            Ok(())
        })?;
        Ok(pick)
    }

    fn list_view(&mut self, ui: &mut Ui, logged_in: bool) -> Option<(String, Source)> {
        let Some(rows) = &self.rows else {
            card(ui, |ui| {
                heading(ui, "把想试的项目留给下期");
                ui.label("从兴趣馆的 GitHub 收藏详情带入一个仓库，或选择手动添加、粘贴雷达。");
                if logged_in {
                    ui.small("尚未读取站点选题，请刷新后再保存。");
                }
            });
            return None;
        };
        if ui
            .add(
                crate::desktop_ui::field(&mut self.query)
                    .id_salt("filter")
                    .hint_text("搜索仓库、标签或推荐语")
                    .desired_width(f32::INFINITY),
            )
            .changed()
        {
            self.page = 0;
        }
        let q = self.query.trim().to_lowercase();
        let shown: Vec<_> = rows
            .iter()
            .filter(|row| {
                let in_tab = match self.tab {
                    Tab::Next => row.fields.selected,
                    Tab::Published => !row.published_in.is_empty(),
                    Tab::Archived => row.fields.stage == Stage::Archived,
                    _ => true,
                };
                in_tab
                    && (q.is_empty()
                        || [&row.repo, &row.fields.tag, &row.fields.summary]
                            .iter()
                            .any(|s| s.to_lowercase().contains(&q)))
            })
            .collect();
        if shown.is_empty() {
            ui.label(match self.tab {
                Tab::Next if q.is_empty() => "下期还没有项目。打开选题，勾选「加入下期」并保存。",
                Tab::All if q.is_empty() => {
                    "还没有选题。可以从 GitHub 收藏、项目雷达或仓库链接开始。"
                }
                _ => "未找到符合条件的选题。",
            });
        } else if self.tab == Tab::Next {
            ui.small("在这里整理下期名单。请到网页工作室组装草稿并审核发布。");
        }
        let range = page_range(ui, &mut self.page, shown.len());
        let mut picked = None;
        for row in &shown[range] {
            ui.push_id(row.id, |ui| {
                card(ui, |ui| {
                    if ui
                        .add(
                            Button::new(
                                RichText::new(&row.repo)
                                    .strong()
                                    .size(18.)
                                    .color(accent(ui)),
                            )
                            .frame(false)
                            .wrap(),
                        )
                        .clicked()
                    {
                        picked = Some((row.repo.clone(), row.source));
                    }
                    status(ui, &row.fields);
                    if !row.fields.summary.is_empty() {
                        ui.label(&row.fields.summary);
                    }
                    ui.horizontal_wrapped(|ui| {
                        if ui.link("查看与编辑").clicked() {
                            picked = Some((row.repo.clone(), row.source));
                        }
                        ui.small(row.source.label());
                        ui.small(row.date_label());
                        ui.small(format!(
                            "往期 {} 篇 · 草稿 {} 篇",
                            row.published_in.len(),
                            row.drafts.len()
                        ));
                        ui.small(
                            row.updated_at
                                .with_timezone(&Local)
                                .format("更新 %Y-%m-%d")
                                .to_string(),
                        );
                    });
                    if self.tab == Tab::Published {
                        mentions(ui, row);
                    }
                })
            });
        }
        picked
    }
}

fn status(ui: &mut Ui, fields: &Fields) {
    ui.horizontal_wrapped(|ui| {
        ui.label(fields.stage.label());
        if fields.selected {
            ui.colored_label(accent(ui), "已选下期");
        }
        if fields.tried && fields.stage != Stage::Tried {
            ui.small("已试用");
        }
        if let Some(score) = fields.score {
            ui.small(format!("{score} 分"));
        }
        if !fields.tag.is_empty() {
            ui.small(format!("#{}", fields.tag));
        }
    });
}

fn mentions(ui: &mut Ui, row: &Topic) {
    if row.published_in.is_empty() && row.drafts.is_empty() {
        ui.small("尚无往期提及或相关草稿");
    }
    for article in &row.published_in {
        ui.label(format!("往期 · {}", article.title));
        ui.small(&article.path);
    }
    for draft in &row.drafts {
        ui.label(format!("草稿 · {}", draft.title));
    }
}

fn field(
    ui: &mut Ui,
    inputs: &mut Inputs,
    title: &str,
    value: &mut String,
    max: usize,
    lines: usize,
) {
    let label = ui.label(format!("{title}  ·  {} / {max}", value.chars().count()));
    let widget = if lines > 1 {
        crate::desktop_ui::editor(value).desired_rows(lines)
    } else {
        crate::desktop_ui::field(value)
    };
    let id = ui
        .add(widget.id_salt(title).desired_width(f32::INFINITY))
        .labelled_by(label.id)
        .id;
    if !inputs.ids.contains(&id) {
        inputs.ctx = Some(ui.ctx().clone());
        inputs.ids.push(id);
    }
}

fn editor(
    ui: &mut Ui,
    edit: &mut Edit,
    site: Option<&str>,
    loaded: bool,
    discard: &mut bool,
) -> Result<Action, String> {
    let mut action = Action::None;
    card(ui, |ui| {
        heading(ui, &edit.repo);
        ui.horizontal_wrapped(|ui| {
            ui.label(edit.source.label());
            if let Some(row) = &edit.original {
                ui.small(format!("第 {} 版", row.version));
                ui.small(row.date_label());
            } else {
                ui.small("待新增");
            }
            if edit.dirty() {
                ui.colored_label(accent(ui), "未保存");
            }
        });
        if let Some(row) = &edit.original {
            mentions(ui, row);
        }
        if edit.source == Source::Stars {
            ui.small("收藏详情只带入仓库名。本机收藏、专题和备注不会随选题上传。");
        }
    });
    if edit.discard {
        card(ui, |ui| {
            ui.label("放弃这次选题修改？未提交的内容不会保存在本机。");
            ui.horizontal_wrapped(|ui| {
                if ui.button("继续编辑").clicked() {
                    edit.discard = false;
                }
                *discard = ui.button("放弃修改").clicked();
            });
        });
        return Ok(action);
    }
    if let Some(latest) = &edit.compare {
        let mut resolve = None;
        let rule = edit.merge_warning();
        card(ui, |ui| {
            heading(ui, &format!("站点已有第 {} 版", latest.version));
            ui.small(latest.date_label());
            status(ui, &latest.fields);
            for (label, text) in [
                ("推荐语", &latest.fields.summary),
                ("私密笔记", &latest.fields.note),
                ("参考链接", &latest.fields.reference_url),
                ("配图链接", &latest.fields.image_url),
            ] {
                ui.label(format!(
                    "{label} · {}",
                    if text.is_empty() { "未填写" } else { text }
                ));
            }
            mentions(ui, latest);
            ui.label("请和下方的本次修改对照。可沿用改过的字段，其他字段以站点为准。选择后仍需确认保存。");
            if let Some(warning) = rule {
                ui.colored_label(ui.visuals().warn_fg_color, warning);
            }
            ui.horizontal_wrapped(|ui| {
                if ui
                    .button(if rule.is_some() {
                        "按阶段规则合并其余改动"
                    } else {
                        "保留我的改动"
                    })
                    .clicked()
                {
                    resolve = Some(true);
                }
                if ui.button("放弃改动，用站点版").clicked() {
                    resolve = Some(false);
                }
            });
        });
        if let Some(keep) = resolve {
            edit.resolve(keep)?;
        }
    }
    if let Some(warning) = edit.rule_notice {
        ui.colored_label(ui.visuals().warn_fg_color, warning);
    }
    if edit.must_refresh {
        ui.label(
            "已保留编辑内容。请先刷新选题核对，若原记录已移除或被替换，请自行保留修改后再返回。",
        );
    }
    card(ui, |ui| {
        ui.add_enabled_ui(!edit.confirm, |ui| {
            let f = &mut edit.fields;
            ui.horizontal_wrapped(|ui| {
                for stage in Stage::ALL {
                    if ui
                        .selectable_value(&mut f.stage, stage, stage.label())
                        .clicked()
                    {
                        f.apply_stage();
                        edit.rule_notice = None;
                    }
                }
            });
            ui.horizontal_wrapped(|ui| {
                ui.add_enabled(
                    f.stage != Stage::Archived,
                    egui::Checkbox::new(&mut f.selected, "加入下期"),
                )
                .on_disabled_hover_text("已归档项目会移出下期。");
                ui.add_enabled(
                    f.stage != Stage::Tried,
                    egui::Checkbox::new(&mut f.tried, "试用过"),
                );
            });
            ui.horizontal_wrapped(|ui| {
                ui.label("评分");
                ui.selectable_value(&mut f.score, None, "未评");
                for n in 1..=10 {
                    ui.selectable_value(&mut f.score, Some(n), n.to_string());
                }
            });
            field(
                ui,
                &mut edit.inputs,
                "标签（一个关键词）",
                &mut f.tag,
                30,
                1,
            );
            field(ui, &mut edit.inputs, "公开推荐语", &mut f.summary, 600, 3);
            field(ui, &mut edit.inputs, "私密笔记", &mut f.note, 2_000, 4);
            ui.small("私密笔记会保存到当前工作室，组装文章时不进入正文。");
            field(
                ui,
                &mut edit.inputs,
                "参考链接",
                &mut f.reference_url,
                500,
                1,
            );
            field(ui, &mut edit.inputs, "配图链接", &mut f.image_url, 500, 1);
            ui.small("仅填写公开的 HTTPS 地址。桌面端不会访问这些链接。");
        });
        let normalized = edit.fields.normalized();
        let valid = normalized.validate();
        if let Err(error) = valid {
            ui.colored_label(ui.visuals().error_fg_color, error);
        }
        if let Some(site) = site.filter(|_| edit.confirm) {
            ui.label(format!(
                "将 {} 的修改保存到 {site}，包括填写的私密笔记。不会发布文章。",
                edit.repo
            ));
            ui.horizontal_wrapped(|ui| {
                if primary(ui, "确认保存", true) {
                    action = Action::Save;
                }
                if ui.button("继续编辑").clicked() {
                    edit.confirm = false;
                }
            });
        } else {
            ui.horizontal_wrapped(|ui| {
                if site.is_none() {
                    ui.small("登录后可保存。");
                } else if !loaded || edit.must_refresh {
                    if ui.button("刷新选题核对").clicked() {
                        action = Action::Refresh;
                    }
                } else if primary(
                    ui,
                    "保存到工作室",
                    valid.is_ok()
                        && edit.compare.is_none()
                        && edit
                            .original
                            .as_ref()
                            .is_none_or(|row| row.fields != normalized),
                ) {
                    edit.confirm = true;
                }
                if ui.button("取消编辑").clicked() {
                    action = Action::Back;
                }
            });
        }
    });
    Ok(action)
}
