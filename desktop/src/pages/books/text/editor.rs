use super::super::{
    journal,
    reader::trim_title,
    runtime::{accent, action, surface, Job},
};
use super::*;
use egui::{ComboBox, DragValue, RichText, ScrollArea, TextEdit, Ui};

pub(in crate::pages::books) enum Action {
    Stay,
    Leave,
    Apply(Box<Document>),
}

pub(in crate::pages::books) struct Editor {
    draft: Profile,
    job: Option<Job<Document>>,
    result: Option<Document>,
    notice: String,
    page: usize,
    first: usize,
    last: usize,
    export: bool,
}

impl Editor {
    pub fn new(book: &Book, doc: &Document) -> Self {
        Self {
            draft: book.text.clone(),
            job: None,
            result: None,
            notice: String::new(),
            page: book.position.page.saturating_add(1),
            first: 1,
            last: doc.chapters.len(),
            export: false,
        }
    }

    pub fn apply(self, book: &mut Book, old: &Document, new: Document) -> Document {
        apply(book, old, &new, self.draft);
        new
    }

    fn controls(&mut self, ui: &mut Ui) {
        let p = &mut self.draft;
        ui.label(RichText::new("文字与目录").strong().size(18.));
        ui.add_space(8.);
        let width = (ui.available_width() - 100.).clamp(110., 270.);
        for (label, value, choices) in [
            ("文字编码", &mut p.encoding, &CODECS[..]),
            ("章节识别", &mut p.mode, &MODES[..]),
        ] {
            ui.horizontal_wrapped(|ui| {
                ui.label(label);
                ComboBox::from_id_salt(label)
                    .width(width)
                    .selected_text(choices.get(*value).copied().unwrap_or("重新选择"))
                    .show_ui(ui, |ui| {
                        for (i, t) in choices.iter().enumerate() {
                            ui.selectable_value(value, i, *t);
                        }
                    });
            });
        }
        if p.mode == 3 {
            ui.add(
                TextEdit::singleline(&mut p.pattern)
                    .char_limit(256)
                    .margin(egui::Margin::symmetric(10, 8))
                    .hint_text("每行单独匹配")
                    .desired_width(f32::INFINITY),
            );
            ui.horizontal_wrapped(|ui| {
                ui.weak("填入示例");
                if ui.button("卷与章").clicked() {
                    p.pattern = r"^(卷|第)[一二三四五六七八九十百千万零〇两\d]+[卷章回]?".into();
                }
                if ui.button("数字标题").clicked() {
                    p.pattern = r"^\d+[、.．]\s*\S".into();
                }
            });
        }
        ui.horizontal_wrapped(|ui| {
            ui.label("单章长度");
            let mut kb = if p.kb == 0 { 28 } else { p.kb };
            if ui
                .add(DragValue::new(&mut kb).range(1..=256).suffix(" KB"))
                .changed()
            {
                p.kb = if kb == 28 { 0 } else { kb };
            }
        });
        ui.weak("按 UTF-8 计，到达长度后从下一段分章。");
        ui.add_space(10.);
        ui.separator();
        ui.add_space(6.);
        ui.strong("正文替换");
        ui.add_space(4.);
        ui.add(
            TextEdit::singleline(&mut p.find)
                .margin(egui::Margin::symmetric(10, 8))
                .hint_text("查找原文")
                .char_limit(96)
                .desired_width(f32::INFINITY),
        );
        ui.add(
            TextEdit::singleline(&mut p.replace)
                .margin(egui::Margin::symmetric(10, 8))
                .hint_text("替换成，留空即删除")
                .char_limit(96)
                .desired_width(f32::INFINITY),
        );
        ui.weak("只替换正文里的相同文字，保留标题与摘录。");
        ui.add_space(10.);
        if ui.button("恢复默认设置").clicked() {
            self.draft = Profile::default();
        }
    }

