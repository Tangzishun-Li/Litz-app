use super::{
    pages::{Page, MODULES},
    paint::*,
    prefs::live,
    Shell,
};
use egui::{vec2, Align, Context, Key, Modifiers, Rect, RichText, Ui};
use Page::*;

#[derive(Default)]
pub(super) struct Search {
    pub draft: String,
    cursor: usize,
    focused: bool,
}

pub(super) const MOD: &str = if cfg!(target_os = "macos") {
    "⌘"
} else {
    "Ctrl+"
};

impl Shell {
    pub(super) fn start_search(&mut self) {
        self.search = Some(Search {
            draft: self.query.clone(),
            ..Search::default()
        });
    }
    pub(super) fn shortcuts(&mut self, ctx: &Context) {
        let key = |m, k| ctx.input_mut(|i| i.consume_key(m, k));
        if key(Modifiers::COMMAND, Key::K) {
            self.start_search();
        }
        if self.search.is_some() {
            return;
        }
        if key(Modifiers::COMMAND, Key::Comma) {
            self.go(Settings);
        }
        if key(Modifiers::COMMAND, Key::Num0) {
            self.go(Library);
        }
        for (k, p) in [Key::Num1, Key::Num2, Key::Num3, Key::Num4, Key::Num5]
            .into_iter()
            .zip([
                Home,
                self.prefs.dock[0],
                self.prefs.dock[1],
                self.prefs.dock[2],
                Settings,
            ])
        {
            if key(Modifiers::COMMAND, k) && live(&self.store, p) {
                self.go(p);
            }
        }
        if ctx.memory(|m| m.any_popup_open() || m.top_modal_layer().is_some()) {
            return;
        }
        if (!ctx.wants_keyboard_input()
            && (key(Modifiers::ALT, Key::ArrowLeft) || key(Modifiers::NONE, Key::Escape)))
            || ctx.input(|i| i.pointer.button_clicked(egui::PointerButton::Extra1))
        {
            self.back();
        }
    }

    pub(super) fn sidebar(&mut self, ctx: &Context) {
        if self.current == Page::Books && self.sessions.books.as_ref().is_some_and(|b| b.focused())
        {
            return;
        }
        let compact = self.prefs.compact || ctx.screen_rect().width() < 980.;
        let width = if compact { 72. } else { 204. };
        let bg = ctx.style().visuals.window_fill;
        egui::SidePanel::left("nav")
            .resizable(false)
            .exact_width(width)
            .show_separator_line(false)
            .frame(
                egui::Frame::new()
                    .fill(bg)
                    .inner_margin(egui::Margin::symmetric(10, 12)),
            )
            .show(ctx, |ui| {
                ui.spacing_mut().item_spacing.y = 4.;
                if !self.integrated_title() {
                    let (brand, response) = button(ui, ui.available_width(), 52., "Litz · 工作台");
                    let logo =
                        Rect::from_center_size(brand.left_center() + vec2(26., 0.), vec2(40., 40.));
                    // The shared cat master carries its own transparent rounded plate;
                    // do not clip it a second time.
                    egui::Image::new((self.art.logo.id(), logo.size())).paint_at(ui, logo);
                    if !compact {
                        label(
                            ui,
                            brand.left_center() + vec2(56., -5.),
                            72.,
                            25.,
                            ui.visuals().strong_text_color(),
                            "Litz",
                        );
                        label(
                            ui,
                            brand.left_center() + vec2(57., 15.),
                            116.,
                            12.,
                            quiet(ui),
                            "桌面预览版",
                        );
                    }
                    if response.clicked() {
                        self.go(Home);
                    }
                    ui.add_space(8.);
                }
                let h = (ui.available_height() - 54.).max(80.);
                crate::scroll::vertical()
                    .max_height(h)
                    .auto_shrink([false, false])
                    .id_salt("nav-list")
                    .show(ui, |ui| {
                        self.nav_row(ui, Home, compact, Some(1));
                        for (index, page) in self.prefs.dock.into_iter().enumerate() {
                            if live(&self.store, page) {
                                self.nav_row(ui, page, compact, Some(index + 2));
                            }
                        }
                        ui.add_space(8.);
                        ui.separator();
                        if !self.prefs.dock.contains(&Library) {
                            self.nav_row(ui, Library, compact, Some(0));
                        }
                        let mut section = "";
                        for page in MODULES {
                            if !live(&self.store, page) || self.prefs.dock.contains(&page) {
                                continue;
                            }
                            if section != page.section() && compact && !section.is_empty() {
                                ui.separator();
                            }
                            if section != page.section() && !compact {
                                ui.add_space(7.);
                                ui.horizontal(|ui| {
                                    ui.add_space(12.);
                                    ui.label(
                                        RichText::new(page.section()).size(12.5).color(quiet(ui)),
                                    );
                                });
                            }
                            section = page.section();
                            self.nav_row(ui, page, compact, None);
                        }
                    });
                ui.separator();
                self.nav_row(ui, Settings, compact, Some(5));
            });
    }

