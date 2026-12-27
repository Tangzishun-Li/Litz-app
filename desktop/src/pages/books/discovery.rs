//! Searches run only after an explicit submit, one source at a time. Switching
//! to the local shelf never expands a network scope or resends the keyword.
use super::*;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, VecDeque};

#[derive(Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(default)]
pub(super) struct Scope {
    mode: u8,
    chosen: BTreeSet<String>,
}
impl Scope {
    pub(super) fn all() -> Self {
        Self {
            mode: 1,
            ..Default::default()
        }
    }
    fn includes(&self, s: &Source, shelf: &Shelf) -> bool {
        match self.mode {
            0 | 1 => true,
            2 => shelf.library.matches(&self.chosen, &s.base),
            3 => s
                .group
                .split([',', '，'])
                .any(|g| self.chosen.contains(g.trim())),
            4 => self.chosen.contains(&s.base),
            _ => false,
        }
    }
    pub(super) fn eligible<'a>(&self, shelf: &'a Shelf) -> Vec<&'a Source> {
        let mut rows: Vec<_> = shelf
            .rules
            .iter()
            .filter(|s| s.enabled && self.includes(s, shelf))
            .collect();
        rows.sort_by_key(|s| std::cmp::Reverse(s.score));
        let mut seen = BTreeSet::new();
        rows.retain(|s| seen.insert(&s.base));
        if self.mode == 0 {
            rows.truncate(1);
        }
        rows
    }
}

#[derive(Default)]
pub(super) struct Desk {
    pub(super) scope: Scope,
    choosing: bool,
    filter: String,
    local: bool,
    local_query: String,
    active: String,
    queue: VecDeque<Source>,
    running: Option<(Source, Job<Vec<Hit>>)>,
    failed: BTreeSet<String>,
    visited: usize,
    total: usize,
    summary: Vec<(String, String)>,
    stopped: bool,
    result_page: usize,
    detail: Option<Book>,
    chapter: String,
    group: String,
}

impl Desk {
    pub(super) fn busy(&self) -> bool {
        self.running.is_some() || !self.queue.is_empty()
    }
    pub(super) fn stop(&mut self) {
        self.running = None;
        self.queue.clear();
        self.stopped = true;
    }
    pub(super) fn submit(&mut self, q: &str, rows: Vec<Source>, retry: bool) {
        self.stop();
        self.active = q.into();
        self.choosing = false;
        self.queue = rows.into();
        self.failed.clear();
        self.visited = 0;
        self.total = self.queue.len();
        self.stopped = false;
        self.summary.clear();
        if !retry {
            self.result_page = 0;
        }
    }
    pub(super) fn enabled(s: &Source, shelf: &Shelf) -> bool {
        shelf.rules.iter().any(|r| r.enabled && r == s)
    }
    pub(super) fn advance(&mut self, ctx: &egui::Context, shelf: &Shelf, results: &mut Vec<Hit>) {
        if let Some((source, job)) = &self.running {
            let res = if !Self::enabled(source, shelf) || !self.scope.includes(source, shelf) {
                Some(Err("已停用或变化".into()))
            } else {
                job.poll()
            };
            if let Some(res) = res {
                let (source, _) = self.running.take().unwrap();
                self.visited += 1;
                let text = match res {
                    Ok(hits) => {
                        let count = hits.len();
                        for hit in hits {
                            if results.len() >= 4096 {
                                self.stop();
                                break;
                            }
                            if !results
                                .iter()
                                .any(|h| h.source == hit.source && h.detail == hit.detail)
                            {
                                results.push(hit);
                            }
                        }
                        format!("{count} 本")
                    }
                    Err(_) => {
                        self.failed.insert(source.base.clone());
                        "未完成".to_owned()
                    }
                };
                self.summary.push((source.name, text));
            }
        }
        if self.running.is_none() {
            while let Some(source) = self.queue.pop_front() {
                if !Self::enabled(&source, shelf) || !self.scope.includes(&source, shelf) {
                    self.visited += 1;
                    self.summary.push((source.name, "已停用或变更".into()));
                    continue;
                }
                let run = source.clone();
                let query = self.active.clone();
                self.running = Some((
                    source,
                    Job::launch(ctx, move |cancel| run.search(&query, &cancel)),
                ));
                break;
            }
        }
        if self.busy() {
            ctx.request_repaint_after(Duration::from_millis(160));
        }
    }
}

