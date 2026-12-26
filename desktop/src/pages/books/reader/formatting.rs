//! Local reading schemes and reversible layout previews.
use super::*;
use egui::{pos2, vec2, Rect};

fn kind(book: &Book) -> &str {
    if book.web.is_some() {
        "连载"
    } else if book.kind.is_empty() {
        "正文"
    } else {
        &book.kind
    }
}

#[derive(Clone, Copy)]
enum Commit {
    Book,
    Format,
    Common,
    Inherit,
    ClearFormat,
    Discard,
}

#[derive(Default)]
pub(super) struct Editor {
    trial: Option<Preferences>,
    pub(super) preview: bool,
    commit: Option<Commit>,
    name: String,
    remove: Option<String>,
    notice: Option<&'static str>,
}

impl Editor {
    pub(super) fn active<'a>(&'a self, book: &'a Book, settings: &'a Settings) -> &'a Preferences {
        self.trial
            .as_ref()
            .or(book.layout.as_ref())
            .or_else(|| settings.formats.get(kind(book)))
            .unwrap_or(&settings.common)
    }
    pub(super) fn cancel(&mut self) {
        self.trial = None;
        self.preview = false;
        self.remove = None;
        self.commit = None;
    }

    pub(super) fn finish(
        &mut self,
        book: &mut Book,
        settings: &mut Settings,
        style: Preferences,
        display: bool,
        changes: &mut Changes,
    ) -> bool {
        let picked = self.commit.take();
        if !display && self.trial.is_some() {
            self.cancel();
            return true;
        }
        match picked {
            Some(Commit::Book) => book.layout = Some(style),
            Some(Commit::Format) => {
                settings.formats.insert(kind(book).to_owned(), style);
                book.layout = None;
            }
            Some(Commit::Common) => {
                settings.common = style;
                settings.formats.remove(kind(book));
                book.layout = None;
            }
            Some(Commit::Inherit) => book.layout = None,
            Some(Commit::ClearFormat) => {
                settings.formats.remove(kind(book));
            }
            Some(Commit::Discard) => {
                self.cancel();
                return true;
            }
            None if self.trial.is_some() => {
                self.trial = Some(style);
                return false;
            }
            None => {
                let current = if let Some(own) = &mut book.layout {
                    own
                } else {
                    settings
                        .formats
                        .get_mut(kind(book))
                        .unwrap_or(&mut settings.common)
                };
                if *current == style {
                    return false;
                }
                *current = style;
            }
        }
        self.cancel();
        changes.dirty = true;
        true
    }

    pub(super) fn controls(
        &mut self,
        ui: &mut egui::Ui,
        book: &Book,
        p: &mut Preferences,
        settings: &mut Settings,
    ) {
        let format = kind(book);
        if self.trial.is_some() {
            ui.horizontal_wrapped(|ui| {
                ui.colored_label(accent(ui), "正在试调");
                if ui.button("整页预览").clicked() {
                    self.preview = true;
                }
                if ui.button("放弃").clicked() {
                    self.commit = Some(Commit::Discard);
                }
            });
            ui.horizontal_wrapped(|ui| {
                if action(ui, "仅应用本书").clicked() {
                    self.commit = Some(Commit::Book);
                }
                if ui
                    .button("应用到同类书")
                    .on_hover_text(format!("将本书切换为 {format} 方案，保留其他书的单独设置"))
                    .clicked()
                {
                    self.commit = Some(Commit::Format);
                }
            });
            if ui
                .button("设为通用排版")
                .on_hover_text(
                    "替换通用方案，并让本书和同类书恢复跟随通用排版。保留其他书的单独设置。",
                )
                .clicked()
            {
                self.commit = Some(Commit::Common);
            }
            ui.weak(format!("同类书指 {format}。关闭试调会放弃未应用的更改。"));
        } else {
            let own = book.layout.is_some();
            let scoped = settings.formats.contains_key(format);
            ui.horizontal_wrapped(|ui| {
                let label = if own {
                    "仅本书".into()
                } else if scoped {
                    format!("{format} 同类书")
                } else {
                    "通用排版".into()
                };
                ui.strong(label);
                if action(ui, "开始试调").clicked() {
                    self.trial = Some(p.clone());
                }
            });
            if own && ui.button("恢复跟随同类书").clicked() {
                self.commit = Some(Commit::Inherit);
            } else if !own && scoped && ui.button("此类书恢复通用排版").clicked() {
                self.commit = Some(Commit::ClearFormat);
            }
        }
        ui.separator();
    }

    pub(super) fn presets(
        &mut self,
        ui: &mut egui::Ui,
        p: &mut Preferences,
        settings: &mut Settings,
        changes: &mut Changes,
    ) {
        egui::CollapsingHeader::new("我的排版方案").show(ui, |ui| {
            ui.weak("保存当前样式。选择已有方案先试调，确认后再应用。");
            ui.add(
                egui::TextEdit::singleline(&mut self.name)
                    .desired_width(f32::INFINITY)
                    .hint_text("新方案名称")
                    .char_limit(24),
            );
            if ui.button("另存方案").clicked() {
                let name = self.name.trim();
                self.notice = Some(if name.is_empty() || name.chars().any(char::is_control) {
                    "请输入方案名称"
                } else if settings.presets.contains_key(name) {
                    "已存在同名方案，请换个名称"
                } else if settings.presets.len() >= 32 {
                    "最多可保存 32 个方案"
                } else {
                    settings.presets.insert(name.into(), p.clone());
                    self.name.clear();
                    changes.dirty = true;
                    "已保存到这台电脑"
                });
            }
            if let Some(msg) = self.notice {
                ui.weak(msg);
            }
            let mut remove = None;
            for (name, style) in &settings.presets {
                ui.horizontal_wrapped(|ui| {
                    if ui
                        .button(trim_title(name, 14))
                        .on_hover_text(name)
                        .clicked()
                    {
                        *p = style.clone();
                        self.trial = Some(style.clone());
                        self.remove = None;
                    }
                    if self.remove.as_ref() == Some(name) {
                        if ui.small_button("确认移除").clicked() {
                            remove = Some(name.clone());
                        }
                        if ui.small_button("取消").clicked() {
                            self.remove = None;
                        }
                    } else if ui.small_button("移除").clicked() {
                        self.remove = Some(name.clone());
                    }
                });
            }
            if let Some(name) = remove {
                settings.presets.remove(&name);
                changes.dirty = true;
                self.remove = None;
                self.notice = None;
            }
        });
    }

    pub(super) fn preview_bar(&mut self, ui: &mut egui::Ui) {
        ui.horizontal_wrapped(|ui| {
            ui.colored_label(accent(ui), "整页试调");
            if action(ui, "继续调整").clicked() {
                self.preview = false;
            }
            if ui.button("仅应用本书").clicked() {
                self.commit = Some(Commit::Book);
            }
            if ui.button("放弃").clicked() {
                self.commit = Some(Commit::Discard);
            }
        });
    }
}

