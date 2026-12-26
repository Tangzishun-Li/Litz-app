//! Local annotations only. Nothing in this editor is included in sync_position.
use super::*;
use std::collections::BTreeMap;

#[derive(Default)]
pub(super) struct Notes {
    pub(super) draft: Option<Bookmark>,
    edit: Option<usize>,
    query: String,
    only_notes: bool,
    here: bool,
    oldest: bool,
    remove: Option<usize>,
    pending: Option<Bookmark>,
    // Contains only the current chapter's marked paragraphs.
    highlights: BTreeMap<usize, u8>,
    indexed: Option<(usize, usize)>,
}

pub(super) fn paragraph_menu(hit: &egui::Response, text: &str) -> bool {
    let mut picked = false;
    hit.context_menu(|ui| {
        if ui.button("摘录并写笔记").clicked() {
            picked = true;
            ui.close_menu();
        }
        if ui.button("复制本段").clicked() {
            ui.ctx().copy_text(text.into());
            ui.close_menu();
        }
    });
    picked
}

fn color(tint: u8, dark: bool) -> Color32 {
    match (tint, dark) {
        (1, false) => Color32::from_rgb(255, 232, 170),
        (2, false) => Color32::from_rgb(221, 231, 255),
        (3, false) => Color32::from_rgb(255, 222, 224),
        (_, false) => Color32::from_rgb(201, 236, 222),
        (1, true) => Color32::from_rgb(107, 84, 42),
        (2, true) => Color32::from_rgb(53, 71, 120),
        (3, true) => Color32::from_rgb(109, 57, 76),
        (_, true) => Color32::from_rgb(40, 83, 76),
    }
}

impl Notes {
    pub(super) fn index(&mut self, page: usize, book: &Book) {
        if self.indexed == Some((page, book.marks.len())) {
            return;
        }
        self.highlights.clear();
        for m in book
            .marks
            .iter()
            .rev()
            .filter(|m| m.position.page == page && !m.excerpt.is_empty())
        {
            if let Some((line, _)) = m.position.anchor {
                self.highlights.insert(line, m.color);
            }
        }
        self.indexed = Some((page, book.marks.len()));
    }
    fn begin(&mut self, mark: Bookmark, edit: Option<usize>) {
        self.edit = edit;
        self.draft = Some(mark);
        self.remove = None;
        self.pending = None;
    }
    fn save(&mut self, book: &mut Book, changes: &mut Changes) -> bool {
        let Some(m) = self.draft.take() else {
            return false;
        };
        if let Some(i) = self.edit.take() {
            let Some(current) = book.marks.get_mut(i) else {
                self.draft = Some(m);
                return false;
            };
            *current = m;
        } else if book.marks.len() < 2000 {
            book.marks.insert(0, m);
        } else {
            self.draft = Some(m);
            return false;
        }
        self.indexed = None;
        self.remove = None;
        changes.dirty = true;
        true
    }
    fn filtered(&self, book: &Book, page: usize) -> Vec<usize> {
        let q = self.query.trim().to_lowercase();
        let mut result: Vec<_> = book
            .marks
            .iter()
            .enumerate()
            .filter(|(_, m)| {
                (!self.only_notes || !m.note.trim().is_empty() || !m.excerpt.is_empty())
                    && (!self.here || m.position.page == page)
                    && (q.is_empty()
                        || [&m.note, &m.excerpt, &m.title]
                            .iter()
                            .any(|s| s.to_lowercase().contains(&q)))
            })
            .map(|(i, _)| i)
            .collect();
        if self.oldest {
            result.reverse();
        }
        result
    }
}

