//! Local presentation and organisation. Stable book IDs, originals and the
//! shared metadata/position payloads remain independent from shelf choices.
use super::*;
use crate::desktop_ui::{art, Scene};
use egui::{vec2, FontId, Rect, Sense, Stroke, StrokeKind};
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, path::PathBuf};

#[derive(Default, Clone, Serialize, Deserialize, PartialEq, Debug)]
#[serde(default)]
pub(super) struct Details {
    groups: Vec<String>,
    tags: Vec<String>,
    series: String,
    volume: u16,
    pub(super) image: String,
    pub(super) art: u8,
    color: u8,
    note: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
struct Display {
    mode: u8,
    order: u8,
    columns: usize,
    author: bool,
    group: bool,
    progress: bool,
    latest: bool,
    source: bool,
}

impl Default for Display {
    fn default() -> Self {
        Self {
            mode: 0,
            order: 0,
            columns: 0,
            author: true,
            group: false,
            progress: true,
            latest: false,
            source: false,
        }
    }
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Layouts {
    main: Display,
    groups: BTreeMap<String, Display>,
}

const MODES: [&str; 5] = ["封面墙", "列表", "紧凑网格", "紧凑列表", "纯封面"];
const ORDERS: [&str; 6] = ["最近阅读", "加入时间", "书名", "作者", "进度", "系列顺序"];
const PROGRESS: [&str; 4] = ["全部进度", "未读", "在读", "已读完"];
const PALETTE: [&str; 5] = ["松石", "藏蓝", "陶土", "丁香", "暖沙"];
const ART: [&str; 5] = ["远山", "海岸", "月相", "林间", "窗影"];

#[derive(Default)]
pub(super) struct Organizer {
    pub(super) edit: Option<Edit>,
    filters: Filters,
    group_query: String,
    filtering: bool,
    managing: bool,
    picked: BTreeSet<String>,
    anchor: Option<String>,
    batch_groups: String,
    batch_series: String,
    confirm_move: bool,
    pub(super) folder: Option<Folder>,
}

#[derive(Default, PartialEq)]
struct Filters {
    text: String,
    group: String,
    tag: String,
    source: String,
    series: String,
    kind: String,
    progress: u8,
    favorites: bool,
    pinned: bool,
    archive: bool,
    notes: bool,
}

pub(super) struct Edit {
    pub(super) id: String,
    pub(super) extra: Details,
    title: String,
    author: String,
    groups: String,
    tags: String,
}
pub(super) struct Folder {
    files: Vec<PathBuf>,
    selected: BTreeSet<usize>,
    skipped: usize,
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Groups {
    Add,
    Remove,
    Replace,
}

fn names(s: &str) -> Vec<String> {
    let mut names = Vec::new();
    for name in s
        .split([',', '，', '、', '\n'])
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let name: String = name.chars().take(180).collect();
        if !names.contains(&name) {
            names.push(name);
        }
    }
    names
}

pub(super) fn groups(b: &Book) -> impl Iterator<Item = &str> {
    std::iter::once(b.group.as_str())
        .chain(b.extra.groups.iter().map(String::as_str))
        .filter(|s| !s.is_empty())
}

fn change_groups(b: &mut Book, next: &[String], mode: Groups) {
    let mut all = groups(b).map(str::to_owned).collect::<Vec<_>>();
    match mode {
        Groups::Add => {
            for g in next {
                if !all.contains(g) {
                    all.push(g.clone());
                }
            }
        }
        Groups::Remove => all.retain(|s| !next.contains(s)),
        Groups::Replace => all = next.to_vec(),
    }
    let mut it = all.into_iter();
    b.group = it.next().unwrap_or_default();
    b.extra.groups = it.collect();
}

pub(super) fn source<'a>(b: &Book, rules: &'a [Source]) -> &'a str {
    if let Some(web) = &b.web {
        rules
            .iter()
            .find(|s| s.base == web.base)
            .map_or("未启用书源", |s| s.name.as_str())
    } else if b.has_file() {
        "本机文件"
    } else {
        "待导入原书"
    }
}

fn progress(b: &Book) -> u8 {
    if b.position.finished {
        3
    } else if b.position.at > 0 || b.position.percent > 0 {
        2
    } else {
        1
    }
}

impl Filters {
    fn matches(&self, b: &Book, scope: &str, query: &str, global: &str) -> bool {
        if b.archived != self.archive
            || (self.favorites && !b.favorite)
            || (self.pinned && !b.pinned)
            || (self.notes && b.marks.is_empty() && b.extra.note.is_empty())
            || (self.progress != 0 && progress(b) != self.progress)
            || (!self.kind.is_empty() && b.kind != self.kind)
            || (!self.source.is_empty() && scope != self.source)
            || (!self.series.is_empty() && b.extra.series != self.series)
            || (!self.group.is_empty() && !groups(b).any(|g| g == self.group))
            || (!self.tag.is_empty() && !b.extra.tags.contains(&self.tag))
        {
            return false;
        }
        if query.is_empty() && global.is_empty() {
            return true;
        }
        let text = [&*b.title, &b.author, scope, &b.extra.series, &b.kind]
            .into_iter()
            .chain(groups(b))
            .chain(b.extra.tags.iter().map(String::as_str))
            .collect::<Vec<_>>()
            .join("\n")
            .to_lowercase();
        text.contains(query) && text.contains(global)
    }
    fn indices(&self, s: &Shelf, global: &str, sort: u8) -> Vec<usize> {
        let query = self.text.trim().to_lowercase();
        let global = global.trim().to_lowercase();
        let mut ids: Vec<_> = s
            .books
            .iter()
            .enumerate()
            .filter_map(|(i, b)| {
                self.matches(b, source(b, &s.rules), &query, &global)
                    .then_some(i)
            })
            .collect();
        ids.sort_by(|&a, &b| {
            let (a, b) = (&s.books[a], &s.books[b]);
            b.pinned
                .cmp(&a.pinned)
                .then_with(|| match sort {
                    1 => b.added.cmp(&a.added),
                    2 => a.title.cmp(&b.title),
                    3 => a.author.cmp(&b.author),
                    4 => b.position.percent.cmp(&a.position.percent),
                    5 => (&a.extra.series, a.extra.volume).cmp(&(&b.extra.series, b.extra.volume)),
                    _ => (b.position.at, b.added).cmp(&(a.position.at, a.added)),
                })
                .then_with(|| a.title.cmp(&b.title))
                .then_with(|| a.id.cmp(&b.id))
        });
        ids
    }
}

impl Organizer {
    pub(super) fn back(&mut self) -> bool {
        if self.edit.take().is_some() || self.folder.take().is_some() {
            return true;
        }
        if self.confirm_move {
            self.confirm_move = false;
        } else if self.managing {
            self.finish();
        } else if self.filtering {
            self.filtering = false;
        } else if self.filters != Filters::default() {
            self.filters = Filters::default();
        } else {
            return false;
        }
        true
    }
    fn finish(&mut self) {
        self.managing = false;
        self.picked.clear();
        self.anchor = None;
        self.confirm_move = false;
        self.batch_groups.clear();
        self.batch_series.clear();
    }
    fn pick(&mut self, books: &[Book], ids: &[usize], id: &str, range: bool) {
        self.managing = true;
        self.confirm_move = false;
        let pos = |key: &str| ids.iter().position(|&i| books[i].id == key);
        if let Some((from, to)) = self
            .anchor
            .as_deref()
            .filter(|_| range)
            .and_then(pos)
            .zip(pos(id))
        {
            for &i in &ids[from.min(to)..=from.max(to)] {
                self.picked.insert(books[i].id.clone());
            }
        } else if !self.picked.remove(id) {
            self.picked.insert(id.to_owned());
        }
        self.anchor = Some(id.to_owned());
    }
}