impl Preferences {
    pub(super) fn sides(&self) -> (f32, f32) {
        (
            self.margin,
            if self.independent {
                self.right
            } else {
                self.margin
            },
        )
    }
    pub(super) fn vertical(&self) -> (f32, f32) {
        let head = if self.header == 4 {
            0.
        } else {
            16. + self.title_size + self.title_gap
        };
        let foot = if self.page_number || self.clock || self.progress {
            31.
        } else {
            0.
        };
        (head + self.above, foot + self.below)
    }
    pub(super) fn page_controls(&mut self, ui: &mut egui::Ui) {
        ui.label("左右留白");
        if ui.checkbox(&mut self.independent, "左右分开调整").changed() && self.independent {
            self.right = self.margin;
        }
        ui.add(
            egui::Slider::new(&mut self.margin, 12.0..=88.)
                .step_by(2.)
                .text(if self.independent { "左" } else { "两侧" }),
        );
        if self.independent {
            ui.add(
                egui::Slider::new(&mut self.right, 12.0..=88.)
                    .step_by(2.)
                    .text("右"),
            );
        }
        ui.add(
            egui::Slider::new(&mut self.above, 8.0..=88.)
                .step_by(2.)
                .text("上"),
        );
        ui.add(
            egui::Slider::new(&mut self.below, 8.0..=88.)
                .step_by(2.)
                .text("下"),
        );
        ui.label("章标题字号和后距");
        ui.add(
            egui::Slider::new(&mut self.title_size, 14.0..=32.)
                .step_by(1.)
                .text("字号"),
        );
        ui.add(
            egui::Slider::new(&mut self.title_gap, 4.0..=56.)
                .step_by(2.)
                .text("后距"),
        );
        ui.label("分页页眉");
        ui.horizontal_wrapped(|ui| {
            for (i, label) in ["自动", "章节", "书名", "书名与章节", "隐藏"]
                .iter()
                .enumerate()
            {
                ui.selectable_value(&mut self.header, i as u8, *label);
            }
        });
        ui.label("分页页脚");
        ui.horizontal_wrapped(|ui| {
            ui.checkbox(&mut self.page_number, "页码");
            ui.checkbox(&mut self.progress, "进度");
            ui.checkbox(&mut self.clock, "时间");
        });
        ui.checkbox(&mut self.ruler, "阅读尺 · F8");
        if self.ruler {
            ui.add(egui::Slider::new(&mut self.ruler_lines, 1..=5).text("行"));
            ui.weak("移动鼠标跟随文字。移出纸面后自动收起。");
        }
        ui.horizontal_wrapped(|ui| {
            if ui.small_button("重置页面").clicked() {
                let d = Self::default();
                self.above = d.above;
                self.below = d.below;
                self.margin = d.margin;
                self.independent = false;
                self.right = d.right;
                self.header = d.header;
                self.title_size = d.title_size;
                self.title_gap = d.title_gap;
                self.clock = d.clock;
                self.progress = d.progress;
                self.page_number = d.page_number;
            }
            if ui.small_button("重置间距").clicked() {
                let d = Self::default();
                self.leading = d.leading;
                self.indent = d.indent;
                self.paragraph = d.paragraph;
                self.tracking = d.tracking;
                self.justify = d.justify;
            }
        });
    }

