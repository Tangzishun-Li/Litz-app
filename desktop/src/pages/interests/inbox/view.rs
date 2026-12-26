use super::super::views::page_range;
use super::*;
use egui::{vec2, Button, Color32, FontId, Frame, Rect, Stroke, TextEdit};

const NAVY: Color32 = Color32::from_rgb(24, 40, 60);
const MINT: Color32 = Color32::from_rgb(133, 222, 198);

fn muted(ui: &Ui) -> Color32 {
    if ui.visuals().dark_mode {
        Color32::from_rgb(174, 195, 210)
    } else {
        Color32::from_rgb(84, 105, 126)
    }
}

fn primary(ui: &mut Ui, label: &str, enabled: bool) -> bool {
    let (bg, fg) = if ui.visuals().dark_mode {
        (MINT, NAVY)
    } else {
        (ui.visuals().hyperlink_color, Color32::WHITE)
    };
    ui.add_enabled(
        enabled,
        Button::new(RichText::new(label).strong().color(fg))
            .min_size(vec2(82., 36.))
            .fill(bg)
            .corner_radius(10),
    )
    .clicked()
}

fn when(stamp: i64) -> String {
    chrono::DateTime::from_timestamp_millis(stamp)
        .filter(|_| stamp > 0)
        .map(|t| t.with_timezone(&Local).format("%m-%d %H:%M").to_string())
        .unwrap_or_default()
}

fn number(value: Option<(u64, bool)>) -> String {
    match value {
        Some((0, true)) | None => "—".into(),
        Some((n, true)) => format!("{n}+"),
        Some((n, false)) => n.to_string(),
    }
}

fn metric_icon(ui: &Ui, section: Section, rect: Rect, ink: Color32) {
    let draw = ui.painter_at(rect);
    let center = rect.right_top() + vec2(-27., 26.);
    let at = |x, y| center + vec2(x, y);
    let stroke = Stroke::new(1.8_f32, ink);
    match section {
        Section::Projects => {
            for p in [at(-6., -7.), at(-6., 7.), at(6., 7.)] {
                draw.circle_stroke(p, 2.2, stroke);
            }
            draw.line_segment([at(-6., -5.), at(-6., 5.)], stroke);
            draw.line(
                vec![at(6., 5.), at(6., -4.), at(4., -6.), at(0., -6.)],
                stroke,
            );
            draw.line(vec![at(2.5, -9.), at(-0.5, -6.), at(2.5, -3.)], stroke);
        }
        Section::Updates => {
            draw.line_segment([at(0., -8.), at(0., 5.)], stroke);
            draw.line(vec![at(-6., -2.), at(0., -8.), at(6., -2.)], stroke);
            draw.line_segment([at(-8., 9.), at(8., 9.)], stroke);
        }
        Section::Mentions => {
            draw.text(
                center,
                egui::Align2::CENTER_CENTER,
                "@",
                FontId::proportional(23.),
                ink,
            );
        }
        _ => {
            draw.rect_stroke(
                Rect::from_center_size(center, vec2(20., 15.)),
                3.,
                stroke,
                egui::StrokeKind::Inside,
            );
            draw.line(vec![at(-9., -5.), at(0., 1.), at(9., -5.)], stroke);
        }
    }
}