fn choose(ui: &mut Ui, id: &str, selected: &mut String, all: &str, values: BTreeSet<String>) {
    if values.is_empty() && selected.is_empty() {
        return;
    }
    if ui.available_size_before_wrap().x < 126. {
        ui.end_row();
    }
    crate::desktop_ui::select(id)
        .width(122.)
        .truncate()
        .selected_text(if selected.is_empty() {
            all
        } else {
            selected.as_str()
        })
        .show_ui(ui, |ui| {
            ui.selectable_value(selected, String::new(), all);
            for v in values {
                if !v.is_empty() {
                    ui.selectable_value(selected, v.clone(), v);
                }
            }
        });
}

fn list_of<'a>(values: impl Iterator<Item = &'a str>) -> BTreeSet<String> {
    values
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect()
}

impl Books {
    fn group_panel(&mut self, ui: &mut Ui) {
        let rack = &mut self.rack;
        let f = &mut rack.filters;
        let books = &self.shelf.books;
        let labels = list_of(books.iter().flat_map(groups));
        let mut counts = [0usize; 4];
        for b in books.iter().filter(|b| b.archived == f.archive) {
            counts[0] += 1;
            counts[progress(b) as usize] += 1;
        }
        surface(ui)
            .corner_radius(11)
            .inner_margin(11)
            .stroke(ui.visuals().widgets.noninteractive.bg_stroke)
            .show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.spacing_mut().item_spacing.y = 4.;
                if ui.available_height() >= 425. {
                    let width = ui.available_width();
                    let (window, _) =
                        ui.allocate_exact_size(vec2(width, width / 2.25), Sense::hover());
                    art(ui, window, Scene::Books, 8);
                    ui.add_space(4.);
                }
                ui.horizontal_wrapped(|ui| {
                    ui.selectable_value(&mut f.archive, false, "书架");
                    ui.selectable_value(&mut f.archive, true, "归档");
                });
                ui.separator();
                ui.weak(if f.archive {
                    "归档进度"
                } else {
                    "书架进度"
                });
                ui.with_layout(Layout::top_down_justified(Align::Min), |ui| {
                    for (i, label) in PROGRESS.iter().enumerate() {
                        ui.selectable_value(
                            &mut f.progress,
                            i as u8,
                            format!("{label}   {}", counts[i]),
                        );
                    }
                });
                ui.separator();
                ui.horizontal_wrapped(|ui| {
                    ui.strong("分组");
                    ui.weak(labels.len().to_string());
                });
                if labels.len() > 5 || !rack.group_query.is_empty() {
                    let width = ui.available_width();
                    crate::desktop_ui::search(ui, &mut rack.group_query, "查找分组", width);
                }
                let query = rack.group_query.trim().to_lowercase();
                ui.with_layout(Layout::top_down_justified(Align::Min), |ui| {
                    ui.style_mut().wrap_mode = Some(egui::TextWrapMode::Truncate);
                    ui.selectable_value(&mut f.group, String::new(), "全部分组");
                    for name in labels {
                        if query.is_empty() || name.to_lowercase().contains(&query) {
                            ui.push_id(&name, |ui| {
                                ui.selectable_value(&mut f.group, name.clone(), &name)
                                    .on_hover_text(&name);
                            });
                        }
                    }
                });
            });
    }

    fn toolbar(&mut self, ui: &mut Ui, sidebar: bool) -> Display {
        let rack = &mut self.rack;
        let f = &mut rack.filters;
        let all = &self.shelf.books;
        let mut open_folder = false;
        let width = (ui.available_width() - if sidebar { 360. } else { 530. }).clamp(218., 510.);
        ui.horizontal_wrapped(|ui| {
            let input = crate::desktop_ui::search_limited(
                ui,
                &mut f.text,
                "书名、作者、标签或系列",
                width,
                160,
            );
            if ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::F)) {
                input.request_focus();
                input.scroll_to_me(Some(Align::Min));
            }
            if !sidebar {
                if ui.available_size_before_wrap().x < 136. {
                    ui.end_row();
                }
                let labels = list_of(all.iter().flat_map(groups));
                crate::desktop_ui::select("book_groups")
                    .width(126.)
                    .truncate()
                    .selected_text(if f.group.is_empty() {
                        "全部分组"
                    } else {
                        f.group.as_str()
                    })
                    .show_ui(ui, |ui| {
                        crate::desktop_ui::search(ui, &mut rack.group_query, "查找分组", 176.);
                        ui.selectable_value(&mut f.group, String::new(), "全部分组");
                        for g in &labels {
                            if g.to_lowercase().contains(&rack.group_query.to_lowercase()) {
                                ui.selectable_value(&mut f.group, g.clone(), g);
                            }
                        }
                    });
                ui.toggle_value(&mut f.archive, "归档");
            }
            ui.toggle_value(&mut f.favorites, "收藏");
            ui.toggle_value(&mut rack.filtering, "筛选");
            if ui.selectable_label(rack.managing, "管理书架").clicked() {
                rack.managing = !rack.managing;
                if !rack.managing {
                    rack.anchor = None;
                    rack.picked.clear();
                    rack.confirm_move = false;
                }
            }
            if ui.button("扫描文件夹").clicked() {
                open_folder = true;
            }
        });
        if rack.filtering {
            surface(ui).show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    if !sidebar {
                        for (i, value) in PROGRESS.iter().enumerate() {
                            ui.selectable_value(&mut f.progress, i as u8, *value);
                        }
                    }
                    ui.toggle_value(&mut f.pinned, "仅置顶");
                    ui.toggle_value(&mut f.notes, "有书签或笔记");
                    if ui.button("重置筛选").clicked() {
                        *f = Filters::default();
                        rack.group_query.clear();
                    }
                });
                ui.horizontal_wrapped(|ui| {
                    choose(
                        ui,
                        "book_kind",
                        &mut f.kind,
                        "全部格式",
                        list_of(all.iter().map(|b| b.kind.as_str())),
                    );
                    choose(
                        ui,
                        "book_source",
                        &mut f.source,
                        "全部来源",
                        list_of(all.iter().map(|b| source(b, &self.shelf.rules))),
                    );
                    choose(
                        ui,
                        "book_series",
                        &mut f.series,
                        "全部系列",
                        list_of(all.iter().map(|b| b.extra.series.as_str())),
                    );
                    choose(
                        ui,
                        "book_tag",
                        &mut f.tag,
                        "全部标签",
                        list_of(
                            all.iter()
                                .flat_map(|b| b.extra.tags.iter().map(String::as_str)),
                        ),
                    );
                });
            });
        }
        let layouts = &mut self.shelf.layout;
        let independent = layouts.groups.contains_key(&f.group);
        let initial = layouts
            .groups
            .get(&f.group)
            .copied()
            .unwrap_or(layouts.main);
        let mut view = initial;
        let mut own = independent;
        ui.horizontal_wrapped(|ui| {
            for &i in &[0usize, 1] {
                if ui
                    .selectable_label(view.mode as usize == i, MODES[i])
                    .clicked()
                {
                    view.mode = i as u8;
                }
            }
            ui.menu_button("书架显示", |ui| {
                for (i, name) in MODES.iter().enumerate() {
                    ui.selectable_value(&mut view.mode, i as u8, *name);
                }
                ui.separator();
                ui.label("每行最多几本，0 为自动");
                ui.add(egui::Slider::new(&mut view.columns, 0..=12));
                ui.checkbox(&mut view.author, "作者和格式");
                ui.checkbox(&mut view.group, "分组和系列");
                ui.checkbox(&mut view.source, "来源");
                ui.checkbox(&mut view.latest, "最新章");
                ui.checkbox(&mut view.progress, "阅读进度");
                if !f.group.is_empty() {
                    ui.separator();
                    ui.checkbox(&mut own, "单独保存本组显示方式");
                }
                if ui.button("恢复默认显示").clicked() {
                    view = Display::default();
                }
            });
            if ui.available_size_before_wrap().x < 136. {
                ui.end_row();
            }
            crate::desktop_ui::select("book_order")
                .width(126.)
                .truncate()
                .selected_text(*ORDERS.get(view.order as usize).unwrap_or(&ORDERS[0]))
                .show_ui(ui, |ui| {
                    for (i, name) in ORDERS.iter().enumerate() {
                        ui.selectable_value(&mut view.order, i as u8, *name);
                    }
                });
            if f != &Filters::default() && ui.small_button("清除条件").clicked() {
                *f = Filters::default();
                rack.group_query.clear();
            }
        });
        if own != independent || view != initial {
            if own {
                layouts.groups.insert(f.group.clone(), view);
            } else if independent {
                layouts.groups.remove(&f.group);
                view = layouts.main;
            } else {
                layouts.main = view;
            }
            self.changes.dirty = true;
        }
        if open_folder {
            if let Some(folder) = rfd::FileDialog::new().pick_folder() {
                self.start(ui.ctx(), "扫描文件夹", move |stop| {
                    scan(&folder, &stop).map(Event::Folder)
                });
            }
        }
        view
    }

    fn manage(&mut self, ui: &mut Ui, ids: &[usize]) {
        let r = &mut self.rack;
        let books = &mut self.shelf.books;
        let mut batch = None;
        let mut favorite = None;
        let mut archive = false;
        let mut series = false;
        surface(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                ui.strong(format!("已选 {} 本", r.picked.len()));
                if ui.button("全选当前").clicked()
                    || (!ui.ctx().wants_keyboard_input()
                        && ui.input_mut(|i| i.consume_key(egui::Modifiers::COMMAND, egui::Key::A)))
                {
                    r.picked.extend(ids.iter().map(|&i| books[i].id.clone()));
                    r.confirm_move = false;
                }
                if ui.button("反选当前").clicked() {
                    for &i in ids {
                        let id = &books[i].id;
                        if !r.picked.remove(id) {
                            r.picked.insert(id.clone());
                        }
                    }
                    r.confirm_move = false;
                }
                if ui.button("清空选择").clicked() {
                    r.picked.clear();
                    r.confirm_move = false;
                    r.anchor = None;
                }
                if action(ui, "完成").clicked() {
                    r.finish();
                }
                ui.weak("Shift 连选，换筛选后保留已选书籍");
            });
            if r.picked.is_empty() {
                return;
            }
            if r.confirm_move {
                ui.label(format!(
                    "将所选 {} 本书的原分组全部替换为「{}」？",
                    r.picked.len(),
                    r.batch_groups
                ));
                ui.horizontal_wrapped(|ui| {
                    if ui.button("保留原分组").clicked() {
                        r.confirm_move = false;
                    }
                    if action(ui, "确认移动").clicked() {
                        batch = Some(Groups::Replace);
                        r.confirm_move = false;
                    }
                });
                return;
            }
            ui.horizontal_wrapped(|ui| {
                ui.add(
                    crate::desktop_ui::field(&mut r.batch_groups)
                        .hint_text("分组，多个用逗号分隔")
                        .desired_width(188.)
                        .char_limit(480),
                );
                ui.menu_button("选择分组", |ui| {
                    let mut chosen = names(&r.batch_groups);
                    for g in list_of(books.iter().flat_map(groups)) {
                        let mut on = chosen.contains(&g);
                        if ui.checkbox(&mut on, &g).changed() {
                            chosen.retain(|s| s != &g);
                            if on {
                                chosen.push(g);
                            }
                            r.batch_groups = chosen.join("，");
                        }
                    }
                });
                let enabled = !names(&r.batch_groups).is_empty();
                if ui.add_enabled(enabled, egui::Button::new("加入")).clicked() {
                    batch = Some(Groups::Add);
                }
                if ui.add_enabled(enabled, egui::Button::new("移出")).clicked() {
                    batch = Some(Groups::Remove);
                }
                if ui
                    .add_enabled(enabled, egui::Button::new("移动…"))
                    .clicked()
                {
                    r.confirm_move = true;
                }
            });
            ui.horizontal_wrapped(|ui| {
                ui.add(
                    crate::desktop_ui::field(&mut r.batch_series)
                        .hint_text("系列名")
                        .desired_width(128.)
                        .char_limit(120),
                );
                if ui
                    .add_enabled(
                        !r.batch_series.trim().is_empty(),
                        egui::Button::new("加入系列"),
                    )
                    .clicked()
                {
                    series = true;
                }
                if ui.button("收藏所选").clicked() {
                    favorite = Some(true);
                }
                if ui.button("取消收藏").clicked() {
                    favorite = Some(false);
                }
                if ui
                    .button(if r.filters.archive {
                        "恢复所选"
                    } else {
                        "归档所选"
                    })
                    .clicked()
                {
                    archive = true;
                }
            });
        });
        if batch.is_none() && favorite.is_none() && !archive && !series {
            return;
        }
        let label = names(&r.batch_groups);
        for b in books.iter_mut().filter(|b| r.picked.contains(&b.id)) {
            if let Some(op) = batch {
                change_groups(b, &label, op);
            }
            if let Some(v) = favorite {
                b.favorite = v;
                self.changes.metadata(&b.id);
            }
            if archive {
                b.archived = !r.filters.archive;
                self.changes.metadata(&b.id);
            }
            if series {
                b.extra.series = r.batch_series.trim().to_owned();
            }
        }
        self.changes.dirty = true;
        self.message = format!("已更新 {} 本书，原书和阅读记录已保留", r.picked.len());
        r.finish();
    }

    fn edit_book(&mut self, ui: &mut Ui) {
        let Some(dir) = self.cache.as_ref().cloned() else {
            return;
        };
        let Some(d) = self.rack.edit.as_mut() else {
            return;
        };
        let Some(b) = self.shelf.book(&d.id) else {
            self.rack.edit = None;
            return;
        };
        let mut exit = false;
        let mut save = false;
        let mut image = false;
        crate::scroll::vertical()
            .id_salt("book-detail")
            .show(ui, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        ui.heading("书籍详情");
                        if ui.button("返回书架").clicked() {
                            exit = true;
                        }
                        if ui
                            .add_enabled(
                                !d.title.trim().is_empty() && self.job.is_none(),
                                egui::Button::new("保存更改"),
                            )
                            .clicked()
                        {
                            save = true;
                        }
                    });
                    ui.label(format!(
                        "{}  ·  {}  ·  已读 {} 分钟  ·  {} 个书签",
                        b.kind,
                        b.summary(),
                        b.seconds / 60,
                        b.marks.len()
                    ));
                    ui.add_space(8.);
                    ui.horizontal_wrapped(|ui| {
                        let width = ui.available_width().min(154.);
                        cover(
                            ui,
                            b,
                            &d.extra,
                            &d.title,
                            &d.author,
                            &mut self.pictures,
                            &dir,
                            width,
                            width * 1.38,
                        );
                        ui.allocate_ui_with_layout(
                            vec2((ui.max_rect().width() - 186.).clamp(223., 610.), 215.),
                            Layout::top_down(Align::Min),
                            |ui| {
                                ui.label(RichText::new("换封面").strong());
                                ui.horizontal_wrapped(|ui| {
                                    if ui.button("选本机图片").clicked() {
                                        image = true;
                                    }
                                    if ui.button("恢复原封面").clicked() {
                                        d.extra.art = 0;
                                        d.extra.image.clear();
                                    }
                                });
                                ui.horizontal_wrapped(|ui| {
                                    for (i, art) in ART.iter().enumerate() {
                                        if ui
                                            .selectable_value(&mut d.extra.art, i as u8 + 1, *art)
                                            .clicked()
                                        {
                                            d.extra.image.clear();
                                        }
                                    }
                                });
                                ui.horizontal_wrapped(|ui| {
                                    for (i, caption) in PALETTE.iter().enumerate() {
                                        if ui
                                            .selectable_label(
                                                d.extra.art > 0 && d.extra.color == i as u8,
                                                *caption,
                                            )
                                            .clicked()
                                        {
                                            d.extra.art = d.extra.art.max(1);
                                            d.extra.image.clear();
                                            d.extra.color = i as u8;
                                        }
                                    }
                                });
                                ui.weak("仅更改这台电脑上的书封，保留原书和手机上的封面。");
                            },
                        );
                    });
                    for (label, value) in [
                        ("书名", &mut d.title),
                        ("作者", &mut d.author),
                        ("分组", &mut d.groups),
                        ("系列", &mut d.extra.series),
                        ("标签", &mut d.tags),
                    ] {
                        ui.horizontal(|ui| {
                            ui.label(label);
                            let hint = if matches!(label, "分组" | "标签") {
                                "多个名称用逗号分隔"
                            } else {
                                ""
                            };
                            ui.add(
                                crate::desktop_ui::field(value)
                                    .hint_text(hint)
                                    .desired_width(ui.available_width().min(650.))
                                    .char_limit(if hint.is_empty() { 220 } else { 1024 }),
                            );
                        });
                    }
                    ui.horizontal(|ui| {
                        ui.label("卷号");
                        ui.add(egui::DragValue::new(&mut d.extra.volume));
                    });
                    ui.label("读书札记");
                    ui.add(
                        crate::desktop_ui::editor(&mut d.extra.note)
                            .desired_width(ui.available_width().min(730.))
                            .desired_rows(4)
                            .char_limit(12000),
                    );
                    if let Some(web) = &b.web {
                        ui.label(format!(
                            "{}  ·  {} 章",
                            source(b, &self.shelf.rules),
                            web.list.len()
                        ));
                        if let Some((title, _)) = web.list.last() {
                            ui.label(format!("最新章  {title}"));
                        }
                    }
                    if !b.marks.is_empty() {
                        ui.collapsing(format!("书签和笔记  {}", b.marks.len()), |ui| {
                            for m in &b.marks {
                                ui.strong(&m.title);
                                if !m.note.is_empty() {
                                    ui.label(&m.note);
                                }
                            }
                        });
                    }
                    ui.horizontal_wrapped(|ui| {
                        if action(ui, "保存").clicked()
                            && !d.title.trim().is_empty()
                            && self.job.is_none()
                        {
                            save = true;
                        }
                        if ui.button("取消").clicked() {
                            exit = true;
                        }
                    });
                });
            });
        if save {
            let draft = self.rack.edit.take().unwrap();
            if let Some(b) = self.shelf.book_mut(&draft.id) {
                let publish = b.title != draft.title.trim() || b.author != draft.author.trim();
                b.title = draft.title.trim().into();
                b.author = draft.author.trim().into();
                b.extra = draft.extra;
                b.extra.tags = names(&draft.tags);
                b.extra.series = b.extra.series.trim().to_owned();
                change_groups(b, &names(&draft.groups), Groups::Replace);
                if publish {
                    self.changes.metadata(&b.id);
                }
                self.changes.dirty = true;
            }
        } else if exit {
            self.rack.edit = None;
            if self.task == "准备封面" {
                self.stop();
            }
        } else if image {
            let id = d.id.clone();
            if let Some(path) = rfd::FileDialog::new()
                .add_filter("封面图片", &["jpg", "jpeg", "png", "webp"])
                .pick_file()
            {
                self.start(ui.ctx(), "准备封面", move |cancel| {
                    let bytes = read_binary(&path, 16 << 20)?;
                    runtime::decode_bitmap(&bytes, 260)?;
                    let key = digest(&bytes);
                    dir.child("jackets").save(&key, &bytes, &cancel)?;
                    Ok(Event::Jacket(id, key))
                });
            }
        }
    }

    fn folder_ui(&mut self, ui: &mut Ui) {
        let Some(f) = self.rack.folder.as_mut() else {
            return;
        };
        let mut add = false;
        let mut exit = false;
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!(
                "扫描到 {} 本  ·  已选 {} 本",
                f.files.len(),
                f.selected.len()
            ));
            if ui.button("选择前 40 本").clicked() {
                f.selected = (0..f.files.len().min(40)).collect();
            }
            if ui.button("清空选择").clicked() {
                f.selected.clear();
            }
            if ui
                .add_enabled(
                    !f.selected.is_empty() && f.selected.len() <= 40,
                    egui::Button::new("导入所选"),
                )
                .clicked()
            {
                add = true;
            }
            if ui.button("取消").clicked() {
                exit = true;
            }
        });
        ui.weak(format!(
            "一次最多导入 40 本。跳过 {} 个无权限、超限或链接项目。",
            f.skipped
        ));
        crate::scroll::vertical().id_salt("shelf-folder").show_rows(
            ui,
            28.,
            f.files.len(),
            |ui, rows| {
                for i in rows {
                    let mut on = f.selected.contains(&i);
                    let name = f.files[i].file_name().unwrap_or_default().to_string_lossy();
                    ui.push_id(i, |ui| {
                        if ui
                            .add_enabled(
                                on || f.selected.len() < 40,
                                egui::Checkbox::new(&mut on, trim_title(&name, 52)),
                            )
                            .changed()
                        {
                            if on {
                                f.selected.insert(i);
                            } else {
                                f.selected.remove(&i);
                            }
                        }
                    });
                }
            },
        );
        if add {
            let f = self.rack.folder.take().unwrap();
            self.import_paths(
                ui.ctx(),
                f.selected.into_iter().map(|i| f.files[i].clone()).collect(),
                None,
            );
        } else if exit {
            self.rack.folder = None;
        }
    }

    fn empty_shelf(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let (paper, line) = if ui.visuals().dark_mode {
            (Color32::from_rgb(37, 48, 54), Color32::from_rgb(91, 96, 90))
        } else {
            (
                Color32::from_rgb(255, 250, 239),
                Color32::from_rgb(229, 215, 186),
            )
        };
        surface(ui)
            .fill(paper)
            .inner_margin(14)
            .corner_radius(12)
            .stroke(Stroke::new(1_f32, line))
            .show(ui, |ui| {
                let width = ui.available_width();
                let side_by_side = width >= 620.;
                let window = if side_by_side {
                    (width * 0.56).min(width - 332.).min(840.)
                } else {
                    width
                };
                let scene = |ui: &mut Ui| {
                    let (rect, _) = ui.allocate_exact_size(
                        vec2(
                            window,
                            if side_by_side {
                                window / 2.25
                            } else {
                                (window / 2.25).min(176.)
                            },
                        ),
                        Sense::hover(),
                    );
                    art(ui, rect, Scene::Books, 10);
                };
                let mut intro = |ui: &mut Ui| {
                    ui.spacing_mut().item_spacing.y = 10.;
                    ui.label(RichText::new("从一本书开始").size(22.).strong());
                    ui.label("选择本机书籍或扫描文件夹，书籍副本保存在本机。");
                    ui.add_space(4.);
                    ui.horizontal_wrapped(|ui| {
                        if action(ui, "选择文件").clicked() {
                            self.import_files(ui.ctx(), cx, None);
                        }
                        if ui.button("扫描文件夹").clicked() {
                            if let Some(path) = rfd::FileDialog::new().pick_folder() {
                                self.start(ui.ctx(), "扫描文件夹", move |cancel| {
                                    scan(&path, &cancel).map(Event::Folder)
                                });
                            }
                        }
                        if ui.button("从手机接续").clicked() {
                            cx.navigate = Some("sync".into());
                        }
                    });
                    ui.separator();
                    ui.weak(format!(
                        "支持 {}",
                        content::EXTENSIONS.join(" · ").to_ascii_uppercase()
                    ));
                };
                if side_by_side {
                    ui.horizontal(|ui| {
                        scene(ui);
                        ui.add_space(10.);
                        ui.vertical(|ui| {
                            ui.set_width(ui.available_width());
                            intro(ui);
                        });
                    });
                } else {
                    scene(ui);
                    ui.add_space(6.);
                    intro(ui);
                }
            });
    }

    pub(super) fn shelf_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if self.rack.edit.is_some() {
            self.edit_book(ui);
            return;
        }
        if self.rack.folder.is_some() {
            self.folder_ui(ui);
            return;
        }
        if let Some(id) = self.pending_removal.clone() {
            let title = self
                .shelf
                .book(&id)
                .map(|b| b.title.clone())
                .unwrap_or_default();
            surface(ui).show(ui,|ui|{
                ui.label(format!("从这台电脑移除《{title}》？原文件和其他设备保持不变，本机书签与笔记会一并移除。"));
                ui.horizontal_wrapped(|ui|{
                    if ui.button("保留").clicked(){self.pending_removal=None;}
                    if ui.button("确认移除").clicked(){
                        self.shelf.books.retain(|b|b.id!=id);
                        self.rack.picked.remove(&id);
                        self.changes.dirty=true;
                        self.pending_removal=None;
                    }
                });
            });
            return;
        }
        if self.shelf.books.is_empty() {
            crate::scroll::vertical()
                .id_salt("empty-books")
                .auto_shrink([false, true])
                .show(ui, |ui| self.empty_shelf(ui, cx));
            return;
        }
        let Some(dir) = self.cache.clone() else {
            return;
        };
        let size = ui.available_size();
        if size.x >= 920. && size.y >= 390. {
            ui.horizontal_top(|ui| {
                ui.spacing_mut().item_spacing.x = 12.;
                let sidebar = (size.x * 0.19).clamp(192., 248.);
                ui.allocate_ui_with_layout(
                    vec2(sidebar, size.y),
                    Layout::top_down(Align::Min),
                    |ui| {
                        ui.set_width(sidebar);
                        crate::scroll::vertical()
                            .id_salt("shelf-groups")
                            .auto_shrink([false, false])
                            .show(ui, |ui| self.group_panel(ui));
                    },
                );
                let remaining = ui.available_size();
                ui.allocate_ui_with_layout(remaining, Layout::top_down(Align::Min), |ui| {
                    ui.set_width(remaining.x);
                    self.shelf_results(ui, cx, &dir, true);
                });
            });
        } else {
            self.shelf_results(ui, cx, &dir, false);
        }
    }

    fn shelf_results(&mut self, ui: &mut Ui, cx: &mut Context<'_>, dir: &Cache, sidebar: bool) {
        // Keep the controls in reach on a desktop. When height is limited,
        // they scroll with the grid so the last row remains reachable.
        let pinned = ui.available_width() >= 680. && ui.available_height() >= 470.;
        let toolbar = pinned.then(|| self.toolbar(ui, sidebar));
        let mut next = None;
        let mut ids = Vec::new();
        let salt = (
            "shelf-grid",
            &self.rack.filters.group.clone(),
            self.rack.filters.archive,
        );
        crate::scroll::vertical()
            .id_salt(salt)
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing.y = 9.;
                let display = toolbar.unwrap_or_else(|| self.toolbar(ui, sidebar));
                ids = self
                    .rack
                    .filters
                    .indices(&self.shelf, cx.query, display.order);
                if self.rack.managing {
                    self.manage(ui, &ids);
                }
                if ids.is_empty() {
                    ui.weak("没有符合条件的书籍，可清除筛选或切换分组。");
                    return;
                }
                if !self.rack.managing
                    && !self.rack.filters.archive
                    && self.rack.filters.text.is_empty()
                    && cx.query.is_empty()
                {
                    if let Some(book) = self.shelf.book(&self.shelf.last).filter(|b| {
                        !b.archived
                            && !b.hidden
                            && b.local()
                            && ids.iter().any(|&i| self.shelf.books[i].id == b.id)
                    }) {
                        if resume(ui, book, &mut self.pictures, dir) {
                            next = Some((book.id.clone(), Intent::Read));
                        }
                    }
                }
                ui.horizontal_wrapped(|ui| {
                    ui.label(
                        RichText::new(if self.rack.filters.group.is_empty() {
                            if self.rack.filters.archive {
                                "归档"
                            } else {
                                "全部书籍"
                            }
                        } else {
                            &self.rack.filters.group
                        })
                        .strong()
                        .size(17.),
                    );
                    ui.weak(format!(
                        "{} 本  ·  在读 {} 本  ·  已读完 {} 本",
                        ids.len(),
                        ids.iter()
                            .filter(|&&i| progress(&self.shelf.books[i]) == 2)
                            .count(),
                        ids.iter()
                            .filter(|&&i| progress(&self.shelf.books[i]) == 3)
                            .count()
                    ));
                });
                let width = (ui.available_width() - 10.).max(96.);
                let list = matches!(display.mode, 1 | 3);
                let tight = matches!(display.mode, 2 | 3);
                let gap = if tight { 11. } else { 18. };
                let ideal = if tight { 116. } else { 150. };
                let automatic = ((width + gap) / (ideal + gap)).floor().max(1.) as usize;
                let cols = if list {
                    1
                } else if display.columns == 0 {
                    automatic
                } else {
                    display
                        .columns
                        .min(((width + gap) / (110. + gap)).floor().max(1.) as usize)
                };
                let cell = ((width + gap) / cols as f32 - gap).min(if list { width } else { 202. });
                for row in ids.chunks(cols) {
                    ui.horizontal_top(|ui| {
                        ui.spacing_mut().item_spacing.x = gap;
                        for &i in row {
                            let b = &self.shelf.books[i];
                            let chosen = self.rack.picked.contains(&b.id);
                            ui.push_id(&b.id, |ui| {
                                ui.allocate_ui_with_layout(
                                    vec2(cell, 1.),
                                    Layout::top_down(Align::Min),
                                    |ui| {
                                        ui.set_width(cell);
                                        ui.spacing_mut().item_spacing.y = 4.;
                                        let height = if list {
                                            if tight {
                                                54.
                                            } else {
                                                94.
                                            }
                                        } else {
                                            (cell * 1.36).min(275.)
                                        };
                                        let cw = if list { height * 0.73 } else { cell };
                                        let mut activate = false;
                                        let mut intent = None;
                                        ui.horizontal_top(|ui| {
                                            let hit = cover(
                                                ui,
                                                b,
                                                &b.extra,
                                                &b.title,
                                                &b.author,
                                                &mut self.pictures,
                                                dir,
                                                cw,
                                                height,
                                            );
                                            if chosen {
                                                ui.painter().rect_stroke(
                                                    hit.rect,
                                                    9,
                                                    Stroke::new(3.0_f32, accent(ui)),
                                                    StrokeKind::Inside,
                                                );
                                            }
                                            if b.pinned || b.favorite || self.rack.managing {
                                                let icon = if self.rack.managing {
                                                    if chosen {
                                                        "✓"
                                                    } else {
                                                        "○"
                                                    }
                                                } else if b.pinned {
                                                    "顶"
                                                } else {
                                                    "★"
                                                };
                                                let p = hit.rect.left_top()
                                                    + vec2(
                                                        14.,
                                                        if list { height * 0.54 } else { 14. },
                                                    );
                                                ui.painter().circle_filled(
                                                    p,
                                                    10.,
                                                    Color32::from_black_alpha(146),
                                                );
                                                ui.painter().text(
                                                    p,
                                                    egui::Align2::CENTER_CENTER,
                                                    icon,
                                                    FontId::proportional(13.),
                                                    Color32::WHITE,
                                                );
                                            }
                                            hit.context_menu(|ui| {
                                                menu(ui, b, cx.store.is_preview(), &mut intent)
                                            });
                                            activate |= hit.clicked();
                                            if list {
                                                ui.vertical(|ui| {
                                                    ui.set_width(ui.available_width());
                                                    details(
                                                        ui,
                                                        b,
                                                        &self.shelf.rules,
                                                        display,
                                                        cx.store.is_preview(),
                                                        &mut intent,
                                                        &mut activate,
                                                    );
                                                });
                                            }
                                        });
                                        if !list && display.mode != 4 {
                                            details(
                                                ui,
                                                b,
                                                &self.shelf.rules,
                                                display,
                                                cx.store.is_preview(),
                                                &mut intent,
                                                &mut activate,
                                            );
                                        }
                                        if activate {
                                            intent = Some(
                                                if self.rack.managing
                                                    || ui.input(|i| {
                                                        i.modifiers.command || i.modifiers.shift
                                                    })
                                                {
                                                    Intent::Pick
                                                } else {
                                                    Intent::Read
                                                },
                                            );
                                        }
                                        if let Some(op) = intent {
                                            next = Some((b.id.clone(), op));
                                        }
                                    },
                                );
                            });
                        }
                    });
                }
            });
        if let Some((id, op)) = next {
            self.act(ui, cx, &ids, &id, op);
        }
    }

    fn act(&mut self, ui: &Ui, cx: &mut Context<'_>, ids: &[usize], id: &str, op: Intent) {
        let Some(b) = self.shelf.books.iter_mut().find(|b| b.id == id) else {
            return;
        };
        match op {
            Intent::Read => self.open(ui.ctx(), cx, id),
            Intent::Pick => {
                self.rack
                    .pick(&self.shelf.books, ids, id, ui.input(|i| i.modifiers.shift))
            }
            Intent::Edit => {
                self.rack.edit = Some(Edit {
                    id: id.into(),
                    title: b.title.clone(),
                    author: b.author.clone(),
                    groups: groups(b).collect::<Vec<_>>().join("，"),
                    tags: b.extra.tags.join("，"),
                    extra: b.extra.clone(),
                });
            }
            Intent::Pin => {
                b.pinned = !b.pinned;
                self.changes.dirty = true;
            }
            Intent::Favorite => {
                b.favorite = !b.favorite;
                self.changes.metadata(id);
            }
            Intent::Archive => {
                b.archived = !b.archived;
                self.changes.metadata(id);
            }
            Intent::Privacy => {
                b.hidden = !b.hidden;
                self.changes.metadata(id);
                if !b.hidden && b.position.at > 0 {
                    self.changes.location(id);
                }
            }
            Intent::Remove => self.pending_removal = Some(id.into()),
            Intent::Refresh => {
                self.check_serials(vec![id.to_owned()], false);
                ui.ctx().request_repaint();
            }
            Intent::Offline => self.select_serial(id),
        }
    }
}

