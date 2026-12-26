//! Explicitly authorised, same-site HTTPS "阅读" sources. Only declarative,
//! CSS-based GET rules are interpreted. Never execute JavaScript, login or POST.
use super::{
    content, markup,
    runtime::{address, get, Cancel},
};
use scraper::{ElementRef, Html, Selector};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeSet;
use url::Url;

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct GroupRule {
    pub expression: String,
    pub name: String,
}

impl GroupRule {
    pub fn compile(&self) -> Result<regex::Regex, String> {
        if self.expression.chars().count() > 160
            || self.name.trim().is_empty()
            || self.name.chars().count() > 60
        {
            return Err("填写分组名和不超过 160 字的规则".into());
        }
        let valid = regex::RegexBuilder::new(&self.expression)
            .case_insensitive(true)
            .size_limit(1 << 20)
            .build()
            .map_err(|_| "表达式无效或过于复杂")?;
        if valid.is_match("") {
            return Err("分组规则不能匹配空文本".into());
        }
        Ok(valid)
    }
}

#[derive(Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(super) struct Source {
    pub name: String,
    pub base: String,
    pub group: String,
    pub search: String,
    pub rows: String,
    pub title: String,
    pub author: String,
    pub detail: String,
    pub toc: String,
    pub chapters: String,
    pub link: String,
    pub heading: String,
    pub body: String,
    pub enabled: bool,
    pub score: i8,
}

#[derive(Clone)]
pub(super) struct Hit {
    pub title: String,
    pub author: String,
    pub detail: String,
    pub source: String,
}

#[derive(Clone, PartialEq, Serialize, Deserialize)]
pub(super) struct Serial {
    pub base: String,
    pub address: String,
    pub list: Vec<(String, String)>,
}

impl Serial {
    pub fn doc(&self) -> content::Document {
        content::Document {
            chapters: self
                .list
                .iter()
                .map(|(title, url)| content::Chapter {
                    key: content::digest(url.as_bytes()),
                    title: title.clone(),
                    ..Default::default()
                })
                .collect(),
            ..Default::default()
        }
    }
}

fn field(v: &Value, key: &str) -> String {
    v[key].as_str().unwrap_or_default().trim().to_owned()
}

fn rule(v: &Value, key: &str) -> Value {
    if let Some(s) = v[key].as_str() {
        serde_json::from_str(s).unwrap_or_default()
    } else {
        v[key].clone()
    }
}

fn same_site(base: &str, href: &str) -> Option<Url> {
    let root = address(base, None)?;
    address(href.trim(), Some(&root)).filter(|u| u.origin() == root.origin())
}

pub(super) fn apply_groups(list: &mut [Source], rules: &[GroupRule], extra: &str) {
    let compiled: Vec<_> = rules
        .iter()
        .take(20)
        .filter_map(|rule| rule.compile().ok().map(|re| (re, rule.name.trim())))
        .collect();
    for source in list {
        let mut groups: BTreeSet<_> = source
            .group
            .split([',', '，'])
            .chain(extra.split([',', '，']))
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect();
        for (re, label) in &compiled {
            if re.is_match(&source.name)
                || re.is_match(source.base.split('?').next().unwrap_or_default())
            {
                groups.insert(label);
            }
        }
        source.group = groups.into_iter().collect::<Vec<_>>().join("，");
    }
}

pub(super) fn parse_sources(text: &str) -> Result<(Vec<Source>, usize), String> {
    if text.len() > 6 << 20 {
        return Err("书源清单超过 6 MiB".into());
    }
    let input: Value = serde_json::from_str(text.trim_start_matches('\u{feff}'))
        .map_err(|_| "无法读取书源 JSON")?;
    let rows = input
        .as_array()
        .map(|a| &a[..])
        .unwrap_or_else(|| std::slice::from_ref(&input));
    if rows.len() > 2048 {
        return Err("一次最多预览 2048 个书源".into());
    }
    let mut found = Vec::new();
    let mut seen = BTreeSet::new();
    for row in rows {
        let Some(base) =
            address(&field(row, "bookSourceUrl"), None).filter(|url| url.query().is_none())
        else {
            continue;
        };
        let r = rule(row, "ruleSearch");
        let t = rule(row, "ruleToc");
        let b = rule(row, "ruleBookInfo");
        let c = rule(row, "ruleContent");
        let source = Source {
            name: field(row, "bookSourceName").chars().take(100).collect(),
            base: base.as_str().to_owned(),
            group: field(row, "bookSourceGroup").chars().take(500).collect(),
            search: field(row, "searchUrl"),
            rows: field(&r, "bookList"),
            title: field(&r, "name"),
            author: field(&r, "author"),
            detail: field(&r, "bookUrl"),
            toc: field(&b, "tocUrl"),
            chapters: field(&t, "chapterList"),
            link: field(&t, "chapterUrl"),
            heading: field(&t, "chapterName"),
            body: field(&c, "content"),
            enabled: row["enabled"].as_bool().unwrap_or(true),
            score: 0,
        };
        if source.supported() && seen.insert(source.base.clone()) {
            found.push(source);
        }
    }
    let skipped = rows.len() - found.len();
    Ok((found, skipped))
}

