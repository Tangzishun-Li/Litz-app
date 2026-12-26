//! Standalone receipt collection. An import only replaces the album of explicitly reviewed rows.
mod archive;
mod storage;

use super::{
    local::Receipt,
    ui::{button, card, input, muted, primary, title},
    *,
};
use archive::{Incoming, Package};
use base64::{engine::general_purpose::STANDARD, Engine};
use egui::{TextureHandle, Ui};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    sync::mpsc,
};

fn digest(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}
fn snapshot(book: &LocalBook) -> Result<String> {
    Ok(digest(&serde_json::to_vec(book).map_err(|_| STORAGE)?))
}
fn label(r: &Row) -> String {
    format!(
        "{}  ·  {}  {}  ·  {}  {}",
        Zone::Local.show(r.at).format("%Y-%m-%d %H:%M:%S"),
        r.kind.label(),
        r.amount_label(),
        r.category_label(),
        r.account_label()
    )
}
fn size(pic: &Receipt) -> usize {
    pic.content.len() / 4 * 3
        - pic
            .content
            .bytes()
            .rev()
            .take_while(|&b| b == b'=')
            .take(2)
            .count()
}
fn volume(n: usize) -> String {
    if n < 1024 {
        format!("{n} B")
    } else if n < 1 << 20 {
        format!("{:.2} KiB", n as f64 / 1024.)
    } else {
        format!("{:.2} MiB", n as f64 / 1_048_576.)
    }
}

#[derive(Default)]
struct Gallery {
    current: Option<(usize, usize)>,
    texture: Option<TextureHandle>,
}
impl Gallery {
    fn show(&mut self, ui: &mut Ui, id: usize, pictures: &[&Receipt]) {
        if pictures.is_empty() {
            return;
        }
        let mut n = self
            .current
            .filter(|(key, _)| *key == id)
            .map_or(0, |(_, i)| i)
            .min(pictures.len() - 1);
        ui.horizontal_wrapped(|ui| {
            muted(ui, format!("共 {} 张", pictures.len()));
            for i in 0..pictures.len() {
                ui.selectable_value(&mut n, i, (i + 1).to_string());
            }
            muted(
                ui,
                format!(
                    "{}  ·  {}",
                    pictures[n].format.to_uppercase(),
                    volume(size(pictures[n]))
                ),
            );
        });
        if self.current != Some((id, n)) {
            self.current = Some((id, n));
            self.texture = pictures[n].image(ui.ctx()).ok();
        }
        if let Some(tex) = &self.texture {
            let original = tex.size_vec2();
            let scale = (ui.available_width().max(1.) / original.x)
                .min(252. / original.y)
                .min(1.);
            ui.image((tex.id(), original * scale));
        } else {
            muted(ui, "图片预览不可用，原数据保留。");
        }
    }
}

#[derive(Default)]
struct Search {
    query: String,
    previous: Option<String>,
    rows: Vec<usize>,
    page: usize,
}
impl Search {
    fn list(&mut self, ui: &mut Ui, book: &LocalBook, only_with_images: bool) -> Option<usize> {
        input(
            ui,
            if only_with_images {
                "查询有附件的流水"
            } else {
                "查找目标流水"
            },
            &mut self.query,
            "日期、金额、分类、账户或备注",
            100,
        );
        if self.previous.as_ref() != Some(&self.query) {
            let q = self.query.trim().to_lowercase();
            self.rows = book
                .rows
                .iter()
                .enumerate()
                .filter(|(_, r)| !only_with_images || book.receipts.contains_key(&r.id))
                .filter(|(_, r)| {
                    q.is_empty() || r.matches(&q) || label(r).to_lowercase().contains(&q)
                })
                .map(|(i, _)| i)
                .collect();
            self.page = 0;
            self.previous = Some(self.query.clone());
        }
        let pages = self.rows.len().div_ceil(6).max(1);
        ui.horizontal_wrapped(|ui| {
            muted(
                ui,
                format!(
                    "共 {} 笔  ·  第 {} / {pages} 页",
                    self.rows.len(),
                    self.page + 1
                ),
            );
            if self.page > 0 && button(ui, "上页") {
                self.page -= 1;
            }
            if self.page + 1 < pages && button(ui, "下页") {
                self.page += 1;
            }
        });
        let mut picked = None;
        for &i in self.rows.iter().skip(self.page * 6).take(6) {
            let Some(row) = book.rows.get(i) else {
                continue;
            };
            ui.push_id(i, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .link(if only_with_images {
                            "预览"
                        } else {
                            "选这笔"
                        })
                        .clicked()
                    {
                        picked = Some(i);
                    }
                    ui.label(label(row));
                    if let Some(pic) = book.receipts.get(&row.id) {
                        muted(ui, format!("已有 {} 张", pic.count()));
                    }
                    if !only_with_images && !row.note.is_empty() {
                        ui.add(egui::Label::new(&row.note).truncate())
                            .on_hover_text(&row.note);
                    }
                });
            });
        }
        picked
    }
}