fn metric(ui: &mut Ui, section: Section, label: &str, count: &str, selected: bool) -> bool {
    let dark = ui.visuals().dark_mode;
    let (pastel, mark) = match section {
        Section::Projects => ([222, 239, 254], [43, 100, 163]),
        Section::Updates => ([215, 245, 235], [16, 121, 105]),
        Section::Mentions => ([254, 235, 223], [167, 75, 39]),
        _ => ([237, 233, 252], [99, 73, 167]),
    };
    let pastel = Color32::from_rgb(pastel[0], pastel[1], pastel[2]);
    let mark = Color32::from_rgb(mark[0], mark[1], mark[2]);
    let (bg, fg, icon) = match (selected, dark) {
        (true, false) => (NAVY, Color32::WHITE, MINT),
        (true, true) => (MINT, NAVY, NAVY),
        (false, false) => (pastel, NAVY, mark),
        (false, true) => (
            ui.visuals().window_fill().lerp_to_gamma(mark, 0.32),
            ui.visuals().text_color(),
            pastel,
        ),
    };
    let width = ui.available_width();
    let response = ui.add(
        Button::new("")
            .min_size(vec2(width, 88.))
            .fill(bg)
            .corner_radius(14),
    );
    response.widget_info(|| {
        egui::WidgetInfo::labeled(
            egui::WidgetType::Button,
            ui.is_enabled(),
            format!("{label} {count}"),
        )
    });
    let r = response.rect;
    let draw = ui.painter_at(r);
    draw.text(
        r.left_top() + vec2(15., 15.),
        egui::Align2::LEFT_TOP,
        label,
        FontId::proportional(16.),
        fg,
    );
    draw.text(
        r.left_bottom() + vec2(15., -11.),
        egui::Align2::LEFT_BOTTOM,
        count,
        FontId::proportional(if count.len() >= 7 { 22. } else { 29. }),
        fg,
    );
    if width >= 136. {
        metric_icon(ui, section, r, icon);
    }
    response
        .on_hover_cursor(egui::CursorIcon::PointingHand)
        .clicked()
}

// A zero width denotes the title column, which takes the remaining space.
fn columns(ui: &mut Ui, widths: &[f32], mut paint: impl FnMut(&mut Ui, usize)) {
    let flexible = ui.available_width()
        - widths.iter().sum::<f32>()
        - ui.spacing().item_spacing.x * (widths.len() - 1) as f32;
    ui.horizontal(|ui| {
        for (index, &width) in widths.iter().enumerate() {
            let w = if width == 0. { flexible.max(1.) } else { width };
            ui.allocate_ui_with_layout(
                vec2(w, 32.),
                egui::Layout::left_to_right(egui::Align::Center),
                |ui| {
                    ui.set_width(w);
                    ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Truncate);
                    paint(ui, index);
                },
            );
        }
    });
}

fn link(ui: &mut Ui, preview: bool, text: &str, url: &str) {
    if preview {
        ui.label(text);
    } else {
        ui.hyperlink_to(text, url).on_hover_text(text);
    }
}

fn project_row(
    ui: &mut Ui,
    item: &Item,
    pulls: Option<&Pulls>,
    updates: bool,
    preview: bool,
    action: &mut Option<Action>,
) {
    let base = format!("https://github.com/{}", item.title);
    let mut paint = |ui: &mut Ui, col: usize| match col {
        0 => {
            ui.label(RichText::new(&item.title).size(17.).strong())
                .on_hover_text(&item.title);
        }
        1 if updates => {
            if let Some(r) = &item.release {
                let title = if r.label.is_empty() || r.label == r.tag {
                    "查看发布说明"
                } else {
                    &r.label
                };
                link(ui, preview, title, &format!("{base}/releases"));
            }
        }
        1 => {
            if let Some(pr) = pulls.and_then(|p| p.latest.as_ref()) {
                link(
                    ui,
                    preview,
                    &format!("#{}  {}", pr.number, pr.title),
                    &format!("{base}/pull/{}", pr.number),
                );
            } else {
                ui.label(
                    RichText::new(if pulls.is_some() {
                        "没有开放的 PR"
                    } else {
                        "等待刷新"
                    })
                    .color(muted(ui)),
                );
            }
        }
        2 if !updates => {
            let count = number(pulls.map(|p| (p.count, p.partial)));
            link(
                ui,
                preview,
                &format!("PR  {count}"),
                &format!("{base}/pulls"),
            );
        }
        3 => {
            if let Some(r) = &item.release {
                let text = if item.fresh() {
                    format!("新版本  {}", r.tag)
                } else {
                    r.tag.clone()
                };
                link(ui, preview, &text, &format!("{base}/releases"));
            } else {
                ui.label(RichText::new("暂无正式版记录").color(muted(ui)));
            }
        }
        4 => {
            if let Some(date) = item.release.as_ref().and_then(|r| r.day) {
                ui.label(RichText::new(date.to_string()).color(muted(ui)));
            }
        }
        5 if item.fresh() => {
            if ui.button("标为已读").clicked() {
                *action = Some(Action::Seen(item.key.clone()));
            }
        }
        _ => {}
    };
    if ui.available_width() >= 860. {
        let repo = (ui.available_width() * 0.22).clamp(180., 320.);
        columns(
            ui,
            &[repo, 0., if updates { 1. } else { 90. }, 154., 110., 102.],
            paint,
        );
    } else {
        paint(ui, 0);
        paint(ui, 1);
        ui.horizontal_wrapped(|ui| {
            for col in 2..6 {
                paint(ui, col);
            }
        });
    }
}

