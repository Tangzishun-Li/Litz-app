mod updates;

use super::{
    navigation::MOD,
    pages::{Page, DEFAULT_DOCK, MODULES},
    paint::*,
    prefs::{live, toggle, Theme},
    Shell,
};
use crate::platform::{self, Login};
use egui::{RichText, Ui};
use Page::*;

#[derive(PartialEq, Copy, Clone, Default)]
pub(super) enum Section {
    #[default]
    General,
    Modules,
    Cards,
    Keys,
    Updates,
}

#[derive(Default)]
pub(super) struct Settings {
    pub section: Section,
    updates: updates::Panel,
    pub setup: super::provision::Import,
    login: Option<Result<Login, &'static str>>,
    clear: bool,
    reveal_startup: bool,
    module_search: String,
}

impl Settings {
    pub fn show_startup(&mut self) {
        self.section = Section::General;
        self.login = None;
        self.reveal_startup = true;
    }
}

impl Shell {
    pub(super) fn settings_ui(&mut self, ui: &mut Ui) {
        ui.heading("设置");
        // Keep the section picker in view while a long settings group scrolls.
        if ui.available_width() >= 786. && ui.available_height() >= 260. {
            ui.horizontal_top(|ui| {
                ui.vertical(|ui| {
                    ui.set_width(172.);
                    egui::Frame::new()
                        .fill(ui.visuals().window_fill)
                        .stroke(ui.visuals().window_stroke)
                        .corner_radius(10)
                        .inner_margin(6)
                        .show(ui, |ui| {
                            ui.with_layout(
                                egui::Layout::top_down_justified(egui::Align::Min),
                                |ui| {
                                    ui.spacing_mut().item_spacing.y = 4.;
                                    ui.spacing_mut().interact_size.y = 38.;
                                    self.settings_sections(ui, false);
                                },
                            );
                        });
                });
                ui.vertical(|ui| self.settings_body(ui));
            });
        } else {
            ui.horizontal_wrapped(|ui| {
                ui.spacing_mut().item_spacing.x = 4.;
                ui.spacing_mut().button_padding.x = 8.;
                let compact = ui.available_width() < 580.;
                self.settings_sections(ui, compact);
            });
            self.settings_body(ui);
        }
    }

    fn settings_sections(&mut self, ui: &mut Ui, compact: bool) {
        for (section, title) in [
            (Section::General, "常规"),
            (Section::Updates, "应用更新"),
            (
                Section::Modules,
                if compact { "模块" } else { "模块与入口" },
            ),
            (
                Section::Cards,
                if compact {
                    "工作台"
                } else {
                    "工作台与小组件"
                },
            ),
            (
                Section::Keys,
                if compact {
                    "快捷键"
                } else {
                    "快捷键与关于"
                },
            ),
        ] {
            let selected = self.settings.section == section;
            let changed = if ui.layout().main_dir == egui::Direction::TopDown {
                section_link(ui, section, selected, title).clicked() && !selected
            } else {
                ui.selectable_label(selected, title).clicked() && !selected
            };
            if changed {
                self.settings.section = section;
                self.settings.login = None;
                self.settings.clear = false;
            }
        }
    }

    fn settings_body(&mut self, ui: &mut Ui) {
        let mut scroll = crate::scroll::vertical()
            .auto_shrink([false, false])
            .id_salt(("settings", self.settings.section as u8));
        if std::mem::take(&mut self.settings.reveal_startup) {
            scroll = scroll.vertical_scroll_offset(0.);
        }
        scroll.show(ui, |ui| match self.settings.section {
            Section::General => self.general(ui),
            Section::Modules => self.modules(ui),
            Section::Cards => self.cards(ui),
            Section::Keys => self.keys(ui),
            Section::Updates => self.settings.updates.show(ui, self.store.is_preview()),
        });
    }

    fn general(&mut self, ui: &mut Ui) {
        if ui.available_width() >= 908. {
            ui.columns(2, |cols| {
                self.startup_preferences(&mut cols[0]);
                self.connection_preferences(&mut cols[0]);
                self.appearance_preferences(&mut cols[1]);
            });
        } else {
            self.startup_preferences(ui);
            self.connection_preferences(ui);
            self.appearance_preferences(ui);
        }
    }

