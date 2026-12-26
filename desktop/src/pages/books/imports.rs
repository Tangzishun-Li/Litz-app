//! Import preview. Paths, shared lists and pending selections are ephemeral.
mod comic;
mod remote;
mod share;
use super::*;
use std::collections::BTreeMap;
use std::path::PathBuf;

pub(super) enum Review {
    Album(comic::Album),
    List(share::List),
    Directory(remote::Opened),
}
#[derive(PartialEq, Copy, Clone, Default)]
enum Pane {
    #[default]
    Comic,
    List,
    Export,
    Remote,
}

#[derive(Default)]
pub(super) struct Desk {
    pane: Pane,
    library: remote::Browser,
    album: Option<comic::Album>,
    list: Option<share::List>,
    selected: BTreeSet<String>,
    raw: String,
    query: String,
    limit: usize,
    previewing: bool,
}

enum Intent {
    Scan(PathBuf),
    Make(comic::Album),
    File(PathBuf),
    Preview(String),
    Find(String),
    Open(String),
    Save(PathBuf),
    Library(remote::Command),
    Close,
}

fn load(raw: &str, stop: &Cancel, preview: bool) -> Result<Event, String> {
    let text = raw.trim();
    let list = if text.starts_with("https://") {
        if preview {
            return Err("预览模式可粘贴 JSON 或打开本机书单".into());
        }
        let url = address(text, None)
            .filter(|url| url.query().is_none() && url.fragment().is_none())
            .ok_or("请使用不含身份信息和查询参数的公开 HTTPS 书单地址")?;
        let (_, bytes) = get(&url, share::CAP, stop)?;
        share::parse(&decode(&bytes)?)?
    } else {
        share::parse(text)?
    };
    stop.check()?;
    Ok(Event::Review(Review::List(list)))
}
impl Desk {
    pub(super) fn review(&mut self, review: Review) {
        self.limit = 0;
        self.query.clear();
        match review {
            Review::Directory(listing) => {
                self.pane = Pane::Remote;
                self.library.loaded(listing);
            }
            Review::Album(a) => {
                self.pane = Pane::Comic;
                self.album = Some(a);
            }
            Review::List(list) => {
                self.pane = Pane::List;
                self.list = Some(list);
                self.raw.clear();
            }
        }
    }
    fn show(
        &mut self,
        ui: &mut Ui,
        shelf: &Shelf,
        preview: bool,
        msg: &mut String,
    ) -> Option<Intent> {
        let mut action = None;
        let prev = self.pane;
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹ 书架").clicked() {
                action = Some(Intent::Close);
            }
            ui.selectable_value(&mut self.pane, Pane::Comic, "漫画文件夹成册");
            ui.selectable_value(&mut self.pane, Pane::List, "导入书单");
            ui.selectable_value(&mut self.pane, Pane::Export, "导出书单");
            ui.selectable_value(&mut self.pane, Pane::Remote, "远程书库");
        });
        if self.pane != prev {
            self.query.clear();
            self.limit = 0;
            self.previewing = false;
        }
        ui.add_space(4.);
        crate::scroll::vertical()
            .id_salt(("more-imports", self.pane as u8))
            .auto_shrink([false, false])
            .show(ui, |ui| match self.pane {
                Pane::Remote => {
                    if action.is_none() {
                        action = self.library.show(ui, preview).map(Intent::Library);
                    }
                }
                Pane::Comic => self.comic(ui, &mut action),
                Pane::List => self.checklist(ui, shelf, preview, &mut action),
                Pane::Export => self.export(ui, shelf, preview, msg, &mut action),
            });
        action
    }
    fn more(&mut self, ui: &mut Ui, total: usize) {
        if self.limit + 40 < total
            && ui
                .button(format!("继续显示 · 还有 {} 项", total - self.limit - 40))
                .clicked()
        {
            self.limit += 40;
        }
    }
    fn search(&mut self, ui: &mut Ui) -> String {
        let field = egui::TextEdit::singleline(&mut self.query)
            .hint_text("筛选书名或作者")
            .char_limit(160)
            .desired_width((ui.available_width() - 24.).clamp(120., 540.))
            .margin(egui::vec2(10., 9.));
        if runtime::confidential(ui, field).changed() {
            self.limit = 0;
        }
        self.query.trim().to_lowercase()
    }
    fn comic(&mut self, ui: &mut Ui, intent: &mut Option<Intent>) {
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.heading("把一组图片读成一本书");
            ui.label(
                "可包含子目录。按文件夹与页码自然排序，支持 JPG、PNG、GIF 和 WebP。原图留在原处。",
            );
            ui.add_space(6.);
            if action(ui, "选择漫画文件夹").clicked() {
                if let Some(dir) = rfd::FileDialog::new().pick_folder() {
                    *intent = Some(Intent::Scan(dir));
                }
            }
        });
        let Some(a) = self.album.as_mut() else {
            return;
        };
        ui.horizontal_wrapped(|ui| {
            ui.strong("书名");
            let field = egui::TextEdit::singleline(&mut a.title)
                .hint_text("输入书名")
                .char_limit(180)
                .margin(egui::vec2(10., 8.))
                .desired_width((ui.available_width() - 24.).clamp(120., 400.));
            runtime::confidential(ui, field);
            ui.weak(format!(
                "{} 页   {:.1} MiB   已跳过 {} 项",
                a.pages.len(),
                a.size as f32 / 1048576.,
                a.skipped
            ));
            let clean = !a.title.trim().is_empty()
                && !a.title.contains(['/', '\\'])
                && !a.title.chars().any(char::is_control);
            if ui
                .add_enabled(clean, egui::Button::new("确认成册并加入书架"))
                .clicked()
            {
                *intent = Some(Intent::Make(a.clone()));
            }
        });
        ui.weak("请核对名称和页序。封面使用第一页，书目信息按现有书架设置同步。");
        let total = a.pages.len();
        surface(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            for (i, p) in a.pages.iter().take(self.limit + 40).enumerate() {
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(accent(ui), format!("{:03}", i + 1));
                    ui.label(trim_title(&p.name, 90)).on_hover_text(&p.name);
                });
            }
        });
        self.more(ui, total);
    }

    fn checklist(
        &mut self,
        ui: &mut Ui,
        shelf: &Shelf,
        preview: bool,
        intent: &mut Option<Intent>,
    ) {
        if self.list.is_none() {
            surface(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.heading("从手机或「阅读」导入书单");
                ui.weak(
                    "打开 JSON 或直接粘贴书单。只比对书名和作者，原书、分组、笔记与进度保持不变。",
                );
                let field = egui::TextEdit::multiline(&mut self.raw)
                    .desired_rows(5)
                    .char_limit(share::CAP)
                    .margin(egui::vec2(12., 10.))
                    .desired_width((ui.available_width() - 24.).max(110.))
                    .hint_text(if preview {
                        "粘贴书单 JSON"
                    } else {
                        "粘贴书单 JSON 或公开 HTTPS 书单地址"
                    });
                runtime::confidential(ui, field);
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .add_enabled(
                            !self.raw.trim().is_empty(),
                            egui::Button::new(if self.raw.trim().starts_with("https://") {
                                "获取并预览书单"
                            } else {
                                "预览书单"
                            }),
                        )
                        .clicked()
                    {
                        *intent = Some(Intent::Preview(self.raw.clone()));
                    }
                    if ui.button("打开 JSON 文件").clicked() {
                        if let Some(path) = rfd::FileDialog::new()
                            .add_filter("书单", &["json"])
                            .pick_file()
                        {
                            *intent = Some(Intent::File(path));
                        }
                    }
                });
            });
            return;
        }
        let q = self.search(ui);
        let mut existing = BTreeMap::new();
        for b in shelf.books.iter().filter(|b| share::shareable(b)) {
            existing
                .entry(share::key(&b.title, &b.author))
                .or_insert(&b.id);
        }
        let list = self.list.as_ref().unwrap();
        let rows: Vec<_> = list
            .rows
            .iter()
            .filter(|r| matches(&r.name, &r.author, &q))
            .map(|r| (r, existing.get(&share::key(&r.name, &r.author))))
            .collect();
        let found = rows.iter().filter(|(_, id)| id.is_some()).count();
        let total = rows.len();
        let mut clear = false;
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!(
                "{total} 本    书架已有 {found} 本    待找版本 {} 本",
                total - found
            ));
            ui.weak(format!(
                "原书单重复 {} 项，无效 {} 项",
                list.duplicate, list.invalid
            ));
            clear = ui.button("换一份书单").clicked();
        });
        ui.weak("找版本会带书名到找书页，选择范围并点击搜索后才会查询书源。");
        for (card, id) in rows.into_iter().take(self.limit + 40) {
            surface(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    ui.strong(trim_title(&card.name, 45));
                    ui.weak(trim_title(&card.author, 24));
                    if let Some(id) = id {
                        ui.colored_label(accent(ui), "书架已有");
                        if ui.button("打开书籍").clicked() {
                            *intent = Some(Intent::Open((*id).clone()));
                        }
                    } else if action(ui, "找版本").clicked() {
                        *intent = Some(Intent::Find(card.name.clone()));
                    }
                });
                if !card.intro.is_empty() {
                    ui.label(trim_title(&card.intro, 180))
                        .on_hover_text(trim_title(&card.intro, 800));
                }
            });
        }
        if clear {
            self.list = None;
            self.query.clear();
        }
        self.more(ui, total);
    }

    fn export(
        &mut self,
        ui: &mut Ui,
        shelf: &Shelf,
        preview: bool,
        msg: &mut String,
        intent: &mut Option<Intent>,
    ) {
        ui.label("导出与手机版兼容的 JSON 书单。只写入书名、作者和空简介。归档、仅本机及待补原书的书目不会出现在列表里。");
        if self.previewing {
            let list = match share::selection(shelf, &self.selected) {
                Err(e) => {
                    self.previewing = false;
                    *msg = e;
                    return;
                }
                Ok(v) => v,
            };
            ui.horizontal_wrapped(|ui| {
                ui.strong(format!("将写入 {} 本书的明文书单", list.len()));
                if ui.button("返回选择").clicked() {
                    self.previewing = false;
                }
                if ui
                    .add_enabled(!preview, egui::Button::new("保存书单"))
                    .clicked()
                {
                    if let Some(path) = rfd::FileDialog::new()
                        .add_filter("书单", &["json"])
                        .set_file_name("books.json")
                        .save_file()
                    {
                        *intent = Some(Intent::Save(path));
                    }
                }
            });
            if preview {
                ui.weak("预览模式不能保存文件。");
            }
            for card in list.iter().take(self.limit + 40) {
                ui.horizontal_wrapped(|ui| {
                    ui.strong(&card.name);
                    ui.weak(&card.author);
                });
            }
            self.more(ui, list.len());
            return;
        }
        let q = self.search(ui);
        let items: Vec<_> = shelf
            .books
            .iter()
            .filter(|b| share::shareable(b) && matches(&b.title, &b.author, &q))
            .collect();
        ui.horizontal_wrapped(|ui| {
            if ui.button("全选当前结果").clicked() {
                self.selected.extend(items.iter().map(|b| b.id.clone()));
            }
            if ui.button("清空选择").clicked() {
                self.selected.clear();
            }
            ui.weak(format!("已选 {} 本", self.selected.len()));
            if ui
                .add_enabled(!self.selected.is_empty(), egui::Button::new("预览所选书单"))
                .clicked()
            {
                self.previewing = true;
                self.limit = 0;
            }
        });
        if items.is_empty() {
            ui.weak("没有匹配的书目。");
        }
        for b in items.iter().take(self.limit + 40) {
            let mut checked = self.selected.contains(&b.id);
            if ui
                .checkbox(
                    &mut checked,
                    format!(
                        "{}   {}",
                        trim_title(&b.title, 45),
                        trim_title(&b.author, 26)
                    ),
                )
                .changed()
            {
                if checked {
                    self.selected.insert(b.id.clone());
                } else {
                    self.selected.remove(&b.id);
                }
            }
        }
        self.more(ui, items.len());
    }
}
fn matches(name: &str, author: &str, q: &str) -> bool {
    q.is_empty() || name.to_lowercase().contains(q) || author.to_lowercase().contains(q)
}

