//! Per-book, desktop-only chapter controls. The complete index stays in Document.
use super::super::content::digest;
use super::*;
use chrono::{Local, NaiveDate};
use serde::{Deserialize, Serialize};

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(in crate::pages::books) struct Options {
    plan: Option<Plan>,
    fixes: Vec<Fix>,
}
impl Options {
    pub fn plain(&self) -> bool {
        self.plan.is_none() && self.fixes.is_empty()
    }

    // Keep the same day boundaries as Android. Changing the plan cannot rewind a book.
    fn limit(&self, count: usize, current: usize, day: NaiveDate) -> usize {
        self.plan
            .as_ref()
            .and_then(|p| p.limit(count, current, day))
            .unwrap_or(count)
    }
}

#[derive(Clone, Serialize, Deserialize)]
struct Plan {
    start: String,
    initial: usize,
    daily: usize,
}
impl Plan {
    fn limit(&self, count: usize, current: usize, day: NaiveDate) -> Option<usize> {
        let start = NaiveDate::parse_from_str(self.start.trim(), "%Y-%m-%d").ok()?;
        let days = ((day - start).num_days() + 1).max(0) as usize;
        let available = self
            .initial
            .saturating_add(days.saturating_mul(self.daily.clamp(1, 10000)));
        Some(available.max(current.saturating_add(1)).min(count))
    }
}

#[derive(Clone, Serialize, Deserialize)]
struct Fix {
    page: usize,
    line: usize,
    identity: String,
    text: String,
}
fn identity(doc: &Document, page: usize, line: usize, raw: &str) -> String {
    let chapter = &doc.chapters[page];
    digest(format!("{page}\0{}\0{}\0{line}\0{raw}", chapter.key, chapter.title).as_bytes())
}
fn valid(s: &str) -> bool {
    !s.trim().is_empty() && s.chars().count() <= 900 && !s.contains(['\0', '\r', '\n'])
}

struct Correction {
    page: usize,
    line: usize,
    text: String,
    original: String,
    clear: bool,
}
enum View {
    Pace(Plan),
    Fix(Correction),
}
#[derive(Default)]
pub(super) struct Desk {
    pub limit: usize,
    pub notice: &'static str,
    view: Option<View>,
    originals: HashMap<(usize, usize), String>,
}
impl Desk {
    pub fn open(book: &Book, doc: &mut Document, page: usize) -> Self {
        let mut desk = Self::default();
        let total = doc.chapters.len();
        desk.limit = if illustrated::applies(book) {
            total
        } else {
            book.chapter_tools
                .limit(total, page, Local::now().date_naive())
        };
        if book.web.is_none() && !illustrated::applies(book) {
            for edit in book.chapter_tools.fixes.iter().take(128) {
                let Some(raw) = doc
                    .chapters
                    .get(edit.page)
                    .and_then(|ch| ch.lines.get(edit.line))
                else {
                    continue;
                };
                let key = (edit.page, edit.line);
                if !desk.originals.contains_key(&key)
                    && valid(&edit.text)
                    && identity(doc, edit.page, edit.line, raw) == edit.identity
                {
                    let target = &mut doc.chapters[edit.page].lines[edit.line];
                    desk.originals
                        .insert(key, std::mem::replace(target, edit.text.clone()));
                }
            }
            if desk.originals.len() < book.chapter_tools.fixes.len() {
                desk.notice = "分章或原文已变化，未匹配的校对已保留，未套用到其他段落。";
            }
        }
        desk
    }
    pub fn dismiss(&mut self) -> bool {
        self.view.take().is_some()
    }

    fn correction(&self, doc: &Document, page: usize, line: usize) -> Option<Correction> {
        let text = doc.chapters.get(page)?.lines.get(line)?;
        let original = self.originals.get(&(page, line)).unwrap_or(text);
        Some(Correction {
            page,
            line,
            text: text.clone(),
            original: original.clone(),
            clear: false,
        })
    }

