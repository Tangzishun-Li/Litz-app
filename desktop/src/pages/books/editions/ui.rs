use super::*;
use std::collections::BTreeMap;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Choice {
    Whole,
    Part,
    Copy,
    Previous,
    Restore,
}

impl Choice {
    fn label(self) -> &'static str {
        match self {
            Self::Whole => "整本换源",
            Self::Part => "只换这一章",
            Self::Copy => "另存新版",
            Self::Previous => "撤销整本换源",
            Self::Restore => "还原本章",
        }
    }
    fn info(self) -> &'static str {
        match self{
            Self::Whole=>"保留本书、分组和笔记，改用新目录追更。只保留上一次整本换源的撤销记录。未保存的编辑会关闭。",
            Self::Part=>"本章使用试读版本。其他章节与追更来源保持不变，可以还原。未保存的编辑会关闭。",
            Self::Copy=>"新版将单独加入当前书组，原书的进度和笔记保持不变。",
            Self::Previous=>"恢复上次换源前的目录和进度，保留之后添加或修改的笔记。未保存的编辑会关闭。",
            Self::Restore=>"改回原目录的本章，优先读取原缓存。未保存的编辑会关闭。",
        }
    }
}
enum Loaded {
    Directory(Source, Hit, Serial),
    Preview(Source, usize, Vec<String>),
}
struct Candidate {
    hit: Hit,
    rule: Source,
    web: Serial,
    index: Option<usize>,
    filter: String,
    align: bool,
    preview: Option<Vec<String>>,
}
impl Candidate {
    fn new(rule: Source, hit: Hit, web: Serial, old: &Serial, current: usize) -> Self {
        let index = Index::new(&web).locate(old, current);
        Self {
            hit,
            rule,
            web,
            index,
            filter: String::new(),
            align: true,
            preview: None,
        }
    }
}

pub(in crate::pages::books) struct Desk {
    id: String,
    page: usize,
    position: Position,
    original: Serial,
    search: discovery::Desk,
    hits: Vec<Hit>,
    rules: BTreeMap<String, Source>,
    started: bool,
    task: Option<Job<Loaded>>,
    candidate: Option<Candidate>,
    confirm: Option<Choice>,
    issue: String,
    page_number: usize,
    cancel: bool,
}

fn valid_rule(s: &Shelf, rule: &Source) -> bool {
    s.rules.iter().any(|v| {
        v.enabled && v.base == rule.base && {
            let mut current = rule.clone();
            current.score = v.score;
            &current == v
        }
    })
}

impl Desk {
    fn new(book: &Book, page: usize) -> Option<Self> {
        let web = book.web.as_ref()?;
        if page >= web.list.len() {
            return None;
        }
        Some(Self {
            id: book.id.clone(),
            page,
            position: book.position.clone(),
            original: web.clone(),
            search: Default::default(),
            hits: vec![],
            rules: Default::default(),
            started: false,
            task: None,
            candidate: None,
            confirm: None,
            issue: String::new(),
            page_number: 0,
            cancel: false,
        })
    }
    fn current(&self, book: &Book) -> bool {
        book.id == self.id
            && book.position == self.position
            && book.web.as_ref() == Some(&self.original)
    }
    fn search(&mut self, book: &Book, shelf: &Shelf, all: bool) {
        self.issue.clear();
        self.task = None;
        self.confirm = None;
        self.candidate = None;
        self.hits.clear();
        self.page_number = 0;
        self.search.scope = if all {
            discovery::Scope::all()
        } else {
            shelf.search_scope.clone()
        };
        let rules: Vec<Source> = self
            .search
            .scope
            .eligible(shelf)
            .into_iter()
            .cloned()
            .collect();
        self.rules = rules.iter().map(|s| (s.base.clone(), s.clone())).collect();
        self.search.submit(&book.title, rules, false);
        self.started = true;
    }
    fn poll(&mut self, ctx: &egui::Context, shelf: &Shelf, book: &Book) {
        if self.search.busy() {
            self.search.advance(ctx, shelf, &mut self.hits);
            self.hits.retain(|h| matches_book(book, h));
        }
        if let Some(job) = &self.task {
            let Some(result) = job.poll() else {
                ctx.request_repaint_after(Duration::from_millis(120));
                return;
            };
            self.task = None;
            match result {
                Err(e) => self.issue = e,
                Ok(Loaded::Directory(rule, hit, web))
                    if valid_rule(shelf, &rule)
                        && matches_book(book, &hit)
                        && hit.source == web.base
                        && hit.detail == web.address
                        && !web.list.is_empty() =>
                {
                    self.candidate =
                        Some(Candidate::new(rule, hit, web, &self.original, self.page));
                }
                Ok(Loaded::Preview(rule, idx, lines))
                    if valid_rule(shelf, &rule) && !lines.is_empty() =>
                {
                    if let Some(c) = self
                        .candidate
                        .as_mut()
                        .filter(|v| v.index == Some(idx) && v.rule == rule)
                    {
                        c.preview = Some(lines);
                    } else {
                        self.issue = "所选章节已变化，请重新试读".into();
                    }
                }
                _ => self.issue = "来源已变化或章节为空，请重新查找".into(),
            }
        }
    }

