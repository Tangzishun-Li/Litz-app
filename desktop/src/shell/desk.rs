use super::{
    pages::{Page, MODULES},
    paint::*,
    prefs::live,
    settings::Section,
    Shell,
};
use crate::desktop_ui::{self, Scene};
use chrono::{Datelike, Local};
use egui::{pos2, vec2, Color32 as C, Rect, RichText, Ui};
use Page::*;

const CONTINUE_PAGES: [Page; 5] = [Books, Music, Feeds, Interests, Blog];

fn continue_label(page: Page) -> &'static str {
    match page {
        Books => "继续阅读",
        Music => "继续听",
        Feeds => "继续读文章",
        Interests => "继续整理",
        Blog => "继续写作",
        _ => "继续",
    }
}

impl Shell {
    fn continuations(&self) -> Vec<(Page, String, String)> {
        let mut out = Vec::new();
        let mut seen = Vec::new();
        for page in self
            .prefs
            .recent
            .iter()
            .copied()
            .filter(|page| CONTINUE_PAGES.contains(page))
            .chain(CONTINUE_PAGES)
        {
            if seen.contains(&page) || !live(&self.store, page) {
                continue;
            }
            seen.push(page);
            if let Some((main, detail)) = page.card_summary(&self.store) {
                out.push((page, main, detail));
            }
        }
        out
    }

