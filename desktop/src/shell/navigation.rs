use super::{
    pages::{Page, MODULES},
    paint::*,
    prefs::live,
    Shell,
};
use crate::desktop_ui;
use egui::{vec2, Align, Context, Key, Modifiers, Rect, RichText, Ui};
use egui::{Color32 as C, Stroke, StrokeKind};
use Page::*;

#[derive(Default)]
pub(super) struct Search {
    pub draft: String,
    cursor: usize,
    input_id: Option<egui::Id>,
    composing: bool,
}

pub(super) const RAIL: C = C::from_rgb(19, 49, 60);
const RAIL_HINT: C = C::from_rgb(165, 197, 201);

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
        if key(Modifiers::COMMAND, Key::K) && self.search.is_none() {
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
        let bg = RAIL;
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
                let rail = ui.max_rect().expand2(vec2(10., 12.));
                let mut ocean = egui::Mesh::default();
                let deep = C::from_rgb(13, 38, 53);
                ocean.colored_vertex(rail.left_top(), RAIL);
                ocean.colored_vertex(rail.right_top(), RAIL);
                ocean.colored_vertex(rail.left_bottom(), deep);
                ocean.colored_vertex(rail.right_bottom(), C::from_rgb(17, 52, 63));
                ocean.add_triangle(0, 1, 2);
                ocean.add_triangle(1, 2, 3);
                ui.painter().add(ocean);
                ui.visuals_mut().widgets.noninteractive.bg_stroke =
                    Stroke::new(1_f32, C::from_white_alpha(27));
                ui.spacing_mut().item_spacing.y = 3.;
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
                            C::WHITE,
                            "Litz",
                        );
                        label(
                            ui,
                            brand.left_center() + vec2(57., 15.),
                            116.,
                            12.,
                            RAIL_HINT,
                            "桌面版",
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
                                        RichText::new(page.section()).size(12.).color(RAIL_HINT),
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
            if compact { 42. } else { 39. },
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
        let focus = response.has_focus() || response.hovered();
        let color = if chosen {
            C::from_rgb(15, 59, 60)
        } else {
            C::from_rgb(229, 240, 241)
        };
        let hover = ui
            .ctx()
            .animate_bool_with_time(response.id.with("nav-light"), focus, 0.12);
        let fill = if chosen {
            C::from_rgb(164, 231, 208)
        } else {
            C::from_white_alpha((hover * 22.) as u8)
        };
        if chosen || hover > 0. {
            ui.painter().rect_filled(r, 11, fill);
        }
        if response.has_focus() {
            ui.painter().rect_stroke(
                r.shrink(1.),
                10,
                Stroke::new(1.5_f32, C::WHITE),
                StrokeKind::Inside,
            );
        }
        let icon = if compact {
            r.center()
        } else {
            r.left_center() + vec2(23., 0.)
        };
        glyph(
            ui,
            page,
            icon,
            if chosen {
                color
            } else if focus {
                C::WHITE
            } else {
                RAIL_HINT
            },
        );
        let key = shortcut.map(|n| format!("{MOD}{n}")).unwrap_or_default();
        if !compact {
            label(
                ui,
                r.left_center() + vec2(45. + hover * 2., 0.),
                r.width() - 52. - if shortcut.is_some() { 45. } else { 0. },
                15.5,
                color,
                page.title(),
            );
            if shortcut.is_some() {
                let mid = r.right_center() - vec2(29., 0.);
                let cap = Rect::from_center_size(mid, vec2(43., 21.));
                ui.painter().rect_filled(
                    cap,
                    6,
                    if chosen {
                        C::from_black_alpha(10)
                    } else {
                        C::from_white_alpha(12)
                    },
                );
                ui.painter().text(
                    mid,
                    egui::Align2::CENTER_CENTER,
                    &key,
                    egui::FontId::proportional(11.5),
                    if chosen { color } else { RAIL_HINT },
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
                        ui.painter().rect_filled(r, 10, ui.visuals().window_fill);
                        ui.painter().rect_stroke(
                            r,
                            10,
                            if search.hovered() {
                                ui.visuals().selection.stroke
                            } else {
                                ui.visuals().window_stroke
                            },
                            StrokeKind::Inside,
                        );
                        let c = if search.hovered() {
                            accent(ui)
                        } else {
                            quiet(ui)
                        };
                        desktop_ui::lens(ui, r.left_center() + vec2(19., 0.), 18., c);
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
                        if r.width() >= 130. {
                            keycap(
                                ui,
                                Rect::from_center_size(
                                    r.right_center() - vec2(34., 0.),
                                    vec2(51., 22.),
                                ),
                                &format!("{MOD}K"),
                                search.hovered(),
                            );
                        }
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
        // Let the IME consume candidate navigation and commit keys before the command list.
        let mut ime = panel.composing;
        ctx.input(|i| {
            for event in &i.events {
                if let egui::Event::Ime(event) = event {
                    match event {
                        egui::ImeEvent::Preedit(text) => {
                            panel.composing = !text.is_empty();
                            ime |= panel.composing;
                        }
                        egui::ImeEvent::Commit(_) => {
                            panel.composing = false;
                            ime = true;
                        }
                        egui::ImeEvent::Disabled => panel.composing = false,
                        egui::ImeEvent::Enabled => {}
                    }
                }
            }
        });
        // egui normally blurs a single-line editor on Enter, and closes a modal on Esc.
        // Keep the IME events (including an empty preedit) but do not act twice on those keys.
        if ime {
            let cancel = ctx.input_mut(|i| {
                i.consume_key(Modifiers::NONE, Key::Enter);
                i.consume_key(Modifiers::NONE, Key::Escape)
            });
            if cancel {
                panel.composing = false;
                if let Some(id) = panel.input_id {
                    ctx.memory_mut(|m| m.request_focus(id));
                }
            }
        }
        let opening = panel.input_id.is_none();
        let typing = panel
            .input_id
            .is_some_and(|id| ctx.memory(|m| m.has_focus(id)));
        let press = |key| typing && !ime && ctx.input_mut(|i| i.consume_key(Modifiers::NONE, key));
        let (enter, down, up) = (
            press(Key::Enter),
            press(Key::ArrowDown),
            press(Key::ArrowUp),
        );
        let screen = ctx.screen_rect();
        let dark = ctx.style().visuals.dark_mode;
        let popup_id = egui::Id::new("jump");
        // Keyboard search must be immediately readable over photos and the underlying title.
        let area = egui::Modal::default_area(popup_id).fade_in(false).anchor(
            egui::Align2::CENTER_TOP,
            vec2(0., (screen.height() * 0.12).clamp(12., 125.)),
        );
        let mut close = false;
        let popup = egui::Modal::new(popup_id)
            .area(area)
            .backdrop_color(C::from_rgba_unmultiplied(
                7,
                26,
                39,
                if dark { 155 } else { 105 },
            ))
            .frame(
                egui::Frame::new()
                    .fill(ctx.style().visuals.window_fill)
                    .corner_radius(20)
                    .inner_margin(egui::Margin::symmetric(14, 12))
                    .shadow(desktop_ui::shadow(dark))
                    .stroke(ctx.style().visuals.window_stroke),
            )
            .show(ctx, |ui| {
                desktop_ui::theme(ui);
                let width = (screen.width() - 68.).clamp(170., 622.);
                ui.set_width(width);
                ui.spacing_mut().item_spacing.y = 5.;
                let compact = width < 430.;
                let input = ui
                    .horizontal(|ui| {
                        let reserve = if compact { 0. } else { 52. };
                        let input = desktop_ui::search_box(
                            ui,
                            &mut panel.draft,
                            if compact {
                                "搜索…"
                            } else {
                                "搜索模块、书名、歌曲或文章"
                            },
                            width - reserve,
                            160,
                            true,
                        );
                        if !compact {
                            let (r, hit) = button(ui, 42., 32., "关闭搜索");
                            keycap(
                                ui,
                                r.shrink2(vec2(2., 4.)),
                                "Esc",
                                hit.hovered() || hit.has_focus(),
                            );
                            close = hit.on_hover_text("关闭搜索").clicked();
                        }
                        input
                    })
                    .inner;
                panel.input_id = Some(input.id);
                if opening || up || down {
                    input.request_focus();
                }
                if input.changed() {
                    panel.cursor = 0;
                }
                let rows = self.results(&panel.draft);
                let (bar, _) = ui.allocate_exact_size(vec2(width, 26.), egui::Sense::hover());
                let heading = if panel.draft.trim().is_empty() {
                    "快速打开"
                } else {
                    "匹配与查找"
                };
                label(
                    ui,
                    bar.left_center() + vec2(8., 0.),
                    95.,
                    13.,
                    quiet(ui),
                    heading,
                );
                if rows.is_empty() {
                    ui.add_space(8.);
                    ui.vertical_centered(|ui| {
                        ui.label("没有匹配的入口");
                    });
                    ui.add_space(18.);
                    return;
                }
                panel.cursor %= rows.len();
                if up {
                    panel.cursor = (panel.cursor + rows.len() - 1) % rows.len();
                }
                if down {
                    panel.cursor = (panel.cursor + 1) % rows.len();
                }
                if enter {
                    chosen = Some(rows[panel.cursor]);
                }
                const ENTRY: f32 = 46.;
                const GAP: f32 = 3.;
                let available = screen.height() * 0.84 - 169.;
                let count = ((available + GAP) / (ENTRY + GAP)).floor().clamp(1., 8.);
                let height = count * (ENTRY + GAP) - GAP;
                crate::scroll::vertical()
                    .id_salt("jump-results")
                    .auto_shrink([false, true])
                    .max_height(height)
                    .show(ui, |ui| {
                        ui.spacing_mut().item_spacing.y = GAP;
                        for (index, (page, filter)) in rows.into_iter().enumerate() {
                            let title = if filter {
                                format!("在{}中查找", page.title())
                            } else {
                                page.title().to_owned()
                            };
                            let (r, response) =
                                button(ui, (ui.available_width() - 7.).max(1.), ENTRY, &title);
                            if response.gained_focus() {
                                panel.cursor = index;
                            }
                            let selected = index == panel.cursor;
                            if opening && index == 0 {
                                response.scroll_to_me_animation(
                                    Some(Align::Min),
                                    egui::style::ScrollAnimation::none(),
                                );
                            } else if response.gained_focus()
                                || (selected && (up || down || input.changed()))
                            {
                                response.scroll_to_me(None);
                            }
                            if ui.is_rect_visible(r) {
                                let p = ui.painter();
                                if selected || response.hovered() || response.has_focus() {
                                    p.rect_filled(
                                        r,
                                        11,
                                        if selected {
                                            ui.visuals().selection.bg_fill
                                        } else {
                                            ui.visuals().faint_bg_color
                                        },
                                    );
                                }
                                let ink = tone(page, dark);
                                let icon = r.left_center() + vec2(24., 0.);
                                p.rect_filled(
                                    Rect::from_center_size(icon, vec2(32., 32.)),
                                    9,
                                    if selected {
                                        ui.visuals().window_fill
                                    } else {
                                        ui.visuals().window_fill.lerp_to_gamma(ink, 0.11)
                                    },
                                );
                                glyph(ui, page, icon, ink);
                                let title_w = if compact { r.width() - 100. } else { 144. };
                                label(
                                    ui,
                                    r.left_center() + vec2(52., 0.),
                                    title_w,
                                    16.,
                                    if selected {
                                        accent(ui)
                                    } else {
                                        ui.visuals().text_color()
                                    },
                                    &title,
                                );
                                if !compact {
                                    let kind = if filter {
                                        "按关键词筛选"
                                    } else {
                                        match page {
                                            Home => "最近使用",
                                            Library => "全部模块",
                                            Settings => "应用偏好",
                                            _ => page.section(),
                                        }
                                    };
                                    label(
                                        ui,
                                        r.left_center() + vec2(207., 0.),
                                        r.width() - 269.,
                                        13.5,
                                        quiet(ui),
                                        kind,
                                    );
                                }
                                if selected {
                                    let center = r.right_center() - vec2(23., 0.);
                                    let pen = Stroke::new(1.6_f32, accent(ui));
                                    p.add(egui::Shape::line(
                                        vec![
                                            center + vec2(6., -5.),
                                            center + vec2(6., 2.),
                                            center + vec2(-6., 2.),
                                        ],
                                        pen,
                                    ));
                                    p.add(egui::Shape::line(
                                        vec![
                                            center + vec2(-2., -2.),
                                            center + vec2(-6., 2.),
                                            center + vec2(-2., 6.),
                                        ],
                                        pen,
                                    ));
                                }
                            }
                            if response.clicked() {
                                chosen = Some((page, filter));
                            }
                        }
                    });
                if !compact && screen.height() >= 370. {
                    ui.separator();
                    let (r, _) = ui.allocate_exact_size(vec2(width, 26.), egui::Sense::hover());
                    let l = r.left_center();
                    for (x, w, text) in [(19., 24., "↑"), (47., 24., "↓"), (148., 50., "Enter")]
                    {
                        keycap(
                            ui,
                            Rect::from_center_size(l + vec2(x, 0.), vec2(w, 22.)),
                            text,
                            false,
                        );
                    }
                    label(ui, l + vec2(67., 0.), 50., 12.5, quiet(ui), "选择");
                    label(ui, l + vec2(182., 0.), 100., 12.5, quiet(ui), "打开");
                    label(
                        ui,
                        r.right_center() - vec2(62., 0.),
                        57.,
                        12.5,
                        quiet(ui),
                        &format!("{MOD}K"),
                    );
                }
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
        } else if !close && !popup.should_close() {
            self.search = Some(panel);
        }
    }
}

pub(super) fn keycap(ui: &Ui, r: Rect, title: &str, hover: bool) {
    ui.painter().rect_filled(
        r,
        6,
        if hover {
            ui.visuals().selection.bg_fill
        } else {
            ui.visuals().window_fill
        },
    );
    ui.painter()
        .rect_stroke(r, 6, ui.visuals().window_stroke, StrokeKind::Inside);
    ui.painter().text(
        r.center(),
        egui::Align2::CENTER_CENTER,
        title,
        egui::FontId::proportional(12.),
        if hover { accent(ui) } else { quiet(ui) },
    );
}
