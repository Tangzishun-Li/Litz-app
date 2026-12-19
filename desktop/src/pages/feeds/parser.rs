//! Convert untrusted XML, JSON Feed and article HTML into a small native model.
//! The parser has no network access. Source discovery and refresh are separate.
use super::{
    markup,
    runtime::{address, media},
    state::{article_key, scope, Body, Entry, Source},
};
use quick_xml::{
    events::{BytesStart, Event},
    Reader,
};
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet};
use url::Url;

pub(super) const FEED_LIMIT: usize = 4 << 20;
const XML_ERROR: &str = "文件不是可用的 XML，或包含不支持的声明";

#[derive(Default)]
struct Node {
    tag: String,
    text: String,
    attrs: BTreeMap<String, String>,
    children: Vec<Self>,
}
impl Node {
    fn from(start: &BytesStart<'_>) -> Result<Self, String> {
        let tag = String::from_utf8_lossy(start.name().as_ref()).to_ascii_lowercase();
        let mut attrs = BTreeMap::new();
        for a in start.attributes().take(64) {
            let a = a.map_err(|_| XML_ERROR)?;
            let name = String::from_utf8_lossy(a.key.as_ref()).to_ascii_lowercase();
            let value = a.unescape_value().map_err(|_| XML_ERROR)?;
            if value.len() <= 4096 {
                attrs.insert(name, value.into_owned());
            }
        }
        Ok(Node {
            tag,
            attrs,
            ..Default::default()
        })
    }
    fn child(&self, tags: &[&str]) -> Option<&Self> {
        tags.iter()
            .find_map(|name| self.children.iter().find(|c| c.tag == *name))
    }
    fn attr(&self, name: &str) -> &str {
        self.attrs.get(name).map_or("", |s| s.as_str())
    }
    fn inner(&self) -> String {
        let mut out = String::new();
        let markup = self.children.iter().any(|e| !e.tag.is_empty());
        for c in &self.children {
            if c.tag.is_empty() {
                if markup {
                    out.push_str(&quick_xml::escape::escape(&c.text));
                } else {
                    out.push_str(&c.text);
                }
                continue;
            }
            let tag = c.tag.rsplit(':').next().unwrap_or_default();
            out.push('<');
            out.push_str(tag);
            for (name, value) in &c.attrs {
                if [
                    "src", "data-src", "width", "height", "style", "alt", "hidden",
                ]
                .contains(&name.as_str())
                {
                    out.push(' ');
                    out.push_str(name);
                    out.push_str("=\"");
                    out.push_str(&quick_xml::escape::escape(value));
                    out.push('"');
                }
            }
            out.push('>');
            out.push_str(&c.inner());
            out.push_str("</");
            out.push_str(tag);
            out.push('>');
        }
        out.trim().to_string()
    }
    fn field(&self, tags: &[&str]) -> String {
        self.child(tags).map_or_else(String::new, Self::inner)
    }
    fn link(&self) -> String {
        let Some(link) = self
            .children
            .iter()
            .find(|c| c.tag == "link" && matches!(c.attr("rel"), "" | "alternate"))
        else {
            return String::new();
        };
        if link.attr("href").is_empty() {
            link.inner()
        } else {
            link.attr("href").into()
        }
    }
}
fn xml(input: &str) -> Result<Node, String> {
    if input.len() > FEED_LIMIT {
        return Err("XML 超过 4 MiB".into());
    }
    let mut r = Reader::from_str(input.trim_start_matches('\u{feff}'));
    let mut stack = vec![Node::default()];
    let mut count = 0;
    loop {
        count += 1;
        if count > 140_000 || stack.len() > 48 {
            return Err("订阅文件结构过于复杂".into());
        }
        let event = r.read_event().map_err(|_| XML_ERROR)?;
        let node = match event {
            Event::Eof => break,
            Event::DocType(_) => return Err(XML_ERROR.into()),
            Event::Start(e) => {
                stack.push(Node::from(&e)?);
                continue;
            }
            Event::End(_) if stack.len() > 1 => stack.pop().ok_or(XML_ERROR)?,
            Event::Empty(e) => Node::from(&e)?,
            Event::CData(c) => Node {
                text: String::from_utf8_lossy(&c).into_owned(),
                ..Default::default()
            },
            Event::Text(t) => Node {
                text: t.unescape().map_err(|_| XML_ERROR)?.into_owned(),
                ..Default::default()
            },
            _ => continue,
        };
        if stack.len() == 1 && node.tag.is_empty() && node.text.trim().is_empty() {
            continue;
        }
        stack.last_mut().ok_or(XML_ERROR)?.children.push(node);
    }
    if stack.len() != 1 || stack[0].children.len() != 1 {
        return Err(XML_ERROR.into());
    }
    stack[0].children.pop().ok_or_else(|| XML_ERROR.into())
}