    pub(super) fn desk(&mut self, ui: &mut Ui) {
        let home = self.current == Home;
        crate::scroll::vertical()
            .id_salt("shelf")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                if home {
                    self.welcome(ui);
                    if live(&self.store, Devices)
                        && self
                            .sessions
                            .devices
                            .as_mut()
                            .is_some_and(|d| d.ops_summary(ui))
                    {
                        self.go(Devices);
                    }
                    if !self.store.is_preview()
                        && self.store.secret("sync.session.v1").is_none()
                        && live(&self.store, Sync)
                    {
                        ui.horizontal_wrapped(|ui| {
                            if ui.button("导入连接").clicked() {
                                self.settings.section = Section::General;
                                self.go(Settings);
                            }
                        });
                    }
                    if self.prefs.focus_time {
                        self.activity.chart(ui, &self.store);
                    }
                    let continuations = self.continuations();
                    if !continuations.is_empty() {
                        ui.add_space(8.);
                        section(ui, "可用内容");
                        let columns: usize = match ui.available_width() {
                            w if w >= 1060. => 3,
                            w if w >= 690. => 2,
                            _ => 1,
                        };
                        let gap = 12.;
                        let cell = ((ui.available_width()
                            - gap * (columns.saturating_sub(1)) as f32)
                            / columns as f32)
                            .max(1.);
                        let mut jump = None;
                        for (row, chunk) in continuations.chunks(columns).enumerate() {
                            ui.push_id(("desk.continue", row), |ui| {
                                ui.horizontal(|ui| {
                                    ui.spacing_mut().item_spacing.x = gap;
                                    for (page, main, detail) in chunk {
                                        ui.allocate_ui_with_layout(
                                            vec2(cell, 92.),
                                            egui::Layout::top_down(egui::Align::Min),
                                            |ui| {
                                                ui.set_width(cell);
                                                if continue_tile(ui, *page, main, detail, 92.) {
                                                    jump = Some(*page);
                                                }
                                            },
                                        );
                                    }
                                });
                            });
                        }
                        if let Some(page) = jump {
                            self.go(page);
                            return;
                        }
                    }
                    let cards: Vec<_> = self
                        .prefs
                        .cards
                        .iter()
                        .copied()
                        .filter(|&p| live(&self.store, p))
                        .collect();
                    ui.add_space(8.);
                    section(ui, "常用模块");
                    if cards.is_empty() {
                        if ui.button("挑选工作台卡片").clicked() {
                            self.settings.section = Section::Cards;
                            self.go(Settings);
                        }
                    } else {
                        self.grid(ui, &cards);
                    }
                    let recent: Vec<_> = self
                        .prefs
                        .recent
                        .iter()
                        .copied()
                        .filter(|&p| live(&self.store, p))
                        .collect();
                    if self.prefs.show_recent && !recent.is_empty() {
                        ui.add_space(8.);
                        section(ui, "最近打开");
                        ui.horizontal_wrapped(|ui| {
                            for page in recent {
                                if ui.button(page.title()).clicked() {
                                    self.go(page);
                                }
                            }
                        });
                    }
                } else {
                    let width = ui.available_width();
                    let mut enter = false;
                    ui.horizontal_wrapped(|ui| {
                        ui.heading("工具组");
                        let field = desktop_ui::search(
                            ui,
                            &mut self.library_filter,
                            "查找模块",
                            (width - 230.).clamp(110., 410.),
                        );
                        if !ui.memory(|m| m.any_popup_open() || m.top_modal_layer().is_some())
                            && ui.input_mut(|i| {
                                i.consume_key(egui::Modifiers::COMMAND, egui::Key::F)
                            })
                        {
                            field.request_focus();
                        }
                        enter = field.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                        if ui.button("管理模块").clicked() {
                            self.settings.section = Section::Modules;
                            self.go(Settings);
                        }
                    });
                    let filter = self.library_filter.trim().to_lowercase();
                    let mut first = None;
                    let show_panels =
                        live(&self.store, Devices) && crate::pages::devices::matches_panel(&filter);
                    for group in [Books.section(), Blog.section(), Devices.section()] {
                        let rows: Vec<_> = MODULES
                            .into_iter()
                            .filter(|p| {
                                p.section() == group && live(&self.store, *p) && p.matches(&filter)
                            })
                            .collect();
                        let panels = group == Devices.section() && show_panels;
                        if !rows.is_empty() || panels {
                            ui.add_space(5.);
                            section(ui, group);
                            if let Some(row) = rows.first() {
                                first.get_or_insert(*row);
                                self.grid(ui, &rows);
                            }
                            if panels
                                && self.sessions.devices.as_mut().is_some_and(|d| {
                                    d.panel_links(ui, &filter, enter && first.is_none())
                                })
                            {
                                self.go(Devices);
                                return;
                            }
                            ui.add_space(10.);
                        }
                    }
                    if let Some(page) = first {
                        if enter {
                            self.go(page);
                        }
                    } else if !filter.is_empty() && !show_panels {
                        ui.weak("没有匹配的模块");
                    }
                    let off = MODULES.iter().filter(|&&p| !live(&self.store, p)).count();
                    if off > 0 {
                        ui.horizontal_wrapped(|ui| {
                            ui.label(format!("另有 {off} 项已停用"));
                            if ui.link("前往设置").clicked() {
                                self.settings.section = Section::Modules;
                                self.go(Settings);
                            }
                        });
                    }
                }
            });
    }

    fn welcome(&mut self, ui: &mut Ui) {
        let width = ui.available_width();
        let mut links = vec![(Library, "编辑工作台")];
        if live(&self.store, Sync) {
            links.push((Sync, "同步与互传"));
        }
        #[cfg(windows)]
        if live(&self.store, Tools) {
            links.push((Tools, "本机管理"));
        }
        links.push((Settings, "开机自启"));
        let mut clicked = None;
        if width >= 674. {
            let rail = (width * 0.255).clamp(188., 268.);
            let height = 198.;
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 14.;
                let main = width - rail - 14.;
                ui.allocate_ui_with_layout(
                    vec2(main, height),
                    egui::Layout::top_down(egui::Align::Min),
                    |ui| {
                        ui.set_width(main);
                        self.hero(ui, height);
                    },
                );
                ui.allocate_ui_with_layout(
                    vec2(rail, height),
                    egui::Layout::top_down(egui::Align::Min),
                    |ui| {
                        ui.set_width(rail);
                        let bounds = Rect::from_min_size(ui.cursor().min, vec2(rail, height));
                        ui.painter()
                            .rect_filled(bounds, 16, ui.visuals().window_fill);
                        ui.painter().rect_stroke(
                            bounds,
                            16,
                            ui.visuals().window_stroke,
                            egui::StrokeKind::Inside,
                        );
                        label(
                            ui,
                            bounds.left_top() + vec2(16., 21.),
                            rail - 25.,
                            14.,
                            quiet(ui),
                            "快捷操作",
                        );
                        ui.spacing_mut().item_spacing.y = 0.;
                        ui.add_space(39.);
                        let h = (height - 48.) / links.len() as f32;
                        for &(page, name) in &links {
                            let (r, hit) = button(ui, rail, h, name);
                            let over = hit.hovered() || hit.has_focus();
                            if over {
                                ui.painter().rect_filled(
                                    r.shrink2(vec2(7., 1.)),
                                    9,
                                    ui.visuals().selection.bg_fill,
                                );
                            }
                            glyph(
                                ui,
                                page,
                                r.left_center() + vec2(26., 0.),
                                tone(page, ui.visuals().dark_mode),
                            );
                            label(
                                ui,
                                r.left_center() + vec2(47., 0.),
                                r.width() - 77.,
                                15.,
                                ui.visuals().text_color(),
                                name,
                            );
                            chevron(
                                ui,
                                r.right_center() - vec2(21., 0.),
                                if over { accent(ui) } else { quiet(ui) },
                            );
                            if hit.clicked() {
                                clicked = Some(page);
                            }
                        }
                    },
                );
            });
        } else {
            self.hero(ui, 172.);
            ui.horizontal_wrapped(|ui| {
                for (page, name) in links {
                    if ui.button(name).clicked() {
                        clicked = Some(page);
                    }
                }
            });
        }
        match clicked {
            Some(Library) => {
                self.settings.section = Section::Cards;
                self.go(Settings);
            }
            Some(Settings) => {
                self.settings.show_startup();
                self.go(Settings);
            }
            #[cfg(windows)]
            Some(Tools) => {
                if let Some(tools) = self.sessions.tools.as_mut() {
                    tools.open_host();
                }
                self.go(Tools);
            }
            Some(page) => self.go(page),
            None => {}
        }
    }

    fn hero(&mut self, ui: &mut Ui, h: f32) {
        let date = Local::now();
        let weekday = ["一", "二", "三", "四", "五", "六", "日"]
            [date.weekday().num_days_from_monday() as usize];
        let date = format!("{} 月 {} 日    星期{weekday}", date.month(), date.day());
        let real = self.continuations().into_iter().next();
        let recent = self
            .prefs
            .recent
            .iter()
            .copied()
            .find(|&p| live(&self.store, p) && self.prefs.show_recent);
        let (target, summary, real_content) = match real {
            Some((page, main, detail)) => (page, Some((main, detail)), true),
            None => (
                recent.unwrap_or(Library),
                recent.and_then(|page| page.card_summary(&self.store)),
                false,
            ),
        };
        let action_text = if real_content {
            continue_label(target)
        } else {
            match (target, summary.is_some()) {
                (Books, true) => "返回书架",
                (Music, true) => "返回音乐",
                (Feeds, true) => "阅读文章",
                (Library, _) => "浏览全部",
                (Sync, _) => "同步设置",
                _ => "进入模块",
            }
        };
        let heading = if real_content {
            format!("可用内容 · {}", target.title())
        } else {
            match recent {
                Some(p) => format!("上次打开 · {}", p.title()),
                None => "从工具组开始".to_owned(),
            }
        };
        let secondary = summary
            .map(|(a, b)| {
                if b.is_empty() {
                    a
                } else {
                    format!("{a}   ·   {b}")
                }
            })
            .unwrap_or_default();
        let w = ui.available_width();
        let (r, link) = button(ui, w, h, &heading);
        let dim = self.art.coast.size_vec2();
        let ratio = (w / h) / (dim.x / dim.y);
        let x = (1. - ratio).max(0.) * 0.92;
        let y = (1. - 1. / ratio).max(0.) * 0.08;
        let uv = Rect::from_min_max(
            pos2(x, y),
            pos2(x + ratio.min(1.), y + (1. / ratio).min(1.)),
        );
        egui::Image::new((self.art.coast.id(), r.size()))
            .uv(uv)
            .corner_radius(20)
            .paint_at(ui, r);
        // In portrait layouts the image crops in from the left.
        if ratio < 0.94 {
            ui.painter().rect_filled(r, 20, C::from_black_alpha(65));
        }
        let inset = if w < 480. { 18. } else { 28. };
        let left = r.left_top() + vec2(inset, 0.);
        let width = if w < 475. { w - 2. * inset } else { w * 0.61 };
        let center = r.height() * 0.405;
        let c = C::from_rgb(247, 230, 193);
        label(ui, left + vec2(0., center - 43.), width, 14., c, &date);
        label(
            ui,
            left + vec2(0., center + if secondary.is_empty() { 2. } else { -6. }),
            width,
            if w < 450. { 23. } else { 27. },
            C::WHITE,
            &heading,
        );
        label(
            ui,
            left + vec2(0., center + 30.),
            width,
            15.5,
            C::WHITE,
            &secondary,
        );
        let action = Rect::from_min_size(left + vec2(0., h - 51.), vec2(116., 34.));
        ui.painter().rect_filled(
            action,
            10,
            if link.hovered() || link.has_focus() {
                C::WHITE
            } else {
                MINT
            },
        );
        label(
            ui,
            action.left_center() + vec2(16., 0.),
            88.,
            15.,
            NAVY,
            action_text,
        );
        let p = action.right_center() - vec2(19., 0.);
        ui.painter().add(egui::Shape::line(
            vec![p - vec2(3., 5.), p + vec2(2., 0.), p + vec2(-3., 5.)],
            egui::Stroke::new(1.6f32, NAVY),
        ));
        if link.clicked() {
            self.go(target);
        }
    }

    fn grid(&mut self, ui: &mut Ui, items: &[Page]) {
        let mut remaining = items;
        let home = self.current == Home;
        let width = ui.available_width();
        if home
            && width >= 458.
            && items.len() >= 2
            && items[..2].iter().all(|p| scene_for(*p).is_some())
        {
            ui.columns(2, |cells| {
                for (ui, page) in cells.iter_mut().zip(&items[..2]) {
                    let data = page.card_summary(&self.store);
                    if picture_link(ui, *page, data.as_ref()) {
                        self.go(*page);
                    }
                }
            });
            remaining = &items[2..];
        }
        let illustrated = !home
            && width >= 580.
            && remaining.len() >= 2
            && remaining
                .iter()
                .all(|page| matches!(page, Books | Music | Feeds));
        let columns = grid_columns(width, remaining.len());
        for row in remaining.chunks(columns) {
            ui.columns(row.len(), |cells| {
                for (ui, &page) in cells.iter_mut().zip(row) {
                    let summary = if page == Ledger {
                        self.ledger_preview.clone()
                    } else {
                        page.card_summary(&self.store)
                    };
                    let clicked = if illustrated {
                        picture_link(ui, page, summary.as_ref())
                    } else {
                        module_row(ui, page, summary.as_ref(), home)
                    };
                    if clicked {
                        self.go(page);
                    }
                }
            });
        }
    }

    pub(super) fn widgets(&mut self, ctx: &egui::Context) {
        if self.store.is_preview() {
            return;
        }
        if live(&self.store, Devices)
            && self
                .sessions
                .devices
                .as_mut()
                .is_some_and(|d| d.ops_widget(ctx, &mut self.store))
        {
            self.go(Devices);
            ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(false));
            ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
        }
        for p in self.prefs.floating.clone() {
            if !live(&self.store, p) {
                continue;
            }
            let summary = if p == Ledger {
                self.ledger_preview.clone()
            } else {
                p.card_summary(&self.store)
            };
            let mut create = false;
            let id = egui::ViewportId::from_hash_of(("litz-card", p.id()));
            let mut close = false;
            let mut enter = false;
            ctx.show_viewport_immediate(
                id,
                egui::ViewportBuilder::default()
                    .with_title(format!("Litz · {}", p.title()))
                    .with_inner_size([320., 135.])
                    .with_min_inner_size([230., 130.])
                    .with_resizable(true)
                    .with_always_on_top(),
                |widget, class| {
                    if class == egui::ViewportClass::Embedded {
                        return;
                    }
                    close = widget.input(|i| i.viewport().close_requested());
                    egui::CentralPanel::default().show(widget, |ui| {
                        if p == Ledger {
                            ui.horizontal(|ui| {
                                ui.heading("蜜蜂记账");
                                create = ui.button("＋ 记一笔").clicked();
                            });
                            if let Some((title, detail)) = summary.as_ref() {
                                ui.strong(title);
                                ui.label(detail);
                            } else {
                                ui.weak("当前金额已隐藏");
                            }
                            enter = create || ui.link("打开账本").clicked();
                        } else {
                            enter = tile(ui, p, summary.as_ref(), ui.available_height().max(110.));
                        }
                    });
                },
            );
            if close {
                self.prefs.floating.retain(|page| *page != p);
            }
            if enter {
                self.quick_ledger = create;
                self.go(p);
                ctx.send_viewport_cmd(egui::ViewportCommand::Minimized(false));
                ctx.send_viewport_cmd(egui::ViewportCommand::Focus);
            }
        }
    }
}

