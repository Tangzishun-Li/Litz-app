//! Read-only accounting of the in-memory library. No filesystem scan or decrypted scratch file.
use super::super::local::Library;
use super::*;
use serde::Serialize;
use std::io::{self, Write};

// Matches vault.rs: 64 pages of 512 KiB each. UTF-8 page boundaries can leave a few bytes unused.
const CAPACITY: usize = 32 * 1024 * 1024;
const PER_PAGE: usize = 6;

#[derive(Default)]
struct Counter(usize);
impl Write for Counter {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 += bytes.len();
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn json_size(data: &impl Serialize) -> Result<usize> {
    let mut sink = Counter::default();
    serde_json::to_writer(&mut sink, data).map_err(|_| STORAGE)?;
    Ok(sink.0)
}

fn get<'a>(book: &'a LocalBook, shelf: &'a Library, n: usize) -> Option<&'a LocalBook> {
    let item = if n == 0 {
        book
    } else {
        shelf.others.get(n - 1)?
    };
    (!item.private).then_some(item)
}

struct BookUsage {
    index: usize,
    bytes: usize,
    encoded: usize,
    count: usize,
    raw: usize,
}

struct Picture {
    book: usize,
    row: usize,
    index: usize,
    bytes: usize,
}

pub(super) struct Usage {
    total: usize,
    hidden: bool,
    books: Vec<BookUsage>,
    images: Vec<Picture>,
    scope: Option<usize>,
    threshold: usize,
    matches: Vec<usize>,
    page: usize,
}

impl Usage {
    pub(super) fn read(active: &LocalBook, shelf: &Library) -> Result<Self> {
        require(!active.private, DENIED)?;
        // One-byte version numbers for both schemas. Count the envelope in UTF-8 once,
        // substituting each already-measured book for a JSON null placeholder.
        #[derive(Serialize)]
        struct Shell<'a> {
            schema: u8,
            active: (),
            library: Other<'a>,
        }
        #[derive(Serialize)]
        struct Other<'a> {
            others: Vec<()>,
            pinned: &'a str,
        }
        let shell = Shell {
            schema: 3,
            active: (),
            library: Other {
                others: vec![(); shelf.others.len()],
                pinned: &shelf.pinned,
            },
        };
        let mut total = json_size(&shell)?.saturating_sub((shelf.others.len() + 1) * 4);
        let mut books = Vec::new();
        let mut images = Vec::new();
        let mut hidden = false;
        for (index, book) in std::iter::once(active).chain(&shelf.others).enumerate() {
            let bytes = json_size(book)?;
            total += bytes;
            if book.private {
                // An obscured book contributes to the shared limit only.
                hidden = true;
                continue;
            }
            let mut usage = BookUsage {
                index,
                bytes,
                encoded: 0,
                count: 0,
                raw: 0,
            };
            for (row, entry) in book.rows.iter().enumerate() {
                let Some(album) = book.receipts.get(&entry.id) else {
                    continue;
                };
                for (slot, pic) in album.images().enumerate() {
                    let bytes = size(pic);
                    usage.raw += bytes;
                    usage.encoded += pic.content.len();
                    usage.count += 1;
                    images.push(Picture {
                        book: index,
                        row,
                        index: slot,
                        bytes,
                    });
                }
            }
            books.push(usage);
        }
        images.sort_by_key(|item| std::cmp::Reverse(item.bytes));
        books.sort_by_key(|book| std::cmp::Reverse(book.bytes));
        let matches = (0..images.len()).collect();
        Ok(Self {
            total,
            hidden,
            books,
            images,
            scope: None,
            threshold: 0,
            matches,
            page: 0,
        })
    }

    pub(super) fn show(&mut self, ui: &mut Ui, active: &LocalBook, shelf: &Library) -> Request {
        if active.private {
            return Request::Close;
        }
        let mut action = Request::None;
        ui.horizontal_wrapped(|ui| {
            title(ui, "本机存储用量");
            if button(ui, "重新统计") {
                action = Request::Storage;
            }
            if button(ui, "收起") {
                action = Request::Close;
            }
        });
        let fraction = self.total as f32 / CAPACITY as f32;
        let remaining = CAPACITY.saturating_sub(self.total);
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("全库约 {} / 32 MiB", volume(self.total)));
            muted(
                ui,
                format!(
                    "已用 {:.1}%  ·  预计剩余 {}",
                    fraction * 100.,
                    volume(remaining)
                ),
            );
        });
        let color = if fraction >= 0.9 {
            ui.visuals().warn_fg_color
        } else {
            ui.visuals().hyperlink_color
        };
        ui.add(
            egui::ProgressBar::new(fraction.clamp(0., 1.))
                .fill(color)
                .desired_height(9.),
        );
        muted(ui,"按当前所有账本的 UTF-8 资料估算，包含流水、计划、字典及图片编码。分页会占用少量余量，磁盘加密和索引开销另计。");
        if self.hidden {
            muted(
                ui,
                "全库用量包含隐藏账本。下方仅展示可见账本，查看其他明细需先到该账本显示金额。",
            );
        }
        if fraction >= 0.9 {
            ui.colored_label(
                ui.visuals().warn_fg_color,
                "可用空间低于一成。建议先做加密备份，再逐笔核对较大的小票。",
            );
        }
        let old = (self.scope, self.threshold);
        let encoded = self.books.iter().map(|b| b.encoded).sum();
        let raw = self.books.iter().map(|b| b.raw).sum();
        ui.separator();
        ui.horizontal_wrapped(|ui| {
            title(ui, "各账本占用");
            muted(
                ui,
                format!(
                    "可见小票 {} 张  ·  原图 {}  ·  编码后 {}",
                    self.images.len(),
                    volume(raw),
                    volume(encoded)
                ),
            );
        });
        egui::ScrollArea::vertical()
            .id_salt("ledger-storage-books")
            .max_height(228.)
            .show(ui, |ui| {
                for record in &self.books {
                    let Some(book) = get(active, shelf, record.index) else {
                        continue;
                    };
                    ui.horizontal_wrapped(|ui| {
                        let name = if record.index == 0 {
                            format!("{} · 当前", book.name)
                        } else {
                            book.name.clone()
                        };
                        ui.selectable_value(&mut self.scope, Some(record.index), name);
                        ui.strong(format!("约 {}", volume(record.bytes)));
                        muted(
                            ui,
                            format!(
                                "{} 笔流水  ·  {} 笔有小票  ·  {} 张  ·  原图 {}  ·  编码后 {}",
                                book.rows.len(),
                                book.receipts.len(),
                                record.count,
                                volume(record.raw),
                                volume(record.encoded)
                            ),
                        );
                    });
                }
            });
        muted(ui,"点击账本筛选下方图片。每笔最多 9 张，每张原图不超过 4 MiB。编码后大小已包含在账本用量中。");
        ui.separator();
        ui.horizontal_wrapped(|ui| {
            title(ui, "较大的小票");
            ui.selectable_value(&mut self.scope, None, "全部可见账本");
            if let Some(book) = self.scope.and_then(|n| get(active, shelf, n)) {
                ui.strong(&book.name);
            }
            for (threshold, label) in [
                (0, "所有大小"),
                (256 * 1024, "至少 256 KiB"),
                (1024 * 1024, "至少 1 MiB"),
            ] {
                ui.selectable_value(&mut self.threshold, threshold, label);
            }
        });
        if old != (self.scope, self.threshold) {
            self.page = 0;
            self.matches = self
                .images
                .iter()
                .enumerate()
                .filter(|(_, image)| {
                    image.bytes >= self.threshold && self.scope.is_none_or(|n| image.book == n)
                })
                .map(|(i, _)| i)
                .collect();
        }
        if self.matches.is_empty() {
            muted(ui, "没有符合条件的小票。");
        } else {
            let pages = self.matches.len().div_ceil(PER_PAGE);
            ui.horizontal_wrapped(|ui| {
                muted(
                    ui,
                    format!(
                        "按单张原图由大到小  ·  共 {} 张  ·  第 {} / {pages} 页",
                        self.matches.len(),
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
            for &index in self
                .matches
                .iter()
                .skip(self.page * PER_PAGE)
                .take(PER_PAGE)
            {
                let pic = &self.images[index];
                let Some(book) = get(active, shelf, pic.book) else {
                    continue;
                };
                let Some(row) = book.rows.get(pic.row) else {
                    continue;
                };
                let Some(album) = book.receipts.get(&row.id) else {
                    continue;
                };
                ui.push_id(index, |ui| {
                    ui.horizontal_wrapped(|ui| {
                        ui.strong(volume(pic.bytes));
                        ui.label(format!(
                            "{}  ·  第 {} / {} 张",
                            book.name,
                            pic.index + 1,
                            album.count()
                        ));
                        muted(ui, label(row));
                        if ui
                            .link(if pic.book == 0 {
                                "查看流水与小票"
                            } else {
                                "切换账本并查看"
                            })
                            .clicked()
                        {
                            action = Request::Locate(book.id.clone(), row.id.clone(), pic.index);
                        }
                    });
                });
            }
        }
        ui.separator();
        ui.strong("备份与整理");
        muted(ui,"建议先在数据页导出加密备份，核对备份包含的账本并妥善保管密码。附件 ZIP 为明文，只包含小票和匹配摘要。");
        muted(ui,"确认副本可用后，可从大图排行打开流水，在编辑页逐张核对附件。移除小票不会删除流水。本页不会自动清理。");
        if !active.receipts.is_empty() && button(ui, "导出当前账本小票…") {
            action = Request::ExportConsent;
        }
        action
    }
}
