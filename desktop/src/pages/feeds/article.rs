use super::*;
use crate::desktop_ui::{art, Scene};
use egui::{Align, Layout, Pos2, Rect, Sense};
use std::collections::HashMap;

const MIN_WIDTH: f32 = 380.;
const MAX_WIDTH: f32 = 2560.;

fn article_width(prefs: &state::Preferences, available: f32) -> f32 {
    let available = available.max(1.);
    if prefs.fit_width {
        available
    } else {
        prefs.width.clamp(MIN_WIDTH, MAX_WIDTH).min(available)
    }
}

pub(super) fn type_controls(ui: &mut Ui, prefs: &mut state::Preferences) -> bool {
    let mut changed = ui
        .add(egui::Slider::new(&mut prefs.font, 14.0..=34.).text("字号"))
        .changed();
    changed |= ui
        .add(egui::Slider::new(&mut prefs.spacing, 1.1..=2.2).text("行距"))
        .changed();
    ui.separator();
    changed |= ui.checkbox(&mut prefs.fit_width, "适应窗口宽度").changed();
    changed |= ui
        .add_enabled(
            !prefs.fit_width,
            egui::Slider::new(&mut prefs.width, MIN_WIDTH..=MAX_WIDTH)
                .fixed_decimals(0)
                .suffix(" px")
                .text("正文宽度"),
        )
        .on_hover_text("拖动滑块或点击数值输入宽度。窗口较窄时自动收缩。")
        .changed();
    changed
}

struct Loaded {
    body: Body,
    full: bool,
    key: Option<String>,
}
pub(super) struct Reader {
    pub id: String,
    queue: Vec<String>,
    reveal_current: bool,
    body: Body,
    task: Option<Job<Loaded>>,
    full: bool,
    supplement: bool,
    status: String,
    seek: Option<f32>,
    extent: f32,
    layout_width: Option<f32>,
    fraction: f32,
    saved: i64,
    find: Option<String>,
    focus_find: bool,
    anchor: Option<usize>,
    goto: bool,
    /// Keep image heights even after texture eviction to stop scroll jumps.
    shapes: HashMap<String, Vec2>,
    focus: Option<String>,
    pub speech: super::super::books::speech::Speech,
    visible_line: usize,
}

impl Reader {
    fn open(
        ctx: &egui::Context,
        entry: &Entry,
        queue: Vec<String>,
        cache: &Cache,
        requested_full: bool,
    ) -> Self {
        let mut reader = Self {
            id: entry.key.clone(),
            queue,
            reveal_current: true,
            body: Body::default(),
            task: None,
            full: false,
            supplement: false,
            status: String::new(),
            seek: Some(entry.progress),
            extent: 0.,
            layout_width: None,
            fraction: entry.progress,
            saved: now_ms(),
            find: None,
            focus_find: false,
            anchor: None,
            goto: false,
            shapes: HashMap::new(),
            focus: None,
            speech: Default::default(),
            visible_line: 0,
        };
        reader.load(ctx, entry, cache, requested_full);
        reader
    }
    fn load(&mut self, ctx: &egui::Context, e: &Entry, cache: &Cache, prefer: bool) {
        self.speech.stop();
        let cache = cache.clone();
        let key = e.body.clone();
        let full = e.full.clone();
        self.status.clear();
        self.supplement = prefer;
        self.task = Some(Job::launch(ctx, move |cancel| {
            cancel.check()?;
            if prefer && !full.is_empty() {
                if let Ok(body) = Body::load(&cache, &full) {
                    return Ok(Loaded {
                        body,
                        full: true,
                        key: None,
                    });
                }
            }
            Ok(Loaded {
                body: Body::load(&cache, &key)?,
                full: false,
                key: None,
            })
        }));
    }

    fn fetch(&mut self, ctx: &egui::Context, e: &Entry, cache: &Cache) {
        let Some(url) = runtime::article(&e.link) else {
            self.status = "原文地址不可用，继续显示订阅内容".into();
            return;
        };
        let cache = cache.clone();
        let len = self.body.chars();
        self.status = "正在补全正文".into();
        self.supplement = false;
        self.task = Some(Job::launch(ctx, move |cancel| {
            let (url, raw) = runtime::get_article(&url, 3 << 20, &cancel)?;
            let body = parser::body(&decode(&raw)?, Some(&url), true);
            if body.chars() <= len || body.chars() < 60 {
                return Err("未找到更完整的正文，已保留订阅内容".into());
            }
            let key = body.cache(&cache, &cancel)?;
            cache.prune();
            Ok(Loaded {
                body,
                full: true,
                key: Some(key),
            })
        }));
    }

    pub fn back(&mut self) -> bool {
        if self.focus.take().is_some() {
            true
        } else if self.find.take().is_some() {
            self.anchor = None;
            true
        } else {
            false
        }
    }
    fn next(&self, offset: isize) -> Option<String> {
        let i = self.queue.iter().position(|k| *k == self.id)?;
        self.queue.get(i.checked_add_signed(offset)?).cloned()
    }