fn grid_columns(width: f32, count: usize) -> usize {
    let max: usize = match width {
        w if w >= 1250. => 4,
        w if w >= 888. => 3,
        w if w >= 470. => 2,
        _ => 1,
    };
    // Balance four entries as 2 + 2 on a laptop. Size the last row to its actual contents.
    let count = count.max(1);
    count.div_ceil(count.div_ceil(max))
}

fn scene_for(page: Page) -> Option<Scene> {
    match page {
        Books => Some(Scene::Books),
        Music => Some(Scene::Sound),
        Feeds => Some(Scene::News),
        Blog | Interests => Some(Scene::Sketch),
        Devices | Nodes => Some(Scene::Night),
        Sync | Tools => Some(Scene::Rail),
        _ => None,
    }
}

fn chevron(ui: &Ui, at: egui::Pos2, ink: C) {
    ui.painter().add(egui::Shape::line(
        vec![at - vec2(2., 4.), at + vec2(2., 0.), at + vec2(-2., 4.)],
        egui::Stroke::new(1.5_f32, ink),
    ));
}

fn picture_link(ui: &mut Ui, page: Page, summary: Option<&(String, String)>) -> bool {
    let w = ui.available_width().max(1.);
    let h = (w * 0.38).clamp(124., 178.);
    let (r, hit) = button(ui, w, h, page.title());
    let hover = hit.hovered() || hit.has_focus();
    let t = ui
        .ctx()
        .animate_bool_with_time(hit.id.with("stir"), hover, 0.14);
    let tint = tone(page, ui.visuals().dark_mode);
    let p = ui.painter();
    let bg = ui.visuals().window_fill;
    p.rect_filled(r, 14, bg.lerp_to_gamma(tint, 0.035 + 0.035 * t));
    let poster_w = if w < 355. {
        w * 0.39
    } else {
        (w * 0.49).min(350.)
    };
    let poster = Rect::from_min_size(r.min + vec2(6., 6.), vec2(poster_w - 6., h - 12.));
    if let Some(scene) = scene_for(page) {
        desktop_ui::art(ui, poster, scene, 10);
    }
    p.rect_stroke(
        r,
        14,
        egui::Stroke::new(
            1. + 0.5 * t,
            ui.visuals().window_stroke.color.lerp_to_gamma(tint, t),
        ),
        egui::StrokeKind::Inside,
    );
    let text = pos2(poster.right() + 14., r.top());
    let avail = r.right() - text.x - 13.;
    let title_y = if summary.is_some() { 24. } else { h * 0.33 };
    glyph(ui, page, text + vec2(11., title_y), tint);
    label(
        ui,
        text + vec2(30., title_y),
        avail - 30.,
        if w >= 382. { 21. } else { 17. },
        ui.visuals().text_color(),
        page.title(),
    );
    if let Some((main, sub)) = summary {
        label(
            ui,
            text + vec2(0., h * 0.465),
            avail,
            15.,
            ui.visuals().text_color(),
            main,
        );
        label(
            ui,
            text + vec2(0., h * 0.465 + 21.),
            avail,
            12.,
            quiet(ui),
            sub,
        );
    }
    let cta = match (page, summary.is_some()) {
        (Music, false) => "打开曲库",
        (Books, false) => "打开书架",
        (Feeds, false) => "打开订阅",
        (_, false) => "打开",
        _ => continue_label(page),
    };
    let y = if summary.is_some() { h - 22. } else { h * 0.68 };
    let badge = summary.is_none() && avail >= 110.;
    let cta_w = if badge { 110. } else { avail };
    if badge {
        let pill = Rect::from_min_size(text + vec2(0., y - 17.), vec2(cta_w, 34.));
        p.rect_filled(pill, 10, bg.lerp_to_gamma(tint, 0.12 + 0.07 * t));
    }
    let inset = if badge { 12. } else { 0. };
    label(
        ui,
        text + vec2(inset, y),
        cta_w - inset - 20.,
        14.,
        tint,
        cta,
    );
    chevron(ui, text + vec2(cta_w - 14. + t * 3., y), tint);
    if let Some((a, b)) = summary {
        hit.on_hover_text(format!("{a}  {b}")).clicked()
    } else {
        hit.on_hover_text(page.hint()).clicked()
    }
}