    fn panel(&mut self, ui: &mut Ui, book: &Book, doc: &Document, preview: bool) -> Action {
        let before = self.draft.clone();
        surface(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            self.controls(ui);
        });
        if before != self.draft {
            self.job = None;
            self.result = None;
            self.export = false;
            self.notice.clear();
        }
        ui.add_space(8.);
        let mut action_out = Action::Stay;
        ui.horizontal_wrapped(|ui| {
            if self.job.is_some() {
                ui.spinner();
                ui.label("正在重新分章");
                if ui.button("取消").clicked() {
                    self.job = None;
                }
            } else {
                if action(ui, "预览效果").clicked() {
                    if let Some(raw) = doc.text.raw.clone() {
                        let p = self.draft.clone();
                        let ext = book.ext.clone();
                        self.job = Some(Job::launch(ui.ctx(), move |cancel| {
                            let mut result = p.parse(&raw, &ext, &cancel)?;
                            result.text.raw = Some(raw);
                            Ok(result)
                        }));
                        self.notice.clear();
                        self.export = false;
                        self.result = None;
                    }
                }
                if ui
                    .add_enabled(
                        self.result.is_some(),
                        egui::Button::new("应用到本书").min_size(egui::vec2(94., 32.)),
                    )
                    .clicked()
                {
                    if let Some(next) = self.result.take() {
                        action_out = Action::Apply(Box::new(next));
                    }
                }
            }
        });
        ui.add_space(6.);
        ui.weak("按原文段落对齐进度和书签。设置仅存本机，原文件不变。");
        if !self.notice.is_empty() {
            ui.colored_label(accent(ui), &self.notice);
        }
        if !preview && self.job.is_none() && (self.draft == book.text || self.result.is_some()) {
            ui.add_space(10.);
            ui.toggle_value(&mut self.export, "导出这一版…");
        }
        action_out
    }

    fn sample(&mut self, ui: &mut Ui, doc: &Document, preview: bool) {
        let shown = self.result.as_ref().unwrap_or(doc);
        let n = shown.chapters.len();
        self.page = self.page.clamp(1, n);
        surface(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            ui.horizontal_wrapped(|ui| {
                let header = if self.result.is_some() {
                    "效果预览"
                } else {
                    "当前版本"
                };
                ui.label(RichText::new(header).strong().size(18.));
                ui.colored_label(accent(ui), format!("{n} 节 · 替换 {} 处", shown.text.count));
            });
            ui.add_space(6.);
            ui.horizontal_wrapped(|ui| {
                if ui
                    .add_enabled(self.page > 1, egui::Button::new("上一节"))
                    .clicked()
                {
                    self.page -= 1;
                }
                ui.add(DragValue::new(&mut self.page).range(1..=n).suffix(" 节"));
                if ui
                    .add_enabled(self.page < n, egui::Button::new("下一节"))
                    .clicked()
                {
                    self.page += 1;
                }
                ComboBox::from_id_salt("text_toc")
                    .selected_text("查看目录")
                    .show_ui(ui, |ui| {
                        ScrollArea::vertical().max_height(220.).show_rows(
                            ui,
                            24.,
                            n,
                            |ui, range| {
                                for i in range {
                                    ui.selectable_value(
                                        &mut self.page,
                                        i + 1,
                                        format!(
                                            "{}  {}",
                                            i + 1,
                                            trim_title(&shown.chapters[i].title, 16)
                                        ),
                                    );
                                }
                            },
                        );
                    });
            });
            let chapter = &shown.chapters[self.page - 1];
            ui.add_space(14.);
            ui.label(RichText::new(&chapter.title).strong().size(21.));
            ui.add_space(8.);
            let mut remaining = 600;
            for s in chapter.lines.iter().take(12) {
                let part = trim_title(s, remaining);
                remaining = remaining.saturating_sub(part.chars().count());
                ui.label(RichText::new(part).size(17.));
                ui.add_space(3.);
                if remaining == 0 {
                    break;
                }
            }
            if chapter.lines.is_empty() {
                ui.weak("本节只有标题。");
            }
            if remaining == 0 || chapter.lines.len() > 12 {
                ui.weak("这里只显示本节开头。");
            }
        });
        if self.export && !preview {
            self.first = self.first.clamp(1, n);
            self.last = self.last.clamp(self.first, n);
            ui.add_space(8.);
            surface(ui).show(ui, |ui| {
                ui.strong("导出明文 TXT · UTF-8");
                ui.weak("仅导出有权保存的内容。新文件包含所选章节的标题和正文，不含笔记与路径。");
                ui.horizontal_wrapped(|ui| {
                    ui.label("第");
                    ui.add(DragValue::new(&mut self.first).range(1..=n));
                    ui.label("至");
                    self.last = self.last.max(self.first);
                    ui.add(
                        DragValue::new(&mut self.last)
                            .range(self.first..=n)
                            .suffix(" 节"),
                    );
                    if action(ui, "选择位置并导出").clicked() {
                        if let Some(path) = rfd::FileDialog::new()
                            .add_filter("纯文本", &["txt"])
                            .set_file_name("Litz-阅读副本.txt")
                            .save_file()
                        {
                            self.notice = match selection(shown, self.first, self.last)
                                .and_then(|s| journal::export(&path, &s))
                            {
                                Ok(()) => format!("已导出第 {} 至 {} 节", self.first, self.last),
                                Err(msg) => msg.to_owned(),
                            };
                        }
                    }
                });
            });
        }
    }

    pub fn ui(&mut self, ui: &mut Ui, book: &Book, doc: &Document, preview: bool) -> Action {
        if let Some(done) = self.job.as_ref().and_then(Job::poll) {
            self.job = None;
            match done {
                Err(e) => self.notice = e,
                Ok(result) => {
                    let mut pos = book.position.clone();
                    relocate(&book.id, &book.kind, doc, &result, &mut pos);
                    self.page = pos.page + 1;
                    self.first = 1;
                    self.last = result.chapters.len();
                    self.result = Some(result);
                }
            }
        }
        let mut out = Action::Stay;
        ui.horizontal_wrapped(|ui| {
            if ui.button("返回阅读").clicked() {
                out = Action::Leave;
            }
            ui.label(RichText::new("文字工具").size(22.).strong());
            ui.weak(trim_title(&book.title, 26));
        });
        if matches!(out, Action::Leave) {
            return out;
        }
        if doc.text.warning {
            ui.weak("旧规则无法读取，当前使用默认设置。请重新预览并应用。");
        }
        ui.add_space(10.);
        ScrollArea::vertical()
            .auto_shrink([false, false])
            .show(ui, |ui| {
                if ui.available_width() >= 760. {
                    let w = (ui.available_width() * 0.36).clamp(296., 390.);
                    ui.horizontal_top(|ui| {
                        ui.vertical(|ui| {
                            ui.set_width(w);
                            out = self.panel(ui, book, doc, preview);
                        });
                        ui.add_space(8.);
                        ui.vertical(|ui| {
                            ui.set_width(ui.available_width());
                            self.sample(ui, doc, preview);
                        });
                    });
                } else {
                    out = self.panel(ui, book, doc, preview);
                    ui.add_space(12.);
                    self.sample(ui, doc, preview);
                }
            });
        out
    }
}

pub(super) fn selection(
    doc: &Document,
    first: usize,
    last: usize,
) -> std::result::Result<String, &'static str> {
    if first == 0 || first > last || last > doc.chapters.len() {
        return Err("请选择有效的导出范围");
    }
    let mut s = String::new();
    for i in first - 1..last {
        let ch = &doc.chapters[i];
        let source = &doc.text.chapters[i];
        if source.heading {
            s.push_str(&ch.title);
            s.push('\n');
        }
        for (j, text) in ch.lines.iter().enumerate() {
            s.push_str(text);
            if source.lines.get(j) != source.lines.get(j + 1) {
                s.push('\n');
            }
        }
        s.push('\n');
    }
    Ok(s)
}