#[derive(Default)]
struct Match {
    row: Option<usize>,
    manual: bool,
    enabled: bool,
    same: bool,
    old: usize,
}
impl Match {
    fn bind(group: &Incoming, row: usize, book: &LocalBook, manual: bool) -> Self {
        let old = book.receipts.get(&book.rows[row].id);
        let same = old.is_some_and(|album| {
            album
                .images()
                .map(|p| &p.content)
                .eq(group.images.iter().map(|p| &p.content))
        });
        Self {
            row: Some(row),
            manual,
            enabled: group.invalid == 0 && !same,
            same,
            old: old.map_or(0, Receipt::count),
        }
    }
    fn status(&self, group: &Incoming, overwrite: bool) -> &'static str {
        if group.invalid != 0 {
            "附件不完整，整组跳过"
        } else if self.row.is_none() {
            "未关联"
        } else if self.same {
            "图片相同，自动跳过"
        } else if !self.enabled {
            "已取消勾选"
        } else if self.old == 0 {
            "新增"
        } else if overwrite {
            "覆盖整组"
        } else {
            "已有附件，跳过"
        }
    }
    fn apply(&self, overwrite: bool) -> bool {
        self.row.is_some() && self.enabled && !self.same && (self.old == 0 || overwrite)
    }
}

struct Review {
    package: Package,
    targets: Vec<Match>,
    selected: usize,
    confirming: bool,
    overwrite: bool,
    mapping: bool,
    search: Search,
    incoming: Gallery,
    previous: Gallery,
    source: String,
}

#[derive(Default)]
struct Tally {
    added: usize,
    replaced: usize,
    unresolved: usize,
    skipped: usize,
    conflict: usize,
    duplicate: bool,
    invalid: usize,
    pictures: usize,
}
impl Tally {
    fn ready(&self) -> bool {
        self.added + self.replaced > 0 && !self.duplicate
    }
}

impl Review {
    fn new(book: &LocalBook, package: Package) -> Result<Self> {
        let mut index = BTreeMap::<String, Vec<usize>>::new();
        if package.native {
            for (i, row) in book.rows.iter().enumerate() {
                for key in exchange::source_keys(&row.id) {
                    index.entry(key).or_default().push(i);
                }
            }
        }
        let targets = package
            .groups
            .iter()
            .map(|group| {
                // A native row must satisfy both its identity and a second digest of its transaction fields.
                // Integer transaction ids in standalone BeeCount exports are only grouping hints.
                let mut candidates = BTreeSet::new();
                for key in [&group.direct, &group.source] {
                    if let Some(rows) = index.get(key) {
                        candidates.extend(rows.iter().copied());
                    }
                }
                if let Some(&i) = candidates.first().filter(|_| candidates.len() == 1) {
                    if archive::proof(&book.rows[i]) == group.proof {
                        return Match::bind(group, i, book, false);
                    }
                }
                Match::default()
            })
            .collect();
        Ok(Self {
            package,
            targets,
            selected: 0,
            confirming: false,
            overwrite: false,
            mapping: false,
            search: Search::default(),
            incoming: Gallery::default(),
            previous: Gallery::default(),
            source: snapshot(book)?,
        })
    }