    fn list(
        &mut self,
        ui: &mut Ui,
        shelf: &Shelf,
        book: &Book,
        offline: bool,
        vote: &mut Option<(String, i8)>,
    ) {
        let defaults = shelf.search_scope.eligible(shelf).len();
        let all = discovery::Scope::all().eligible(shelf).len();
        ui.horizontal_wrapped(|ui| {
            if self.search.busy() || self.task.is_some() {
                ui.spinner();
                if ui.button("停止").clicked() {
                    self.task = None;
                    self.search.stop();
                }
            } else {
                if ui
                    .add_enabled_ui(!offline && defaults > 0, |ui| {
                        action(ui, &format!("找版本 · 默认范围 {defaults} 个"))
                    })
                    .inner
                    .clicked()
                {
                    self.search(book, shelf, false);
                }
                if ui
                    .add_enabled(
                        !offline && all > 0,
                        egui::Button::new(format!("搜全部已启用的 {all} 个书源")),
                    )
                    .clicked()
                {
                    self.search(book, shelf, true);
                }
            }
        });
        if !self.started {
            ui.weak("按书名搜索，排除已知作者不同的版本。也可以先在「找书」里固定搜索范围。");
            return;
        }
        if self.hits.is_empty() && !self.search.busy() {
            ui.weak("未找到匹配版本。可以核对书名、作者、书源开关和搜索范围，再试一次。");
            return;
        }
        let pages = self.hits.len().div_ceil(18).max(1);
        self.page_number = self.page_number.min(pages - 1);
        ui.horizontal_wrapped(|ui| {
            ui.weak(format!(
                "{} 个候选   第 {} / {pages} 页",
                self.hits.len(),
                self.page_number + 1
            ));
            if self.page_number > 0 && ui.button("上一页").clicked() {
                self.page_number -= 1;
            }
            if self.page_number + 1 < pages && ui.button("下一页").clicked() {
                self.page_number += 1;
            }
        });
        for hit in self.hits.iter().skip(self.page_number * 18).take(18) {
            let Some(rule) = self.rules.get(&hit.source) else {
                continue;
            };
            ui.push_id((&hit.source, &hit.detail), |ui| {
                surface(ui).show(ui, |ui| {
                    ui.set_width(ui.available_width());
                    ui.horizontal_wrapped(|ui| {
                        ui.strong(trim_title(&rule.name, 30));
                        ui.label(trim_title(&hit.title, 34));
                        if hit.author.trim().is_empty() || book.author.trim().is_empty() {
                            ui.colored_label(accent(ui), "需核对作者");
                        }
                        ui.weak(trim_title(&hit.author, 20));
                        if ui
                            .add_enabled(
                                !offline && self.task.is_none() && valid_rule(shelf, rule),
                                egui::Button::new("核对目录"),
                            )
                            .clicked()
                        {
                            let (src, h) = (rule.clone(), hit.clone());
                            self.search.stop();
                            self.issue.clear();
                            self.task = Some(Job::launch(ui.ctx(), move |cancel| {
                                let web = src.serial(&h.detail, &cancel)?;
                                Ok(Loaded::Directory(src, h, web))
                            }));
                        }
                        if !self.search.busy() && self.task.is_none() {
                            score(ui, shelf, &hit.source, vote);
                        }
                    });
                });
            });
        }
    }