pub(super) fn clean(s: &str, limit: usize) -> String {
    let text = if s.contains(['<', '&']) {
        markup::parse(&s.chars().take(2048).collect::<String>(), false).plain()
    } else {
        s.to_string()
    };
    text.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .filter(|c| {
            !c.is_control() && !matches!(*c,'\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}')
        })
        .take(limit)
        .collect()
}

pub(super) fn site_title(url: &Url) -> String {
    url.host_str()
        .unwrap_or("未命名")
        .trim_start_matches("www.")
        .to_owned()
}

pub(super) fn icon(raw: &str, site: &str, base: &Url) -> String {
    media(raw, Some(base))
        .or_else(|| {
            let url = address(site, Some(base))?;
            media("/favicon.ico", Some(&url))
        })
        .map(String::from)
        .unwrap_or_default()
}

pub(super) fn body(input: &str, source: Option<&Url>, article: bool) -> Body {
    let parsed = markup::parse(input, article);
    let mut total = 0;
    let mut result = Body::default();
    for line in parsed.lines {
        let bounded: String = line
            .chars()
            .filter(|c| !c.is_control() || *c == '\t')
            .take(130_000)
            .collect();
        if bounded.is_empty() {
            continue;
        }
        total += bounded.len();
        if total > 800_000 || result.lines.len() >= 5000 {
            result.truncated = true;
            break;
        }
        if bounded.chars().count() >= 130_000 {
            result.truncated = true;
        }
        result.lines.push(bounded);
    }
    let mut seen = BTreeSet::new();
    for (line, url, alt) in parsed.pictures {
        let Some(image) = media(url.trim(), source) else {
            continue;
        };
        if seen.insert(image.clone()) {
            result
                .pictures
                .push((line.min(result.lines.len()), image.into(), clean(&alt, 140)));
            if result.pictures.len() >= 24 {
                break;
            }
        }
    }
    result
}

#[derive(Default)]
struct Raw {
    id: String,
    title: String,
    author: String,
    link: String,
    date: String,
    content: String,
    image: String,
}

impl Raw {
    fn entry(self, account: &str, source: &str, base: &Url) -> (Entry, Body) {
        let link = address(self.link.trim(), Some(base));
        let origin = link.as_ref().unwrap_or(base);
        let text = body(&self.content, Some(origin), false);
        let summary = text.summary();
        let thumbnail = media(&self.image, Some(origin))
            .map(String::from)
            .or_else(|| text.pictures.first().map(|(_, s, _)| s.clone()))
            .unwrap_or_default();
        let link = link.map(String::from).unwrap_or_default();
        let clean_title = clean(&self.title, 240);
        let fallback = format!("{}\n{}", clean_title, self.date);
        let identity = [self.id.trim(), &link, &fallback, &summary]
            .into_iter()
            .find(|id| !id.trim().is_empty())
            .unwrap_or("untitled");
        let id = scope("local-item", source, identity);
        let date = chrono::DateTime::parse_from_rfc3339(self.date.trim())
            .or_else(|_| chrono::DateTime::parse_from_rfc2822(self.date.trim()))
            .ok()
            .map_or(0, |t| t.timestamp_millis().clamp(0, 253402300799000));
        (
            Entry {
                key: article_key(account, &id),
                id,
                title: if clean_title.is_empty() {
                    "无标题".into()
                } else {
                    clean_title
                },
                author: clean(&self.author, 120),
                source: source.into(),
                link,
                thumbnail,
                date,
                summary,
                ..Default::default()
            },
            text,
        )
    }
}
pub(super) struct Parsed {
    pub title: String,
    pub icon: String,
    pub rows: Vec<(Entry, Body)>,
}

