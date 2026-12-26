use super::markup;
use encoding_rs::{GB18030, UTF_16BE, UTF_16LE};
use quick_xml::{
    events::{BytesStart, Event},
    Reader,
};
use regex::Regex;
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::io::{Cursor, Read};
use std::path::Path;
use std::sync::OnceLock;
use zip::ZipArchive;

pub(super) const EXTENSIONS: &[&str] = &[
    "epub", "pdf", "txt", "md", "markdown", "html", "htm", "cbz", "zip", "fb2",
];
const MIB: usize = 1024 * 1024;
pub(super) const FILE_LIMIT: usize = 128 * MIB;
const TEXT_LIMIT: usize = 24 * MIB;
const CHAPTER_LIMIT: usize = 12_000;
const LINE_LIMIT: usize = 650_000;

type Archive<'a> = ZipArchive<Cursor<&'a [u8]>>;
type Result<T> = std::result::Result<T, String>;

#[derive(Default, Clone)]
pub(super) struct Chapter {
    pub key: String,
    pub title: String,
    pub lines: Vec<String>,
    /// Archive-relative picture, placed before the line at this index.
    pub pictures: Vec<(usize, String, String)>,
}

#[derive(Default)]
pub(super) struct Document {
    pub archive: Option<std::sync::Arc<Vec<u8>>>,
    pub pdf: Option<super::pdf::Pages>,
    pub title: String,
    pub author: String,
    pub chapters: Vec<Chapter>,
    pub cover: Option<String>,
}

pub(crate) fn digest(raw: &[u8]) -> String {
    hex::encode(Sha256::digest(raw))
}

pub(crate) fn read_binary(path: &Path, limit: usize) -> Result<Vec<u8>> {
    let file = std::fs::File::open(path).map_err(|_| "文件打不开，请检查文件权限或位置")?;
    if !file
        .metadata()
        .is_ok_and(|m| m.is_file() && m.len() <= limit as u64)
    {
        return Err(format!("请选择不超过 {} MiB 的普通文件", limit / MIB));
    }
    capped(file, limit)
}

fn capped(stream: impl Read, limit: usize) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    stream
        .take(limit as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "文件损坏或读取失败")?;
    if bytes.len() > limit {
        return Err("解压后的内容过大，请换一本体积更小的书".into());
    }
    Ok(bytes)
}

pub(crate) fn decode(raw: &[u8]) -> Result<String> {
    let text = if let Some(content) = raw.strip_prefix(&[0xff, 0xfe]) {
        UTF_16LE.decode_without_bom_handling_and_without_replacement(content)
    } else if let Some(content) = raw.strip_prefix(&[0xfe, 0xff]) {
        UTF_16BE.decode_without_bom_handling_and_without_replacement(content)
    } else if let Ok(s) = std::str::from_utf8(raw) {
        Some(s.trim_start_matches('\u{feff}').into())
    } else {
        GB18030.decode_without_bom_handling_and_without_replacement(raw)
    }
    .ok_or("暂时无法识别编码，建议转换成 UTF-8")?;
    if text.contains('\0') || text.len() > TEXT_LIMIT * 2 {
        return Err("不是可阅读的文本或内容过长".into());
    }
    Ok(text.into_owned())
}

pub(super) fn split_lines(text: &str) -> Vec<String> {
    let mut rest = text.trim();
    let mut out = Vec::new();
    while !rest.is_empty() {
        let end = rest.char_indices().nth(900).map_or(rest.len(), |(i, _)| i);
        out.push(rest[..end].to_owned());
        rest = &rest[end..];
    }
    out
}

fn plain_chapters(src: &str, markdown: bool) -> Result<Vec<Chapter>> {
    static HEAD: OnceLock<Regex> = OnceLock::new();
    let heading = HEAD.get_or_init(|| Regex::new(
        r"(?i)^(?:第\s*[〇零一二三四五六七八九十百千万两\dIVXLCDM]+\s*[章回集卷节篇部话幕]|卷[一二三四五六七八九十\d]+|chapter\s+[0-9IVXLCDM]+\b|序章|序言|终章|前言|楔子|后记|尾声)"
    ).unwrap());
    let mut chapters = Vec::<Chapter>::new();
    let mut n = 0;
    let mut bytes = 0;
    for s in src
        .split(['\r', '\n'])
        .map(str::trim)
        .filter(|line| !line.is_empty())
    {
        let is_heading = s.chars().take(90).count() < 90
            && (heading.is_match(s)
                || markdown && s.starts_with('#') && s.trim_start_matches('#').starts_with(' '));
        if chapters.is_empty() || is_heading || bytes >= 28_000 {
            if chapters.len() >= CHAPTER_LIMIT {
                return Err("章节太多，请拆分文件".into());
            }
            let title = if is_heading {
                s.trim_start_matches('#').trim().to_owned()
            } else if chapters.is_empty() {
                "正文".into()
            } else {
                format!("第 {} 节", chapters.len() + 1)
            };
            let key = format!("part-{}", chapters.len());
            chapters.push(Chapter {
                key,
                title,
                ..Default::default()
            });
            bytes = 0;
            if is_heading {
                continue;
            }
        }
        let mut lines = split_lines(s);
        n += lines.len();
        if n > LINE_LIMIT {
            return Err("段落太多，请拆分文件".into());
        }
        bytes += s.len();
        chapters.last_mut().unwrap().lines.append(&mut lines);
    }
    Ok(chapters)
}