    fn search(&mut self, ui: &mut Ui) {
        let Some(q) = self.find.as_mut() else {
            return;
        };
        let mut close = false;
        ui.horizontal_wrapped(|ui| {
            let width = (ui.available_width() - 340.).clamp(178., 420.);
            let input = crate::desktop_ui::search_limited(ui, q, "查找正文", width, 128);
            if self.focus_find {
                input.request_focus();
                self.focus_find = false;
            }
            let text = q.trim().to_lowercase();
            let hits: Vec<_> = if text.is_empty() {
                vec![]
            } else {
                self.body
                    .lines
                    .iter()
                    .enumerate()
                    .filter(|(_, line)| line.to_lowercase().contains(&text))
                    .map(|(i, _)| i)
                    .collect()
            };
            if input.changed() || self.anchor.is_none() && !hits.is_empty() {
                self.anchor = hits.first().copied();
                self.goto = true;
            }
            let current = self.anchor.and_then(|i| hits.iter().position(|h| *h == i));
            ui.weak(format!("{} / {}", current.map_or(0, |i| i + 1), hits.len()));
            if !hits.is_empty() {
                if ui.button("上一个").clicked() {
                    self.anchor = Some(hits[(current.unwrap_or(0) + hits.len() - 1) % hits.len()]);
                    self.goto = true;
                }
                let enter = input.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                if enter {
                    input.request_focus();
                }
                if ui.button("下一个").clicked() || enter {
                    self.anchor = Some(hits[current.map_or(0, |i| (i + 1) % hits.len())]);
                    self.goto = true;
                }
            }
            close = ui.button("完成").clicked();
        });
        if self.goto {
            self.speech.stop();
        }
        if close {
            self.find = None;
            self.anchor = None;
        }
    }
}

// Allocate from the article column, not the whole desktop (the sidebar can collapse).
fn preview_size(width: f32) -> Option<Vec2> {
    if width <= 330. {
        return None;
    }
    let w = (width * 0.24).clamp(112., 248.);
    Some(Vec2::new(w, (w * 0.60).max(83.)))
}

#[test]
fn article_preview_keeps_room_for_text_and_scales_on_desktop() {
    assert_eq!(preview_size(330.), None);
    let compact = preview_size(340.).unwrap();
    assert_eq!(preview_size(400.), Some(compact));
    let wide = preview_size(1080.).unwrap();
    assert!(340. - compact.x - 14. >= 210.);
    assert!(wide.x > 210. && wide.y > 130.);
    assert_eq!(Some(wide), preview_size(2200.));
}

fn thumb(
    ui: &mut Ui,
    images: &mut Pictures,
    cache: Option<&Cache>,
    src: &str,
    title: &str,
    size: Vec2,
) -> egui::Response {
    let (rect, response) = ui.allocate_exact_size(size, Sense::click());
    if !ui.is_rect_visible(rect) {
        return response;
    }
    let tex = cache.and_then(|dir| {
        let url = media(src, None)?;
        images.load(
            ui.ctx(),
            &digest(url.as_str().as_bytes()),
            false,
            Picture::Online(url, dir.child("media")),
        )
    });
    if let Some(tex) = tex {
        let ts = tex.size_vec2();
        let crop = (rect.width() / ts.x).max(rect.height() / ts.y);
        let uv = Rect::from_center_size(Pos2::new(0.5, 0.5), rect.size() / (ts * crop));
        egui::Image::new((tex.id(), size))
            .uv(uv)
            .corner_radius(9)
            .paint_at(ui, rect);
    } else {
        let color = accent(ui);
        ui.painter()
            .rect_filled(rect, 9, color.gamma_multiply(0.10));
        ui.painter().text(
            rect.center(),
            egui::Align2::CENTER_CENTER,
            title.chars().next().unwrap_or('●'),
            egui::FontId::proportional(15.),
            color,
        );
    }
    response
}

fn welcome(ui: &mut Ui) -> Option<Panel> {
    let mut destination = None;
    let blue = if ui.visuals().dark_mode {
        Color32::from_rgb(30, 52, 70)
    } else {
        Color32::from_rgb(232, 245, 251)
    };
    surface(ui)
        .inner_margin(14)
        .corner_radius(12)
        .fill(blue)
        .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
        .show(ui, |ui| {
            let width = ui.available_width();
            let side_by_side = width >= 610.;
            let image_width = if side_by_side {
                (width * 0.48).min(664.)
            } else {
                width
            };
            let plane = |ui: &mut Ui| {
                let h = image_width / 2.25;
                let size = Vec2::new(image_width, if side_by_side { h } else { h.min(170.) });
                let (r, _) = ui.allocate_exact_size(size, Sense::hover());
                art(ui, r, Scene::News, 9);
            };
            let mut connect = |ui: &mut Ui| {
                ui.label(RichText::new("从喜欢的站点开始").strong().size(21.));
                ui.add_space(3.);
                ui.label("添加订阅链接，导入 OPML，或接续已有阅读账号。");
                ui.add_space(9.);
                ui.horizontal_wrapped(|ui| {
                    if action(ui, "管理订阅源").clicked() {
                        destination = Some(Panel::Subscriptions);
                    }
                    if ui.button("连接 FreshRSS").clicked() {
                        destination = Some(Panel::Settings);
                    }
                });
            };
            if side_by_side {
                ui.horizontal(|ui| {
                    ui.add_space(6.);
                    let text = (ui.available_width() - image_width - ui.spacing().item_spacing.x)
                        .max(180.);
                    ui.allocate_ui_with_layout(
                        Vec2::new(text, 1.),
                        Layout::top_down(Align::Min),
                        |ui| {
                            ui.set_width(text);
                            connect(ui);
                        },
                    );
                    plane(ui);
                });
            } else {
                plane(ui);
                ui.add_space(6.);
                connect(ui);
            }
        });
    destination
}

fn navigation_row(ui: &mut Ui, selected: bool, text: RichText, height: f32) -> egui::Response {
    let size = Vec2::new(ui.available_width(), height);
    ui.allocate_ui_with_layout(size, Layout::top_down_justified(Align::Min), |ui| {
        ui.spacing_mut().interact_size.y = height;
        ui.selectable_label(selected, text)
    })
    .inner
}