    fn startup_preferences(&mut self, ui: &mut Ui) {
        group(ui, "启动与登录", |ui| {
            ui.horizontal_wrapped(|ui| {
                ui.label("起始页面");
                let p = self.prefs.start;
                if let Some(page) = self.page_menu(ui, p, "start", true) {
                    self.prefs.start = page;
                }
                if !live(&self.store, p) {
                    ui.label("当前停用，打开时进入工作台");
                }
            });
            ui.separator();
            ui.strong("登录后打开主窗口");
            #[cfg(windows)]
            if !self.store.is_preview() && crate::local_windows::backend().is_some() {
                ui.weak("本机接收独立在托盘运行。关掉主窗口，仍可接收已配对手机的操作。");
            }
            if self.store.is_preview() {
                ui.horizontal_wrapped(|ui| {
                    ui.add_enabled(false, egui::Button::new("开启登录启动"));
                    ui.label(
                        RichText::new("预览时不读取或更改登录项")
                            .size(14.)
                            .color(quiet(ui)),
                    );
                });
            } else {
                let state = *self
                    .settings
                    .login
                    .get_or_insert_with(|| platform::login(None));
                let mut action = None;
                match state {
                    Ok(Login::Registered) => {
                        if ui.button("已登记，关闭登录启动").clicked() {
                            action = Some(Some(false));
                        }
                    }
                    Ok(Login::Off) => {
                        if ui.button("开启登录启动").clicked() {
                            action = Some(Some(true));
                        }
                    }
                    Ok(Login::Moved) => {
                        ui.label("原来的登录项指向其他位置。");
                        ui.horizontal_wrapped(|ui| {
                            if ui.button("更新为当前位置").clicked() {
                                action = Some(Some(true));
                            }
                            if ui.button("移除旧项").clicked() {
                                action = Some(Some(false));
                            }
                        });
                    }
                    Err(msg) => {
                        ui.colored_label(ui.visuals().error_fg_color, msg);
                    }
                }
                if ui.small_button("重新读取系统状态").clicked() {
                    action = Some(None);
                }
                if let Some(change) = action {
                    self.settings.login = Some(platform::login(change));
                }
                ui.label(
                    RichText::new("默认关闭。仅当前用户生效，系统禁用时需在系统设置中允许。")
                        .size(14.)
                        .color(quiet(ui)),
                );
            }
        });
    }

    fn connection_preferences(&mut self, ui: &mut Ui) {
        group(ui, "从服务器接入", |ui| {
            #[cfg(windows)]
            if !self.store.is_preview()
                && crate::local_windows::has_enrollment()
                && ui.button("接入手机和 Mac").clicked()
                && !crate::local_windows::open_enrollment()
            {
                self.settings.setup.message = "无法打开接入工具，请检查本机安装。".into();
            }
            self.setup_ui(ui);
        });
        group(ui, "本机与连接", |ui| {
            ui.label("无需账户即可使用本机功能，连接和同步按需设置。每台设备需独立授权。");
            ui.horizontal_wrapped(|ui| {
                for (p, title) in [
                    (Devices, "设备与巡检"),
                    (
                        Tools,
                        if cfg!(windows) {
                            "本机管理与配对"
                        } else {
                            "配对电脑助手"
                        },
                    ),
                    (Sync, "同步与设备"),
                    (Feeds, "RSS 订阅"),
                ] {
                    if p == Devices
                        && ui
                            .add_enabled(live(&self.store, p), egui::Button::new("巡检设置"))
                            .clicked()
                    {
                        if let Some(d) = self.sessions.devices.as_mut() {
                            d.ops_settings();
                        }
                        self.go(Devices);
                    }
                    if ui
                        .add_enabled(live(&self.store, p), egui::Button::new(title))
                        .clicked()
                    {
                        self.go(p);
                    }
                }
            });
        });
    }