fn module_row(ui: &mut Ui, page: Page, summary: Option<&(String, String)>, home: bool) -> bool {
    let w = ui.available_width().max(1.);
    let (r, hit) = button(ui, w, if home { 77. } else { 69. }, page.title());
    let active = hit.hovered() || hit.has_focus();
    let t = ui
        .ctx()
        .animate_bool_with_time(hit.id.with("module"), active, 0.13);
    let tint = tone(page, ui.visuals().dark_mode);
    let fill = ui.visuals().window_fill;
    let p = ui.painter();
    p.rect_filled(r, 12, fill.lerp_to_gamma(tint, 0.025 + 0.065 * t));
    p.rect_stroke(
        r,
        12,
        egui::Stroke::new(
            1_f32,
            ui.visuals().window_stroke.color.lerp_to_gamma(tint, t),
        ),
        egui::StrokeKind::Inside,
    );
    let mid = r.left_center() + vec2(33., 0.);
    p.rect_filled(
        Rect::from_center_size(mid, vec2(40., 40.)),
        12,
        fill.lerp_to_gamma(tint, 0.16 + 0.06 * t),
    );
    glyph(ui, page, mid, tint);
    let origin = r.left_center() + vec2(65., 0.);
    let short = summary
        .map(|(a, b)| {
            if b.is_empty() {
                a.clone()
            } else {
                format!("{a}   ·   {b}")
            }
        })
        .unwrap_or_else(|| page.hint().to_owned());
    label(
        ui,
        origin - vec2(0., if summary.is_some() { 11. } else { 0. }),
        w - 95.,
        17.,
        ui.visuals().text_color(),
        page.title(),
    );
    if summary.is_some() {
        label(ui, origin + vec2(0., 12.), w - 95., 13., quiet(ui), &short);
    }
    chevron(
        ui,
        r.right_center() - vec2(21. - 3. * t, 0.),
        if active { tint } else { quiet(ui) },
    );
    hit.on_hover_text(short).clicked()
}