fn css(raw: &str) -> Result<Selector, String> {
    let raw = raw
        .trim_start_matches(['+', '-'])
        .trim()
        .trim_start_matches("@css:")
        .trim_start_matches("@CSS:");
    let mut parts = Vec::new();
    for p in raw.split('@') {
        let rule = match p {
            s if s.starts_with("class.") => format!(".{}", &s[6..]),
            s if s.starts_with("id.") => format!("#{}", &s[3..]),
            s if s.starts_with("tag.") => s[4..].to_string(),
            s => s.to_string(),
        };
        parts.push(rule);
    }
    Selector::parse(&parts.join(" ")).map_err(|_| "书源中有未支持的 CSS 选择器".to_owned())
}

fn output(raw: &str) -> (&str, &str) {
    let (selector, field) = raw.rsplit_once('@').unwrap_or(("", raw));
    if matches!(
        field,
        "text"
            | "textNodes"
            | "ownText"
            | "html"
            | "htmlAll"
            | "href"
            | "src"
            | "data-src"
            | "title"
    ) {
        (selector, field)
    } else {
        (raw, "text")
    }
}

fn extract(node: ElementRef<'_>, raw: &str) -> Result<String, String> {
    if raw.is_empty() {
        return Ok(String::new());
    }
    let (selector, field) = output(raw);
    let target = if selector.is_empty() {
        Some(node)
    } else {
        node.select(&css(selector)?).next()
    };
    let Some(e) = target else {
        return Ok(String::new());
    };
    Ok(match field {
        "text" | "textNodes" | "ownText" | "html" | "htmlAll" => markup::extract(e).plain(),
        _ => e.value().attr(field).unwrap_or_default().to_owned(),
    }
    .trim()
    .chars()
    .take(2048)
    .collect())
}

impl Source {
    fn supported(&self) -> bool {
        let required = [
            &self.name,
            &self.search,
            &self.rows,
            &self.title,
            &self.detail,
            &self.chapters,
            &self.link,
            &self.heading,
            &self.body,
        ];
        let all = required.iter().copied().chain([&self.author, &self.toc]);
        let forbidden = ["<js", "@js", "##", "||", "$.", "&&", "javascript:", ",{"];
        if required.iter().any(|s| s.is_empty())
            || all.into_iter().any(|s| {
                s.len() > 1000
                    || forbidden
                        .iter()
                        .any(|p| s.to_ascii_lowercase().contains(*p))
            })
        {
            return false;
        }
        if !self.search.contains("{{key}}") || self.search_url("book").is_err() {
            return false;
        }
        if css(&self.rows).is_err() || css(&self.chapters).is_err() {
            return false;
        }
        [
            &self.title,
            &self.detail,
            &self.author,
            &self.toc,
            &self.link,
            &self.heading,
            &self.body,
        ]
        .iter()
        .all(|s| {
            let (p, _) = output(s);
            p.is_empty() || css(p).is_ok()
        })
    }
    fn search_url(&self, key: &str) -> Result<Url, String> {
        let escaped: String = url::form_urlencoded::byte_serialize(key.as_bytes()).collect();
        let route = self
            .search
            .replace("{{key}}", &escaped)
            .replace("{{page}}", "1");
        if route.contains(['{', '}']) {
            return Err("无法解析检索规则".into());
        }
        same_site(&self.base, &route).ok_or_else(|| "此书源需要跨站，已拒绝发送检索词".into())
    }
    pub fn search(&self, key: &str, cancel: &Cancel) -> Result<Vec<Hit>, String> {
        let (at, bytes) = get(&self.search_url(key)?, 2 << 20, cancel)?;
        self.results(at.as_str(), &content::decode(&bytes)?)
    }
    fn results(&self, at: &str, body: &str) -> Result<Vec<Hit>, String> {
        let html = Html::parse_document(body);
        let mut hits = Vec::new();
        for row in html.select(&css(&self.rows)?).take(120) {
            let title = extract(row, &self.title)?;
            let detail = extract(row, &self.detail)?;
            if title.is_empty() || detail.is_empty() {
                continue;
            }
            if let Some(url) = same_site(at, &detail) {
                hits.push(Hit {
                    title: title.chars().take(200).collect(),
                    author: extract(row, &self.author)?.chars().take(100).collect(),
                    detail: url.to_string(),
                    source: self.base.clone(),
                });
            }
        }
        Ok(hits)
    }
    pub fn serial(&self, href: &str, cancel: &Cancel) -> Result<Serial, String> {
        let top = same_site(&self.base, href).ok_or("详情跨站，已阻止")?;
        let (mut at, bytes) = get(&top, 3 << 20, cancel)?;
        let mut page = content::decode(&bytes)?;
        if !self.toc.is_empty() {
            let html = Html::parse_document(&page);
            let next = extract(html.root_element(), &self.toc)?;
            if !next.is_empty() {
                let url = same_site(at.as_str(), &next).ok_or("目录跨站，已阻止")?;
                if at != url {
                    let (fetched, bytes) = get(&url, 3 << 20, cancel)?;
                    at = fetched;
                    page = content::decode(&bytes)?;
                }
            }
        }
        let html = Html::parse_document(&page);
        let mut seen = BTreeSet::new();
        let mut list = Vec::new();
        let mut budget = 2 << 20;
        for (i, row) in html.select(&css(&self.chapters)?).enumerate() {
            if i >= 6000 {
                return Err("目录超过 6000 章，保留现有目录".into());
            }
            let name: String = extract(row, &self.heading)?.chars().take(180).collect();
            let link = extract(row, &self.link)?;
            if name.is_empty() || link.is_empty() {
                continue;
            }
            let Some(url) = same_site(at.as_str(), &link) else {
                continue;
            };
            if seen.insert(url.to_string()) {
                if name.len() + url.as_str().len() > budget {
                    return Err("目录过大".into());
                }
                budget -= name.len() + url.as_str().len();
                list.push((name, url.to_string()));
            }
        }
        if self.chapters.starts_with('-') {
            list.reverse();
        }
        if list.is_empty() {
            return Err("没有解析出章节，请检查目录规则".into());
        }
        Ok(Serial {
            base: self.base.clone(),
            address: href.into(),
            list,
        })
    }
    pub fn chapter(&self, url: &str, cancel: &Cancel) -> Result<String, String> {
        let at = same_site(&self.base, url).ok_or("章节跨站，已阻止")?;
        let (_, bytes) = get(&at, 2 << 20, cancel)?;
        let page = content::decode(&bytes)?;
        let html = Html::parse_document(&page);
        let (selector, _) = output(&self.body);
        if selector.is_empty() {
            return Err("缺少正文选择器".into());
        }
        let mut body = String::new();
        for node in html.select(&css(selector)?).take(2500) {
            body.push_str(&markup::extract(node).plain());
            body.push('\n');
            if body.len() > 750_000 {
                return Err("章节过长，已取消缓存".into());
            }
        }
        if body.trim().is_empty() {
            return Err("正文未找到，请换源或重试".into());
        }
        Ok(body)
    }
}