    fn appearance_preferences(&mut self, ui: &mut Ui) {
        group(ui, "外观", |ui| {
            ui.strong("主题");
            let choices = [
                (Theme::Auto, "跟随系统"),
                (Theme::Light, "浅色"),
                (Theme::Dark, "深色"),
            ];
            if ui.available_width() >= 306. {
                let width =
                    ((ui.available_width() - 2. * ui.spacing().item_spacing.x) / 3.).min(160.);
                ui.horizontal(|ui| {
                    for (choice, text) in choices {
                        if theme_preview(ui, choice, text, self.prefs.theme == choice, width)
                            .clicked()
                        {
                            self.prefs.theme = choice;
                        }
                    }
                });
            } else {
                ui.horizontal_wrapped(|ui| {
                    for (choice, text) in choices {
                        ui.selectable_value(&mut self.prefs.theme, choice, text);
                    }
                });
            }
            ui.horizontal_wrapped(|ui| {
                ui.label("界面比例");
                ui.scope(|ui| {
                    let tint = accent(ui);
                    ui.spacing_mut().slider_width = (ui.available_width() - 150.).clamp(84., 200.);
                    ui.spacing_mut().interact_size.y = 25.;
                    ui.visuals_mut().selection.bg_fill = tint;
                    ui.visuals_mut().widgets.inactive.fg_stroke = egui::Stroke::new(2_f32, tint);
                    ui.add(
                        egui::Slider::new(&mut self.prefs.zoom, 85..=140)
                            .suffix("%")
                            .step_by(5.),
                    );
                });
                if ui.small_button("还原").clicked() {
                    self.prefs.zoom = 100;
                }
            });
            ui.checkbox(&mut self.prefs.compact, "始终使用窄侧栏");
            #[cfg(windows)]
            {
                ui.separator();
                ui.horizontal_wrapped(|ui| {
                    ui.strong("窗口顶栏");
                    ui.selectable_value(&mut self.prefs.native_title, false, "一体式");
                    ui.selectable_value(&mut self.prefs.native_title, true, "Windows 系统");
                });
                if !self.prefs.native_title {
                    ui.horizontal_wrapped(|ui| {
                        ui.selectable_value(&mut self.prefs.roomy_title, false, "紧凑");
                        ui.selectable_value(&mut self.prefs.roomy_title, true, "宽松");
                        ui.checkbox(&mut self.prefs.search_icon, "搜索只显示图标");
                    });
                    ui.weak("拖动空白处移动窗口，双击最大化或还原。");
                }
            }
            ui.separator();
            self.icon_picker(ui);
        });
    }

    fn page_menu(
        &self,
        ui: &mut Ui,
        current: Page,
        id: impl std::hash::Hash,
        start: bool,
    ) -> Option<Page> {
        let mut choice = None;
        crate::desktop_ui::select(id)
            .width(142.)
            .selected_text(current.title())
            .show_ui(ui, |ui| {
                for p in Page::all() {
                    if !start && matches!(p, Home | Settings) || !live(&self.store, p) {
                        continue;
                    }
                    if ui.selectable_label(p == current, p.title()).clicked() {
                        choice = Some(p);
                    }
                }
            });
        choice
    }