fn matching<'a>(feeds: &'a Feeds, q: &str) -> Vec<usize> {
    let filter = feeds.filter;
    let source_names: HashMap<_, _> = feeds.data.sources.iter().map(|s| (&s.id, s)).collect();
    let local = feeds.query.trim().to_lowercase();
    let global = q.trim().to_lowercase();
    feeds
        .data
        .entries
        .iter()
        .enumerate()
        .filter(|(_, e)| {
            if (filter == Filter::Stars && !e.starred) || (filter == Filter::Unread && e.read) {
                return false;
            }
            if !feeds.from.is_empty() && e.source != feeds.from {
                return false;
            }
            let Some(source) = source_names.get(&e.source) else {
                return false;
            };
            if !feeds.group.is_empty() && source.group != feeds.group {
                return false;
            }
            [&local, &global].into_iter().all(|q| {
                q.is_empty()
                    || [&e.title, &e.author, &e.summary, &source.title]
                        .iter()
                        .any(|t| t.to_lowercase().contains(q))
            })
        })
        .map(|(i, _)| i)
        .collect()
}

impl Feeds {
    pub(super) fn leave_article(&mut self) {
        if let Some(reader) = self.reader.take() {
            if let Some(row) = self.data.row_mut(&reader.id) {
                row.progress = reader.fraction;
                self.dirty = true;
            }
        }
    }
    pub(super) fn open_article(
        &mut self,
        ctx: &egui::Context,
        store: &mut Store,
        key: &str,
        queue: Vec<String>,
    ) {
        self.leave_article();
        let Some(e) = self.data.row(key) else {
            self.message = "该文章已移出当前账号".into();
            return;
        };
        let Some(cache) = self.cache.as_ref() else {
            return;
        };
        self.reader = Some(Reader::open(
            ctx,
            e,
            queue,
            cache,
            self.data.prefs.supplement,
        ));
        if self.data.prefs.mark && !e.read {
            self.mark(store, key, Flag::Read, true);
        }
        self.data.last = key.to_owned();
        self.dirty = true;
    }

    pub(super) fn article_tick(&mut self, ctx: &egui::Context, store: &Store) {
        let Some(r) = self.reader.as_mut() else {
            return;
        };
        let Some(row) = self.data.row_mut(&r.id) else {
            return;
        };
        if let Some(result) = r.task.as_ref().and_then(Job::poll) {
            r.task = None;
            match result {
                Ok(done) => {
                    if let Some(hash) = done.key {
                        row.full = hash;
                        self.dirty = true;
                    }
                    r.speech.stop();
                    r.body = done.body;
                    r.full = done.full;
                    r.status.clear();
                    r.anchor = None;
                    if !r.full
                        && r.supplement
                        && (r.body.truncated || r.body.chars() < 700)
                        && !row.link.is_empty()
                        && !store.is_preview()
                    {
                        if let Some(cache) = self.cache.as_ref() {
                            r.fetch(ctx, row, cache);
                        }
                    }
                }
                Err(message) => {
                    r.status = if r.body.lines.is_empty() {
                        "离线正文暂不可用，请刷新订阅或查看原文".into()
                    } else {
                        message
                    };
                    if r.body.lines.is_empty()
                        && r.supplement
                        && !row.link.is_empty()
                        && !store.is_preview()
                    {
                        if let Some(cache) = self.cache.as_ref() {
                            r.fetch(ctx, row, cache);
                        }
                    }
                }
            }
        }
        let now = now_ms();
        if now - r.saved >= 1250 && (row.progress - r.fraction).abs() > 0.003 {
            row.progress = r.fraction;
            self.dirty = true;
            r.saved = now;
        }
    }

    pub(super) fn article_workspace(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let size = ui.available_size();
        let reading = self.reader.is_some();
        let can_show_queue = size.x >= 1020.
            && size.y >= 360.
            && self.reader.as_ref().is_some_and(|r| r.queue.len() > 1);
        let sidebar = if reading {
            can_show_queue && !self.hide_queue
        } else {
            size.x >= 890. && size.y >= 330. && !self.data.sources.is_empty()
        };
        if !sidebar {
            if reading {
                self.article_ui(ui, cx, can_show_queue);
            } else {
                self.articles_ui(ui, cx, false);
            }
            return;
        }
        let width = if reading {
            (size.x * 0.27).clamp(278., 380.)
        } else {
            (size.x * 0.22).clamp(215., 290.)
        };
        ui.horizontal_top(|ui| {
            ui.spacing_mut().item_spacing.x = 12.;
            ui.allocate_ui_with_layout(
                Vec2::new(width, size.y),
                Layout::top_down(Align::Min),
                |ui| {
                    ui.set_width(width);
                    surface(ui)
                        .corner_radius(11)
                        .inner_margin(10)
                        .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
                        .show(ui, |ui| {
                            ui.set_width(ui.available_width());
                            ui.spacing_mut().item_spacing.y = 5.;
                            if reading {
                                self.queue_nav(ui, cx.store);
                            } else {
                                self.source_nav(ui);
                            }
                        });
                },
            );
            let remaining = ui.available_size();
            ui.allocate_ui_with_layout(remaining, Layout::top_down(Align::Min), |ui| {
                ui.set_width(remaining.x);
                if reading {
                    self.article_ui(ui, cx, true);
                } else {
                    self.articles_ui(ui, cx, true);
                }
            });
        });
    }