pub(super) fn supported_image(name: &str) -> bool {
    matches!(
        name.rsplit('.')
            .next()
            .unwrap_or("")
            .to_ascii_lowercase()
            .as_str(),
        "jpg" | "jpeg" | "png" | "gif" | "webp"
    )
}

// Paths in ZIP members always stay in memory. Never extract archive paths to disk.
fn member(base: &str, href: &str) -> Option<String> {
    let path = href.split(['?', '#']).next()?;
    if path.is_empty() || path.len() > 1024 {
        return None;
    }
    let mut decoded = Vec::with_capacity(path.len());
    let mut bytes = path.bytes();
    while let Some(b) = bytes.next() {
        if b == b'%' {
            let h = (bytes.next()? as char).to_digit(16)?;
            let l = (bytes.next()? as char).to_digit(16)?;
            decoded.push((h * 16 + l) as u8);
        } else {
            decoded.push(b);
        }
    }
    let path = String::from_utf8(decoded).ok()?;
    if path.starts_with('/') || path.contains(['\\', ':']) || path.chars().any(char::is_control) {
        return None;
    }
    let mut parts = base.split('/').collect::<Vec<_>>();
    parts.pop();
    for s in path.split('/') {
        match s {
            "." | "" => {}
            ".." => {
                parts.pop()?;
            }
            _ => parts.push(s),
        }
    }
    let key = parts.join("/");
    (!key.is_empty() && key.len() <= 1024).then_some(key)
}

fn archive(bytes: &[u8]) -> Result<Archive<'_>> {
    let zip =
        ZipArchive::new(Cursor::new(bytes)).map_err(|_| "无法打开压缩包，可能已加密或已损坏")?;
    if zip.len() > 24_000 {
        return Err("压缩包中的文件数量过多".into());
    }
    Ok(zip)
}

fn entry(zip: &mut Archive<'_>, key: &str, limit: usize) -> Result<Vec<u8>> {
    let f = zip
        .by_name(key)
        .map_err(|_| "书内文件缺失或不支持当前加密格式")?;
    if f.is_dir() || f.size() > limit as u64 {
        return Err("书内文件过大或类型有误".into());
    }
    capped(f, limit)
}

pub(super) fn picture(bytes: &[u8], key: &str) -> Result<Vec<u8>> {
    if !supported_image(key) || key.len() > 1024 {
        return Err("不支持的图片格式".into());
    }
    let mut zip = archive(bytes)?;
    let item = zip.by_name(key).map_err(|_| "找不到图片")?;
    if item.size() > (16 * MIB) as u64 {
        return Err("图片过大".into());
    }
    capped(item, 16 * MIB)
}

pub(super) fn natural(s: &str) -> String {
    static DIGITS: OnceLock<Regex> = OnceLock::new();
    let rx = DIGITS.get_or_init(|| Regex::new("[0-9]+").unwrap());
    rx.replace_all(&s.to_lowercase(), |n: &regex::Captures<'_>| {
        format!("{:0>12}", &n[0])
    })
    .into_owned()
}

fn comic(bytes: &[u8]) -> Result<Document> {
    let zip = archive(bytes)?;
    let mut names: Vec<_> = zip
        .file_names()
        .filter(|s| {
            s.len() <= 1024
                && supported_image(s)
                && !s.starts_with("__MACOSX/")
                && !s.split('/').any(|piece| piece.starts_with('.'))
        })
        .map(ToOwned::to_owned)
        .collect();
    if names.len() > CHAPTER_LIMIT {
        return Err("漫画页数过多".into());
    }
    names.sort_by_cached_key(|s| natural(s));
    let chapters = names
        .iter()
        .enumerate()
        .map(|(i, key)| Chapter {
            key: key.clone(),
            title: format!("第 {} 页", i + 1),
            lines: vec![],
            pictures: vec![(0, key.clone(), String::new())],
        })
        .collect();
    Ok(Document {
        cover: names.first().cloned(),
        chapters,
        ..Default::default()
    })
}