pub(super) fn parse(input: &str, account: &str, source: &Source) -> Result<Parsed, String> {
    if input.len() > FEED_LIMIT {
        return Err("订阅文件超过 4 MiB".into());
    }
    let base = address(&source.url, None).ok_or("订阅链接不可用")?;
    let text = input.trim_start_matches('\u{feff}').trim_start();
    let mut document = if text.starts_with('{') {
        parse_json(text, account, &source.id, &base)?
    } else {
        let root = xml(text)?;
        let channel = match root.tag.as_str() {
            "feed" => &root,
            "rss" | "rdf:rdf" => root.child(&["channel"]).ok_or("订阅文件缺少频道")?,
            _ => return Err("未发现 RSS、Atom 或 JSON Feed，请核对链接".into()),
        };
        let items = if root.tag == "rdf:rdf" {
            &root
        } else {
            channel
        };
        let image = channel
            .child(&["icon", "logo", "image"])
            .map(|n| n.child(&["url"]).unwrap_or(n).inner())
            .unwrap_or_default();
        let mut rows = Vec::new();
        for n in items
            .children
            .iter()
            .filter(|c| matches!(c.tag.as_str(), "item" | "entry"))
            .take(200)
        {
            let image = n
                .children
                .iter()
                .chain(
                    n.child(&["media:group"])
                        .into_iter()
                        .flat_map(|g| g.children.iter()),
                )
                .find_map(|item| {
                    let image =
                        item.attr("type").starts_with("image/") || item.attr("medium") == "image";
                    match item.tag.as_str() {
                        "media:thumbnail" => Some(item.attr("url")),
                        "enclosure" | "media:content" if image => Some(item.attr("url")),
                        "link" if image && item.attr("rel") == "enclosure" => {
                            Some(item.attr("href"))
                        }
                        _ => None,
                    }
                })
                .unwrap_or_default();
            let item = Raw {
                id: n.field(&["guid", "id"]),
                title: n.field(&["title"]),
                date: n.field(&["published", "pubdate", "dc:date", "updated"]),
                author: n
                    .child(&["dc:creator", "author"])
                    .map(|n| n.child(&["name"]).unwrap_or(n).inner())
                    .unwrap_or_default(),
                link: n.link(),
                image: image.to_owned(),
                content: n.field(&["content:encoded", "content", "description", "summary"]),
            };
            rows.push(item.entry(account, &source.id, &base));
        }
        Parsed {
            title: clean(&channel.field(&["title"]), 256),
            icon: icon(&image, &channel.link(), &base),
            rows,
        }
    };
    let mut seen = BTreeSet::new();
    document
        .rows
        .retain(|(row, _)| seen.insert(row.key.clone()));
    Ok(document)
}
fn parse_json(src: &str, account: &str, source: &str, base: &Url) -> Result<Parsed, String> {
    let bad = "JSON Feed 格式无效";
    let obj: Value = serde_json::from_str(src).map_err(|_| bad)?;
    let text = |v: &Value| v.as_str().unwrap_or("").to_owned();
    if !text(&obj["version"]).starts_with("https://jsonfeed.org/version/") {
        return Err(bad.into());
    }
    let mut rows = Vec::new();
    for row in obj["items"].as_array().ok_or(bad)?.iter().take(200) {
        let image = row["image"]
            .as_str()
            .or_else(|| row["banner_image"].as_str())
            .or_else(|| {
                row["attachments"]
                    .as_array()?
                    .iter()
                    .find(|a| text(&a["mime_type"]).starts_with("image/"))?["url"]
                    .as_str()
            })
            .unwrap_or_default();
        let item = Raw {
            id: text(&row["id"]),
            title: text(&row["title"]),
            date: text(&row["date_published"]),
            link: text(&row["url"]),
            author: row["authors"][0]["name"]
                .as_str()
                .or_else(|| row["author"]["name"].as_str())
                .unwrap_or_default()
                .to_owned(),
            image: image.to_string(),
            content: if let Some(html) = row["content_html"].as_str() {
                html.into()
            } else {
                let plain = row["content_text"]
                    .as_str()
                    .or_else(|| row["summary"].as_str())
                    .unwrap_or_default();
                quick_xml::escape::escape(plain).replace('\n', "<br>")
            },
        };
        rows.push(item.entry(account, source, base));
    }
    let image = obj["icon"]
        .as_str()
        .or_else(|| obj["favicon"].as_str())
        .unwrap_or_default();
    Ok(Parsed {
        title: clean(&text(&obj["title"]), 256),
        icon: icon(image, &text(&obj["home_page_url"]), base),
        rows,
    })
}

pub(super) fn opml(input: &str, account: &str) -> Result<(Vec<Source>, usize), String> {
    fn walk(
        n: &Node,
        group: &str,
        account: &str,
        list: &mut Vec<Source>,
        seen: &mut BTreeSet<String>,
        skipped: &mut usize,
    ) {
        for child in n.children.iter().filter(|n| n.tag == "outline") {
            let title = clean(
                if child.attr("title").is_empty() {
                    child.attr("text")
                } else {
                    child.attr("title")
                },
                180,
            );
            let raw = child.attr("xmlurl");
            if raw.is_empty() {
                walk(
                    child,
                    if title.is_empty() { group } else { &title },
                    account,
                    list,
                    seen,
                    skipped,
                );
            } else if let Some(url) = address(raw.trim(), None)
                .filter(|u| seen.insert(u.clone().into()) && list.len() < 1200)
            {
                let label = if title.is_empty() {
                    site_title(&url)
                } else {
                    title
                };
                list.push(Source::local(account, url.as_str(), &label, group));
            } else {
                *skipped += 1;
            }
        }
    }
    let root = xml(input)?;
    let body = root
        .child(&["body"])
        .filter(|_| root.tag == "opml")
        .ok_or("请选择 OPML 订阅清单")?;
    let mut rows = Vec::new();
    let mut skipped = 0;
    walk(
        body,
        "",
        account,
        &mut rows,
        &mut BTreeSet::new(),
        &mut skipped,
    );
    if rows.is_empty() {
        return Err("未找到可导入的 HTTPS 订阅源".into());
    }
    Ok((rows, skipped))
}