    fn source_nav(&mut self, ui: &mut Ui) {
        let mut unread = HashMap::<&str, usize>::new();
        for entry in self.data.entries.iter().filter(|e| !e.read) {
            *unread.entry(entry.source.as_str()).or_default() += 1;
        }
        let show_stamp = ui.available_width() >= 177.;
        ui.horizontal(|ui| {
            if show_stamp {
                let (stamp, _) = ui.allocate_exact_size(Vec2::new(77., 43.), Sense::hover());
                art(ui, stamp, Scene::News, 7);
            }
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 2.;
                ui.strong("订阅源");
                if ui
                    .link(format!("管理 · {}", self.data.sources.len()))
                    .clicked()
                {
                    self.panel = Panel::Subscriptions;
                }
            });
        });
        let width = ui.available_width();
        ui.push_id(("rss-nav-search", &self.accounts.current), |ui| {
            crate::desktop_ui::search(ui, &mut self.nav_query, "筛选来源", width);
        });
        let query = self.nav_query.trim().to_lowercase();
        let sources: Vec<_> = self
            .data
            .sources
            .iter()
            .filter(|s| self.group.is_empty() || s.group == self.group)
            .filter(|s| {
                query.is_empty()
                    || s.title.to_lowercase().contains(&query)
                    || s.group.to_lowercase().contains(&query)
            })
            .collect();
        if ui
            .selectable_label(self.from.is_empty(), "全部来源")
            .clicked()
        {
            self.from.clear();
            self.shown = 40;
        }
        ui.separator();
        let row_height = ui.spacing().interact_size.y.max(34.);
        crate::scroll::vertical()
            .id_salt((
                "rss-source-nav",
                &self.accounts.current,
                &self.group,
                &self.nav_query,
            ))
            .auto_shrink([false, false])
            .show_rows(ui, row_height, sources.len(), |ui, range| {
                ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Truncate);
                for i in range {
                    let source = sources[i];
                    let count = unread.get(source.id.as_str()).copied().unwrap_or(0);
                    let label = if count > 0 {
                        RichText::new(format!("{count}  ·  {}", source.title)).strong()
                    } else {
                        RichText::new(&source.title)
                    };
                    ui.push_id(&source.id, |ui| {
                        let selected = self.from == source.id;
                        if navigation_row(ui, selected, label, row_height)
                            .on_hover_text(format!("{}  ·  未读 {count} 篇", source.title))
                            .clicked()
                        {
                            self.from = if selected {
                                String::new()
                            } else {
                                source.id.clone()
                            };
                            self.shown = 40;
                        }
                    });
                }
            });
    }

    fn queue_nav(&mut self, ui: &mut Ui, store: &mut Store) {
        let Some(reader) = self.reader.as_mut() else {
            return;
        };
        // The queue is a snapshot. Opening an unread item may mark it read,
        // so repeating the live filter would lose our selection immediately.
        let lookup: HashMap<_, _> = self.data.entries.iter().map(|e| (&e.key, e)).collect();
        let rows: Vec<_> = reader
            .queue
            .iter()
            .filter_map(|k| lookup.get(k).copied())
            .collect();
        let current = rows.iter().position(|e| e.key == reader.id);
        ui.horizontal_wrapped(|ui| {
            ui.strong("阅读列表");
            ui.weak(format!("{} / {}", current.map_or(0, |n| n + 1), rows.len()));
        });
        ui.separator();
        let mut jump = None;
        let height = ui.spacing().interact_size.y.max(38.);
        let mut scroll = crate::scroll::vertical()
            .id_salt(("rss-queue", &self.accounts.current))
            .auto_shrink([false, false]);
        if std::mem::take(&mut reader.reveal_current) {
            if let Some(n) = current {
                let top = n as f32 * (height + ui.spacing().item_spacing.y);
                scroll =
                    scroll.vertical_scroll_offset((top - ui.available_height() * 0.32).max(0.));
            }
        }
        scroll.show_rows(ui, height, rows.len(), |ui, range| {
            ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Truncate);
            for i in range {
                let e = rows[i];
                ui.push_id(&e.key, |ui| {
                    let text = if e.starred {
                        format!("★  {}", e.title)
                    } else {
                        e.title.clone()
                    };
                    let label = if e.read {
                        RichText::new(text)
                    } else {
                        RichText::new(text).strong()
                    };
                    let hit = navigation_row(ui, e.key == reader.id, label, height);
                    if hit.on_hover_text(&e.title).clicked() && e.key != reader.id {
                        jump = Some(e.key.clone());
                    }
                });
            }
        });
        if let Some(id) = jump {
            let queue = reader.queue.clone();
            self.open_article(ui.ctx(), store, &id, queue);
        }
    }

    fn articles_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>, sidebar: bool) {
        let mut open = None;
        let mut mark = None;
        let search_width = (ui.available_width() - 420.).clamp(202., 490.);
        ui.horizontal_wrapped(|ui| {
            let unread = self.data.unread();
            for (target, label) in [
                (Filter::All, "全部".into()),
                (Filter::Unread, format!("未读 {unread}")),
                (Filter::Stars, "星标".into()),
            ] {
                if ui
                    .selectable_value(&mut self.filter, target, label)
                    .changed()
                {
                    self.shown = 40;
                }
            }
            if ui.available_size_before_wrap().x < search_width + 24. {
                ui.end_row();
            }
            let field = ui
                .push_id(("rss-article-query", &self.accounts.current), |ui| {
                    crate::desktop_ui::search_limited(
                        ui,
                        &mut self.query,
                        "搜索标题、来源或摘要",
                        search_width,
                        120,
                    )
                })
                .inner;
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F)) {
                field.request_focus();
            }
            if field.changed() {
                self.shown = 40;
            }
            let labels: BTreeSet<_> = self
                .data
                .sources
                .iter()
                .map(|s| s.group.as_str())
                .filter(|s| !s.is_empty())
                .collect();
            if !labels.is_empty() || !self.group.is_empty() {
                if ui.available_size_before_wrap().x < 152. {
                    ui.end_row();
                }
                crate::desktop_ui::select("feed-view")
                    .width(138.)
                    .truncate()
                    .selected_text(if self.group.is_empty() {
                        "全部分组"
                    } else {
                        self.group.as_str()
                    })
                    .show_ui(ui, |ui| {
                        if ui
                            .selectable_value(&mut self.group, String::new(), "全部分组")
                            .changed()
                        {
                            self.from.clear();
                            self.shown = 40;
                        }
                        for g in labels {
                            if ui
                                .selectable_value(&mut self.group, g.to_owned(), g)
                                .changed()
                            {
                                self.from.clear();
                                self.shown = 40;
                            }
                        }
                    });
            }
        });
        let matching = matching(self, cx.query);
        ui.horizontal_wrapped(|ui| {
            let unread = matching
                .iter()
                .filter(|i| !self.data.entries[**i].read)
                .count();
            ui.weak(format!("当前 {} 篇 · 未读 {} 篇", matching.len(), unread));
            if !self.from.is_empty() {
                let name = self
                    .data
                    .sources
                    .iter()
                    .find(|s| s.id == self.from)
                    .map_or("当前来源", |s| &s.title);
                if ui
                    .button(format!(
                        "{} ×",
                        parser::clean(name, if sidebar { 14 } else { 18 })
                    ))
                    .clicked()
                {
                    self.from.clear();
                }
            }
            if let Some(last) = self.data.row(&self.data.last) {
                if ui.link("继续阅读").on_hover_text(&last.title).clicked() {
                    open = Some(last.key.clone());
                }
            }
            if self.data.refreshed > 0 {
                ui.weak(time_label(self.data.refreshed));
            }
            if self.remote()
                && self.data.entries.iter().any(Entry::edited)
                && ui.link("核对标记").clicked()
            {
                self.panel = Panel::Settings;
                self.pending = Some(direct::changes(&self.data));
            }
        });
        ui.add_space(3.);
        let lookup: HashMap<_, _> = self.data.sources.iter().map(|s| (&s.id, s)).collect();
        let pics = if self.data.prefs.images && !cx.store.is_preview() {
            self.cache.as_ref()
        } else {
            None
        };
        let mut more = false;
        let visible = self.shown.max(40).min(matching.len());
        crate::scroll::vertical()
            .id_salt((
                "rss-stream",
                &self.accounts.current,
                self.filter as u8,
                &self.from,
                &self.group,
                &self.query,
                cx.query,
            ))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                if matching.is_empty() {
                    if self.data.sources.is_empty() {
                        if let Some(panel) = welcome(ui) {
                            if panel == Panel::Settings {
                                self.connect.kind = Provider::Fresh;
                            }
                            self.panel = panel;
                        }
                    } else {
                        surface(ui).corner_radius(10).show(ui, |ui| {
                            ui.set_width(ui.available_width());
                            ui.add_space(12.);
                            if self.data.entries.is_empty() {
                                ui.strong("还没有文章，刷新后在这里阅读。");
                            } else {
                                ui.strong("目前没有符合条件的文章");
                            }
                            ui.add_space(12.);
                        });
                    }
                }
                for i in matching.iter().take(visible) {
                    let row = &self.data.entries[*i];
                    let Some(source) = lookup.get(&row.source) else {
                        continue;
                    };
                    let mut clicked = false;
                    ui.push_id(&row.key, |ui| {
                        let card = surface(ui)
                            .inner_margin(11)
                            .corner_radius(10)
                            .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
                            .show(ui, |ui| {
                                ui.set_width(ui.available_width());
                                ui.horizontal_top(|ui| {
                                    let preview = preview_size(ui.available_width())
                                        .filter(|_| pics.is_some() && !row.thumbnail.is_empty());
                                    let width = ui.available_width()
                                        - preview.map_or(0., |size| {
                                            size.x + ui.spacing().item_spacing.x
                                        });
                                    ui.allocate_ui_with_layout(
                                        Vec2::new(width, 22.),
                                        Layout::top_down(Align::Min),
                                        |ui| {
                                            ui.set_width(width);
                                            ui.horizontal(|ui| {
                                                if thumb(
                                                    ui,
                                                    &mut self.pictures,
                                                    pics,
                                                    &source.icon,
                                                    &source.title,
                                                    Vec2::splat(28.),
                                                )
                                                .on_hover_text("仅看这个来源")
                                                .clicked()
                                                {
                                                    self.from = source.id.clone();
                                                    self.group.clear();
                                                }
                                                let title =
                                                    RichText::new(parser::clean(&source.title, 19))
                                                        .color(accent(ui))
                                                        .size(14.)
                                                        .strong();
                                                let show_date =
                                                    row.date > 0 && ui.available_width() >= 350.;
                                                let reserve = if show_date { 255. } else { 108. };
                                                if ui
                                                    .scope(|ui| {
                                                        ui.set_max_width(
                                                            (ui.available_width() - reserve)
                                                                .max(32.),
                                                        );
                                                        ui.add(
                                                            egui::Label::new(title)
                                                                .truncate()
                                                                .sense(Sense::click()),
                                                        )
                                                        .on_hover_text(&source.title)
                                                        .clicked()
                                                    })
                                                    .inner
                                                {
                                                    self.from = source.id.clone();
                                                    self.group.clear();
                                                }
                                                if show_date {
                                                    ui.weak(time_label(row.date));
                                                }
                                                ui.with_layout(
                                                    Layout::right_to_left(Align::Center),
                                                    |ui| {
                                                        if ui
                                                            .add(
                                                                egui::Button::new(
                                                                    if row.starred {
                                                                        RichText::new("★").color(
                                                                            Color32::from_rgb(
                                                                                197, 136, 30,
                                                                            ),
                                                                        )
                                                                    } else {
                                                                        RichText::new("☆")
                                                                    }
                                                                    .size(19.),
                                                                )
                                                                .frame(false),
                                                            )
                                                            .on_hover_text(if row.starred {
                                                                "移除星标"
                                                            } else {
                                                                "添加星标"
                                                            })
                                                            .clicked()
                                                        {
                                                            mark = Some((
                                                                row.key.clone(),
                                                                Flag::Star,
                                                                !row.starred,
                                                            ));
                                                        }
                                                        if ui
                                                            .add(
                                                                egui::Button::new(if row.read {
                                                                    "○"
                                                                } else {
                                                                    "●"
                                                                })
                                                                .frame(false),
                                                            )
                                                            .on_hover_text(if row.read {
                                                                "标为未读"
                                                            } else {
                                                                "标为已读"
                                                            })
                                                            .clicked()
                                                        {
                                                            mark = Some((
                                                                row.key.clone(),
                                                                Flag::Read,
                                                                !row.read,
                                                            ));
                                                        }
                                                    },
                                                );
                                            });
                                            ui.add_space(2.);
                                            let text = RichText::new(&row.title).size(17.);
                                            let title =
                                                if row.read { text.weak() } else { text.strong() };
                                            clicked |= ui
                                                .add(
                                                    egui::Label::new(title)
                                                        .wrap()
                                                        .sense(Sense::click()),
                                                )
                                                .clicked();
                                            if self.data.prefs.summaries && !row.summary.is_empty()
                                            {
                                                clicked |= ui
                                                    .add(
                                                        egui::Label::new(
                                                            RichText::new(parser::clean(
                                                                &row.summary,
                                                                (width / 5.).clamp(72., 180.)
                                                                    as usize,
                                                            ))
                                                            .weak()
                                                            .size(15.),
                                                        )
                                                        .wrap()
                                                        .sense(Sense::click()),
                                                    )
                                                    .clicked();
                                            }
                                        },
                                    );
                                    if let Some(size) = preview {
                                        clicked |= thumb(
                                            ui,
                                            &mut self.pictures,
                                            pics,
                                            &row.thumbnail,
                                            &source.title,
                                            size,
                                        )
                                        .clicked();
                                    }
                                });
                            });
                        if !row.read {
                            let r = card.response.rect;
                            let mark = Rect::from_min_size(
                                r.left_top() + egui::vec2(1., 13.),
                                egui::vec2(3., (r.height() - 26.).clamp(8., 48.)),
                            );
                            ui.painter().rect_filled(mark, 2, accent(ui));
                        }
                    });
                    if clicked {
                        open = Some(row.key.clone());
                    }
                    ui.add_space(3.);
                }
                if visible < matching.len() {
                    if ui
                        .button(format!("显示更多 · 还有 {} 篇", matching.len() - visible))
                        .clicked()
                    {
                        self.shown += 40;
                    }
                } else if self.jobs.is_none() {
                    let cursor = if self.filter == Filter::Stars {
                        &self.star_cursor
                    } else {
                        &self.cursor
                    };
                    if !cursor.is_empty() {
                        more = ui.button("读取较早的文章").clicked();
                    }
                }
            });
        if more {
            self.refresh(ui.ctx(), cx.store, true, self.filter == Filter::Stars);
        }
        if let Some((id, flag, value)) = mark {
            self.mark(cx.store, &id, flag, value);
        }
        if let Some(key) = open {
            let mut queue: Vec<_> = matching
                .iter()
                .map(|i| self.data.entries[*i].key.clone())
                .collect();
            if !queue.contains(&key) {
                queue.insert(0, key.clone());
            }
            self.open_article(ui.ctx(), cx.store, &key, queue);
        }
    }
}