    fn compare(
        &mut self,
        ui: &mut Ui,
        shelf: &Shelf,
        book: &Book,
        offline: bool,
        vote: &mut Option<(String, i8)>,
    ) {
        let Some(c) = self.candidate.as_mut() else {
            return;
        };
        if ui.button("‹ 返回候选").clicked() {
            self.candidate = None;
            self.task = None;
            self.issue.clear();
            self.confirm = None;
            return;
        }
        if !valid_rule(shelf, &c.rule) {
            ui.weak("该来源已停用或规则有变化，请重新搜索。");
            return;
        }
        ui.horizontal_wrapped(|ui| {
            ui.heading(trim_title(&c.rule.name, 26));
            ui.label(trim_title(&c.hit.author, 25));
            ui.weak(format!("共 {} 章", c.web.list.len()));
            score(ui, shelf, &c.rule.base, vote);
        });
        if c.hit.author.trim().is_empty() || book.author.trim().is_empty() {
            ui.colored_label(accent(ui), "缺少作者信息，请先核对正文是否为同一本书。");
        }
        ui.horizontal_wrapped(|ui| {
            ui.add(
                egui::TextEdit::singleline(&mut c.filter)
                    .hint_text("搜章名或序号")
                    .char_limit(100)
                    .margin(egui::vec2(10., 8.))
                    .desired_width((ui.available_width() - 28.).clamp(114., 260.)),
            );
            if ui.button("定位已选").clicked() {
                c.filter.clear();
                c.align = true;
            }
        });
        let q = normalized(&c.filter);
        let rows = c
            .web
            .list
            .iter()
            .enumerate()
            .filter(|(i, (title, _))| {
                q.is_empty()
                    || q.parse::<usize>().ok() == Some(i + 1)
                    || normalized(title).contains(&q)
            })
            .collect::<Vec<_>>();
        if rows.is_empty() {
            ui.weak("没有匹配章节，已保留之前的选择。");
        }
        let mut area = crate::scroll::vertical()
            .id_salt(("editions.toc", &c.web.address))
            .max_height(176.);
        if c.align && c.filter.is_empty() {
            c.align = false;
            area = area.vertical_scroll_offset(
                (34. + ui.spacing().item_spacing.y) * c.index.unwrap_or(0).saturating_sub(2) as f32,
            );
        }
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            area.show_rows(ui, 34., rows.len(), |ui, range| {
                for i in range {
                    let (idx, (title, _)) = rows[i];
                    let len = ((ui.available_width() - 92.) / 17.).clamp(5., 72.) as usize;
                    if ui
                        .add_sized(
                            [ui.available_width(), 34.],
                            egui::SelectableLabel::new(
                                c.index == Some(idx),
                                format!("{}   {}", idx + 1, trim_title(title, len)),
                            ),
                        )
                        .on_hover_text(title)
                        .clicked()
                        && c.index != Some(idx)
                    {
                        c.index = Some(idx);
                        c.preview = None;
                        self.task = None;
                        self.confirm = None;
                        self.issue.clear();
                    }
                }
            });
        });
        let Some(n) = c.index else {
            ui.weak("原章名缺失或有重名，请先手动选中目标章节。");
            return;
        };
        ui.horizontal_wrapped(|ui| {
            ui.colored_label(accent(ui), format!("新目录第 {} 项", n + 1));
            ui.strong(trim_title(&c.web.list[n].0, 52));
            if self.task.is_some() {
                ui.spinner();
                if ui.button("停止").clicked() {
                    self.task = None;
                }
            } else if ui
                .add_enabled_ui(!offline, |ui| action(ui, "试读这一章"))
                .inner
                .clicked()
            {
                let (rule, url) = (c.rule.clone(), c.web.list[n].1.clone());
                self.issue.clear();
                self.confirm = None;
                c.preview = None;
                self.task = Some(Job::launch(ui.ctx(), move |cancel| {
                    let text = rule.chapter(&url, &cancel)?;
                    let lines = text
                        .lines()
                        .flat_map(content::split_lines)
                        .collect::<Vec<_>>();
                    if lines.is_empty() || lines.iter().all(|line| line.trim().is_empty()) {
                        return Err("正文为空，请换一个版本".into());
                    }
                    Ok(Loaded::Preview(rule, n, lines))
                }));
            }
        });
        let Some(lines) = &c.preview else {
            return;
        };
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            crate::scroll::vertical()
                .max_height(190.)
                .id_salt(("edition.trial", &c.web.address, n))
                .show(ui, |ui| {
                    for text in lines.iter().take(150) {
                        ui.label(RichText::new(text).size(17.));
                    }
                    if lines.len() > 150 {
                        ui.weak("这里只显示前 150 段");
                    }
                });
        });
        let present = shelf.edition(&c.web).is_some();
        ui.horizontal_wrapped(|ui| {
            if action(ui, "只换这一章").clicked() {
                self.confirm = Some(Choice::Part);
            }
            if !present {
                if ui.button("整本换源").clicked() {
                    self.confirm = Some(Choice::Whole);
                }
                if ui.button("另存新版").clicked() {
                    self.confirm = Some(Choice::Copy);
                }
            } else {
                ui.weak("此版本已在架，可直接续读或只替换当前章。");
            }
        });
    }

    fn show(
        &mut self,
        ui: &mut Ui,
        s: &Shelf,
        b: &Book,
        offline: bool,
        vote: &mut Option<(String, i8)>,
    ) -> Option<Choice> {
        let mut choice = None;
        let (name, url) = self.original.list[self.page].clone();
        let part = b.editions.parts.get(&url);
        let base = b.chapter_target(self.page).map_or("", |row| row.0);
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹ 返回原书").clicked() {
                self.cancel = true;
            }
            ui.heading("换源");
            ui.strong(trim_title(&b.title, 32));
            ui.weak(trim_title(&b.author, 22));
        });
        if !self.current(b) {
            ui.label("阅读进度或目录有更新，请返回原书重新核对。");
            return None;
        }
        let area = crate::scroll::vertical()
            .id_salt((
                "editions.page",
                &self.id,
                self.candidate.is_some(),
                self.confirm.is_some(),
            ))
            .auto_shrink([false, false]);
        area.show(ui, |ui| {
            ui.spacing_mut().item_spacing.y = 8.;
            surface(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(accent(ui), format!("原目录第 {} 项", self.page + 1));
                    ui.strong(trim_title(&name, 52));
                    if let Some(v) = part {
                        ui.weak(format!("本章使用 {}", trim_title(&v.title, 25)));
                    }
                    if let Some(rule) = s.rules.iter().find(|rule| rule.base == base) {
                        ui.label(trim_title(&rule.name, 24));
                        if !self.search.busy() {
                            score(ui, s, base, vote);
                        }
                    }
                });
                if self.candidate.is_none() {
                    ui.horizontal_wrapped(|ui| {
                        if part.is_some() && ui.button("还原本章").clicked() {
                            self.confirm = Some(Choice::Restore);
                        }
                        if b.editions.previous.is_some() && ui.button("撤销整本换源").clicked()
                        {
                            self.confirm = Some(Choice::Previous);
                        }
                    });
                }
            });
            if self.confirm.is_none() {
                if self.candidate.is_some() {
                    self.compare(ui, s, b, offline, vote);
                } else {
                    self.list(ui, s, b, offline, vote);
                }
            }
            if let Some(pick) = self.confirm {
                ui.heading(pick.label());
                if matches!(pick, Choice::Part | Choice::Copy | Choice::Whole) {
                    if let Some(c) = &self.candidate {
                        if let Some(idx) = c.index {
                            ui.strong(format!(
                                "{}  ·  目录第 {} 项   {}",
                                trim_title(&c.rule.name, 26),
                                idx + 1,
                                trim_title(&c.web.list[idx].0, 56)
                            ));
                        }
                        if pick == Choice::Whole {
                            let map = Index::new(&c.web);
                            let count = b
                                .marks
                                .iter()
                                .filter(|m| {
                                    m.position.page != self.page
                                        && map.locate(&self.original, m.position.page).is_none()
                                })
                                .count();
                            let notes = b.marks.len();
                            ui.label(format!("保留 {notes} 条书签与笔记。"));
                            if count > 0 {
                                ui.label(format!(
                                    "其中 {count} 条未匹配到唯一章节，将按章节比例估算。"
                                ));
                            }
                        }
                    }
                }
                ui.label(pick.info());
                ui.horizontal_wrapped(|ui| {
                    if action(ui, &format!("确认{}", pick.label())).clicked() {
                        choice = Some(pick);
                    }
                    if ui.button("取消").clicked() {
                        self.confirm = None;
                    }
                });
            }
            if !self.issue.is_empty() {
                ui.colored_label(ui.visuals().error_fg_color, &self.issue);
            }
        });
        choice
    }
}