    pub(super) fn header_title(&self, col: usize, title: &str, chapter: &str) -> String {
        match self.header {
            1 => chapter.to_owned(),
            2 => title.to_owned(),
            3 => format!("{title}  ·  {chapter}"),
            4 => String::new(),
            _ if col == 0 => chapter.to_owned(),
            _ => title.to_owned(),
        }
    }

    pub(super) fn footer(
        &self,
        index: usize,
        total: usize,
        chapter: usize,
        chapters: usize,
    ) -> String {
        let mut labels = vec![];
        if self.page_number {
            labels.push(format!("{index} / {total}"));
        }
        if self.progress {
            let percent = ((chapter as f32 + (index - 1) as f32 / total.max(1) as f32) * 100.
                / chapters.max(1) as f32) as usize;
            labels.push(format!("{}%", percent.min(99)));
        }
        if self.clock {
            labels.push(chrono::Local::now().format("%H:%M").to_string());
        }
        labels.join("   ·   ")
    }

    pub(super) fn ruler_at(&self, ui: &egui::Ui, rect: Rect, dark: bool) {
        if !self.ruler || ui.ctx().memory(|m| m.any_popup_open()) {
            return;
        }
        let Some(cursor) = ui
            .input(|i| i.pointer.hover_pos())
            .filter(|pt| rect.contains(*pt))
        else {
            return;
        };
        let h = self.font * self.leading * self.ruler_lines.clamp(1, 5) as f32;
        let band = Rect::from_center_size(pos2(rect.center().x, cursor.y), vec2(rect.width(), h));
        let painter = ui.painter().with_clip_rect(rect.intersect(ui.clip_rect()));
        let color = if dark {
            Color32::from_rgb(116, 216, 196)
        } else {
            Color32::from_rgb(6, 134, 112)
        };
        painter.rect_filled(band, 3, color.gamma_multiply(0.13));
        painter.line_segment(
            [band.left_bottom(), band.right_bottom()],
            (1., color.gamma_multiply(0.55)),
        );
    }
}