fn editions(rows: &[Hit]) -> Vec<Vec<&Hit>> {
    let mut grouped: Vec<Vec<&Hit>> = vec![];
    let mut keys = BTreeMap::new();
    for h in rows {
        let key = (
            h.title.trim().to_lowercase(),
            h.author.trim().to_lowercase(),
        );
        if key.1.is_empty() {
            grouped.push(vec![h]);
            continue;
        }
        let idx = *keys.entry(key).or_insert_with(|| {
            grouped.push(vec![]);
            grouped.len() - 1
        });
        grouped[idx].push(h);
    }
    grouped
}

impl Books {
    pub(super) fn discover_lists(&mut self, ids: BTreeSet<String>) {
        self.pick_scope(Scope {
            mode: 2,
            chosen: ids,
        });
    }
    pub(super) fn discover_sources(&mut self, selected: BTreeSet<String>) {
        self.pick_scope(Scope {
            mode: 4,
            chosen: selected,
        });
    }
    fn pick_scope(&mut self, scope: Scope) {
        self.discovery = Desk {
            scope,
            ..Default::default()
        };
        self.tab = Tab::Search;
        self.results.clear();
    }
    pub(super) fn back_discovery(&mut self) -> bool {
        let d = &mut self.discovery;
        if d.detail.take().is_some() {
            return true;
        }
        if d.choosing {
            d.choosing = false;
            return true;
        }
        if d.local {
            d.local = false;
            return true;
        }
        if d.busy() {
            d.stop();
            return true;
        }
        false
    }
    pub(super) fn poll_search(&mut self, ctx: &egui::Context, preview: bool) {
        if self.discovery.busy() {
            if preview {
                self.discovery.stop();
            } else {
                self.discovery.advance(ctx, &self.shelf, &mut self.results);
            }
        }
    }
    fn scopes(&mut self, ui: &mut Ui) {
        let s = &self.shelf;
        let d = &mut self.discovery;
        let mut choose = None;
        ui.horizontal_wrapped(|ui| {
            for (i, name) in ["优先一个", "全部", "订阅", "分组", "指定书源"]
                .iter()
                .enumerate()
            {
                if ui
                    .selectable_value(&mut d.scope.mode, i as u8, *name)
                    .changed()
                {
                    d.scope.chosen.clear();
                    d.filter.clear();
                }
            }
        });
        let items: Vec<(String, String)> = match d.scope.mode {
            2 => s
                .library
                .domains()
                .map(|(k, v)| (k.into(), v.into()))
                .collect(),
            3 => s
                .rules
                .iter()
                .flat_map(|r| r.group.split([',', '，']))
                .map(str::trim)
                .filter(|g| !g.is_empty())
                .collect::<BTreeSet<_>>()
                .iter()
                .map(|s| (s.to_string(), s.to_string()))
                .collect(),
            4 => s
                .rules
                .iter()
                .map(|r| (r.base.clone(), r.name.clone()))
                .collect(),
            _ => vec![],
        };
        if d.scope.mode >= 2 {
            ui.horizontal_wrapped(|ui| {
                let width = (ui.available_width() - 246.).clamp(164., 410.);
                crate::desktop_ui::search_limited(ui, &mut d.filter, "筛选来源", width, 90);
                if ui.button("清空勾选").clicked() {
                    d.scope.chosen.clear();
                }
                ui.weak(format!("已选 {} 项", d.scope.chosen.len()));
            });
            let q = d.filter.trim().to_lowercase();
            let visible: Vec<_> = items
                .iter()
                .filter(|(_, v)| v.to_lowercase().contains(&q))
                .collect();
            if visible.is_empty() {
                ui.weak("没有匹配的来源，请先添加订阅、分组或书源。");
            }
            crate::scroll::vertical()
                .id_salt("scope-choices")
                .max_height(160.)
                .show_rows(ui, 32., visible.len(), |ui, range| {
                    for i in range {
                        let (key, name) = visible[i];
                        ui.push_id(key, |ui| {
                            ui.horizontal(|ui| {
                                let mut selected = d.scope.chosen.contains(key);
                                if ui
                                    .checkbox(
                                        &mut selected,
                                        trim_title(
                                            name,
                                            ((ui.available_width() - 110.) / 17.).clamp(6., 45.)
                                                as usize,
                                        ),
                                    )
                                    .on_hover_text(name)
                                    .changed()
                                {
                                    if selected {
                                        d.scope.chosen.insert(key.clone());
                                    } else {
                                        d.scope.chosen.remove(key);
                                    }
                                }
                                if ui.small_button("只搜这项").clicked() {
                                    choose = Some(key.to_string());
                                }
                            });
                        });
                    }
                });
            if let Some(key) = choose {
                d.scope.chosen = BTreeSet::from([key]);
            }
        }
        ui.horizontal_wrapped(|ui| {
            if ui.button("选好了").clicked() {
                d.choosing = false;
            }
            if ui.button("固定为默认").clicked() {
                self.shelf.search_scope = d.scope.clone();
                self.changes.dirty = true;
                self.message = "已保存范围，搜索时仍需手动提交".into();
            }
            if ui.button("恢复默认范围").clicked() {
                d.scope = self.shelf.search_scope.clone();
            }
        });
    }
    fn lookup(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let mut local = self.discovery.local;
        let busy = self.discovery.busy();
        ui.horizontal_wrapped(|ui| {
            ui.selectable_value(&mut local, false, "已选书源");
            ui.selectable_value(&mut local, true, "只查书架");
            if local {
                let width = (ui.available_width() - 320.).clamp(194., 520.);
                if ui.available_size_before_wrap().x < width + 8. {
                    ui.end_row();
                }
                crate::desktop_ui::search_limited(
                    ui,
                    &mut self.discovery.local_query,
                    "本机书名、作者或分组",
                    width,
                    128,
                );
                if ui.button("带回关键词").clicked() {
                    self.search_term = self.discovery.local_query.clone();
                    local = false;
                }
            } else {
                if ui
                    .add_enabled(!busy, egui::Button::new("搜索范围"))
                    .clicked()
                {
                    self.discovery.choosing = !self.discovery.choosing;
                }
                if ui.link("订阅").clicked() {
                    self.tab = Tab::Lists;
                }
                if ui.link("管理书源").clicked() {
                    self.tab = Tab::Sources;
                }
            }
        });
        if self.discovery.local != local {
            self.discovery.local = local;
            if local {
                self.discovery.local_query = self.search_term.clone();
                if busy {
                    self.discovery.stop();
                }
            }
        }
        if local {
            return;
        }
        if self.discovery.choosing {
            self.scopes(ui);
        }
        let d = &mut self.discovery;
        let chosen = d.scope.eligible(&self.shelf);
        let total = chosen.len();
        let mut submit = 0;
        let mut retry = false;
        ui.horizontal_wrapped(|ui| {
            let width =
                (ui.available_width() - if total > 12 { 300. } else { 105. }).clamp(188., 580.);
            let input = ui
                .add_enabled_ui(!busy, |ui| {
                    crate::desktop_ui::search_limited(
                        ui,
                        &mut self.search_term,
                        "输入书名或作者",
                        width,
                        128,
                    )
                })
                .inner;
            if !busy
                && (action(
                    ui,
                    if total > 12 {
                        "先搜前 12 个"
                    } else {
                        "搜索"
                    },
                )
                .clicked()
                    || input.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)))
            {
                submit = total.clamp(1, 12);
            }
            if !busy && total > 12 && ui.button(format!("搜索全部 {total} 个")).clicked() {
                submit = total;
            }
            if busy {
                ui.spinner();
                if ui.button("停止搜索").clicked() {
                    d.stop();
                }
            }
        });
        if total > 0 {
            ui.horizontal_wrapped(|ui| {
                ui.colored_label(accent(ui), format!("{total} 个可搜"));
                ui.weak(format!(
                    "关键词发往 {}{}",
                    chosen
                        .iter()
                        .take(3)
                        .map(|s| trim_title(&s.name, 16))
                        .collect::<Vec<_>>()
                        .join("、"),
                    if total > 3 { " 等" } else { "" }
                ));
            });
            ui.collapsing("范围明细", |ui| {
                let names: BTreeSet<_> = chosen.iter().map(|s| &s.base).collect();
                let all: Vec<_> = self
                    .shelf
                    .rules
                    .iter()
                    .filter(|s| d.scope.includes(s, &self.shelf))
                    .collect();
                crate::scroll::vertical()
                    .id_salt("scope-names")
                    .max_height(144.)
                    .show_rows(ui, 24., all.len(), |ui, range| {
                        for i in range {
                            let r = all[i];
                            let status = if !r.enabled {
                                "停用"
                            } else if names.contains(&r.base) {
                                "参与"
                            } else {
                                "未选"
                            };
                            let host = address(&r.base, None)
                                .and_then(|url| url.host_str().map(str::to_owned))
                                .unwrap_or_default();
                            ui.add(
                                egui::Label::new(format!("{status}   {}   ·   {host}", r.name))
                                    .truncate(),
                            );
                        }
                    });
            });
        } else {
            ui.weak("当前范围没有可用来源。可先导入并启用书源，或切换到「只查书架」。");
        }
        if d.total > 0 {
            ui.horizontal_wrapped(|ui| {
                ui.weak(format!(
                    "「{}」已查 {} / {}  ·  未完成 {} 个",
                    trim_title(&d.active, 24),
                    d.visited,
                    d.total,
                    d.failed.len()
                ));
                if d.stopped {
                    ui.weak("已停止，保留已有结果");
                }
                if !busy && !d.failed.is_empty() && ui.button("重试失败项").clicked() {
                    retry = true;
                }
            });
            ui.collapsing("搜索记录", |ui| {
                for (name, report) in &d.summary {
                    ui.label(format!("{name} · {report}"));
                }
            });
        }
        if submit > 0 || retry {
            let q = if retry {
                d.active.clone()
            } else {
                self.search_term.trim().to_owned()
            };
            let targets: Vec<_> = chosen
                .into_iter()
                .filter(|s| !retry || d.failed.contains(&s.base))
                .take(if retry { total } else { submit })
                .cloned()
                .collect();
            if cx.store.is_preview() {
                self.message = "预览中不访问在线书源".into();
            } else if q.is_empty() {
                self.message = "请输入书名或作者".into();
            } else if targets.is_empty() {
                self.message = "当前范围没有可用书源".into();
            } else {
                if !retry {
                    self.results.clear();
                }
                d.submit(&q, targets, retry);
                ui.ctx().request_repaint();
            }
        }
    }
    pub(super) fn search_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        if self.discovery.detail.is_some() {
            self.work_detail(ui, cx);
            return;
        }
        let mut open = None;
        let mut follow = None;
        crate::scroll::vertical()
            .id_salt(("search-books", self.discovery.local))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_min_width(ui.available_width());
                    self.lookup(ui, cx);
                    if !self.discovery.local {
                        self.direct_import(ui, cx);
                    }
                });
                ui.add_space(10.);
                if self.discovery.local {
                    let q = self.discovery.local_query.trim().to_lowercase();
                    for b in self.shelf.books.iter().filter(|b| {
                        !b.archived
                            && !b.hidden
                            && [&b.title, &b.author, &b.group]
                                .iter()
                                .any(|s| s.to_lowercase().contains(&q))
                    }) {
                        ui.push_id(&b.id, |ui| {
                            ui.horizontal_wrapped(|ui| {
                                if ui.button(trim_title(&b.title, 38)).clicked() {
                                    open = Some(b.id.clone());
                                }
                                ui.label(trim_title(&b.author, 22));
                                ui.weak(b.summary());
                            });
                        });
                    }
                    return;
                }
                let rows = editions(&self.results);
                let d = &mut self.discovery;
                let pages = rows.len().div_ceil(30).max(1);
                d.result_page = d.result_page.min(pages - 1);
                if d.total > 0 {
                    ui.horizontal_wrapped(|ui| {
                        ui.heading(format!("{} 部作品", rows.len()));
                        ui.weak(format!("{} 个版本", self.results.len()));
                        if d.result_page > 0 && ui.button("上一页").clicked() {
                            d.result_page -= 1;
                        }
                        if d.result_page + 1 < pages && ui.button("下一页").clicked() {
                            d.result_page += 1;
                        }
                    });
                    if self.results.len() >= 4096 {
                        ui.weak("已展示前 4096 条结果，请缩小范围后再查。");
                    }
                }
                let rules: BTreeMap<_, _> = self
                    .shelf
                    .rules
                    .iter()
                    .filter(|r| r.enabled)
                    .map(|s| (&s.base, s))
                    .collect();
                for group in rows.iter().skip(d.result_page * 30).take(30) {
                    let h = group[0];
                    ui.push_id((&h.source, &h.detail), |ui| {
                        surface(ui).show(ui, |ui| {
                            ui.set_min_width(ui.available_width());
                            ui.horizontal_wrapped(|ui| {
                                ui.label(RichText::new(&h.title).size(18.).strong());
                                ui.weak(if h.author.trim().is_empty() {
                                    "作者未提供"
                                } else {
                                    &h.author
                                });
                                if group.len() > 1 {
                                    ui.colored_label(accent(ui), format!("{} 个版本", group.len()));
                                }
                            });
                            ui.horizontal_wrapped(|ui| {
                                for hit in group {
                                    if let Some(s) = rules.get(&hit.source) {
                                        if ui
                                            .button(format!("{} · 看目录", trim_title(&s.name, 18)))
                                            .on_hover_text("查看目录，试读或加入书架")
                                            .clicked()
                                        {
                                            follow = Some(((*s).clone(), (*hit).clone()));
                                        }
                                    } else {
                                        ui.weak("来源已停用");
                                    }
                                }
                            });
                        });
                    });
                    ui.add_space(6.);
                }
            });
        if let Some(id) = open {
            self.open(ui.ctx(), cx, &id);
        }
        if let Some((s, h)) = follow {
            if cx.store.is_preview() {
                self.message = "预览中不访问在线书源".into();
                return;
            }
            self.discovery.stop();
            self.start(ui.ctx(), "读取目录", move |stop| {
                let serial = s.serial(&h.detail, &stop)?;
                let hash = digest(format!("serial:{}|{}", serial.base, serial.address).as_bytes());
                Ok(Event::Inspect(
                    s,
                    Book {
                        id: hash[..32].into(),
                        kind: "连载".into(),
                        title: h.title,
                        author: h.author,
                        web: Some(serial),
                        added: now_ms(),
                        ..Default::default()
                    },
                ))
            });
        }
    }
    pub(super) fn inspect_book(&mut self, src: Source, b: Book) {
        if !Desk::enabled(&src, &self.shelf) {
            self.message = "来源已变化，请重新查找".into();
            return;
        }
        self.tab = Tab::Search;
        self.discovery.detail = Some(b);
        self.discovery.chapter.clear();
        self.discovery.group.clear();
    }
    fn work_detail(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let d = &mut self.discovery;
        let Some(book) = d.detail.as_ref() else {
            return;
        };
        let Some(web) = book.web.as_ref() else {
            return;
        };
        let known = self.shelf.edition(web);
        let installed = known.is_some();
        let id = known.map_or_else(|| self.shelf.version_id(web), |b| b.id.clone());
        let mut exit = false;
        let mut add = false;
        let mut resume = false;
        let mut trial = None;
        let src = self
            .shelf
            .rules
            .iter()
            .find(|s| s.base == web.base && s.enabled);
        surface(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                if ui.button("返回结果").clicked() {
                    exit = true;
                }
                ui.heading(trim_title(&book.title, 44));
                ui.weak(&book.author);
                ui.colored_label(accent(ui), format!("{} 章", web.list.len()));
                if let Some(s) = src {
                    ui.label(&s.name);
                }
            });
            if let Some((last, _)) = web.list.last() {
                ui.label(format!("最新章  {last}"));
            }
            ui.horizontal_wrapped(|ui| {
                if installed {
                    resume = action(ui, "从书架续读").clicked();
                } else if src.is_some() {
                    if action(ui, "试读").clicked() {
                        trial = Some(0);
                    }
                    ui.add(
                        egui::TextEdit::singleline(&mut d.group)
                            .desired_width(168.)
                            .hint_text("加入分组，可留空")
                            .char_limit(100),
                    );
                    add = ui.button("加入书架").clicked();
                    resume = ui.button("加入书架并阅读").clicked();
                } else {
                    ui.weak("书源已停用");
                }
            });
        });
        if installed {
            ui.weak("书架已有此版本。请从书架查更，避免覆盖原目录和进度。");
        } else {
            let width = ui.available_width().min(530.);
            crate::desktop_ui::search_limited(ui, &mut d.chapter, "按章节名或序号查找", width, 100);
            ui.weak("点任意一章试读。未加入书架前，退出后不保留进度、正文或笔记。");
            let q = d.chapter.trim().to_lowercase();
            let lines: Vec<_> = web
                .list
                .iter()
                .enumerate()
                .filter(|(idx, (t, _))| {
                    q.is_empty()
                        || q.parse::<usize>().ok() == Some(idx + 1)
                        || t.to_lowercase().contains(&q)
                })
                .collect();
            crate::scroll::vertical()
                .id_salt(("trial-list", &id))
                .show_rows(ui, 34., lines.len(), |ui, range| {
                    for i in range {
                        let (n, (title, _)) = lines[i];
                        if ui
                            .add_enabled(
                                src.is_some(),
                                egui::Button::new(format!(
                                    "{}    {}",
                                    n + 1,
                                    trim_title(
                                        title,
                                        ((ui.available_width() - 76.) / 17.).clamp(7., 60.)
                                            as usize
                                    )
                                ))
                                .frame(false),
                            )
                            .on_hover_text(title)
                            .clicked()
                        {
                            trial = Some(n);
                        }
                    }
                });
        }
        if exit {
            self.discovery.detail = None;
            return;
        }
        if resume && installed {
            self.open(ui.ctx(), cx, &id);
            return;
        }
        if !installed && (trial.is_some() || add || resume) && src.is_some() {
            let mut added = book.clone();
            added.id = id.clone();
            added.group = d.group.trim().to_string();
            if let Some(idx) = trial {
                self.start_trial(added, idx);
            } else if self.include_online(added) {
                self.discovery.detail = None;
                if resume {
                    self.open(ui.ctx(), cx, &id);
                } else {
                    self.message = "已加入书架".into();
                }
            }
        }
    }
    pub(super) fn start_trial(&mut self, mut book: Book, idx: usize) {
        let Some(serial) = book.web.as_ref().filter(|s| idx < s.list.len()) else {
            return;
        };
        if self.shelf.book(&book.id).is_some() {
            return;
        }
        book.position.page = idx;
        self.reader = Some(Session::open(&book, serial.doc()));
        self.trial = Some(book);
    }
    pub(super) fn include_online(&mut self, book: Book) -> bool {
        if self.shelf.books.len() >= 4096
            || self.shelf.book(&book.id).is_some()
            || book
                .web
                .as_ref()
                .is_some_and(|web| self.shelf.edition(web).is_some())
        {
            self.message = "书架已满或已有此版本，请返回书架核对".into();
            return false;
        }
        self.shelf.books.push(book);
        self.changes.dirty = true;
        true
    }
    pub(super) fn keep_trial(&mut self, ctx: &egui::Context) {
        let Some(book) = self.trial.take() else {
            return;
        };
        let id = book.id.clone();
        if !self.include_online(book.clone()) {
            self.trial = Some(book);
            return;
        }
        self.shelf.last = id.clone();
        self.discovery.detail = None;
        self.tab = Tab::Shelf;
        self.message = "已加入书架，保留当前进度和笔记".into();
        let Some(r) = self.reader.as_ref() else {
            return;
        };
        let Some(web) = book.web.as_ref() else {
            return;
        };
        if self.job.is_some() || r.doc.chapters[r.page].lines.is_empty() {
            return;
        }
        let Some(dir) = self.cache.as_ref().map(|c| c.child("chapters")) else {
            return;
        };
        let file = digest(format!("{}\n{}", id, web.list[r.page].1).as_bytes());
        let text = r.doc.chapters[r.page].lines.join("\n");
        self.start(ctx, "保存试读章节", move |cancel| {
            dir.save(&file, text.as_bytes(), &cancel)?;
            Ok(Event::TrialSaved)
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn book() -> Book {
        Book {
            id: "a".repeat(32),
            title: "同一本书".into(),
            web: Some(Serial {
                base: "https://reader.example.invalid/".into(),
                address: "https://reader.example.invalid/title".into(),
                list: vec![
                    ("第一章".into(), "one".into()),
                    ("第二章".into(), "two".into()),
                ],
            }),
            ..Default::default()
        }
    }
    #[test]
    fn trial_stays_out_of_shelf_until_accepted_and_preserves_position() {
        let mut b = Books::default();
        let ctx = egui::Context::default();
        b.start_trial(book(), 1);
        assert_eq!(b.reader.as_ref().unwrap().page, 1);
        b.close_book();
        assert!(
            b.shelf.books.is_empty()
                && b.shelf.last.is_empty()
                && b.changes.position.is_empty()
                && b.trial.is_none()
        );
        b.start_trial(book(), 1);
        b.trial.as_mut().unwrap().position.ratio = 0.6;
        b.keep_trial(&ctx);
        assert_eq!(b.shelf.books.len(), 1);
        assert_eq!(b.shelf.books[0].position.ratio, 0.6);
        b.close_book();
        b.start_trial(book(), 0);
        assert!(b.reader.is_none());
        assert_eq!(b.shelf.books[0].position.page, 1);
    }
    #[test]
    fn only_identified_authors_are_grouped_and_unknown_scope_never_fans_out() {
        let hit = |author: &str| Hit {
            title: "同名".into(),
            author: author.into(),
            detail: "one".into(),
            source: "s".into(),
        };
        let all = [hit("甲"), hit("乙"), hit("甲"), hit(""), hit("")];
        let rows = editions(&all);
        assert_eq!(rows.len(), 4);
        assert_eq!(rows[0].len(), 2);
        let mut s = Shelf::default();
        for i in 0..5 {
            s.rules.push(Source {
                base: format!("https://s{i}.example.invalid/"),
                enabled: true,
                score: if i == 2 { 1 } else { 0 },
                group: if i < 3 { "一，二" } else { "一" }.into(),
                ..Default::default()
            });
        }
        assert_eq!(Scope::default().eligible(&s).len(), 1);
        assert_eq!(Scope::default().eligible(&s)[0].base, s.rules[2].base);
        let mut scope = Scope {
            mode: 3,
            chosen: BTreeSet::from(["二".to_owned()]),
        };
        assert_eq!(scope.eligible(&s).len(), 3);
        scope.chosen.clear();
        assert!(scope.eligible(&s).is_empty());
        scope.mode = 2;
        assert!(scope.eligible(&s).is_empty());
        let mut d = Desk::default();
        d.scope = Scope {
            mode: 2,
            chosen: BTreeSet::from(["not-linked".to_owned()]),
        };
        d.submit("a", s.rules.clone(), false);
        d.advance(&egui::Context::default(), &s, &mut vec![]);
        assert!(!d.busy());
        d.scope = Scope::default();
        d.submit("a", s.rules.clone(), false);
        for r in &mut s.rules {
            r.enabled = false;
        }
        d.advance(&egui::Context::default(), &s, &mut vec![]);
        assert!(!d.busy());
        assert_eq!(d.visited, 5);
    }
}
