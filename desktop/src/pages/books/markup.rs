//! Reduce untrusted markup to native paragraphs and image references. We never
//! retain styles, event handlers, scripts, invisible elements, or embedded views.
use scraper::{ElementRef, Html, Selector};

#[derive(Default, Clone)]
pub(crate) struct Text {
    pub title: String,
    pub lines: Vec<String>,
    pub pictures: Vec<(usize, String, String)>,
}

impl Text {
    pub fn plain(&self) -> String {
        self.lines.join("\n")
    }

    fn flush(&mut self, line: &mut String) {
        let part = line.trim();
        if !part.is_empty() {
            self.lines.push(part.to_owned());
        }
        line.clear();
    }

    fn walk(&mut self, node: ElementRef<'_>, line: &mut String, depth: u8) {
        let el = node.value();
        let tag = el.name();
        if depth > 96
            || matches!(
                tag,
                "script"
                    | "style"
                    | "link"
                    | "form"
                    | "svg"
                    | "iframe"
                    | "aside"
                    | "object"
                    | "embed"
                    | "template"
                    | "nav"
                    | "footer"
                    | "canvas"
                    | "noscript"
                    | "head"
                    | "button"
                    | "input"
                    | "textarea"
                    | "menu"
                    | "audio"
                    | "video"
            )
            || el.attr("hidden").is_some()
            || el.attr("aria-hidden") == Some("true")
        {
            return;
        }
        if let Some(css) = el.attr("style") {
            let css = css.to_ascii_lowercase().replace([' ', '\n', '\t'], "");
            if [
                "display:none",
                "visibility:hidden",
                "opacity:0",
                "font-size:0",
                "width:1px",
                "height:1px",
            ]
            .iter()
            .any(|s| css.contains(s))
            {
                return;
            }
        }
        if tag == "img" {
            if self.pictures.len() >= 128
                || ["width", "height"].iter().any(|key| {
                    el.attr(key)
                        .and_then(|v| v.trim_end_matches("px").parse::<u32>().ok())
                        .is_some_and(|v| v <= 2)
                })
            {
                return;
            }
            if let Some(src) = el
                .attr("data-src")
                .or_else(|| el.attr("data-original"))
                .or_else(|| el.attr("src"))
                .map(str::trim)
                .filter(|s| !s.is_empty() && s.len() <= 2048)
            {
                self.flush(line);
                self.pictures.push((
                    self.lines.len(),
                    src.to_owned(),
                    el.attr("alt")
                        .unwrap_or_default()
                        .chars()
                        .take(140)
                        .collect(),
                ));
            }
            return;
        }
        let block = matches!(
            tag,
            "br" | "p"
                | "div"
                | "section"
                | "article"
                | "h1"
                | "h2"
                | "h3"
                | "h4"
                | "h5"
                | "h6"
                | "tr"
                | "li"
                | "pre"
                | "blockquote"
                | "figcaption"
                | "dt"
                | "dd"
                | "hr"
                | "title"
                | "subtitle"
                | "v"
        );
        if block {
            self.flush(line);
        }
        for kid in node.children() {
            if let Some(text) = kid.value().as_text() {
                let mut last_space = line.is_empty() || line.ends_with(' ');
                for c in text.chars() {
                    if c.is_whitespace() {
                        if !last_space {
                            line.push(' ');
                        }
                        last_space = true;
                    } else if !c.is_control() {
                        line.push(c);
                        last_space = false;
                    }
                }
            } else if let Some(child) = ElementRef::wrap(kid) {
                self.walk(child, line, depth + 1);
            }
        }
        if block {
            self.flush(line);
        }
    }
}

pub(crate) fn extract(root: ElementRef<'_>) -> Text {
    let mut result = Text::default();
    let mut line = String::new();
    result.walk(root, &mut line, 0);
    result.flush(&mut line);
    result
}

pub(crate) fn parse(src: &str, article: bool) -> Text {
    let html = Html::parse_document(src);
    let first = |selector| html.select(&Selector::parse(selector).ok()?).next();
    let root = if article {
        [
            "article",
            "[itemprop=articleBody]",
            ".entry-content",
            ".post-content",
            "main",
            "body",
        ]
        .iter()
        .filter_map(|s| first(s))
        .find(|e| e.text().map(str::trim).map(str::len).sum::<usize>() > 100)
        .or_else(|| first("body"))
    } else {
        first("body")
    };
    let mut text = extract(root.unwrap_or_else(|| html.root_element()));
    if let Some(title) = ["h1", "h2", "title"]
        .iter()
        .filter_map(|s| first(s))
        .map(|e| e.text().collect::<String>())
        .find(|s| !s.trim().is_empty())
    {
        text.title = title.trim().chars().take(180).collect();
    }
    text
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn html_is_inert_and_preserves_visible_words_and_pictures() {
        let t = parse(
            r#"<h1>航行</h1><p>Hello <strong>world</strong>，再见。</p>
          <img width="1" src="tr"><img data-src="real" alt="海">
          <aside>promo</aside><p hidden>no</p><script>bad()</script>
          <p>文字<br/>下一行 &amp; 声音。</p>"#,
            false,
        );
        assert_eq!(t.title, "航行");
        assert_eq!(
            t.lines,
            ["航行", "Hello world，再见。", "文字", "下一行 & 声音。"]
        );
        assert_eq!(t.pictures, [(2, "real".to_owned(), "海".to_owned())]);
    }
}