fn notice_row(ui: &mut Ui, n: &github::Notice, preview: bool) {
    let paint = |ui: &mut Ui, col: usize| match col {
        0 => {
            Frame::new()
                .fill(ui.visuals().selection.bg_fill)
                .inner_margin(egui::Margin::symmetric(9, 4))
                .corner_radius(8)
                .show(ui, |ui| {
                    ui.label(
                        RichText::new(n.label())
                            .color(ui.visuals().hyperlink_color)
                            .size(14.)
                            .strong(),
                    );
                });
        }
        1 => {
            ui.label(RichText::new(&n.repo).strong())
                .on_hover_text(&n.repo);
        }
        2 => {
            let category = match n.kind {
                github::Kind::Pull => "PR",
                github::Kind::Issue => "Issue",
                github::Kind::Release => "发布",
                github::Kind::Other => "动态",
            };
            ui.label(RichText::new(category).color(muted(ui)));
        }
        3 => link(ui, preview, &n.title, &n.link),
        _ => {
            ui.label(RichText::new(when(n.updated)).color(muted(ui)));
        }
    };
    if ui.available_width() >= 730. {
        let repo = (ui.available_width() * 0.21).clamp(158., 318.);
        columns(ui, &[104., repo, 60., 0., 112.], paint);
    } else {
        ui.horizontal_wrapped(|ui| {
            paint(ui, 0);
            paint(ui, 1);
            paint(ui, 2);
        });
        paint(ui, 3);
        paint(ui, 4);
    }
}

enum Action {
    Toggle(String),
    Seen(String),
    Add(Source),
    Disconnect,
    Auto(bool),
}

impl Board {
    fn metrics(&mut self, ui: &mut Ui, space: &Space) {
        let updates = self
            .repos
            .iter()
            .filter(|r| space.rows.get(&r.key).is_some_and(Item::fresh))
            .count();
        let versions = self
            .repos
            .iter()
            .any(|r| space.rows.get(&r.key).is_some_and(|i| i.release.is_some()));
        let mail_count = |section: Section| {
            self.mail.as_ref().map(|mail| {
                (
                    mail.rows.iter().filter(|n| section.accepts(n)).count() as u64,
                    mail.partial,
                )
            })
        };
        let cards = [
            (Section::Projects, "开放 PR", self.total()),
            (
                Section::Updates,
                "项目升级",
                versions.then_some((updates as u64, false)),
            ),
            (Section::Mentions, "提到我", mail_count(Section::Mentions)),
            (Section::Unread, "未读通知", mail_count(Section::Unread)),
        ];
        let columns = if ui.available_width() >= 680. {
            4
        } else if ui.available_width() >= 258. {
            2
        } else {
            1
        };
        for row in cards.chunks(columns) {
            ui.columns(columns, |cols| {
                for (column, &(section, label, count)) in cols.iter_mut().zip(row) {
                    let active = self.pane == Pane::Feed
                        && (self.section == section
                            || (section == Section::Unread
                                && self.section.personal()
                                && self.section != Section::Mentions));
                    if metric(column, section, label, &number(count), active) {
                        let pane = if section.personal() && self.auth.is_none() {
                            Pane::Account
                        } else if !section.personal() && self.repos.is_empty() {
                            Pane::Manage
                        } else {
                            Pane::Feed
                        };
                        self.open(pane, section);
                    }
                }
            });
        }
    }

