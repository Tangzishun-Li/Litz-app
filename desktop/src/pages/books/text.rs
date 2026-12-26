//! TXT / Markdown are always re-indexed from the verified local original.
mod editor;
use super::{
    content::{decode, split_lines, Chapter, Document, CHAPTER_LIMIT, LINE_LIMIT, TEXT_LIMIT},
    runtime::Cancel,
    state::{Book, Position},
};
pub(super) use editor::{Action, Editor};
use encoding_rs::{BIG5, GB18030, UTF_16BE, UTF_16LE, UTF_8};
use regex::{Regex, RegexBuilder};
use serde::{Deserialize, Serialize};
use std::sync::{Arc, OnceLock};

type Result<T> = std::result::Result<T, String>;
const CODECS: [&str; 6] = [
    "自动识别",
    "UTF-8",
    "GB18030",
    "Big5",
    "UTF-16 LE",
    "UTF-16 BE",
];
const MODES: [&str; 4] = ["自动分章", "仅按长度", "Markdown 标题", "自定义正则"];

pub(super) fn applies(ext: &str) -> bool {
    matches!(ext, "txt" | "md" | "markdown")
}

#[derive(Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Profile {
    encoding: usize,
    mode: usize,
    pattern: String,
    // Zero keeps the existing 28,000 byte split on a paragraph boundary.
    kb: usize,
    find: String,
    replace: String,
}

#[derive(Default)]
pub(super) struct Index {
    pub raw: Option<Arc<Vec<u8>>>,
    chapters: Vec<Source>,
    count: usize,
    warning: bool,
}

// Ordinals in the original are stable across heading and length changes.
// A heading consumes one original line even though it isn't repeated in the body.
struct Source {
    start: u32,
    heading: bool,
    lines: Vec<u32>,
}

impl Profile {
    pub fn plain(&self) -> bool {
        self == &Self::default()
    }

    fn decode(&self, raw: &[u8]) -> Result<String> {
        let codec = match self.encoding {
            0 => {
                if let Ok(text) = decode(raw) {
                    return Ok(text);
                }
                // A BOM-less UTF-16 file with ASCII line endings can still be imported.
                let hints = raw.chunks_exact(2).take(65536);
                let (le, be) = hints.fold((0, 0), |(le, be), c| {
                    (
                        le + usize::from(matches!(c, [10 | 13, 0])),
                        be + usize::from(matches!(c, [0, 10 | 13])),
                    )
                });
                if le > be {
                    UTF_16LE
                } else if be > le {
                    UTF_16BE
                } else {
                    BIG5
                }
            }
            1 => UTF_8,
            2 => GB18030,
            3 => BIG5,
            4 => UTF_16LE,
            5 => UTF_16BE,
            _ => return Err("请重新选择文字编码".into()),
        };
        let s = codec
            .decode_without_bom_handling_and_without_replacement(raw)
            .ok_or("这份文件无法按所选编码完整解读，请换一种编码")?;
        if s.contains(['\0', '\u{fffe}']) || s.len() > 2 * TEXT_LIMIT {
            return Err("无法按此编码阅读，请尝试其他编码".into());
        }
        Ok(s.trim_start_matches('\u{feff}').to_owned())
    }
    pub fn open(&self, bytes: Vec<u8>, ext: &str, cancel: &Cancel) -> Result<Document> {
        let mut doc = match self.parse(&bytes, ext, cancel) {
            Ok(doc) => doc,
            Err(_) if !self.plain() => {
                cancel.check()?;
                let mut original = Self::default().parse(&bytes, ext, cancel)?;
                original.text.warning = true;
                original
            }
            Err(e) => return Err(e),
        };
        doc.text.raw = Some(Arc::new(bytes));
        Ok(doc)
    }
    pub fn parse(&self, raw: &[u8], ext: &str, cancel: &Cancel) -> Result<Document> {
        if raw.len() > TEXT_LIMIT {
            return Err("文本超过 24 MiB，请分卷导入".into());
        }
        cancel.check()?;
        let src = self.decode(raw)?;
        self.divide(&src, ext != "txt", cancel)
    }