fn attr(e: &BytesStart<'_>, name: &[u8]) -> Option<String> {
    let a = e
        .attributes()
        .flatten()
        .find(|a| a.key.local_name().as_ref() == name)?;
    a.unescape_value().ok().map(|s| s.into_owned())
}

fn package_file(src: &str) -> Result<String> {
    let mut reader = Reader::from_str(src);
    loop {
        match reader.read_event() {
            Ok(Event::Empty(e) | Event::Start(e)) if e.local_name().as_ref() == b"rootfile" => {
                if let Some(file) = attr(&e, b"full-path").and_then(|s| member("", &s)) {
                    return Ok(file);
                }
            }
            Err(_) | Ok(Event::Eof) => break,
            _ => {}
        }
    }
    Err("无法识别 EPUB 书目".into())
}

fn epub(bytes: &[u8]) -> Result<Document> {
    let mut zip = archive(bytes)?;
    let root = package_file(&decode(&entry(&mut zip, "META-INF/container.xml", MIB)?)?)?;
    let opf = decode(&entry(&mut zip, &root, 2 * MIB)?)?;
    let mut reader = Reader::from_str(&opf);
    let mut doc = Document::default();
    let mut files = HashMap::new();
    let mut order = Vec::new();
    let mut cover_id = String::new();
    let mut tag = Vec::new();
    loop {
        match reader.read_event() {
            Ok(Event::Empty(e) | Event::Start(e)) => {
                tag = e.local_name().as_ref().to_vec();
                match tag.as_slice() {
                    b"item" => {
                        if let (Some(id), Some(path)) = (
                            attr(&e, b"id"),
                            attr(&e, b"href").and_then(|s| member(&root, &s)),
                        ) {
                            if attr(&e, b"properties")
                                .is_some_and(|s| s.split_whitespace().any(|p| p == "cover-image"))
                            {
                                doc.cover = Some(path.clone());
                            }
                            files.insert(id, path);
                        }
                    }
                    b"meta" if attr(&e, b"name").as_deref() == Some("cover") => {
                        cover_id = attr(&e, b"content").unwrap_or_default();
                    }
                    b"itemref" => {
                        if let Some(key) = attr(&e, b"idref") {
                            if order.len() >= CHAPTER_LIMIT {
                                return Err("章节数量超过限制".into());
                            }
                            order.push(key);
                        }
                    }
                    _ => {}
                }
            }
            Ok(Event::Text(t)) => {
                if let Ok(s) = t.unescape() {
                    match tag.as_slice() {
                        b"title" if doc.title.is_empty() => {
                            doc.title = s.trim().chars().take(180).collect()
                        }
                        b"creator" if doc.author.is_empty() => {
                            doc.author = s.trim().chars().take(120).collect()
                        }
                        _ => {}
                    }
                }
            }
            Ok(Event::End(_)) => tag.clear(),
            Ok(Event::Eof) => break,
            Err(_) => return Err("EPUB 书目损坏".into()),
            _ => {}
        }
    }
    if doc.cover.is_none() {
        doc.cover = files.get(&cover_id).cloned();
    }
    let mut left = 48 * MIB;
    let mut rows = 0;
    for id in order {
        let key = files
            .get(&id)
            .ok_or("EPUB 目录指向不存在的章节")?
            .to_owned();
        let raw = entry(&mut zip, &key, left.min(4 * MIB))?;
        left -= raw.len();
        let text = markup::parse(&decode(&raw)?, false);
        let mut chapter = Chapter {
            key: key.clone(),
            title: text.title,
            ..Default::default()
        };
        if chapter.title.is_empty() {
            chapter.title = format!("第 {} 节", doc.chapters.len() + 1);
        }
        let mut pictures = text.pictures.into_iter().peekable();
        for (i, line) in text
            .lines
            .iter()
            .map(Some)
            .chain(std::iter::once(None))
            .enumerate()
        {
            while pictures.peek().is_some_and(|p| p.0 == i) {
                let (_, src, alt) = pictures.next().unwrap();
                if let Some(path) = member(&key, &src).filter(|p| supported_image(p)) {
                    if doc.cover.is_none() && doc.chapters.is_empty() {
                        doc.cover = Some(path.clone());
                    }
                    chapter.pictures.push((chapter.lines.len(), path, alt));
                }
            }
            if let Some(s) = line {
                if i == 0 && s == &chapter.title {
                    continue;
                }
                chapter.lines.append(&mut split_lines(s));
            }
        }
        rows += chapter.lines.len();
        if rows > LINE_LIMIT {
            return Err("段落太多，请拆分文件".into());
        }
        doc.chapters.push(chapter);
    }
    Ok(doc)
}