    fn modules(&mut self, ui: &mut Ui) {
        group(ui, "三个常用入口", |ui| {
            ui.label("选中已有入口会交换位置，暂时停用的入口重新开启后仍在原位。");
            ui.horizontal_wrapped(|ui| {
                for (index, page) in self.prefs.dock.into_iter().enumerate() {
                    ui.vertical(|ui| {
                        ui.small(format!(
                            "{MOD}{}{}",
                            index + 2,
                            if live(&self.store, page) {
                                ""
                            } else {
                                "  已停用"
                            }
                        ));
                        if let Some(choice) = self.page_menu(ui, page, index, false) {
                            self.prefs.pin(index, choice);
                        }
                    });
                }
            });
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add_enabled(
                        [Books, Feeds, Music].iter().all(|&p| live(&self.store, p)),
                        egui::Button::new("书房 · RSS 阅读 · 音乐"),
                    )
                    .clicked()
                {
                    self.prefs.dock = [Books, Feeds, Music];
                }
                if ui.button("恢复默认").clicked() {
                    self.prefs.dock = DEFAULT_DOCK;
                }
            });
        });
        group(ui, "功能模块", |ui| {
            ui.weak(
                "停用会停止任务并隐藏入口和小组件，保留本机资料。已经送达服务的操作仍可能完成。",
            );
            let width = ui.available_width().min(360.);
            ui.horizontal_wrapped(|ui| {
                crate::desktop_ui::search(
                    ui,
                    &mut self.settings.module_search,
                    "查找模块或功能",
                    width,
                );
                let enabled = MODULES.iter().filter(|&&p| live(&self.store, p)).count();
                ui.weak(format!("已启用 {enabled} / {}", MODULES.len()));
            });
            let mut found = false;
            for p in MODULES {
                if !p.matches(&self.settings.module_search) {
                    continue;
                }
                found = true;
                ui.separator();
                ui.push_id(p.id(), |ui| {
                    let wide = ui.available_width() >= 498.;
                    let mut enabled = live(&self.store, p);
                    let hint = RichText::new(p.hint()).size(14.).color(quiet(ui));
                    ui.horizontal(|ui| {
                        ui.allocate_ui(egui::vec2(132., 34.), |ui| {
                            ui.set_width(132.);
                            if ui.checkbox(&mut enabled, p.title()).changed() {
                                self.enable(p, enabled);
                            }
                        });
                        if wide {
                            let w = (ui.available_width() - 84.).max(1.);
                            ui.allocate_ui(egui::vec2(w, 34.), |ui| {
                                ui.add(egui::Label::new(hint.clone()).wrap());
                            });
                        }
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if ui
                                .add_enabled(live(&self.store, p), egui::Button::new("打开"))
                                .clicked()
                            {
                                self.go(p);
                            }
                        });
                    });
                    if !wide {
                        ui.label(hint);
                    }
                });
            }
            if !found {
                ui.weak("没有匹配的模块。试试功能名称或清空搜索。");
            }
        });
    }

    fn cards(&mut self, ui: &mut Ui) {
        group(ui, "统一小组件与工作台", |ui| {
            ui.weak(
                "统一管理首页卡片和独立小组件；独立小组件会在应用运行时置顶展示摘要，最多四张。",
            );
            let mut rows = self.prefs.cards.clone();
            rows.extend(
                MODULES
                    .into_iter()
                    .filter(|p| !self.prefs.cards.contains(p)),
            );
            for p in rows {
                if !live(&self.store, p) {
                    continue;
                }
                ui.separator();
                ui.push_id(p.id(), |ui| {
                    ui.horizontal_wrapped(|ui| {
                        let mut pinned = self.prefs.cards.contains(&p);
                        if ui.checkbox(&mut pinned, p.title()).changed() {
                            toggle(&mut self.prefs.cards, p);
                        }
                        if let Some(i) = self.prefs.cards.iter().position(|q| *q == p) {
                            if ui
                                .add_enabled(i > 0, egui::Button::new("上移").small())
                                .clicked()
                            {
                                self.prefs.cards.swap(i, i - 1);
                            }
                            if ui
                                .add_enabled(
                                    i + 1 < self.prefs.cards.len(),
                                    egui::Button::new("下移").small(),
                                )
                                .clicked()
                            {
                                self.prefs.cards.swap(i, i + 1);
                            }
                        }
                        {
                            let mut show = self.prefs.floating.contains(&p);
                            let allowed =
                                !self.store.is_preview() && (show || self.prefs.floating.len() < 4);
                            if ui
                                .add_enabled(allowed, egui::Checkbox::new(&mut show, "独立窗口"))
                                .changed()
                            {
                                toggle(&mut self.prefs.floating, p);
                            }
                        }
                        if p == Ledger && live(&self.store, p) {
                            ui.label("本机账本摘要");
                            for (i, text) in ["隐藏金额", "本期收支", "预算", "净资产", "今日", "记账打卡", "近 30 天", "常用分类", "最近一笔", "周期计划"].iter().enumerate() {
                                if ui.selectable_value(&mut self.prefs.ledger_card, i as u8, *text).changed() {
                                    self.ledger_preview = None;
                                    self.next_ledger = std::time::Instant::now();
                                }
                            }
                            ui.weak("工作台和独立窗口共用此设置。开启后可能显示金额、常用分类名或交易时间，随默认账本切换。");
                        }
                    });
                });
            }
        });
        group(ui, "最近打开与使用时长", |ui| {
            if ui
                .checkbox(&mut self.prefs.show_recent, "在工作台保留最近打开的模块")
                .changed()
                && !self.prefs.show_recent
            {
                self.prefs.recent.clear();
            }
            ui.checkbox(
                &mut self.prefs.focus_time,
                "统计书房、RSS 和音乐页面前台时长",
            );
            ui.weak("只在本机按天统计页面使用，不含后台播放。离开窗口或 90 秒无操作即暂停，最多保留 366 天。");
            if self.settings.clear {
                ui.horizontal_wrapped(|ui| {
                    if ui.button("确认清空使用时长").clicked() {
                        self.activity.clear(&mut self.store);
                        self.settings.clear = false;
                    }
                    if ui.button("取消").clicked() {
                        self.settings.clear = false;
                    }
                });
            } else if ui.button("清空使用时长").clicked() {
                self.settings.clear = true;
            }
        });
    }

    fn keys(&mut self, ui: &mut Ui) {
        if ui.available_width() >= 780. {
            ui.columns(2, |cols| {
                self.keyboard_help(&mut cols[0]);
                self.about(&mut cols[1]);
            });
        } else {
            self.keyboard_help(ui);
            self.about(ui);
        }
    }

    fn keyboard_help(&self, ui: &mut Ui) {
        group(ui, "键盘导航", |ui| {
            for (key, action) in [
                ("K", "搜索模块与内容"),
                ("1", "工作台"),
                ("2", self.prefs.dock[0].title()),
                ("3", self.prefs.dock[1].title()),
                ("4", self.prefs.dock[2].title()),
                ("5", "设置"),
                ("0", "工具组"),
                (",", "设置"),
            ] {
                ui.horizontal(|ui| {
                    ui.allocate_ui(egui::vec2(92., 28.), |ui| {
                        egui::Frame::new()
                            .fill(ui.visuals().faint_bg_color)
                            .stroke(ui.visuals().window_stroke)
                            .corner_radius(6)
                            .inner_margin(egui::Margin::symmetric(8, 4))
                            .show(ui, |ui| {
                                ui.monospace(format!("{MOD}{key}"));
                            });
                    });
                    ui.label(action);
                });
            }
            ui.label("Esc 或 Alt+← 返回，搜索时用方向键选择，回车打开。");
        });
    }

    fn about(&self, ui: &mut Ui) {
        group(ui, "关于 Litz", |ui| {
            ui.label(format!(
                "Litz {}  ·  Rust / egui",
                env!("CARGO_PKG_VERSION")
            ));
            ui.label(
                "本机凭据由系统凭据库保护，不通过模块同步。关闭连接前，请先核对还未同步的更改。",
            );
            ui.collapsing("霞鹜文楷 · SIL Open Font License", |ui| {
                ui.label(include_str!(
                    "../../../app/src/main/assets/licenses/LXGWWenKai-OFL.txt"
                ));
            });
        });
    }
}