fn continue_tile(ui: &mut Ui, page: Page, main: &str, detail: &str, height: f32) -> bool {
    let (r, resp) = button(
        ui,
        ui.available_width(),
        height,
        &format!("{} {}", page.title(), continue_label(page)),
    );
    let focus = resp.hovered() || resp.has_focus();
    let p = ui.painter();
    let tint = tone(page, ui.visuals().dark_mode);
    let surface = ui.visuals().window_fill;
    let bg = if focus {
        surface.lerp_to_gamma(tint, 0.08)
    } else {
        surface.lerp_to_gamma(tint, 0.035)
    };
    p.rect_filled(r, 16, bg);
    p.rect_stroke(
        r,
        16,
        egui::Stroke::new(
            if focus { 1.45_f32 } else { 1.0_f32 },
            if focus {
                tint
            } else {
                bg.lerp_to_gamma(quiet(ui), 0.21)
            },
        ),
        egui::StrokeKind::Inside,
    );
    let l = r.left_top() + vec2(15., 0.);
    let pill = Rect::from_min_size(pos2(r.right() - 93., r.top() + 11.), vec2(78., 24.));
    p.rect_filled(pill, 12, bg.lerp_to_gamma(tint, 0.15));
    label(
        ui,
        pill.left_center() + vec2(8., 0.),
        pill.width() - 12.,
        12.,
        tint,
        continue_label(page),
    );
    label(
        ui,
        l + vec2(0., 23.),
        r.width() - 118.,
        12.5,
        tint,
        page.title(),
    );
    label(
        ui,
        l + vec2(0., 46.),
        r.width() - 30.,
        16.5,
        ui.visuals().text_color(),
        main,
    );
    label(
        ui,
        l + vec2(0., height - 20.),
        r.width() - 30.,
        13.,
        quiet(ui),
        detail,
    );
    resp.on_hover_text(format!("{main}\n{detail}").trim())
        .clicked()
}