#[derive(Clone, Copy)]
enum Intent {
    Read,
    Pick,
    Edit,
    Pin,
    Favorite,
    Archive,
    Privacy,
    Remove,
    Refresh,
    Offline,
}

fn menu(ui: &mut Ui, b: &Book, preview: bool, intent: &mut Option<Intent>) {
    ui.weak(format!(
        "累计阅读 {} 分钟 · {} 个书签",
        b.seconds / 60,
        b.marks.len()
    ));
    for (op, text) in [
        (Intent::Read, "继续阅读"),
        (Intent::Edit, "书籍详情与换封面"),
        (Intent::Pick, "选择这本"),
        (
            Intent::Favorite,
            if b.favorite {
                "取消收藏"
            } else {
                "加入收藏"
            },
        ),
        (Intent::Pin, if b.pinned { "取消置顶" } else { "置顶" }),
        (
            Intent::Archive,
            if b.archived {
                "取消归档"
            } else {
                "移到归档"
            },
        ),
        (
            Intent::Privacy,
            if b.hidden {
                "允许同步此书"
            } else {
                "仅在本机保留后续更改"
            },
        ),
        (Intent::Refresh, "更新目录"),
        (Intent::Offline, "追更与缓存"),
        (Intent::Remove, "从本机移除"),
    ] {
        if matches!(op, Intent::Privacy) && b.web.is_some()
            || matches!(op, Intent::Refresh | Intent::Offline) && b.web.is_none()
        {
            continue;
        }
        if ui
            .add_enabled(
                !matches!(op, Intent::Refresh) || !preview,
                egui::Button::new(text),
            )
            .clicked()
        {
            *intent = Some(op);
            ui.close_menu();
        }
    }
}

