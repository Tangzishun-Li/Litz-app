use super::{
    pages::{Page, MODULES},
    paint::*,
    prefs::live,
    settings::Section,
    Shell,
};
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
                let narrow = ui.available_width() < 480.;
                ui.horizontal_wrapped(|ui| {
                    ui.heading(self.current.title());
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui
                            .button(if home {
                                if narrow {
                                    "编辑"
                                } else {
                                    "编辑工作台"
                                }
                            } else {
                                "管理模块"
                            })
                            .clicked()
                        {
                            self.settings.section = if home {
                                Section::Cards
                            } else {
                                Section::Modules
                            };
                            self.go(Settings);
                        }
                        if home
                            && live(&self.store, Sync)
                            && ui
                                .button(if narrow { "同步" } else { "同步与互传" })
                                .clicked()
                        {
                            self.go(Sync);
                        }
                        #[cfg(windows)]
                        if home
                            && live(&self.store, Tools)
                            && ui
                                .button(if narrow { "本机" } else { "本机管理" })
                                .clicked()
                        {
                            if let Some(tools) = self.sessions.tools.as_mut() {
                                tools.open_host();
                            }
                            self.go(Tools);
                        }
                        if home
                            && ui
                                .button("开机自启")
                                .on_hover_text("查看登录启动设置")
                                .clicked()
                        {
                            self.settings.show_startup();
                            self.go(Settings);
                        }
                    });
                });
                ui.add_space(6.);
                if home {
                    self.hero(ui);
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
                            ui.weak("已有加密连接文件？一次接入监控、订阅、飞牛和同步。");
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
                    for group in [Books.section(), Blog.section(), Devices.section()] {
                        let rows: Vec<_> = MODULES
                            .into_iter()
                            .filter(|p| p.section() == group && live(&self.store, *p))
                            .collect();
                        if !rows.is_empty() {
                            section(ui, group);
                            self.grid(ui, &rows);
                            ui.add_space(10.);
                        }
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

    fn hero(&mut self, ui: &mut Ui) {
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
                None => "从收藏馆开始".to_owned(),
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
            .unwrap_or_else(|| {
                if recent.is_none() {
                    "挑选一个模块，即可在本机使用".into()
                } else {
                    target.hint().into()
                }
            });
        let w = ui.available_width();
        let h = (w * 0.225).clamp(178., 248.);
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
        let width = if w < 520. { w - 2. * inset } else { w * 0.55 };
        let center = r.height() * 0.43;
        let c = C::from_rgb(209, 241, 233);
        label(ui, left + vec2(0., center - 43.), width, 14., c, &date);
        label(
            ui,
            left + vec2(0., center - 5.),
            width,
            if w < 450. { 23. } else { 29. },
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
        let action = Rect::from_min_size(left + vec2(0., h - 53.), vec2(116., 34.));
        ui.painter().rect_filled(
            action,
            17,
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
        let columns = match ui.available_width() {
            w if w >= 1380. => 4,
            w if w >= 795. => 3,
            w if w >= 510. => 2,
            _ => 1,
        };
        ui.scope(|ui| {
            ui.spacing_mut().item_spacing = vec2(14., 14.);
            for row in items.chunks(columns) {
                ui.columns(columns, |cells| {
                    let cards: Vec<_> = row
                        .iter()
                        .map(|p| {
                            if *p == Ledger {
                                self.ledger_preview.clone()
                            } else {
                                p.card_summary(&self.store)
                            }
                        })
                        .collect();
                    let height = if cards.iter().flatten().any(|(_, detail)| !detail.is_empty()) {
                        128.
                    } else {
                        106.
                    };
                    for ((&page, data), ui) in row.iter().zip(&cards).zip(cells) {
                        if tile(ui, page, data.as_ref(), height) {
                            self.go(page);
                        }
                    }
                });
            }
        });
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