    fn tally(&self) -> Tally {
        let mut data = Tally::default();
        let mut used = BTreeSet::new();
        for (group, target) in self.package.groups.iter().zip(&self.targets) {
            if group.invalid > 0 {
                data.invalid += 1;
            } else if target.row.is_none() {
                data.unresolved += 1;
            } else if target.apply(self.overwrite) {
                if !used.insert(target.row) {
                    data.duplicate = true;
                }
                if target.old == 0 {
                    data.added += 1;
                } else {
                    data.replaced += 1;
                }
                data.pictures += group.images.len();
            } else if target.enabled && target.old != 0 {
                data.conflict += 1;
            } else {
                data.skipped += 1;
            }
        }
        data
    }

    fn commit(&self, book: &LocalBook) -> Result<LocalBook> {
        require(
            !book.private
                && self.confirming
                && self.tally().ready()
                && self.source == snapshot(book)?,
            "预览已变化，请重新选择附件包并核对目标流水。",
        )?;
        let mut next = book.clone();
        for (group, target) in self.package.groups.iter().zip(&self.targets) {
            if !target.apply(self.overwrite) {
                continue;
            }
            require(
                group.invalid == 0 && (1..=9).contains(&group.images.len()),
                CHANGED,
            )?;
            let row = book.rows.get(target.row.ok_or(CHANGED)?).ok_or(CHANGED)?;
            require(
                self.overwrite || !book.receipts.contains_key(&row.id),
                CHANGED,
            )?;
            let mut album = group.images[0].clone();
            album.extra = group.images[1..].to_vec();
            next.receipts.insert(row.id.clone(), album);
        }
        next.validate()?;
        Ok(next)
    }