    fn account(&mut self, ui: &mut Ui, preview: bool, action: &mut Option<Action>) {
        if let Some(auth) = &self.auth {
            ui.label(
                RichText::new(format!("已连接  @{}", auth.account.login))
                    .size(18.)
                    .strong(),
            );
            ui.label(if auth.remember {
                "连接已在本机加密保存。个人通知仅在本次运行中显示。"
            } else {
                "仅本次连接。退出或切换收藏空间后需重新连接。"
            });
            ui.horizontal_wrapped(|ui| {
                if ui.button("返回动态").clicked() {
                    self.open(Pane::Feed, Section::Unread);
                }
                if ui.button("断开并清除本机连接").clicked() {
                    *action = Some(Action::Disconnect);
                }
            });
        } else {
            ui.label(RichText::new("连接 GitHub 收件箱").size(19.).strong());
            ui.label("查看未读 PR、审查请求和 @ 提及。公开项目的 PR 总数和正式版本无需连接。");
            ui.horizontal_wrapped(|ui| {
                if !preview {
                    ui.hyperlink_to("创建经典令牌", "https://github.com/settings/tokens/new?scopes=notifications&description=Litz");
                }
                ui.label("使用个人访问令牌（classic），仅勾选 notifications。");
            });
            let mut field = TextEdit::singleline(&mut *self.draft.token)
                .password(true)
                .id_salt("github-notification-credential")
                .hint_text("在此粘贴令牌")
                .char_limit(512)
                .desired_width(780.)
                .min_size(vec2(0., 48.))
                .vertical_align(egui::Align::Center)
                .margin(egui::Margin::symmetric(14, 10))
                .show(ui);
            field.state.clear_undoer();
            field.state.store(ui.ctx(), field.response.id);
            ui.checkbox(
                &mut self.draft.remember,
                "在本机为当前收藏空间记住连接（加密保存）",
            );
            ui.label(
                RichText::new("只向 GitHub 读取账号与未读通知。不会修改已读状态、订阅或邮件偏好。")
                    .color(muted(ui)),
            );
            ui.horizontal_wrapped(|ui| {
                let ready = !preview
                    && self.private.is_none()
                    && self.can_poll()
                    && !self.draft.token.trim().is_empty();
                if primary(ui, "连接并读取", ready) {
                    let mut draft = std::mem::take(&mut self.draft);
                    draft.token = Zeroizing::new(draft.token.trim().to_owned());
                    self.read_mail(draft);
                }
                if ui.button("取消").clicked() {
                    self.private = None;
                    self.open(Pane::Feed, Section::Projects);
                }
            });
        }
        if !preview {
            ui.hyperlink_to(
                "在 GitHub 调整邮件和站内通知",
                "https://github.com/settings/notifications",
            );
        }
    }

    fn search(&mut self, ui: &mut Ui, hint: &str) {
        if ui
            .add(
                TextEdit::singleline(&mut self.filter)
                    .hint_text(hint)
                    .desired_width(f32::INFINITY)
                    .margin(egui::Margin::symmetric(12, 9)),
            )
            .changed()
        {
            self.page = 0;
        }
    }