    fn nav_row(&mut self, ui: &mut Ui, page: Page, compact: bool, shortcut: Option<usize>) {
        let (r, response) = button(
            ui,
            ui.available_width(),
            if compact { 40. } else { 37. },
            page.title(),
        );
        let chosen = self.current == page;
        if chosen && page != Settings {
            let key = egui::Id::new("litz.active-nav");
            let current = (page, ui.clip_rect().height() as u32, compact);
            let changed = ui.data_mut(|data| {
                let prev = data.get_temp::<(Page, u32, bool)>(key);
                data.insert_temp(key, current);
                prev != Some(current)
            });
            if changed {
                response.scroll_to_me_animation(None, egui::style::ScrollAnimation::none());
            }
        }
        let color = if chosen {
            accent(ui)
        } else {
            ui.visuals().text_color()
        };
        let focus = response.has_focus() || response.hovered();
        if chosen || focus {
            ui.painter().rect_filled(
                r,
                12,
                if chosen {
                    ui.visuals().selection.bg_fill
                } else {
                    ui.visuals().faint_bg_color
                },
            );
        }
        glyph(
            ui,
            page,
            if compact {
                r.center()
            } else {
                r.left_center() + vec2(24., 0.)
            },
            if chosen { color } else { quiet(ui) },
        );
        let key = shortcut.map(|n| format!("{MOD}{n}")).unwrap_or_default();
        if !compact {
            label(
                ui,
                r.left_center() + vec2(46., 0.),
                r.width() - 50. - if shortcut.is_some() { 52. } else { 0. },
                16.,
                color,
                page.title(),
            );
            if shortcut.is_some() {
                label(
                    ui,
                    r.right_center() - vec2(47., 0.),
                    45.,
                    12.,
                    quiet(ui),
                    &key,
                );
            }
        }
        if response
            .on_hover_text(format!("{}  {key}", page.title()))
            .clicked()
        {
            self.go(page);
        }
    }