fn section(ui: &mut Ui, title: &str) {
    ui.horizontal(|ui| {
        let (mark, _) = ui.allocate_exact_size(vec2(4., 16.), egui::Sense::hover());
        ui.painter().rect_filled(mark, 2, accent(ui));
        ui.label(RichText::new(title).size(19.).strong());
    });
}

fn tile(ui: &mut Ui, page: Page, summary: Option<&(String, String)>, height: f32) -> bool {
    let (a, b) = summary
        .map(|(a, b)| (a.as_str(), b.as_str()))
        .unwrap_or((page.hint(), ""));
    let (r, resp) = button(ui, ui.available_width(), height, page.title());
    let p = ui.painter();
    let focus = resp.hovered() || resp.has_focus();
    let tint = tone(page, ui.visuals().dark_mode);
    let surface = ui.visuals().window_fill;
    let bg = if focus {
        surface.lerp_to_gamma(tint, 0.06)
    } else {
        surface
    };
    p.rect_filled(r, 16, bg);
    let border = if focus {
        tint
    } else {
        bg.lerp_to_gamma(quiet(ui), 0.21)
    };
    p.rect_stroke(
        r,
        16,
        egui::Stroke::new(if focus { 1.45f32 } else { 1.0f32 }, border),
        egui::StrokeKind::Inside,
    );
    let l = r.left_top() + vec2(17., 0.);
    let icon = l + vec2(19., 33.);
    p.rect_filled(
        Rect::from_center_size(icon, vec2(38., 38.)),
        13,
        bg.lerp_to_gamma(tint, 0.13),
    );
    glyph(ui, page, icon, tint);
    let fg = ui.visuals().text_color();
    label(
        ui,
        l + vec2(51., 33.),
        r.width() - 104.,
        17.,
        fg,
        page.title(),
    );
    if summary.is_some() && r.width() >= 226. {
        let caption = match page {
            Books => "去书架",
            Music => "去播放",
            Feeds => "去阅读",
            _ => "",
        };
        if !caption.is_empty() {
            label(
                ui,
                r.right_top() + vec2(-82., 33.),
                46.,
                13.5,
                tint,
                caption,
            );
        }
    }
    let end = r.right_top() + vec2(-23., 33.);
    p.add(egui::Shape::line(
        vec![end - vec2(2., 5.), end + vec2(3., 0.), end + vec2(-2., 5.)],
        egui::Stroke::new(1.5f32, if focus { tint } else { quiet(ui) }),
    ));
    label(
        ui,
        l + vec2(
            0.,
            if b.is_empty() {
                height * 0.73
            } else {
                height - 49.
            },
        ),
        r.width() - 34.,
        if summary.is_none() { 15. } else { 17. },
        if summary.is_none() { quiet(ui) } else { fg },
        a,
    );
    if !b.is_empty() {
        label(
            ui,
            l + vec2(0., height - 23.),
            r.width() - 34.,
            13.5,
            quiet(ui),
            b,
        );
    }
    resp.on_hover_text(format!("{a}\n{b}").trim()).clicked()
}

#[test]
fn desk_rows_balance_short_final_groups_on_laptop_widths() {
    assert_eq!(grid_columns(1032., 4), 2);
    assert_eq!(grid_columns(1032., 3), 3);
    assert_eq!(grid_columns(1032., 5), 3);
    assert_eq!(grid_columns(680., 3), 2);
    assert_eq!(grid_columns(365., 4), 1);
    assert_eq!(grid_columns(1340., 4), 4);
    assert_eq!(grid_columns(1340., 0), 1);
}