fn details(
    ui: &mut Ui,
    b: &Book,
    rules: &[Source],
    view: Display,
    preview: bool,
    intent: &mut Option<Intent>,
    activate: &mut bool,
) {
    if matches!(view.mode, 1 | 3) && view.progress && ui.available_width() >= 490. {
        let full = ui.available_width();
        let meter = (full * 0.30).clamp(150., 280.);
        let text = full - meter - ui.spacing().item_spacing.x;
        ui.horizontal_top(|ui| {
            ui.allocate_ui_with_layout(vec2(text, 1.), Layout::top_down(Align::Min), |ui| {
                ui.set_width(text);
                book_info(ui, b, rules, view, preview, intent, activate);
            });
            ui.allocate_ui_with_layout(vec2(meter, 1.), Layout::top_down(Align::Min), |ui| {
                ui.set_width(meter);
                ui.add_space(if view.mode == 3 { 6. } else { 18. });
                reading_progress(ui, b);
            });
        });
    } else {
        book_info(ui, b, rules, view, preview, intent, activate);
        if view.progress {
            reading_progress(ui, b);
        }
    }
}

fn book_info(
    ui: &mut Ui,
    b: &Book,
    rules: &[Source],
    view: Display,
    preview: bool,
    intent: &mut Option<Intent>,
    activate: &mut bool,
) {
    ui.horizontal(|ui| {
        ui.spacing_mut().item_spacing.x = 4.;
        let width = (ui.available_width() - 48.).max(20.);
        let title = egui::Label::new(RichText::new(&b.title).size(15.).strong())
            .truncate()
            .sense(Sense::click());
        let hit = ui
            .allocate_ui_with_layout(
                vec2(width, 27.),
                Layout::left_to_right(Align::Center),
                |ui| {
                    ui.set_width(width);
                    ui.add(title).on_hover_text(&b.title)
                },
            )
            .inner;
        hit.context_menu(|ui| menu(ui, b, preview, intent));
        *activate |= hit.clicked();
        ui.menu_button("⋯", |ui| menu(ui, b, preview, intent));
    });
    let mut meta = vec![];
    if view.author {
        meta.push(if b.author.is_empty() {
            b.kind.clone()
        } else {
            format!("{} · {}", b.author, b.kind)
        });
    }
    if view.source {
        meta.push(source(b, rules).to_string());
    }
    if view.group {
        meta.extend(groups(b).map(str::to_owned));
        if !b.extra.series.is_empty() {
            meta.push(b.extra.series.clone());
        }
    }
    if !meta.is_empty() {
        let text = meta.join(" · ");
        ui.add(egui::Label::new(RichText::new(&text).weak().size(13.)).truncate())
            .on_hover_text(text);
    }
    if view.latest {
        if let Some((title, _)) = b.web.as_ref().and_then(|w| w.list.last()) {
            ui.add(
                egui::Label::new(RichText::new(format!("最新  {title}")).weak().size(13.))
                    .truncate(),
            )
            .on_hover_text(title);
        }
    }
}