    pub(super) fn top(&mut self, ctx: &Context) {
        let gap = if ctx.screen_rect().width() < 820. {
            14
        } else {
            24
        };
        egui::TopBottomPanel::top("main_header")
            .show_separator_line(false)
            .frame(
                egui::Frame::new()
                    .fill(ctx.style().visuals.panel_fill)
                    .inner_margin(egui::Margin {
                        left: gap,
                        right: gap,
                        top: 15,
                        bottom: 1,
                    }),
            )
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    let (r, back) = button(ui, 32., 36., "返回");
                    if back.hovered() {
                        ui.painter().rect_filled(r, 10, ui.visuals().window_fill);
                    }
                    let pt = r.center();
                    ui.painter().add(egui::Shape::line(
                        vec![pt + vec2(3., -7.), pt - vec2(4., 0.), pt + vec2(3., 7.)],
                        egui::Stroke::new(2.0f32, quiet(ui)),
                    ));
                    if back.on_hover_text("返回  Alt+←").clicked() {
                        self.back();
                    }
                    if ui.available_width() > 490. {
                        ui.label(
                            RichText::new(self.current.section())
                                .size(14.)
                                .color(quiet(ui)),
                        );
                        ui.label(RichText::new("/").color(quiet(ui)));
                        ui.strong(self.current.title());
                    }
                    ui.with_layout(egui::Layout::right_to_left(Align::Center), |ui| {
                        if !self.query.is_empty() && ui.small_button("清除").clicked() {
                            self.query.clear();
                        }
                        let (r, search) =
                            button(ui, ui.available_width().min(340.), 36., "全局搜索");
                        ui.painter().rect_filled(r, 14, ui.visuals().window_fill);
                        let c = if search.hovered() {
                            accent(ui)
                        } else {
                            quiet(ui)
                        };
                        let center = r.left_center() + vec2(19., -1.);
                        ui.painter()
                            .circle_stroke(center, 6., egui::Stroke::new(1.6f32, c));
                        ui.painter().line_segment(
                            [center + vec2(4., 4.), center + vec2(9., 9.)],
                            egui::Stroke::new(1.6f32, c),
                        );
                        label(
                            ui,
                            r.left_center() + vec2(37., 0.),
                            r.width() - 100.,
                            14.5,
                            c,
                            if self.query.is_empty() {
                                "搜索模块与内容"
                            } else {
                                &self.query
                            },
                        );
                        label(
                            ui,
                            r.right_center() - vec2(56., 0.),
                            52.,
                            12.5,
                            c,
                            &format!("{MOD}K"),
                        );
                        if search.clicked() {
                            self.start_search();
                        }
                    });
                });
            });
    }

    pub(super) fn ledger_search_blocked(&self) -> bool {
        #[cfg(windows)]
        {
            self.current == Page::Ledger
                && self
                    .sessions
                    .ledger
                    .as_ref()
                    .is_some_and(|ledger| ledger.search_blocked())
        }
        #[cfg(not(windows))]
        {
            false
        }
    }

    pub(super) fn scrub_ledger_search(&mut self, was_blocked: bool, blocked: bool) -> bool {
        if self.current != Page::Ledger || !blocked || (was_blocked && self.query.is_empty()) {
            return false;
        }
        // A lock also invalidates a pending search draft and its suggestions.
        // A new, empty global search can still navigate to a different module.
        let dirty = !self.query.is_empty() || self.search.is_some();
        self.query.clear();
        self.search = None;
        dirty
    }

    pub(super) fn results(&self, draft: &str) -> Vec<(Page, bool)> {
        let mut rows = vec![];
        let needle = draft.trim().to_lowercase();
        for p in Page::all().filter(|&p| live(&self.store, p)) {
            if p.matches(&needle) {
                rows.push((p, false));
            } else if p
                .summary(&self.store)
                .is_some_and(|(a, b)| format!("{a} {b}").to_lowercase().contains(&needle))
            {
                rows.push((p, true));
            }
        }
        rows.sort_by_key(|(p, _)| {
            (
                !p.title().eq_ignore_ascii_case(&needle) && p.id() != needle,
                *p != self.current,
            )
        });
        for p in [
            Books, Music, Feeds, Interests, Blog, Devices, Ai, Nodes, Ledger,
        ] {
            if p == Ledger && (self.current != Ledger || self.ledger_search_blocked()) {
                continue;
            }
            if live(&self.store, p) && !needle.is_empty() && !rows.iter().any(|(q, _)| *q == p) {
                rows.push((p, true));
            }
        }
        if !needle.is_empty() && self.current == Ledger {
            if let Some(i) = rows.iter().position(|(p, filter)| *p == Ledger && *filter) {
                rows.swap(0, i);
            }
        }
        rows
    }

    pub(super) fn palette(&mut self, ctx: &Context) {
        let Some(mut panel) = self.search.take() else {
            return;
        };
        let mut chosen = None;
        let enter = ctx.input_mut(|i| i.consume_key(Modifiers::NONE, Key::Enter));
        let popup = egui::Modal::new("jump".into()).show(ctx, |ui| {
            ui.set_width((ctx.screen_rect().width() - 80.).clamp(180., 540.));
            let mut output = egui::TextEdit::singleline(&mut panel.draft)
                .char_limit(160)
                .hint_text("搜索名称、摘要，或在模块中查找")
                .desired_width(ui.available_width())
                .show(ui);
            output.state.clear_undoer();
            output.state.store(ui.ctx(), output.response.id);
            let input = output.response;
            if !panel.focused {
                input.request_focus();
                panel.focused = true;
            }
            if input.changed() {
                panel.cursor = 0;
            }
            let rows = self.results(&panel.draft);
            if rows.is_empty() {
                ui.label("没有匹配的入口");
                return;
            }
            let (down, up) =
                ctx.input(|i| (i.key_pressed(Key::ArrowDown), i.key_pressed(Key::ArrowUp)));
            panel.cursor = if up {
                (panel.cursor + rows.len() - 1) % rows.len()
            } else {
                (panel.cursor + down as usize) % rows.len()
            };
            if enter {
                chosen = Some(rows[panel.cursor]);
            }
            crate::scroll::vertical()
                .max_height((ctx.screen_rect().height() * 0.58).min(420.))
                .show(ui, |ui| {
                    for (index, (p, filter)) in rows.into_iter().enumerate() {
                        let (r, response) = button(ui, ui.available_width(), 38., p.title());
                        if panel.cursor == index || response.hovered() {
                            ui.painter()
                                .rect_filled(r, 10, ui.visuals().selection.bg_fill);
                            if panel.cursor == index && (up || down || input.changed()) {
                                response.scroll_to_me(None);
                            }
                        }
                        glyph(ui, p, r.left_center() + vec2(22., 0.), accent(ui));
                        let title = if filter {
                            format!("在{}中查找", p.title())
                        } else {
                            p.title().to_owned()
                        };
                        label(
                            ui,
                            r.left_center() + vec2(46., 0.),
                            r.width() - 55.,
                            15.,
                            ui.visuals().text_color(),
                            &title,
                        );
                        if !filter && r.width() > 360. {
                            label(
                                ui,
                                r.left_center() + vec2(180., 0.),
                                r.width() - 190.,
                                13.,
                                quiet(ui),
                                p.hint(),
                            );
                        }
                        if response.clicked() {
                            chosen = Some((p, filter));
                        }
                    }
                });
        });
        if let Some((p, filter)) = chosen {
            self.open(
                p,
                if filter {
                    panel.draft.trim().to_owned()
                } else {
                    String::new()
                },
                true,
            );
            ctx.request_repaint();
        } else if !popup.should_close() {
            self.search = Some(panel);
        }
    }
}
