//! Read-only, bounded DAV multistatus and OPDS Atom / JSON catalogs.
use super::*;
use quick_xml::{
    events::{BytesStart, Event as Xml},
    Reader,
};
use serde_json::Value;

const INVALID: &str = "无法识别书库目录，请核对协议与目录地址";

fn label(s: &str) -> String {
    s.trim()
        .chars()
        .filter(|c| !c.is_control())
        .take(200)
        .collect()
}
fn filename(url: &Url) -> String {
    let last = url
        .path()
        .trim_end_matches('/')
        .rsplit('/')
        .next()
        .unwrap_or_default();
    let escaped = last.replace('+', "%2B").replace('&', "%26");
    url::form_urlencoded::parse(format!("n={escaped}").as_bytes())
        .next()
        .map(|(_, n)| label(&n))
        .unwrap_or_default()
}
fn format(url: &Url, mime: &str) -> Option<String> {
    let ext = url
        .path()
        .rsplit('/')
        .next()?
        .rsplit_once('.')
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .unwrap_or_default();
    if content::EXTENSIONS.contains(&ext.as_str()) {
        return Some(ext);
    }
    let ext = match mime
        .split(';')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase()
        .as_str()
    {
        "application/epub+zip" => "epub",
        "application/pdf" => "pdf",
        "application/x-mobipocket-ebook" => "mobi",
        "application/vnd.amazon.mobi8-ebook" => "azw3",
        "text/markdown" => "md",
        "text/plain" => "txt",
        "application/x-cbz" | "application/vnd.comicbook+zip" => "cbz",
        "application/x-fictionbook+xml" => "fb2",
        _ => return None,
    };
    content::EXTENSIONS.contains(&ext).then(|| ext.to_owned())
}