pub(super) fn merge(
    existing: &mut Vec<Source>,
    mut found: Vec<Source>,
    groups: &[GroupRule],
    extra: &str,
) {
    apply_groups(&mut found, groups, extra);
    for mut s in found {
        if let Some(old) = existing.iter_mut().find(|it| it.base == s.base) {
            s.score = old.score;
            s.enabled = old.enabled;
            s.name = old.name.clone();
            if !old.group.is_empty() {
                s.group = old.group.clone();
            }
            *old = s;
        } else if existing.len() < 2048 {
            existing.push(s);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample() -> Value {
        serde_json::json!({"bookSourceUrl":"https://books.example.invalid/","bookSourceName":"示例文库","bookSourceGroup":"历史",
            "searchUrl":"/search?q={{key}}&page={{page}}","ruleSearch":{"bookList":"li.row","name":"a@text","author":"span@text","bookUrl":"a@href"},
            "ruleToc":{"chapterList":"a.chapter","chapterName":"text","chapterUrl":"href"},"ruleContent":{"content":"#content@text"}})
    }
    #[test]
    fn preview_keeps_sources_local_and_limits_search_to_authorized_host() {
        let mut injected = sample();
        injected["searchUrl"] = "https://sink.example.invalid/?q={{key}}".into();
        let mut dynamic = sample();
        dynamic["ruleContent"]["content"] = "@js:run".into();
        let (mut list, skipped) =
            parse_sources(&serde_json::json!([sample(), injected, dynamic]).to_string()).unwrap();
        assert_eq!(skipped, 2);
        assert_eq!(list.len(), 1);
        let r = vec![GroupRule {
            name: "文库".into(),
            expression: "文库|书屋".into(),
        }];
        apply_groups(&mut list, &r, "收藏");
        assert!(list[0].group.contains("文库"));
        let html = r#"<ul><li class="row"><a href="/one">逆风</a><span>甲</span></li>
          <li class="row"><a href="https://wrong.example.invalid/x">跨站</a></li></ul>"#;
        let results = list[0].results(&list[0].base, html).unwrap();
        assert_eq!(results.len(), 1);
        assert_eq!(results[0].title, "逆风");
        assert_eq!(results[0].author, "甲");
    }
}