    fn heading_rule(&self) -> Result<Option<Regex>> {
        if self.mode >= MODES.len()
            || self.kb > 256
            || self.pattern.chars().count() > 256
            || self.find.chars().count() > 96
            || self.replace.chars().count() > 96
            || [&self.find, &self.replace]
                .iter()
                .any(|s| s.contains(['\0', '\r', '\n']))
        {
            return Err("文字规则超出范围，请恢复默认设置".into());
        }
        if self.mode != 3 {
            return Ok(None);
        }
        let expr = self.pattern.trim();
        if expr.is_empty() {
            return Err("请输入能匹配章节标题的规则".into());
        }
        let rx = RegexBuilder::new(expr)
            .size_limit(512 * 1024)
            .dfa_size_limit(512 * 1024)
            .build()
            .map_err(|_| "正则表达式无效或太复杂，请精简规则")?;
        if rx.is_match("") {
            return Err("规则不能匹配空行".into());
        }
        Ok(Some(rx))
    }

    pub fn divide(&self, src: &str, markdown: bool, cancel: &Cancel) -> Result<Document> {
        static HEAD: OnceLock<Regex> = OnceLock::new();
        let heading = HEAD.get_or_init(|| Regex::new(
            r"(?i)^(?:第\s*[〇零一二三四五六七八九十百千万两\dIVXLCDM]+\s*[章回集卷节篇部话幕]|卷[一二三四五六七八九十\d]+|chapter\s+[0-9IVXLCDM]+\b|序章|序言|终章|前言|楔子|后记|尾声)"
        ).unwrap());
        let rule = self.heading_rule()?;
        let mut doc = Document::default();
        let (mut lines, mut bytes, mut total) = (0, 0, 0usize);
        let threshold = if self.kb == 0 { 28000 } else { self.kb * 1000 };
        for (i, s) in src
            .split(['\r', '\n'])
            .map(str::trim)
            .filter(|line| !line.is_empty())
            .enumerate()
        {
            if i % 256 == 0 {
                cancel.check()?;
            }
            let md = s.starts_with('#') && s.trim_start_matches('#').starts_with(' ');
            let is_heading = s.chars().take(90).count() < 90
                && match self.mode {
                    0 => heading.is_match(s) || markdown && md,
                    2 => md,
                    3 => rule.as_ref().is_some_and(|r| r.is_match(s)),
                    _ => false,
                };
            if doc.chapters.is_empty() || is_heading || bytes >= threshold {
                let n = doc.chapters.len();
                if n >= CHAPTER_LIMIT {
                    return Err("章节太多，请拆分文件或增大单章长度".into());
                }
                let title = if is_heading {
                    s.trim_start_matches('#').trim().to_owned()
                } else if n == 0 {
                    "正文".into()
                } else {
                    format!("第 {} 节", n + 1)
                };
                doc.chapters.push(Chapter {
                    key: format!("part-{n}"),
                    title,
                    ..Default::default()
                });
                doc.text.chapters.push(Source {
                    start: i as u32,
                    heading: is_heading,
                    lines: vec![],
                });
                bytes = 0;
                if is_heading {
                    continue;
                }
            }
            bytes += s.len();
            // Replacement is literal, after classification. Bound growth before allocating.
            let changed;
            let shown = if self.find.is_empty() {
                s
            } else {
                let hits = s.matches(&self.find).count();
                doc.text.count += hits;
                let len = s.len() - hits * self.find.len() + hits * self.replace.len();
                if total + len > 2 * TEXT_LIMIT {
                    return Err("替换后正文过长，请缩短替换内容".into());
                }
                changed = s.replace(&self.find, &self.replace);
                &changed
            };
            total += shown.len();
            let mut parts = split_lines(shown);
            lines += parts.len();
            if lines > LINE_LIMIT {
                return Err("段落太多，请拆分文件".into());
            }
            doc.text
                .chapters
                .last_mut()
                .unwrap()
                .lines
                .extend(std::iter::repeat_n(i as u32, parts.len()));
            doc.chapters.last_mut().unwrap().lines.append(&mut parts);
        }
        if doc.chapters.is_empty() || lines == 0 && !doc.text.chapters.iter().any(|c| c.heading) {
            return Err("没有可阅读的正文，请调整规则".into());
        }
        Ok(doc)
    }
}