fn score(ui: &mut Ui, shelf: &Shelf, base: &str, vote: &mut Option<(String, i8)>) {
    if let Some(src) = shelf.rules.iter().find(|src| src.base == base) {
        for (rating, label) in [(1, "赞"), (-1, "踩")] {
            if ui
                .selectable_label(src.score == rating, label)
                .on_hover_text("只影响此设备下次匹配顺序，再点一次撤销")
                .clicked()
            {
                *vote = Some((
                    base.to_owned(),
                    if src.score == rating { 0 } else { rating },
                ));
            }
        }
    }
}

impl Books {
    pub(in crate::pages::books) fn editions_ui(&mut self, ui: &mut Ui, offline: bool) -> bool {
        let Some(session) = self.reader.as_mut() else {
            self.switching = None;
            return false;
        };
        if std::mem::take(&mut session.want_editions) {
            if self.trial.is_some() {
                self.message = "正在试读，请返回候选目录选择其他版本".into();
                return false;
            }
            if let Some(book) = self.shelf.book(&session.id) {
                self.switching = Desk::new(book, session.page);
                session.speech.stop();
                if self.loading_page.is_some() {
                    self.stop();
                }
            }
        }
        let Some(mut d) = self.switching.take() else {
            return false;
        };
        let Some(book) = self.shelf.book(&d.id) else {
            return false;
        };
        if !offline {
            d.poll(ui.ctx(), &self.shelf, book);
        } else {
            d.task = None;
            d.search.stop();
        }
        let mut vote = None;
        let choice = d.show(ui, &self.shelf, book, offline, &mut vote);
        if d.cancel {
            return true;
        }
        if let Some((base, rating)) = vote {
            if let Some(s) = self.shelf.rules.iter_mut().find(|s| s.base == base) {
                s.score = rating;
                self.changes.dirty = true;
            }
        }
        if let Some(choice) = choice {
            match self.change_edition(ui.ctx(), &d, choice) {
                Ok(()) => {
                    ui.ctx().request_repaint();
                    return true;
                }
                Err(e) => {
                    d.issue = e;
                    d.confirm = None;
                }
            }
        }
        self.switching = Some(d);
        true
    }