pub(super) fn export(sources: &[Source]) -> (String, usize) {
    let mut out=String::from("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"2.0\"><head><title>Litz RSS</title></head><body>\n");
    let mut by_group: BTreeMap<&str, Vec<&Source>> = BTreeMap::new();
    let mut skipped = 0;
    for source in sources {
        if address(&source.url, None).is_none_or(|u| u.query().is_some()) {
            skipped += 1;
            continue;
        }
        by_group.entry(&source.group).or_default().push(source);
    }
    for (group, items) in by_group {
        if !group.is_empty() {
            out.push_str(&format!(
                "<outline text=\"{}\">\n",
                quick_xml::escape::escape(group)
            ));
        }
        for s in items {
            out.push_str(&format!(
                "<outline type=\"rss\" text=\"{}\" xmlUrl=\"{}\"/>\n",
                quick_xml::escape::escape(&s.title),
                quick_xml::escape::escape(&s.url)
            ));
        }
        if !group.is_empty() {
            out.push_str("</outline>\n");
        }
    }
    out.push_str("</body></opml>\n");
    (out, skipped)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample(input: &str) -> Parsed {
        let account = scope("Local", "device", "本地");
        parse(
            input,
            &account,
            &Source::local(&account, "https://example.org/feed", "", ""),
        )
        .unwrap()
    }
    #[test]
    fn rss_and_atom_match_android_identifier_with_images_and_no_scripts() {
        let feed = sample(
            r#"<rss><channel><title>中文</title><link>https://example.org/</link>
        <item><guid>x</guid><title>第一篇</title><link>/news/a</link><pubDate>Wed, 02 Oct 2002 08:00:00 GMT</pubDate>
        <description><![CDATA[<p>一</p><script>隐藏</script><img src="a.jpg"/><p>二</p>]]></description></item>
        <item><guid>x</guid></item></channel></rss>"#,
        );
        assert_eq!(feed.icon, "https://example.org/favicon.ico");
        assert_eq!(feed.rows.len(), 1);
        let (e, b) = &feed.rows[0];
        assert_eq!(e.thumbnail, "https://example.org/news/a.jpg");
        assert_eq!(b.lines, ["一", "二"]);
        assert!(e.date > 0);
        let atom = sample(
            r#"<feed><title>Feed</title><entry><id>x</id><title>Atom</title><author><name>作者</name></author>
        <content type="xhtml"><div><p>文</p><img src="https://example.org/cover" /></div></content></entry></feed>"#,
        );
        assert_eq!(atom.rows[0].0.key, e.key);
        assert_eq!(atom.rows[0].0.author, "作者");
        assert_eq!(atom.rows[0].1.lines, ["文"]);
        assert_eq!(atom.rows[0].0.thumbnail, "https://example.org/cover");
    }
    #[test]
    fn json_plain_content_cannot_inject_media() {
        let feed = sample(
            r#"{"version":"https://jsonfeed.org/version/1.1","items":[{"id":"row",
        "content_text":"<img src='https://example.org/track'>","date_published":"2025-08-01T00:00:00Z"}]}"#,
        );
        assert!(feed.rows[0].1.pictures.is_empty());
        assert!(feed.rows[0].0.thumbnail.is_empty());
        assert!(feed.rows[0].0.date > 0);
    }
    #[test]
    fn opml_groups_round_trip_without_credential_urls_or_external_entities() {
        let doc = r#"<opml><body><outline text="C &amp; D"><outline xmlUrl="https://example.org/1" text="品牌 &amp; C"/>
        <outline xmlUrl="https://example.org/1"/><outline xmlUrl="http://localhost/a"/>
        <outline xmlUrl="https://example.org/2?token=secret"/></outline></body></opml>"#;
        let (list, skipped) = opml(doc, "acct").unwrap();
        assert_eq!((list.len(), skipped), (2, 2));
        let (body, hidden) = export(&list);
        assert_eq!(hidden, 1);
        assert!(!body.contains("secret"));
        let other = opml(&body, "acct").unwrap().0;
        assert_eq!(other[0].group, "C & D");
        assert_eq!(other[0].title, "品牌 & C");
        assert!(opml("<!DOCTYPE opml><opml/>", "acct").is_err());
    }
}