    fn show(&mut self, ui: &mut Ui, book: &LocalBook) -> Request {
        ui.horizontal_wrapped(|ui| {
            title(
                ui,
                if self.package.native {
                    "Litz 附件预览"
                } else {
                    "原版附件预览"
                },
            );
            muted(
                ui,
                format!(
                    "{} 组  ·  另跳过头像与图标 {} 个、清单外图片 {} 张",
                    self.targets.len(),
                    self.package.ignored,
                    self.package.unreferenced
                ),
            );
        });
        muted(
            ui,
            if self.package.native {
                "只自动关联来源标识与流水内容同时一致且唯一的记录。其余可逐笔手动指定。"
            } else {
                "原版流水号只在原数据库内有效，不会按数字编号、文件名或顺序猜测。请逐组看图并手动选择流水。"
            },
        );
        ui.horizontal_wrapped(|ui| {
            ui.label("已有附件");
            for (flag, text) in [(false, "跳过"), (true, "整组覆盖")] {
                if ui
                    .selectable_value(&mut self.overwrite, flag, text)
                    .changed()
                {
                    self.confirming = false;
                }
            }
        });
        let mut pick = self.selected;
        ui.horizontal_wrapped(|ui| {
            if pick > 0 && button(ui, "上一笔") {
                pick -= 1;
            }
            muted(ui, format!("{} / {} 组", pick + 1, self.targets.len()));
            if pick + 1 < self.targets.len() && button(ui, "下一笔") {
                pick += 1;
            }
            for (text, mode) in [("下一组未关联", 0), ("下一处冲突", 1)] {
                if ui.link(text).clicked() {
                    if let Some(i) = (1..=self.targets.len())
                        .map(|d| (self.selected + d) % self.targets.len())
                        .find(|&i| {
                            let t = &self.targets[i];
                            if mode == 0 {
                                t.row.is_none() && self.package.groups[i].invalid == 0
                            } else {
                                t.old > 0 && !t.same
                            }
                        })
                    {
                        pick = i;
                    }
                }
            }
        });
        ui.collapsing("全部分组与对应流水", |ui| {
            egui::ScrollArea::vertical()
                .max_height(245.)
                .show(ui, |ui| {
                    for (index, (target, group)) in
                        self.targets.iter().zip(&self.package.groups).enumerate()
                    {
                        let caption = target
                            .row
                            .and_then(|i| book.rows.get(i))
                            .map(label)
                            .unwrap_or_else(|| "请逐组指定目标流水".into());
                        let line = format!(
                            "{}  ·  {} 张  ·  {}  ·  {caption}",
                            index + 1,
                            group.names.len(),
                            target.status(group, self.overwrite)
                        );
                        if ui.selectable_label(index == pick, line).clicked() {
                            pick = index;
                        }
                    }
                });
        });
        if pick != self.selected {
            self.selected = pick;
            self.mapping = false;
            self.search = Search::default();
            self.previous = Gallery::default();
        }
        let group = &self.package.groups[pick];
        let link = &mut self.targets[pick];
        if let Some(n) = group.number.filter(|_| !self.package.native) {
            muted(ui, format!("原版流水组 {n}"));
        }
        if group.invalid > 0 {
            ui.colored_label(ui.visuals().warn_fg_color,format!("本组 {} 张丢失、损坏、超出 4 MiB 或超过每笔 9 张上限。为保全现有小票，本组不写入。",group.invalid));
        }
        ui.collapsing("包内图片文件名", |ui| {
            for name in &group.names {
                ui.label(name);
            }
        });
        self.incoming
            .show(ui, pick, &group.images.iter().collect::<Vec<_>>());
        if let Some(index) = link.row {
            let row = &book.rows[index];
            ui.horizontal_wrapped(|ui| {
                muted(
                    ui,
                    if link.manual {
                        "手动指定"
                    } else {
                        "已匹配"
                    },
                );
                ui.strong(label(row));
                if !row.note.is_empty() {
                    ui.label(&row.note);
                }
            });
            if let Some(album) = book.receipts.get(&row.id) {
                ui.collapsing(format!("查看本机原有 {} 张", album.count()), |ui| {
                    self.previous
                        .show(ui, index, &album.images().collect::<Vec<_>>());
                });
            }
        }
        ui.horizontal_wrapped(|ui| {
            ui.strong(link.status(group, self.overwrite));
            if group.invalid == 0 {
                if link.row.is_some()
                    && !link.same
                    && ui.checkbox(&mut link.enabled, "选择此组").changed()
                {
                    self.confirming = false;
                }
                if button(
                    ui,
                    if self.mapping {
                        "收起查找"
                    } else {
                        "指定流水"
                    },
                ) {
                    self.mapping = !self.mapping;
                }
            }
        });
        if self.mapping {
            if let Some(index) = self.search.list(ui, book, false) {
                *link = Match::bind(group, index, book, true);
                self.mapping = false;
                self.confirming = false;
            }
        }
        ui.separator();
        let counts = self.tally();
        ui.label(format!("新增 {} 笔  ·  覆盖 {} 笔  ·  写入 {} 张  ·  冲突跳过 {}  ·  未关联 {}  ·  不完整 {}  ·  其他跳过 {}",
            counts.added,counts.replaced,counts.pictures,counts.conflict,counts.unresolved,counts.invalid,counts.skipped));
        if counts.duplicate {
            ui.colored_label(
                ui.visuals().warn_fg_color,
                "多组图片指向同一笔流水，请改选或取消勾选其中一组。",
            );
        }
        if counts.ready() {
            ui.checkbox(
                &mut self.confirming,
                if counts.replaced == 0 {
                    "已核对每组目标流水"
                } else {
                    "已核对目标流水，确认原有整组图片将被替换，无法撤销"
                },
            );
        }
        ui.horizontal_wrapped(|ui| {
            if ui
                .add_enabled(
                    counts.ready() && self.confirming,
                    egui::Button::new("确认导入已选附件"),
                )
                .clicked()
            {
                Request::Commit
            } else if button(ui, "取消本次导入") {
                Request::Close
            } else {
                Request::None
            }
        })
        .inner
    }
}

