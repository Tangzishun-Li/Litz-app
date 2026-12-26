//! Exchange only the three fields understood by the phone's SharedBooks reader.
use super::*;
use regex::Regex;
use serde::Serialize;
use std::{io::Write, sync::OnceLock};
pub(super) const CAP: usize = 8 << 20;

#[derive(Default, Clone, Serialize)]
pub(super) struct Card {
    pub name: String,
    pub author: String,
    pub intro: String,
}

pub(in crate::pages::books) struct List {
    pub(super) rows: Vec<Card>,
    pub(super) invalid: usize,
    pub(super) duplicate: usize,
}

fn clean(value: &str, n: usize) -> String {
    static PRIVATE: OnceLock<Regex> = OnceLock::new();
    let private=PRIVATE.get_or_init(||Regex::new(r#"(?i)(?:[a-z][a-z0-9+.\-]*://|www\.|[a-z]:[\\/]|\\\\|(?:^|[?&{,'";/\s])(?:api[-_]?key|[a-z]*token|pass(?:word|wd)?|secret|auth(?:orization)?|session(?:id)?|cookie|user(?:name)?|sign(?:ature)?|bearer|key|access_key|credential|jwt|salt|ticket|csrf)\s*["']?\s*(?:=|:|\s))"#).unwrap());
    let raw: String = value.chars().take(32768).collect();
    let raw = if raw.contains('<') {
        scraper::Html::parse_fragment(&raw)
            .root_element()
            .text()
            .collect::<Vec<_>>()
            .join(" ")
    } else {
        raw
    };
    raw.lines()
        .filter(|s| !private.is_match(s))
        .map(str::trim)
        .collect::<Vec<_>>()
        .join("\n")
        .trim()
        .chars()
        .filter(|c| !c.is_control() || *c == '\n')
        .take(n)
        .collect()
}

pub(super) fn key(name: &str, author: &str) -> (String, String) {
    let norm = |s: &str| s.split_whitespace().collect::<String>().to_lowercase();
    (norm(name), norm(author))
}
pub(super) fn parse(text: &str) -> Result<List, String> {
    if text.len() > CAP {
        return Err("书单限 8 MiB，请分批导入".into());
    }
    let raw = text.trim().trim_start_matches('\u{feff}').trim();
    let mut rows = vec![];
    let (mut invalid, mut duplicate) = (0, 0);
    let mut set = BTreeSet::new();
    // Bound the number of rows before materialising the whole JSON document.
    use serde::de::{SeqAccess, Visitor};
    struct Items<'a>(&'a mut dyn FnMut(serde_json::Value));
    impl<'de> Visitor<'de> for Items<'_> {
        type Value = ();
        fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.write_str("book list")
        }
        fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<(), A::Error> {
            let mut n = 0;
            while let Some(value) = seq.next_element()? {
                n += 1;
                if n > 10000 {
                    return Err(serde::de::Error::custom("too many books"));
                }
                (self.0)(value);
            }
            Ok(())
        }
    }
    let mut input = serde_json::Deserializer::from_str(raw);
    let mut item = |v: serde_json::Value| {
        let field =
            |name: &str, n| clean(v.get(name).and_then(|i| i.as_str()).unwrap_or_default(), n);
        let name = field("name", 180);
        if name.is_empty() {
            invalid += 1;
            return;
        }
        let author = field("author", 160);
        if !set.insert(key(&name, &author)) {
            duplicate += 1;
            return;
        }
        rows.push(Card {
            name,
            author,
            intro: field("intro", 8192),
        });
    };
    serde::de::Deserializer::deserialize_seq(&mut input, Items(&mut item))
        .and_then(|()| input.end())
        .map_err(|_| "请选择 JSON 书单数组，最多 10,000 项")?;
    if rows.is_empty() {
        return Err("未找到有效书名，请检查文件和私人链接".into());
    }
    Ok(List {
        rows,
        invalid,
        duplicate,
    })
}

pub(super) fn shareable(b: &Book) -> bool {
    b.local() && !b.archived && !b.hidden
}

pub(super) fn selection(shelf: &Shelf, ids: &BTreeSet<String>) -> Result<Vec<Card>, String> {
    let mut cards = vec![];
    for book in shelf
        .books
        .iter()
        .filter(|b| shareable(b) && ids.contains(&b.id))
    {
        let name = clean(&book.title, 180);
        if name.is_empty() {
            return Err("所选书名含地址或私人信息，请先修改书名".into());
        }
        cards.push(Card {
            name,
            author: clean(&book.author, 160),
            intro: String::new(),
        });
    }
    if cards.is_empty() || cards.len() != ids.len() {
        return Err("可分享的书目有变化，请重新选择".into());
    }
    Ok(cards)
}

pub(super) fn write(path: &Path, cards: &[Card]) -> Result<(), String> {
    if !path
        .extension()
        .is_some_and(|s| s.eq_ignore_ascii_case("json"))
    {
        return Err("请选择新的 JSON 文件".into());
    }
    let bytes = serde_json::to_vec_pretty(cards).map_err(|_| "生成书单失败")?;
    if bytes.len() > CAP || cards.is_empty() || cards.len() > 10000 {
        return Err("请分批选择书目".into());
    }
    let mut f = std::fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(path)
        .map_err(|_| "请换一个文件名或可写目录，不会覆盖现有文件")?;
    let result = f.write_all(&bytes).and_then(|()| f.sync_all());
    drop(f);
    if result.is_err() {
        let _ = std::fs::remove_file(path);
        return Err("保存失败，请检查可用空间".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn phone_json_deduplicates_by_author_and_title_and_rejects_unexpected_shape() {
        let list=parse("\u{feff}[\n{\"name\":\" 岛 \",\"author\":\"A\",\"intro\":\"<b>序言</b>\"},{\"name\":\"岛\",\"author\":\"a\"},{\"name\":\"岛\",\"author\":\"B\"},null,{\"name\":3}]").unwrap();
        assert_eq!((list.rows.len(), list.invalid, list.duplicate), (2, 2, 1));
        assert_eq!(list.rows[0].intro, "序言");
        assert!(parse("{}").is_err() && parse("[]").is_err());
        assert!(parse(&format!("[{}null]", "null,".repeat(10000))).is_err());
    }
    #[test]
    fn only_chosen_books_and_three_safe_fields_can_leave_the_shelf() {
        let mut shelf = Shelf::default();
        let mut b = Book {
            hash: "local".into(),
            title: "山海".into(),
            author: "作者\nhttps://example.invalid/".into(),
            id: "test".into(),
            group: "personal".into(),
            ..Book::default()
        };
        shelf.books.push(b.clone());
        let ids = BTreeSet::from([b.id.clone()]);
        let selected = selection(&shelf, &ids).unwrap();
        let data = serde_json::to_string(&selected).unwrap();
        assert_eq!(data, r#"[{"name":"山海","author":"作者","intro":""}]"#);
        assert_eq!(parse(&data).unwrap().rows.len(), 1);
        b.hidden = true;
        shelf.books[0] = b;
        assert!(selection(&shelf, &ids).is_err());
        let tmp = std::env::temp_dir().join(format!("books-{}.json", uuid::Uuid::new_v4()));
        write(&tmp, &selected).unwrap();
        assert!(write(&tmp, &selected).is_err());
        std::fs::remove_file(tmp).unwrap();
    }
}