fn reading_progress(ui: &mut Ui, b: &Book) {
    let title = b
        .web
        .as_ref()
        .and_then(|web| web.list.get(b.position.page))
        .filter(|_| b.position.at > 0 && !b.position.finished)
        .map(|(s, _)| format!("{}% · {s}", b.position.percent))
        .unwrap_or_else(|| b.summary());
    ui.add(egui::Label::new(RichText::new(&title).size(13.).color(accent(ui))).truncate())
        .on_hover_text(title);
    ui.add(
        egui::ProgressBar::new(f32::from(b.position.percent) / 100.)
            .desired_height(4.)
            .fill(accent(ui)),
    );
}

fn resume(ui: &mut Ui, b: &Book, pics: &mut Pictures, dir: &Cache) -> bool {
    let mut open = false;
    egui::Frame::new()
        .fill(if ui.visuals().dark_mode {
            Color32::from_rgb(25, 60, 63)
        } else {
            Color32::from_rgb(220, 239, 233)
        })
        .inner_margin(11)
        .corner_radius(10)
        .show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let wide = ui.available_width() >= 490.;
            ui.horizontal(|ui| {
                open |= cover(ui, b, &b.extra, &b.title, &b.author, pics, dir, 43., 60.).clicked();
                let width = (ui.available_width() - if wide { 118. } else { 0. }).max(80.);
                ui.allocate_ui_with_layout(vec2(width, 1.), Layout::top_down(Align::Min), |ui| {
                    ui.set_width(width);
                    ui.spacing_mut().item_spacing.y = 3.;
                    let hit = ui
                        .add(
                            egui::Label::new(RichText::new(&b.title).size(18.).strong())
                                .truncate()
                                .sense(Sense::click()),
                        )
                        .on_hover_text(&b.title);
                    open |= hit.clicked();
                    let summary = format!("上次读到  {}  ·  {} 分钟", b.summary(), b.seconds / 60);
                    ui.add(
                        egui::Label::new(RichText::new(&summary).color(accent(ui)).size(13.))
                            .truncate(),
                    )
                    .on_hover_text(summary);
                    if !wide {
                        open |= action(ui, "继续阅读").clicked();
                    }
                });
                if wide {
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        open |= action(ui, "继续阅读").clicked();
                    });
                }
            });
        });
    open
}