#[derive(Default)]
pub(super) struct Panel {
    preview: Option<Review>,
    storage: Option<storage::Usage>,
    browser: bool,
    gallery: Gallery,
    showing: Option<usize>,
    search: Search,
    export: bool,
    consent: bool,
    loading: Option<mpsc::Receiver<Result<Package>>>,
    notice: Option<&'static str>,
}
enum Request {
    None,
    Open,
    Save,
    Commit,
    Close,
    Detail(String),
    Storage,
    Locate(String, String, usize),
    ExportConsent,
}

impl Panel {
    fn draw(&mut self, ui: &mut Ui, book: &LocalBook, shelf: &local::Library) -> Request {
        if let Some(storage) = &mut self.storage {
            if let Some(text) = self.notice {
                ui.label(text);
            }
            return storage.show(ui, book, shelf);
        }
        let pics = book.receipts.values().flat_map(|p| p.images());
        let count = book.receipts.values().map(Receipt::count).sum::<usize>();
        let bytes = pics.map(size).sum::<usize>();
        ui.horizontal_wrapped(|ui| {
            title(ui, "附件管理");
            muted(
                ui,
                format!(
                    "{} 笔流水  ·  {} 张小票  ·  原图 {}",
                    book.receipts.len(),
                    count,
                    volume(bytes)
                ),
            );
        });
        if let Some(text) = self.notice {
            ui.label(text);
        }
        if self.loading.is_some() {
            muted(ui, "正在校验清单与图片，尚未修改账本…");
            ui.ctx()
                .request_repaint_after(std::time::Duration::from_millis(90));
            return if button(ui, "取消读取") {
                Request::Close
            } else {
                Request::None
            };
        }
        if let Some(preview) = self.preview.as_mut() {
            return preview.show(ui, book);
        }
        if self.export {
            ui.colored_label(ui.visuals().warn_fg_color,"ZIP 为明文。内含原始图片、可能存在的拍摄位置等元数据和用于关联流水的摘要。请只保存到可信位置。");
            ui.checkbox(&mut self.consent, "已了解风险，确认导出当前账本的全部小票");
            return ui
                .horizontal_wrapped(|ui| {
                    if ui
                        .add_enabled(self.consent, egui::Button::new("选择位置并保存附件 ZIP"))
                        .clicked()
                    {
                        Request::Save
                    } else if button(ui, "取消导出") {
                        Request::Close
                    } else {
                        Request::None
                    }
                })
                .inner;
        }
        muted(ui,"Litz 附件 ZIP 可在电脑和手机间互导，也可读取原版专用 .tar.gz。归档上限 32 MiB，不导入头像或自定义图标。");
        let request = ui
            .horizontal_wrapped(|ui| {
                if button(ui, "存储用量") {
                    return Request::Storage;
                }
                if count != 0
                    && button(
                        ui,
                        if self.browser {
                            "收起附件"
                        } else {
                            "按流水浏览"
                        },
                    )
                {
                    self.browser = !self.browser;
                }
                if button(ui, "打开附件包") {
                    return Request::Open;
                }
                if count != 0 && button(ui, "导出附件 ZIP") {
                    self.export = true;
                    self.consent = false;
                }
                Request::None
            })
            .inner;
        if self.browser {
            if let Some(index) = self.search.list(ui, book, true) {
                self.showing = Some(index);
            }
            if let Some(i) = self.showing {
                if let Some(row) = book.rows.get(i) {
                    if let Some(album) = book.receipts.get(&row.id) {
                        ui.strong(label(row));
                        self.gallery
                            .show(ui, i, &album.images().collect::<Vec<_>>());
                        if primary(ui, "打开这笔流水") {
                            return Request::Detail(row.id.clone());
                        }
                    }
                }
            }
        }
        request
    }
}