    fn change_edition(
        &mut self,
        ctx: &egui::Context,
        d: &Desk,
        pick: Choice,
    ) -> Result<(), String> {
        let book = self
            .shelf
            .book(&d.id)
            .filter(|b| d.current(b))
            .ok_or("原书或进度有变化，请重新核对")?;
        let session = self
            .reader
            .as_ref()
            .filter(|r| r.id == book.id && r.page == d.page)
            .ok_or("原阅读位置有变化，请重新核对")?;
        if self.job.is_some() || (pick != Choice::Copy && self.caching_edition(&d.id)) {
            return Err("本书还有未完成的任务，请先处理或取消缓存任务再换源".into());
        }
        let mut incoming = None;
        let mut target = d.id.clone();
        let mut paragraph = None;
        if matches!(pick, Choice::Restore | Choice::Previous) {
            if pick == Choice::Previous
                && book
                    .editions
                    .previous
                    .as_ref()
                    .is_some_and(|p| self.shelf.edition(&p.web).is_some())
            {
                return Err("原版已有独立的书架条目，请直接从书架阅读原版".into());
            }
            let b = self.shelf.book_mut(&d.id).ok_or("书目已变动")?;
            if pick == Choice::Restore {
                replace_chapter(b, d.page, None)?;
            } else {
                undo(b)?;
            }
        } else {
            let c = d
                .candidate
                .as_ref()
                .filter(|c| {
                    valid_rule(&self.shelf, &c.rule)
                        && matches_book(book, &c.hit)
                        && c.web.base == c.hit.source
                        && c.web.address == c.hit.detail
                })
                .ok_or("候选版本有变化，请重新查找")?;
            let n = c
                .index
                .filter(|n| *n < c.web.list.len())
                .ok_or("请核对目标章节")?;
            let lines = c
                .preview
                .as_ref()
                .filter(|v| !v.is_empty())
                .ok_or("请先试读所选章节")?;
            if pick != Choice::Part && self.shelf.edition(&c.web).is_some() {
                return Err("此版本已在书架".into());
            }
            paragraph = same_paragraph(lines, session.current_paragraph());
            if pick == Choice::Copy {
                target = self.shelf.version_id(&c.web);
                let mut copy = Book {
                    id: target.clone(),
                    title: c.hit.title.clone(),
                    author: c.hit.author.clone(),
                    group: book.group.clone(),
                    hidden: book.hidden,
                    kind: book.kind.clone(),
                    added: now_ms(),
                    web: Some(c.web.clone()),
                    position: moved(&book.position, n, c.web.list.len()),
                    ..Default::default()
                };
                copy.position.at = now_ms();
                if !self.include_online(copy) {
                    return Err("书架已满或已有该版本".into());
                }
            } else {
                let b = self.shelf.book_mut(&d.id).ok_or("书目已变动")?;
                match pick {
                    Choice::Part => replace_chapter(b, d.page, Some((&c.web, n)))?,
                    Choice::Whole => switch_full(b, d.page, &c.web, n)?,
                    _ => unreachable!(),
                }
            }
            incoming = Some(lines.clone());
        }
        let updated = self.shelf.book(&target).ok_or("书目已变动")?;
        let web = updated.web.as_ref().ok_or("当前书目没有目录")?;
        let mut r = Session::open(updated, web.doc());
        let mut persist = None;
        if let Some(lines) = incoming {
            if let Some((_, url)) = updated.chapter_target(r.page) {
                let key = digest(format!("{}\n{}", target, url).as_bytes());
                persist = Some((key, lines.join("\n")));
            }
            r.doc.chapters[r.page].lines = lines;
            if let Some(line) = paragraph {
                r.locate_paragraph(line);
            }
        }
        self.reader = Some(r);
        self.shelf.last = target;
        self.changes.dirty = true;
        self.message = format!("已{}，请核对阅读位置", pick.label());
        if let (Some((key, text)), Some(dir)) =
            (persist, self.cache.as_ref().map(|c| c.child("chapters")))
        {
            self.start(ctx, "保存已选章节", move |cancel| {
                dir.save(&key, text.as_bytes(), &cancel)
                    .map_err(|_| "版本已更新，未能写入离线副本。可重新缓存该章。".to_owned())?;
                Ok(Event::EditionSaved)
            });
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::super::super::state::Bookmark;
    use super::*;
    pub(super) fn fixture() -> (Books, Desk) {
        let mut shelf = serial::fixture(17);
        let rule = Source {
            base: "https://ridge.example.invalid/".into(),
            name: "远山图书馆".into(),
            enabled: true,
            ..Default::default()
        };
        shelf.rules.push(rule.clone());
        let book = &mut shelf.books[0];
        book.author = "春禾".into();
        let web = book.web.as_mut().unwrap();
        web.list[5].0 = "第六章  松林小站".into();
        book.position = Position {
            page: 5,
            ratio: 0.31,
            percent: 31,
            at: 101,
            ..Default::default()
        };
        book.marks.push(Bookmark {
            note: "给自己留的笔记".into(),
            position: Position {
                page: 2,
                at: 111,
                ..Default::default()
            },
            ..Default::default()
        });
        let mut list = web
            .list
            .iter()
            .enumerate()
            .map(|(i, (name, _))| (name.clone(), format!("{}book/{i}", rule.base)))
            .collect::<Vec<_>>();
        list.insert(0, ("写在前面".into(), format!("{}book/intro", rule.base)));
        let target = Serial {
            base: rule.base.clone(),
            address: format!("{}book", rule.base),
            list,
        };
        let hit = Hit {
            title: book.title.clone(),
            author: book.author.clone(),
            detail: target.address.clone(),
            source: rule.base.clone(),
        };
        let doc = web.doc();
        let mut r = Session::open(book, doc);
        r.doc.chapters[5].lines = vec!["我们在山脚下找到了那块旧站牌。".into()];
        let mut desk = Desk::new(book, 5).unwrap();
        let mut candidate = Candidate::new(rule, hit, target, &desk.original, 5);
        candidate.preview = Some(vec![
            "小路弯进树林里，松针落满了两侧的石阶。".into(),
            "我们在山脚下找到了那块旧站牌。".into(),
            "候车室的玻璃上有几道水痕，门边还挂着一块木板，写着开往河谷的最后一班车。".into(),
        ]);
        desk.candidate = Some(candidate);
        (
            Books {
                shelf,
                reader: Some(r),
                ..Default::default()
            },
            desk,
        )
    }

    #[test]
    fn one_chapter_uses_its_own_source_then_restores_original() {
        let ctx = egui::Context::default();
        let (mut app, d) = fixture();
        let src = d.original.base.clone();
        let newer = d.candidate.as_ref().unwrap().rule.base.clone();
        app.change_edition(&ctx, &d, Choice::Part).unwrap();
        let b = &app.shelf.books[0];
        assert_eq!(b.chapter_target(5).unwrap().0, newer);
        assert_eq!(
            b.chapter_source(5, &app.shelf.rules).unwrap().name,
            "远山图书馆"
        );
        assert_eq!(b.chapter_target(6).unwrap().0, src);
        assert!(b.web.as_ref() == Some(&d.original));
        let again = Desk::new(b, 5).unwrap();
        app.change_edition(&ctx, &again, Choice::Restore).unwrap();
        assert_eq!(app.shelf.books[0].chapter_target(5).unwrap().0, src);
        assert_eq!(app.reader.as_ref().unwrap().page, 5);
    }

    #[test]
    fn new_preface_moves_notes_and_undo_preserves_subsequent_edits() {
        let ctx = egui::Context::default();
        let (mut app, d) = fixture();
        assert_eq!(d.candidate.as_ref().unwrap().index, Some(6));
        app.change_edition(&ctx, &d, Choice::Whole).unwrap();
        let b = &mut app.shelf.books[0];
        assert_eq!(b.position.page, 6);
        assert_eq!(b.marks[0].position.page, 3);
        assert_eq!(b.group, "游记");
        assert_eq!(b.id, d.id);
        b.marks[0].note = "修改过的笔记".into();
        b.marks.push(Bookmark {
            note: "新版笔记".into(),
            position: Position {
                page: 4,
                at: 304,
                ..Default::default()
            },
            ..Default::default()
        });
        let raw = serde_json::to_vec(&app.shelf).unwrap();
        app.shelf = serde_json::from_slice(&raw).unwrap();
        let after = &app.shelf.books[0];
        assert_eq!(
            app.shelf.edition(after.web.as_ref().unwrap()).unwrap().id,
            d.id
        );
        let again = Desk::new(after, 6).unwrap();
        app.change_edition(&ctx, &again, Choice::Previous).unwrap();
        let b = &app.shelf.books[0];
        assert!(b.web.as_ref() == Some(&d.original));
        assert_eq!(b.position.page, 5);
        assert_eq!(b.marks[0].note, "修改过的笔记");
        assert_eq!(b.marks[0].position.page, 2);
        assert_eq!(b.marks[1].note, "新版笔记");
        assert_eq!(b.marks[1].position.page, 3);
        assert!(b.editions.previous.is_none());
    }

    #[test]
    fn ambiguous_chapter_changed_book_and_revoked_rule_cannot_silently_switch() {
        let ctx = egui::Context::default();
        let (mut app, mut d) = fixture();
        let c = d.candidate.as_mut().unwrap();
        c.web.list.push(c.web.list[6].clone());
        assert_eq!(Index::new(&c.web).locate(&d.original, 5), None);
        c.index = None;
        assert!(app.change_edition(&ctx, &d, Choice::Whole).is_err());
        d.candidate.as_mut().unwrap().index = Some(6);
        app.shelf.rules[1].enabled = false;
        assert!(app.change_edition(&ctx, &d, Choice::Part).is_err());
        app.shelf.rules[1].enabled = true;
        app.shelf.books[0].position.page = 8;
        assert!(app.change_edition(&ctx, &d, Choice::Whole).is_err());
        assert!(app.shelf.books[0].web.as_ref() == Some(&d.original));
        assert_eq!(app.shelf.books[0].marks.len(), 1);
        assert!(same_paragraph(&["相同".into(), "相同".into()], Some("相同")).is_none());
        assert_eq!(
            same_paragraph(&["开头".into(), "当前位置".into()], Some("当前位置")),
            Some(1)
        );
    }

    #[test]
    fn separate_copy_keeps_original_and_comparison_fits_narrow_windows() {
        let ctx = egui::Context::default();
        let (mut app, mut desk) = fixture();
        for width in [372., 1130.] {
            let _ = ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        egui::vec2(width, 950.),
                    )),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        assert!(desk
                            .show(ui, &app.shelf, &app.shelf.books[0], false, &mut None)
                            .is_none());
                        assert!(
                            ui.min_rect().right() <= width + 2.,
                            "overflow {width} {:?}",
                            ui.min_rect()
                        );
                    });
                },
            );
        }
        app.change_edition(&ctx, &desk, Choice::Copy).unwrap();
        assert_eq!(app.shelf.books.len(), 2);
        assert!(app.shelf.books[0].web.as_ref() == Some(&desk.original));
        assert_eq!(app.shelf.books[1].position.page, 6);
        assert!(app.shelf.books[1].marks.is_empty());
        assert!(app.change_edition(&ctx, &desk, Choice::Copy).is_err());
    }
}