impl Feeds {
    fn article_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>, can_show_queue: bool) {
        let Some(r) = self.reader.as_mut() else {
            return;
        };
        let Some(row) = self.data.entries.iter().find(|e| e.key == r.id) else {
            self.reader = None;
            return;
        };
        let Some(cache) = self.cache.as_ref() else {
            return;
        };
        let source = self.data.sources.iter().find(|s| s.id == row.source);
        let mut close = false;
        let mut jump = None;
        let mut mark = None;
        let mut request_body = false;
        let mut request_full = false;
        let prefs = &mut self.data.prefs;
        let preview = cx.store.is_preview();
        ui.horizontal_wrapped(|ui| {
            close = ui.button("‹  返回").clicked();
            if can_show_queue && ui.selectable_label(!self.hide_queue, "阅读列表").clicked() {
                self.hide_queue = !self.hide_queue;
                r.reveal_current = !self.hide_queue;
            }
            if let Some(s) =
                source.filter(|_| prefs.images && !preview && ui.available_width() > 650.)
            {
                thumb(
                    ui,
                    &mut self.pictures,
                    Some(cache),
                    &s.icon,
                    &s.title,
                    Vec2::splat(22.),
                );
            }
            ui.label(
                RichText::new(source.map_or_else(|| "RSS".into(), |s| parser::clean(&s.title, 18)))
                    .strong()
                    .color(accent(ui)),
            );
            if row.date > 0 {
                ui.weak(time_label(row.date));
            }
            if !row.author.is_empty() {
                ui.weak(parser::clean(&row.author, 18));
            }
            if r.task.is_none() {
                r.speech.toolbar(ui, &r.body.lines, r.visible_line, preview);
            }
            if ui.available_size_before_wrap().x < 274. {
                ui.end_row();
            }
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                ui.menu_button("•••", |ui| {
                    if ui
                        .button(if row.read {
                            "标为未读"
                        } else {
                            "标为已读"
                        })
                        .clicked()
                    {
                        mark = Some(Flag::Read);
                        ui.close_menu();
                    }
                    if ui.button("查找正文").clicked() {
                        r.find = Some(String::new());
                        r.anchor = None;
                        r.focus_find = true;
                        ui.close_menu();
                    }
                    if let Some(url) = runtime::article(&row.link).filter(|_| !preview) {
                        if ui.button("在浏览器中打开原文").clicked() {
                            ui.ctx().open_url(egui::OpenUrl::new_tab(url.to_string()));
                            ui.close_menu();
                        }
                        if ui.button("复制文章链接").clicked() {
                            ui.ctx().copy_text(url.to_string());
                            ui.close_menu();
                        }
                        ui.separator();
                        if r.full {
                            if ui.button("显示订阅内容").clicked() {
                                request_body = true;
                                ui.close_menu();
                            }
                        } else if !row.full.is_empty() && ui.button("显示已保存全文").clicked()
                        {
                            r.load(ui.ctx(), row, cache, true);
                            ui.close_menu();
                        }
                        if ui.button("从原站更新正文").clicked() {
                            request_full = true;
                            ui.close_menu();
                        }
                    }
                });
                ui.menu_button("Aa", |ui| {
                    self.dirty |= type_controls(ui, prefs);
                })
                .response
                .on_hover_text("字号、行距与正文宽度");
                if ui
                    .button(if row.starred { "★" } else { "☆" })
                    .on_hover_text(if row.starred {
                        "移除星标"
                    } else {
                        "添加星标"
                    })
                    .clicked()
                {
                    mark = Some(Flag::Star);
                }
                if ui
                    .add_enabled(r.next(1).is_some(), egui::Button::new("↓"))
                    .on_hover_text("下一篇  ·  Alt + ↓")
                    .clicked()
                {
                    jump = r.next(1);
                }
                if ui
                    .add_enabled(r.next(-1).is_some(), egui::Button::new("↑"))
                    .on_hover_text("上一篇  ·  Alt + ↑")
                    .clicked()
                {
                    jump = r.next(-1);
                }
            });
        });
        if !ui.ctx().wants_keyboard_input()
            && !ui.ctx().memory(|m| m.any_popup_open())
            && r.focus.is_none()
        {
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::ALT, egui::Key::ArrowDown)) {
                jump = r.next(1);
            } else if ui.input_mut(|i| i.consume_key(egui::Modifiers::ALT, egui::Key::ArrowUp)) {
                jump = r.next(-1);
            }
        }
        r.speech.feedback(ui);
        if request_full {
            r.speech.stop();
            r.fetch(ui.ctx(), row, cache);
        }
        if request_body {
            r.speech.stop();
            r.load(ui.ctx(), row, cache, false);
        }
        if ui.input(|i| i.modifiers.command && i.key_pressed(egui::Key::F)) {
            r.find.get_or_insert_with(String::new);
            r.focus_find = true;
        }
        r.search(ui);
        ui.add_space(5.);
        if !r.status.is_empty() {
            ui.weak(&r.status);
        }
        let pics = if prefs.images && !preview {
            Some(cache)
        } else {
            None
        };
        if r.body.lines.is_empty() && r.body.pictures.is_empty() && r.task.is_some() {
            ui.spinner();
            let key = row.key.clone();
            let change = mark.map(|flag| (flag, !row.value(flag)));
            let queue = jump.as_ref().map(|_| r.queue.clone());
            if let Some((flag, value)) = change {
                self.mark(cx.store, &key, flag, value);
            }
            if close {
                self.leave_article();
            } else if let Some((id, q)) = jump.zip(queue) {
                self.open_article(ui.ctx(), cx.store, &id, q);
            }
            return;
        }
        let mut first = None;
        let speaking_jump = r.speech.jump();
        let w = ui.available_width();
        let width = article_width(prefs, w - 64.);
        // Reflow changes the document height. Keep the existing reading fraction
        // through the layout pass, without overriding a search or speech jump.
        if r.layout_width
            .replace(width)
            .is_some_and(|old| old != width)
            && !r.goto
            && speaking_jump.is_none()
            && r.seek.is_none()
        {
            r.seek = Some(r.fraction);
        }
        let content = surface(ui)
            .show(ui, |ui| {
                let mut scroll = crate::scroll::vertical()
                    .auto_shrink([false, false])
                    .id_salt(("article", &r.id));
                if let Some(seek) = r.seek {
                    scroll = scroll.vertical_scroll_offset(seek * r.extent);
                }
                scroll.show(ui, |ui| {
                    ui.set_width((w - 38.).max(100.));
                    ui.vertical_centered(|ui| {
                        ui.set_width(width);
                        ui.with_layout(Layout::top_down(Align::Min), |ui| {
                            ui.add_space(20.);
                            ui.add(
                                egui::Label::new(
                                    RichText::new(&row.title).size(prefs.font + 9.).strong(),
                                )
                                .wrap()
                                .selectable(true),
                            );
                            ui.add_space(18.);
                            let mut figures = r.body.pictures.iter().peekable();
                            for (line_number, line) in r
                                .body
                                .lines
                                .iter()
                                .map(Some)
                                .chain(std::iter::once(None))
                                .enumerate()
                            {
                                while figures.peek().is_some_and(|p| p.0 == line_number) {
                                    let Some((_, url, alt)) = figures.next() else {
                                        break;
                                    };
                                    if let Some(cache) = pics {
                                        let w = ui.available_width().max(1.);
                                        let former = r
                                            .shapes
                                            .get(url)
                                            .copied()
                                            .unwrap_or(Vec2::new(w, 174.));
                                        let size = former * (w / former.x.max(1.)).min(1.);
                                        let rect =
                                            Rect::from_min_size(ui.next_widget_position(), size);
                                        let nearby = ui.clip_rect().expand(100.).intersects(rect);
                                        let texture = if nearby {
                                            media(url, None).and_then(|link| {
                                                self.pictures.load(
                                                    ui.ctx(),
                                                    &digest(url.as_bytes()),
                                                    true,
                                                    Picture::Online(link, cache.child("media")),
                                                )
                                            })
                                        } else {
                                            None
                                        };
                                        if let Some(image) = texture {
                                            let pixels = image.size_vec2();
                                            r.shapes.insert(url.clone(), pixels);
                                            let dims = pixels * (w / pixels.x.max(1.)).min(1.);
                                            if ui
                                                .add(
                                                    egui::Image::new((image.id(), dims))
                                                        .corner_radius(8)
                                                        .sense(Sense::click()),
                                                )
                                                .on_hover_text("查看大图")
                                                .clicked()
                                            {
                                                r.focus = Some(url.clone());
                                            }
                                        } else {
                                            let (rect, _) =
                                                ui.allocate_exact_size(size, Sense::hover());
                                            if nearby {
                                                ui.painter().rect_filled(
                                                    rect,
                                                    8,
                                                    ui.visuals().faint_bg_color,
                                                );
                                            }
                                        }
                                        if !alt.is_empty() {
                                            ui.weak(alt);
                                        }
                                        ui.add_space(6.);
                                    }
                                }
                                if let Some(line) = line {
                                    let mut text = RichText::new(line)
                                        .size(prefs.font)
                                        .line_height(Some(prefs.font * prefs.spacing));
                                    if r.anchor == Some(line_number)
                                        || r.speech.paragraph() == Some(line_number)
                                    {
                                        text =
                                            text.background_color(accent(ui).gamma_multiply(0.2));
                                    }
                                    let response =
                                        ui.add(egui::Label::new(text).wrap().selectable(true));
                                    if first.is_none() && ui.is_rect_visible(response.rect) {
                                        first = Some(line_number);
                                    }
                                    if r.goto && r.anchor == Some(line_number)
                                        || speaking_jump == Some(line_number)
                                    {
                                        response.scroll_to_me(Some(Align::Center));
                                    }
                                    ui.add_space(6.);
                                }
                            }
                            if r.body.truncated {
                                ui.weak("文章较长，在更多菜单中可查看原文。");
                            }
                            if r.body.lines.is_empty() && r.body.pictures.is_empty() {
                                ui.label(&row.summary);
                            }
                            ui.add_space(18.);
                            if let Some(next) = r
                                .next(1)
                                .filter(|id| self.data.entries.iter().any(|e| &e.key == id))
                            {
                                if ui.link("下一篇  →").clicked() {
                                    jump = Some(next);
                                }
                            }
                            ui.add_space(30.);
                        });
                    });
                })
            })
            .inner;
        if let Some(i) = first {
            r.visible_line = i;
        }
        let extent = (content.content_size.y - content.inner_rect.height()).max(0.);
        if r.seek.is_some() && !r.goto && (extent - r.extent).abs() > 1. {
            ui.ctx().request_repaint();
        } else {
            r.seek = None;
            r.fraction = if extent > 0. {
                (content.state.offset.y / extent).clamp(0., 1.)
            } else {
                0.
            };
        }
        r.extent = extent;
        r.goto = false;
        if let Some(url) = r.focus.as_ref().and_then(|u| media(u, None)) {
            let mut open = true;
            egui::Window::new("查看插图")
                .collapsible(false)
                .open(&mut open)
                .show(ui.ctx(), |ui| {
                    if let Some(tex) = self.pictures.load(
                        ui.ctx(),
                        &digest(url.as_str().as_bytes()),
                        true,
                        Picture::Online(url, cache.child("media")),
                    ) {
                        crate::scroll::both()
                            .max_height(ui.ctx().screen_rect().height() * 0.76)
                            .show(ui, |ui| {
                                ui.image((tex.id(), tex.size_vec2()));
                            });
                    } else {
                        ui.spinner();
                    }
                });
            if !open {
                r.focus = None;
            }
        }
        let key = row.key.clone();
        let change = mark.map(|flag| (flag, !row.value(flag)));
        let queue = jump.as_ref().map(|_| r.queue.clone());
        if let Some((flag, value)) = change {
            self.mark(cx.store, &key, flag, value);
        }
        if close {
            self.leave_article();
        } else if let Some((id, q)) = jump.zip(queue) {
            self.open_article(ui.ctx(), cx.store, &id, q);
        }
    }
}