#[derive(Default)]
struct Row {
    name: String,
    author: String,
    raw: String,
    folder: bool,
    size: Option<u64>,
    mime: String,
    status: bool,
    has_status: bool,
}
struct Catalog<'a> {
    profile: &'a Profile,
    page: &'a Url,
    rows: Vec<Item>,
    known: BTreeSet<String>,
    skipped: usize,
}
impl Catalog<'_> {
    fn push(&mut self, row: Row) {
        let Some(mut url) = self.profile.link(self.page, row.raw.trim()) else {
            self.skipped += 1;
            return;
        };
        if row.folder && !self.profile.opds && !url.path().ends_with('/') {
            if let Ok(mut p) = url.path_segments_mut() {
                p.push("");
            }
        }
        if self.page == &url {
            return;
        }
        if self.rows.len() >= 2000
            || (row.has_status && !row.status)
            || row
                .size
                .is_some_and(|s| !row.folder && (s == 0 || s > content::FILE_LIMIT as u64))
        {
            self.skipped += 1;
            return;
        }
        let ext = if row.folder {
            None
        } else {
            let Some(f) = format(&url, &row.mime) else {
                self.skipped += 1;
                return;
            };
            Some(f)
        };
        let fallback = filename(&url);
        let mut name = label(&row.name);
        if name.is_empty() {
            name = fallback;
        }
        if !self.profile.opds {
            if let Some(ext) = &ext {
                if name.to_ascii_lowercase().ends_with(&format!(".{ext}")) {
                    name.truncate(name.len() - 1 - ext.len());
                }
            }
        }
        if name.is_empty() || !self.known.insert(url.to_string()) {
            self.skipped += 1;
            return;
        }
        self.rows.push(Item {
            url,
            name,
            by: label(&row.author),
            size: row.size,
            format: ext,
        });
    }

    fn opds(&mut self, name: &str, by: &str, href: &str, mime: &str, rel: &str, size: Option<u64>) {
        let next = rel.split_whitespace().any(|r| r == "next");
        let folder = mime.starts_with("application/atom+xml")
            || mime.starts_with("application/opds+json")
            || next;
        let book = rel
            .split_whitespace()
            .any(|r| r.ends_with("/acquisition") || r.ends_with("/acquisition/open-access"));
        if folder
            && rel.split_whitespace().any(|r| {
                matches!(
                    r,
                    "self" | "start" | "up" | "previous" | "first" | "last" | "search"
                )
            })
        {
            return;
        }
        if !folder && !book {
            return;
        }
        self.push(Row {
            name: if next {
                "下一页".into()
            } else {
                name.to_owned()
            },
            author: by.into(),
            raw: href.into(),
            folder,
            size,
            mime: mime.into(),
            ..Row::default()
        });
    }
    fn json(&mut self, data: &str) -> Result<(), String> {
        let doc: Value = serde_json::from_str(data).map_err(|_| INVALID)?;
        let get = |v: &Value| {
            v.as_str()
                .or_else(|| v.get("name").and_then(Value::as_str))
                .unwrap_or("")
                .to_owned()
        };
        let mut valid = false;
        for kind in ["navigation", "publications", "links"] {
            let Some(items) = doc[kind].as_array() else {
                continue;
            };
            if kind != "links" {
                valid = true;
            }
            for v in items {
                let meta = &v["metadata"];
                let author = meta["author"]
                    .as_array()
                    .and_then(|a| a.first())
                    .unwrap_or(&meta["author"]);
                let name = get(if kind == "publications" {
                    &meta["title"]
                } else {
                    &v["title"]
                });
                let links = if kind == "publications" {
                    v["links"]
                        .as_array()
                        .map(|a| a.as_slice())
                        .unwrap_or_default()
                } else {
                    std::slice::from_ref(v)
                };
                for link in links {
                    let rel = &link["rel"];
                    let rel = rel
                        .as_array()
                        .map(|a| a.iter().map(get).collect::<Vec<_>>().join(" "))
                        .unwrap_or_else(|| get(rel));
                    let mut mime = get(&link["type"]);
                    if mime.is_empty() && kind == "navigation" {
                        mime = "application/opds+json".into();
                    }
                    self.opds(
                        &name,
                        &get(author),
                        &get(&link["href"]),
                        &mime,
                        &rel,
                        link["length"].as_u64(),
                    );
                }
            }
        }
        if !valid {
            return Err(INVALID.into());
        }
        Ok(())
    }
    fn xml(&mut self, raw: &str) -> Result<(), String> {
        let mut input = Reader::from_str(raw);
        input.config_mut().trim_text(true);
        input.config_mut().expand_empty_elements = true;
        let mut stack: Vec<Vec<u8>> = vec![];
        let opds = self.profile.opds;
        let target = if opds { "entry" } else { "response" };
        let root = if opds { "feed" } else { "multistatus" };
        let mut opened = false;
        let mut pending = Vec::new();
        let mut row = Row::default();
        let mut at = None;
        let mut steps = 0;
        loop {
            steps += 1;
            if steps > 160000 {
                return Err("目录条目过多，请改用较小的子目录".into());
            }
            match input.read_event().map_err(|_| INVALID)? {
                Xml::Start(e) => {
                    let tag = e.local_name().as_ref().to_vec();
                    if stack.is_empty() {
                        if opened || tag != root.as_bytes() {
                            return Err(INVALID.into());
                        }
                        opened = true;
                    }
                    if stack.len() >= 48 {
                        return Err(INVALID.into());
                    }
                    if tag == target.as_bytes() && stack.len() == 1 {
                        row = Row::default();
                        at = Some(stack.len());
                    }
                    if !opds
                        && tag == b"collection"
                        && stack.last().is_some_and(|t| t == b"resourcetype")
                    {
                        row.folder = true;
                    }
                    if opds && tag == b"link" && stack.len() <= 2 {
                        let rel = attr(&e, b"rel");
                        let link = attr(&e, b"href");
                        let mime = attr(&e, b"type");
                        let size = attr(&e, b"length").parse::<u64>().ok();
                        if at.is_some() {
                            pending.push((link, mime, rel, size));
                        } else if rel == "next" {
                            self.opds("下一页", "", &link, &mime, &rel, size);
                        }
                    }
                    stack.push(tag);
                }
                Xml::End(_) => {
                    stack.pop().ok_or(INVALID)?;
                    if at == Some(stack.len()) {
                        if opds {
                            for (href, mime, rel, size) in pending.drain(..) {
                                self.opds(&row.name, &row.author, &href, &mime, &rel, size);
                            }
                        } else {
                            self.push(std::mem::take(&mut row));
                        }
                        at = None;
                    }
                }
                Xml::DocType(_) => return Err(INVALID.into()),
                Xml::Eof => break,
                e if at.is_some() => {
                    let s = match e {
                        Xml::Text(t) => t.unescape().map_err(|_| INVALID)?.into_owned(),
                        Xml::CData(t) => String::from_utf8_lossy(t.as_ref()).into_owned(),
                        _ => continue,
                    };
                    match stack.last().map(Vec::as_slice).unwrap_or_default() {
                        b"title" if opds && stack.len() == 3 => row.name = label(&s),
                        b"name"
                            if opds
                                && stack.iter().rev().nth(1).is_some_and(|e| e == b"author") =>
                        {
                            row.author = label(&s)
                        }
                        b"href" if !opds && stack.len() == 3 => row.raw = s,
                        b"displayname" => row.name = label(&s),
                        b"getcontentlength" => row.size = s.trim().parse().ok(),
                        b"getcontenttype" => row.mime = s,
                        b"status" => {
                            row.has_status = true;
                            row.status |= s
                                .split_whitespace()
                                .nth(1)
                                .is_some_and(|v| v.starts_with('2'));
                        }
                        _ => {}
                    }
                }
                _ => {}
            }
        }
        if !opened || !stack.is_empty() {
            return Err(INVALID.into());
        }
        Ok(())
    }
}
fn attr(e: &BytesStart<'_>, name: &[u8]) -> String {
    e.attributes()
        .flatten()
        .find(|a| a.key.local_name().as_ref() == name)
        .and_then(|a| a.unescape_value().ok())
        .map(|s| s.into_owned())
        .unwrap_or_default()
}
pub(super) fn parse(
    profile: &Profile,
    page: &Url,
    bytes: &[u8],
) -> Result<(Vec<Item>, usize), String> {
    let mut catalog = Catalog {
        profile,
        page,
        rows: vec![],
        known: BTreeSet::new(),
        skipped: 0,
    };
    let text = std::str::from_utf8(bytes)
        .map_err(|_| INVALID)?
        .trim()
        .trim_start_matches('\u{feff}')
        .trim();
    if profile.opds && text.starts_with('{') {
        catalog.json(text)?;
    } else {
        catalog.xml(text)?;
    }
    if profile.opds {
        catalog.rows.sort_by_key(|v| v.name == "下一页");
    } else {
        catalog
            .rows
            .sort_by_cached_key(|v| (v.format.is_some(), content::natural(&v.name)));
    }
    Ok((catalog.rows, catalog.skipped))
}

#[test]
fn extensionless_acquisitions_only_offer_installed_readers() {
    let link = Url::parse("https://library.example.invalid/item/1").unwrap();
    for (mime, ext) in [
        ("application/epub+zip", "epub"),
        ("application/pdf", "pdf"),
        ("application/x-mobipocket-ebook", "mobi"),
        ("application/vnd.amazon.mobi8-ebook", "azw3"),
    ] {
        assert_eq!(
            format(&link, mime).as_deref(),
            content::EXTENSIONS.contains(&ext).then_some(ext)
        );
    }
    assert_eq!(format(&link, "image/png"), None);
}