fn section_link(ui: &mut Ui, section: Section, selected: bool, title: &str) -> egui::Response {
    use egui::{vec2, Align2, FontId, Rect, StrokeKind};
    let (rect, response) =
        ui.allocate_exact_size(vec2(ui.available_width(), 38.), egui::Sense::click());
    let response = response.on_hover_cursor(egui::CursorIcon::PointingHand);
    response.widget_info(|| {
        egui::WidgetInfo::selected(
            egui::WidgetType::RadioButton,
            ui.is_enabled(),
            selected,
            title,
        )
    });
    let painter = ui.painter_at(rect);
    let ink = if selected {
        accent(ui)
    } else {
        ui.visuals().text_color()
    };
    if selected {
        painter.rect_filled(rect, 8, ui.visuals().selection.bg_fill);
        painter.rect_filled(
            Rect::from_center_size(rect.left_center() + vec2(3., 0.), vec2(3., 17.)),
            2,
            ink,
        );
    } else if response.hovered() {
        painter.rect_filled(rect, 8, ui.visuals().faint_bg_color);
    }
    if response.has_focus() {
        painter.rect_stroke(rect, 8, (1.5, accent(ui)), StrokeKind::Inside);
    }
    let at = rect.left_center() + vec2(22., 0.);
    match section {
        Section::General => glyph(ui, Page::Settings, at, ink),
        Section::Modules => glyph(ui, Page::Library, at, ink),
        Section::Cards => glyph(ui, Page::Home, at, ink),
        Section::Updates => {
            painter.add(egui::Shape::line(
                vec![at + vec2(0., -9.), at + vec2(0., 4.)],
                (1.7, ink),
            ));
            painter.add(egui::Shape::line(
                vec![at + vec2(-5., -1.), at + vec2(0., 4.), at + vec2(5., -1.)],
                (1.7, ink),
            ));
            painter.add(egui::Shape::line(
                vec![
                    at + vec2(-8., 4.),
                    at + vec2(-8., 8.),
                    at + vec2(8., 8.),
                    at + vec2(8., 4.),
                ],
                (1.7, ink),
            ));
        }
        Section::Keys => {
            painter.rect_stroke(
                Rect::from_center_size(at, vec2(20., 15.)),
                3,
                (1.6, ink),
                StrokeKind::Inside,
            );
            for x in [-5., 0., 5.] {
                painter.circle_filled(at + vec2(x, -2.), 1., ink);
            }
            painter.line_segment([at + vec2(-4., 3.), at + vec2(4., 3.)], (1.6, ink));
        }
    }
    painter.text(
        at + vec2(18., 0.),
        Align2::LEFT_CENTER,
        title,
        FontId::proportional(15.),
        ink,
    );
    response
}