    fn manage(&mut self, ui: &mut Ui, space: &Space, action: &mut Option<Action>) {
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("从收藏中订阅").strong().size(18.));
            ui.label("最多 12 个项目，仅影响本机。首次检查记录当前正式版。");
            if ui.button("粘贴仓库").clicked() {
                *action = Some(Action::Add(Source::Local));
            }
            if ui.button("导入 Stars").clicked() {
                *action = Some(Action::Add(Source::Github));
            }
            if primary(ui, "完成", true) {
                self.open(Pane::Feed, Section::Projects);
            }
        });
        self.search(ui, "搜索收藏里的 GitHub 仓库");
        let query = self.filter.trim().to_lowercase();
        let mut rows: Vec<_> = space
            .rows
            .values()
            .filter(|i| i.origin == Origin::Github && i.matches(&query, ""))
            .collect();
        rows.sort_by_key(|i| !i.watch);
        let watched = space.rows.values().filter(|i| i.watch).count();
        if rows.is_empty() {
            ui.label("暂无匹配的仓库，可以粘贴仓库地址或导入公开 Stars。");
        }
        for row in &rows[page_range(ui, &mut self.page, rows.len(), 6)] {
            ui.horizontal_wrapped(|ui| {
                let mut selected = row.watch;
                let enabled =
                    selected || (!row.missing && watched < 12 && import::repo_valid(&row.title));
                if ui
                    .add_enabled(enabled, egui::Checkbox::new(&mut selected, &row.title))
                    .changed()
                {
                    *action = Some(Action::Toggle(row.key.clone()));
                }
                if row.missing {
                    ui.label("暂不可见");
                } else if !row.language.is_empty() {
                    ui.label(RichText::new(&row.language).color(muted(ui)));
                }
            });
        }
    }

    fn projects(
        &mut self,
        ui: &mut Ui,
        space: &Space,
        history: &History,
        preview: bool,
        action: &mut Option<Action>,
    ) {
        let updates = self.section == Section::Updates;
        let mut rows = self
            .repos
            .iter()
            .filter_map(|r| space.rows.get(&r.key))
            .filter(|i| !updates || i.fresh())
            .collect::<Vec<_>>();
        rows.sort_by_key(|i| {
            std::cmp::Reverse((
                i.fresh(),
                i.release.as_ref().and_then(|r| r.day),
                self.pulls
                    .get(&i.key)
                    .and_then(|p| p.latest.as_ref())
                    .map(|p| p.updated),
            ))
        });
        if rows.is_empty() {
            let has_repos = !self.repos.is_empty();
            ui.horizontal_wrapped(|ui| {
                if has_repos {
                    ui.label("暂无未读的正式版更新。首次检查记录当前版本。");
                    if ui.button("查看全部订阅").clicked() {
                        self.open(Pane::Feed, Section::Projects);
                    }
                } else {
                    ui.label("从收藏中选择仓库，查看开放 PR 和正式版本。");
                    if primary(ui, "选择仓库", true) {
                        self.open(Pane::Manage, Section::Projects);
                    }
                }
            });
            return;
        }
        let mut topics = BTreeSet::new();
        for row in &rows {
            topics.extend(
                row.topics
                    .iter()
                    .chain(&row.folders)
                    .chain(history.themes.get(&row.key)),
            );
        }
        if topics.len() <= 1 || !topics.contains(&self.filter) {
            self.filter.clear();
        }
        ui.horizontal_wrapped(|ui| {
            ui.label(
                RichText::new(if updates {
                    "新发布的正式版"
                } else {
                    "订阅项目"
                })
                .size(17.)
                .strong(),
            );
            if topics.len() > 1 {
                let name = if self.filter.is_empty() {
                    "全部分类".to_owned()
                } else {
                    limit(&self.filter, 12)
                };
                egui::ComboBox::from_id_salt("subscriptions-topic")
                    .selected_text(name)
                    .show_ui(ui, |ui| {
                        if ui
                            .selectable_value(&mut self.filter, String::new(), "全部分类")
                            .changed()
                        {
                            self.page = 0;
                        }
                        for topic in topics {
                            if ui
                                .selectable_value(&mut self.filter, topic.clone(), limit(topic, 24))
                                .changed()
                            {
                                self.page = 0;
                            }
                        }
                    });
            }
            if !updates && ui.available_width() > 430. {
                ui.label(RichText::new("最近更新的开放 PR 与正式版本").color(muted(ui)));
            }
            if self.pulls.len() < self.repos.len() && self.public.is_none() {
                ui.label(RichText::new("点击刷新读取最新数据").color(ui.visuals().hyperlink_color));
            }
            if let Some(time) = self.public_time {
                ui.label(RichText::new(format!("刷新于 {}", when(time))).color(muted(ui)));
            }
        });
        if !self.filter.is_empty() {
            rows.retain(|i| {
                i.topics.contains(&self.filter)
                    || i.folders.contains(&self.filter)
                    || history.themes.get(&i.key) == Some(&self.filter)
            });
        }
        ui.spacing_mut().item_spacing.y = 5.;
        for item in &rows[page_range(ui, &mut self.page, rows.len(), 3)] {
            ui.separator();
            ui.push_id(&item.key, |ui| {
                project_row(
                    ui,
                    item,
                    self.pulls.get(&item.key),
                    updates,
                    preview,
                    action,
                )
            });
        }
    }

    fn notices(&mut self, ui: &mut Ui, preview: bool) {
        if self.auth.is_none() {
            if primary(ui, "连接 GitHub", true) {
                self.open(Pane::Account, self.section);
            }
            return;
        }
        let Some(mail) = &self.mail else {
            ui.label("刷新后查看当前 GitHub 账号的未读通知。");
            return;
        };
        let mut selected = self.section;
        ui.horizontal_wrapped(|ui| {
            for (section, name) in [
                (Section::Unread, "全部"),
                (Section::Mentions, "提到我"),
                (Section::Teams, "提到团队"),
                (Section::Reviews, "审查请求"),
                (Section::Pulls, "PR 通知"),
                (Section::Issues, "Issues"),
                (Section::Releases, "版本发布"),
                (Section::Other, "其他"),
            ] {
                let n = mail.rows.iter().filter(|n| section.accepts(n)).count();
                ui.selectable_value(&mut selected, section, format!("{name}  {n}"));
            }
        });
        if selected != self.section {
            self.section = selected;
            self.page = 0;
        }
        ui.horizontal_wrapped(|ui| {
            if let Some(time) = self.private_time {
                ui.label(RichText::new(format!("刷新于 {}", when(time))).color(muted(ui)));
            }
            ui.label(RichText::new("来自全部仓库的未读通知，分类可重叠").color(muted(ui)));
            if !preview {
                ui.hyperlink_to("打开 GitHub 收件箱", "https://github.com/notifications");
                ui.hyperlink_to("邮件设置", "https://github.com/settings/notifications");
            }
        });
        if mail.partial {
            ui.label("未读通知较多，分类只统计最近读取的 500 条以内。");
        }
        self.search(ui, "筛选仓库或通知标题");
        let Some(mail) = &self.mail else { return };
        let term = self.filter.trim().to_lowercase();
        let filtered = mail
            .rows
            .iter()
            .filter(|n| {
                self.section.accepts(n)
                    && (term.is_empty()
                        || n.repo.to_lowercase().contains(&term)
                        || n.title.to_lowercase().contains(&term))
            })
            .collect::<Vec<_>>();
        if filtered.is_empty() {
            ui.label("当前筛选下没有未读通知。");
        }
        ui.spacing_mut().item_spacing.y = 5.;
        for n in &filtered[page_range(ui, &mut self.page, filtered.len(), 5)] {
            ui.separator();
            ui.push_id(&n.id, |ui| notice_row(ui, n, preview));
        }
    }

    fn buttons(&mut self, ui: &mut Ui, preview: bool) {
        if self.busy() {
            ui.spinner();
            if ui.button("停止").clicked() {
                self.stop();
            }
        } else {
            let mail_only =
                self.section.personal() && self.auth.is_some() && self.pane == Pane::Feed;
            let ready = !preview
                && (!mail_only && !self.repos.is_empty() || self.auth.is_some() && self.can_poll());
            let label = if mail_only { "刷新通知" } else { "刷新" };
            if primary(ui, label, ready) {
                if !mail_only {
                    self.refresh_projects();
                }
                if let Some(auth) = &self.auth {
                    self.read_mail(auth.clone());
                }
            }
        }
        if ui
            .selectable_label(self.pane == Pane::Manage, "管理订阅")
            .clicked()
        {
            self.open(
                if self.pane == Pane::Manage {
                    Pane::Feed
                } else {
                    Pane::Manage
                },
                Section::Projects,
            );
        }
        let name = self.auth.as_ref().map_or_else(
            || "连接 GitHub".into(),
            |auth| format!("@{}", auth.account.login),
        );
        if ui
            .selectable_label(self.pane == Pane::Account, name)
            .clicked()
        {
            self.open(
                if self.pane == Pane::Account {
                    Pane::Feed
                } else {
                    Pane::Account
                },
                Section::Projects,
            );
        }
        if ui
            .button(if self.collapsed { "展开" } else { "收起" })
            .clicked()
        {
            if !self.collapsed {
                self.back();
                self.stop();
            }
            self.collapsed = !self.collapsed;
        }
    }

    fn panel(
        &mut self,
        ui: &mut Ui,
        space: &Space,
        history: &History,
        preview: bool,
    ) -> Option<Action> {
        let mut action = None;
        let wide = ui.available_width() >= 1020.;
        let configured = !self.repos.is_empty() || self.auth.is_some();
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("GitHub 动态").size(21.).strong());
            ui.label(RichText::new(format!("已订阅 {} 个仓库", self.repos.len())).color(muted(ui)));
            if configured && !self.collapsed {
                let mut auto = self.auto;
                if ui
                    .checkbox(&mut auto, "自动刷新")
                    .on_hover_text("仅在收藏页面板展开时刷新。公开项目每小时，个人通知每 5 分钟。")
                    .changed()
                {
                    action = Some(Action::Auto(auto));
                }
            }
            if wide {
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    self.buttons(ui, preview)
                });
            } else {
                self.buttons(ui, preview);
            }
        });
        if self.collapsed {
            return None;
        }
        if self.auth.is_some() && !self.can_poll() {
            if self.section.personal() {
                ui.label(RichText::new("刚刚读取过通知，稍后可再次刷新。").color(muted(ui)));
            }
            if let Some(t) = self.poll_after {
                ui.ctx()
                    .request_repaint_after(t.saturating_duration_since(Instant::now()));
            }
        }
        if !preview && self.auto && self.pane == Pane::Feed && configured && action.is_none() {
            let now = Instant::now();
            if !self.repos.is_empty() && self.next_auto.is_none_or(|t| t <= now) {
                self.refresh_projects();
            }
            if let Some(auth) = self
                .auth
                .as_ref()
                .filter(|_| !self.auth_paused && self.next_notice.is_none_or(|t| t <= now))
            {
                self.read_mail(auth.clone());
            }
            for time in [self.next_auto, self.next_notice]
                .into_iter()
                .flatten()
                .filter(|t| *t > now)
            {
                ui.ctx().request_repaint_after(time - now);
            }
        }
        if !self.public_error.is_empty() {
            ui.label(&self.public_error);
        }
        if !self.private_error.is_empty() {
            ui.label(&self.private_error);
        }
        if self.pane == Pane::Feed
            && (configured || space.rows.values().any(|i| i.origin == Origin::Github))
        {
            ui.add_space(4.);
            self.metrics(ui, space);
            ui.add_space(4.);
        } else {
            ui.separator();
        }
        match self.pane {
            Pane::Account => self.account(ui, preview, &mut action),
            Pane::Manage => self.manage(ui, space, &mut action),
            Pane::Feed if self.section.personal() => self.notices(ui, preview),
            Pane::Feed => self.projects(ui, space, history, preview, &mut action),
        }
        action
    }
}