#[derive(Default)]
pub(super) struct Query {
    pub(super) regex: bool,
    pub(super) here: bool,
    pub(super) case: bool,
    pub(super) problem: Option<&'static str>,
}

impl Query {
    pub(super) fn controls(&mut self, ui: &mut egui::Ui) -> bool {
        let mut changed = false;
        ui.horizontal_wrapped(|ui| {
            changed |= ui.checkbox(&mut self.here, "本章").changed();
            changed |= ui.checkbox(&mut self.regex, "正则").changed();
            changed |= ui.checkbox(&mut self.case, "区分大小写").changed();
        });
        changed
    }
    pub(super) fn compile(&mut self, query: &str) -> Option<regex::Regex> {
        self.problem = None;
        let needle = query.trim();
        if needle.is_empty() {
            return None;
        }
        let pattern = if self.regex {
            needle.to_owned()
        } else {
            regex::escape(needle)
        };
        match regex::RegexBuilder::new(&pattern)
            .case_insensitive(!self.case)
            .size_limit(1024 * 1024)
            .dfa_size_limit(1024 * 1024)
            .build()
        {
            Ok(pattern) => Some(pattern),
            Err(_) => {
                self.problem = Some("表达式无效或过于复杂。请修改后重试。");
                None
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pages::books::{content::Chapter, state::Shelf};

    #[test]
    fn legacy_preferences_preview_scopes_and_named_schemes_roundtrip() {
        let mut shelf:Shelf=serde_json::from_str(r#"{"preferences":{"font":19.0,"width":660.0,"paper":3,"margin":28.0},"books":[{"kind":"EPUB"},{"kind":"EPUB"},{"kind":"TXT"}]}"#).unwrap();
        let settings = &mut shelf.preferences;
        let (book, rest) = shelf.books.split_first_mut().unwrap();
        let mut editor = Editor::default();
        let mut changes = Changes::default();
        let original = editor.active(book, settings).clone();
        assert_eq!(
            (
                original.font,
                original.sides(),
                original.width,
                original.paper
            ),
            (19., (28., 28.), 660., 3)
        );
        let mut style = original.clone();
        style.font = 26.;
        style.independent = true;
        style.right = 45.;
        editor.trial = Some(style.clone());
        assert!(editor.finish(book, settings, style.clone(), false, &mut changes));
        assert_eq!(settings.common, original);
        assert!(!changes.dirty);
        editor.commit = Some(Commit::Book);
        editor.finish(book, settings, style.clone(), true, &mut changes);
        assert!(changes.dirty);
        assert_eq!(*editor.active(book, settings), style);
        assert_eq!(editor.active(&rest[0], settings), &original);
        editor.commit = Some(Commit::Format);
        editor.finish(book, settings, style.clone(), true, &mut changes);
        assert!(book.layout.is_none());
        assert_eq!(editor.active(&rest[0], settings).sides(), (28., 45.));
        assert_eq!(editor.active(&rest[1], settings), &original);
        settings.presets.insert("深色大字".into(), style.clone());
        let packed = serde_json::to_value(shelf).unwrap();
        assert_eq!(packed["preferences"]["font"], 19.);
        let saved: Shelf = serde_json::from_value(packed).unwrap();
        assert_eq!(saved.preferences.presets["深色大字"], style);
        assert_eq!(*editor.active(&saved.books[0], &saved.preferences), style);
    }

    #[test]
    fn regex_chapter_and_error_do_not_move_the_wrong_chapter() {
        let doc = Document {
            chapters: vec![
                Chapter {
                    lines: vec!["小巷里 A19".into(), "小巷里 AB".into()],
                    ..Default::default()
                },
                Chapter {
                    lines: vec!["小巷里 a23".into()],
                    ..Default::default()
                },
            ],
            ..Default::default()
        };
        let mut s = Session::open(&Book::default(), doc);
        s.query = r"小巷里 A\d+".into();
        s.search();
        assert!(s.hits.is_empty());
        s.search_options.regex = true;
        s.search();
        assert_eq!(s.hits, [(0, 0), (1, 0)]);
        s.search_options.case = true;
        s.search();
        assert_eq!(s.hits, [(0, 0)]);
        s.search_options.here = true;
        s.show_page(1, 0.25);
        assert!(s.hits.is_empty());
        s.search_options.case = false;
        s.search();
        assert_eq!(s.hits, [(1, 0)]);
        s.query = "(".into();
        s.search();
        assert!(s.hits.is_empty() && s.search_options.problem.is_some());
        assert_eq!(s.page, 1);
    }

    pub(super) fn sample() -> (Book, Session, Settings) {
        let b = Book {
            title: "向海的路".into(),
            kind: "EPUB".into(),
            ..Default::default()
        };
        let ch=Chapter{title:"第六章   岬角的灯".into(),lines:[
            "临近午后，风又吹了起来。沿海的小路慢慢抬高，路旁的野草一路向着同一个方向弯下了腰。",
            "我在长椅上摊开地图，铅笔画的小圈旁边写着一行字。沿着旧轨道走到尽头，就能看见那座白色的灯塔。",
            "从这里往下看，远处的渡船像一粒盐，在深蓝色的海面上停了一会儿，又慢慢地飘走了。",
            "身后传来铃声，一个推着自行车的人从弯道里走出来。他的车筐里装着刚从镇上带回来的面包。",
            "再往前，脚下的石头变成了灰白色。低矮的松树从路边退去，视线忽然开阔了。",
            "灯塔的门敞开着，台阶旁搁着两个刚刷完漆的木牌。我看见木牌背面有几行褪了色的字。",
            "守塔人说，那是旧车站的站名。铁路停运以后，车站拆了，站牌就一直留在这里。",
            "我沿着铁梯爬到塔顶，终于看清脚下这条小路的来处。两条铁轨被草埋住了大半，却仍能辨认出一个弯。",
            "白色的浪花一层接着一层，离岸不远的石礁上落满了鸟。守塔人把一副旧望远镜递给我。",
            "海面上刚才那艘渡船已快要抵达对岸。隔着镜片，我能看见甲板上的人排起了队。",
            "我把望远镜还给他，拿出一直放在上衣口袋里的车票。票背面画着一条和海岸线重合的蓝线。",
            "太阳西沉，靠近山脚的几户人家陆续亮起了灯。"

        ].into_iter().cycle().take(24).map(str::to_owned).collect(),..Default::default()};
        let reader = Session::open(
            &b,
            Document {
                chapters: vec![ch],
                ..Default::default()
            },
        );
        (b, reader, Settings::default())
    }

    #[test]
    fn preview_escape_switches_back_before_discarding_and_small_windows_fit() {
        let (mut b, mut s, mut settings) = sample();
        s.panel = Panel::Display;
        let mut trial = settings.common.clone();
        trial.font = 25.;
        trial.mode = 3;
        trial.header = 4;
        trial.page_number = false;
        trial.ruler = true;
        assert_eq!(trial.vertical(), (16., 9.));
        s.style.trial = Some(trial);
        s.style.preview = true;
        assert!(s.back());
        assert!(!s.style.preview && s.style.trial.is_some());
        let ctx = egui::Context::default();
        for width in [380., 860., 1480.] {
            let _ = ctx.run(
                egui::RawInput {
                    screen_rect: Some(Rect::from_min_size(pos2(0., 0.), vec2(width, 780.))),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        s.ui(
                            ui,
                            &mut b,
                            &mut settings,
                            &mut Pictures::default(),
                            &mut Changes::default(),
                            true,
                        );
                        assert!(
                            ui.min_rect().right() <= width + 2.,
                            "width {width} {:?}",
                            ui.min_rect()
                        );
                    });
                },
            );
        }
        assert!(s.back());
        assert!(s.style.trial.is_none());
        assert_eq!(settings.common, Preferences::default());
    }
}