impl Ledger {
    pub(super) fn attachments_ui(&mut self, ui: &mut Ui, store: &mut Store) {
        if self.sheet != Sheet::Exchange
            || self.locked
            || self.synthetic
            || self.local.private
            || !store.enabled("ledger")
            || !self.current().is_ok_and(|v| v.context.is_none())
        {
            self.attachments = Panel::default();
            return;
        }
        if let Err(e) = self.attachment_actions(ui, store) {
            self.attachments.notice = Some(e);
        }
    }

    fn attachment_actions(&mut self, ui: &mut Ui, store: &mut Store) -> Result<()> {
        if let Some(rx) = self.attachments.loading.as_ref() {
            match rx.try_recv() {
                Ok(result) => {
                    self.attachments.loading = None;
                    self.attachments.preview = Some(Review::new(&self.local, result?)?);
                }
                Err(mpsc::TryRecvError::Disconnected) => {
                    self.attachments.loading = None;
                    return Err("读取未完成，原账本已保留。");
                }
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
        let mut request = Request::None;
        card(ui, |ui| {
            request = self.attachments.draw(ui, &self.local, &self.library)
        });
        match request {
            Request::None => {}
            Request::Close => self.attachments = Panel::default(),
            Request::Storage => {
                let stats = storage::Usage::read(&self.local, &self.library)?;
                self.attachments = Panel {
                    storage: Some(stats),
                    ..Default::default()
                };
            }
            Request::ExportConsent => {
                self.attachments = Panel {
                    export: true,
                    ..Default::default()
                };
            }
            Request::Locate(book, id, index) => {
                let target = std::iter::once(&self.local)
                    .chain(&self.library.others)
                    .find(|item| item.id == book && !item.private)
                    .ok_or(CHANGED)?;
                require(
                    target.rows.iter().any(|r| r.id == id)
                        && target.receipts.get(&id).is_some_and(|p| index < p.count()),
                    CHANGED,
                )?;
                if self.local.id != book {
                    self.command(ui.ctx(), store, Command::SelectBook(book.clone()))?;
                }
                require(self.local.id == book && !self.local.private, CHANGED)?;
                self.command(ui.ctx(), store, Command::Row(id))?;
                self.exchange = Default::default();
                self.attachments = Panel::default();
                if let Err(e) = self.command(ui.ctx(), store, Command::SelectPicture(index)) {
                    self.error = Some(e);
                }
            }
            Request::Open => {
                let Some(path) = rfd::FileDialog::new()
                    .add_filter("Litz ZIP 或 BeeCount tar.gz", &["zip", "gz", "tgz"])
                    .pick_file()
                else {
                    return Ok(());
                };
                let (tx, rx) = mpsc::sync_channel(1);
                std::thread::Builder::new()
                    .name("bee-attachments".into())
                    .spawn(move || {
                        let _ = tx.send(archive::open(&path));
                    })
                    .map_err(|_| "无法打开附件包，请重试。")?;
                self.attachments = Panel {
                    loading: Some(rx),
                    ..Default::default()
                };
            }
            Request::Save => {
                require(self.attachments.export && self.attachments.consent, DENIED)?;
                self.attachments.consent = false;
                let Some(path) = rfd::FileDialog::new()
                    .add_filter("Litz 附件", &["zip"])
                    .set_file_name(format!(
                        "Litz-attachments-{}.zip",
                        chrono::Local::now().format("%Y%m%d-%H%M%S")
                    ))
                    .save_file()
                else {
                    return Ok(());
                };
                archive::export(&self.local, &path)?;
                self.attachments = Panel {
                    notice: Some("已保存明文附件 ZIP，请妥善保管。"),
                    ..Default::default()
                };
            }
            Request::Commit => {
                let book = self
                    .attachments
                    .preview
                    .as_ref()
                    .ok_or(CHANGED)?
                    .commit(&self.local)?;
                let query = self.current()?.query.clone();
                self.save_local(store, book, query)?;
                self.status = Some("已保存选中的小票。流水金额、账户和日期没有修改。");
            }
            Request::Detail(id) => {
                self.command(ui.ctx(), store, Command::Row(id))?;
                self.exchange = Default::default();
                self.attachments = Panel::default();
            }
        }
        Ok(())
    }
}