    fn save(
        &mut self,
        doc: &mut Document,
        book: &mut Book,
        c: &Correction,
    ) -> Result<(), &'static str> {
        if book.web.is_some() || illustrated::applies(book) {
            return Err("这里只能校对本机文字书");
        }
        let Some(current) = self.correction(doc, c.page, c.line) else {
            return Err("章节内容有变，请重新打开");
        };
        if c.original != current.original {
            return Err("段落内容已变化，请重新打开");
        }
        if c.clear {
            for ((page, line), raw) in self.originals.drain() {
                if let Some(target) = doc
                    .chapters
                    .get_mut(page)
                    .and_then(|ch| ch.lines.get_mut(line))
                {
                    *target = raw;
                }
            }
            book.chapter_tools.fixes.clear();
            return Ok(());
        }
        let code = identity(doc, c.page, c.line, &c.original);
        let records = &mut book.chapter_tools.fixes;
        let restore = c.text == c.original;
        if !restore {
            if !valid(&c.text) {
                return Err("请输入 1 至 900 字，保留原段落边界");
            }
            let mut total = c.text.len();
            let mut n = 1;
            for entry in records.iter().filter(|f| f.identity != code) {
                total += entry.text.len();
                n += 1;
            }
            if n > 128 || total > 96 * 1024 {
                return Err("每本最多 128 处、合计 96 KiB。请先还原不需要的校对");
            }
        }
        records.retain(|record| record.identity != code);
        let key = (c.page, c.line);
        if restore {
            self.originals.remove(&key);
        } else {
            self.originals.insert(key, c.original.clone());
            records.push(Fix {
                page: c.page,
                line: c.line,
                identity: code,
                text: c.text.clone(),
            });
        }
        doc.chapters[c.page].lines[c.line] = c.text.clone();
        Ok(())
    }
}

impl Session {
    pub(super) fn refresh_limit(&mut self, book: &Book) {
        let n = self.doc.chapters.len();
        let desk = &mut self.chapter_desk;
        let next = if book.chapter_tools.plan.is_none() || illustrated::applies(book) {
            n
        } else {
            book.chapter_tools
                .limit(n, self.page, Local::now().date_naive())
        };
        if next != desk.limit {
            desk.limit = next;
            self.jump_chapter = self.jump_chapter.min(next).max(1);
            self.find = None;
            self.hits.clear();
            self.searched = false;
            self.follow_toc = true;
        }
    }
    fn enter(&mut self, view: View) {
        self.speech.stop();
        self.panel = Panel::Closed;
        self.next_turn = 0;
        self.chapter_desk.notice = "";
        self.chapter_desk.view = Some(view);
    }
    pub(super) fn open_pace(&mut self, book: &Book) {
        let plan = book.chapter_tools.plan.clone().unwrap_or_else(|| Plan {
            start: Local::now().date_naive().to_string(),
            initial: self.page,
            daily: 1,
        });
        self.enter(View::Pace(plan));
    }
    pub(super) fn chapter_actions(&mut self, ui: &mut egui::Ui, book: &Book) {
        let total = self.doc.chapters.len();
        ui.horizontal_wrapped(|ui| {
            if total > 1 {
                let label = if book.chapter_tools.plan.is_some() {
                    format!("模拟阅读  ·  已开放 {} 节", self.chapter_desk.limit)
                } else {
                    "模拟阅读".into()
                };
                if ui.button(label).clicked() {
                    self.open_pace(book);
                }
            }
            let n = self.doc.chapters[self.page].lines.len();
            if n > 0 && book.web.is_none() && ui.button("校对本章").clicked() {
                let line = self
                    .flow
                    .anchor()
                    .map(|x| x.0)
                    .unwrap_or(self.visible_line)
                    .min(n - 1);
                if let Some(fix) = self.chapter_desk.correction(&self.doc, self.page, line) {
                    self.enter(View::Fix(fix));
                }
            }
        });
        ui.add_space(4.);
    }