impl Notes {
    pub(super) fn marker(&self, line: usize, active: bool, dark: bool) -> Color32 {
        if active {
            if dark {
                Color32::from_rgb(62, 89, 101)
            } else {
                Color32::from_rgb(206, 234, 246)
            }
        } else if let Some(&tint) = self.highlights.get(&line) {
            color(tint, dark)
        } else {
            Color32::TRANSPARENT
        }
    }
}
impl Session {
    pub(super) fn bookmark(&self, book: &Book, excerpt: Option<flow::Anchor>) -> Bookmark {
        let mut position = Position::at_page(
            &book.id,
            &book.kind,
            &self.doc,
            self.page,
            self.fraction,
            now_ms(),
        );
        position.anchor = excerpt.or_else(|| self.flow.anchor()).or_else(|| {
            (!self.doc.chapters[self.page].lines.is_empty()).then_some((self.visible_line, 0))
        });
        let ch = &self.doc.chapters[self.page];
        Bookmark {
            position,
            title: ch.title.clone(),
            excerpt: excerpt
                .and_then(|(i, _)| ch.lines.get(i))
                .map(|s| s.chars().take(900).collect())
                .unwrap_or_default(),
            ..Default::default()
        }
    }
    pub(super) fn start_excerpt(&mut self, book: &Book, anchor: flow::Anchor) {
        let m = self.bookmark(book, Some(anchor));
        if self.notes.draft.is_some() {
            self.notes.pending = Some(m);
        } else {
            self.notes.begin(m, None);
        }
        self.panel = Panel::Marks;
    }
    pub(super) fn quick_mark(&mut self, book: &mut Book, changes: &mut Changes) {
        if self.notes.draft.is_some() || book.marks.len() >= 2000 {
            self.panel = Panel::Marks;
            return;
        }
        let mark = self.bookmark(book, None);
        if !book.marks.iter().any(|m| {
            m.excerpt.is_empty()
                && m.position.page == mark.position.page
                && m.position.anchor == mark.position.anchor
                && (m.position.ratio - mark.position.ratio).abs() < 0.003
        }) {
            self.notes.begin(mark, None);
            self.notes.save(book, changes);
        }
        self.notes.query.clear();
        self.notes.here = false;
        self.notes.only_notes = false;
        self.notes.oldest = false;
        self.panel = Panel::Marks;
    }
    pub(in crate::pages::books) fn go_to_bookmark(&mut self, book: &Book, m: &Bookmark) {
        let (page, ratio) = m.position.resolve(&book.id, &book.kind, &self.doc);
        self.show_page(page, ratio);
        if self.page != page {
            return;
        }
        if let Some((line, byte)) = m.position.anchor {
            self.jump = Some(line);
            self.jump_byte = byte;
        }
    }
    pub(super) fn marks(&mut self, ui: &mut egui::Ui, book: &mut Book, changes: &mut Changes) {
        let mut follow = None;
        crate::scroll::vertical()
            .id_salt(("notes", &book.id))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                if self.notes.pending.is_some() {
                    ui.strong("有未保存的笔记");
                    ui.horizontal_wrapped(|ui| {
                        if ui.button("继续编辑").clicked() {
                            self.notes.pending = None;
                        }
                        if ui.button("丢弃并摘录").clicked() {
                            let mark = self.notes.pending.take().unwrap();
                            self.notes.begin(mark, None);
                        }
                    });
                }
                if let Some(m) = self.notes.draft.as_mut() {
                    ui.strong(trim_title(&m.title, 32));
                    if !m.excerpt.is_empty() {
                        ui.label(
                            RichText::new(trim_title(&m.excerpt, 96))
                                .background_color(color(m.color, ui.visuals().dark_mode)),
                        );
                    }
                    ui.add(
                        egui::TextEdit::multiline(&mut m.note)
                            .hint_text("记下想法，也可只存书签")
                            .desired_width(f32::INFINITY)
                            .desired_rows(4)
                            .char_limit(2400),
                    );
                    ui.horizontal_wrapped(|ui| {
                        for (i, name) in ["松绿", "琥珀", "天蓝", "蔷薇"].iter().enumerate()
                        {
                            ui.selectable_value(
                                &mut m.color,
                                i as u8,
                                RichText::new(*name)
                                    .size(13.)
                                    .background_color(color(i as u8, ui.visuals().dark_mode)),
                            );
                        }
                    });
                    ui.horizontal_wrapped(|ui| {
                        if action(ui, "保存书签").clicked() {
                            self.notes.save(book, changes);
                        }
                        if ui.button("取消").clicked() {
                            self.notes.draft = None;
                            self.notes.edit = None;
                        }
                    });
                    if self.notes.draft.is_none() {
                        if let Some(mark) = self.notes.pending.take() {
                            self.notes.begin(mark, None);
                        }
                    }
                } else if book.marks.len() < 2000 {
                    ui.horizontal_wrapped(|ui| {
                        if action(ui, "加书签").on_hover_text("Ctrl + D").clicked() {
                            self.quick_mark(book, changes);
                        }
                        if ui.button("写笔记").clicked() {
                            self.notes.begin(self.bookmark(book, None), None);
                        }
                    });
                    ui.weak("在正文段落上右键可摘录。");
                }
                if book.marks.len() >= 2000 {
                    ui.weak("书签已满 2000 条，请整理后再添加。");
                }
                ui.separator();
                ui.add(
                    egui::TextEdit::singleline(&mut self.notes.query)
                        .hint_text("章节、摘录或笔记")
                        .desired_width(f32::INFINITY)
                        .char_limit(100),
                );
                ui.horizontal_wrapped(|ui| {
                    ui.toggle_value(&mut self.notes.only_notes, "有笔记");
                    ui.toggle_value(&mut self.notes.here, "本章");
                    ui.toggle_value(&mut self.notes.oldest, "最早在前");
                });
                let indices = self.notes.filtered(book, self.page);
                ui.weak(format!("{} 条 · 仅保存在本机", indices.len()));
                let mut remove = None;
                for i in indices {
                    let m = &book.marks[i];
                    ui.push_id(i, |ui| {
                        ui.separator();
                        if ui
                            .link(format!(
                                "{} · {}%",
                                trim_title(&m.title, 29),
                                m.position.percent
                            ))
                            .clicked()
                        {
                            follow = Some(i);
                        }
                        if !m.excerpt.is_empty() {
                            ui.label(
                                RichText::new(trim_title(&m.excerpt, 112))
                                    .size(14.)
                                    .background_color(color(m.color, ui.visuals().dark_mode)),
                            )
                            .on_hover_text(&m.excerpt);
                        }
                        if !m.note.is_empty() {
                            ui.label(&m.note);
                        }
                        ui.horizontal_wrapped(|ui| {
                            if ui.small_button("复制").clicked() {
                                ui.ctx().copy_text(
                                    [&m.title, &m.excerpt, &m.note]
                                        .into_iter()
                                        .filter(|s| !s.is_empty())
                                        .cloned()
                                        .collect::<Vec<_>>()
                                        .join("\n"),
                                );
                            }
                            if self.notes.draft.is_none() {
                                if ui.small_button("编辑").clicked() {
                                    self.notes.begin(m.clone(), Some(i));
                                }
                                if self.notes.remove == Some(i) {
                                    if ui.small_button("确认移除").clicked() {
                                        remove = Some(i);
                                    }
                                    if ui.small_button("保留").clicked() {
                                        self.notes.remove = None;
                                    }
                                } else if ui.small_button("移除").clicked() {
                                    self.notes.remove = Some(i);
                                }
                            }
                        });
                    });
                }
                if let Some(idx) = remove {
                    book.marks.remove(idx);
                    self.notes.remove = None;
                    self.notes.indexed = None;
                    changes.dirty = true;
                    follow = None;
                }
            });
        if let Some(i) = follow {
            self.go_to_bookmark(book, &book.marks[i]);
            if ui.ctx().screen_rect().width() < 780. {
                self.panel = Panel::Closed;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn annotation_edit_reopen_and_original_bookmarks() {
        let mut book: Book =
            serde_json::from_str(r#"{"marks":[{"title":"旧章","note":"原笔记"}]}"#).unwrap();
        let doc = crate::pages::books::content::parse(
            "第一章 新章\n第一段\n第二段\n第二章 后篇\n尾声".as_bytes(),
            "txt",
        )
        .unwrap();
        let mut s = Session::open(&book, doc);
        let mut delta = Changes::default();
        s.start_excerpt(&book, (1, 0));
        s.notes.draft.as_mut().unwrap().note = "重点".into();
        s.start_excerpt(&book, (0, 0));
        assert!(s.notes.pending.is_some());
        assert!(s.notes.save(&mut book, &mut delta));
        assert!(delta.dirty && delta.position.is_empty() && delta.meta.is_empty());
        assert_eq!(book.marks[0].excerpt, "第二段");
        assert_eq!(book.marks[1].note, "原笔记");
        let restored: Book = serde_json::from_slice(&serde_json::to_vec(&book).unwrap()).unwrap();
        s.show_page(1, 0.);
        s.go_to_bookmark(&restored, &restored.marks[0]);
        assert_eq!((s.page, s.jump), (0, Some(1)));
        s.notes.begin(book.marks[0].clone(), Some(0));
        let edit = s.notes.draft.as_mut().unwrap();
        edit.color = 3;
        edit.note = "修改后".into();
        assert!(s.notes.save(&mut book, &mut delta));
        assert_eq!(book.marks.len(), 2);
        assert_eq!(book.marks[0].color, 3);
        s.notes.query = "修改".into();
        assert_eq!(s.notes.filtered(&book, 0), vec![0]);
        s.notes.here = true;
        assert!(s.notes.filtered(&book, 1).is_empty());
    }
}