// Prefer the same segment of a long paragraph, then the next remaining paragraph.
fn relocate(id: &str, kind: &str, old: &Document, new: &Document, p: &mut Position) {
    let (page, ratio) = p.resolve(id, kind, old);
    let Some(section) = old.text.chapters.get(page) else {
        return;
    };
    let line = p
        .anchor
        .map_or((ratio * section.lines.len() as f32) as usize, |x| x.0)
        .min(section.lines.len().saturating_sub(1));
    let source = section.lines.get(line).copied().unwrap_or(section.start);
    let segment = line.saturating_sub(section.lines.partition_point(|v| *v < source));
    let page_new = if p.finished {
        new.chapters.len() - 1
    } else {
        new.text
            .chapters
            .partition_point(|s| s.start <= source)
            .saturating_sub(1)
    };
    let rows = &new.text.chapters[page_new].lines;
    let first = rows.partition_point(|x| *x < source);
    let last = rows.partition_point(|x| *x <= source);
    let target = if first == last {
        first.min(rows.len().saturating_sub(1))
    } else {
        (first + segment).min(last - 1)
    };
    let fraction = target as f32 / rows.len().max(1) as f32;
    let mut pos = Position::at_page(id, kind, new, page_new, fraction, p.at);
    if p.finished {
        pos.finished = true;
        pos.ratio = 1.;
        pos.percent = 100;
    } else if let Some(text) = new.chapters[page_new].lines.get(target) {
        let keep = old.chapters[page].lines.get(line) == Some(text);
        let byte = p
            .anchor
            .filter(|(_, b)| keep && text.is_char_boundary(*b))
            .map_or(0, |v| v.1);
        pos.anchor = Some((target, byte));
    }
    *p = pos;
}

fn apply(book: &mut Book, old: &Document, new: &Document, profile: Profile) {
    relocate(&book.id, &book.kind, old, new, &mut book.position);
    for m in &mut book.marks {
        let automatic = old
            .chapters
            .get(m.position.page)
            .is_some_and(|s| s.title == m.title);
        relocate(&book.id, &book.kind, old, new, &mut m.position);
        if automatic {
            m.title = new.chapters[m.position.page].title.clone();
        }
    }
    book.text = profile;
}