impl Interests {
    pub(in crate::pages::interests) fn github_panel(
        &mut self,
        ui: &mut Ui,
        store: &mut Store,
    ) -> Result<(), String> {
        let compact = ui.available_width() < 560.;
        let action = Frame::new()
            .fill(ui.visuals().window_fill())
            .corner_radius(18)
            .inner_margin(if compact { 14 } else { 22 })
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                self.board
                    .panel(ui, self.atlas.active(), &self.history, self.preview_mode)
            })
            .inner;
        match action {
            Some(Action::Add(source)) => self.open_add(source),
            Some(Action::Disconnect) => self.board.disconnect(store, &self.atlas.current)?,
            Some(Action::Auto(auto)) => {
                store.install(|s| s.put(&auto_key(&self.atlas.current), &auto))?;
                self.board.auto = auto;
            }
            Some(Action::Toggle(key)) => self.toggle_subscription(store, &key)?,
            Some(Action::Seen(key)) => {
                let mut next = self.atlas.clone();
                if let Some(rel) = next
                    .edit()
                    .rows
                    .get_mut(&key)
                    .and_then(|i| i.release.as_mut())
                {
                    rel.unseen = false;
                    self.commit(store, next, true)?;
                }
            }
            None => {}
        }
        ui.add_space(6.);
        if !self.atlas.active().rows.is_empty() {
            ui.label(RichText::new("我的收藏").size(19.).strong());
        }
        Ok(())
    }
}