    pub(super) fn chapter_editor(
        &mut self,
        ui: &mut egui::Ui,
        book: &mut Book,
        dirty: &mut Changes,
    ) -> bool {
        let Some(mut view) = self.chapter_desk.view.take() else {
            return false;
        };
        let mut done = false;
        ui.horizontal_wrapped(|ui| {
            if ui.button("返回阅读").clicked() {
                done = true;
            }
            ui.label(
                RichText::new(match view {
                    View::Pace(_) => "模拟阅读",
                    View::Fix(_) => "校对本章",
                })
                .size(22.)
                .strong(),
            );
            ui.weak(trim_title(&book.title, 24));
        });
        ui.add_space(10.);
        crate::scroll::vertical().auto_shrink([false,false]).show(ui,|ui|{
            ui.set_max_width(ui.available_width().min(850.));
            surface(ui).show(ui,|ui|{
                ui.set_min_width(ui.available_width());
                match &mut view{
                    View::Pace(plan)=>{
                        let n=self.doc.chapters.len();
                        let today=Local::now().date_naive();
                        ui.label(RichText::new("按天开放章节").size(20.).strong());
                        ui.add_space(7.);
                        ui.horizontal_wrapped(|ui|{
                            ui.label("开始日期");
                            ui.add(egui::TextEdit::singleline(&mut plan.start).char_limit(10).hint_text("YYYY-MM-DD").desired_width(130.).margin(egui::Margin::symmetric(10,7)));
                            if ui.button("今天").clicked(){plan.start=today.to_string();}
                        });
                        ui.horizontal_wrapped(|ui|{
                            ui.label("开始前开放");
                            ui.add(egui::DragValue::new(&mut plan.initial).range(0..=n).suffix(" 节"));
                            ui.label("每天再开放");
                            ui.add(egui::DragValue::new(&mut plan.daily).range(1..=n.clamp(1,10000)).suffix(" 节"));
                        });
                        ui.add_space(12.);
                        ui.separator();
                        ui.add_space(8.);
                        let available=plan.limit(n,self.page,today);
                        match available{
                            Some(now)=>{
                                ui.colored_label(accent(ui),RichText::new(format!("今天可读到第 {now} 节　·　全书 {n} 节")).size(18.).strong());
                                if let Some(later)=today.succ_opt().and_then(|d|plan.limit(n,self.page,d)){
                                    ui.label(format!("明天可读到第 {later} 节"));
                                }
                            }
                            None=>{ui.label("请按年-月-日输入有效日期");}
                        }
                        ui.weak("按本地日期计算，开始当天也计入。至少保留当前一节。模拟阅读只调整目录、正文查找和翻页范围。缓存、原书和书签保留，阅读百分比仍按全书计算。");
                        ui.add_space(12.);
                        ui.horizontal_wrapped(|ui|{
                            if available.is_some()&&action(ui,"应用到本书").clicked(){
                                book.chapter_tools.plan=Some(plan.clone());done=true;dirty.dirty=true;
                            }
                            if book.chapter_tools.plan.is_some()&&ui.button("关闭并恢复完整目录").clicked(){
                                book.chapter_tools.plan=None;done=true;dirty.dirty=true;
                            }
                        });
                    }
                    View::Fix(c)=>{
                        if c.page!=self.page{
                            ui.label("阅读位置改变，未写入校对。请返回阅读页后重新选择。");
                            return;
                        }
                        let ch=&self.doc.chapters[c.page];
                        let changed=c.text!=ch.lines[c.line];
                        ui.label(RichText::new(trim_title(&ch.title,32)).strong().size(19.));
                        ui.horizontal_wrapped(|ui|{
                            let mut number=c.line+1;
                            ui.add_enabled_ui(!changed&&!c.clear,|ui|{
                                if ui.add_enabled(number>1,egui::Button::new("上一段")).clicked(){number-=1;}
                                ui.add(egui::DragValue::new(&mut number).range(1..=ch.lines.len()).suffix(" 段"));
                                ui.label(format!("共 {} 段",ch.lines.len()));
                                if ui.add_enabled(number<ch.lines.len(),egui::Button::new("下一段")).clicked(){number+=1;}
                            });
                            if number!=c.line+1{
                                if let Some(new)=self.chapter_desk.correction(&self.doc,self.page,number-1){*c=new;}
                            }
                            if changed&&ui.button("放弃本段草稿").clicked(){c.text=ch.lines[c.line].clone();}
                        });
                        ui.add_space(8.);
                        ui.weak("原段落");
                        ui.label(&c.original);
                        ui.add_space(10.);
                        ui.weak("校对后");
                        ui.add(egui::TextEdit::multiline(&mut c.text).char_limit(900).desired_rows(4).desired_width(f32::INFINITY).margin(egui::Margin::same(10)));
                        ui.weak("只保存在本机。每段最多 900 字，不能插入换行。笔记和已有摘录不改写，返回会放弃未保存的草稿。");
                        ui.add_space(10.);
                        let mut submit=false;
                        ui.horizontal_wrapped(|ui|{
                            if c.clear{
                                ui.strong(format!("还原本书全部 {} 处校对？",book.chapter_tools.fixes.len()));
                                submit=ui.button("确认全部还原").clicked();
                                if ui.button("取消").clicked(){c.clear=false;}
                            }else{
                                submit=action(ui,"保存并返回").clicked();
                                if ui.button("填入原文").clicked(){c.text=c.original.clone();}
                                if !book.chapter_tools.fixes.is_empty()&&ui.button("还原全部…").clicked(){c.clear=true;}
                            }
                        });
                        if submit{
                            match self.chapter_desk.save(&mut self.doc,book,c){
                                Ok(())=>{
                                    self.hits.clear();self.find=None;self.searched=false;
                                    self.show_page(c.page,self.fraction);
                                    self.jump=Some(c.line);
                                    dirty.dirty=true;done=true;
                                }
                                Err(e)=>self.chapter_desk.notice=e,
                            }
                        }
                    }
                }
                if !self.chapter_desk.notice.is_empty(){ui.label(self.chapter_desk.notice);}
            });
        });
        if done {
            self.chapter_desk.notice = "";
            self.refresh_limit(book);
        } else {
            self.chapter_desk.view = Some(view);
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    pub(super) fn sample(count: usize) -> (Book, Document) {
        let src=(1..=count).map(|i|format!("第{i}章 远山来信\n船从小港出发，慢慢绕过岸边的礁石。\n湖上有微分，远处渐渐传来钟声。\n这一天的行程仍有很远。")).collect::<Vec<_>>().join("\n");
        let doc = crate::pages::books::content::parse(src.as_bytes(), "txt").unwrap();
        let book = Book {
            id: "b".repeat(32),
            title: "小港航行记".into(),
            kind: "TXT".into(),
            ext: "txt".into(),
            ..Default::default()
        };
        (book, doc)
    }
    #[test]
    fn calendar_days_do_not_shorten_current_position_or_book() {
        let mut plan = Plan {
            start: "2024-02-28".into(),
            initial: 1,
            daily: 2,
        };
        for (date, expected) in [
            ("2024-02-27", 1),
            ("2024-02-28", 3),
            ("2024-03-01", 7),
            ("2024-03-08", 10),
        ] {
            assert_eq!(plan.limit(10, 0, date.parse().unwrap()), Some(expected));
        }
        assert_eq!(plan.limit(10, 7, "2024-02-28".parse().unwrap()), Some(8));
        plan.start = "2024-02-31".into();
        assert_eq!(plan.limit(10, 0, "2024-03-01".parse().unwrap()), None);
    }
    #[test]
    fn limit_applies_to_turn_search_and_marks_but_not_content_and_sync() {
        let (mut book, doc) = sample(9);
        assert_eq!(doc.chapters.len(), 9);
        book.chapter_tools.plan = Some(Plan {
            start: Local::now().date_naive().to_string(),
            initial: 0,
            daily: 2,
        });
        let mut session = Session::open(&book, doc);
        session.query = "钟声".into();
        session.search();
        assert_eq!(session.hits.len(), 2);
        session.show_page(1, 1.);
        assert!(!session.turn(1, 600.));
        let mut mark = Bookmark::default();
        mark.position.page = 7;
        mark.position.anchor = Some((2, 0));
        session.go_to_bookmark(&book, &mark);
        assert_eq!(session.page, 1);
        assert!(session.jump.is_none());
        assert_eq!(session.doc.chapters.len(), 9);
        book.position = mark.position;
        session.remote(&book);
        session.refresh_limit(&book);
        assert_eq!(session.page, 7);
        assert_eq!(session.chapter_desk.limit, 8);
        book.chapter_tools.plan = None;
        session.refresh_limit(&book);
        session.search();
        assert_eq!(session.hits.len(), 9);
    }
    #[test]
    fn local_correction_follows_identical_source_only_and_can_be_restored() {
        let (mut book, mut doc) = sample(3);
        let mut desk = Desk::open(&book, &mut doc, 0);
        let mut c = desk.correction(&doc, 0, 1).unwrap();
        c.text = c.original.replace("微分", "微风");
        desk.save(&mut doc, &mut book, &c).unwrap();
        assert_eq!(book.chapter_tools.fixes.len(), 1);
        assert!(doc.chapters[0].lines[1].contains("微风"));
        assert!(doc.chapters[1].lines[1].contains("微分"));
        let mut book: Book = serde_json::from_slice(&serde_json::to_vec(&book).unwrap()).unwrap();
        let mut changed = sample(3).1;
        changed.chapters[0].lines[1] = "新版原文".into();
        let other = Desk::open(&book, &mut changed, 0);
        assert_eq!(changed.chapters[0].lines[1], "新版原文");
        assert!(!other.notice.is_empty());
        let mut restored = sample(3).1;
        let mut loaded = Desk::open(&book, &mut restored, 0);
        assert_eq!(restored.chapters[0].lines[1], c.text);
        c.text = "不应\n换行".into();
        assert!(loaded.save(&mut restored, &mut book, &c).is_err());
        c.text = c.original.clone();
        loaded.save(&mut restored, &mut book, &c).unwrap();
        assert_eq!(restored.chapters[0].lines[1], c.original);
        assert!(book.chapter_tools.plain());
        assert!(serde_json::to_value(book)
            .unwrap()
            .get("chapter_tools")
            .is_none());
    }
}