fn cover(
    ui: &mut Ui,
    b: &Book,
    extra: &Details,
    title: &str,
    author: &str,
    pictures: &mut Pictures,
    dir: &Cache,
    w: f32,
    h: f32,
) -> egui::Response {
    let (r, response) = ui.allocate_exact_size(vec2(w, h), Sense::click());
    if !ui.is_rect_visible(r) {
        return response;
    }
    let custom = runtime::hex_id(&extra.image, 64);
    let tex = if custom {
        pictures.load(
            ui.ctx(),
            &format!("jacket:{}", extra.image),
            false,
            Picture::Cover(dir.child("jackets"), extra.image.clone()),
        )
    } else if extra.art == 0 && b.has_file() && !b.cover.is_empty() {
        pictures.load(
            ui.ctx(),
            &format!("cover:{}", b.hash),
            false,
            Picture::Cover(dir.child("covers"), b.hash.clone()),
        )
    } else {
        None
    };
    let p = ui.painter_at(r);
    let seed = b.id.bytes().take(12).fold(0usize, |acc, x| {
        acc.wrapping_mul(31).wrapping_add(x as usize)
    });
    let palette = if extra.art > 0 {
        usize::from(extra.color) % 5
    } else {
        seed % 5
    };
    let (bg, ink, glow) = [
        ([25, 81, 78], [253, 240, 210], [118, 179, 152]),
        ([42, 64, 101], [247, 235, 201], [130, 164, 209]),
        ([144, 68, 47], [255, 235, 192], [226, 144, 102]),
        ([82, 60, 92], [251, 233, 217], [180, 136, 160]),
        ([230, 206, 163], [67, 53, 42], [180, 115, 67]),
    ][palette];
    let bg = Color32::from_rgb(bg[0], bg[1], bg[2]);
    let ink = Color32::from_rgb(ink[0], ink[1], ink[2]);
    let glow = Color32::from_rgb(glow[0], glow[1], glow[2]);
    let point = |x: f32, y: f32| r.min + vec2(x * w, y * h);
    p.rect_filled(r, 9, bg);
    if let Some(t) = tex {
        let size = t.size_vec2();
        let scale = (w / size.x).min(h / size.y);
        let place = Rect::from_center_size(r.center(), size * scale);
        egui::Image::new((t.id(), place.size()))
            .corner_radius(7)
            .paint_at(ui, place);
    } else {
        let art = if extra.art > 0 {
            usize::from(extra.art - 1) % 5
        } else {
            (seed / 5) % 5
        };
        let pen = Stroke::new((w / 110.).max(0.8), glow);
        let sun = |x, y, rad: f32| {
            p.circle_filled(point(x, y), rad * w, ink);
        };
        match art {
            0 => {
                sun(0.73, 0.52, 0.09);
                for i in 0..7 {
                    let z = 0.025 * i as f32;
                    p.add(egui::Shape::line(
                        vec![
                            point(0., 0.67 + z),
                            point(0.29, 0.53 + z),
                            point(0.53, 0.66 + z),
                            point(0.81, 0.6 + z),
                            point(1., 0.69 + z),
                        ],
                        pen,
                    ));
                }
            }
            1 => {
                sun(0.32, 0.53, 0.115);
                for i in 0..7 {
                    p.add(egui::Shape::line(
                        (0..=48)
                            .map(|j| {
                                let x = j as f32 / 48.;
                                point(
                                    x,
                                    0.612
                                        + 0.028 * i as f32
                                        + 0.027 * (x * 8. + i as f32 * 0.18).sin(),
                                )
                            })
                            .collect(),
                        pen,
                    ));
                }
            }
            2 => {
                for i in 0..7 {
                    p.circle_stroke(point(0.54, 0.63), w * (0.07 + 0.035 * i as f32), pen);
                }
                sun(0.54, 0.63, 0.07);
                sun(0.70, 0.52, 0.025);
            }
            3 => {
                sun(0.65, 0.54, 0.085);
                for i in 0..12 {
                    let x = 0.07 + i as f32 * 0.078;
                    let y = 0.52 + 0.108 * (x * 5.).sin().abs();
                    p.line_segment([point(x, y), point(x, 0.82)], pen);
                    for n in 1..5 {
                        let a = n as f32 * 0.017;
                        p.add(egui::Shape::line(
                            vec![
                                point(x - a, y + 2. * a),
                                point(x, y + a),
                                point(x + a, y + 2. * a),
                            ],
                            pen,
                        ));
                    }
                }
            }
            _ => {
                for i in 0..5 {
                    let d = i as f32 * 0.037;
                    p.rect_stroke(
                        Rect::from_min_max(
                            point(0.12 + d, 0.46 + d * 0.7),
                            point(0.91 - d, 0.81 - d * 0.7),
                        ),
                        4,
                        pen,
                        StrokeKind::Inside,
                    );
                }
                sun(0.52, 0.63, 0.052);
            }
        }
        p.line_segment(
            [point(0.042, 0.035), point(0.042, 0.965)],
            Stroke::new(1.0_f32, Color32::from_black_alpha(50)),
        );
        if w >= 55. {
            let title = RichText::new(trim_title(title, 36))
                .size((w * 0.135).clamp(11., 24.))
                .strong()
                .color(ink);
            let galley = egui::WidgetText::from(title).into_galley(
                ui,
                Some(egui::TextWrapMode::Wrap),
                w * 0.82,
                egui::TextStyle::Heading,
            );
            let limit = r.intersect(Rect::from_min_max(point(0.08, 0.065), point(0.94, 0.43)));
            p.with_clip_rect(limit.intersect(ui.clip_rect())).galley(
                point(0.105, 0.085),
                galley,
                ink,
            );
            p.with_clip_rect(
                Rect::from_min_max(point(0.08, 0.85), point(0.96, 0.98)).intersect(ui.clip_rect()),
            )
            .text(
                point(0.105, 0.91),
                egui::Align2::LEFT_CENTER,
                trim_title(author, 10),
                FontId::proportional((w * 0.084).clamp(8., 15.)),
                ink,
            );
        }
    }
    if response.hovered() {
        p.rect_stroke(r, 9, Stroke::new(2.0_f32, accent(ui)), StrokeKind::Inside);
    }
    response.on_hover_text(title)
}