// Miniature windows show both palettes for the system option, even when
// the desktop is currently using only one of them.
fn theme_preview(
    ui: &mut Ui,
    theme: Theme,
    title: &str,
    selected: bool,
    width: f32,
) -> egui::Response {
    use egui::{vec2, Align2, Color32 as C, FontId, Rect, StrokeKind};
    let (rect, response) = ui.allocate_exact_size(vec2(width, 86.), egui::Sense::click());
    let response = response.on_hover_cursor(egui::CursorIcon::PointingHand);
    response.widget_info(|| {
        egui::WidgetInfo::selected(
            egui::WidgetType::RadioButton,
            ui.is_enabled(),
            selected,
            title,
        )
    });
    let painter = ui.painter_at(rect);
    let border = if selected || response.has_focus() {
        egui::Stroke::new(2_f32, accent(ui))
    } else if response.hovered() {
        egui::Stroke::new(1_f32, accent(ui))
    } else {
        ui.visuals().window_stroke
    };
    painter.rect(
        rect,
        9,
        if selected {
            ui.visuals().selection.bg_fill
        } else {
            ui.visuals().window_fill
        },
        border,
        StrokeKind::Inside,
    );
    let area = Rect::from_min_size(rect.min + vec2(6., 6.), vec2(width - 12., 50.));
    for dark in [false, true] {
        if theme == Theme::Light && dark || theme == Theme::Dark && !dark {
            continue;
        }
        let mut clip = area;
        if theme == Theme::Auto {
            if dark {
                clip.min.x = area.center().x;
            } else {
                clip.max.x = area.center().x;
            }
        }
        let p = ui.painter_at(clip);
        let (base, panel, rail, line) = if dark {
            (
                C::from_rgb(28, 46, 54),
                C::from_rgb(49, 70, 79),
                C::from_rgb(10, 34, 42),
                C::from_rgb(156, 191, 195),
            )
        } else {
            (
                C::from_rgb(223, 236, 233),
                C::WHITE,
                C::from_rgb(22, 74, 78),
                C::from_rgb(104, 145, 151),
            )
        };
        p.rect_filled(area, 5, base);
        p.rect_filled(Rect::from_min_size(area.min, vec2(18., 50.)), 4, rail);
        p.circle_filled(area.min + vec2(9., 9.), 3., C::from_rgb(233, 177, 96));
        for y in [20., 28., 36.] {
            p.rect_filled(
                Rect::from_min_size(area.min + vec2(5., y), vec2(8., 2.)),
                1,
                C::from_rgb(141, 202, 189),
            );
        }
        for y in [7., 27.] {
            p.rect_filled(
                Rect::from_min_size(area.min + vec2(23., y), vec2(area.width() - 29., 16.)),
                3,
                panel,
            );
            p.rect_filled(
                Rect::from_min_size(
                    area.min + vec2(28., y + 6.),
                    vec2((area.width() - 40.) * 0.62, 3.),
                ),
                1,
                line,
            );
        }
    }
    let label_ink = if selected {
        accent(ui)
    } else {
        ui.visuals().text_color()
    };
    painter.text(
        rect.center_bottom() - vec2(0., 15.),
        Align2::CENTER_CENTER,
        title,
        FontId::proportional(14.),
        label_ink,
    );
    response
}

fn group(ui: &mut Ui, title: &str, add: impl FnOnce(&mut Ui)) {
    egui::Frame::new()
        .fill(ui.visuals().window_fill)
        .stroke(ui.visuals().window_stroke)
        .corner_radius(10)
        .inner_margin(if ui.available_width() < 540. { 12 } else { 16 })
        .show(ui, |ui| {
            ui.set_width(ui.available_width().max(1.));
            ui.label(RichText::new(title).size(18.).strong().color(accent(ui)));
            ui.add_space(3.);
            add(ui);
        });
    ui.add_space(3.);
}