impl Books {
    pub(super) fn imports_ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        let ctx = ui.ctx().clone();
        let preview = cx.store.is_preview();
        if self.imports.pane == Pane::Remote && !preview {
            self.imports.library.restore(cx.store);
        }
        let intent = ui
            .add_enabled_ui(self.job.is_none(), |ui| {
                self.imports
                    .show(ui, &self.shelf, preview, &mut self.message)
            })
            .inner;
        let Some(intent) = intent else {
            return;
        };
        self.message.clear();
        match intent {
            Intent::Library(cmd) => self.library_cmd(&ctx, cx, cmd),
            Intent::Scan(dir) => self.start(&ctx, "读取图片目录", move |stop| {
                Ok(Event::Review(Review::Album(comic::scan(dir, &stop)?)))
            }),
            Intent::Make(a) => {
                let Some(cache) = self.cache.clone() else {
                    self.message = "本机书房暂不可写".into();
                    return;
                };
                self.start(&ctx, "检查图片并成册", move |stop| {
                    let bytes = a.archive(&stop)?;
                    let book = prepare(
                        &cache,
                        &format!("{}.cbz", a.title.trim()),
                        &bytes,
                        None,
                        &stop,
                    )?;
                    Ok(Event::Imports(vec![book], 0))
                });
            }
            Intent::File(path) => self.start(&ctx, "比对书单", move |stop| {
                if !path
                    .symlink_metadata()
                    .is_ok_and(|m| m.is_file() && shelf_ui::regular(&m))
                {
                    return Err("请选择本地书单文件".into());
                }
                let bytes = read_binary(&path, share::CAP)?;
                stop.check()?;
                let list = share::parse(&decode(&bytes)?)?;
                stop.check()?;
                Ok(Event::Review(Review::List(list)))
            }),
            Intent::Preview(raw) => {
                self.start(&ctx, "预览书单", move |stop| load(&raw, &stop, preview))
            }
            Intent::Find(title) => {
                self.search_term = title;
                self.results.clear();
                self.discovery = Default::default();
                self.tab = Tab::Search;
            }
            Intent::Open(id) => self.open(&ctx, cx, &id),
            Intent::Save(path) if !preview => {
                self.message = match share::selection(&self.shelf, &self.imports.selected)
                    .and_then(|cards| share::write(&path, &cards))
                {
                    Ok(()) => "书单已保存".into(),
                    Err(e) => e,
                };
            }
            Intent::Save(_) => {}
            Intent::Close => {
                self.imports = Default::default();
                self.tab = Tab::Shelf;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn plain_json_stays_local_and_the_preview_never_fetches_links() {
        assert!(matches!(
            load(r#"[{"name":"书"}]"#, &Cancel::default(), true),
            Ok(Event::Review(Review::List(_)))
        ));
        assert!(load(
            "https://example.invalid/books.json",
            &Cancel::default(),
            true
        )
        .is_err());
        assert!(load(
            "https://example.invalid/books.json?x=1",
            &Cancel::default(),
            false
        )
        .is_err());
    }
}