#[cfg(test)]
mod width_tests {
    use super::*;

    #[test]
    fn queue_follows_the_open_snapshot_only_when_there_is_room() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut cx = Context {
            store: &mut store,
            query: "",
            navigate: None,
            notice: None,
        };
        let mut feeds = Feeds::default();
        feeds.tick(&ctx, &mut cx);
        let account = &feeds.accounts.current;
        let source = Source::local(account, "https://example.org/rss", "Example", "");
        let body = Body::default()
            .cache(feeds.cache.as_ref().unwrap(), &Cancel::default())
            .unwrap();
        let mut queue = vec![];
        for title in ["First", "QueueSibling"] {
            let key = state::article_key(account, title);
            feeds.data.entries.push(Entry {
                key: key.clone(),
                id: title.into(),
                title: title.into(),
                source: source.id.clone(),
                body: body.clone(),
                ..Default::default()
            });
            queue.push(key);
        }
        feeds.data.sources.push(source);
        feeds.filter = Filter::Unread;
        feeds.data.prefs.mark = true;
        let first = queue[0].clone();
        feeds.open_article(&ctx, cx.store, &first, queue);
        assert_eq!(matching(&feeds, ""), [1]);
        for (width, hidden, visible) in [
            (1280., false, true),
            (620., false, false),
            (1280., true, false),
            (1280., false, true),
        ] {
            feeds.hide_queue = hidden;
            let out = ctx.run(
                egui::RawInput {
                    screen_rect: Some(Rect::from_min_size(Pos2::ZERO, Vec2::new(width, 720.))),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| feeds.ui(ui, &mut cx));
                },
            );
            let sibling = out.shapes.iter().any(
                |s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text() == "QueueSibling"),
            );
            assert_eq!(sibling, visible, "width={width} hidden={hidden}");
            let reader = feeds.reader.as_ref().unwrap();
            assert_eq!(reader.id, first);
            assert_eq!(reader.queue.len(), 2);
        }
    }

    #[test]
    fn existing_width_survives_window_changes_and_fit_toggle() {
        let mut prefs: state::Preferences = serde_json::from_str(r#"{"width":740}"#).unwrap();
        assert_eq!(article_width(&prefs, 2240.), 740.);
        prefs.width = 1580.;
        assert_eq!(article_width(&prefs, 2240.), 1580.);
        assert_eq!(article_width(&prefs, 310.), 310.);
        prefs.fit_width = true;
        let saved = serde_json::to_vec(&prefs).unwrap();
        let mut restored: state::Preferences = serde_json::from_slice(&saved).unwrap();
        assert_eq!(article_width(&restored, 3340.), 3340.);
        restored.fit_width = false;
        assert_eq!(article_width(&restored, 2240.), 1580.);
    }
}