#[cfg(test)]
mod tests {
    use super::super::state::Bookmark;
    use super::*;
    const SAMPLE: &str = "第一章 入港\n钟声\n第二章 离港\n看潮水\n最后一行";
    #[test]
    fn apply_and_reset_keep_excerpt_and_paragraph() {
        let start = Profile::default()
            .open(SAMPLE.as_bytes().to_vec(), "txt", &Cancel::default())
            .unwrap();
        let mut book = Book {
            id: "c".repeat(32),
            kind: "TXT".into(),
            ext: "txt".into(),
            ..Default::default()
        };
        let mut at = Position::at_page(&book.id, "TXT", &start, 1, 0.5, 42);
        at.anchor = Some((1, 3));
        book.position = at.clone();
        book.marks.push(Bookmark {
            position: at,
            excerpt: "最后一行".into(),
            title: "第二章 离港".into(),
            note: "批注".into(),
            ..Default::default()
        });
        let mode = Profile {
            mode: 1,
            find: "潮水".into(),
            replace: "波浪".into(),
            ..Default::default()
        };
        let doc = mode
            .parse(SAMPLE.as_bytes(), "txt", &Default::default())
            .unwrap();
        assert_eq!(doc.text.count, 1);
        assert_eq!(doc.chapters[0].lines[3], "看波浪");
        assert_eq!(book.position.page, 1);
        apply(&mut book, &start, &doc, mode);
        assert_eq!(book.marks[0].position.anchor, Some((4, 3)));
        assert_eq!(book.position.page, 0);
        assert_eq!(book.position.at, 42);
        let mut saved: Book = serde_json::from_str(&serde_json::to_string(&book).unwrap()).unwrap();
        let copy = saved
            .text
            .open(SAMPLE.as_bytes().to_vec(), "txt", &Default::default())
            .unwrap();
        assert_eq!(copy.chapters.len(), 1);
        assert_eq!(
            copy.text.raw.as_ref().unwrap().as_slice(),
            SAMPLE.as_bytes()
        );
        apply(&mut saved, &copy, &start, Profile::default());
        assert!(saved.text.plain());
        assert_eq!(saved.position.anchor, Some((1, 3)));
        assert_eq!(saved.marks[0].position.page, 1);
        assert_eq!(saved.marks[0].note, "批注");
        assert_eq!(saved.marks[0].excerpt, "最后一行");
        assert_eq!(saved.marks[0].title, "第二章 离港");
        assert_eq!(
            editor::selection(&start, 2, 2).unwrap(),
            "第二章 离港\n看潮水\n最后一行\n\n"
        );
        assert!(editor::selection(&start, 0, 3).is_err());
    }
    #[test]
    fn strict_decoding_rules_and_growth_limits() {
        let c = Cancel::default();
        let utf: Vec<_> = SAMPLE.encode_utf16().flat_map(u16::to_le_bytes).collect();
        assert_eq!(
            Profile::default()
                .parse(&utf, "txt", &c)
                .unwrap()
                .chapters
                .len(),
            2
        );
        let mut p = Profile {
            encoding: 4,
            ..Default::default()
        };
        assert_eq!(
            p.parse(&utf, "txt", &c).unwrap().chapters[0].title,
            "第一章 入港"
        );
        p.encoding = 1;
        assert!(p.parse(&utf, "txt", &c).is_err());
        p.encoding = 3;
        assert_eq!(p.decode(&BIG5.encode("臺灣").0).unwrap(), "臺灣");
        p.encoding = 0;
        p.mode = 3;
        p.pattern = "^场景".into();
        let doc = p
            .parse("场景一\n甲\n场景二\n乙".as_bytes(), "txt", &c)
            .unwrap();
        assert_eq!(doc.chapters[1].lines, ["乙"]);
        p.pattern = "[".into();
        assert!(p.parse(SAMPLE.as_bytes(), "txt", &c).is_err());
        assert!(
            p.open(SAMPLE.as_bytes().to_vec(), "txt", &c)
                .unwrap()
                .text
                .warning
        );
        p.pattern = ".*".into();
        assert!(p.parse(SAMPLE.as_bytes(), "txt", &c).is_err());
        p.mode = 1;
        p.kb = 1;
        let lines = "甲".repeat(400) + "\n乙";
        assert_eq!(
            p.parse(lines.as_bytes(), "txt", &c).unwrap().chapters.len(),
            2
        );
        p.find = "x".into();
        p.replace = "字".repeat(96);
        assert!(p.parse(&vec![b'x'; 200_000], "txt", &c).is_err());
    }
    #[test]
    fn export_rejoins_long_lines_and_removes_synthetic_headings() {
        let raw = "# 城市\n".to_string() + &"风".repeat(902) + "\n\n## 另一座\n到达";
        let doc = Profile::default()
            .parse(raw.as_bytes(), "md", &Default::default())
            .unwrap();
        assert_eq!(
            editor::selection(&doc, 1, 1).unwrap(),
            format!("城市\n{}\n\n", "风".repeat(902))
        );
        assert_eq!(editor::selection(&doc, 2, 2).unwrap(), "另一座\n到达\n\n");
        let doc = Profile::default()
            .parse(b"line", "txt", &Default::default())
            .unwrap();
        assert_eq!(editor::selection(&doc, 1, 1).unwrap(), "line\n\n");
    }
}