pub(super) fn parse(raw: &[u8], ext: &str) -> Result<Document> {
    let result = match ext {
        "epub" => epub(raw)?,
        "pdf" => super::pdf::open(raw)?,
        "cbz" | "zip" => comic(raw)?,
        "txt" | "md" | "markdown" => {
            if raw.len() > TEXT_LIMIT {
                return Err("文本超过 24 MiB，请分卷导入".into());
            }
            Document {
                chapters: plain_chapters(&decode(raw)?, ext != "txt")?,
                ..Default::default()
            }
        }
        "html" | "htm" | "fb2" => {
            if raw.len() > 8 * MIB {
                return Err("文件超过 8 MiB，无法显示".into());
            }
            let t = markup::parse(&decode(raw)?, false);
            Document {
                title: t.title.clone(),
                chapters: plain_chapters(&t.plain(), false)?,
                ..Default::default()
            }
        }
        _ => return Err("此版本暂不支持该格式".into()),
    };
    if result.chapters.is_empty() {
        return Err("文件中没有可阅读的章节".into());
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    pub(super) fn packed(entries: &[(&str, &str)]) -> Vec<u8> {
        let mut out = Cursor::new(Vec::new());
        let mut w = zip::ZipWriter::new(&mut out);
        for (name, body) in entries {
            w.start_file(*name, zip::write::SimpleFileOptions::default())
                .unwrap();
            w.write_all(body.as_bytes()).unwrap();
        }
        w.finish().unwrap();
        out.into_inner()
    }
    #[test]
    fn epub_obeys_spine_and_only_opens_in_archive_references() {
        let bytes = packed(&[
            (
                "META-INF/container.xml",
                r#"<container><rootfiles><rootfile full-path="OPS/pkg.opf"/></rootfiles></container>"#,
            ),
            (
                "OPS/pkg.opf",
                r#"<package xmlns:dc="urn:example"><metadata><dc:title>松树 &amp; 白云</dc:title><dc:creator>山</dc:creator></metadata>
              <manifest><item id="a" href="第一章.xhtml"/><item id="b" href="part%202.xhtml"/></manifest>
              <spine><itemref idref="b"/><itemref idref="a"/></spine></package>"#,
            ),
            ("OPS/第一章.xhtml", "<body><h1>终章</h1><p>最后</p></body>"),
            (
                "OPS/part 2.xhtml",
                r#"<h2>开篇</h2><img src="../img/1.png"><img src="https://example.invalid/a.png"><p>开始</p>"#,
            ),
        ]);
        let d = parse(&bytes, "epub").unwrap();
        assert_eq!(d.title, "松树 & 白云");
        assert_eq!(d.author, "山");
        assert_eq!(d.chapters.len(), 2);
        assert_eq!(d.chapters[0].title, "开篇");
        assert_eq!(d.chapters[0].pictures.len(), 1);
        assert_eq!(d.chapters[0].pictures[0].1, "img/1.png");
        assert_eq!(d.chapters[1].lines, ["最后"]);
        assert!(member("OPS/a", "../../secret").is_none());
        assert!(member("OPS/a", "%2e%2e/%2e%2e/photo.png").is_none());
        assert!(member("OPS/a", "file:///root").is_none());
        assert!(member("OPS/a", "https://example.invalid/").is_none());
    }
    #[test]
    fn splits_legacy_text_and_multibyte_exactly() {
        let (raw, _, _) = GB18030.encode("序章\r\n她说。\r\n第2章 海\n花");
        let d = parse(&raw, "txt").unwrap();
        assert_eq!(d.chapters.len(), 2);
        assert_eq!(d.chapters[0].lines[0], "她说。");
        assert_eq!(d.chapters[1].lines[0], "花");
        assert_eq!(split_lines(&"月".repeat(1801)).len(), 3);
        assert!(parse(b"\0\0", "txt").is_err());
        assert!(parse(&[], "txt").is_err());
    }
    #[test]
    fn comic_pages_have_natural_order() {
        let bytes = packed(&[
            ("10.jpg", "X"),
            ("2.jpg", "Y"),
            ("README", "no"),
            ("__MACOSX/4.jpg", "no"),
        ]);
        let d = parse(&bytes, "cbz").unwrap();
        assert_eq!(d.chapters.len(), 2);
        assert_eq!(d.chapters[0].key, "2.jpg");
    }
}