pub(super) fn regular(m: &std::fs::Metadata) -> bool {
    if m.file_type().is_symlink() {
        return false;
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if m.file_attributes() & 0x400 != 0 {
            return false;
        }
    }
    true
}

fn scan(root: &Path, stop: &Cancel) -> Result<Folder, String> {
    if !root
        .symlink_metadata()
        .is_ok_and(|m| regular(&m) && m.is_dir())
    {
        return Err("请直接选择普通书籍目录".into());
    }
    let mut pending = vec![root.to_owned()];
    let mut files = Vec::new();
    let mut skipped = 0;
    let mut visited = 0;
    'folders: while let Some(dir) = pending.pop() {
        stop.check()?;
        if !dir
            .symlink_metadata()
            .is_ok_and(|m| regular(&m) && m.is_dir())
        {
            skipped += 1;
            continue;
        }
        let Ok(entries) = std::fs::read_dir(dir) else {
            skipped += 1;
            continue;
        };
        for entry in entries {
            stop.check()?;
            visited += 1;
            if visited > 50000 || files.len() >= 4096 {
                skipped += 1;
                break 'folders;
            }
            let Ok(entry) = entry else {
                skipped += 1;
                continue;
            };
            let path = entry.path();
            let Ok(m) = path.symlink_metadata() else {
                skipped += 1;
                continue;
            };
            if !regular(&m) {
                skipped += 1;
                continue;
            }
            if m.is_dir() {
                pending.push(path);
                continue;
            }
            if m.is_file()
                && path
                    .extension()
                    .and_then(|v| v.to_str())
                    .is_some_and(|v| content::EXTENSIONS.contains(&v.to_ascii_lowercase().as_str()))
            {
                if m.len() <= content::FILE_LIMIT as u64 {
                    files.push(path);
                } else {
                    skipped += 1;
                }
            }
        }
    }
    files.sort();
    let selected = (0..files.len().min(40)).collect();
    Ok(Folder {
        files,
        selected,
        skipped,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::shared::Store;
    fn sample() -> Shelf {
        let mut s = Shelf::default();
        for i in 0..9u8 {
            let hash = digest(&[i]);
            let mut b = Book {
                id: hash[..32].into(),
                hash,
                kind: "EPUB".into(),
                title: format!("合成书 {i}"),
                author: "合成作者".into(),
                group: if i % 2 == 0 {
                    "科普".into()
                } else {
                    "旅行".into()
                },
                added: i as i64,
                ..Default::default()
            };
            b.extra.series = "航海录".into();
            b.extra.volume = 9 - i as u16;
            b.extra.tags = vec!["远行".into()];
            b.position.percent = i * 10;
            b.position.at = i as i64;
            b.position.finished = i == 8;
            s.books.push(b);
        }
        s
    }
    #[test]
    fn old_groups_and_imported_progress_survive_local_organisation() {
        let legacy = serde_json::json!({"books":[{"group":"旧分组","title":"一","position":{"page":23,"percent":54}}]});
        let mut s: Shelf = serde_json::from_value(legacy).unwrap();
        assert_eq!(s.layout.main, Display::default());
        let b = &mut s.books[0];
        change_groups(b, &names("地理，杂谈,地理"), Groups::Add);
        assert_eq!(groups(b).collect::<Vec<_>>(), ["旧分组", "地理", "杂谈"]);
        change_groups(b, &names("旧分组"), Groups::Remove);
        assert_eq!(b.group, "地理");
        change_groups(b, &names("原野、海洋"), Groups::Replace);
        let copy: Shelf = serde_json::from_value(serde_json::to_value(&s).unwrap()).unwrap();
        assert_eq!(groups(&copy.books[0]).collect::<Vec<_>>(), ["原野", "海洋"]);
        assert_eq!(copy.books[0].position.percent, 54);
    }

    #[test]
    fn combined_filters_and_shift_range_preserve_other_groups() {
        let s = sample();
        let mut r = Organizer::default();
        r.filters.group = "科普".into();
        r.filters.tag = "远行".into();
        r.filters.progress = 2;
        let ids = r.filters.indices(&s, "作者", 5);
        assert_eq!(ids, [6, 4, 2]);
        r.pick(&s.books, &ids, &s.books[6].id, false);
        r.pick(&s.books, &ids, &s.books[2].id, true);
        assert_eq!(r.picked.len(), 3);
        r.filters.group = "旅行".into();
        let ids = r.filters.indices(&s, "", 5);
        r.pick(&s.books, &ids, &s.books[1].id, true);
        assert_eq!(r.picked.len(), 4);
        assert!(r.back());
        assert!(r.picked.is_empty());
        assert!(r.back());
        assert!(r.filters == Filters::default());
    }

    #[test]
    fn folder_preview_limits_selection_and_leaves_originals_alone() {
        let store = Store::memory();
        let dir = store.dir().join("book-test");
        std::fs::create_dir_all(dir.join("group")).unwrap();
        for i in 0..42 {
            std::fs::write(dir.join("group").join(format!("{i}.TXT")), b"fixture").unwrap();
        }
        std::fs::write(dir.join("ignore.bin"), b"fixture").unwrap();
        let preview = scan(&dir, &Cancel::default()).unwrap();
        assert_eq!(preview.files.len(), 42);
        assert_eq!(preview.selected.len(), 40);
        assert_eq!(std::fs::read(&preview.files[0]).unwrap(), b"fixture");
    }

    #[test]
    fn folder_preview_recognizes_every_import_extension() {
        let store = Store::memory();
        let dir = store.dir().join("formats");
        std::fs::create_dir(&dir).unwrap();
        for ext in content::EXTENSIONS {
            std::fs::write(
                dir.join(format!("sample.{}", ext.to_ascii_uppercase())),
                b"fixture",
            )
            .unwrap();
        }
        let preview = scan(&dir, &Cancel::default()).unwrap();
        assert_eq!(preview.files.len(), content::EXTENSIONS.len());
        for ext in content::EXTENSIONS {
            assert!(preview
                .files
                .iter()
                .any(|f| f.extension().is_some_and(|s| s.eq_ignore_ascii_case(ext))));
        }
    }

    #[test]
    fn all_shelf_views_and_details_fit_small_and_wide_panels() {
        let ctx = egui::Context::default();
        let mut store = Store::memory();
        let mut cx = Context {
            store: &mut store,
            query: "",
            navigate: None,
            notice: None,
        };
        let mut app = Books::default();
        app.tick(&ctx, &mut cx);
        app.shelf = sample();
        app.shelf.last = app.shelf.books[0].id.clone();
        for w in [380., 920., 1800.] {
            for mode in 0..6 {
                app.shelf.layout.main.mode = mode;
                app.rack.filtering = mode == 1;
                app.rack.managing = mode == 3;
                let id = app.shelf.last.clone();
                let raw = egui::RawInput {
                    screen_rect: Some(Rect::from_min_size(egui::pos2(0., 0.), vec2(w, 890.))),
                    ..Default::default()
                };
                let _ = ctx.run(raw, |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        if mode == 5 {
                            app.act(ui, &mut cx, &[], &id, Intent::Edit);
                        }
                        app.ui(ui, &mut cx);
                        assert!(
                            ui.min_rect().right() <= w + 2.,
                            "{mode} {w} {:?}",
                            ui.min_rect()
                        );
                    });
                });
                app.rack.edit = None;
            }
        }
    }
}
